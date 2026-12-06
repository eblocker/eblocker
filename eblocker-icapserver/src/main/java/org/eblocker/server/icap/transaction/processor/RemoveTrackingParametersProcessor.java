/*
 * Copyright 2024 eBlocker Open Source UG (haftungsbeschraenkt)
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
package org.eblocker.server.icap.transaction.processor;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import org.eblocker.server.common.transaction.ImmutableTransactionContext;
import org.eblocker.server.common.transaction.TransactionContext;
import org.eblocker.server.icap.filter.FilterManager;
import org.eblocker.server.icap.filter.url.QueryParamFilterIndex;
import org.eblocker.server.icap.transaction.Transaction;
import org.eblocker.server.icap.transaction.TransactionProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Singleton
public class RemoveTrackingParametersProcessor implements TransactionProcessor {

    private static final Logger log = LoggerFactory.getLogger(RemoveTrackingParametersProcessor.class);
    private static final String REFERER_HEADER = "Referer";

    private static final Set<String> TRACKING_PARAMS = Set.of("gclid", "msclkid", "fbclid", "utm_campaign", "utm_term",
            "utm_medium", "utm_source", "utm_content", "fb_action_ids", "fb_action_types", "fb_source", "fb_ref",
            "ga_source", "ga_medium", "ga_term", "ga_content", "ga_campaign", "ga_place", "action_object_map",
            "action_type_map", "action_ref_map", "gs_l", "mkt_tok", "hmb_campaign", "hmb_source", "hmb_medium", "aff",
            "KNC", "oq", "prmd");

    private final FilterManager filterManager;

    public RemoveTrackingParametersProcessor() {
        this(null);
    }

    @Inject
    public RemoveTrackingParametersProcessor(FilterManager filterManager) {
        this.filterManager = filterManager;
    }

    @Override
    public boolean process(Transaction transaction) {
        if (transaction.isResponse()) {
            return true;
        }
        FullHttpRequest request = transaction.getRequest();
        String requestUri = request.uri();
        try {
            Optional<String> withoutTrackingParameters = removeTrackingParameters(requestUri, transaction);
            if (withoutTrackingParameters.isPresent()) {
                request.setUri(withoutTrackingParameters.get());
                transaction.setHeadersChanged(true);
                log.debug("Removed tracking parameter from >>{}<< to >>{}<<", requestUri, withoutTrackingParameters.get());
            }

            HttpHeaders headers = request.headers();
            String existingReferrer = headers.get(REFERER_HEADER);
            if (existingReferrer != null && !existingReferrer.isBlank()) {
                TransactionContext refererContext = new ImmutableTransactionContext(
                        null, existingReferrer, null, null, null, "text/html",
                        null, null, false, "document", "none", "navigate", null, "GET", null);
                Optional<String> refererWithoutTrackingParameters = removeTrackingParameters(existingReferrer, refererContext);
                if (refererWithoutTrackingParameters.isPresent()) {
                    headers.set(REFERER_HEADER, refererWithoutTrackingParameters.get());
                    transaction.setHeadersChanged(true);
                    log.debug("Removed tracking parameter from Referer >>{}<< to >>{}<<", existingReferrer, refererWithoutTrackingParameters.get());
                }
            }
        } catch (Exception e) {
            log.error("Cannot parse {} (or its referrer)", requestUri, e);
        }
        return true;
    }

    private Optional<String> removeTrackingParameters(String uri, TransactionContext context) throws MalformedURLException {
        String workingUri = uri;
        boolean changed = false;
        boolean exceptAll = false;
        Set<String> exemptedParams = Collections.emptySet();

        if (filterManager != null && context != null) {
            QueryParamFilterIndex queryIndex = filterManager.getQueryParamFilterIndex();
            if (queryIndex != null && !queryIndex.isEmpty()) {
                QueryParamFilterIndex.FilterQueryResult result = queryIndex.filterUrlWithResult(workingUri, context);
                exceptAll = result.isExceptAll();
                exemptedParams = result.getExemptedParams();
                if (result.getFilteredUrl().isPresent()) {
                    workingUri = result.getFilteredUrl().get();
                    changed = true;
                }
            }
        }

        if (!exceptAll) {
            Optional<String> legacyPruned = removeLegacyTrackingParameters(workingUri, exemptedParams);
            if (legacyPruned.isPresent()) {
                workingUri = legacyPruned.get();
                changed = true;
            }
        }

        return changed ? Optional.of(workingUri) : Optional.empty();
    }

    private Optional<String> removeLegacyTrackingParameters(String uri, Set<String> exemptedParams) throws MalformedURLException {
        URL url = new URL(uri);
        String query = url.getQuery();

        if (query != null) {
            String[] params = query.split("&");
            List<String> nonTrackingParams = Arrays.stream(params)
                    .filter(param -> {
                        String key = param.split("=", -1)[0];
                        return !TRACKING_PARAMS.contains(key) || (exemptedParams != null && exemptedParams.contains(key));
                    })
                    .collect(Collectors.toList());

            if (params.length != nonTrackingParams.size()) {
                String newQuery = String.join("&", nonTrackingParams);
                String newUrl = url.getProtocol() + "://" +
                        url.getAuthority() +
                        url.getPath() +
                        (newQuery.isBlank() ? "" : "?" + newQuery) +
                        (url.getRef() == null ? "" : "#" + url.getRef());
                return Optional.of(newUrl);
            } else {
                return Optional.empty();
            }
        } else {
            return Optional.empty();
        }
    }
}
