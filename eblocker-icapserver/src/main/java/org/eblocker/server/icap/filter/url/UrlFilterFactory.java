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

import org.eblocker.server.common.exceptions.EblockerException;
import org.eblocker.server.icap.filter.FilterPriority;
import org.eblocker.server.icap.filter.FilterType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public class UrlFilterFactory {
    private static final Logger log = LoggerFactory.getLogger(UrlFilterFactory.class);

    public static UrlFilterFactory getInstance() {
        return new UrlFilterFactory();
    }

    private FilterPriority priority = FilterPriority.MEDIUM;

    private String definition = null;

    private String domain = null;

    private StringMatchType matchType = null;

    private String matchString = null;

    private FilterType type = null;

    private DomainExcluder referrerDomainWhiteList = null;
    private DomainExcluder referrerDomainBlackList = null;
    private DomainExcluder targetDomainWhiteList = null;
    private DomainExcluder targetDomainBlackList = null;

    private String redirectParam = null;

    private Boolean thirdParty = null;
    private Boolean document = null;
    private Boolean image = null;
    private Boolean script = null;
    private Boolean stylesheet = null;
    private Boolean subDocument = null;
    private Boolean xmlHttpRequest = null;
    private Boolean font = null;
    private Boolean media = null;
    private Boolean object = null;
    private Boolean ping = null;
    private Boolean websocket = null;
    private Boolean popup = null;
    private Boolean other = null;
    private String contentSecurityPolicies = null;
    private Boolean matchCase = null;
    private Boolean important = null;
    private Boolean badfilter = null;
    private String badfilterTarget = null;
    private Boolean allowDocument = null;
    private Boolean matchAllUrl = null;
    private List<String> matchingMethods = null;
    private List<String> nonMatchingMethods = null;
    private String redirectResource = null;
    private Boolean removeParam = null;
    private String removeParamValue = null;

    public UrlFilterFactory setPriority(FilterPriority priority) {
        this.priority = priority;
        return this;
    }

    public UrlFilterFactory setDefinition(String definition) {
        this.definition = definition;
        return this;
    }

    public UrlFilterFactory setDomain(String domain) {
        this.domain = domain;
        return this;
    }

    public UrlFilterFactory setStringMatchType(StringMatchType matchType) {
        this.matchType = matchType;
        return this;
    }

    public UrlFilterFactory setMatchString(String matchString) {
        this.matchString = matchString;
        return this;
    }

    public UrlFilterFactory setType(FilterType type) {
        this.type = type;
        return this;
    }

    public UrlFilterFactory setThirdParty(Boolean thirdParty) {
        this.thirdParty = thirdParty;
        return this;
    }

    public UrlFilterFactory setDocument(Boolean document) {
        this.document = document;
        return this;
    }

    public UrlFilterFactory setImage(Boolean image) {
        this.image = image;
        return this;
    }

    public UrlFilterFactory setScript(Boolean script) {
        this.script = script;
        return this;
    }

    public UrlFilterFactory setStylesheet(Boolean stylesheet) {
        this.stylesheet = stylesheet;
        return this;
    }

    public UrlFilterFactory setSubDocument(Boolean subDocument) {
        this.subDocument = subDocument;
        return this;
    }

    public UrlFilterFactory setXmlHttpRequest(Boolean xmlHttpRequest) {
        this.xmlHttpRequest = xmlHttpRequest;
        return this;
    }

    public UrlFilterFactory setFont(Boolean font) {
        this.font = font;
        return this;
    }

    public UrlFilterFactory setMedia(Boolean media) {
        this.media = media;
        return this;
    }

    public UrlFilterFactory setObject(Boolean object) {
        this.object = object;
        return this;
    }

    public UrlFilterFactory setPing(Boolean ping) {
        this.ping = ping;
        return this;
    }

    public UrlFilterFactory setWebsocket(Boolean websocket) {
        this.websocket = websocket;
        return this;
    }

    public UrlFilterFactory setPopup(Boolean popup) {
        this.popup = popup;
        return this;
    }

    public UrlFilterFactory setOther(Boolean other) {
        this.other = other;
        return this;
    }

    public UrlFilterFactory setReferrerDomainWhiteList(List<String> domains) {
        if (domains == null || domains.isEmpty()) {
            referrerDomainWhiteList = null;
        } else {
            referrerDomainWhiteList = new DomainExcluder(domains, true);
        }
        return this;
    }

    public UrlFilterFactory setReferrerDomainBlackList(List<String> domains) {
        if (domains == null || domains.isEmpty()) {
            referrerDomainBlackList = null;
        } else {
            referrerDomainBlackList = new DomainExcluder(domains, false);
        }
        return this;
    }

    public UrlFilterFactory setTargetDomainWhiteList(List<String> domains) {
        if (domains == null || domains.isEmpty()) {
            targetDomainWhiteList = null;
        } else {
            targetDomainWhiteList = new DomainExcluder(domains, true);
        }
        return this;
    }

    public UrlFilterFactory setTargetDomainBlackList(List<String> domains) {
        if (domains == null || domains.isEmpty()) {
            targetDomainBlackList = null;
        } else {
            targetDomainBlackList = new DomainExcluder(domains, false);
        }
        return this;
    }

    public UrlFilterFactory setRedirectParam(String redirectParam) {
        this.redirectParam = redirectParam;
        return this;
    }

    public UrlFilterFactory setContentSecurityPolicies(String contentSecurityPolicies) {
        this.contentSecurityPolicies = contentSecurityPolicies;
        return this;
    }

    public UrlFilterFactory setMatchCase(Boolean matchCase) {
        this.matchCase = matchCase;
        return this;
    }

    public UrlFilterFactory setImportant(Boolean important) {
        this.important = important;
        return this;
    }

    public UrlFilterFactory setBadfilter(Boolean badfilter) {
        this.badfilter = badfilter;
        return this;
    }

    public UrlFilterFactory setBadfilterTarget(String badfilterTarget) {
        this.badfilterTarget = badfilterTarget;
        return this;
    }

    public UrlFilterFactory setAllowDocument(Boolean allowDocument) {
        this.allowDocument = allowDocument;
        return this;
    }

    public UrlFilterFactory setMatchAllUrl(Boolean matchAllUrl) {
        this.matchAllUrl = matchAllUrl;
        return this;
    }

    public UrlFilterFactory setMatchingMethods(List<String> matchingMethods) {
        this.matchingMethods = (matchingMethods == null || matchingMethods.isEmpty()) ? null : matchingMethods;
        return this;
    }

    public UrlFilterFactory setNonMatchingMethods(List<String> nonMatchingMethods) {
        this.nonMatchingMethods = (nonMatchingMethods == null || nonMatchingMethods.isEmpty()) ? null : nonMatchingMethods;
        return this;
    }

    public UrlFilterFactory setRedirectResource(String redirectResource) {
        this.redirectResource = redirectResource;
        return this;
    }

    public UrlFilterFactory setRemoveParam(Boolean removeParam) {
        this.removeParam = removeParam;
        return this;
    }

    public UrlFilterFactory setRemoveParamValue(String removeParamValue) {
        this.removeParamValue = removeParamValue;
        return this;
    }

    public UrlFilter build() {
        if (type == null) {
            log.error("Cannot create URL filter without type [{}]", definition);
            return null;
        }

        UrlFilter filter = null;
        try {
            filter = new UrlFilter(priority, definition, domain, matchType, matchString, thirdParty, contentSecurityPolicies, matchCase);
            filter.validatePatternSyntax();
        } catch (EblockerException e) {
            log.error("Cannot create filter from definition [{}]", definition, e);
            filter = null;
        }

        if (filter != null) {
            filter.setType(type);
            filter.setRedirectParam(redirectParam);
            if (referrerDomainWhiteList != null) {
                filter.addReferrerDomainExcluder(referrerDomainWhiteList);
            }
            if (referrerDomainBlackList != null) {
                filter.addReferrerDomainExcluder(referrerDomainBlackList);
            }
            if (targetDomainWhiteList != null) {
                filter.addTargetDomainExcluder(targetDomainWhiteList);
            }
            if (targetDomainBlackList != null) {
                filter.addTargetDomainExcluder(targetDomainBlackList);
            }
            if (Boolean.TRUE.equals(important)) {
                filter.setImportant(Boolean.TRUE);
            }
            if (Boolean.TRUE.equals(badfilter)) {
                filter.setBadfilter(Boolean.TRUE);
                filter.setBadfilterTarget(badfilterTarget);
            }
            if (Boolean.TRUE.equals(allowDocument)) {
                filter.setAllowDocument(Boolean.TRUE);
            }
            if (Boolean.TRUE.equals(matchAllUrl)) {
                filter.setMatchAllUrl(Boolean.TRUE);
            }
            if (matchingMethods != null) {
                filter.setMatchingMethods(matchingMethods);
            }
            if (nonMatchingMethods != null) {
                filter.setNonMatchingMethods(nonMatchingMethods);
            }
            if (redirectResource != null) {
                filter.setRedirectResource(redirectResource);
            }
            if (Boolean.TRUE.equals(removeParam)) {
                filter.setRemoveParam(Boolean.TRUE);
                filter.setRemoveParamValue(removeParamValue != null ? removeParamValue : "");
            }
            addContentTypeRestrictions(filter);
        }

        return filter;
    }

    private static final List<ContentType>[] SINGLETON_CONTENT_TYPES = buildSingletonContentTypes();

    @SuppressWarnings("unchecked")
    private static List<ContentType>[] buildSingletonContentTypes() {
        ContentType[] values = ContentType.values();
        List<ContentType>[] result = new List[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = java.util.Collections.singletonList(values[i]);
        }
        return result;
    }

    private void addContentTypeRestrictions(UrlFilter filter) {
        ArrayList<ContentType> matchingContentTypes = new ArrayList<>(4);
        ArrayList<ContentType> nonMatchingContentTypes = new ArrayList<>(4);
        addContentType(ContentType.DOCUMENT, document, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.IMAGE, image, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.SCRIPT, script, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.STYLESHEET, stylesheet, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.SUB_DOCUMENT, subDocument, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.XML_HTTP_REQUEST, xmlHttpRequest, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.FONT, font, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.MEDIA, media, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.OBJECT, object, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.PING, ping, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.WEBSOCKET, websocket, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.POPUP, popup, matchingContentTypes, nonMatchingContentTypes);
        addContentType(ContentType.OTHER, other, matchingContentTypes, nonMatchingContentTypes);
        if (matchingContentTypes.size() == 1) {
            filter.setMatchingContentTypes(SINGLETON_CONTENT_TYPES[matchingContentTypes.get(0).ordinal()]);
        } else if (!matchingContentTypes.isEmpty()) {
            matchingContentTypes.trimToSize();
            filter.setMatchingContentTypes(matchingContentTypes);
        }
        if (nonMatchingContentTypes.size() == 1) {
            filter.setNonMatchingContentTypes(SINGLETON_CONTENT_TYPES[nonMatchingContentTypes.get(0).ordinal()]);
        } else if (!nonMatchingContentTypes.isEmpty()) {
            nonMatchingContentTypes.trimToSize();
            filter.setNonMatchingContentTypes(nonMatchingContentTypes);
        }
    }

    private void addContentType(ContentType type, Boolean match, List<ContentType> matchingContentTypes, List<ContentType> nonMatchingContentTypes) {
        if (match == null) {
            return;
        }
        if (match) {
            matchingContentTypes.add(type);
        } else {
            nonMatchingContentTypes.add(type);
        }
    }

}
