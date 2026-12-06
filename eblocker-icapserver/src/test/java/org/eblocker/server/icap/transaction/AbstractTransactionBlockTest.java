package org.eblocker.server.icap.transaction;

import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.eblocker.server.common.data.IpAddress;
import org.eblocker.server.common.session.Session;
import org.junit.After;
import org.junit.Test;
import org.mockito.Mockito;

import static org.junit.Assert.*;

public class AbstractTransactionBlockTest {

    private static final class StubTransaction extends AbstractTransaction {
        private FullHttpRequest req;
        private FullHttpResponse resp;

        StubTransaction(FullHttpRequest req) {
            super(true, false);
            this.req = req;
            Session s = Mockito.mock(Session.class);
            Mockito.when(s.isWhatIfMode()).thenReturn(false);
            setSession(s);
            setBaseUrl("http://127.0.0.1");
        }

        @Override
        public IpAddress getOriginalClientIP() {
            return null;
        }

        @Override
        public boolean isPreview() {
            return true;
        }

        @Override
        public FullHttpRequest getRequest() {
            return req;
        }

        @Override
        public FullHttpResponse getResponse() {
            return resp;
        }

        @Override
        protected void doSetHttpRequest(FullHttpRequest httpRequest) {
            this.req = httpRequest;
        }

        @Override
        protected void doSetHttpResponse(FullHttpResponse httpResponse) {
            this.resp = httpResponse;
        }
    }

    @Test
    public void blockedHeadFetchAndSubresourcesReturn307AboutBlank() {
        DefaultFullHttpRequest headReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.HEAD, "https://pagead2.googlesyndication.com/fakepage.html");
        headReq.headers().set("Sec-Fetch-Dest", "empty");
        StubTransaction txHead = new StubTransaction(headReq);
        txHead.block();
        assertTrue(txHead.isResponse());
        assertNotNull(txHead.getResponse());
        assertEquals(HttpResponseStatus.TEMPORARY_REDIRECT, txHead.getResponse().status());
        assertEquals("about:blank", txHead.getResponse().headers().get("Location"));
        assertTrue(txHead.isComplete());

        // Even for a URL with a JS surrogate, fetch (Sec-Fetch-Dest: empty) must reject via 307 about:blank
        DefaultFullHttpRequest fetchAd = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js");
        fetchAd.headers().set("Sec-Fetch-Dest", "empty");
        StubTransaction txFetch = new StubTransaction(fetchAd);
        txFetch.block();
        assertTrue(txFetch.isResponse());
        assertEquals(HttpResponseStatus.TEMPORARY_REDIRECT, txFetch.getResponse().status());
        assertEquals("about:blank", txFetch.getResponse().headers().get("Location"));

        // Blocked image returns 307 about:blank (fails image load cleanly instead of loading a 1x1 SVG)
        DefaultFullHttpRequest imgReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "https://ads.example.com/banner.png");
        imgReq.headers().set("Sec-Fetch-Dest", "image");
        StubTransaction txImg = new StubTransaction(imgReq);
        txImg.block();
        assertEquals(HttpResponseStatus.TEMPORARY_REDIRECT, txImg.getResponse().status());
        assertEquals("about:blank", txImg.getResponse().headers().get("Location"));
    }

    @Test
    public void realScriptSurrogateIframeDocumentAndNoContentBehaviorsPreserved() {
        // Real <script> tag for a surrogate URL returns the JS surrogate (200 OK)
        DefaultFullHttpRequest scriptAd = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js");
        scriptAd.headers().set("Sec-Fetch-Dest", "script");
        StubTransaction txScript = new StubTransaction(scriptAd);
        txScript.block();
        assertTrue(txScript.isResponse());
        assertEquals(HttpResponseStatus.OK, txScript.getResponse().status());

        // Blocked iframe returns clean empty HTML (avoids browser error box in ad slot)
        DefaultFullHttpRequest iframeReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "https://ads.example.com/frame.html");
        iframeReq.headers().set("Sec-Fetch-Dest", "iframe");
        StubTransaction txIframe = new StubTransaction(iframeReq);
        txIframe.block();
        assertEquals(HttpResponseStatus.OK, txIframe.getResponse().status());
        assertTrue(txIframe.getResponse().headers().get("Content-Type").startsWith("text/html"));

        // Main-frame document navigation does NOT redirect to about:blank
        DefaultFullHttpRequest docReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "https://ads.example.com/landing");
        docReq.headers().set("Sec-Fetch-Dest", "document");
        StubTransaction txDoc = new StubTransaction(docReq);
        txDoc.block();
        assertEquals(HttpResponseStatus.OK, txDoc.getResponse().status());
        assertNull(txDoc.getResponse().headers().get("Location"));

        // Pattern-blocker function test uses noContent() -> HTTP 204
        DefaultFullHttpRequest checkReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://setup.eblocker.org/_check_/pattern-blocker");
        StubTransaction txCheck = new StubTransaction(checkReq);
        txCheck.noContent();
        assertEquals(HttpResponseStatus.NO_CONTENT, txCheck.getResponse().status());
    }
}
