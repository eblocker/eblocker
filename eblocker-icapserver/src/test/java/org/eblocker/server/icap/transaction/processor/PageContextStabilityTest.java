package org.eblocker.server.icap.transaction.processor;

import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.eblocker.server.common.data.IpAddress;
import org.eblocker.server.common.page.PageContext;
import org.eblocker.server.common.page.PageContextStore;
import org.eblocker.server.common.session.Session;
import org.eblocker.server.icap.transaction.Transaction;
import org.junit.Assert;
import org.junit.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PageContextStabilityTest {

    @Test
    public void preservesBlockedCounterOnSameOriginIframeAndXhrResponses() {
        PageContextStore store = new PageContextStore(100);
        PageContextProcessor processor = new PageContextProcessor(store);

        Session session = mock(Session.class);
        PageContext originCtx = new PageContext(null, "https://9to5mac.com", mock(IpAddress.class));
        when(session.createPageContext(any(), any())).thenReturn(originCtx);
        when(session.getPageContext("https://9to5mac.com/article")).thenReturn(originCtx);

        // 1. Top-level HTML navigation creates/resets context
        FullHttpRequest navReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "https://9to5mac.com/article");
        navReq.headers().set("Sec-Fetch-Dest", "document");
        Transaction navTx = mock(Transaction.class);
        when(navTx.getSession()).thenReturn(session);
        when(navTx.isRequest()).thenReturn(false);
        when(navTx.getUrl()).thenReturn("https://9to5mac.com/article");
        when(navTx.getRequest()).thenReturn(navReq);
        processor.process(navTx);

        // 2. 12 ads blocked during page load
        for (int i = 0; i < 12; i++) {
            originCtx.incrementBlockedAds("https://ad.example/slot" + i);
        }
        Assert.assertEquals(12, originCtx.getBlockedAds());

        // 3. Same-origin iframe & XHR responses must NOT reset counter
        FullHttpRequest iframeReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "https://9to5mac.com/embed/widget");
        iframeReq.headers().set("Sec-Fetch-Dest", "iframe");
        Transaction iframeTx = mock(Transaction.class);
        when(iframeTx.getSession()).thenReturn(session);
        when(iframeTx.isRequest()).thenReturn(false);
        when(iframeTx.getUrl()).thenReturn("https://9to5mac.com/embed/widget");
        when(iframeTx.getReferrer()).thenReturn("https://9to5mac.com/article");
        when(iframeTx.getRequest()).thenReturn(iframeReq);
        processor.process(iframeTx);

        FullHttpRequest xhrReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "https://9to5mac.com/wp-json/feed");
        xhrReq.headers().set("Sec-Fetch-Dest", "empty");
        Transaction xhrTx = mock(Transaction.class);
        when(xhrTx.getSession()).thenReturn(session);
        when(xhrTx.isRequest()).thenReturn(false);
        when(xhrTx.getUrl()).thenReturn("https://9to5mac.com/wp-json/feed");
        when(xhrTx.getReferrer()).thenReturn("https://9to5mac.com/article");
        when(xhrTx.getRequest()).thenReturn(xhrReq);
        processor.process(xhrTx);

        Assert.assertEquals("Same-origin iframe/XHR must not reset blocked ad counter", 12, originCtx.getBlockedAds());

        // 4. Genuine new top-level navigation DOES reset the counter
        processor.process(navTx);
        Assert.assertEquals(0, originCtx.getBlockedAds());
    }

    @Test
    public void fallsBackToOriginHeaderWhenRefererIsStripped() {
        PageContextStore store = new PageContextStore(100);
        PageContextProcessor processor = new PageContextProcessor(store);

        Session session = mock(Session.class);
        PageContext originCtx = new PageContext(null, "https://adblock.turtlecute.org", mock(IpAddress.class));
        when(session.getPageContext("https://adblock.turtlecute.org")).thenReturn(originCtx);

        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "https://ads.example/ping");
        req.headers().set("Origin", "https://adblock.turtlecute.org");
        Transaction tx = mock(Transaction.class);
        when(tx.getSession()).thenReturn(session);
        when(tx.isRequest()).thenReturn(true);
        when(tx.getReferrer()).thenReturn(null);
        when(tx.getRequest()).thenReturn(req);

        processor.process(tx);
        org.mockito.Mockito.verify(tx).setPageContext(originCtx);
    }
}
