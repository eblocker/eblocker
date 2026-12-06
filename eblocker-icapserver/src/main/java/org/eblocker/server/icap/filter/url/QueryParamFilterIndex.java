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

import org.eblocker.server.common.transaction.TransactionContext;
import org.eblocker.server.common.util.UrlUtils;
import org.eblocker.server.icap.filter.Filter;
import org.eblocker.server.icap.filter.FilterType;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * uBlock Origin / AdGuard-compatible {@code $removeparam} ({@code $queryprune}) index and URL query pruner.
 * <p>
 * Implements uBlock Origin's exact matching, precedence, and query-pruning semantics:
 * <ul>
 *   <li>Global {@code $badfilter} cancellation across all enabled filter lists.</li>
 *   <li>Precedence: {@code $removeparam=...,important} overrides {@code @@...$removeparam};
 *       bare {@code @@...$removeparam} cancels all non-important {@code $removeparam} directives;
 *       specific {@code @@...$removeparam=X} cancels non-important {@code $removeparam=X}.</li>
 *   <li>Supports bare strip-all ({@code $removeparam}), exact case-sensitive param names
 *       ({@code $removeparam=utm_source}), inverted exact names ({@code $removeparam=~id}),
 *       regexes ({@code $removeparam=/^utm_\d+/i}, {@code $removeparam=~/^id=/}), and legacy
 *       pipe-prefix syntax ({@code $removeparam=|utm_}).</li>
 *   <li>Buckets exact-name rules by parameter key and domain-anchored rules by host suffix for O(1) lookup,
 *       with an O(1) fast-path skip for URLs without {@code '?'}.</li>
 * </ul>
 */
public class QueryParamFilterIndex {

    public static final QueryParamFilterIndex EMPTY = new QueryParamFilterIndex(Collections.emptyList(), Collections.emptyList());

    private static final Pattern REGEX_VALUE_PATTERN = Pattern.compile("^/(.+)/(i)?$");

    private final Map<String, List<CompiledRule>> byExactParamName = new HashMap<>();
    private final Map<String, List<CompiledRule>> byHost = new HashMap<>();
    private final List<CompiledRule> genericRules = new ArrayList<>();
    private final int totalRules;

    public QueryParamFilterIndex(Collection<Filter> removeParamFilters, Collection<Filter> badfilterSources) {
        Set<String> disabledTargets = new HashSet<>();
        collectBadfilters(removeParamFilters, disabledTargets);
        collectBadfilters(badfilterSources, disabledTargets);

        Set<String> seenDefinitions = new HashSet<>();
        int count = 0;

        if (removeParamFilters != null) {
            for (Filter f : removeParamFilters) {
                if (!(f instanceof UrlFilter)) {
                    continue;
                }
                UrlFilter uf = (UrlFilter) f;
                if (!uf.isRemoveParam() || uf.isBadfilter()) {
                    continue;
                }
                if (isDisabledByBadfilter(uf, disabledTargets)) {
                    continue;
                }
                String def = uf.getDefinition();
                if (def != null && !seenDefinitions.add(def)) {
                    continue;
                }
                String val = uf.getRemoveParamValue() != null ? uf.getRemoveParamValue() : "";
                QueryPruneSpec spec = parseQueryPruneValue(val);
                if (spec == null) {
                    continue;
                }
                CompiledRule compiled = new CompiledRule(uf, val, spec);
                indexRule(compiled);
                count++;
            }
        }
        this.totalRules = count;
    }

    public static QueryParamFilterIndex fromFilters(Collection<Filter> filters) {
        return new QueryParamFilterIndex(filters, filters);
    }

    public int size() {
        return totalRules;
    }

    public boolean isEmpty() {
        return totalRules == 0;
    }

    /**
     * Unescapes uBlock Origin/AdGuard option value escapes inside a {@code $removeparam=} value
     * (e.g., {@code \,} inside regex quantifiers like {@code /^__s=[A-Za-z0-9]{6\,}/}).
     */
    public static String unescapeRemoveParamValue(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        // Unescape \, -> , (escaped option separator inside removeparam values)
        if (trimmed.contains("\\,")) {
            trimmed = trimmed.replace("\\,", ",");
        }
        return trimmed;
    }

