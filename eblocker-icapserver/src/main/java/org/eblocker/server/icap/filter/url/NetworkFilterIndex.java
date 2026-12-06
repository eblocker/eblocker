/*
 * Copyright 2026 eBlocker Open Source GmbH
 *
 * Licensed under the EUPL, Version 1.2 or - as soon they will be
 * approved by the European Commission - subsequent versions of the EUPL
 * (the "License"); You may not use this work except in compliance with
 * the License. You may obtain a copy of the License at:
 *
 *   https://joinup.ec.europa.eu/page/eupl-text-11-12
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" basis,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
 * implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */
package org.eblocker.server.icap.filter.url;

import org.eblocker.server.common.exceptions.EblockerException;
import org.eblocker.server.common.transaction.Decision;
import org.eblocker.server.common.transaction.TransactionContext;
import org.eblocker.server.common.util.UrlUtils;
import org.eblocker.server.icap.filter.AbstractFilter;
import org.eblocker.server.icap.filter.Category;
import org.eblocker.server.icap.filter.Filter;
import org.eblocker.server.icap.filter.FilterPriority;
import org.eblocker.server.icap.filter.FilterResult;
import org.eblocker.server.icap.filter.FilterType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * High-performance uBlock Origin-style token- and hostname-indexed network filter engine.
 * <p>
 * Implements exact uBlock Origin / AdGuard evaluation precedence across multiple filter lists:
 * <ol>
 *   <li>{@code $badfilter} rules disable matching rules across all combined lists.</li>
 *   <li>{@code @@...$important} exception rules take highest precedence.</li>
 *   <li>{@code ...$important} blocking rules override normal {@code @@} exceptions.</li>
 *   <li>Normal {@code @@} exception rules override normal blocking rules across all lists.</li>
 *   <li>Normal blocking rules block the request (plain hostname-only blocks are stored in a
 *       compact open-addressed table using ~44 bytes/domain, while complex rules use token/hostname buckets).</li>
 * </ol>
 */
public class NetworkFilterIndex extends AbstractFilter {

    private static final Set<String> STOP_TOKENS = Set.of(
            "http", "https", "www", "com", "net", "org", "html", "htm", "php", "asp", "aspx", "jsp",
            "cdn", "api", "static", "assets", "img", "images", "image", "js", "css", "json", "xml",
            "index", "default", "common", "script", "scripts", "media", "content", "data", "web"
    );

    private final RuleBucket importantExceptions;
    private final RuleBucket importantBlocks;
    private final RuleBucket exceptions;
    private final CompactDomainTable compactBlocks;
    private final RuleBucket blocks;
    private final ArrayList<Filter> otherFilters;
    private final int totalIndexedRules;

    /**
     * Lightweight filter returned only when a compact pure-domain block matches a live request.
     * Avoids retaining full {@link UrlFilter} objects for hundreds of thousands of plain
     * {@code ||domain^} / {@code ||domain^$3p} rules in heap.
     */
    private static final class CompactDomainBlockFilter extends AbstractFilter {
        CompactDomainBlockFilter(String definition, int sourceId) {
            super(FilterPriority.MEDIUM, definition);
            setSourceId(sourceId);
        }

        @Override
        protected FilterResult doFilter(TransactionContext context) {
            return FilterResult.block(this);
        }
    }

    /**
     * Pre-built cross-list {@code $badfilter} targets and {@code @@} exception buckets
     * shared across all indexed categories ({@code ADS}, {@code TRACKER_BLOCKER}, {@code MALWARE})
     * so exception rules are stored only once in heap.
     */
    public static final class SharedContext {
        final Set<String> disabledTargets;
        final RuleBucket importantExceptions;
        final RuleBucket exceptions;
        final int exceptionCount;

        private SharedContext(Set<String> disabledTargets, RuleBucket importantExceptions, RuleBucket exceptions, int exceptionCount) {
            this.disabledTargets = disabledTargets;
            this.importantExceptions = importantExceptions;
            this.exceptions = exceptions;
            this.exceptionCount = exceptionCount;
        }
    }

    /**
     * Zero-copy multi-category streaming builder. Streams rules directly from disk parsers into
     * compact per-category tables + shared exception buckets + {@link QueryParamFilterIndex},
     * deduplicating overlapping lists on the fly and applying cross-list {@code $badfilter}
     * cancellations during {@link #finish()}.
     */
    public static final class StreamingSession {
        private final Set<String> disabledTargets = new HashSet<>();
        private final List<Filter> badfilterRules = new ArrayList<>();
        private final List<Filter> removeParamRules = new ArrayList<>();
        private final RuleBucket sharedImportantExceptions = new RuleBucket();
        private final RuleBucket sharedExceptions = new RuleBucket();
        private final Set<String> seenExceptionDefs = new HashSet<>();
        private final Map<Category, CategoryAccum> byCategory = new EnumMap<>(Category.class);
        private int totalAccepted = 0;

        private static final class CategoryAccum {
            final CompactDomainTable compactBlocks = new CompactDomainTable();
            final RuleBucket importantBlocks = new RuleBucket();
            final RuleBucket blocks = new RuleBucket();
            final ArrayList<Filter> otherFilters = new ArrayList<>();
            final Set<String> seenComplexDefs = new HashSet<>();
        }

