/*
 * Copyright 2026 eBlocker Open Source UG (haftungsbeschraenkt)
 *
 * Licensed under the EUPL, Version 1.2 or - as soon they will be
 * approved by the European Commission - subsequent versions of the EUPL
 * (the "License"); You may not use this work except in compliance with
 * the License. You may obtain a copy of the License at:
 *
 *   https://joinup.ec.europa.eu/page/eupl-text-11-12
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
 * implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */
package org.eblocker.server.icap.transaction.processor;

import ch.mimo.netty.handler.codec.icap.DefaultIcapRequest;
import ch.mimo.netty.handler.codec.icap.IcapHeaders;
import ch.mimo.netty.handler.codec.icap.IcapMethod;
import ch.mimo.netty.handler.codec.icap.IcapVersion;
import com.sun.net.httpserver.HttpServer;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.eblocker.server.common.data.Device;
import org.eblocker.server.common.network.BaseURLs;
import org.eblocker.server.common.session.Session;
import org.eblocker.server.http.service.DeviceService;
import org.eblocker.server.icap.ch.mimo.icap.IcapTransaction;
import org.eblocker.server.icap.transaction.processor.filter.PatternBlockerUtils;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class UpstreamTlsForwarderProcessorTest {

    private HttpServer server;
    private int serverPort;
    private DeviceService deviceService;
    private BaseURLs baseURLs;
    private PatternBlockerUtils patternBlockerUtils;
    private Session session;
    private Device device;
    private UpstreamTlsForwarderProcessor processor;

    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverPort = server.getAddress().getPort();
        server.start();

        deviceService = mock(DeviceService.class);
        baseURLs = mock(BaseURLs.class);
        patternBlockerUtils = mock(PatternBlockerUtils.class);
        session = mock(Session.class);
        device = mock(Device.class);

        when(session.getDeviceId()).thenReturn("dev1");
        when(session.getShortId()).thenReturn("s1");
        when(deviceService.getDeviceById("dev1")).thenReturn(device);
        when(device.isRoutedThroughTor()).thenReturn(false);
        when(device.isUseAnonymizationService()).thenReturn(false);

        processor = new UpstreamTlsForwarderProcessor(
                deviceService,
                baseURLs,
                patternBlockerUtils,
                "controlbar.eblocker.org"
        );
        processor.setForwarderUrl("http://127.0.0.1:" + serverPort + "/");
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private IcapTransaction newReqmodTransaction(HttpMethod method, String url, byte[] body, boolean withPreview) {
        DefaultIcapRequest icapReq = new DefaultIcapRequest(IcapVersion.ICAP_1_0, IcapMethod.REQMOD, "icap://127.0.0.1:1344/request", "");
        if (withPreview) {
            icapReq.addHeader(IcapHeaders.Names.PREVIEW, "0");
        }
        FullHttpRequest httpReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                method,
                url,
                body != null ? Unpooled.wrappedBuffer(body) : Unpooled.EMPTY_BUFFER
        );
        icapReq.setHttpRequest(httpReq);
        IcapTransaction tx = new IcapTransaction(icapReq);
        tx.setSession(session);
        return tx;
    }

    @Test
    public void forwardsHttpsGetScrubsInternalHeadersAndClearsPreview() {
        AtomicReference<String> seenForwardUrl = new AtomicReference<>();
        AtomicReference<String> seenAcceptEncoding = new AtomicReference<>();
        AtomicReference<String> seenSessionHeader = new AtomicReference<>();

        server.createContext("/", exchange -> {
            seenForwardUrl.set(exchange.getRequestHeaders().getFirst(UpstreamTlsForwarderProcessor.FORWARD_URL_HEADER));
            seenAcceptEncoding.set(exchange.getRequestHeaders().getFirst("Accept-Encoding"));
            seenSessionHeader.set(exchange.getRequestHeaders().getFirst("X-eblocker-session-id"));
            byte[] respBytes = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, respBytes.length);
            exchange.getResponseBody().write(respBytes);
            exchange.close();
        });

        IcapTransaction tx = newReqmodTransaction(HttpMethod.GET, "https://www.miruro-test.example/api/v1/schedule/newest", null, true);
        tx.getRequest().headers().set(HttpHeaders.Names.ACCEPT_ENCODING, "gzip, deflate, br, zstd");
        tx.getRequest().headers().set("X-eblocker-session-id", "abc123");
        tx.getRequest().headers().set("Via", "1.1 eblocker");

        boolean cont = processor.process(tx);

        Assert.assertFalse("Expected processor to handle response transition", cont);
        Assert.assertTrue("Transaction should transition to response", tx.isResponse());
        Assert.assertFalse("Expected complete=false so RESPMOD pipeline executes", tx.isComplete());
        Assert.assertFalse("Expected Preview cleared once upstream response arrived", tx.isPreview());
        Assert.assertEquals(200, tx.getResponse().getStatus().code());
        Assert.assertEquals("{\"ok\":true}", tx.getResponse().content().toString(StandardCharsets.UTF_8));
        Assert.assertEquals("https://www.miruro-test.example/api/v1/schedule/newest", seenForwardUrl.get());
        Assert.assertEquals("gzip, deflate, br", seenAcceptEncoding.get());
        Assert.assertNull(seenSessionHeader.get());
        verify(patternBlockerUtils).countPassedDomain(session, tx);
    }

    @Test
    public void requestsContinueForPostPreviewWithDeclaredBody() {
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(200, 0);
            exchange.close();
        });

        IcapTransaction tx = newReqmodTransaction(HttpMethod.POST, "https://www.miruro-test.example/api/submit", null, true);
        tx.getRequest().headers().set(HttpHeaders.Names.CONTENT_LENGTH, "12");
        tx.setComplete(true); // simulate earlier request processor setting complete

        boolean cont = processor.process(tx);

        Assert.assertFalse(cont);
        Assert.assertTrue(tx.isRequest());
        Assert.assertTrue(tx.isPreview());
        Assert.assertFalse("Expected complete=false to trigger ICAP 100 Continue", tx.isComplete());
        Assert.assertEquals(0, hits.get());
    }

    @Test
    public void forwardsPostBodyAndMarksHeadComplete() {
        AtomicReference<String> seenMethod = new AtomicReference<>();
        AtomicReference<String> seenBody = new AtomicReference<>();
        server.createContext("/", exchange -> {
            seenMethod.set(exchange.getRequestMethod());
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = "accepted".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(201, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });

        IcapTransaction postTx = newReqmodTransaction(
                HttpMethod.POST,
                "https://www.miruro-test.example/api/submit",
                "{\"x\":42}".getBytes(StandardCharsets.UTF_8),
                false
        );
        Assert.assertFalse(processor.process(postTx));
        Assert.assertEquals("POST", seenMethod.get());
        Assert.assertEquals("{\"x\":42}", seenBody.get());
        Assert.assertEquals(201, postTx.getResponse().getStatus().code());

        IcapTransaction headTx = newReqmodTransaction(HttpMethod.HEAD, "https://www.miruro-test.example/ping", null, false);
        Assert.assertFalse(processor.process(headTx));
        Assert.assertTrue("HEAD should skip RESPMOD body pipeline", headTx.isComplete());
    }

    @Test
    public void bypassesIneligibleRequestsAndFallsBackOnProxyError() {
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            exchange.getResponseHeaders().add(UpstreamTlsForwarderProcessor.PROXY_ERROR_HEADER, "1");
            exchange.sendResponseHeaders(502, 0);
            exchange.close();
        });

        // Plain HTTP -> bypass
        Assert.assertTrue(processor.process(newReqmodTransaction(HttpMethod.GET, "http://example.com/", null, false)));
        // Local/RFC1918 -> bypass
        Assert.assertTrue(processor.process(newReqmodTransaction(HttpMethod.GET, "https://10.0.2.2/status", null, false)));
        // Control bar -> bypass
        Assert.assertTrue(processor.process(newReqmodTransaction(HttpMethod.GET, "https://controlbar.eblocker.org/", null, false)));
        // Cert test port -> bypass
        Assert.assertTrue(processor.process(newReqmodTransaction(HttpMethod.GET, "https://example.com:3001/", null, false)));
        // WebSocket upgrade -> bypass
        IcapTransaction wsTx = newReqmodTransaction(HttpMethod.GET, "https://example.com/ws", null, false);
        wsTx.getRequest().headers().set(HttpHeaders.Names.UPGRADE, "websocket");
        Assert.assertTrue(processor.process(wsTx));
        // Tor device -> bypass
        when(device.isRoutedThroughTor()).thenReturn(true);
        Assert.assertTrue(processor.process(newReqmodTransaction(HttpMethod.GET, "https://example.com/", null, false)));
        when(device.isRoutedThroughTor()).thenReturn(false);
        // VPN / anonymized device -> bypass
        when(device.isUseAnonymizationService()).thenReturn(true);
        Assert.assertTrue(processor.process(newReqmodTransaction(HttpMethod.GET, "https://example.com/", null, false)));
        when(device.isUseAnonymizationService()).thenReturn(false);
        Assert.assertEquals(0, hits.get());

        // Upstream proxy error marker -> graceful fallback (returns true as un-transitioned request)
        IcapTransaction errTx = newReqmodTransaction(HttpMethod.GET, "https://www.miruro-test.example/fail", null, false);
        Assert.assertTrue(processor.process(errTx));
        Assert.assertTrue(errTx.isRequest());
        Assert.assertEquals(1, hits.get());
    }
}
