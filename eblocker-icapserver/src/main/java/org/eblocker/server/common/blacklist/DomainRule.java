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
import org.eblocker.server.common.data.IpAddress;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.math.BigInteger;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Represents a single domain-level filtering rule compatible with AdGuard Home and Pi-hole semantics.
 */
public final class DomainRule {

    public enum MatchKind {
        EXACT,
        SUBTREE,
        WILDCARD_SUBDOMAIN,
        PATTERN_WILDCARD,
        REGEX,
        ANY
    }

    public enum Tier {
        NONE(0, false),
        BLOCK(1, true),
        ALLOW(2, false),
        IMPORTANT_BLOCK(3, true),
        IMPORTANT_ALLOW(4, false);

        private final int rank;
        private final boolean blocked;

        Tier(int rank, boolean blocked) {
            this.rank = rank;
            this.blocked = blocked;
        }

        public int getRank() {
            return rank;
        }

        public boolean isBlocked() {
            return blocked;
        }
    }

    private final boolean exception;
    private final MatchKind matchKind;
    private final String pattern;
    private final boolean important;
    private final boolean badfilter;
    private final List<String> denyAllowDomains;
    private final List<ClientMatcher> clientMatchers;
    @Nullable
    private final Pattern compiledPattern;

    public DomainRule(boolean exception,
                      @Nonnull MatchKind matchKind,
                      @Nonnull String pattern,
                      boolean important,
                      boolean badfilter,
                      @Nonnull List<String> denyAllowDomains,
                      @Nonnull List<ClientMatcher> clientMatchers) {
        this.exception = exception;
        this.matchKind = Objects.requireNonNull(matchKind, "matchKind");
        this.pattern = Objects.requireNonNull(pattern, "pattern");
        this.important = important;
        this.badfilter = badfilter;
        this.denyAllowDomains = denyAllowDomains.isEmpty() ? Collections.emptyList() : List.copyOf(denyAllowDomains);
        this.clientMatchers = clientMatchers.isEmpty() ? Collections.emptyList() : List.copyOf(clientMatchers);
        this.compiledPattern = compilePatternIfNeeded(matchKind, pattern);
    }

    @Nullable
    private static Pattern compilePatternIfNeeded(MatchKind kind, String pattern) {
        if (kind == MatchKind.REGEX) {
            return Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
        }
        if (kind == MatchKind.PATTERN_WILDCARD) {
            return Pattern.compile(wildcardToRegex(pattern), Pattern.CASE_INSENSITIVE);
        }
        return null;
    }

    private static String wildcardToRegex(String wildcard) {
        StringBuilder sb = new StringBuilder("^");
        for (int i = 0; i < wildcard.length(); i++) {
            char c = wildcard.charAt(i);
            if (c == '*') {
                sb.append(".*");
            } else {
                if ("\\^$.|+?()[]{}".indexOf(c) >= 0) {
                    sb.append('\\');
                }
                sb.append(c);
            }
        }
        sb.append('$');
        return sb.toString();
    }

    public boolean isException() {
        return exception;
    }

    public MatchKind getMatchKind() {
        return matchKind;
    }

    public String getPattern() {
        return pattern;
    }

    public boolean isImportant() {
        return important;
    }

    public boolean isBadfilter() {
        return badfilter;
    }

    public List<String> getDenyAllowDomains() {
        return denyAllowDomains;
    }

    public List<ClientMatcher> getClientMatchers() {
        return clientMatchers;
    }

    public boolean hasModifiers() {
        return !denyAllowDomains.isEmpty() || !clientMatchers.isEmpty();
    }

    public boolean hasClientMatchers() {
        return !clientMatchers.isEmpty();
    }

    public Tier getTier() {
        if (exception) {
            return important ? Tier.IMPORTANT_ALLOW : Tier.ALLOW;
        }
        return important ? Tier.IMPORTANT_BLOCK : Tier.BLOCK;
    }