    public static boolean isValidRemoveParamValue(String value) {
        return parseQueryPruneValue(value != null ? value : "") != null;
    }

    /**
     * Filters query parameters from {@code context.getUrl()} according to all indexed
     * {@code $removeparam} rules. Returns {@link Optional#empty()} if no parameter was removed.
     */
    public Optional<String> filterUrl(TransactionContext context) {
        if (context == null) {
            return Optional.empty();
        }
        return filterUrlWithResult(context.getUrl(), context).getFilteredUrl();
    }

    /**
     * Evaluates all matching {@code $removeparam} directives and exceptions against {@code url}
     * and returns both the pruned URL (if changed) and any matched exception metadata.
     */
    public FilterQueryResult filterUrlWithResult(String url, TransactionContext context) {
        if (totalRules == 0 || url == null || context == null) {
            return FilterQueryResult.UNCHANGED;
        }
        int qpos = url.indexOf('?');
        if (qpos < 0 || qpos == url.length() - 1) {
            return FilterQueryResult.UNCHANGED;
        }
        int hpos = url.indexOf('#', qpos + 1);
        if (hpos < 0) {
            hpos = url.length();
        }
        String query = url.substring(qpos + 1, hpos);
        if (query.isEmpty()) {
            return FilterQueryResult.UNCHANGED;
        }

        List<QueryParam> params = parseQueryParams(query);
        if (params.isEmpty()) {
            return FilterQueryResult.UNCHANGED;
        }

        // Gather candidate rules from exact param-name buckets, host suffix buckets, and generic list
        List<CompiledRule> candidates = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        for (QueryParam param : params) {
            if (seenKeys.add(param.key)) {
                List<CompiledRule> bucket = byExactParamName.get(param.key);
                if (bucket != null) {
                    candidates.addAll(bucket);
                }
            }
        }

        if (!byHost.isEmpty()) {
            String host = extractLowerHostname(url);
            if (host != null && !host.isEmpty()) {
                int dot = -1;
                String suffix = host;
                while (true) {
                    List<CompiledRule> hostBucket = byHost.get(suffix);
                    if (hostBucket != null) {
                        candidates.addAll(hostBucket);
                    }
                    dot = suffix.indexOf('.');
                    if (dot < 0 || dot + 1 >= suffix.length()) {
                        break;
                    }
                    suffix = suffix.substring(dot + 1);
                }
            }
        }

        if (!genericRules.isEmpty()) {
            candidates.addAll(genericRules);
        }

        if (candidates.isEmpty()) {
            return FilterQueryResult.UNCHANGED;
        }

        // Evaluate candidate rules and classify into important, normal, and exception maps
        // (matching uBlock Origin's matchAndFetchModifiers precedence exactly).
        Map<String, CompiledRule> toAddImportant = new LinkedHashMap<>();
        Map<String, CompiledRule> toAdd = new LinkedHashMap<>();
        Map<String, CompiledRule> toRemove = new LinkedHashMap<>();

        for (CompiledRule rule : candidates) {
            if (!rule.filter.matchesRemoveParamContext(context)) {
                continue;
            }
            if (rule.filter.getType() == FilterType.PASS) {
                toRemove.put(rule.rawValue, rule);
            } else if (rule.filter.isImportant()) {
                toAddImportant.put(rule.rawValue, rule);
            } else {
                toAdd.put(rule.rawValue, rule);
            }
        }

        boolean exceptAll = toRemove.containsKey("");
        Set<String> exemptedParams = Collections.emptySet();
        if (!toRemove.isEmpty() && !exceptAll) {
            exemptedParams = new HashSet<>();
            for (CompiledRule ex : toRemove.values()) {
                if (!ex.spec.all && !ex.spec.not && ex.spec.exactName != null) {
                    exemptedParams.add(ex.spec.exactName);
                }
            }
        }

        if (toAddImportant.isEmpty() && toAdd.isEmpty()) {
            if (exceptAll || !exemptedParams.isEmpty()) {
                return new FilterQueryResult(Optional.empty(), exceptAll, exemptedParams);
            }
            return FilterQueryResult.UNCHANGED;
        }

        // Important rules override normal rules and exceptions with the same value
        if (!toAddImportant.isEmpty()) {
            for (String key : toAddImportant.keySet()) {
                toAdd.remove(key);
                toRemove.remove(key);
            }
        }

        // Exception rules cancel normal rules (bare @@...$removeparam cancels all normal rules)
        if (!toRemove.isEmpty()) {
            if (toRemove.containsKey("")) {
                toAdd.clear();
            } else {
                for (String key : toRemove.keySet()) {
                    toAdd.remove(key);
                }
            }
        }

        if (toAdd.isEmpty() && toAddImportant.isEmpty()) {
            return new FilterQueryResult(Optional.empty(), exceptAll, exemptedParams);
        }

        List<CompiledRule> activeRules = new ArrayList<>(toAdd.size() + toAddImportant.size());
        activeRules.addAll(toAdd.values());
        activeRules.addAll(toAddImportant.values());

        int initialSize = params.size();
        for (CompiledRule directive : activeRules) {
            if (params.isEmpty()) {
                break;
            }
            QueryPruneSpec spec = directive.spec;
            if (spec.all) {
                params.clear();
                break;
            }
            if (spec.exactName != null) {
                if (!spec.not) {
                    params.removeIf(p -> p.key.equals(spec.exactName));
                } else {
                    params.removeIf(p -> !p.key.equals(spec.exactName));
                }
                continue;
            }
            if (spec.regex != null) {
                params.removeIf(p -> {
                    String decodedVal = safeDecodeURIComponent(p.rawValue);
                    boolean matches = spec.regex.matcher(p.key + "=" + decodedVal).find();
                    return matches != spec.not;
                });
            }
        }

        if (params.size() == initialSize) {
            return new FilterQueryResult(Optional.empty(), exceptAll, exemptedParams);
        }

        StringBuilder rebuilt = new StringBuilder(url.length());
        rebuilt.append(url, 0, qpos);
        if (!params.isEmpty()) {
            rebuilt.append('?');
            for (int i = 0; i < params.size(); i++) {
                if (i > 0) {
                    rebuilt.append('&');
                }
                QueryParam p = params.get(i);
                rebuilt.append(p.rawSegment);
            }
        }
        if (hpos < url.length()) {
            rebuilt.append(url, hpos, url.length());
        }

        return new FilterQueryResult(Optional.of(rebuilt.toString()), exceptAll, exemptedParams);
    }