        public void accept(Category category, Filter filter, int sourceId) {
            if (filter == null) {
                return;
            }
            if (filter instanceof AbstractFilter) {
                ((AbstractFilter) filter).setSourceId(sourceId);
            }
            CategoryAccum accum = byCategory.computeIfAbsent(category, k -> new CategoryAccum());
            if (!(filter instanceof UrlFilter)) {
                accum.otherFilters.add(filter);
                totalAccepted++;
                return;
            }
            UrlFilter uf = (UrlFilter) filter;
            if (uf.isBadfilter()) {
                if (uf.getBadfilterTarget() != null) {
                    disabledTargets.add(normalizeBadfilterKey(uf.getBadfilterTarget()));
                }
                badfilterRules.add(uf);
                return;
            }
            if (uf.isRemoveParam()) {
                removeParamRules.add(uf);
                return;
            }
            if (uf.getType() == FilterType.PASS && uf.getContentSecurityPolicies() == null) {
                String def = uf.getDefinition();
                if (def != null && seenExceptionDefs.add(def)) {
                    if (uf.isImportant()) {
                        sharedImportantExceptions.add(uf);
                    } else {
                        sharedExceptions.add(uf);
                    }
                    totalAccepted++;
                }
                return;
            }
            // Fast path: plain hostname-only block rules (||domain^, ||domain^$3p, etc.)
            byte compactFlag = uf.getCompactDomainBlockFlag();
            if (compactFlag != 0) {
                String dom = uf.getDomain().toLowerCase(Locale.ROOT);
                if (accum.compactBlocks.add(dom, compactFlag, sourceId)) {
                    totalAccepted++;
                }
                return;
            }
            // Complex rule (paths, regexes, domain=, content-types, $important, CSP, etc.)
            String def = uf.getDefinition();
            if (def != null && !accum.seenComplexDefs.add(def)) {
                return;
            }
            if (uf.getContentSecurityPolicies() != null
                    || (uf.getType() != FilterType.BLOCK && uf.getType() != FilterType.PASS)) {
                accum.otherFilters.add(uf);
            } else if (uf.isImportant()) {
                accum.importantBlocks.add(uf);
            } else {
                accum.blocks.add(uf);
            }
            totalAccepted++;
        }

        public int getTotalAccepted() {
            return totalAccepted;
        }

        public void ensureCategory(Category category) {
            byCategory.computeIfAbsent(category, k -> new CategoryAccum());
        }

        public StreamingResult finish() {
            seenExceptionDefs.clear();
            sharedImportantExceptions.seal(disabledTargets);
            sharedExceptions.seal(disabledTargets);
            int sharedExcCount = sharedImportantExceptions.count + sharedExceptions.count;

            Map<Category, NetworkFilterIndex> indexes = new EnumMap<>(Category.class);
            for (Map.Entry<Category, CategoryAccum> entry : byCategory.entrySet()) {
                CategoryAccum accum = entry.getValue();
                accum.seenComplexDefs.clear();
                accum.compactBlocks.removeBadfiltered(disabledTargets);
                accum.compactBlocks.seal();
                accum.importantBlocks.seal(disabledTargets);
                accum.blocks.seal(disabledTargets);
                accum.otherFilters.trimToSize();
                int total = sharedExcCount
                        + accum.compactBlocks.ruleCount
                        + accum.importantBlocks.count
                        + accum.blocks.count
                        + accum.otherFilters.size();
                indexes.put(entry.getKey(), new NetworkFilterIndex(
                        sharedImportantExceptions,
                        accum.importantBlocks,
                        sharedExceptions,
                        accum.compactBlocks,
                        accum.blocks,
                        accum.otherFilters,
                        total));
            }

            QueryParamFilterIndex qpIndex = removeParamRules.isEmpty()
                    ? QueryParamFilterIndex.EMPTY
                    : new QueryParamFilterIndex(removeParamRules, badfilterRules);

            return new StreamingResult(indexes, qpIndex);
        }
    }

    public static final class StreamingResult {
        private final Map<Category, NetworkFilterIndex> indexesByCategory;
        private final QueryParamFilterIndex queryParamFilterIndex;

        private StreamingResult(Map<Category, NetworkFilterIndex> indexesByCategory,
                                QueryParamFilterIndex queryParamFilterIndex) {
            this.indexesByCategory = indexesByCategory;
            this.queryParamFilterIndex = queryParamFilterIndex;
        }

        public Map<Category, NetworkFilterIndex> getIndexesByCategory() {
            return indexesByCategory;
        }

        public QueryParamFilterIndex getQueryParamFilterIndex() {
            return queryParamFilterIndex;
        }
    }