    public boolean matches(@Nonnull String normalizedDomain,
                           @Nullable String deviceName,
                           @Nullable Collection<IpAddress> clientIps) {
        if (!matchesDomainPattern(normalizedDomain)) {
            return false;
        }
        if (!denyAllowDomains.isEmpty() && matchesAnyDenyAllow(normalizedDomain)) {
            return false;
        }
        if (!clientMatchers.isEmpty() && !matchesClient(deviceName, clientIps)) {
            return false;
        }
        return true;
    }

    private boolean matchesDomainPattern(String domain) {
        switch (matchKind) {
            case ANY:
                return true;
            case EXACT:
                return domain.equals(pattern);
            case SUBTREE:
                return matchesSubtree(domain, pattern);
            case WILDCARD_SUBDOMAIN:
                return domain.length() > pattern.length()
                        && domain.endsWith(pattern)
                        && domain.charAt(domain.length() - pattern.length() - 1) == '.';
            case PATTERN_WILDCARD:
            case REGEX:
                return compiledPattern != null && compiledPattern.matcher(domain).find();
            default:
                return false;
        }
    }

    private boolean matchesAnyDenyAllow(String domain) {
        for (String excluded : denyAllowDomains) {
            if (matchesSubtree(domain, excluded)) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesSubtree(String domain, String target) {
        if (domain.equals(target)) {
            return true;
        }
        return domain.length() > target.length()
                && domain.endsWith(target)
                && domain.charAt(domain.length() - target.length() - 1) == '.';
    }

    private boolean matchesClient(@Nullable String deviceName, @Nullable Collection<IpAddress> clientIps) {
        boolean hasPositive = false;
        boolean matchedPositive = false;

        for (ClientMatcher matcher : clientMatchers) {
            boolean matched = matcher.matches(deviceName, clientIps);
            if (matcher.isNegated()) {
                if (matched) {
                    return false;
                }
            } else {
                hasPositive = true;
                if (matched) {
                    matchedPositive = true;
                }
            }
        }
        return !hasPositive || matchedPositive;
    }

    public String badfilterKey() {
        String da = denyAllowDomains.stream().sorted().collect(Collectors.joining("|"));
        String cl = clientMatchers.stream().map(ClientMatcher::canonicalSpec).sorted().collect(Collectors.joining("|"));
        return (exception ? "@@" : "") + matchKind.name() + ":" + pattern + "|imp=" + important + "|da=" + da + "|cl=" + cl;
    }

    public String toCanonicalLine() {
        StringBuilder sb = new StringBuilder();
        if (exception) {
            sb.append("@@");
        }
        switch (matchKind) {
            case ANY:
                sb.append('*');
                break;
            case EXACT:
                sb.append('|').append(pattern).append('|');
                break;
            case SUBTREE:
                sb.append("||").append(pattern).append('^');
                break;
            case WILDCARD_SUBDOMAIN:
                sb.append("*.").append(pattern);
                break;
            case PATTERN_WILDCARD:
                sb.append("||").append(pattern).append('^');
                break;
            case REGEX:
                sb.append('/').append(pattern).append('/');
                break;
        }

        List<String> mods = new ArrayList<>();
        if (important) {
            mods.add("important");
        }
        if (badfilter) {
            mods.add("badfilter");
        }
        if (!denyAllowDomains.isEmpty()) {
            mods.add("denyallow=" + String.join("|", denyAllowDomains));
        }
        if (!clientMatchers.isEmpty()) {
            mods.add("client=" + clientMatchers.stream().map(ClientMatcher::canonicalSpec).collect(Collectors.joining("|")));
        }
        if (!mods.isEmpty()) {
            sb.append('$').append(String.join(",", mods));
        }
        return sb.toString();
    }

    public static final class ClientMatcher {
        private final boolean negated;
        private final String rawSpec;
        @Nullable
        private final byte[] exactIpBytes;
        @Nullable
        private final BigInteger cidrNetwork;
        private final int cidrPrefixLen;
        private final int cidrByteLength;

        private ClientMatcher(boolean negated,
                              String rawSpec,
                              @Nullable byte[] exactIpBytes,
                              @Nullable BigInteger cidrNetwork,
                              int cidrPrefixLen,
                              int cidrByteLength) {
            this.negated = negated;
            this.rawSpec = rawSpec;
            this.exactIpBytes = exactIpBytes;
            this.cidrNetwork = cidrNetwork;
            this.cidrPrefixLen = cidrPrefixLen;
            this.cidrByteLength = cidrByteLength;
        }

        @Nullable
        public static ClientMatcher parse(String raw) {
            if (raw == null || raw.isEmpty()) {
                return null;
            }
            boolean neg = false;
            String s = raw.trim();
            if (s.startsWith("~")) {
                neg = true;
                s = s.substring(1).trim();
            }
            s = unquoteAndUnescape(s);
            if (s.isEmpty()) {
                return null;
            }

            int slash = s.indexOf('/');
            if (slash > 0) {
                String addrPart = s.substring(0, slash);
                String prefixPart = s.substring(slash + 1);
                if (InetAddresses.isInetAddress(addrPart)) {
                    try {
                        InetAddress addr = InetAddresses.forString(addrPart);
                        byte[] bytes = addr.getAddress();
                        int maxBits = bytes.length * 8;
                        int prefix = Integer.parseInt(prefixPart);
                        if (prefix >= 0 && prefix <= maxBits) {
                            BigInteger net = maskToPrefix(new BigInteger(1, bytes), prefix, maxBits);
                            return new ClientMatcher(neg, s, null, net, prefix, bytes.length);
                        }
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                }
            }

            if (InetAddresses.isInetAddress(s)) {
                return new ClientMatcher(neg, s, InetAddresses.forString(s).getAddress(), null, -1, 0);
            }

            return new ClientMatcher(neg, s, null, null, -1, 0);
        }

        private static String unquoteAndUnescape(String s) {
            if (s.length() >= 2 && ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\"")))) {
                s = s.substring(1, s.length() - 1);
            }
            StringBuilder out = new StringBuilder(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '\\' && i + 1 < s.length()) {
                    out.append(s.charAt(++i));
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }

        private static BigInteger maskToPrefix(BigInteger addr, int prefixLen, int totalBits) {
            if (prefixLen == 0) {
                return BigInteger.ZERO;
            }
            int shift = totalBits - prefixLen;
            return addr.shiftRight(shift).shiftLeft(shift);
        }

        public boolean isNegated() {
            return negated;
        }

        public boolean matches(@Nullable String deviceName, @Nullable Collection<IpAddress> clientIps) {
            if (exactIpBytes != null || cidrNetwork != null) {
                if (clientIps == null || clientIps.isEmpty()) {
                    return false;
                }
                for (IpAddress ipAddress : clientIps) {
                    byte[] bytes = ipAddress.getAddress();
                    if (exactIpBytes != null && java.util.Arrays.equals(exactIpBytes, bytes)) {
                        return true;
                    }
                    if (cidrNetwork != null && bytes.length == cidrByteLength) {
                        int totalBits = bytes.length * 8;
                        BigInteger masked = maskToPrefix(new BigInteger(1, bytes), cidrPrefixLen, totalBits);
                        if (cidrNetwork.equals(masked)) {
                            return true;
                        }
                    }
                }
                return false;
            }

            if (deviceName == null || deviceName.isEmpty()) {
                return false;
            }
            return deviceName.equalsIgnoreCase(rawSpec);
        }

        public String canonicalSpec() {
            String escaped = rawSpec
                    .replace("\\", "\\\\")
                    .replace(",", "\\,")
                    .replace("|", "\\|")
                    .replace("'", "\\'");
            boolean needsQuotes = rawSpec.indexOf(' ') >= 0 || rawSpec.indexOf('\t') >= 0;
            String val = needsQuotes ? "'" + escaped + "'" : escaped;
            return (negated ? "~" : "") + val;
        }

        public String getRawSpec() {
            return rawSpec.toLowerCase(Locale.ROOT);
        }
    }
}
