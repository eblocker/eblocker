package org.eblocker.server.icap.transaction.processor;

import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.eblocker.server.common.data.Ip4Address;
import org.eblocker.server.common.network.BaseURLs;
import org.eblocker.server.common.network.NetworkInterfaceWrapper;
import org.eblocker.server.common.service.FeatureServiceSubscriber;
import org.eblocker.server.common.session.Session;
import org.eblocker.server.common.session.UserAgentInfo;
import org.eblocker.server.common.ssl.SslCertificateClientInstallationTracker;
import org.eblocker.server.common.ssl.SslService;
import org.eblocker.server.common.service.FilterStatisticsService;
import org.eblocker.server.icap.filter.content.ContentFilterService;
import org.eblocker.server.icap.transaction.Injections;
import org.eblocker.server.icap.transaction.Transaction;
import org.junit.Assert;
import org.junit.Test;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CloudflareZstdAndCoepCompatTest {

    @Test
    public void stripsUnsupportedZstdOnHtmlEvenWhenDntIsDisabled() {
        FeatureServiceSubscriber featureService = mock(FeatureServiceSubscriber.class);
        when(featureService.getDntHeaderState()).thenReturn(false);
        SetDntHeaderProcessor processor = new SetDntHeaderProcessor(featureService);

        // HTML document request advertising zstd -> stripped to gzip, deflate, br
        FullHttpRequest htmlReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "https://canyoublockit.com/extreme-test/");
        htmlReq.headers().set("Accept-Encoding", "gzip, deflate, br, zstd");
        htmlReq.headers().set("Sec-Fetch-Dest", "document");
        Transaction htmlTx = mock(Transaction.class);
        when(htmlTx.isResponse()).thenReturn(false);
        when(htmlTx.getRequest()).thenReturn(htmlReq);
        when(htmlTx.getAccept()).thenReturn("text/html,application/xhtml+xml");

        processor.process(htmlTx);
        Assert.assertEquals("gzip, deflate, br", htmlReq.headers().get("Accept-Encoding"));
        verify(htmlTx).setHeadersChanged(true);

        // Non-HTML image request -> Accept-Encoding left untouched
        FullHttpRequest imgReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "https://canyoublockit.com/logo.png");
        imgReq.headers().set("Accept-Encoding", "gzip, deflate, br, zstd");
        imgReq.headers().set("Sec-Fetch-Dest", "image");
        Transaction imgTx = mock(Transaction.class);
        when(imgTx.isResponse()).thenReturn(false);
        when(imgTx.getRequest()).thenReturn(imgReq);
        when(imgTx.getAccept()).thenReturn("image/avif,image/webp,*/*");

        processor.process(imgTx);
        Assert.assertEquals("gzip, deflate, br, zstd", imgReq.headers().get("Accept-Encoding"));
        verify(imgTx, never()).setHeadersChanged(true);
    }

    @Test
    public void skipsSslCheckInjectionOnTurnstileIframeAndCoepPages() {
        SslService sslService = mock(SslService.class);
        when(sslService.isCaAvailable()).thenReturn(true);
        SslCertificateClientInstallationTracker tracker = mock(SslCertificateClientInstallationTracker.class);
        when(tracker.isCaCertificateInstalled(anyString(), anyString()))
                .thenReturn(SslCertificateClientInstallationTracker.Status.UNKNOWN);
        BaseURLs baseURLs = mock(BaseURLs.class);
        NetworkInterfaceWrapper net = mock(NetworkInterfaceWrapper.class);
        when(net.getFirstIPv4Address()).thenReturn(mock(Ip4Address.class));

        InsertClientSslCheckProcessor processor = new InsertClientSslCheckProcessor(
                "classpath:html-inlays/out/js/ssl-test.min.js", 8443, 8444, baseURLs, net, sslService, tracker);

        Session session = mock(Session.class);
        UserAgentInfo ua = mock(UserAgentInfo.class);
        when(ua.isBrowser()).thenReturn(true);
        when(session.getUserAgentInfo()).thenReturn(ua);
        when(session.getDeviceId()).thenReturn("dev-1");
        when(session.getUserAgent()).thenReturn("Chrome/130");

        // 1. Cloudflare Turnstile URL
        Injections inj1 = mock(Injections.class);
        Transaction tx1 = mock(Transaction.class);
        when(tx1.getContentType()).thenReturn("text/html");
        when(tx1.getSession()).thenReturn(session);
        when(tx1.getUrl()).thenReturn("https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b/turnstile");
        when(tx1.getInjections()).thenReturn(inj1);
        processor.process(tx1);
        verify(inj1, never()).inject(anyString());

        // 2. Iframe document
        FullHttpRequest iframeReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "https://example.com/embed");
        iframeReq.headers().set("Sec-Fetch-Dest", "iframe");
        Injections inj2 = mock(Injections.class);
        Transaction tx2 = mock(Transaction.class);
        when(tx2.getContentType()).thenReturn("text/html");
        when(tx2.getSession()).thenReturn(session);
        when(tx2.getUrl()).thenReturn("https://example.com/embed");
        when(tx2.getRequest()).thenReturn(iframeReq);
        when(tx2.getInjections()).thenReturn(inj2);
        processor.process(tx2);
        verify(inj2, never()).inject(anyString());

        // 3. COEP: require-corp response
        FullHttpResponse coepResp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        coepResp.headers().set("Cross-Origin-Embedder-Policy", "require-corp");
        Injections inj3 = mock(Injections.class);
        Transaction tx3 = mock(Transaction.class);
        when(tx3.getContentType()).thenReturn("text/html");
        when(tx3.getSession()).thenReturn(session);
        when(tx3.getUrl()).thenReturn("https://wasm-app.example/");
        when(tx3.getResponse()).thenReturn(coepResp);
        when(tx3.getInjections()).thenReturn(inj3);
        processor.process(tx3);
        verify(inj3, never()).inject(anyString());
    }

    @Test
    public void skipsContentFilterOnCloudflareChallengePlatform() {
        ContentFilterService cfs = mock(ContentFilterService.class);
        FilterStatisticsService stats = mock(FilterStatisticsService.class);
        ContentFilterProcessor processor = new ContentFilterProcessor(cfs, stats);

        Transaction tx = mock(Transaction.class);
        when(tx.isResponse()).thenReturn(true);
        when(tx.isPreview()).thenReturn(false);
        when(tx.getContentType()).thenReturn("text/html");
        when(tx.getUrl()).thenReturn("https://example.com/cdn-cgi/challenge-platform/orchestrate/chl_page/v1");

        processor.process(tx);
        verify(cfs, never()).getHtmlToInject(anyString());
    }
}
