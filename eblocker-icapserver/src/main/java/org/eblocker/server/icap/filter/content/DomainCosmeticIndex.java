/*
 * Copyright 2026 eBlocker Open Source Contributors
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
package org.eblocker.server.icap.filter.content;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Compact domain-indexed cosmetic element-hiding and anti-adblock scriptlet index populated from
 * EasyList / uBlock Origin / AdGuard filter lists.
 *
 * <p>Indexes:
 * <ul>
 *     <li>Domain-specific standard CSS element-hiding rules ({@code domain##selector}) and
 *         exceptions ({@code domain#@#selector})</li>
 *     <li>Domain-specific uBlock Origin scriptlet rules ({@code domain##+js(name, args...)}) and
 *         exceptions ({@code domain#@#+js(...)})</li>
 *     <li>Domain-specific AdGuard scriptlet rules ({@code domain#%#//scriptlet('name', 'args'...)})
 *         and exceptions ({@code domain#@%#//scriptlet(...)})</li>
 * </ul>
 * Keeping memory usage compact (~20-25 MB across full uBO + AdGuard + EasyList suites) and lookup
 * O(labels) per HTML document.
 */
public final class DomainCosmeticIndex {

    public static final DomainCosmeticIndex EMPTY = new DomainCosmeticIndex(
            Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(), 0,
            Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(), 0,
            Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(), 0);

    private static final Pattern PROCEDURAL_CSS_PATTERN = Pattern.compile(
            "(?::has-text\\(|:matches-css(?:-before|-after)?\\(|:matches-attr\\(|:matches-property\\("
                    + "|:matches-path\\(|:min-text-length\\(|:upward\\(|:xpath\\(|:others\\(|:watch-attr\\("
                    + "|:style\\(|:remove\\(|:remove-attr\\(|:remove-class\\(|:shadow\\(|:-abp-|:contains\\("
                    + "|\\^responseheader\\()",
            Pattern.CASE_INSENSITIVE);

    private static final class ExcludedEntry {
        final String value;
        final String[] excludedDomains;

        ExcludedEntry(String value, String[] excludedDomains) {
            this.value = value;
            this.excludedDomains = excludedDomains;
        }

        boolean isExcluded(String hostname) {
            for (String ex : excludedDomains) {
                if (matchesDomain(hostname, ex)) {
                    return true;
                }
            }
            return false;
        }
    }

    private final Map<String, String[]> addByDomain;
    private final Map<String, ExcludedEntry[]> addWithExclusionsByDomain;
    private final Map<String, String[]> removeByDomain;
    private final int ruleCount;

    private final Map<String, String[]> scriptletAddByDomain;
    private final Map<String, ExcludedEntry[]> scriptletAddExclByDomain;
    private final Map<String, String[]> scriptletRemoveByDomain;
    private final int scriptletCount;

    private final Map<String, String[]> inlineScriptAddByDomain;
    private final Map<String, ExcludedEntry[]> inlineScriptAddExclByDomain;
    private final Map<String, String[]> inlineScriptRemoveByDomain;
    private final int inlineScriptCount;

    private DomainCosmeticIndex(Map<String, String[]> addByDomain,
                                Map<String, ExcludedEntry[]> addWithExclusionsByDomain,
                                Map<String, String[]> removeByDomain,
                                int ruleCount,
                                Map<String, String[]> scriptletAddByDomain,
                                Map<String, ExcludedEntry[]> scriptletAddExclByDomain,
                                Map<String, String[]> scriptletRemoveByDomain,
                                int scriptletCount,
                                Map<String, String[]> inlineScriptAddByDomain,
                                Map<String, ExcludedEntry[]> inlineScriptAddExclByDomain,
                                Map<String, String[]> inlineScriptRemoveByDomain,
                                int inlineScriptCount) {
        this.addByDomain = addByDomain;
        this.addWithExclusionsByDomain = addWithExclusionsByDomain;
        this.removeByDomain = removeByDomain;
        this.ruleCount = ruleCount;
        this.scriptletAddByDomain = scriptletAddByDomain;
        this.scriptletAddExclByDomain = scriptletAddExclByDomain;
        this.scriptletRemoveByDomain = scriptletRemoveByDomain;
        this.scriptletCount = scriptletCount;
        this.inlineScriptAddByDomain = inlineScriptAddByDomain;
        this.inlineScriptAddExclByDomain = inlineScriptAddExclByDomain;
        this.inlineScriptRemoveByDomain = inlineScriptRemoveByDomain;
        this.inlineScriptCount = inlineScriptCount;
    }

