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

import org.eblocker.server.common.transaction.TransactionContext;

import java.util.Locale;

public enum ContentType {
    DOCUMENT(ContentMatchers.get("document")),
    IMAGE(ContentMatchers.get("image")),
    SCRIPT(ContentMatchers.get("script")),
    SUB_DOCUMENT(ContentMatchers.get("subDocument")),
    STYLESHEET(ContentMatchers.get("stylesheet")),
    XML_HTTP_REQUEST(ContentMatchers.get("xmlHttpRequest")),
    FONT(ContentMatchers.get("font")),
    MEDIA(ContentMatchers.get("media")),
    OBJECT(ContentMatchers.get("object")),
    PING(ContentMatchers.get("ping")),
    WEBSOCKET(ContentMatchers.get("websocket")),
    POPUP(null),
    OTHER(ContentMatchers.get("other"));

    private final ContentMatcher matcher;

    ContentType(ContentMatcher matcher) {
        this.matcher = matcher;
    }

    ContentMatcher matcher() {
        return matcher;
    }

    /**
     * Returns true if the request is clearly a top-level HTML document navigation (main_frame).
     */
    public static boolean isTopLevelDocument(TransactionContext context) {
        String secFetchDest = context.getSecFetchDest();
        if (secFetchDest != null && !secFetchDest.isEmpty()) {
            return "document".equalsIgnoreCase(secFetchDest);
        }
        String secFetchMode = context.getSecFetchMode();
        if ("navigate".equalsIgnoreCase(secFetchMode)) {
            return true;
        }
        String accept = context.getAccept();
        if (accept != null && isBrowserDocumentAcceptHeader(accept) && context.getReferrer() == null) {
            return true;
        }
        return false;
    }

    /**
     * Returns true if the request looks like a third-party popup navigation triggered from another
     * webpage: top-level document navigation with a non-empty Referer header and a third-party
     * target host. Never matches direct address-bar visits or same-site link clicks.
     */
    public static boolean isThirdPartyPopupNavigation(TransactionContext context) {
        if (!isTopLevelDocument(context)) {
            return false;
        }
        String ref = context.getReferrer();
        if (ref == null || ref.isEmpty()) {
            return false;
        }
        return context.isThirdParty();
    }

    /**
     * Modern browsers send Accept headers like:
     * "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*&#47;*;q=0.8"
     * for HTML document navigations. That header MUST NOT be misclassified as IMAGE.
     */
    private static boolean isBrowserDocumentAcceptHeader(String accept) {
        String lower = accept.toLowerCase(Locale.ROOT);
        return lower.contains("text/html") || lower.contains("application/xhtml+xml");
    }

    public boolean matches(TransactionContext context) {
        if (this == POPUP) {
            return isThirdPartyPopupNavigation(context);
        }
        String url = context.getUrl();
        if (url != null) {
            String lowerUrl = url.toLowerCase(Locale.ROOT);
            if (lowerUrl.startsWith("ws://") || lowerUrl.startsWith("wss://")) {
                return this == WEBSOCKET;
            }
        }

        String secFetchDest = context.getSecFetchDest();
        if (secFetchDest != null && !secFetchDest.isEmpty()) {
            return matchesSecFetchDest(secFetchDest.toLowerCase(Locale.ROOT), context);
        }

        // Fallback when Sec-Fetch-Dest is not present (plain HTTP, legacy clients, or synthetic tests)
        String xrw = context.getXRequestedWith();
        if (xrw != null && "XMLHttpRequest".equalsIgnoreCase(xrw)) {
            return this == XML_HTTP_REQUEST;
        }

        String accept = context.getAccept();
        boolean htmlAccept = accept != null && isBrowserDocumentAcceptHeader(accept);

        if (this == IMAGE && htmlAccept) {
            // Never classify a browser HTML navigation Accept header (which includes image/avif,image/webp) as an image!
            return false;
        }

        if (this == SUB_DOCUMENT && htmlAccept && (context.getReferrer() == null || "navigate".equalsIgnoreCase(context.getSecFetchMode()))) {
            // Top-level navigation without referrer is DOCUMENT, not SUB_DOCUMENT (iframe)
            return false;
        }

        if (this == WEBSOCKET) {
            return false;
        }

        if (this == PING) {
            return false;
        }

        if (this == OTHER) {
            return !DOCUMENT.matches(context)
                    && !SUB_DOCUMENT.matches(context)
                    && !IMAGE.matches(context)
                    && !SCRIPT.matches(context)
                    && !STYLESHEET.matches(context)
                    && !XML_HTTP_REQUEST.matches(context)
                    && !FONT.matches(context)
                    && !MEDIA.matches(context)
                    && !OBJECT.matches(context);
        }

        return matcher != null && matcher.matches(accept, url);
    }

    private boolean matchesSecFetchDest(String dest, TransactionContext context) {
        switch (dest) {
            case "document":
                return this == DOCUMENT;
            case "iframe":
            case "frame":
            case "fencedframe":
                return this == SUB_DOCUMENT;
            case "script":
            case "worker":
            case "sharedworker":
            case "serviceworker":
            case "audioworklet":
                return this == SCRIPT;
            case "image":
            case "paintworklet":
                return this == IMAGE;
            case "style":
                return this == STYLESHEET;
            case "font":
                return this == FONT;
            case "audio":
            case "video":
            case "track":
                return this == MEDIA;
            case "object":
            case "embed":
                return this == OBJECT;
            case "empty":
                if (this == XML_HTTP_REQUEST) {
                    return true;
                }
                if (this == PING) {
                    return "POST".equalsIgnoreCase(context.getHttpMethod())
                            && "no-cors".equalsIgnoreCase(context.getSecFetchMode());
                }
                if (this == OTHER) {
                    // EventSource / miscellaneous empty-dest fetches
                    String accept = context.getAccept();
                    return accept != null && accept.toLowerCase(Locale.ROOT).contains("text/event-stream");
                }
                return false;
            case "manifest":
            case "report":
            case "xslt":
            default:
                return this == OTHER;
        }
    }
}
