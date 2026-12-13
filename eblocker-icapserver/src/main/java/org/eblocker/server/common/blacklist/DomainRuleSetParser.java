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
package org.eblocker.server.common.blacklist;

import com.google.common.net.InetAddresses;
import org.eblocker.server.common.blacklist.DomainRule.ClientMatcher;
import org.eblocker.server.common.blacklist.DomainRule.MatchKind;
import org.eblocker.server.common.blocker.Format;
import org.eblocker.server.common.blocker.parser.EtcHostsParser;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.net.IDN;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Parses AdGuard Home, Pi-hole, EasyList/ABP, /etc/hosts, plain/wildcard domains,
 * Dnsmasq, Unbound, RPZ, and Regex filter lists into domain-level {@link DomainRule}s.
 * <p>
 * Designed to run exclusively at the DNS / SNI / Host domain-blocking layer without
 * requiring an HTTPS MITM certificate.
 */
public final class DomainRuleSetParser {

    private static final Set<String> PREPROC_TRUE = Set.of(
            "true",
            "adguard",
            "adguard_dns",
            "ublock",
            "ext_ublock"
    );

    private static final Set<String> PREPROC_FALSE = Set.of(
            "false",
            "env_mobile",
            "env_firefox",
            "env_safari",
            "env_edge",
            "env_mv3",
            "ext_abp",
            "ext_ubol",
            "ext_devbuild",
            "cap_html_filtering",
            "cap_user_stylesheet",
            "cap_ipaddress",
            "adguard_app_android",
            "adguard_app_ios",
            "adguard_app_mac",
            "adguard_app_windows",
            "adguard_ext_android_cb",
            "adguard_ext_chromium",
            "adguard_ext_edge",
            "adguard_ext_firefox",
            "adguard_ext_opera",
            "adguard_ext_safari"
    );

    private static final Pattern UNBOUND_LOCAL_ZONE = Pattern.compile(
            "^local-zone:\\s+\"?([^\"\\s]+?)\"?\\s+(always_nxdomain|always_null|always_refuse|redirect|static|deny|refuse|inform_deny)(?:\\s|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern UNBOUND_LOCAL_DATA = Pattern.compile(
            "^local-data:\\s+\"([^\"]+)\"",
            Pattern.CASE_INSENSITIVE);

    private static final Set<String> RPZ_BLOCK_IPS = Set.of("0.0.0.0", "127.0.0.1", "::", "::1");

    private DomainRuleSetParser() {
    }

    /**
     * Parses raw filter lines under the requested {@link Format}, applying {@code !#if} preprocessing
     * and {@code $badfilter} cancellation.
     */
    @Nonnull
    public static List<DomainRule> parse(@Nonnull Stream<String> lines, @Nonnull Format format) {
        List<DomainRule> parsed = new ArrayList<>();
        Set<String> badfilters = new HashSet<>();
        DnsPreprocessor preprocessor = new DnsPreprocessor();

        lines.forEach(rawLine -> {
            if (!preprocessor.shouldProcessLine(rawLine)) {
                return;
            }
            List<DomainRule> lineRules = parseLine(rawLine, format);
            for (DomainRule rule : lineRules) {
                if (rule.isBadfilter()) {
                    badfilters.add(rule.badfilterKey());
                } else {
                    parsed.add(rule);
                }
            }
        });

        if (badfilters.isEmpty()) {
            return parsed;
        }

        List<DomainRule> filtered = new ArrayList<>(parsed.size());
        for (DomainRule rule : parsed) {
            if (!badfilters.contains(rule.badfilterKey())) {
                filtered.add(rule);
            }
        }
        return filtered;
    }

    @Nonnull
    public static List<DomainRule> parseLine(@Nullable String rawLine, @Nonnull Format format) {
        if (rawLine == null) {
            return Collections.emptyList();
        }
        String line = stripBom(rawLine).trim();
        if (line.isEmpty()) {
            return Collections.emptyList();
        }

        if (isCommentOrHeader(line, format)) {
            return Collections.emptyList();
        }

        switch (format) {
            case ETC_HOSTS:
                return parseHostsLine(line);
            case DNSMASQ:
                return parseDnsmasqLine(line);
            case UNBOUND:
                return parseUnboundLine(line);
            case RPZ:
                return parseRpzLine(line);
            case REGEX:
                return parseRegexFormatLine(line);
            case SQUID_ACL:
                return parseSquidAclLine(line);
            case DOMAINS:
                return parseDomainsLine(line);
            case EASYLIST:
                return parseAdblockLine(line, false);
            case AUTO:
                return parseAutoLine(line);
            default:
                return Collections.emptyList();
        }
    }