    public boolean isEmpty() {
        return ruleCount == 0 && scriptletCount == 0 && inlineScriptCount == 0;
    }

    public int size() {
        return ruleCount;
    }

    public int scriptletSize() {
        return scriptletCount;
    }

    public int inlineScriptSize() {
        return inlineScriptCount;
    }

    /**
     * Returns all active CSS selectors for the given hostname after applying {@code #@#} removals
     * and {@code ~domain} exclusions.
     */
    public List<String> getMatchingSelectors(String hostname) {
        return getMatchingSelectors(hostname, null);
    }

    public List<String> getMatchingSelectors(String hostname, String ancestorHostname) {
        return lookup(hostname, ancestorHostname, ruleCount, addByDomain, addWithExclusionsByDomain, removeByDomain);
    }

    /**
     * Returns all active anti-adblock scriptlet parameter strings ({@code name, arg1, arg2}) for
     * the given hostname after applying {@code #@#+js} / {@code #@%#//scriptlet} removals and
     * {@code ~domain} exclusions.
     */
    public List<String> getMatchingScriptlets(String hostname) {
        return getMatchingScriptlets(hostname, null);
    }

    public List<String> getMatchingScriptlets(String hostname, String ancestorHostname) {
        return lookup(hostname, ancestorHostname, scriptletCount, scriptletAddByDomain, scriptletAddExclByDomain, scriptletRemoveByDomain);
    }

    /**
     * Returns all active server-side inline {@code <script>} stripping patterns (from
     * {@code ##^script:has-text(...)} and {@code ##+js(rmnt, script, ...)}) for the given
     * hostname and optional iframe ancestor ({@code >>}) hostname.
     */
    public List<String> getMatchingInlineScriptPatterns(String hostname, String ancestorHostname) {
        return lookup(hostname, ancestorHostname, inlineScriptCount,
                inlineScriptAddByDomain, inlineScriptAddExclByDomain, inlineScriptRemoveByDomain);
    }

    private static List<String> lookup(String hostname,
                                       String ancestorHostname,
                                       int count,
                                       Map<String, String[]> addMap,
                                       Map<String, ExcludedEntry[]> addExclMap,
                                       Map<String, String[]> removeMap) {
        if (count == 0 || hostname == null || hostname.isEmpty()) {
            return Collections.emptyList();
        }
        String host = normalizeHost(hostname);
        if (host.isEmpty()) {
            return Collections.emptyList();
        }

        LookupState state = new LookupState();
        walkHostKeys(host, host, "", addMap, addExclMap, removeMap, state);

        if (ancestorHostname != null && !ancestorHostname.isEmpty()) {
            String ancestor = normalizeHost(ancestorHostname);
            if (!ancestor.isEmpty()) {
                walkHostKeys(ancestor, host, ">>", addMap, addExclMap, removeMap, state);
            }
        }

        if (state.removeAll || state.adds == null || state.adds.isEmpty()) {
            return Collections.emptyList();
        }
        if (state.removes != null && !state.removes.isEmpty()) {
            state.adds.removeAll(state.removes);
        }
        return state.adds.isEmpty() ? Collections.emptyList() : new ArrayList<>(state.adds);
    }

    private static String normalizeHost(String hostname) {
        String host = hostname.toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host;
    }