    private NetworkFilterIndex(RuleBucket importantExceptions,
                               RuleBucket importantBlocks,
                               RuleBucket exceptions,
                               CompactDomainTable compactBlocks,
                               RuleBucket blocks,
                               ArrayList<Filter> otherFilters,
                               int totalIndexedRules) {
        super(FilterPriority.HIGHEST, "<<NETWORK-FILTER-INDEX>>");
        this.importantExceptions = importantExceptions;
        this.importantBlocks = importantBlocks;
        this.exceptions = exceptions;
        this.compactBlocks = compactBlocks;
        this.blocks = blocks;
        this.otherFilters = otherFilters;
        this.totalIndexedRules = totalIndexedRules;
    }

    public static SharedContext buildSharedContext(Collection<Filter> crossListExceptionsAndBadfilters) {
        Set<String> disabledTargets = new HashSet<>();
        collectBadfilters(crossListExceptionsAndBadfilters, disabledTargets);

        RuleBucket sharedImportantExceptions = new RuleBucket();
        RuleBucket sharedExceptions = new RuleBucket();
        Set<String> seenDefinitions = new HashSet<>();
        int count = 0;

        if (crossListExceptionsAndBadfilters != null) {
            for (Filter f : crossListExceptionsAndBadfilters) {
                if (!(f instanceof UrlFilter)) {
                    continue;
                }
                UrlFilter uf = (UrlFilter) f;
                if (uf.isBadfilter() || uf.isRemoveParam() || uf.getType() != FilterType.PASS
                        || uf.getContentSecurityPolicies() != null) {
                    continue;
                }
                if (isDisabledByBadfilter(uf, disabledTargets)) {
                    continue;
                }
                if (!seenDefinitions.add(uf.getDefinition())) {
                    continue;
                }
                if (uf.isImportant()) {
                    sharedImportantExceptions.add(uf);
                } else {
                    sharedExceptions.add(uf);
                }
                count++;
            }
        }

        sharedImportantExceptions.seal(null);
        sharedExceptions.seal(null);
        return new SharedContext(disabledTargets, sharedImportantExceptions, sharedExceptions, count);
    }

    /**
     * Constructs a category index reusing a pre-built {@link SharedContext} containing all
     * enabled cross-list {@code $badfilter} targets and {@code @@} exception rules.
     */
    public NetworkFilterIndex(Collection<Filter> primaryFilters, SharedContext shared) {
        super(FilterPriority.HIGHEST, "<<NETWORK-FILTER-INDEX>>");
        this.importantExceptions = shared.importantExceptions;
        this.exceptions = shared.exceptions;
        this.importantBlocks = new RuleBucket();
        this.compactBlocks = new CompactDomainTable();
        this.blocks = new RuleBucket();
        this.otherFilters = new ArrayList<>();

        Set<String> seenDefinitions = new HashSet<>();
        int count = shared.exceptionCount;
        if (primaryFilters != null) {
            for (Filter f : primaryFilters) {
                if (f == null) {
                    continue;
                }
                if (f instanceof UrlFilter) {
                    UrlFilter uf = (UrlFilter) f;
                    if (uf.isBadfilter() || uf.isRemoveParam()) {
                        continue;
                    }
                    if (isDisabledByBadfilter(uf, shared.disabledTargets)) {
                        continue;
                    }
                    // Plain PASS exceptions are already indexed in SharedContext
                    if (uf.getType() == FilterType.PASS && uf.getContentSecurityPolicies() == null) {
                        continue;
                    }
                    byte compactFlag = uf.getCompactDomainBlockFlag();
                    if (compactFlag != 0) {
                        if (compactBlocks.add(uf.getDomain().toLowerCase(Locale.ROOT), compactFlag, uf.getSourceId())) {
                            count++;
                        }
                        continue;
                    }
                    if (!seenDefinitions.add(uf.getDefinition())) {
                        continue;
                    }
                    addUrlFilter(uf);
                    count++;
                } else {
                    otherFilters.add(f);
                    count++;
                }
            }
        }

        compactBlocks.seal();
        importantBlocks.seal(null);
        blocks.seal(null);
        otherFilters.trimToSize();
        this.totalIndexedRules = count;
    }

