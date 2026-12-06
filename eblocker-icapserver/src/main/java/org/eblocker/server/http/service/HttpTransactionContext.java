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
package org.eblocker.server.http.service;

import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import org.eblocker.server.common.session.Session;
import org.eblocker.server.common.transaction.Decision;
import org.eblocker.server.common.transaction.TransactionContext;
import org.eblocker.server.common.util.UrlUtils;

public class HttpTransactionContext implements TransactionContext {

    private final Session session;
    private final HttpRequest request;

    public HttpTransactionContext(Session session, HttpRequest request) {
        this.session = session;
        this.request = request;
    }

    @Override
    public String getSessionId() {
        return session.getSessionId();
    }

    @Override
    public String getUrl() {
        return request.uri();
    }

    @Override
    public String getDomain() {
        return UrlUtils.getHostname(request.uri());
    }

    @Override
    public String getReferrer() {
        return request.headers().get(HttpHeaders.Names.REFERER);
    }

    @Override
    public String getReferrerHostname() {
        String referrer = getReferrer();
        if (referrer != null && !referrer.isEmpty()) {
            try {
                return UrlUtils.getHostname(referrer);
            } catch (Exception ignored) {
                // fall through to Origin
            }
        }
        String origin = getOrigin();
        if (origin != null && !origin.isEmpty() && !"null".equalsIgnoreCase(origin)) {
            try {
                return UrlUtils.getHostname(origin);
            } catch (Exception ignored) {
                // ignore malformed Origin
            }
        }
        return null;
    }

    @Override
    public String getAccept() {
        return request.headers().get(HttpHeaders.Names.ACCEPT);
    }

    @Override
    public String getSecFetchDest() {
        return request.headers().get("Sec-Fetch-Dest");
    }

    @Override
    public String getSecFetchSite() {
        return request.headers().get("Sec-Fetch-Site");
    }

    @Override
    public String getSecFetchMode() {
        return request.headers().get("Sec-Fetch-Mode");
    }

    @Override
    public String getOrigin() {
        return request.headers().get(HttpHeaders.Names.ORIGIN);
    }

    @Override
    public String getHttpMethod() {
        return request.method() != null ? request.method().name() : null;
    }

    @Override
    public String getXRequestedWith() {
        return request.headers().get("X-Requested-With");
    }

    @Override
    public Decision getDecision() {
        throw new UnsupportedOperationException();
    }

    @Override
    public String getRedirectTarget() {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean isThirdParty() {
        String secFetchSite = getSecFetchSite();
        if (secFetchSite != null) {
            if ("cross-site".equalsIgnoreCase(secFetchSite)) {
                return true;
            }
            if ("same-origin".equalsIgnoreCase(secFetchSite)
                    || "same-site".equalsIgnoreCase(secFetchSite)
                    || "none".equalsIgnoreCase(secFetchSite)) {
                return false;
            }
        }
        String refHost = getReferrerHostname();
        if (refHost == null) {
            return false;
        }
        return !UrlUtils.isSameSite(UrlUtils.getHostname(request.uri()), refHost);
    }
}