    private static void walkHostKeys(String lookupHost,
                                     String targetHost,
                                     String suffix,
                                     Map<String, String[]> addMap,
                                     Map<String, ExcludedEntry[]> addExclMap,
                                     Map<String, String[]> removeMap,
                                     LookupState state) {
        String cur = lookupHost;
        while (cur != null && !cur.isEmpty()) {
            collectFromKey(suffix.isEmpty() ? cur : cur + suffix, targetHost, addMap, addExclMap, removeMap, state);
            // Entity wildcard support: e.g. miruro.cx -> miruro.*, vidara.so -> vidara.*>>
            int lastDot = cur.lastIndexOf('.');
            if (lastDot > 0) {
                String entity1 = cur.substring(0, lastDot + 1) + "*";
                collectFromKey(suffix.isEmpty() ? entity1 : entity1 + suffix, targetHost, addMap, addExclMap, removeMap, state);
                // Two-label public suffix support: e.g. google.co.uk -> google.*
                int prevDot = cur.lastIndexOf('.', lastDot - 1);
                if (prevDot > 0) {
                    String tld = cur.substring(lastDot + 1);
                    String sld = cur.substring(prevDot + 1, lastDot);
                    if (tld.length() <= 3 && sld.length() <= 3) {
                        String entity2 = cur.substring(0, prevDot + 1) + "*";
                        collectFromKey(suffix.isEmpty() ? entity2 : entity2 + suffix, targetHost, addMap, addExclMap, removeMap, state);
                    }
                }
            }
            int dot = cur.indexOf('.');
            cur = (dot > 0 && dot + 1 < cur.length()) ? cur.substring(dot + 1) : null;
        }
    }

    private static final class LookupState {
        LinkedHashSet<String> adds;
        Set<String> removes;
        boolean removeAll;
    }

    private static void collectFromKey(String key,
                                       String host,
                                       Map<String, String[]> addMap,
                                       Map<String, ExcludedEntry[]> addExclMap,
                                       Map<String, String[]> removeMap,
                                       LookupState state) {
        String[] direct = addMap.get(key);
        if (direct != null) {
            if (state.adds == null) {
                state.adds = new LinkedHashSet<>();
            }
            Collections.addAll(state.adds, direct);
        }
        ExcludedEntry[] conds = addExclMap.get(key);
        if (conds != null) {
            for (ExcludedEntry es : conds) {
                if (!es.isExcluded(host)) {
                    if (state.adds == null) {
                        state.adds = new LinkedHashSet<>();
                    }
                    state.adds.add(es.value);
                }
            }
        }
        String[] rem = removeMap.get(key);
        if (rem != null) {
            for (String r : rem) {
                if (r.isEmpty()) {
                    // Wildcard exception such as example.com#@#+js() disables all scriptlets on this domain
                    state.removeAll = true;
                } else {
                    if (state.removes == null) {
                        state.removes = new HashSet<>();
                    }
                    state.removes.add(r);
                }
            }
        }
    }

    private static boolean matchesDomain(String hostname, String domain) {
        if (domain.endsWith(".*")) {
            String prefix = domain.substring(0, domain.length() - 1); // includes trailing '.'
            int idx = hostname.indexOf(prefix);
            while (idx >= 0) {
                if (idx == 0 || hostname.charAt(idx - 1) == '.') {
                    int after = idx + prefix.length();
                    if (after < hostname.length()) {
                        return true;
                    }
                }
                idx = hostname.indexOf(prefix, idx + 1);
            }
            return false;
        }
        if (hostname.equals(domain)) {
            return true;
        }
        int diff = hostname.length() - domain.length();
        return diff > 0 && hostname.charAt(diff - 1) == '.' && hostname.endsWith(domain);
    }

    public static final class Builder {
        private final Map<String, List<String>> addMap = new HashMap<>();
        private final Map<String, List<ExcludedEntry>> addExclMap = new HashMap<>();
        private final Map<String, List<String>> removeMap = new HashMap<>();
        private int count = 0;

        private final Map<String, List<String>> scriptletAddMap = new HashMap<>();
        private final Map<String, List<ExcludedEntry>> scriptletAddExclMap = new HashMap<>();
        private final Map<String, List<String>> scriptletRemoveMap = new HashMap<>();
        private int scriptletCount = 0;

        private final Map<String, List<String>> inlineScriptAddMap = new HashMap<>();
        private final Map<String, List<ExcludedEntry>> inlineScriptAddExclMap = new HashMap<>();
        private final Map<String, List<String>> inlineScriptRemoveMap = new HashMap<>();
        private int inlineScriptCount = 0;