    private static List<DomainRule> parseAutoLine(String line) {
        // 1. Dnsmasq
        if (startsWithIgnoreCase(line, "address=/")
                || startsWithIgnoreCase(line, "local=/")
                || startsWithIgnoreCase(line, "server=/")) {
            return parseDnsmasqLine(line);
        }
        // 2. Unbound
        if (startsWithIgnoreCase(line, "local-zone:") || startsWithIgnoreCase(line, "local-data:")) {
            return parseUnboundLine(line);
        }
        // 3. Hosts line (IPv4 or IPv6 at start)
        List<DomainRule> hostsRules = parseHostsLine(line);
        if (!hostsRules.isEmpty()) {
            return hostsRules;
        }
        // 4. RPZ line
        if (looksLikeRpzLine(line)) {
            List<DomainRule> rpzRules = parseRpzLine(line);
            if (!rpzRules.isEmpty()) {
                return rpzRules;
            }
        }
        // 5. Adblock / EasyList / Regex / Wildcard / Plain Domain
        return parseAdblockLine(line, false);
    }

    private static boolean isCommentOrHeader(String line, Format format) {
        if (line.startsWith("!") || line.startsWith("[Adblock")) {
            return true;
        }
        if (line.startsWith("#")) {
            // Cosmetic / scriptlet rules like ##.ad, #@#.ad, #?#, #$#, #%# are ignored cleanly
            return true;
        }
        if (format == Format.RPZ && (line.startsWith(";") || line.startsWith("$") || line.startsWith("@"))) {
            return true;
        }
        return false;
    }

    private static List<DomainRule> parseHostsLine(String line) {
        List<DomainRule> rules = new ArrayList<>();
        EtcHostsParser.parseLine(line).forEach(host -> {
            String normalized = normalizeDomain(host, false);
            if (normalized != null && isValidDomain(normalized, false)) {
                rules.add(simpleRule(false, MatchKind.EXACT, normalized));
            }
        });
        return rules;
    }

    private static List<DomainRule> parseSquidAclLine(String line) {
        String cleaned = stripInlineHashComment(line).trim();
        if (cleaned.isEmpty()) {
            return Collections.emptyList();
        }
        boolean subtree = cleaned.startsWith(".");
        String domain = normalizeDomain(subtree ? cleaned.substring(1) : cleaned, false);
        if (domain == null || !isValidDomain(domain, false)) {
            return Collections.emptyList();
        }
        return Collections.singletonList(simpleRule(false, MatchKind.SUBTREE, domain));
    }

    private static List<DomainRule> parseDomainsLine(String line) {
        String cleaned = stripInlineHashComment(line).trim();
        if (cleaned.isEmpty()) {
            return Collections.emptyList();
        }
        if (cleaned.startsWith("@@") || cleaned.startsWith("||") || cleaned.startsWith("/")) {
            return parseAdblockLine(cleaned, false);
        }
        if (cleaned.startsWith("*.")) {
            String base = normalizeDomain(cleaned.substring(2), false);
            if (base != null && isValidDomain(base, true)) {
                return Collections.singletonList(simpleRule(false, MatchKind.WILDCARD_SUBDOMAIN, base));
            }
            return Collections.emptyList();
        }
        if (cleaned.indexOf('*') >= 0) {
            String norm = normalizeWildcard(cleaned);
            if (norm != null) {
                return Collections.singletonList(simpleRule(false, MatchKind.PATTERN_WILDCARD, norm));
            }
            return Collections.emptyList();
        }
        boolean subtree = cleaned.startsWith(".");
        String domain = normalizeDomain(subtree ? cleaned.substring(1) : cleaned, false);
        if (domain == null || !isValidDomain(domain, false)) {
            return Collections.emptyList();
        }
        return Collections.singletonList(simpleRule(false, subtree ? MatchKind.SUBTREE : MatchKind.EXACT, domain));
    }