    public NetworkFilterIndex(Collection<Filter> primaryFilters, Collection<Filter> crossListExceptionsAndBadfilters) {
        super(FilterPriority.HIGHEST, "<<NETWORK-FILTER-INDEX>>");
        this.importantExceptions = new RuleBucket();
        this.importantBlocks = new RuleBucket();
        this.exceptions = new RuleBucket();
        this.compactBlocks = new CompactDomainTable();
        this.blocks = new RuleBucket();
        this.otherFilters = new ArrayList<>();

        // Phase 1: Collect all $badfilter targets across primary and cross-list filters
        Set<String> disabledTargets = new HashSet<>();
        collectBadfilters(primaryFilters, disabledTargets);
        if (crossListExceptionsAndBadfilters != null) {
            collectBadfilters(crossListExceptionsAndBadfilters, disabledTargets);
        }

        // Phase 2: Index primary filters (excluding disabled targets and badfilter markers)
        Set<String> seenDefinitions = new HashSet<>();
        int count = 0;
        if (primaryFilters != null) {
            for (Filter f : primaryFilters) {
                if (f == null) {
                    continue;
                }
                if (f instanceof UrlFilter) {
                    UrlFilter uf = (UrlFilter) f;
                    if (uf.isBadfilter() || uf.isRemoveParam()) {
                        continue;
                    }
                    if (isDisabledByBadfilter(uf, disabledTargets)) {
                        continue;
                    }
                    byte compactFlag = uf.getCompactDomainBlockFlag();
                    if (compactFlag != 0) {
                        if (compactBlocks.add(uf.getDomain().toLowerCase(Locale.ROOT), compactFlag, uf.getSourceId())) {
                            count++;
                        }
                        continue;
                    }
                    if (!seenDefinitions.add(uf.getDefinition())) {
                        continue;
                    }
                    addUrlFilter(uf);
                    count++;
                } else {
                    otherFilters.add(f);
                    count++;
                }
            }
        }

        // Phase 3: Index cross-list PASS exceptions (so uBlock Unbreak / Quick Fixes override EasyList/EasyPrivacy!)
        if (crossListExceptionsAndBadfilters != null) {
            for (Filter f : crossListExceptionsAndBadfilters) {
                if (!(f instanceof UrlFilter)) {
                    continue;
                }
                UrlFilter uf = (UrlFilter) f;
                if (uf.isBadfilter() || uf.isRemoveParam() || uf.getType() != FilterType.PASS) {
                    continue;
                }
                if (isDisabledByBadfilter(uf, disabledTargets)) {
                    continue;
                }
                if (!seenDefinitions.add(uf.getDefinition())) {
                    continue;
                }
                addUrlFilter(uf);
                count++;
            }
        }

        importantExceptions.seal(null);
        importantBlocks.seal(null);
        exceptions.seal(null);
        compactBlocks.seal();
        blocks.seal(null);
        otherFilters.trimToSize();
        this.totalIndexedRules = count;
    }

    public static NetworkFilterIndex fromFilters(Collection<Filter> filters) {
        return new NetworkFilterIndex(filters, (Collection<Filter>) null);
    }

    public int size() {
        return totalIndexedRules;
    }

    private static void collectBadfilters(Collection<Filter> filters, Set<String> disabledTargets) {
        if (filters == null) {
            return;
        }
        for (Filter f : filters) {
            if (f instanceof UrlFilter) {
                UrlFilter uf = (UrlFilter) f;
                if (uf.isBadfilter() && uf.getBadfilterTarget() != null) {
                    disabledTargets.add(normalizeBadfilterKey(uf.getBadfilterTarget()));
                }
            }
        }
    }

    private static boolean isDisabledByBadfilter(UrlFilter uf, Set<String> disabledTargets) {
        if (disabledTargets == null || disabledTargets.isEmpty()) {
            return false;
        }
        String def = uf.getDefinition();
        return def != null && disabledTargets.contains(normalizeBadfilterKey(def));
    }

    private static String normalizeBadfilterKey(String rule) {
        return rule.trim().toLowerCase(Locale.ROOT);
    }

    private void addUrlFilter(UrlFilter uf) {
        if (uf.getContentSecurityPolicies() != null
                || (uf.getType() != FilterType.BLOCK && uf.getType() != FilterType.PASS)) {
            otherFilters.add(uf);
            return;
        }
        if (uf.getType() == FilterType.PASS) {
            if (uf.isImportant()) {
                importantExceptions.add(uf);
            } else {
                exceptions.add(uf);
            }
        } else {
            if (uf.isImportant()) {
                importantBlocks.add(uf);
            } else {
                blocks.add(uf);
            }
        }
    }

    @Override
    protected FilterResult doFilter(TransactionContext context) {
        String url = context.getUrl();
        if (url == null || url.isEmpty()) {
            return FilterResult.NO_DECISION;
        }

        String lowerUrl = url.toLowerCase(Locale.ROOT);
        String hostname = extractLowerHostname(url);
        List<String> urlTokens = null;

        // 1. @@...$important (highest priority)
        if (!importantExceptions.isEmpty()) {
            if (urlTokens == null) {
                urlTokens = extractUrlTokens(lowerUrl);
            }
            FilterResult r = importantExceptions.match(context, hostname, urlTokens);
            if (r != null) {
                return r;
            }
        }

        // 2. ...$important (overrides normal @@ exceptions)
        if (!importantBlocks.isEmpty()) {
            if (urlTokens == null) {
                urlTokens = extractUrlTokens(lowerUrl);
            }
            FilterResult r = importantBlocks.match(context, hostname, urlTokens);
            if (r != null) {
                return r;
            }
        }

        // 3. Normal @@ exceptions (override normal blocks across ALL lists)
        if (!exceptions.isEmpty()) {
            if (urlTokens == null) {
                urlTokens = extractUrlTokens(lowerUrl);
            }
            FilterResult r = exceptions.match(context, hostname, urlTokens);
            if (r != null) {
                return r;
            }
        }

        // 4a. Normal plain-domain blocking rules (compact open-addressed table)
        if (!compactBlocks.isEmpty()) {
            FilterResult r = compactBlocks.match(context, hostname);
            if (r != null) {
                return r;
            }
        }

        // 4b. Normal complex blocking rules
        if (!blocks.isEmpty()) {
            if (urlTokens == null) {
                urlTokens = extractUrlTokens(lowerUrl);
            }
            FilterResult r = blocks.match(context, hostname, urlTokens);
            if (r != null) {
                return r;
            }
        }

        // 5. Other filters (CSP / Redirect / Ask / CSV)
        for (int i = 0; i < otherFilters.size(); i++) {
            FilterResult r = otherFilters.get(i).filter(context);
            if (r.getDecision() != Decision.NO_DECISION) {
                return r;
            }
        }

        return FilterResult.NO_DECISION;
    }