        /**
         * Parses a raw filter line and indexes it if it is:
         * <ul>
         *     <li>A domain-specific standard CSS cosmetic rule ({@code domain##selector}) or
         *         exception ({@code domain#@#selector})</li>
         *     <li>A domain-specific uBO scriptlet rule ({@code domain##+js(...)}) or exception
         *         ({@code domain#@#+js(...)})</li>
         *     <li>A domain-specific AdGuard scriptlet rule ({@code domain#%#//scriptlet(...)})
         *         or exception ({@code domain#@%#//scriptlet(...)})</li>
         *     <li>A domain-specific inline script HTML filter ({@code domain##^script:has-text(...)})
         *         or {@code rmnt, script, ...} scriptlet (including {@code domain>>} ancestor-frame rules)</li>
         * </ul>
         */
        public void acceptLine(String rawLine) {
            if (rawLine == null || rawLine.length() < 4) {
                return;
            }
            char first = rawLine.charAt(0);
            if (first == '!' || first == '[' || first == '#' || first == '@') {
                return;
            }
            if (rawLine.indexOf('$') >= 0 && rawLine.contains("popup") && rawLine.indexOf('#') < 0) {
                tryIndexPopupRule(rawLine);
                return;
            }
            if (first == '/' || first == '|') {
                return;
            }
            int hashIdx = rawLine.indexOf('#');
            if (hashIdx <= 0 || hashIdx + 2 >= rawLine.length()) {
                return;
            }

            boolean isRemove;
            boolean isAdGuardScriptlet = false;
            int bodyStart;
            char c1 = rawLine.charAt(hashIdx + 1);
            if (c1 == '#') {
                isRemove = false;
                bodyStart = hashIdx + 2;
            } else if (c1 == '@' && hashIdx + 2 < rawLine.length() && rawLine.charAt(hashIdx + 2) == '#') {
                isRemove = true;
                bodyStart = hashIdx + 3;
            } else if (c1 == '%' && hashIdx + 2 < rawLine.length() && rawLine.charAt(hashIdx + 2) == '#') {
                isRemove = false;
                isAdGuardScriptlet = true;
                bodyStart = hashIdx + 3;
            } else if (c1 == '@' && hashIdx + 3 < rawLine.length()
                    && rawLine.charAt(hashIdx + 2) == '%' && rawLine.charAt(hashIdx + 3) == '#') {
                isRemove = true;
                isAdGuardScriptlet = true;
                bodyStart = hashIdx + 4;
            } else {
                // Skip AdGuard #$#, #?#, #$?#, etc.
                return;
            }

            if (bodyStart >= rawLine.length()) {
                return;
            }
            String body = rawLine.substring(bodyStart).trim();
            if (body.isEmpty()) {
                return;
            }

            String domainSpec = rawLine.substring(0, hashIdx).trim();
            if (domainSpec.isEmpty()) {
                return;
            }

            // 1. AdGuard scriptlet: domain#%#//scriptlet('name', 'arg1', ...)
            if (isAdGuardScriptlet) {
                String canonical = parseAdGuardScriptlet(body);
                if (canonical == null) {
                    return;
                }
                if (!isRemove && isBlockedScriptletName(canonical)) {
                    return;
                }
                indexDomainRule(domainSpec, canonical, isRemove,
                        scriptletAddMap, scriptletAddExclMap, scriptletRemoveMap, RULE_KIND_SCRIPTLET);
                String rmntNeedle = extractRmntScriptNeedle(canonical);
                if (rmntNeedle != null) {
                    indexDomainRule(domainSpec, rmntNeedle, isRemove,
                            inlineScriptAddMap, inlineScriptAddExclMap, inlineScriptRemoveMap, RULE_KIND_INLINE_SCRIPT);
                }
                return;
            }

            // 2. uBO scriptlet: domain##+js(...) or domain#@#+js(...)
            if (body.startsWith("+js(") && body.endsWith(")")) {
                String inner = body.substring(4, body.length() - 1).trim();
                if (!isRemove && (inner.isEmpty() || isBlockedScriptletName(inner))) {
                    return;
                }
                indexDomainRule(domainSpec, inner, isRemove,
                        scriptletAddMap, scriptletAddExclMap, scriptletRemoveMap, RULE_KIND_SCRIPTLET);
                String rmntNeedle = extractRmntScriptNeedle(inner);
                if (rmntNeedle != null) {
                    indexDomainRule(domainSpec, rmntNeedle, isRemove,
                            inlineScriptAddMap, inlineScriptAddExclMap, inlineScriptRemoveMap, RULE_KIND_INLINE_SCRIPT);
                }
                return;
            }

            // 3. uBO HTML inline script filter: domain##^script:has-text(...) or domain##^script[...]:has-text(...)
            if (body.startsWith("^script")) {
                String needle = extractInlineScriptHasText(body);
                if (needle != null && !needle.isEmpty()) {
                    indexDomainRule(domainSpec, needle, isRemove,
                            inlineScriptAddMap, inlineScriptAddExclMap, inlineScriptRemoveMap, RULE_KIND_INLINE_SCRIPT);
                }
                return;
            }

            // 4. Standard CSS element-hiding rule
            if (body.startsWith("^") || body.startsWith("script:")
                    || body.indexOf('{') >= 0 || body.indexOf('}') >= 0) {
                return;
            }
            if ((body.indexOf(':') >= 0 || body.indexOf('^') >= 0)
                    && PROCEDURAL_CSS_PATTERN.matcher(body).find()) {
                return;
            }

            indexDomainRule(domainSpec, body, isRemove, addMap, addExclMap, removeMap, RULE_KIND_CSS);
        }

