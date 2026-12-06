/*
 * Copyright 2020 eBlocker Open Source UG (haftungsbeschraenkt)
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
package org.eblocker.server.icap.filter.easylist;

import org.eblocker.server.icap.filter.Filter;
import org.eblocker.server.icap.filter.FilterLineParser;
import org.eblocker.server.icap.filter.FilterPriority;
import org.eblocker.server.icap.filter.FilterType;
import org.eblocker.server.icap.filter.url.StringMatchType;
import org.eblocker.server.icap.filter.url.UrlFilterFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class EasyListLineParser implements FilterLineParser {

    public static final Logger log = LoggerFactory.getLogger(EasyListLineParser.class);

    // Matches a single option token name (optionally negated with ~, optionally with =value)
    private static final Pattern OPTION_TOKEN_NAME = Pattern.compile("~?[a-zA-Z0-9_][a-zA-Z0-9_-]*");

    // Value-bearing options whose values may legitimately contain '$' (e.g. regexes) or spaces/commas
    private static final Set<String> VALUE_OPTIONS = Set.of(
            "domain", "from", "to", "denyallow", "method", "csp", "redirect", "redirect-rule",
            "removeparam", "queryprune", "replace", "header", "responseheader", "cookie", "stealth",
            "urlskip", "permissions", "ipaddress", "uritransform", "referrerpolicy",
            "app", "reason", "rewrite", "sitekey", "path", "jsonprune", "xmlprune", "hls", "mp4"
    );

    // Options that alter/narrow request/response semantics in ways an ICAP URL blocker cannot safely approximate.
    // Any rule containing one of these MUST be dropped (fail-closed) rather than broadened.
    private static final Set<String> FAIL_CLOSED_OPTIONS = Set.of(
            "redirect-rule", "header", "responseheader", "replace", "cookie",
            "stealth", "urlskip", "permissions", "ipaddress", "cname", "inline-script",
            "inline-font", "strict1p", "strict3p", "jsonprune", "xmlprune", "uritransform",
            "referrerpolicy", "network", "app", "hls", "mp4", "reason", "rewrite",
            "sitekey", "path", "popunder", "specifichide", "shide"
    );

    // Cosmetic-only exception modifiers: must NOT turn an @@ rule into a network-wide allow rule
    private static final Set<String> COSMETIC_ONLY_OPTIONS = Set.of(
            "elemhide", "ehide", "generichide", "ghide", "genericblock", "specifichide", "shide"
    );

    // Unsupported positive resource-type options (ignored if combined with supported positive types,
    // dropped if they are the ONLY positive resource types on the rule).
    private static final Set<String> UNSUPPORTED_TYPE_OPTIONS = Set.of(
            "popunder", "webrtc", "websocket"
    );

    private static final Pattern COSMETIC_SEPARATOR_PATTERN = Pattern.compile(
            "#@?#\\^|#@?\\?#|#@?\\$\\?#|#@?\\$#|#@?%#|#@?#"
    );

    private static final Pattern ADGUARD_HTML_PATTERN = Pattern.compile(
            "^[^/$]*\\$@?\\$.+"
    );

    private String definition;
    private EasyListRuleType ruleType;
    private String[] ruleGroups;
    private String domain;
    private String matchString;
    private boolean useRegex;
    private boolean domainOnly;
    private boolean matchAllUrl;

    protected String[] options = new String[]{};

    private final List<String> referrerDomainWhiteList = new ArrayList<>();
    private final List<String> referrerDomainBlackList = new ArrayList<>();
    private final List<String> targetDomainWhiteList = new ArrayList<>();
    private final List<String> targetDomainBlackList = new ArrayList<>();
    private final List<String> matchingMethods = new ArrayList<>();
    private final List<String> nonMatchingMethods = new ArrayList<>();

    protected FilterType type;
    private final Map<BooleanOption, Boolean> booleanOptions = new EnumMap<>(BooleanOption.class);

    private String contentSecurityPolicies;
    private Boolean matchCase;
    private boolean important;
    private boolean badfilter;
    private boolean allowDocument;
    private String redirectResource;
    private boolean removeParam;
    private String removeParamValue;

    private boolean hasPositiveSupportedType;
    private boolean hasPositiveUnsupportedType;
    private boolean hasCosmeticOption;
    private boolean hasNetworkOption;
    private boolean unsupportedRule;
    private String rawOptionsString;
    private String definitionWithoutOptions;

    public EasyListLineParser() {
    }

    @Override
    public Filter parseLine(String definition) {
        this.definition = definition;
        return doParse();
    }

    private Filter doParse() {
        if (definition == null) {
            return null;
        }
        String trimmed = definition.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        this.definition = trimmed;

        // Fast skip comments, preprocessor lines, titles, and hash comments (e.g. hosts-style '# comment')
        if (trimmed.startsWith("!") || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return null;
        }
        if (trimmed.startsWith("#") && !trimmed.startsWith("##") && !trimmed.startsWith("#@#")
                && !trimmed.startsWith("#?#") && !trimmed.startsWith("#$#") && !trimmed.startsWith("#%#")) {
            return null;
        }

        // Skip ALL cosmetic, extended CSS, scriptlet, and HTML filtering rules BEFORE option parsing
        if (isCosmeticOrHtmlRule(trimmed)) {
            return null;
        }

        // Split URL pattern and $options safely (respecting regex rules /.../$options and value options)
        definitionWithoutOptions = trimmed;
        int optionDollarIdx = findOptionDollarIndex(trimmed);
        if (optionDollarIdx >= 0) {
            rawOptionsString = trimmed.substring(optionDollarIdx + 1);
            List<String> parsedOptionList = splitOptions(rawOptionsString);
            if (!parsedOptionList.isEmpty()) {
                options = parsedOptionList.toArray(new String[0]);
                parseOptions();
                if (unsupportedRule) {
                    return null;
                }
                definitionWithoutOptions = trimmed.substring(0, optionDollarIdx);
            }
        }

        // If the rule ONLY carried cosmetic-only options (e.g. @@||github.com^$generichide),
        // do NOT create a network filter (otherwise it whitelists all network requests on github.com!).
        if (hasCosmeticOption && !hasNetworkOption && !allowDocument && contentSecurityPolicies == null && !badfilter) {
            log.debug("Ignoring cosmetic-only EasyList exception rule in network parser: [{}]", definition);
            return null;
        }
        if (removeParam && hasCosmeticOption) {
            log.debug("Dropping invalid $removeparam rule combined with cosmetic option: [{}]", definition);
            return null;
        }

        // If the rule specified positive resource types and ALL of them were unsupported
        // (e.g. $popup, $websocket, $webrtc alone), drop the rule (fail closed).
        if (hasPositiveUnsupportedType && !hasPositiveSupportedType && !allowDocument) {
            log.debug("Dropping rule with only unsupported resource type options: [{}]", definition);
            return null;
        }

        // Handle rules whose pattern part is empty or '*' (e.g. "$script,domain=example.com" or "$removeparam=utm_source")
        boolean isWildcardOrEmptyPattern = definitionWithoutOptions.isEmpty()
                || definitionWithoutOptions.equals("*")
                || definitionWithoutOptions.equals("@@")
                || definitionWithoutOptions.equals("@@*");

        if (isWildcardOrEmptyPattern) {
            boolean isException = definitionWithoutOptions.startsWith("@@");
            // Only allow empty/wildcard URL patterns when strictly scoped by domain=/from=/to=,
            // csp, or a non-empty $removeparam=value (or @@$removeparam exception).
            // Never allow unconstrained "*", "*$document", or bare "$removeparam"!
            boolean hasDomainConstraint = !referrerDomainWhiteList.isEmpty()
                    || !targetDomainWhiteList.isEmpty()
                    || contentSecurityPolicies != null
                    || (removeParam && (isException || (removeParamValue != null && !removeParamValue.isEmpty())));
            if (!hasDomainConstraint) {
                log.warn("Ignoring unconstrained empty/wildcard EASYLIST rule: [{}]", definition);
                return null;
            }
            type = isException ? FilterType.PASS : FilterType.BLOCK;
            ruleType = isException ? EasyListRuleType.EXCEPTION : EasyListRuleType.BLOCKING;
            matchAllUrl = true;
            matchString = "";
        } else {
            for (EasyListRuleType easyListRuleType : EasyListRuleType.values()) {
                Matcher matcher = easyListRuleType.matcher(definitionWithoutOptions);
                if (matcher.matches()) {
                    ruleType = easyListRuleType;
                    ruleGroups = new String[matcher.groupCount()];
                    for (int i = 0; i < ruleGroups.length; i++) {
                        ruleGroups[i] = matcher.group(i + 1);
                    }
                    break;
                }
            }

            if (ruleType == null) {
                log.warn("Found EASYLIST definition of unknown format, ignoring this line: [{}]", definition);
                return null;
            }

            switch (ruleType) {
                case COMMENT:
                case TITLE:
                case ELEMENT_HIDE:
                case ELEMENT_NOHIDE:
                    return null;
                default:
                    break;
            }

            type = ruleType.getType();
            normalizeMatchString();

            if (!domainOnly && (matchString == null || matchString.isEmpty())) {
                boolean hasDomainConstraint = !referrerDomainWhiteList.isEmpty()
                        || !targetDomainWhiteList.isEmpty()
                        || contentSecurityPolicies != null
                        || (removeParam && (type == FilterType.PASS || (removeParamValue != null && !removeParamValue.isEmpty())));
                if (!hasDomainConstraint) {
                    log.warn("Ignoring EASYLIST rule with empty match string: [{}]", definition);
                    return null;
                }
                matchAllUrl = true;
            }
        }

        StringMatchType matchType;
        if (matchAllUrl) {
            matchType = StringMatchType.CONTAINS;
        } else if (domainOnly) {
            matchType = StringMatchType.DOMAIN;
        } else if (useRegex) {
            matchString = ruleType.getRegexPrefix() + matchString + ruleType.getRegexPostfix();
            matchType = StringMatchType.REGEX;
        } else {
            matchType = ruleType.getSubstringMatchType();
        }

        FilterPriority priority = computePriority();
        String badfilterTarget = badfilter ? buildBadfilterTarget() : null;

        UrlFilterFactory filterFactory = UrlFilterFactory.getInstance()
                .setPriority(priority)
                .setDefinition(definition)
                .setDomain(domain)
                .setStringMatchType(matchType)
                .setMatchString(matchString)
                .setType(type)
                .setReferrerDomainWhiteList(referrerDomainWhiteList)
                .setReferrerDomainBlackList(referrerDomainBlackList)
                .setTargetDomainWhiteList(targetDomainWhiteList)
                .setTargetDomainBlackList(targetDomainBlackList)
                .setThirdParty(booleanOptions.get(BooleanOption.THIRD_PARTY))
                .setDocument(booleanOptions.get(BooleanOption.DOCUMENT))
                .setImage(booleanOptions.get(BooleanOption.IMAGE))
                .setScript(booleanOptions.get(BooleanOption.SCRIPT))
                .setStylesheet(booleanOptions.get(BooleanOption.STYLESHEET))
                .setSubDocument(booleanOptions.get(BooleanOption.SUB_DOCUMENT))
                .setXmlHttpRequest(booleanOptions.get(BooleanOption.XML_HTTP_REQUEST))
                .setFont(booleanOptions.get(BooleanOption.FONT))
                .setMedia(booleanOptions.get(BooleanOption.MEDIA))
                .setObject(booleanOptions.get(BooleanOption.OBJECT))
                .setPing(booleanOptions.get(BooleanOption.PING))
                .setPopup(booleanOptions.get(BooleanOption.POPUP))
                .setOther(booleanOptions.get(BooleanOption.OTHER))
                .setContentSecurityPolicies(contentSecurityPolicies)
                .setMatchCase(matchCase)
                .setImportant(important ? Boolean.TRUE : null)
                .setBadfilter(badfilter ? Boolean.TRUE : null)
                .setBadfilterTarget(badfilterTarget)
                .setAllowDocument(allowDocument ? Boolean.TRUE : null)
                .setMatchAllUrl(matchAllUrl ? Boolean.TRUE : null)
                .setMatchingMethods(matchingMethods)
                .setNonMatchingMethods(nonMatchingMethods)
                .setRedirectResource(redirectResource)
                .setRemoveParam(removeParam ? Boolean.TRUE : null)
                .setRemoveParamValue(removeParam ? removeParamValue : null);

        return filterFactory.build();
    }

    private FilterPriority computePriority() {
        if (type == FilterType.PASS) {
            return important ? FilterPriority.HIGHEST : ruleType.getPriority();
        }
        return important ? FilterPriority.HIGH : ruleType.getPriority();
    }

    private String buildBadfilterTarget() {
        List<String> remaining = new ArrayList<>();
        for (String opt : options) {
            String lower = opt.trim().toLowerCase(Locale.ROOT);
            if (!"badfilter".equals(lower)) {
                remaining.add(opt.trim());
            }
        }
        if (remaining.isEmpty()) {
            return definitionWithoutOptions;
        }
        return definitionWithoutOptions + "$" + String.join(",", remaining);
    }

    private static boolean isCosmeticOrHtmlRule(String line) {
        if (line.startsWith("##") || line.startsWith("#@#") || line.startsWith("#?#")
                || line.startsWith("#@?#") || line.startsWith("#$#") || line.startsWith("#@$#")
                || line.startsWith("#%#") || line.startsWith("#@%#") || line.startsWith("$$")
                || line.startsWith("$@$")) {
            return true;
        }
        // Network rules starting with anchors or explicit regexes are never cosmetic rules
        if (line.startsWith("||") || line.startsWith("@@") || line.startsWith("|")
                || line.startsWith("http://") || line.startsWith("https://")) {
            return false;
        }
        // Check for cosmetic separators outside of URLs/regexes
        Matcher m = COSMETIC_SEPARATOR_PATTERN.matcher(line);
        if (m.find()) {
            String prefix = line.substring(0, m.start());
            // A valid cosmetic domain prefix never contains "://" and never starts with "/" unless regex domain /.../#
            if (!prefix.contains("://") && !prefix.contains("?") && !prefix.contains("&") && !prefix.contains("=")) {
                if (prefix.isEmpty() || isValidCosmeticDomainPrefix(prefix)) {
                    return true;
                }
            }
        }
        // Check AdGuard HTML filtering rules: domain$$tag[...] or domain$@$tag[...]
        if (ADGUARD_HTML_PATTERN.matcher(line).matches()) {
            int idx = line.indexOf('$');
            String prefix = line.substring(0, idx);
            if (prefix.isEmpty() || isValidCosmeticDomainPrefix(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidCosmeticDomainPrefix(String prefix) {
        // Allows domain lists like "example.com,~sub.example.com,google.*" or "[...]" extended modifiers
        if (prefix.startsWith("[") && prefix.endsWith("]")) {
            return true;
        }
        if (prefix.startsWith("/") && prefix.endsWith("/") && prefix.length() > 2) {
            return true;
        }
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '.' || c == '-' || c == '_' || c == ',' || c == '~' || c == '*' || c == ' ')) {
                return false;
            }
        }
        return true;
    }

    /**
     * Finds the index of the '$' that separates the URL pattern from the filter options,
     * or returns -1 if the line has no options section.
     */
    private static int findOptionDollarIndex(String line) {
        if (!line.contains("$")) {
            return -1;
        }

        // Case 1: Explicit regex rule (/regex/ or @@/regex/ or /regex/$options)
        int regexStart = -1;
        if (line.startsWith("/")) {
            regexStart = 0;
        } else if (line.startsWith("@@/")) {
            regexStart = 2;
        }
        if (regexStart >= 0) {
            int closingSlash = findClosingRegexSlash(line, regexStart + 1);
            if (closingSlash > regexStart + 1) {
                if (closingSlash == line.length() - 1) {
                    return -1; // Regex rule with no options
                }
                if (line.charAt(closingSlash + 1) == '$') {
                    return closingSlash + 1; // Regex rule with options
                }
            }
        }

        // Case 2: Non-regex rule. Check if an earlier '$' begins a valid option list containing a
        // value-bearing option whose value itself might contain '$' (e.g. $doc,removeparam=/^foo$/i).
        int searchFrom = 0;
        while (searchFrom < line.length()) {
            int idx = line.indexOf('$', searchFrom);
            if (idx < 0) {
                break;
            }
            String candidate = line.substring(idx + 1);
            if (!candidate.isEmpty()) {
                List<String> tokens = splitOptions(candidate);
                if (!tokens.isEmpty() && containsValueOption(tokens) && allLookLikeOptions(tokens)) {
                    return idx;
                }
            }
            searchFrom = idx + 1;
        }

        // Case 3: Standard rightmost '$'
        int lastDollar = line.lastIndexOf('$');
        if (lastDollar >= 0) {
            String candidate = line.substring(lastDollar + 1);
            if (!candidate.isEmpty()) {
                List<String> tokens = splitOptions(candidate);
                if (!tokens.isEmpty() && allLookLikeOptions(tokens)) {
                    return lastDollar;
                }
            }
        }
        return -1;
    }

    private static int findClosingRegexSlash(String s, int fromIndex) {
        boolean escaped = false;
        boolean inCharClass = false;
        for (int i = fromIndex; i < s.length(); i++) {
            char c = s.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '[') {
                inCharClass = true;
                continue;
            }
            if (c == ']' && inCharClass) {
                inCharClass = false;
                continue;
            }
            if (c == '/' && !inCharClass) {
                return i;
            }
        }
        return -1;
    }

    private static boolean containsValueOption(List<String> tokens) {
        for (String token : tokens) {
            int eq = token.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = token.substring(0, eq).toLowerCase(Locale.ROOT);
            if (name.startsWith("~")) {
                name = name.substring(1);
            }
            if (VALUE_OPTIONS.contains(name)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> splitOptions(String rawOptions) {
        List<String> result = new ArrayList<>();
        if (rawOptions == null || rawOptions.isEmpty()) {
            return result;
        }
        StringBuilder current = new StringBuilder();
        boolean escaped = false;
        boolean inRegex = false;
        int len = rawOptions.length();
        for (int i = 0; i < len; i++) {
            char c = rawOptions.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\') {
                current.append(c);
                escaped = true;
                continue;
            }
            if (c == '/') {
                // Toggle regex mode when '/' appears right after '=' or '~/' (e.g. removeparam=/.../)
                int curLen = current.length();
                if (!inRegex && curLen > 0 && (current.charAt(curLen - 1) == '='
                        || (curLen > 1 && current.charAt(curLen - 1) == '~' && current.charAt(curLen - 2) == '='))) {
                    inRegex = true;
                } else if (inRegex) {
                    inRegex = false;
                }
                current.append(c);
                continue;
            }
            if (c == ',' && !inRegex) {
                String tok = current.toString().trim();
                if (!tok.isEmpty()) {
                    result.add(tok);
                }
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        String last = current.toString().trim();
        if (!last.isEmpty()) {
            result.add(last);
        }
        return result;
    }

    private static boolean allLookLikeOptions(List<String> tokens) {
        for (String token : tokens) {
            if (token.isEmpty()) {
                return false;
            }
            int eq = token.indexOf('=');
            String name = eq >= 0 ? token.substring(0, eq) : token;
            if (!OPTION_TOKEN_NAME.matcher(name).matches()) {
                return false;
            }
            // Reject URL-like path fragments such as "$file/analytics." (no '=' and contains '/' or '.')
            if (eq < 0 && (token.contains("/") || token.contains("."))) {
                return false;
            }
        }
        return true;
    }

    private void normalizeMatchString() {
        matchString = ruleGroups[0];

        final boolean isRegex = ruleType.isExplicitRegularExpression();

        if (!isRegex) {
            // Strip redundant leading/trailing wildcards according to EasyList/uBO rules
            while (matchString.endsWith("*")) {
                matchString = matchString.substring(0, matchString.length() - 1);
            }
            if (ruleType == EasyListRuleType.BLOCKING || ruleType == EasyListRuleType.EXCEPTION
                    || ruleType == EasyListRuleType.BLOCKING_END || ruleType == EasyListRuleType.EXCEPTION_END) {
                while (matchString.startsWith("*")) {
                    matchString = matchString.substring(1);
                }
            }
        }

        if (matchString.isEmpty()) {
            return;
        }

        // Check if rule requires regex compilation
        if (!isRegex && (matchString.startsWith("|") || matchString.contains("^") || matchString.contains("*"))) {
            useRegex = true;
        }

        // Check domain-only fast path BEFORE escaping: ||domain.tld^ or ||domain.tld^|
        if (!isRegex && matchString.startsWith("|")) {
            String afterPipe = matchString.substring(1);
            domain = EasyListLineParserUtils.findDomain(afterPipe);
            if (domain != null) {
                domain = domain.toLowerCase(Locale.ROOT);
                if (domain.contains("*")) {
                    // Wildcard in domain (e.g. ||google.*/gen_204?): cannot bucket by exact domain
                    domain = null;
                }
            } else {
                log.debug("Found no hostname in BEGIN or EXACT rule in filter {} with definition {}", matchString, definition);
            }
            if (domain != null
                    && ruleType != EasyListRuleType.BLOCKING_EXACT
                    && ruleType != EasyListRuleType.EXCEPTION_EXACT
                    && afterPipe.equalsIgnoreCase(domain + "^")) {
                matchString = null;
                domainOnly = true;
                return;
            }
        }

        if (useRegex && !isRegex) {
            boolean hasDomainAnchor = matchString.startsWith("|");
            String body = hasDomainAnchor ? matchString.substring(1) : matchString;
            String escaped = escapeForEasyListRegex(body);
            if (hasDomainAnchor) {
                // Match http://, https://, ws://, wss:// with optional subdomains
                matchString = "(?:https?|wss?)://(?:[a-zA-Z0-9_-]+\\.)*" + escaped;
            } else {
                matchString = escaped;
            }
        }
    }

    /**
     * Converts a non-regex EasyList wildcard pattern into a safe Java regex,
     * escaping all regex metacharacters while translating '*' and '^'.
     */
    private static String escapeForEasyListRegex(String pattern) {
        StringBuilder sb = new StringBuilder(pattern.length() + 16);
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            switch (c) {
                case '*':
                    sb.append(".*");
                    break;
                case '^':
                    sb.append("(?:[^a-zA-Z0-9_.%-]|$)");
                    break;
                case '\\':
                case '.':
                case '?':
                case '+':
                case '(':
                case ')':
                case '[':
                case ']':
                case '{':
                case '}':
                case '$':
                case '|':
                    sb.append('\\').append(c);
                    break;
                default:
                    sb.append(c);
                    break;
            }
        }
        return sb.toString();
    }

    private void parseOptions() {
        for (String rawOption : options) {
            String option = rawOption.trim();
            if (option.isEmpty()) {
                continue;
            }

            boolean negated = option.startsWith("~");
            String unnegated = negated ? option.substring(1) : option;
            int eq = unnegated.indexOf('=');
            String name = (eq >= 0 ? unnegated.substring(0, eq) : unnegated).toLowerCase(Locale.ROOT);
            String value = eq >= 0 ? unnegated.substring(eq + 1) : null;

            // Harmless no-op/cosmetic hint options on network rules
            if ("collapse".equals(name) || "_".equals(name) || "noop".equals(name)) {
                continue;
            }

            // Cosmetic-only exception modifiers
            if (COSMETIC_ONLY_OPTIONS.contains(name)) {
                if (negated) {
                    markUnsupported(option);
                    return;
                }
                hasCosmeticOption = true;
                continue;
            }

            // Fail-closed options (removeparam, header, replace, cookie, stealth, redirect-rule, etc.)
            if (FAIL_CLOSED_OPTIONS.contains(name)) {
                markUnsupported(option);
                return;
            }

            // Domain / initiator / target / method value options
            if ("domain".equals(name) || "from".equals(name)) {
                if (negated || value == null || value.isEmpty()) {
                    markUnsupported(option);
                    return;
                }
                parseDomainList(value, referrerDomainWhiteList, referrerDomainBlackList);
                continue;
            }
            if ("to".equals(name)) {
                if (negated || value == null || value.isEmpty()) {
                    markUnsupported(option);
                    return;
                }
                parseDomainList(value, targetDomainWhiteList, targetDomainBlackList);
                continue;
            }
            if ("denyallow".equals(name)) {
                if (negated || value == null || value.isEmpty()) {
                    markUnsupported(option);
                    return;
                }
                // denyallow=a.com|b.com excludes target hosts matching a.com or b.com
                String[] parts = value.split("\\|");
                for (String p : parts) {
                    String d = p.trim();
                    if (!d.isEmpty() && !d.startsWith("~")) {
                        targetDomainBlackList.add(d);
                    }
                }
                continue;
            }
            if ("method".equals(name)) {
                if (negated || value == null || value.isEmpty()) {
                    markUnsupported(option);
                    return;
                }
                String[] parts = value.split("\\|");
                for (String p : parts) {
                    String m = p.trim().toLowerCase(Locale.ROOT);
                    if (m.isEmpty()) {
                        continue;
                    }
                    if (m.startsWith("~")) {
                        nonMatchingMethods.add(m.substring(1));
                    } else {
                        matchingMethods.add(m);
                    }
                }
                continue;
            }
            if ("csp".equals(name)) {
                if (negated || value == null || value.isEmpty()) {
                    // Bare $csp exception without value is CSP-only; do not turn into network allow-all
                    markUnsupported(option);
                    return;
                }
                contentSecurityPolicies = value;
                continue;
            }
            if ("redirect".equals(name)) {
                if (negated || value == null || value.isEmpty() || "none".equalsIgnoreCase(value)) {
                    markUnsupported(option);
                    return;
                }
                redirectResource = value;
                hasNetworkOption = true;
                continue;
            }
            if ("empty".equals(name)) {
                if (negated) {
                    markUnsupported(option);
                    return;
                }
                redirectResource = "empty";
                hasNetworkOption = true;
                continue;
            }
            if ("removeparam".equals(name) || "queryprune".equals(name)) {
                if (negated || removeParam || contentSecurityPolicies != null || redirectResource != null) {
                    markUnsupported(option);
                    return;
                }
                String unescaped = org.eblocker.server.icap.filter.url.QueryParamFilterIndex.unescapeRemoveParamValue(value);
                if (!org.eblocker.server.icap.filter.url.QueryParamFilterIndex.isValidRemoveParamValue(unescaped)) {
                    markUnsupported(option);
                    return;
                }
                removeParam = true;
                removeParamValue = unescaped;
                hasNetworkOption = true;
                continue;
            }

            // Behavioral modifiers
            if ("match-case".equals(name)) {
                matchCase = !negated;
                continue;
            }
            if ("important".equals(name)) {
                if (negated) {
                    markUnsupported(option);
                    return;
                }
                important = true;
                continue;
            }
            if ("badfilter".equals(name)) {
                if (negated) {
                    markUnsupported(option);
                    return;
                }
                badfilter = true;
                continue;
            }
            if ("all".equals(name)) {
                if (negated) {
                    markUnsupported(option);
                    return;
                }
                allowDocument = true;
                hasNetworkOption = true;
                continue;
            }

            // Party options (3p / third-party / 1p / first-party)
            if ("third-party".equals(name) || "3p".equals(name)) {
                booleanOptions.put(BooleanOption.THIRD_PARTY, !negated);
                hasNetworkOption = true;
                continue;
            }
            if ("first-party".equals(name) || "1p".equals(name)) {
                booleanOptions.put(BooleanOption.THIRD_PARTY, negated);
                hasNetworkOption = true;
                continue;
            }

            // Unsupported positive resource-type options (popup, webrtc, websocket)
            if (UNSUPPORTED_TYPE_OPTIONS.contains(name)) {
                if (!negated) {
                    hasPositiveUnsupportedType = true;
                }
                // Negated (~popup, ~websocket, ~webrtc) is always satisfied for normal HTTP requests
                continue;
            }

            // Supported resource-type options & modern aliases
            BooleanOption mapped = mapResourceTypeOption(name);
            if (mapped != null) {
                booleanOptions.put(mapped, !negated);
                hasNetworkOption = true;
                if (!negated) {
                    hasPositiveSupportedType = true;
                    if (mapped == BooleanOption.DOCUMENT) {
                        allowDocument = true;
                    }
                }
                continue;
            }

            // Unknown option: fail closed!
            markUnsupported(option);
            return;
        }
    }

    private void markUnsupported(String option) {
        log.debug("EASYLIST option {} unsupported, dropping rule: {}", option, definition);
        unsupportedRule = true;
    }

    private static void parseDomainList(String value, List<String> whiteList, List<String> blackList) {
        // Split on '|' outside regexes /.../
        int start = 0;
        boolean inRegex = false;
        boolean escaped = false;
        for (int i = 0; i <= value.length(); i++) {
            char c = i < value.length() ? value.charAt(i) : '|';
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '/') {
                inRegex = !inRegex;
                continue;
            }
            if (c == '|' && !inRegex) {
                String entry = value.substring(start, i).trim();
                if (!entry.isEmpty()) {
                    if (entry.startsWith("~")) {
                        String dom = entry.substring(1).trim();
                        if (!dom.isEmpty()) {
                            blackList.add(dom);
                        }
                    } else {
                        whiteList.add(entry);
                    }
                }
                start = i + 1;
            }
        }
    }

    private static BooleanOption mapResourceTypeOption(String name) {
        switch (name) {
            case "document":
            case "doc":
                return BooleanOption.DOCUMENT;
            case "subdocument":
            case "frame":
                return BooleanOption.SUB_DOCUMENT;
            case "script":
                return BooleanOption.SCRIPT;
            case "image":
                return BooleanOption.IMAGE;
            case "stylesheet":
            case "css":
                return BooleanOption.STYLESHEET;
            case "xmlhttprequest":
            case "xhr":
                return BooleanOption.XML_HTTP_REQUEST;
            case "font":
                return BooleanOption.FONT;
            case "media":
                return BooleanOption.MEDIA;
            case "object":
            case "object-subrequest":
                return BooleanOption.OBJECT;
            case "ping":
            case "beacon":
                return BooleanOption.PING;
            case "popup":
                return BooleanOption.POPUP;
            case "other":
                return BooleanOption.OTHER;
            default:
                return null;
        }
    }

    @Override
    public String toString() {
        StringBuilder s = new StringBuilder();
        s.append("EasyListRule ==> [\n");
        s.append("  type     : ").append(ruleType).append("\n");
        s.append("  filter   : ").append(definition).append("\n");
        s.append("  domain : ").append(domain).append("\n");
        s.append("]");
        return s.toString();
    }

    private enum BooleanOption {
        THIRD_PARTY("third-party"),
        SCRIPT("script"),
        IMAGE("image"),
        STYLESHEET("stylesheet"),
        OBJECT("object"),
        XML_HTTP_REQUEST("xmlhttprequest"),
        SUB_DOCUMENT("subdocument"),
        PING("ping"),
        POPUP("popup"),
        DOCUMENT("document"),
        OTHER("other"),
        MEDIA("media"),
        FONT("font");

        private final String option;

        BooleanOption(String option) {
            this.option = option;
        }

        String option() {
            return option;
        }
    }
}
