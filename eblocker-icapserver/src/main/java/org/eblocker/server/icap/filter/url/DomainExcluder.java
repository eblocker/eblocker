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
package org.eblocker.server.icap.filter.url;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.common.net.InternetDomainName;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class DomainExcluder {

    @JsonProperty("domains")
    private final String[] domains;

    @JsonProperty("whiteList")
    private final boolean whiteList; // true: white list; false: black list

    private transient volatile Pattern[] regexPatterns;
    private transient volatile boolean regexCompiled;

    public DomainExcluder(@JsonProperty("domains") List<String> domains, @JsonProperty("whiteList") boolean whiteList) {
        this.domains = domains == null ? new String[0] : domains.toArray(new String[0]);
        this.whiteList = whiteList;
    }

    private Pattern[] getOrCompileRegexPatterns() {
        if (!regexCompiled) {
            Pattern[] compiled = null;
            for (int i = 0; i < domains.length; i++) {
                String d = domains[i];
                if (d != null && d.length() > 2 && d.startsWith("/") && d.endsWith("/")) {
                    if (compiled == null) {
                        compiled = new Pattern[domains.length];
                    }
                    try {
                        compiled[i] = Pattern.compile(d.substring(1, d.length() - 1), Pattern.CASE_INSENSITIVE);
                    } catch (PatternSyntaxException ignored) {
                        compiled[i] = null;
                    }
                }
            }
            this.regexPatterns = compiled;
            this.regexCompiled = true;
        }
        return regexPatterns;
    }

    public boolean isExcluded(String hostname) {
        if (domains == null || domains.length == 0) {
            // Without any domains for comparison, we cannot exclude anything.
            return false;
        }
        if (hostname == null || hostname.isEmpty()) {
            // Without a hostname, it's excluded by any whitelist
            // but cannot be excluded by a blacklist
            return whiteList;
        }
        String lowerHost = hostname.toLowerCase(Locale.ROOT);
        Pattern[] patterns = getOrCompileRegexPatterns();
        for (int i = 0; i < domains.length; i++) {
            String domain = domains[i];
            if (domain == null || domain.isEmpty()) {
                continue;
            }
            if (matchesDomain(lowerHost, domain, patterns != null ? patterns[i] : null)) {
                return !whiteList;
            }
        }
        return whiteList;
    }

    public boolean matchesAny(String hostname) {
        if (domains == null || domains.length == 0 || hostname == null || hostname.isEmpty()) {
            return false;
        }
        String lowerHost = hostname.toLowerCase(Locale.ROOT);
        Pattern[] patterns = getOrCompileRegexPatterns();
        for (int i = 0; i < domains.length; i++) {
            String domain = domains[i];
            if (domain != null && !domain.isEmpty()
                    && matchesDomain(lowerHost, domain, patterns != null ? patterns[i] : null)) {
                return true;
            }
        }
        return false;
    }

    public boolean isWhiteList() {
        return whiteList;
    }

    public String[] getDomains() {
        return domains;
    }

    public static boolean matchesDomain(String lowerHost, String domainRule, Pattern precompiledRegex) {
        if (precompiledRegex != null) {
            return precompiledRegex.matcher(lowerHost).find();
        }
        if (domainRule.length() > 2 && domainRule.startsWith("/") && domainRule.endsWith("/")) {
            return false; // invalid regex failed to compile
        }
        String lowerRule = domainRule.toLowerCase(Locale.ROOT);
        if (lowerRule.endsWith(".*")) {
            // Entity wildcard e.g. google.*, amazon.*, ads.amazon.*
            String prefix = lowerRule.substring(0, lowerRule.length() - 1); // keeps trailing dot
            if (prefix.length() <= 1) {
                return false;
            }
            int suffixStart = -1;
            if (lowerHost.startsWith(prefix)) {
                suffixStart = prefix.length();
            } else {
                int idx = lowerHost.lastIndexOf("." + prefix);
                if (idx >= 0) {
                    suffixStart = idx + 1 + prefix.length();
                }
            }
            if (suffixStart > 0 && suffixStart < lowerHost.length()) {
                String suffix = lowerHost.substring(suffixStart);
                try {
                    InternetDomainName idn = InternetDomainName.from(suffix);
                    return idn.isPublicSuffix() || idn.isRegistrySuffix();
                } catch (IllegalArgumentException ignored) {
                    return false;
                }
            }
            return false;
        }
        return lowerHost.equals(lowerRule) || lowerHost.endsWith("." + lowerRule);
    }

    @Override
    public String toString() {
        StringBuilder s = new StringBuilder();
        if (domains == null || domains.length == 0) {
            s.append("-");
        } else {
            s.append(whiteList ? "" : "~").append(domains[0]);
            for (int i = 1; i < domains.length; i++) {
                s.append("|").append(whiteList ? "" : "~").append(domains[i]);
            }
        }
        return s.toString();
    }
}