        private static final int RULE_KIND_CSS = 0;
        private static final int RULE_KIND_SCRIPTLET = 1;
        private static final int RULE_KIND_INLINE_SCRIPT = 2;

        private void indexDomainRule(String domainSpec,
                                     String value,
                                     boolean isRemove,
                                     Map<String, List<String>> targetAdd,
                                     Map<String, List<ExcludedEntry>> targetAddExcl,
                                     Map<String, List<String>> targetRemove,
                                     int ruleKind) {
            List<String> includes = null;
            List<String> excludes = null;
            int start = 0;
            int len = domainSpec.length();
            while (start <= len) {
                int comma = domainSpec.indexOf(',', start);
                String token = (comma == -1 ? domainSpec.substring(start) : domainSpec.substring(start, comma)).trim();
                start = (comma == -1) ? len + 1 : comma + 1;
                if (token.isEmpty()) {
                    continue;
                }
                boolean excl = token.charAt(0) == '~';
                if (excl) {
                    token = token.substring(1).trim();
                }
                // Support uBO ancestor-frame syntax: "vidara.*>>" applies to vidara.* AND its child iframes
                boolean ancestorScope = false;
                if (token.endsWith(">>")) {
                    ancestorScope = true;
                    token = token.substring(0, token.length() - 2).trim();
                }
                if (token.isEmpty() || token.indexOf('/') >= 0 || token.indexOf(' ') >= 0
                        || token.indexOf('>') >= 0 || token.indexOf('<') >= 0) {
                    continue;
                }
                int starIdx = token.indexOf('*');
                if (starIdx >= 0) {
                    // Only allow entity wildcards of the form "entity.*" (e.g. miruro.*, kaa.*, vidara.*, google.*)
                    if (starIdx != token.length() - 1 || starIdx < 2 || token.charAt(starIdx - 1) != '.') {
                        continue;
                    }
                }
                String lower = token.toLowerCase(Locale.ROOT);
                if (excl) {
                    if (excludes == null) {
                        excludes = new ArrayList<>(2);
                    }
                    excludes.add(lower);
                } else {
                    if (includes == null) {
                        includes = new ArrayList<>(2);
                    }
                    includes.add(lower);
                    if (ancestorScope) {
                        includes.add(lower + ">>");
                    }
                }
            }

            if (includes == null || includes.isEmpty()) {
                return;
            }

            if (isRemove) {
                for (String dom : includes) {
                    targetRemove.computeIfAbsent(dom, k -> new ArrayList<>(2)).add(value);
                }
            } else if (excludes == null || excludes.isEmpty()) {
                for (String dom : includes) {
                    targetAdd.computeIfAbsent(dom, k -> new ArrayList<>(2)).add(value);
                }
            } else {
                ExcludedEntry es = new ExcludedEntry(value, excludes.toArray(new String[0]));
                for (String dom : includes) {
                    targetAddExcl.computeIfAbsent(dom, k -> new ArrayList<>(2)).add(es);
                }
            }
            if (ruleKind == RULE_KIND_SCRIPTLET) {
                scriptletCount++;
            } else if (ruleKind == RULE_KIND_INLINE_SCRIPT) {
                inlineScriptCount++;
            } else {
                count++;
            }
        }