    private static List<DomainRule> parseDnsmasqLine(String line) {
        String cleaned = stripInlineHashComment(line).trim();
        if (cleaned.isEmpty()) {
            return Collections.emptyList();
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        boolean isServer = lower.startsWith("server=/");
        if (!lower.startsWith("address=/") && !lower.startsWith("local=/") && !isServer) {
            return Collections.emptyList();
        }

        int firstSlash = cleaned.indexOf('/');
        int lastSlash = cleaned.lastIndexOf('/');
        if (firstSlash < 0 || lastSlash <= firstSlash) {
            return Collections.emptyList();
        }

        String target = cleaned.substring(lastSlash + 1).trim();
        if (!target.isEmpty()) {
            if (isServer) {
                // server=/domain/8.8.8.8 or server=/domain/# means upstream forwarding, NOT blocking
                return Collections.emptyList();
            }
            if (!"#".equals(target) && !RPZ_BLOCK_IPS.contains(target)) {
                // address=/domain/1.2.3.4 custom redirect -> not a block rule
                return Collections.emptyList();
            }
        }

        String middle = cleaned.substring(firstSlash + 1, lastSlash);
        String[] parts = middle.split("/");
        List<DomainRule> rules = new ArrayList<>();
        for (String part : parts) {
            String candidate = part.trim();
            if (candidate.startsWith(".")) {
                candidate = candidate.substring(1);
            }
            String domain = normalizeDomain(candidate, false);
            if (domain != null && isValidDomain(domain, true)) {
                rules.add(simpleRule(false, MatchKind.SUBTREE, domain));
            }
        }
        return rules;
    }

    private static List<DomainRule> parseUnboundLine(String line) {
        String cleaned = stripInlineHashComment(line).trim();
        Matcher zoneMatcher = UNBOUND_LOCAL_ZONE.matcher(cleaned);
        if (zoneMatcher.find()) {
            String domain = normalizeDomain(zoneMatcher.group(1), false);
            if (domain != null && isValidDomain(domain, true)) {
                return Collections.singletonList(simpleRule(false, MatchKind.SUBTREE, domain));
            }
            return Collections.emptyList();
        }

        Matcher dataMatcher = UNBOUND_LOCAL_DATA.matcher(cleaned);
        if (dataMatcher.find()) {
            String inner = dataMatcher.group(1).trim();
            return parseRpzTokens(inner.split("\\s+"));
        }
        return Collections.emptyList();
    }

    private static boolean looksLikeRpzLine(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return lower.contains(" cname ") || lower.contains("\tcname\t")
                || lower.contains(" a 0.0.0.0") || lower.contains(" a 127.0.0.1")
                || lower.contains(" aaaa ::");
    }

    private static List<DomainRule> parseRpzLine(String line) {
        int semi = line.indexOf(';');
        String cleaned = (semi >= 0 ? line.substring(0, semi) : line).trim();
        cleaned = stripInlineHashComment(cleaned).trim();
        if (cleaned.isEmpty()) {
            return Collections.emptyList();
        }
        return parseRpzTokens(cleaned.split("\\s+"));
    }

    private static List<DomainRule> parseRpzTokens(String[] tokens) {
        if (tokens.length < 3) {
            return Collections.emptyList();
        }
        String owner = tokens[0].trim();
        int idx = 1;
        // Skip optional TTL (numeric) and optional IN class
        if (idx < tokens.length && isAllDigits(tokens[idx])) {
            idx++;
        }
        if (idx < tokens.length && "IN".equalsIgnoreCase(tokens[idx])) {
            idx++;
        }
        if (idx + 1 >= tokens.length) {
            return Collections.emptyList();
        }
        String rrType = tokens[idx].toUpperCase(Locale.ROOT);
        String rdata = tokens[idx + 1].trim();

        boolean isBlock = false;
        if ("CNAME".equals(rrType) && (".".equals(rdata) || "*.".equals(rdata))) {
            isBlock = true;
        } else if (("A".equals(rrType) || "AAAA".equals(rrType)) && RPZ_BLOCK_IPS.contains(rdata)) {
            isBlock = true;
        }
        if (!isBlock) {
            return Collections.emptyList();
        }

        boolean wildcardSubdomain = owner.startsWith("*.");
        String candidate = wildcardSubdomain ? owner.substring(2) : owner;
        String domain = normalizeDomain(candidate, false);
        if (domain == null || !isValidDomain(domain, false)) {
            return Collections.emptyList();
        }
        return Collections.singletonList(simpleRule(false,
                wildcardSubdomain ? MatchKind.WILDCARD_SUBDOMAIN : MatchKind.EXACT,
                domain));
    }

    private static List<DomainRule> parseRegexFormatLine(String line) {
        boolean exception = false;
        String rest = line;
        if (rest.startsWith("@@")) {
            exception = true;
            rest = rest.substring(2).trim();
        }
        if (rest.startsWith("/")) {
            return parseAdblockLine(line, true);
        }
        // Raw Pi-hole style regex (strip inline # comment only if preceded by whitespace)
        int spComment = rest.indexOf(" #");
        if (spComment >= 0) {
            rest = rest.substring(0, spComment).trim();
        }
        if (rest.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            Pattern.compile(rest, Pattern.CASE_INSENSITIVE);
            return Collections.singletonList(new DomainRule(exception, MatchKind.REGEX, rest,
                    false, false, Collections.emptyList(), Collections.emptyList()));
        } catch (PatternSyntaxException e) {
            return Collections.emptyList();
        }
    }

    private static List<DomainRule> parseAdblockLine(String line, boolean allowPathRegex) {
        // Ignore any cosmetic/element-hiding/scriptlet rule
        if (containsCosmeticSeparator(line)) {
            return Collections.emptyList();
        }

        String work = line;
        boolean exception = false;
        if (work.startsWith("@@")) {
            exception = true;
            work = work.substring(2).trim();
        }
        if (work.isEmpty()) {
            return Collections.emptyList();
        }

        // Handle regex rules carefully so '$' inside /.../ is not treated as modifier delimiter
        if (work.startsWith("/")) {
            return parseAdblockRegexRule(work, exception, !allowPathRegex);
        }

        // Split pattern and $modifiers (outside regex)
        String patternPart = work;
        String modifierPart = null;
        int dollarIdx = findUnescapedDollar(work);
        if (dollarIdx >= 0) {
            patternPart = work.substring(0, dollarIdx).trim();
            modifierPart = work.substring(dollarIdx + 1).trim();
        }

        ParsedModifiers modifiers = ParsedModifiers.parse(modifierPart);
        if (modifiers == null || (exception && modifiers.dnsRewriteBlock)) {
            // Unsupported HTTP-only modifier, non-sinkhole dnsrewrite, or malformed modifier -> skip rule
            return Collections.emptyList();
        }

        // Strip trailing inline comment on bare domain lines without modifiers (only if space + #)
        if (modifierPart == null) {
            int hashSpace = patternPart.indexOf(" #");
            if (hashSpace >= 0) {
                patternPart = patternPart.substring(0, hashSpace).trim();
            }
        }

        if (patternPart.isEmpty()) {
            return Collections.emptyList();
        }

        // Catch-all rules: *, ||*^, ||*
        if ("*".equals(patternPart) || "||*^".equals(patternPart) || "||*".equals(patternPart)) {
            return Collections.singletonList(new DomainRule(
                    exception, MatchKind.ANY, "*",
                    modifiers.important, modifiers.badfilter,
                    modifiers.denyAllowDomains, modifiers.clientMatchers));
        }

        // Canonical exact serialization: |example.com|
        if (patternPart.startsWith("|") && !patternPart.startsWith("||") && patternPart.endsWith("|") && patternPart.length() > 2) {
            String inner = patternPart.substring(1, patternPart.length() - 1);
            if (!inner.contains("://") && !inner.contains("/")) {
                String domain = normalizeDomain(inner, false);
                if (domain != null && isValidDomain(domain, false)) {
                    return Collections.singletonList(new DomainRule(
                            exception, MatchKind.EXACT, domain,
                            modifiers.important, modifiers.badfilter,
                            modifiers.denyAllowDomains, modifiers.clientMatchers));
                }
            }
        }

        boolean anchoredSubtree = false;
        boolean anchoredExact = false;

        if (patternPart.startsWith("||")) {
            anchoredSubtree = true;
            patternPart = patternPart.substring(2);
        } else if (startsWithIgnoreCase(patternPart, "|http://")) {
            anchoredExact = true;
            patternPart = patternPart.substring("|http://".length());
        } else if (startsWithIgnoreCase(patternPart, "|https://")) {
            anchoredExact = true;
            patternPart = patternPart.substring("|https://".length());
        } else if (startsWithIgnoreCase(patternPart, "http://")) {
            anchoredExact = true;
            patternPart = patternPart.substring("http://".length());
        } else if (startsWithIgnoreCase(patternPart, "https://")) {
            anchoredExact = true;
            patternPart = patternPart.substring("https://".length());
        } else if (patternPart.startsWith("://")) {
            if (patternPart.endsWith(".") && patternPart.indexOf('/', 3) < 0 && patternPart.indexOf('?', 3) < 0) {
                String prefix = normalizeDomain(patternPart.substring(3), false);
                if (prefix != null && isValidDomain(prefix, true) && prefix.indexOf('.') < 0) {
                    return Collections.singletonList(new DomainRule(
                            exception, MatchKind.REGEX, "^" + Pattern.quote(prefix) + "\\.",
                            modifiers.important, modifiers.badfilter,
                            modifiers.denyAllowDomains, modifiers.clientMatchers));
                }
                return Collections.emptyList();
            }
            if (!(patternPart.endsWith("^") || patternPart.endsWith("^|"))) {
                return Collections.emptyList();
            }
            anchoredExact = true;
            patternPart = patternPart.substring(3);
        } else if (patternPart.startsWith("|")) {
            if (!(patternPart.endsWith("^") || patternPart.endsWith("^|") || patternPart.endsWith("|"))
                    || patternPart.contains("://")) {
                return Collections.emptyList();
            }
            anchoredExact = true;
            patternPart = patternPart.substring(1);
        }

        boolean hadCaretEnd = patternPart.endsWith("^") || patternPart.endsWith("^|");
        // Strip trailing anchors ^, ^|, |, or single trailing / when there is no path
        if (patternPart.endsWith("|")) {
            patternPart = patternPart.substring(0, patternPart.length() - 1);
        }
        if (patternPart.endsWith("^")) {
            patternPart = patternPart.substring(0, patternPart.length() - 1);
        }
        boolean hadTrailingSlash = patternPart.endsWith("/");
        if (hadTrailingSlash) {
            if (!anchoredSubtree && !anchoredExact) {
                return Collections.emptyList();
            }
            patternPart = patternPart.substring(0, patternPart.length() - 1);
        }

        // Subdomain-suffix wildcard like -events-collector.spot.im^ in AdGuard DNS Filter
        if (hadCaretEnd && patternPart.startsWith("-") && patternPart.indexOf('.') > 0) {
            String afterFirstDot = patternPart.substring(patternPart.indexOf('.') + 1);
            String normRoot = normalizeDomain(afterFirstDot, false);
            if (normRoot != null && isValidDomain(normRoot, false)) {
                patternPart = "*" + patternPart;
            } else {
                return Collections.emptyList();
            }
        }

        // If any path separator, query, fragment, or extra '^' remains -> URL/path rule, NOT domain-safe!
        if (patternPart.isEmpty()
                || patternPart.indexOf('/') >= 0
                || patternPart.indexOf('?') >= 0
                || patternPart.indexOf('#') >= 0
                || patternPart.indexOf('^') >= 0
                || patternPart.indexOf('=') >= 0
                || patternPart.indexOf('&') >= 0) {
            return Collections.emptyList();
        }

        // Strip optional :port (only if digits after ':')
        int colonIdx = patternPart.indexOf(':');
        if (colonIdx > 0) {
            String portStr = patternPart.substring(colonIdx + 1);
            if (isAllDigits(portStr)) {
                patternPart = patternPart.substring(0, colonIdx);
            } else {
                return Collections.emptyList();
            }
        }

        if (patternPart.isEmpty()) {
            return Collections.emptyList();
        }

        // Wildcard handling
        if (patternPart.indexOf('*') >= 0) {
            if (!anchoredSubtree && !anchoredExact && patternPart.startsWith("*.") && patternPart.indexOf('*', 2) < 0) {
                String base = normalizeDomain(patternPart.substring(2), false);
                if (base != null && isValidDomain(base, true)) {
                    return Collections.singletonList(new DomainRule(
                            exception, MatchKind.WILDCARD_SUBDOMAIN, base,
                            modifiers.important, modifiers.badfilter,
                            modifiers.denyAllowDomains, modifiers.clientMatchers));
                }
                return Collections.emptyList();
            }
            if (anchoredSubtree && patternPart.startsWith("*.") && patternPart.indexOf('*', 2) < 0) {
                String base = normalizeDomain(patternPart.substring(2), false);
                if (base != null && isValidDomain(base, true)) {
                    return Collections.singletonList(new DomainRule(
                            exception, MatchKind.WILDCARD_SUBDOMAIN, base,
                            modifiers.important, modifiers.badfilter,
                            modifiers.denyAllowDomains, modifiers.clientMatchers));
                }
                return Collections.emptyList();
            }
            String normWildcard = normalizeWildcard(patternPart);
            if (normWildcard != null) {
                if (anchoredSubtree && !normWildcard.startsWith("*")) {
                    // ||ad-*.example.com^ should also match sub.ad-1.example.com
                    normWildcard = "*" + normWildcard;
                }
                return Collections.singletonList(new DomainRule(
                        exception, MatchKind.PATTERN_WILDCARD, normWildcard,
                        modifiers.important, modifiers.badfilter,
                        modifiers.denyAllowDomains, modifiers.clientMatchers));
            }
            return Collections.emptyList();
        }

        // Leading dot (.example.com) -> subtree
        boolean leadingDot = patternPart.startsWith(".");
        if (leadingDot) {
            patternPart = patternPart.substring(1);
            anchoredSubtree = true;
        }
        boolean hadTrailingDot = patternPart.endsWith(".");

        String domain = normalizeDomain(patternPart, false);
        if (domain == null || !isValidDomain(domain, anchoredSubtree)) {
            return Collections.emptyList();
        }
        if (domain.endsWith("_")) {
            return Collections.emptyList();
        }

        // Reject single-label URL fragments like .120x600., .468x60/, .160x600_
        if (leadingDot && domain.indexOf('.') < 0) {
            return Collections.emptyList();
        }

        // ||prefix. with trailing dot and no other dot (e.g. ||admulti.) matches prefix.<any-tld>
        if (anchoredSubtree && hadTrailingDot && domain.indexOf('.') < 0) {
            return Collections.singletonList(new DomainRule(
                    exception, MatchKind.REGEX, "(?:^|\\.)" + Pattern.quote(domain) + "\\.",
                    modifiers.important, modifiers.badfilter,
                    modifiers.denyAllowDomains, modifiers.clientMatchers));
        }

        // In bare plain domain mode (without || or leading .), require at least one dot so stray words don't match TLDs
        if (!anchoredSubtree && !anchoredExact && domain.indexOf('.') < 0) {
            return Collections.emptyList();
        }

        MatchKind kind = anchoredSubtree ? MatchKind.SUBTREE : MatchKind.EXACT;
        return Collections.singletonList(new DomainRule(
                exception, kind, domain,
                modifiers.important, modifiers.badfilter,
                modifiers.denyAllowDomains, modifiers.clientMatchers));
    }

    private static List<DomainRule> parseAdblockRegexRule(String work, boolean exception, boolean skipUrlPathRegex) {
        int closingSlash = findClosingRegexSlash(work);
        if (closingSlash <= 1) {
            // Might be a URL path rule like /ads/banner.js without closing slash -> skip!
            return Collections.emptyList();
        }

        String regex = work.substring(1, closingSlash);
        String tail = work.substring(closingSlash + 1).trim();

        String modifierPart = null;
        if (!tail.isEmpty()) {
            if (!tail.startsWith("$")) {
                // Not a pure /regex/ rule (e.g. /ads/banner.js with more path after second '/') -> skip!
                return Collections.emptyList();
            }
            modifierPart = tail.substring(1).trim();
        }

        ParsedModifiers modifiers = ParsedModifiers.parse(modifierPart);
        if (modifiers == null) {
            return Collections.emptyList();
        }

        // In EasyList/AUTO mode, skip browser URL-path regexes that require slashes or schemes
        if (skipUrlPathRegex && (regex.contains("\\/") || regex.contains("://") || regex.startsWith("http"))) {
            return Collections.emptyList();
        }

        try {
            Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException e) {
            return Collections.emptyList();
        }

        return Collections.singletonList(new DomainRule(
                exception, MatchKind.REGEX, regex,
                modifiers.important, modifiers.badfilter,
                modifiers.denyAllowDomains, modifiers.clientMatchers));
    }

    private static int findClosingRegexSlash(String s) {
        boolean escaped = false;
        boolean inCharClass = false;
        for (int i = 1; i < s.length(); i++) {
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

    private static int findUnescapedDollar(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '$') {
                return i;
            }
        }
        return -1;
    }

    private static boolean containsCosmeticSeparator(String line) {
        return line.contains("##")
                || line.contains("#@#")
                || line.contains("#?#")
                || line.contains("#$#")
                || line.contains("#@$#")
                || line.contains("#%#")
                || line.contains("#@%#")
                || line.contains("$$")
                || line.contains("$@$");
    }

    private static DomainRule simpleRule(boolean exception, MatchKind kind, String pattern) {
        return new DomainRule(exception, kind, pattern, false, false, Collections.emptyList(), Collections.emptyList());
    }

    @Nullable
    public static String normalizeDomain(@Nullable String raw, boolean allowWildcardChars) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        while (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty() || s.length() > 253) {
            return null;
        }
        if (!allowWildcardChars && !isAscii(s)) {
            try {
                s = IDN.toASCII(s, IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return s;
    }

    @Nullable
    private static String normalizeWildcard(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || s.length() > 253) {
            return null;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '*')) {
                return null;
            }
        }
        if (s.contains("..") || s.endsWith(".")) {
            return null;
        }
        return s;
    }

