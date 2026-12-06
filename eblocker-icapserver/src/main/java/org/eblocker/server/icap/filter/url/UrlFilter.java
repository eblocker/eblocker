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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.eblocker.server.common.exceptions.EblockerException;
import org.eblocker.server.common.transaction.TransactionContext;
import org.eblocker.server.common.util.UrlUtils;
import org.eblocker.server.icap.filter.AbstractFilter;
import org.eblocker.server.icap.filter.FilterPriority;
import org.eblocker.server.icap.filter.FilterResult;
import org.eblocker.server.icap.filter.FilterType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class UrlFilter extends AbstractFilter {
    private static final Logger log = LoggerFactory.getLogger(UrlFilter.class);

    @JsonProperty("type")
    private FilterType type;

    @JsonProperty("domain")
    private String domain;

    @JsonProperty("matchType")
    private StringMatchType matchType;

    @JsonProperty("matchString")
    private String matchString;

    @JsonProperty("referrerDomainExcluders")
    private List<DomainExcluder> referrerDomainExcluders;

    @JsonProperty("targetDomainExcluders")
    private List<DomainExcluder> targetDomainExcluders;

    @JsonProperty("redirectParam")
    private String redirectParam;

    @JsonProperty("thirdParty")
    private Boolean thirdParty;

    @JsonProperty("matchingContentTypes")
    private List<ContentType> matchingContentTypes;

    @JsonProperty("nonMatchingContentTypes")
    private List<ContentType> nonMatchingContentTypes;

    @JsonProperty("contentSecurityPolicies")
    private String contentSecurityPolicies;

    @JsonProperty("matchCase")
    private Boolean matchCase;

    @JsonProperty("important")
    private Boolean important;

    @JsonProperty("badfilter")
    private Boolean badfilter;

    @JsonProperty("badfilterTarget")
    private String badfilterTarget;

    @JsonProperty("allowDocument")
    private Boolean allowDocument;

    @JsonProperty("matchAllUrl")
    private Boolean matchAllUrl;

    @JsonProperty("matchingMethods")
    private List<String> matchingMethods;

    @JsonProperty("nonMatchingMethods")
    private List<String> nonMatchingMethods;

    @JsonProperty("redirectResource")
    private String redirectResource;

    @JsonProperty("removeParam")
    private Boolean removeParam;

    @JsonProperty("removeParamValue")
    private String removeParamValue;

    private transient volatile Pattern pattern;
    private transient volatile boolean invalidPattern;
    private transient String lowerMatchString;
    private transient String lowerDomain;

    protected UrlFilter(@JsonProperty("priority") FilterPriority priority,
                        @JsonProperty("definition") String definition,
                        @JsonProperty("domain") String domain,
                        @JsonProperty("matchType") StringMatchType matchType,
                        @JsonProperty("matchString") String matchString,
                        @JsonProperty("thirdParty") Boolean thirdParty,
                        @JsonProperty("contentSecurityPolicies") String contentSecurityPolicies) {
        this(priority, definition, domain, matchType, matchString, thirdParty, contentSecurityPolicies, null);
    }

    protected UrlFilter(FilterPriority priority,
                        String definition,
                        String domain,
                        StringMatchType matchType,
                        String matchString,
                        Boolean thirdParty,
                        String contentSecurityPolicies,
                        Boolean matchCase) {
        super(priority, definition);
        this.domain = domain;
        this.lowerDomain = toSharedLower(domain);
        this.matchType = matchType;
        this.matchString = matchString;
        this.lowerMatchString = toSharedLower(matchString);
        this.thirdParty = thirdParty;
        this.contentSecurityPolicies = contentSecurityPolicies;
        this.matchCase = matchCase;
    }

    private static String toSharedLower(String s) {
        if (s == null) {
            return null;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        return lower.equals(s) ? s : lower;
    }

    /**
     * Validates regex syntax without retaining the compiled {@link Pattern} in heap.
     */
    public void validatePatternSyntax() {
        if (matchType == StringMatchType.REGEX && matchString != null) {
            try {
                int flags = Boolean.TRUE.equals(matchCase) ? 0 : Pattern.CASE_INSENSITIVE;
                Pattern.compile(matchString, flags);
            } catch (PatternSyntaxException e) {
                String msg = "Invalid regular expression in filter definition [" + matchString + "]: " + e.getMessage();
                log.warn(msg);
                throw new EblockerException(msg);
            }
        }
    }

    private Pattern getOrCompilePattern() {
        Pattern p = pattern;
        if (p != null || invalidPattern || matchString == null) {
            return p;
        }
        try {
            int flags = Boolean.TRUE.equals(matchCase) ? 0 : Pattern.CASE_INSENSITIVE;
            p = Pattern.compile(matchString, flags);
            pattern = p;
            return p;
        } catch (PatternSyntaxException e) {
            invalidPattern = true;
            log.warn("Invalid regular expression in filter definition [{}]: {}", matchString, e.getMessage());
            return null;
        }
    }

    @Override
    protected FilterResult doFilter(TransactionContext context) {
        if (Boolean.TRUE.equals(badfilter) || Boolean.TRUE.equals(removeParam)) {
            return FilterResult.noDecision(this);
        }

        if (!matchesContext(context, true)) {
            return FilterResult.noDecision(this);
        }

        switch (type) {

            case PASS:
                // Filter is exception rule: Return explicit PASS
                return FilterResult.pass(this);

            case BLOCK:
                // Filter without csp just blocks
                return contentSecurityPolicies == null ? FilterResult.block(this) : FilterResult.setCspHeader(this, contentSecurityPolicies);

            case REDIRECT:
                // Filter suggest to redirect to other target.
                return FilterResult.redirect(this, getRedirectTarget(context));

            case ASK:
                // Let user decide, what to do.
                return FilterResult.ask(this, getRedirectTarget(context));

            case NO_CONTENT:
                // Let user decide, what to do.
                return FilterResult.noContent(this);
        }

        return null;
    }

    /**
     * Evaluates whether this filter's URL, domain, party, method, and resource-type
     * conditions match the given transaction context for a {@code $removeparam} rule.
     */
    public boolean matchesRemoveParamContext(TransactionContext context) {
        if (Boolean.TRUE.equals(badfilter) || !Boolean.TRUE.equals(removeParam)) {
            return false;
        }
        return matchesContext(context, false);
    }

    private boolean matchesContext(TransactionContext context, boolean guardTopLevelDocumentBlock) {
        if (thirdParty != null) {
            boolean actualThirdParty = resolveThirdParty(context);
            if (!thirdParty.equals(actualThirdParty)) {
                return false;
            }
        }

        // Check referrer/initiator domain restrictions (domain= / from=)
        if (referrerDomainExcluders != null && !referrerDomainExcluders.isEmpty()) {
            String refHost = context.getReferrerHostname();
            if (refHost == null && (contentSecurityPolicies != null || Boolean.TRUE.equals(removeParam) || ContentType.isTopLevelDocument(context))) {
                try {
                    refHost = UrlUtils.getHostname(context.getUrl());
                } catch (Exception ignored) {
                    refHost = null;
                }
            }
            for (DomainExcluder referrerDomainExcluder : referrerDomainExcluders) {
                if (referrerDomainExcluder != null && referrerDomainExcluder.isExcluded(refHost)) {
                    return false;
                }
            }
        }

        // Check target domain restrictions (to= / denyallow=)
        if (targetDomainExcluders != null && !targetDomainExcluders.isEmpty()) {
            String targetHost = null;
            try {
                targetHost = UrlUtils.getHostname(context.getUrl());
            } catch (Exception ignored) {
                // ignore malformed URL
            }
            for (DomainExcluder targetDomainExcluder : targetDomainExcluders) {
                if (targetDomainExcluder != null && targetDomainExcluder.isExcluded(targetHost)) {
                    return false;
                }
            }
        }

        // Check HTTP method restrictions (method=)
        if (matchingMethods != null || nonMatchingMethods != null) {
            String method = context.getHttpMethod();
            String lowerMethod = method != null ? method.toLowerCase(Locale.ROOT) : null;
            if (matchingMethods != null && (lowerMethod == null || !matchingMethods.contains(lowerMethod))) {
                return false;
            }
            if (nonMatchingMethods != null && lowerMethod != null && nonMatchingMethods.contains(lowerMethod)) {
                return false;
            }
        }

        // Guard top-level HTML navigations (main_frame): in uBlock Origin/EasyList,
        // generic subresource blocking rules MUST NOT block top-level document navigations
        // unless $document/$all/$popup is explicitly specified.
        if (guardTopLevelDocumentBlock
                && type == FilterType.BLOCK
                && contentSecurityPolicies == null
                && !Boolean.TRUE.equals(allowDocument)
                && (matchingContentTypes == null
                    || (!matchingContentTypes.contains(ContentType.DOCUMENT)
                        && !matchingContentTypes.contains(ContentType.POPUP)))
                && ContentType.isTopLevelDocument(context)) {
            return false;
        }

        // Check any content type restrictions
        if (matchingContentTypes != null && !matchContentType(matchingContentTypes, context) ||
                nonMatchingContentTypes != null && matchContentType(nonMatchingContentTypes, context)) {
            return false;
        }

        String url = context.getUrl();
        return isUrlMatching(url);
    }

    static final byte COMPACT_FLAG_PLAIN = 1;       // ||domain^
    static final byte COMPACT_FLAG_3P_SHORT = 2;    // ||domain^$3p
    static final byte COMPACT_FLAG_3P_LONG = 4;     // ||domain^$third-party
    static final byte COMPACT_FLAG_1P_SHORT = 8;    // ||domain^$1p
    static final byte COMPACT_FLAG_1P_LONG = 16;    // ||domain^$first-party
    static final byte COMPACT_FLAG_BARE = 32;       // domain (bare host/URL list)

    /**
     * Returns a non-zero compact domain bitmask if this filter is a simple hostname-only
     * subresource blocking rule that can be stored in {@link NetworkFilterIndex}'s compact
     * open-addressed domain table with exact {@code $badfilter} and matching fidelity.
     */
    @JsonIgnore
    byte getCompactDomainBlockFlag() {
        if (type != FilterType.BLOCK
                || matchType != StringMatchType.DOMAIN
                || domain == null || domain.isEmpty() || domain.indexOf('*') >= 0
                || contentSecurityPolicies != null
                || redirectParam != null
                || redirectResource != null
                || Boolean.TRUE.equals(important)
                || Boolean.TRUE.equals(badfilter)
                || Boolean.TRUE.equals(removeParam)
                || Boolean.TRUE.equals(allowDocument)
                || Boolean.TRUE.equals(matchAllUrl)
                || Boolean.TRUE.equals(matchCase)
                || (referrerDomainExcluders != null && !referrerDomainExcluders.isEmpty())
                || (targetDomainExcluders != null && !targetDomainExcluders.isEmpty())
                || (matchingContentTypes != null && !matchingContentTypes.isEmpty())
                || (nonMatchingContentTypes != null && !nonMatchingContentTypes.isEmpty())
                || (matchingMethods != null && !matchingMethods.isEmpty())
                || (nonMatchingMethods != null && !nonMatchingMethods.isEmpty())) {
            return 0;
        }
        String def = getDefinition();
        if (def == null) {
            return 0;
        }
        String dom = lowerDomain != null ? lowerDomain : domain.toLowerCase(Locale.ROOT);
        int domLen = dom.length();
        int defLen = def.length();
        if (thirdParty == null) {
            if (defLen == domLen + 3 && def.startsWith("||") && def.endsWith("^")
                    && def.regionMatches(true, 2, dom, 0, domLen)) {
                return COMPACT_FLAG_PLAIN;
            }
            if (defLen == domLen && def.equalsIgnoreCase(dom)) {
                return COMPACT_FLAG_BARE;
            }
            return 0;
        }
        if (Boolean.TRUE.equals(thirdParty)) {
            if (defLen == domLen + 6 && def.startsWith("||")
                    && def.regionMatches(true, 2, dom, 0, domLen)
                    && def.regionMatches(true, 2 + domLen, "^$3p", 0, 4)) {
                return COMPACT_FLAG_3P_SHORT;
            }
            if (defLen == domLen + 15 && def.startsWith("||")
                    && def.regionMatches(true, 2, dom, 0, domLen)
                    && def.regionMatches(true, 2 + domLen, "^$third-party", 0, 13)) {
                return COMPACT_FLAG_3P_LONG;
            }
            return 0;
        }
        // thirdParty == FALSE
        if (defLen == domLen + 6 && def.startsWith("||")
                && def.regionMatches(true, 2, dom, 0, domLen)
                && def.regionMatches(true, 2 + domLen, "^$1p", 0, 4)) {
            return COMPACT_FLAG_1P_SHORT;
        }
        if (defLen == domLen + 15 && def.startsWith("||")
                && def.regionMatches(true, 2, dom, 0, domLen)
                && def.regionMatches(true, 2 + domLen, "^$first-party", 0, 13)) {
            return COMPACT_FLAG_1P_LONG;
        }
        return 0;
    }

    static boolean resolveThirdParty(TransactionContext context) {
        String secFetchSite = context.getSecFetchSite();
        if (secFetchSite != null && !secFetchSite.isEmpty()) {
            if ("cross-site".equalsIgnoreCase(secFetchSite)) {
                return true;
            }
            if ("same-origin".equalsIgnoreCase(secFetchSite)
                    || "same-site".equalsIgnoreCase(secFetchSite)
                    || "none".equalsIgnoreCase(secFetchSite)) {
                return false;
            }
        }
        String refHost = context.getReferrerHostname();
        if (refHost == null || refHost.isEmpty()) {
            // A request with no Referer, Origin, or cross-site Sec-Fetch-Site is first-party
            return false;
        }
        return context.isThirdParty();
    }

    private String getRedirectTarget(TransactionContext context) {
        return UrlUtils.findUrlParameter(context.getUrl(), redirectParam);
    }

    public String getContentSecurityPolicies() {
        return contentSecurityPolicies;
    }

    protected boolean isUrlMatching(String url) {
        if (Boolean.TRUE.equals(matchAllUrl)) {
            return url != null && !url.isEmpty();
        }
        if (url == null) {
            return false;
        }
        boolean caseSensitive = Boolean.TRUE.equals(matchCase);
        switch (matchType) {
            case REGEX:
                Pattern p = getOrCompilePattern();
                return p != null && p.matcher(url).find();
            case DOMAIN:
                String hostname;
                try {
                    hostname = UrlUtils.getHostname(url).toLowerCase(Locale.ROOT);
                } catch (EblockerException e) {
                    return false;
                }
                String targetDom = lowerDomain != null ? lowerDomain : (domain != null ? toSharedLower(domain) : null);
                return targetDom != null && (hostname.equals(targetDom) || hostname.endsWith("." + targetDom));
            case STARTSWITH:
                return caseSensitive
                        ? url.startsWith(matchString)
                        : url.toLowerCase(Locale.ROOT).startsWith(lowerMatchString != null ? lowerMatchString : toSharedLower(matchString));
            case ENDSWITH:
                return caseSensitive
                        ? url.endsWith(matchString)
                        : url.toLowerCase(Locale.ROOT).endsWith(lowerMatchString != null ? lowerMatchString : toSharedLower(matchString));
            case EQUALS:
                return caseSensitive
                        ? url.equals(matchString)
                        : url.equalsIgnoreCase(matchString);
            case CONTAINS:
            default:
                return caseSensitive
                        ? url.contains(matchString)
                        : url.toLowerCase(Locale.ROOT).contains(lowerMatchString != null ? lowerMatchString : toSharedLower(matchString));
        }
    }

    @Override
    public String toString() {
        StringBuilder s = new StringBuilder();
        s.append(super.toString()).append("\t").append(type).append("\t").append(matchType).append("\t").append(matchString);
        s.append("\t").append(redirectParam == null ? "-" : redirectParam);
        if (referrerDomainExcluders == null || referrerDomainExcluders.size() < 1) {
            s.append("\t-\t-");
        } else {
            s.append("\t").append(referrerDomainExcluders.get(0));
            if (referrerDomainExcluders.size() >= 2) {
                s.append("\t").append(referrerDomainExcluders.get(1));
            } else {
                s.append("\t-");
            }
        }
        return s.toString();
    }

    public FilterType getType() {
        return type;
    }

    public void setType(FilterType type) {
        this.type = type;
    }

    public StringMatchType getMatchType() {
        return matchType;
    }

    public String getMatchString() {
        return matchString;
    }

    public void addReferrerDomainExcluder(DomainExcluder referrerDomainExcluder) {
        if (referrerDomainExcluders == null) {
            referrerDomainExcluders = new ArrayList<>(1);
        }
        referrerDomainExcluders.add(referrerDomainExcluder);
    }

    public List<DomainExcluder> getReferrerDomainExcluders() {
        return referrerDomainExcluders;
    }

    public void addTargetDomainExcluder(DomainExcluder targetDomainExcluder) {
        if (targetDomainExcluders == null) {
            targetDomainExcluders = new ArrayList<>(1);
        }
        targetDomainExcluders.add(targetDomainExcluder);
    }

    public List<DomainExcluder> getTargetDomainExcluders() {
        return targetDomainExcluders;
    }

    public void setRedirectParam(String redirectParam) {
        this.redirectParam = redirectParam;
    }

    public void setMatchingContentTypes(List<ContentType> matchingContentTypes) {
        this.matchingContentTypes = matchingContentTypes;
    }

    public void setNonMatchingContentTypes(List<ContentType> nonMatchingContentTypes) {
        this.nonMatchingContentTypes = nonMatchingContentTypes;
    }

    public void setMatchCase(Boolean matchCase) {
        this.matchCase = matchCase;
        this.pattern = null;
        this.invalidPattern = false;
    }

    public Boolean getMatchCase() {
        return matchCase;
    }

    public void setImportant(Boolean important) {
        this.important = important;
    }

    @JsonIgnore
    public boolean isImportant() {
        return Boolean.TRUE.equals(important);
    }

    public void setBadfilter(Boolean badfilter) {
        this.badfilter = badfilter;
    }

    @JsonIgnore
    public boolean isBadfilter() {
        return Boolean.TRUE.equals(badfilter);
    }

    public void setBadfilterTarget(String badfilterTarget) {
        this.badfilterTarget = badfilterTarget;
    }

    public String getBadfilterTarget() {
        return badfilterTarget;
    }

    public void setAllowDocument(Boolean allowDocument) {
        this.allowDocument = allowDocument;
    }

    public void setMatchAllUrl(Boolean matchAllUrl) {
        this.matchAllUrl = matchAllUrl;
    }

    @JsonIgnore
    public boolean isMatchAllUrl() {
        return Boolean.TRUE.equals(matchAllUrl);
    }

    public void setMatchingMethods(List<String> matchingMethods) {
        this.matchingMethods = matchingMethods;
    }

    public void setNonMatchingMethods(List<String> nonMatchingMethods) {
        this.nonMatchingMethods = nonMatchingMethods;
    }

    public void setRedirectResource(String redirectResource) {
        this.redirectResource = redirectResource;
    }

    public String getRedirectResource() {
        return redirectResource;
    }

    public void setRemoveParam(Boolean removeParam) {
        this.removeParam = removeParam;
    }

    @JsonIgnore
    public boolean isRemoveParam() {
        return Boolean.TRUE.equals(removeParam);
    }

    public void setRemoveParamValue(String removeParamValue) {
        this.removeParamValue = removeParamValue;
    }

    public String getRemoveParamValue() {
        return removeParamValue;
    }

    private boolean matchContentType(List<ContentType> contentTypes, TransactionContext context) {
        for (ContentType ct : contentTypes) {
            if (ct.matches(context)) {
                return true;
            }
        }
        return false;
    }

    @JsonIgnore(false)
    @Override
    public String getDomain() {
        return domain;
    }
}