        private static String extractInlineScriptHasText(String body) {
            int htIdx = body.indexOf(":has-text(");
            if (htIdx < 0 || !body.endsWith(")")) {
                return null;
            }
            String prefix = body.substring(0, htIdx);
            // Allow ^script or ^script[attr...] (simple script tag selectors only)
            if (!prefix.equals("^script") && !prefix.startsWith("^script[")) {
                return null;
            }
            String needle = body.substring(htIdx + 10, body.length() - 1).trim();
            if (needle.isEmpty() || needle.contains("):has-text(") || needle.contains("):not(")) {
                return null;
            }
            return needle;
        }

        private static String extractRmntScriptNeedle(String canonicalParams) {
            String[] parts = canonicalParams.split("(?<!\\\\),\\s*", 4);
            if (parts.length != 3) {
                return null;
            }
            String name = parts[0].trim().toLowerCase(Locale.ROOT);
            if (name.endsWith(".js")) {
                name = name.substring(0, name.length() - 3);
            }
            if (!"rmnt".equals(name) && !"remove-node-text".equals(name)) {
                return null;
            }
            String nodeName = parts[1].trim().toLowerCase(Locale.ROOT);
            if (!"script".equals(nodeName)) {
                return null;
            }
            String needle = parts[2].trim().replace("\\,", ",");
            return needle.isEmpty() ? null : needle;
        }

        private static boolean isBlockedScriptletName(String canonicalParams) {
            int comma = canonicalParams.indexOf(',');
            String name = (comma == -1 ? canonicalParams : canonicalParams.substring(0, comma))
                    .trim().toLowerCase(Locale.ROOT);
            if (name.endsWith(".js")) {
                name = name.substring(0, name.length() - 3);
            }
            // Skip uBO/AdGuard trusted-* scriptlets (which are restricted to privileged lists)
            return name.isEmpty() || name.startsWith("trusted-");
        }

        /**
         * Parses an AdGuard scriptlet body such as {@code //scriptlet('set-constant', 'canRunAds', 'true')}
         * into canonical comma-separated uBO parameter format ({@code set-constant, canRunAds, true}).
         * Returns {@code ""} for empty {@code //scriptlet()} wildcard exceptions, or {@code null} if
         * not a valid AdGuard scriptlet directive (e.g. raw JS rules).
         */
        static String parseAdGuardScriptlet(String body) {
            if (!body.startsWith("//scriptlet(") || !body.endsWith(")")) {
                return null;
            }
            String inner = body.substring(12, body.length() - 1).trim();
            if (inner.isEmpty()) {
                return "";
            }
            List<String> args = new ArrayList<>(4);
            int i = 0;
            int n = inner.length();
            while (i < n) {
                while (i < n && (inner.charAt(i) == ' ' || inner.charAt(i) == '\t')) {
                    i++;
                }
                if (i >= n) {
                    break;
                }
                char quote = inner.charAt(i);
                if (quote != '\'' && quote != '"') {
                    return null;
                }
                i++;
                StringBuilder sb = new StringBuilder();
                boolean closed = false;
                while (i < n) {
                    char ch = inner.charAt(i++);
                    if (ch == '\\' && i < n) {
                        char next = inner.charAt(i++);
                        if (next == quote || next == '\\') {
                            sb.append(next);
                        } else {
                            sb.append('\\').append(next);
                        }
                    } else if (ch == quote) {
                        closed = true;
                        break;
                    } else {
                        sb.append(ch);
                    }
                }
                if (!closed) {
                    return null;
                }
                // Escape literal commas so ScriptletService's (?<!\\),\s* splitter preserves them
                args.add(sb.toString().replace(",", "\\,"));
                while (i < n && (inner.charAt(i) == ' ' || inner.charAt(i) == '\t')) {
                    i++;
                }
                if (i < n) {
                    if (inner.charAt(i) != ',') {
                        return null;
                    }
                    i++;
                }
            }
            if (args.isEmpty()) {
                return null;
            }
            return String.join(", ", args);
        }