    private static String extractLowerHostname(String url) {
        try {
            return UrlUtils.getHostname(url).toLowerCase(Locale.ROOT);
        } catch (EblockerException e) {
            return null;
        }
    }

    private static List<String> extractUrlTokens(String lowerUrl) {
        List<String> tokens = new ArrayList<>(16);
        int len = lowerUrl.length();
        int start = -1;
        for (int i = 0; i < len; i++) {
            char c = lowerUrl.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                if (start < 0) {
                    start = i;
                }
            } else {
                if (start >= 0) {
                    if (i - start >= 3) {
                        tokens.add(lowerUrl.substring(start, i));
                    }
                    start = -1;
                }
            }
        }
        if (start >= 0 && len - start >= 3) {
            tokens.add(lowerUrl.substring(start, len));
        }
        return tokens;
    }

    /**
     * Memory-compact open-addressed hash table storing plain hostname-only blocking rules
     * ({@code ||domain^}, {@code ||domain^$3p}, {@code ||domain^$third-party}, {@code ||domain^$1p},
     * {@code ||domain^$first-party}, and bare {@code domain}) at ~44 bytes per unique hostname.
     */
    private static final class CompactDomainTable {
        private String[] keys;
        private byte[] flags;
        private short[] sourceIds;
        private int mask;
        private int size;
        private int ruleCount;

        boolean isEmpty() {
            return ruleCount == 0;
        }

        private static int mix(int h) {
            h ^= (h >>> 16);
            h *= 0x85ebca6b;
            h ^= (h >>> 13);
            return h;
        }

        private void allocate(int capacity) {
            keys = new String[capacity];
            flags = new byte[capacity];
            sourceIds = new short[capacity];
            mask = capacity - 1;
        }

        private void rehash(int newCapacity) {
            String[] oldKeys = keys;
            byte[] oldFlags = flags;
            short[] oldSourceIds = sourceIds;
            allocate(newCapacity);
            size = 0;
            if (oldKeys == null) {
                return;
            }
            for (int i = 0; i < oldKeys.length; i++) {
                String k = oldKeys[i];
                byte f = oldFlags[i];
                if (k != null && f != 0) {
                    int slot = mix(k.hashCode()) & mask;
                    while (keys[slot] != null) {
                        slot = (slot + 1) & mask;
                    }
                    keys[slot] = k;
                    flags[slot] = f;
                    sourceIds[slot] = oldSourceIds[i];
                    size++;
                }
            }
        }

        boolean add(String lowerDomain, byte flag, int sourceId) {
            if (keys == null) {
                allocate(64);
            } else if ((size + 1) * 3 > keys.length * 2) {
                rehash(keys.length << 1);
            }
            int slot = mix(lowerDomain.hashCode()) & mask;
            while (true) {
                String existing = keys[slot];
                if (existing == null) {
                    keys[slot] = lowerDomain;
                    flags[slot] = flag;
                    sourceIds[slot] = (short) sourceId;
                    size++;
                    ruleCount++;
                    return true;
                }
                if (existing.equals(lowerDomain)) {
                    if ((flags[slot] & flag) == 0) {
                        flags[slot] = (byte) (flags[slot] | flag);
                        ruleCount++;
                        return true;
                    }
                    return false;
                }
                slot = (slot + 1) & mask;
            }
        }

        private void clearFlag(String lowerDomain, byte flag) {
            if (keys == null || size == 0) {
                return;
            }
            int slot = mix(lowerDomain.hashCode()) & mask;
            while (true) {
                String existing = keys[slot];
                if (existing == null) {
                    return;
                }
                if (existing.equals(lowerDomain)) {
                    if ((flags[slot] & flag) != 0) {
                        flags[slot] = (byte) (flags[slot] & ~flag);
                        ruleCount--;
                    }
                    return;
                }
                slot = (slot + 1) & mask;
            }
        }

        void removeBadfiltered(Set<String> disabledTargets) {
            if (keys == null || ruleCount == 0 || disabledTargets == null || disabledTargets.isEmpty()) {
                return;
            }
            for (String target : disabledTargets) {
                if (target == null || target.isEmpty()) {
                    continue;
                }
                if (target.startsWith("||")) {
                    int caret = target.indexOf('^', 2);
                    if (caret > 2) {
                        String dom = target.substring(2, caret);
                        String tail = target.substring(caret + 1);
                        if (tail.isEmpty()) {
                            clearFlag(dom, UrlFilter.COMPACT_FLAG_PLAIN);
                        } else if ("$3p".equals(tail)) {
                            clearFlag(dom, UrlFilter.COMPACT_FLAG_3P_SHORT);
                        } else if ("$third-party".equals(tail)) {
                            clearFlag(dom, UrlFilter.COMPACT_FLAG_3P_LONG);
                        } else if ("$1p".equals(tail)) {
                            clearFlag(dom, UrlFilter.COMPACT_FLAG_1P_SHORT);
                        } else if ("$first-party".equals(tail)) {
                            clearFlag(dom, UrlFilter.COMPACT_FLAG_1P_LONG);
                        }
                    }
                } else if (target.indexOf('/') < 0 && target.indexOf('$') < 0
                        && target.indexOf('*') < 0 && target.indexOf('|') < 0 && target.indexOf('^') < 0) {
                    clearFlag(target, UrlFilter.COMPACT_FLAG_BARE);
                }
            }
        }

        void seal() {
            if (keys == null || ruleCount == 0) {
                keys = null;
                flags = null;
                sourceIds = null;
                mask = 0;
                size = 0;
                ruleCount = 0;
                return;
            }
            int active = 0;
            for (int i = 0; i < keys.length; i++) {
                if (keys[i] != null && flags[i] != 0) {
                    active++;
                }
            }
            int cap = 16;
            while (active * 4 > cap * 3 && cap < (1 << 28)) {
                cap <<= 1;
            }
            if (cap != keys.length || active != size) {
                rehash(cap);
            }
        }

        FilterResult match(TransactionContext context, String hostname) {
            if (keys == null || ruleCount == 0 || hostname == null) {
                return null;
            }
            // Subresource-only plain domain blocks never block top-level document navigations
            if (ContentType.isTopLevelDocument(context)) {
                return null;
            }
            Boolean thirdPartyResolved = null;
            String current = hostname;
            while (current != null) {
                int slot = mix(current.hashCode()) & mask;
                while (true) {
                    String k = keys[slot];
                    if (k == null) {
                        break;
                    }
                    if (k.equals(current)) {
                        byte f = flags[slot];
                        if (f != 0) {
                            if ((f & UrlFilter.COMPACT_FLAG_PLAIN) != 0) {
                                return FilterResult.block(new CompactDomainBlockFilter("||" + current + "^", sourceIds[slot]));
                            }
                            if ((f & UrlFilter.COMPACT_FLAG_BARE) != 0) {
                                return FilterResult.block(new CompactDomainBlockFilter(current, sourceIds[slot]));
                            }
                            if (thirdPartyResolved == null) {
                                thirdPartyResolved = UrlFilter.resolveThirdParty(context);
                            }
                            if (thirdPartyResolved) {
                                if ((f & UrlFilter.COMPACT_FLAG_3P_SHORT) != 0) {
                                    return FilterResult.block(new CompactDomainBlockFilter("||" + current + "^$3p", sourceIds[slot]));
                                }
                                if ((f & UrlFilter.COMPACT_FLAG_3P_LONG) != 0) {
                                    return FilterResult.block(new CompactDomainBlockFilter("||" + current + "^$third-party", sourceIds[slot]));
                                }
                            } else {
                                if ((f & UrlFilter.COMPACT_FLAG_1P_SHORT) != 0) {
                                    return FilterResult.block(new CompactDomainBlockFilter("||" + current + "^$1p", sourceIds[slot]));
                                }
                                if ((f & UrlFilter.COMPACT_FLAG_1P_LONG) != 0) {
                                    return FilterResult.block(new CompactDomainBlockFilter("||" + current + "^$first-party", sourceIds[slot]));
                                }
                            }
                        }
                        break;
                    }
                    slot = (slot + 1) & mask;
                }
                int dot = current.indexOf('.');
                current = (dot >= 0 && dot + 1 < current.length()) ? current.substring(dot + 1) : null;
            }
            return null;
        }
    }

    private static final class RuleBucket {
        // Values are stored compactly: UrlFilter (1 rule), ArrayList<UrlFilter> (building 2+), or UrlFilter[] (sealed 2+)
        private final Map<String, Object> byHostname = new HashMap<>();
        private final Map<String, Object> byReferrerDomain = new HashMap<>();
        private final Map<String, Object> byToken = new HashMap<>();
        private List<UrlFilter> fallbackList = new ArrayList<>();
        private UrlFilter[] fallbackArray = new UrlFilter[0];
        private int count = 0;

        boolean isEmpty() {
            return count == 0;
        }

        @SuppressWarnings("unchecked")
        private static void putBucket(Map<String, Object> map, String key, UrlFilter filter) {
            Object existing = map.get(key);
            if (existing == null) {
                map.put(key, filter);
            } else if (existing instanceof UrlFilter) {
                ArrayList<UrlFilter> list = new ArrayList<>(2);
                list.add((UrlFilter) existing);
                list.add(filter);
                map.put(key, list);
            } else {
                ((ArrayList<UrlFilter>) existing).add(filter);
            }
        }

        @SuppressWarnings("unchecked")
        private int compactAndPruneMap(Map<String, Object> map, Set<String> disabledTargets) {
            boolean hasBadfilters = disabledTargets != null && !disabledTargets.isEmpty();
            int removed = 0;
            Iterator<Map.Entry<String, Object>> it = map.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Object> entry = it.next();
                Object val = entry.getValue();
                if (val instanceof UrlFilter) {
                    if (hasBadfilters && isDisabledByBadfilter((UrlFilter) val, disabledTargets)) {
                        it.remove();
                        removed++;
                    }
                } else if (val instanceof ArrayList) {
                    ArrayList<UrlFilter> list = (ArrayList<UrlFilter>) val;
                    if (hasBadfilters) {
                        int before = list.size();
                        list.removeIf(uf -> isDisabledByBadfilter(uf, disabledTargets));
                        removed += (before - list.size());
                    }
                    if (list.isEmpty()) {
                        it.remove();
                    } else if (list.size() == 1) {
                        entry.setValue(list.get(0));
                    } else {
                        entry.setValue(list.toArray(new UrlFilter[0]));
                    }
                }
            }
            return removed;
        }

        void seal(Set<String> disabledTargets) {
            int removed = 0;
            removed += compactAndPruneMap(byHostname, disabledTargets);
            removed += compactAndPruneMap(byToken, disabledTargets);
            // Note: referrer-domain rules may be referenced under multiple domains; don't double-subtract count
            compactAndPruneMap(byReferrerDomain, disabledTargets);
            if (fallbackList != null) {
                if (disabledTargets != null && !disabledTargets.isEmpty()) {
                    int before = fallbackList.size();
                    fallbackList.removeIf(uf -> isDisabledByBadfilter(uf, disabledTargets));
                    removed += (before - fallbackList.size());
                }
                fallbackArray = fallbackList.isEmpty() ? new UrlFilter[0] : fallbackList.toArray(new UrlFilter[0]);
                fallbackList = null;
            }
            count = Math.max(0, count - removed);
        }

        void add(UrlFilter filter) {
            count++;
            String domain = filter.getDomain();
            if (domain != null && !domain.isEmpty() && !domain.contains("*")) {
                putBucket(byHostname, domain.toLowerCase(Locale.ROOT), filter);
                return;
            }
            String token = extractSafeIndexToken(filter);
            if (token != null) {
                putBucket(byToken, token, filter);
                return;
            }
            // If rule has a positive referrer domain whitelist (domain=a.com|b.com) with no entity/regex entries,
            // index under those referrer domains so it is only evaluated on matching pages.
            List<String> exactRefDomains = extractExactPositiveReferrerDomains(filter);
            if (exactRefDomains != null && !exactRefDomains.isEmpty() && exactRefDomains.size() <= 16) {
                for (String rd : exactRefDomains) {
                    putBucket(byReferrerDomain, rd, filter);
                }
                return;
            }
            fallbackList.add(filter);
        }

        private static List<String> extractExactPositiveReferrerDomains(UrlFilter filter) {
            List<DomainExcluder> excluders = filter.getReferrerDomainExcluders();
            if (excluders == null || excluders.isEmpty()) {
                return null;
            }
            for (DomainExcluder ex : excluders) {
                if (ex != null && ex.isWhiteList()) {
                    String[] doms = ex.getDomains();
                    if (doms == null || doms.length == 0) {
                        return null;
                    }
                    List<String> result = new ArrayList<>(doms.length);
                    for (String d : doms) {
                        if (d == null || d.isEmpty() || d.contains("*") || (d.startsWith("/") && d.endsWith("/"))) {
                            return null; // contains wildcard/regex; cannot use exact domain map
                        }
                        result.add(d.toLowerCase(Locale.ROOT));
                    }
                    return result;
                }
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        private static FilterResult matchEntry(Object entry, TransactionContext context) {
            if (entry instanceof UrlFilter) {
                FilterResult r = ((UrlFilter) entry).filter(context);
                return r.getDecision() != Decision.NO_DECISION ? r : null;
            }
            if (entry instanceof UrlFilter[]) {
                UrlFilter[] arr = (UrlFilter[]) entry;
                for (int i = 0; i < arr.length; i++) {
                    FilterResult r = arr[i].filter(context);
                    if (r.getDecision() != Decision.NO_DECISION) {
                        return r;
                    }
                }
                return null;
            }
            if (entry instanceof List) {
                List<UrlFilter> list = (List<UrlFilter>) entry;
                for (int i = 0; i < list.size(); i++) {
                    FilterResult r = list.get(i).filter(context);
                    if (r.getDecision() != Decision.NO_DECISION) {
                        return r;
                    }
                }
            }
            return null;
        }

        FilterResult match(TransactionContext context, String hostname, List<String> urlTokens) {
            // 1. Probe target hostname labels (e.g. a.b.example.com -> b.example.com -> example.com -> com)
            if (hostname != null && !byHostname.isEmpty()) {
                String current = hostname;
                while (current != null) {
                    Object entry = byHostname.get(current);
                    if (entry != null) {
                        FilterResult r = matchEntry(entry, context);
                        if (r != null) {
                            return r;
                        }
                    }
                    int dot = current.indexOf('.');
                    current = (dot >= 0 && dot + 1 < current.length()) ? current.substring(dot + 1) : null;
                }
            }

            // 2. Probe bounded URL tokens
            if (!byToken.isEmpty() && urlTokens != null) {
                for (int i = 0; i < urlTokens.size(); i++) {
                    Object entry = byToken.get(urlTokens.get(i));
                    if (entry != null) {
                        FilterResult r = matchEntry(entry, context);
                        if (r != null) {
                            return r;
                        }
                    }
                }
            }

            // 3. Probe referrer-domain-scoped rules (e.g. *$3p,domain=example.com or regex rules with domain=)
            if (!byReferrerDomain.isEmpty()) {
                String refHost = context.getReferrerHostname();
                if (refHost == null && ContentType.isTopLevelDocument(context)) {
                    refHost = hostname;
                }
                if (refHost != null && !refHost.isEmpty()) {
                    String current = refHost.toLowerCase(Locale.ROOT);
                    while (current != null) {
                        Object entry = byReferrerDomain.get(current);
                        if (entry != null) {
                            FilterResult r = matchEntry(entry, context);
                            if (r != null) {
                                return r;
                            }
                        }
                        int dot = current.indexOf('.');
                        current = (dot >= 0 && dot + 1 < current.length()) ? current.substring(dot + 1) : null;
                    }
                }
            }

            // 4. Probe small fallback list (short/regex/wildcard-only rules)
            for (int i = 0; i < fallbackArray.length; i++) {
                FilterResult r = fallbackArray[i].filter(context);
                if (r.getDecision() != Decision.NO_DECISION) {
                    return r;
                }
            }
            return null;
        }

        /**
         * Extracts a 100%-sound indexing token from a non-hostname UrlFilter.
         * A token [a-z0-9]{3,} is safe for exact token-bucket lookup ONLY if it is bounded
         * on BOTH sides by non-alphanumeric literal characters (and NOT wildcards '*'),
         * guaranteeing that every matching URL contains that exact token when split on non-alphanumeric chars.
         */
        private static String extractSafeIndexToken(UrlFilter filter) {
            StringMatchType mt = filter.getMatchType();
            if (mt == StringMatchType.DOMAIN) {
                return null;
            }
            if (mt == StringMatchType.REGEX) {
                // For non-explicit-regex EasyList wildcard rules (e.g. "/openrtb2/auction^", ".com/watch.*.js?key="),
                // extract a literal token bounded by non-alnum, non-'*' characters from the raw pattern part.
                String def = filter.getDefinition();
                if (def == null) {
                    return null;
                }
                String pat = def;
                if (pat.startsWith("@@")) {
                    pat = pat.substring(2);
                }
                if (pat.startsWith("/")) {
                    // Explicit /regex/ rule: skip (regex alternation or quantifiers could make a token optional)
                    return null;
                }
                int dollar = pat.lastIndexOf('$');
                if (dollar >= 0) {
                    pat = pat.substring(0, dollar);
                }
                if (pat.startsWith("||")) {
                    pat = pat.substring(2);
                } else if (pat.startsWith("|")) {
                    pat = pat.substring(1);
                }
                boolean endsWithPipe = pat.endsWith("|");
                if (endsWithPipe) {
                    pat = pat.substring(0, pat.length() - 1);
                }
                return findBestBoundedToken(pat.toLowerCase(Locale.ROOT), false, endsWithPipe, true);
            }
            String ms = filter.getMatchString();
            if (ms == null || ms.length() < 5) {
                return null;
            }
            boolean leftStartIsBoundary = (mt == StringMatchType.STARTSWITH || mt == StringMatchType.EQUALS);
            boolean rightEndIsBoundary = (mt == StringMatchType.ENDSWITH || mt == StringMatchType.EQUALS);
            return findBestBoundedToken(ms.toLowerCase(Locale.ROOT), leftStartIsBoundary, rightEndIsBoundary, false);
        }

        private static String findBestBoundedToken(String lower, boolean startIsBoundary, boolean endIsBoundary, boolean forbidWildcardAdjacency) {
            String best = null;
            int len = lower.length();
            int start = -1;
            for (int i = 0; i <= len; i++) {
                boolean isAlnum = i < len && ((lower.charAt(i) >= 'a' && lower.charAt(i) <= 'z')
                        || (lower.charAt(i) >= '0' && lower.charAt(i) <= '9'));
                if (isAlnum) {
                    if (start < 0) {
                        start = i;
                    }
                } else {
                    if (start >= 0) {
                        int tokLen = i - start;
                        boolean leftOk = (start > 0 && (!forbidWildcardAdjacency || lower.charAt(start - 1) != '*'))
                                || (start == 0 && startIsBoundary);
                        boolean rightOk = (i < len && (!forbidWildcardAdjacency || lower.charAt(i) != '*'))
                                || (i == len && endIsBoundary);
                        if (leftOk && rightOk && tokLen >= 3) {
                            String candidate = lower.substring(start, i);
                            if (!STOP_TOKENS.contains(candidate)) {
                                if (best == null || candidate.length() > best.length()) {
                                    best = candidate;
                                }
                            }
                        }
                        start = -1;
                    }
                }
            }
            return best;
        }
    }
}