    static boolean isValidDomain(@Nullable String domain, boolean allowSingleLabel) {
        if (domain == null || domain.isEmpty() || domain.length() > 253) {
            return false;
        }
        if (domain.startsWith(".") || domain.endsWith(".") || domain.contains("..")) {
            return false;
        }
        if (InetAddresses.isInetAddress(domain)) {
            return false;
        }
        String[] labels = domain.split("\\.");
        if (!allowSingleLabel && labels.length < 2) {
            return false;
        }
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63) {
                return false;
            }
            if (label.startsWith("-") || label.endsWith("-")) {
                return false;
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
                if (!ok) {
                    return false;
                }
            }
        }
        // Reject pure numeric TLD (e.g., partial IP)
        String lastLabel = labels[labels.length - 1];
        return !isAllDigits(lastLabel);
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) >= 128) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAllDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static String stripBom(String s) {
        return (!s.isEmpty() && s.charAt(0) == '\uFEFF') ? s.substring(1) : s;
    }

    private static String stripInlineHashComment(String s) {
        int idx = s.indexOf('#');
        return idx >= 0 ? s.substring(0, idx) : s;
    }

    private static boolean startsWithIgnoreCase(String s, String prefix) {
        return s.length() >= prefix.length()
                && s.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static final class ParsedModifiers {
        final boolean important;
        final boolean badfilter;
        final boolean dnsRewriteBlock;
        final List<String> denyAllowDomains;
        final List<ClientMatcher> clientMatchers;

        private ParsedModifiers(boolean important,
                                boolean badfilter,
                                boolean dnsRewriteBlock,
                                List<String> denyAllowDomains,
                                List<ClientMatcher> clientMatchers) {
            this.important = important;
            this.badfilter = badfilter;
            this.dnsRewriteBlock = dnsRewriteBlock;
            this.denyAllowDomains = denyAllowDomains;
            this.clientMatchers = clientMatchers;
        }

        @Nullable
        static ParsedModifiers parse(@Nullable String modifierPart) {
            if (modifierPart == null || modifierPart.isEmpty()) {
                return new ParsedModifiers(false, false, false, Collections.emptyList(), Collections.emptyList());
            }

            boolean important = false;
            boolean badfilter = false;
            boolean dnsRewriteBlock = false;
            Set<String> denyAllow = new LinkedHashSet<>();
            List<ClientMatcher> clients = new ArrayList<>();

            List<String> tokens = splitEscaped(modifierPart, ',');
            for (String rawToken : tokens) {
                String token = rawToken.trim();
                if (token.isEmpty()) {
                    continue;
                }
                int eq = token.indexOf('=');
                String name = (eq >= 0 ? token.substring(0, eq) : token).trim().toLowerCase(Locale.ROOT);
                String value = eq >= 0 ? token.substring(eq + 1).trim() : null;

                switch (name) {
                    case "important":
                        if (value != null) {
                            return null;
                        }
                        important = true;
                        break;
                    case "badfilter":
                        if (value != null) {
                            return null;
                        }
                        badfilter = true;
                        break;
                    case "all":
                    case "doc":
                    case "document":
                        if (value != null) {
                            return null;
                        }
                        // Domain-wide blocking modifiers; valid in DNS/domain-only mode
                        break;
                    case "dnsrewrite":
                        if (!isBlockingDnsRewriteValue(value)) {
                            return null;
                        }
                        dnsRewriteBlock = true;
                        break;
                    case "denyallow":
                        if (value == null || value.isEmpty()) {
                            return null;
                        }
                        for (String part : splitEscaped(value, '|')) {
                            String trimmedPart = part.trim();
                            if (trimmedPart.contains("*") || trimmedPart.contains("_")) {
                                // Ignore human explanatory comment notes (e.g. Dandelion Sprout) rather than dropping the block rule
                                continue;
                            }
                            String d = normalizeDomain(trimmedPart, false);
                            if (d == null || !isValidDomain(d, true)) {
                                return null;
                            }
                            denyAllow.add(d);
                        }
                        break;
                    case "client":
                        if (value == null || value.isEmpty()) {
                            return null;
                        }
                        for (String part : splitEscaped(value, '|')) {
                            ClientMatcher matcher = ClientMatcher.parse(part);
                            if (matcher == null) {
                                return null;
                            }
                            clients.add(matcher);
                        }
                        break;
                    default:
                        // Any HTTP/browser/record-specific modifier not listed above causes the rule
                        // to be ignored (AdGuard DNS spec) to avoid false positives.
                        return null;
                }
            }

            return new ParsedModifiers(
                    important,
                    badfilter,
                    dnsRewriteBlock,
                    denyAllow.isEmpty() ? Collections.emptyList() : new ArrayList<>(denyAllow),
                    clients.isEmpty() ? Collections.emptyList() : clients);
        }

        private static boolean isBlockingDnsRewriteValue(@Nullable String value) {
            if (value == null || value.isEmpty()) {
                return false;
            }
            String v = value.trim().toLowerCase(Locale.ROOT);
            if ("refused".equals(v) || "nxdomain".equals(v) || "servfail".equals(v)
                    || "ad-block.dns.adguard.com".equals(v)
                    || "0.0.0.0".equals(v) || "127.0.0.1".equals(v)
                    || "::".equals(v) || "::1".equals(v)) {
                return true;
            }
            String[] parts = v.split(";", -1);
            if (parts.length >= 1 && ("refused".equals(parts[0]) || "nxdomain".equals(parts[0]) || "servfail".equals(parts[0]))) {
                return true;
            }
            if (parts.length == 3 && "noerror".equals(parts[0])) {
                String rrType = parts[1].trim();
                String rrVal = parts[2].trim();
                return ("a".equals(rrType) && ("0.0.0.0".equals(rrVal) || "127.0.0.1".equals(rrVal)))
                        || ("aaaa".equals(rrType) && ("::".equals(rrVal) || "::1".equals(rrVal)));
            }
            return false;
        }

        private static List<String> splitEscaped(String s, char delimiter) {
            List<String> parts = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            boolean escaped = false;
            boolean inSingleQuote = false;
            boolean inDoubleQuote = false;

            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (escaped) {
                    current.append('\\').append(c);
                    escaped = false;
                    continue;
                }
                if (c == '\\') {
                    escaped = true;
                    continue;
                }
                if (c == '\'' && !inDoubleQuote) {
                    inSingleQuote = !inSingleQuote;
                    current.append(c);
                    continue;
                }
                if (c == '"' && !inSingleQuote) {
                    inDoubleQuote = !inDoubleQuote;
                    current.append(c);
                    continue;
                }
                if (c == delimiter && !inSingleQuote && !inDoubleQuote) {
                    parts.add(current.toString());
                    current.setLength(0);
                    continue;
                }
                current.append(c);
            }
            if (escaped) {
                current.append('\\');
            }
            parts.add(current.toString());
            return parts;
        }
    }

    static final class DnsPreprocessor {
        private static final class Frame {
            final boolean parentActive;
            boolean currentBranchActive;
            boolean elseSeen;

            Frame(boolean parentActive, boolean conditionMet) {
                this.parentActive = parentActive;
                this.currentBranchActive = parentActive && conditionMet;
            }
        }

        private final Deque<Frame> stack = new ArrayDeque<>();

        boolean shouldProcessLine(String rawLine) {
            if (rawLine == null) {
                return false;
            }
            String trimmed = stripBom(rawLine).trim();
            if (trimmed.startsWith("!#")) {
                if (trimmed.startsWith("!#if ") || trimmed.startsWith("!#if\t")) {
                    String expr = trimmed.substring(4).trim();
                    boolean parentActive = isActive();
                    boolean cond = parentActive && evaluateCondition(expr);
                    stack.push(new Frame(parentActive, cond));
                    return false;
                }
                if (trimmed.equals("!#else")) {
                    if (!stack.isEmpty()) {
                        Frame top = stack.peek();
                        if (!top.elseSeen) {
                            top.elseSeen = true;
                            top.currentBranchActive = top.parentActive && !top.currentBranchActive;
                        } else {
                            top.currentBranchActive = false;
                        }
                    }
                    return false;
                }
                if (trimmed.equals("!#endif")) {
                    if (!stack.isEmpty()) {
                        stack.pop();
                    }
                    return false;
                }
                return false;
            }
            return isActive();
        }

        boolean isActive() {
            return stack.isEmpty() || stack.peek().currentBranchActive;
        }

        static boolean evaluateCondition(String expression) {
            if (expression == null || expression.isBlank()) {
                return false;
            }
            return new ExprParser(expression).parseOr();
        }

        private static final class ExprParser {
            private final String input;
            private int pos;

            ExprParser(String input) {
                this.input = input;
            }

            private void skipWhitespace() {
                while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
                    pos++;
                }
            }

            boolean parseOr() {
                boolean left = parseAnd();
                while (true) {
                    skipWhitespace();
                    if (pos + 1 < input.length() && input.charAt(pos) == '|' && input.charAt(pos + 1) == '|') {
                        pos += 2;
                        boolean right = parseAnd();
                        left = left || right;
                    } else {
                        break;
                    }
                }
                return left;
            }

            boolean parseAnd() {
                boolean left = parseUnary();
                while (true) {
                    skipWhitespace();
                    if (pos + 1 < input.length() && input.charAt(pos) == '&' && input.charAt(pos + 1) == '&') {
                        pos += 2;
                        boolean right = parseUnary();
                        left = left && right;
                    } else {
                        break;
                    }
                }
                return left;
            }

            boolean parseUnary() {
                skipWhitespace();
                if (pos < input.length() && input.charAt(pos) == '!') {
                    pos++;
                    return !parseUnary();
                }
                return parsePrimary();
            }

            boolean parsePrimary() {
                skipWhitespace();
                if (pos >= input.length()) {
                    return false;
                }
                if (input.charAt(pos) == '(') {
                    pos++;
                    boolean val = parseOr();
                    skipWhitespace();
                    if (pos < input.length() && input.charAt(pos) == ')') {
                        pos++;
                    }
                    return val;
                }
                int start = pos;
                while (pos < input.length()) {
                    char c = input.charAt(pos);
                    if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.') {
                        pos++;
                    } else {
                        break;
                    }
                }
                if (pos == start) {
                    pos++;
                    return false;
                }
                String token = input.substring(start, pos).toLowerCase(Locale.ROOT);
                if (PREPROC_TRUE.contains(token)) {
                    return true;
                }
                if (PREPROC_FALSE.contains(token)) {
                    return false;
                }
                return false;
            }
        }
    }
}