        /**
         * Synthesizes an in-page {@code nowoif} popup guard for domain-scoped {@code $popup}
         * rules (e.g. {@code ://kaa.lt^$frame,popup,1p}, {@code *$popup,3p,domain=vipbox.*},
         * {@code ||bit.ly^$popup,domain=eurogamer.net}) so both {@code window.open} and
         * programmatic {@code <a target="_blank">.click()} popunders are blocked before a new tab opens.
         */
        private void tryIndexPopupRule(String rawLine) {
            String trimmed = rawLine.trim();
            if (trimmed.startsWith("@@")) {
                return;
            }
            int dollarIdx = trimmed.lastIndexOf('$');
            if (dollarIdx < 0 || dollarIdx + 1 >= trimmed.length()) {
                return;
            }
            String pattern = trimmed.substring(0, dollarIdx).trim();
            String optsStr = trimmed.substring(dollarIdx + 1).trim();
            if (optsStr.isEmpty()) {
                return;
            }
            boolean hasPopup = false;
            boolean is1p = false;
            boolean is3p = false;
            String domainSpec = null;
            for (String rawOpt : optsStr.split(",")) {
                String opt = rawOpt.trim();
                if (opt.isEmpty()) {
                    continue;
                }
                String low = opt.toLowerCase(Locale.ROOT);
                if ("badfilter".equals(low) || "~popup".equals(low)) {
                    return;
                }
                if ("popup".equals(low)) {
                    hasPopup = true;
                } else if ("1p".equals(low) || "first-party".equals(low) || "~3p".equals(low) || "~third-party".equals(low)) {
                    is1p = true;
                } else if ("3p".equals(low) || "third-party".equals(low) || "~1p".equals(low) || "~first-party".equals(low)) {
                    is3p = true;
                } else if (low.startsWith("domain=")) {
                    domainSpec = opt.substring(7).trim().replace('|', ',');
                } else if (low.startsWith("from=")) {
                    domainSpec = opt.substring(5).trim().replace('|', ',');
                }
            }
            if (!hasPopup) {
                return;
            }

            if (domainSpec != null && !domainSpec.isEmpty()) {
                String scriptlet;
                if (pattern.isEmpty() || "*".equals(pattern)) {
                    scriptlet = is3p ? "nowoif, __3P__" : "nowoif";
                } else {
                    String matcherArg = popupPatternToNowoifArg(pattern);
                    if (matcherArg == null) {
                        return;
                    }
                    scriptlet = "nowoif, " + matcherArg;
                }
                indexDomainRule(domainSpec, scriptlet, false,
                        scriptletAddMap, scriptletAddExclMap, scriptletRemoveMap, RULE_KIND_SCRIPTLET);
                return;
            }

            // 1p host-anchored popup rule without explicit domain=, e.g. "://kaa.lt^$frame,popup,1p"
            if (is1p) {
                String anchoredHost = extractAnchoredHost(pattern);
                if (anchoredHost != null) {
                    String escapedHost = escapeRegexLiteral(anchoredHost);
                    String scriptlet = "nowoif, /:\\/\\/([^\\/]*\\.)?" + escapedHost + "([\\/?#]|$)/i";
                    indexDomainRule(anchoredHost, scriptlet, false,
                            scriptletAddMap, scriptletAddExclMap, scriptletRemoveMap, RULE_KIND_SCRIPTLET);
                }
            }
        }