    private void indexRule(CompiledRule rule) {
        if (!rule.spec.all && !rule.spec.not && rule.spec.exactName != null) {
            byExactParamName.computeIfAbsent(rule.spec.exactName, k -> new ArrayList<>()).add(rule);
            return;
        }
        String domain = rule.filter.getDomain();
        if (domain != null && !domain.isEmpty() && !domain.contains("*")) {
            byHost.computeIfAbsent(domain.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(rule);
            return;
        }
        genericRules.add(rule);
    }

    private static List<QueryParam> parseQueryParams(String query) {
        List<QueryParam> params = new ArrayList<>();
        int start = 0;
        int len = query.length();
        while (start < len) {
            int amp = query.indexOf('&', start);
            if (amp < 0) {
                amp = len;
            }
            String segment = query.substring(start, amp);
            int eq = segment.indexOf('=');
            if (eq >= 0) {
                params.add(new QueryParam(segment.substring(0, eq), segment.substring(eq + 1), segment));
            } else {
                params.add(new QueryParam(segment, "", segment));
            }
            start = amp + 1;
        }
        return params;
    }

    private static String safeDecodeURIComponent(String raw) {
        if (raw == null || raw.isEmpty() || raw.indexOf('%') < 0) {
            return raw != null ? raw : "";
        }
        try {
            // Unlike URLDecoder.decode (which treats '+' as space), JS decodeURIComponent preserves '+'
            String protectedPlus = raw.replace("+", "%2B");
            return URLDecoder.decode(protectedPlus, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }

    private static String extractLowerHostname(String url) {
        try {
            return UrlUtils.getHostname(url).toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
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
        if (disabledTargets.isEmpty()) {
            return false;
        }
        String def = uf.getDefinition();
        return def != null && disabledTargets.contains(normalizeBadfilterKey(def));
    }

    private static String normalizeBadfilterKey(String rule) {
        return rule.trim().toLowerCase(Locale.ROOT);
    }

    private static QueryPruneSpec parseQueryPruneValue(String arg) {
        String s = arg != null ? arg.trim() : "";
        if (s.isEmpty()) {
            return QueryPruneSpec.ALL;
        }
        boolean not = false;
        if (s.charAt(0) == '~') {
            not = true;
            s = s.substring(1);
            if (s.isEmpty()) {
                return null;
            }
        }
        Matcher regexMatcher = REGEX_VALUE_PATTERN.matcher(s);
        if (regexMatcher.matches()) {
            String patternStr = regexMatcher.group(1);
            boolean ignoreCase = regexMatcher.group(2) != null;
            try {
                int flags = ignoreCase ? Pattern.CASE_INSENSITIVE : 0;
                return new QueryPruneSpec(false, not, null, Pattern.compile(patternStr, flags));
            } catch (PatternSyntaxException e) {
                return null;
            }
        }
        if (s.startsWith("|")) {
            String prefix = s.substring(1);
            if (prefix.isEmpty()) {
                return null;
            }
            try {
                return new QueryPruneSpec(false, not, null, Pattern.compile("^" + prefix, Pattern.CASE_INSENSITIVE));
            } catch (PatternSyntaxException e) {
                return null;
            }
        }
        // Multiple values separated by '|' are unsupported in uBlock Origin
        if (s.indexOf('|') >= 0) {
            return null;
        }
        return new QueryPruneSpec(false, not, s, null);
    }

    private static final class QueryParam {
        final String key;
        final String rawValue;
        final String rawSegment;

        QueryParam(String key, String rawValue, String rawSegment) {
            this.key = key;
            this.rawValue = rawValue;
            this.rawSegment = rawSegment;
        }
    }

    private static final class QueryPruneSpec {
        static final QueryPruneSpec ALL = new QueryPruneSpec(true, false, null, null);

        final boolean all;
        final boolean not;
        final String exactName;
        final Pattern regex;

        QueryPruneSpec(boolean all, boolean not, String exactName, Pattern regex) {
            this.all = all;
            this.not = not;
            this.exactName = exactName;
            this.regex = regex;
        }
    }

    private static final class CompiledRule {
        final UrlFilter filter;
        final String rawValue;
        final QueryPruneSpec spec;

        CompiledRule(UrlFilter filter, String rawValue, QueryPruneSpec spec) {
            this.filter = filter;
            this.rawValue = rawValue;
            this.spec = spec;
        }
    }

    public static final class FilterQueryResult {
        public static final FilterQueryResult UNCHANGED =
                new FilterQueryResult(Optional.empty(), false, Collections.emptySet());

        private final Optional<String> filteredUrl;
        private final boolean exceptAll;
        private final Set<String> exemptedParams;

        public FilterQueryResult(Optional<String> filteredUrl, boolean exceptAll, Set<String> exemptedParams) {
            this.filteredUrl = filteredUrl;
            this.exceptAll = exceptAll;
            this.exemptedParams = exemptedParams;
        }

        public Optional<String> getFilteredUrl() {
            return filteredUrl;
        }

        public boolean isExceptAll() {
            return exceptAll;
        }

        public Set<String> getExemptedParams() {
            return exemptedParams;
        }
    }
}
