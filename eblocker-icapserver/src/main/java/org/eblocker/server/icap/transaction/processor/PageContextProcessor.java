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
package org.eblocker.server.icap.transaction.processor;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.netty.handler.codec.http.HttpHeaders;
import org.eblocker.server.common.page.PageContext;
import org.eblocker.server.common.page.PageContextStore;
import org.eblocker.server.common.session.Session;
import org.eblocker.server.icap.transaction.Transaction;
import org.eblocker.server.icap.transaction.TransactionProcessor;

@Singleton
public class PageContextProcessor implements TransactionProcessor {
    private final PageContextStore pageContextStore;

    @Inject
    public PageContextProcessor(PageContextStore pageContextStore) {
        this.pageContextStore = pageContextStore;
    }

    @Override
    public boolean process(Transaction transaction) {
        Session session = transaction.getSession();
        String url = transaction.getUrl();

        PageContext pageContext = pageContextStore.find(session, transaction.getReferrer());
        if (pageContext == null) {
            String origin = getRequestHeader(transaction, HttpHeaders.Names.ORIGIN);
            if (origin != null && !origin.isEmpty() && !"null".equalsIgnoreCase(origin)) {
                pageContext = pageContextStore.find(session, origin);
            }
        }

        if (transaction.isRequest()) {
            transaction.setPageContext(pageContext);
        } else {
            PageContext childContext = isTopLevelNavigation(transaction)
                    ? pageContextStore.create(pageContext, session, url)
                    : pageContextStore.getOrCreate(pageContext, session, url);
            transaction.setPageContext(childContext);
        }

        return true;
    }

    private static String getRequestHeader(Transaction transaction, String name) {
        if (transaction.getRequest() == null || transaction.getRequest().headers() == null) {
            return null;
        }
        return transaction.getRequest().headers().get(name);
    }

    private boolean isTopLevelNavigation(Transaction transaction) {
        String xRequestedWith = getRequestHeader(transaction, "X-Requested-With");
        if ("XMLHttpRequest".equalsIgnoreCase(xRequestedWith)) {
            return false;
        }
        String secFetchDest = getRequestHeader(transaction, "Sec-Fetch-Dest");
        if (secFetchDest != null && !secFetchDest.isEmpty()) {
            return "document".equalsIgnoreCase(secFetchDest);
        }
        String secFetchMode = getRequestHeader(transaction, "Sec-Fetch-Mode");
        if (secFetchMode != null && !secFetchMode.isEmpty()) {
            return "navigate".equalsIgnoreCase(secFetchMode);
        }
        String contentType = transaction.getContentType();
        if (contentType != null && !contentType.isEmpty()) {
            String lower = contentType.toLowerCase(java.util.Locale.ROOT);
            return lower.contains("text/html") || lower.contains("text/xhtml");
        }
        return true;
    }
}