        private static String extractAnchoredHost(String pattern) {
            String rest = null;
            if (pattern.startsWith("||")) {
                rest = pattern.substring(2);
            } else if (pattern.startsWith("://")) {
                rest = pattern.substring(3);
            } else if (pattern.startsWith("|https://")) {
                rest = pattern.substring(9);
            } else if (pattern.startsWith("|http://")) {
                rest = pattern.substring(8);
            }
            if (rest == null || rest.isEmpty()) {
                return null;
            }
            int end = 0;
            while (end < rest.length()) {
                char c = rest.charAt(end);
                if (c == '^' || c == '/' || c == '?' || c == '#' || c == ':') {
                    break;
                }
                end++;
            }
            String host = rest.substring(0, end).toLowerCase(Locale.ROOT);
            if (host.length() < 4 || host.indexOf('.') <= 0 || host.indexOf('*') >= 0 || host.indexOf(' ') >= 0) {
                return null;
            }
            return host;
        }

        private static String popupPatternToNowoifArg(String pattern) {
            if (pattern.startsWith("/") && pattern.endsWith("/") && pattern.length() > 2) {
                // Avoid commas inside regex breaking scriptlet argument splitting
                return pattern.replace(",", "\\,");
            }
            String anchoredHost = extractAnchoredHost(pattern);
            if (anchoredHost != null && (pattern.endsWith(anchoredHost) || pattern.endsWith(anchoredHost + "^") || pattern.endsWith(anchoredHost + "/"))) {
                return "/:\\/\\/([^\\/]*\\.)?" + escapeRegexLiteral(anchoredHost) + "([\\/?#]|$)/i";
            }
            // Strip leading/trailing anchors for simple literal/wildcard URL patterns
            String clean = pattern;
            if (clean.startsWith("||")) {
                clean = clean.substring(2);
            } else if (clean.startsWith("|")) {
                clean = clean.substring(1);
            }
            if (clean.endsWith("^")) {
                clean = clean.substring(0, clean.length() - 1);
            }
            if (clean.length() < 3 || clean.indexOf('*') >= 0 || clean.indexOf('^') >= 0) {
                return null;
            }
            return clean.replace(",", "\\,");
        }

        private static String escapeRegexLiteral(String s) {
            StringBuilder sb = new StringBuilder(s.length() + 8);
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (".*+?^${}()|[]\\/".indexOf(c) >= 0) {
                    sb.append('\\');
                }
                sb.append(c);
            }
            return sb.toString();
        }

        public DomainCosmeticIndex build() {
            if (count == 0 && scriptletCount == 0 && inlineScriptCount == 0) {
                return EMPTY;
            }
            return new DomainCosmeticIndex(
                    compactStringMap(addMap),
                    compactExclMap(addExclMap),
                    compactStringMap(removeMap),
                    count,
                    compactStringMap(scriptletAddMap),
                    compactExclMap(scriptletAddExclMap),
                    compactStringMap(scriptletRemoveMap),
                    scriptletCount,
                    compactStringMap(inlineScriptAddMap),
                    compactExclMap(inlineScriptAddExclMap),
                    compactStringMap(inlineScriptRemoveMap),
                    inlineScriptCount);
        }

        private static Map<String, String[]> compactStringMap(Map<String, List<String>> src) {
            if (src.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<String, String[]> out = new HashMap<>(src.size() * 4 / 3 + 1);
            for (Map.Entry<String, List<String>> e : src.entrySet()) {
                List<String> list = e.getValue();
                if (list.size() > 1) {
                    LinkedHashSet<String> dedup = new LinkedHashSet<>(list);
                    out.put(e.getKey(), dedup.toArray(new String[0]));
                } else {
                    out.put(e.getKey(), list.toArray(new String[0]));
                }
            }
            return out;
        }

        private static Map<String, ExcludedEntry[]> compactExclMap(Map<String, List<ExcludedEntry>> src) {
            if (src.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<String, ExcludedEntry[]> out = new HashMap<>(src.size() * 4 / 3 + 1);
            for (Map.Entry<String, List<ExcludedEntry>> e : src.entrySet()) {
                out.put(e.getKey(), e.getValue().toArray(new ExcludedEntry[0]));
            }
            return out;
        }
    }
}
