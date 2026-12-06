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

import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.eblocker.server.icap.transaction.Transaction;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import static org.junit.Assert.assertEquals;

public class RemoveTrackingParametersProcessorTest {

    private RemoveTrackingParametersProcessor testee;
    private Transaction transaction;

    @Before
    public void setup() {
        testee = new RemoveTrackingParametersProcessor();
        transaction = Mockito.mock(Transaction.class);
    }

    @Test
    public void process_removes_tracking_params() {

        FullHttpRequest request = makeRequest("https://foo.com/?gclid=ItrackU&x=y&ga_term=trackingTerm");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://foo.com/?x=y", request.uri());
    }

    private DefaultFullHttpRequest makeRequest(String uri) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
    }

    @Test
    public void process_removes_query_for_single_tracking_param() {
        FullHttpRequest request = makeRequest("https://foo.com/?gclid=ItrackU");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://foo.com/", request.uri());
    }

    @Test
    public void process_preserves_escapes() {
        FullHttpRequest request = makeRequest("https://foo.com/path%20%C3%BC?gclid=ItrackU&a%20=b%21&x=y");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://foo.com/path%20%C3%BC?a%20=b%21&x=y", request.uri());
    }

    @Test
    public void process_preserves_fragment() {
        FullHttpRequest request = makeRequest("https://foo.com/path?gclid=ItrackU&a=b#ABC");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://foo.com/path?a=b#ABC", request.uri());
    }

    @Test
    public void process_preserves_port() {
        FullHttpRequest request = makeRequest("https://foo.com:8443/path?gclid=ItrackU&a=b");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://foo.com:8443/path?a=b", request.uri());
    }

    @Test
    public void process_preserves_userinfo() {
        FullHttpRequest request = makeRequest("https://user:password@foo.com/path?gclid=ItrackU&a=b");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://user:password@foo.com/path?a=b", request.uri());
    }

    @Test
    public void process_preserves_empty_key_value() {
        FullHttpRequest request = makeRequest("https://foo.com/?=");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://foo.com/?=", request.uri());
    }

    @Test
    public void process_untouched() {
        FullHttpRequest request = makeRequest("https://foo.com/?a=b&c=d");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://foo.com/?a=b&c=d", request.uri());
    }

    @Test
    public void process_removes_tracking_params_from_referer() {
        FullHttpRequest request = makeRequest("https://foo.com/");
        request.headers().add("Referer", "https://bar.com/?gclid=ItrackU&x=y&ga_term=trackingTerm");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://bar.com/?x=y", request.headers().get("Referer"));
    }

    @Test
    public void process_referer_untouched() {
        FullHttpRequest request = makeRequest("https://foo.com/");
        request.headers().add("Referer", "https://bar.com/?x=y");
        Mockito.when(transaction.getRequest()).thenReturn(request);
        testee.process(transaction);

        assertEquals("https://bar.com/?x=y", request.headers().get("Referer"));
    }

    @Test
    public void process_applies_filter_list_removeparam_and_respects_exceptions() throws Exception {
        String rules = String.join("\n",
                "$removeparam=pjclid",
                "$removeparam=/^__s=[A-Za-z0-9]{6\\,}/",
                "||stripall.example^$removeparam",
                "@@||exempt.example^$removeparam",
                "@@||partial.example^$removeparam=gclid"
        );
        java.util.List<org.eblocker.server.icap.filter.Filter> parsed =
                new org.eblocker.server.icap.filter.FilterParser(org.eblocker.server.icap.filter.easylist.EasyListLineParser::new)
                        .parse(new java.io.ByteArrayInputStream(rules.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        org.eblocker.server.icap.filter.url.QueryParamFilterIndex qpIndex =
                org.eblocker.server.icap.filter.url.QueryParamFilterIndex.fromFilters(parsed);

        org.eblocker.server.icap.filter.FilterManager fm = Mockito.mock(org.eblocker.server.icap.filter.FilterManager.class);
        Mockito.when(fm.getQueryParamFilterIndex()).thenReturn(qpIndex);
        RemoveTrackingParametersProcessor processor = new RemoveTrackingParametersProcessor(fm);

        // Strips custom $removeparam + regex + legacy gclid while preserving legitimate param
        FullHttpRequest req1 = makeRequest("https://news.example/article?pjclid=abc&__s=12345678&gclid=xyz&id=42");
        Transaction tx1 = mockTx(req1);
        processor.process(tx1);
        assertEquals("https://news.example/article?id=42", req1.uri());

        // @@||exempt.example^$removeparam exempts ALL tracking params including legacy gclid
        FullHttpRequest req2 = makeRequest("https://exempt.example/checkout?pjclid=abc&gclid=xyz&id=42");
        Transaction tx2 = mockTx(req2);
        processor.process(tx2);
        assertEquals("https://exempt.example/checkout?pjclid=abc&gclid=xyz&id=42", req2.uri());

        // @@||partial.example^$removeparam=gclid preserves gclid while still stripping pjclid
        FullHttpRequest req3 = makeRequest("https://partial.example/p?pjclid=abc&gclid=xyz&id=42");
        Transaction tx3 = mockTx(req3);
        processor.process(tx3);
        assertEquals("https://partial.example/p?gclid=xyz&id=42", req3.uri());
    }

    private Transaction mockTx(FullHttpRequest req) {
        Transaction tx = Mockito.mock(Transaction.class);
        Mockito.when(tx.getRequest()).thenReturn(req);
        Mockito.when(tx.getUrl()).thenReturn(req.uri());
        Mockito.when(tx.getAccept()).thenReturn("text/html");
        Mockito.when(tx.getSecFetchDest()).thenReturn("document");
        return tx;
    }
}