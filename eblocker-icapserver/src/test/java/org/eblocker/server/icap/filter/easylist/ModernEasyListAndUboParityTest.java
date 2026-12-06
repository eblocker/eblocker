/*
 * Copyright 2026 eBlocker Open Source GmbH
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
package org.eblocker.server.icap.filter.easylist;

import org.eblocker.server.common.transaction.Decision;
import org.eblocker.server.common.transaction.ImmutableTransactionContext;
import org.eblocker.server.common.util.UrlUtils;
import org.eblocker.server.icap.filter.Filter;
import org.eblocker.server.icap.filter.FilterParser;
import org.eblocker.server.icap.filter.TestContext;
import org.eblocker.server.icap.filter.content.ContentFilter;
import org.eblocker.server.icap.filter.content.ContentFilterParser;
import org.eblocker.server.icap.filter.url.NetworkFilterIndex;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;

public class ModernEasyListAndUboParityTest {

    private static final String CHROME_DOC_ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8";

    @Test
    public void testChromeHtmlNavigationNeverBlockedByImageOrSubdocumentOrThirdPartyRules() {
        List<Filter> filters = parseRules(
                "||example.com^$image",
                "||example.com^$subdocument",
                "||example.com^$third-party",
                "||example.com^$3p",
                "||example.com^"
        );
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(filters);

        // Real Chrome top-level navigation with Sec-Fetch-Dest: document
        TestContext chromeHttpsDoc = new TestContext("https://www.example.com/", null, CHROME_DOC_ACCEPT)
                .withSecFetchDest("document")
                .withSecFetchSite("none")
                .withSecFetchMode("navigate");
        Assert.assertEquals(Decision.NO_DECISION, index.filter(chromeHttpsDoc).getDecision());

        // Plain HTTP top-level navigation (no Sec-Fetch-Dest, Chrome Accept includes image/avif,image/webp)
        TestContext chromeHttpDoc = new TestContext("http://www.example.com/", null, CHROME_DOC_ACCEPT);
        Assert.assertEquals(Decision.NO_DECISION, index.filter(chromeHttpDoc).getDecision());

        // Subresource image on example.com IS blocked by ||example.com^$image
        TestContext realImg = new TestContext("https://www.example.com/ad.png", "https://www.example.com/", "image/avif,image/webp,*/*")
                .withSecFetchDest("image")
                .withSecFetchSite("same-origin");
        Assert.assertEquals(Decision.BLOCK, index.filter(realImg).getDecision());

        // Iframe (subdocument) on another site IS blocked by ||example.com^$subdocument
        TestContext iframe = new TestContext("https://www.example.com/embed.html", "https://news.org/", CHROME_DOC_ACCEPT)
                .withSecFetchDest("iframe")
                .withSecFetchSite("cross-site");
        Assert.assertEquals(Decision.BLOCK, index.filter(iframe).getDecision());
    }

    @Test
    public void testExplicitDocumentAndAllRulesBlockTopLevelNavigations() {
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(parseRules(
                "||malware.example^$document",
                "||phish.example^$doc",
                "||scam.example^$all"
        ));

        for (String url : new String[]{"https://malware.example/", "https://phish.example/", "https://scam.example/"}) {
            TestContext doc = new TestContext(url, null, CHROME_DOC_ACCEPT)
                    .withSecFetchDest("document")
                    .withSecFetchSite("none");
            Assert.assertEquals("Expected strict block for " + url, Decision.BLOCK, index.filter(doc).getDecision());
        }
    }

    @Test
    public void testModernUboAndAdGuardAliases() {
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(parseRules(
                "||tracker.example^$3p",
                "||selftrack.example/t.js$1p,script",
                "||api.example/collect$xhr,from=news.example",
                "||cdn.example/banner.css$css",
                "||embed.example/frame$frame",
                "||fonts.example/f.woff2$font",
                "||video.example/ad.mp4$media",
                "||beacon.example/log$ping"
        ));

        // $3p blocks cross-site, allows first-party
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://tracker.example/p.js", "https://news.example/", "*/*")
                        .withSecFetchDest("script").withSecFetchSite("cross-site")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://tracker.example/p.js", "https://tracker.example/", "*/*")
                        .withSecFetchDest("script").withSecFetchSite("same-origin")).getDecision());

        // $1p,script blocks first-party script, allows cross-site
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://selftrack.example/t.js", "https://selftrack.example/", "*/*")
                        .withSecFetchDest("script").withSecFetchSite("same-origin")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://selftrack.example/t.js", "https://other.example/", "*/*")
                        .withSecFetchDest("script").withSecFetchSite("cross-site")).getDecision());

        // $xhr,from=news.example
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://api.example/collect", "https://news.example/", "*/*")
                        .withSecFetchDest("empty").withSecFetchSite("cross-site")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://api.example/collect", "https://other.example/", "*/*")
                        .withSecFetchDest("empty").withSecFetchSite("cross-site")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://api.example/collect", "https://news.example/", "text/css")
                        .withSecFetchDest("style").withSecFetchSite("cross-site")).getDecision());

        // $css, $frame, $font, $media, $ping
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://cdn.example/banner.css", "https://news.example/", "text/css")
                        .withSecFetchDest("style")).getDecision());
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://embed.example/frame", "https://news.example/", CHROME_DOC_ACCEPT)
                        .withSecFetchDest("iframe")).getDecision());
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://fonts.example/f.woff2", "https://news.example/", "*/*")
                        .withSecFetchDest("font")).getDecision());
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://video.example/ad.mp4", "https://news.example/", "*/*")
                        .withSecFetchDest("video")).getDecision());
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://beacon.example/log", "https://news.example/", "*/*")
                        .withSecFetchDest("empty").withSecFetchMode("no-cors").withHttpMethod("POST")).getDecision());
    }

    @Test
    public void testExceptionSubstringAndRegexRulesWork() {
        // Previously broken by ^@@(.*)\|?$ typo in EasyListRuleType.EXCEPTION_END!
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(parseRules(
                "/otBannerSdk.js",
                "@@/scripttemplates/",
                "||ads.example.com^",
                "@@/^https?:\\/\\/ads\\.example\\.com\\/ok\\/[0-9]+\\.js/"
        ));

        Assert.assertEquals(Decision.PASS, index.filter(
                new TestContext("https://cdn.cookielaw.org/scripttemplates/2026.1/otBannerSdk.js", "https://stackoverflow.com/", "*/*")
                        .withSecFetchDest("script")).getDecision());

        Assert.assertEquals(Decision.PASS, index.filter(
                new TestContext("https://ads.example.com/ok/12345.js", "https://site.org/", "*/*")
                        .withSecFetchDest("script")).getDecision());

        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://ads.example.com/bad/track.js", "https://site.org/", "*/*")
                        .withSecFetchDest("script")).getDecision());
    }

    @Test
    public void testCosmeticOnlyExceptionsDoNotWhitelistNetworkTrackers() {
        // @@||github.com^$generichide must NOT whitelist collector.github.com!
        Assert.assertNull(new EasyListLineParser().parseLine("@@||github.com^$generichide"));
        Assert.assertNull(new EasyListLineParser().parseLine("@@||amazon.com^$elemhide"));
        Assert.assertNull(new EasyListLineParser().parseLine("@@||wikipedia.org^$ghide"));
        Assert.assertNull(new EasyListLineParser().parseLine("@@||example.org^$ehide,ghide"));

        // Combined with $document, it IS a valid network document exception
        Assert.assertNotNull(new EasyListLineParser().parseLine("@@||example.org^$document,elemhide"));
    }

    @Test
    public void testCrossListPrecedenceBadfilterAndImportant() {
        List<Filter> list1 = parseRules(
                "||cdn.privacy-mgmt.com/wrapper/v2/pv-data?",
                "||overblocked.example^$script",
                "||strict-tracker.example^$important"
        );
        List<Filter> list2Unbreak = parseRules(
                "@@||cdn.privacy-mgmt.com/wrapper/",
                "||overblocked.example^$script,badfilter",
                "@@||strict-tracker.example^"
        );

        NetworkFilterIndex index = new NetworkFilterIndex(list1, list2Unbreak);

        // Cross-list @@ exception overrides List 1 block
        Assert.assertEquals(Decision.PASS, index.filter(
                new TestContext("https://cdn.privacy-mgmt.com/wrapper/v2/pv-data?env=prod", "https://www.bbc.com/", "*/*")
                        .withSecFetchDest("empty")).getDecision());

        // Cross-list $badfilter completely disables ||overblocked.example^$script
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://overblocked.example/app.js", "https://site.org/", "*/*")
                        .withSecFetchDest("script")).getDecision());

        // $important block overrides normal @@ exception
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://strict-tracker.example/t.js", "https://site.org/", "*/*")
                        .withSecFetchDest("script")).getDecision());
    }

    @Test
    public void testToDenyallowMethodAndEntityWildcards() {
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(parseRules(
                "*$3p,script,domain=strictsite.example,denyallow=trusted-cdn.example",
                "||analytics.example/api$method=post",
                "/telemetry/$to=metrics.example|~ok.metrics.example",
                "||ad.example^$domain=google.*"
        ));

        // denyallow lets trusted-cdn.example through while blocking other 3p scripts on strictsite.example
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://trusted-cdn.example/app.js", "https://strictsite.example/", "*/*")
                        .withSecFetchDest("script").withSecFetchSite("cross-site")).getDecision());
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://evil-ad.example/ad.js", "https://strictsite.example/", "*/*")
                        .withSecFetchDest("script").withSecFetchSite("cross-site")).getDecision());

        // method=post
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://analytics.example/api", "https://site.org/", "*/*")
                        .withSecFetchDest("empty").withHttpMethod("POST")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://analytics.example/api", "https://site.org/", "*/*")
                        .withSecFetchDest("empty").withHttpMethod("GET")).getDecision());

        // to=
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://sub.metrics.example/telemetry/v1", "https://site.org/", "*/*")
                        .withSecFetchDest("empty")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://ok.metrics.example/telemetry/v1", "https://site.org/", "*/*")
                        .withSecFetchDest("empty")).getDecision());

        // Entity wildcard domain=google.*
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://ad.example/x.js", "https://www.google.co.uk/", "*/*")
                        .withSecFetchDest("script")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://ad.example/x.js", "https://google.evil.com/", "*/*")
                        .withSecFetchDest("script")).getDecision());
    }

    @Test
    public void testCaseInsensitivityAndMatchCase() {
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(parseRules(
                "||AdServer.Example/Banner.JS",
                "/ExactCase/$match-case"
        ));

        // Default case-insensitive
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://adserver.example/banner.js", "https://site.org/", "*/*")
                        .withSecFetchDest("script")).getDecision());

        // $match-case enforces exact case
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://site.org/ExactCase/1.js", "https://site.org/", "*/*")
                        .withSecFetchDest("script")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://site.org/exactcase/1.js", "https://site.org/", "*/*")
                        .withSecFetchDest("script")).getDecision());
    }

    @Test
    public void testFailClosedUnsupportedOptionsAndEmptyRules() {
        String[] mustDrop = {
                "",
                "   ",
                "*",
                "*$document",
                "$ping",
                "$removeparam",
                "$removeparam=a|b",
                "$removeparam=/[unclosed/",
                "||example.com^$redirect-rule=noopjs",
                "||example.com^$replace=/foo/bar/g",
                "||example.com^$header=content-type:text/html",
                "||example.com^$cookie=tracking",
                "||example.com^$stealth=referrer",
                "||example.com^$urlskip=url",
                "||example.com^$popunder",
                "||example.com^$unknownoption=123",
                "example.com##.ad-banner",
                "example.com#$#body { overflow: auto !important; }",
                "example.com#?#.item:has-text(Sponsored)",
                "example.com##^script:has-text(adblock)",
                "example.com$$script[tag-content=\"ads\"]"
        };
        for (String rule : mustDrop) {
            Assert.assertNull("Expected rule to be dropped safely: " + rule, new EasyListLineParser().parseLine(rule));
        }
    }

    @Test
    public void testPopupBlockingSemanticsAndSafety() {
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(parseRules(
                "||popup-ad.example^$popup",
                "://kaa.lt^$frame,popup,1p"
        ));

        // 1. Cross-site popup navigation with Referer -> BLOCK
        ImmutableTransactionContext crossSitePopup = new ImmutableTransactionContext(
                null, "https://popup-ad.example/offer", "https://streaming.example/ep-1",
                "popup-ad.example", "streaming.example", "text/html", null, null, true,
                "document", "cross-site", "navigate", null, "GET", null);
        Assert.assertEquals(Decision.BLOCK, index.filter(crossSitePopup).getDecision());

        // 2. Direct address-bar visit (no Referer) -> NOT blocked
        ImmutableTransactionContext directVisit = new ImmutableTransactionContext(
                null, "https://popup-ad.example/offer", null,
                "popup-ad.example", null, "text/html", null, null, false,
                "document", "none", "navigate", null, "GET", null);
        Assert.assertNotEquals(Decision.BLOCK, index.filter(directVisit).getDecision());

        // 3. Same-site link click on kaa.lt (1p document) -> NOT blocked by ://kaa.lt^$frame,popup,1p
        ImmutableTransactionContext sameSiteNav = new ImmutableTransactionContext(
                null, "https://kaa.lt/show/ep-2", "https://kaa.lt/",
                "kaa.lt", "kaa.lt", "text/html", null, null, false,
                "document", "same-origin", "navigate", null, "GET", null);
        Assert.assertNotEquals(Decision.BLOCK, index.filter(sameSiteNav).getDecision());

        // 4. Same-site iframe on kaa.lt -> STILL BLOCKED by ://kaa.lt^$frame,popup,1p
        ImmutableTransactionContext sameSiteFrame = new ImmutableTransactionContext(
                null, "https://kaa.lt/god", "https://kaa.lt/",
                "kaa.lt", "kaa.lt", "text/html", null, null, false,
                "iframe", "same-origin", "navigate", null, "GET", null);
        Assert.assertEquals(Decision.BLOCK, index.filter(sameSiteFrame).getDecision());
    }

    @Test
    public void testRemoveParamFullUboSemanticsAndNeverBlocks() {
        List<Filter> filters = parseRules(
                "$removeparam=utm_source",
                "$queryprune=pjclid",
                "$removeparam=elq,to=~exempt.example.com",
                "$removeparam=/^__s=[A-Za-z0-9]{6\\,}/",
                "$removeparam=/^utm_custom\\d+/i",
                "||stripall.example.com^$removeparam",
                "||keepid.example.com^$removeparam=~id",
                "@@||allowall.example.com^$removeparam",
                "@@||allowutm.example.com^$removeparam=utm_source",
                "$removeparam=forced_p,important",
                "$removeparam=bad_p",
                "$removeparam=bad_p,badfilter",
                "||doconly.example.com^$doc,removeparam=/^ref_\\d+=.*$/"
        );

        // 1. $removeparam rules MUST NEVER block or allowlist in NetworkFilterIndex
        NetworkFilterIndex netIndex = NetworkFilterIndex.fromFilters(filters);
        Assert.assertEquals(0, netIndex.size());
        Assert.assertEquals(Decision.NO_DECISION, netIndex.filter(
                new TestContext("https://stripall.example.com/p?a=1&b=2", null, CHROME_DOC_ACCEPT)
                        .withSecFetchDest("document")).getDecision());

        // 2. QueryParamFilterIndex applies exact uBlock Origin semantics
        org.eblocker.server.icap.filter.url.QueryParamFilterIndex qpIndex =
                org.eblocker.server.icap.filter.url.QueryParamFilterIndex.fromFilters(filters);

        // Exact param name (case-sensitive) and $queryprune alias
        Assert.assertEquals("https://site.com/page?q=hello",
                qpIndex.filterUrl(new TestContext("https://site.com/page?utm_source=fb&pjclid=9&q=hello").withSecFetchDest("document")).orElse(null));
        Assert.assertFalse(qpIndex.filterUrl(new TestContext("https://site.com/page?UTM_SOURCE=fb&q=hello").withSecFetchDest("document")).isPresent());

        // to=~exempt.example.com
        Assert.assertFalse(qpIndex.filterUrl(new TestContext("https://exempt.example.com/a?elq=123&x=1").withSecFetchDest("document")).isPresent());
        Assert.assertEquals("https://other.example.com/a?x=1",
                qpIndex.filterUrl(new TestContext("https://other.example.com/a?elq=123&x=1").withSecFetchDest("document")).orElse(null));

        // Escaped comma in regex quantifier {6\,} and case-insensitive regex
        Assert.assertEquals("https://site.com/a?x=1",
                qpIndex.filterUrl(new TestContext("https://site.com/a?__s=abcdef12&x=1").withSecFetchDest("document")).orElse(null));
        Assert.assertFalse(qpIndex.filterUrl(new TestContext("https://site.com/a?__s=abc&x=1").withSecFetchDest("document")).isPresent());
        Assert.assertEquals("https://site.com/a?x=1",
                qpIndex.filterUrl(new TestContext("https://site.com/a?UTM_CUSTOM12=foo&x=1").withSecFetchDest("document")).orElse(null));

        // Strip all & inverted keep-only
        Assert.assertEquals("https://stripall.example.com/p#frag",
                qpIndex.filterUrl(new TestContext("https://stripall.example.com/p?a=1&b=2#frag").withSecFetchDest("document")).orElse(null));
        Assert.assertEquals("https://keepid.example.com/p?id=42",
                qpIndex.filterUrl(new TestContext("https://keepid.example.com/p?id=42&utm=1&ref=2").withSecFetchDest("document")).orElse(null));

        // @@$removeparam except-all cancels normal rules, but $important still strips
        Assert.assertEquals("https://allowall.example.com/p?utm_source=1&keep=3",
                qpIndex.filterUrl(new TestContext("https://allowall.example.com/p?utm_source=1&forced_p=2&keep=3").withSecFetchDest("document")).orElse(null));

        // Specific @@$removeparam=utm_source cancels only utm_source, not elq
        Assert.assertEquals("https://allowutm.example.com/p?utm_source=1&keep=3",
                qpIndex.filterUrl(new TestContext("https://allowutm.example.com/p?utm_source=1&elq=2&keep=3").withSecFetchDest("document")).orElse(null));

        // $badfilter disables $removeparam=bad_p
        Assert.assertFalse(qpIndex.filterUrl(new TestContext("https://site.com/p?bad_p=1&keep=2").withSecFetchDest("document")).isPresent());

        // $doc,removeparam=/^ref_\d+$/ applies only to document, not xhr
        Assert.assertEquals("https://doconly.example.com/p?keep=2",
                qpIndex.filterUrl(new TestContext("https://doconly.example.com/p?ref_42=abc&keep=2", null, CHROME_DOC_ACCEPT).withSecFetchDest("document")).orElse(null));
        Assert.assertFalse(qpIndex.filterUrl(new TestContext("https://doconly.example.com/p?ref_42=abc&keep=2", "https://doconly.example.com/", "*/*").withSecFetchDest("empty")).isPresent());
    }

    @Test
    public void testEasyListIncludeExpanderConditionalSecurityAndCycles() throws IOException {
        java.util.Map<String, String> remote = new java.util.HashMap<>();
        remote.put("https://lists.example.org/filters/main.txt", String.join("\n",
                "! Title: Main",
                "||root-ad.example^",
                "!#include sub-2026.txt",
                "!#include missing-404.txt",
                "!#include https://evil.other.org/ssrf.txt",
                "!#if env_mobile",
                "!#include mobile-only.txt",
                "!#endif"
        ));
        remote.put("https://lists.example.org/filters/sub-2026.txt", String.join("\n",
                "||sub-2026-ad.example^",
                "!#include nested/deep.txt",
                "!#include main.txt"
        ));
        remote.put("https://lists.example.org/filters/nested/deep.txt", "||deep-ad.example^\n");
        remote.put("https://lists.example.org/filters/mobile-only.txt", "||mobile-should-not-fetch.example^\n");
        remote.put("https://evil.other.org/ssrf.txt", "||evil-ssrf.example^\n");

        java.util.List<String> fetchedUrls = new java.util.ArrayList<>();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        EasyListIncludeExpander.expand("https://lists.example.org/filters/main.txt", url -> {
            fetchedUrls.add(url);
            String body = remote.get(url);
            if (body == null) {
                throw new IOException("404 Not Found: " + url);
            }
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        }, out);

        // Must never fetch inactive !#if env_mobile include or cross-origin URL
        Assert.assertFalse(fetchedUrls.contains("https://lists.example.org/filters/mobile-only.txt"));
        Assert.assertFalse(fetchedUrls.contains("https://evil.other.org/ssrf.txt"));

        // Expanded list parses all valid root, child, and nested rules without failing on 404 or cycles
        List<Filter> filters = new FilterParser(EasyListLineParser::new)
                .parse(new ByteArrayInputStream(out.toByteArray()));
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(filters);

        Assert.assertEquals(Decision.BLOCK, index.filter(new TestContext("https://root-ad.example/a.js").withSecFetchDest("script")).getDecision());
        Assert.assertEquals(Decision.BLOCK, index.filter(new TestContext("https://sub-2026-ad.example/a.js").withSecFetchDest("script")).getDecision());
        Assert.assertEquals(Decision.BLOCK, index.filter(new TestContext("https://deep-ad.example/a.js").withSecFetchDest("script")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(new TestContext("https://mobile-should-not-fetch.example/a.js").withSecFetchDest("script")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(new TestContext("https://evil-ssrf.example/a.js").withSecFetchDest("script")).getDecision());
    }

    @Test
    public void testStreamingCompactDomainTableAndOutOfOrderBadfilter() {
        NetworkFilterIndex.StreamingSession session = new NetworkFilterIndex.StreamingSession();
        // Stream List 1 (id=10, ADS): plain domain blocks + $3p + $1p
        session.accept(org.eblocker.server.icap.filter.Category.ADS, new EasyListLineParser().parseLine("||compact-ad.example^"), 10);
        session.accept(org.eblocker.server.icap.filter.Category.ADS, new EasyListLineParser().parseLine("||compact-3p.example^$3p"), 10);
        session.accept(org.eblocker.server.icap.filter.Category.ADS, new EasyListLineParser().parseLine("||compact-disabled.example^"), 10);
        session.accept(org.eblocker.server.icap.filter.Category.ADS, new EasyListLineParser().parseLine("||compact-both.example^"), 10);
        session.accept(org.eblocker.server.icap.filter.Category.ADS, new EasyListLineParser().parseLine("||compact-both.example^$3p"), 10);
        // Stream List 2 (id=20, TRACKER_BLOCKER): out-of-order $badfilter + cross-list @@ exception
        session.accept(org.eblocker.server.icap.filter.Category.TRACKER_BLOCKER, new EasyListLineParser().parseLine("||compact-disabled.example^$badfilter"), 20);
        session.accept(org.eblocker.server.icap.filter.Category.TRACKER_BLOCKER, new EasyListLineParser().parseLine("||compact-both.example^$badfilter"), 20);
        session.accept(org.eblocker.server.icap.filter.Category.TRACKER_BLOCKER, new EasyListLineParser().parseLine("@@||allowed.compact-ad.example^"), 20);

        NetworkFilterIndex.StreamingResult result = session.finish();
        NetworkFilterIndex ads = result.getIndexesByCategory().get(org.eblocker.server.icap.filter.Category.ADS);

        // Plain compact domain blocks subresource & preserves sourceId
        org.eblocker.server.icap.filter.FilterResult blocked = ads.filter(
                new TestContext("https://sub.compact-ad.example/ad.js", "https://news.example/", "*/*").withSecFetchDest("script"));
        Assert.assertEquals(Decision.BLOCK, blocked.getDecision());
        Assert.assertEquals("||compact-ad.example^", blocked.getDecider().getDefinition());
        Assert.assertEquals(10, ((org.eblocker.server.icap.filter.AbstractFilter) blocked.getDecider()).getSourceId());

        // Plain compact domain MUST NOT block top-level document navigation
        Assert.assertEquals(Decision.NO_DECISION, ads.filter(
                new TestContext("https://compact-ad.example/", null, CHROME_DOC_ACCEPT).withSecFetchDest("document")).getDecision());

        // Cross-list @@ exception overrides compact domain block
        Assert.assertEquals(Decision.PASS, ads.filter(
                new TestContext("https://allowed.compact-ad.example/ok.js", "https://news.example/", "*/*").withSecFetchDest("script")).getDecision());

        // $3p compact domain blocks third-party but allows first-party
        Assert.assertEquals(Decision.BLOCK, ads.filter(
                new TestContext("https://compact-3p.example/t.js", "https://news.example/", "*/*").withSecFetchDest("script").withSecFetchSite("cross-site")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, ads.filter(
                new TestContext("https://compact-3p.example/t.js", "https://compact-3p.example/", "*/*").withSecFetchDest("script").withSecFetchSite("same-origin")).getDecision());

        // Out-of-order $badfilter disables plain compact domain cleanly
        Assert.assertEquals(Decision.NO_DECISION, ads.filter(
                new TestContext("https://compact-disabled.example/x.js", "https://news.example/", "*/*").withSecFetchDest("script")).getDecision());

        // $badfilter on ||compact-both.example^ disables ONLY plain flag while leaving ||compact-both.example^$3p active
        Assert.assertEquals(Decision.NO_DECISION, ads.filter(
                new TestContext("https://compact-both.example/x.js", "https://compact-both.example/", "*/*").withSecFetchDest("script").withSecFetchSite("same-origin")).getDecision());
        Assert.assertEquals(Decision.BLOCK, ads.filter(
                new TestContext("https://compact-both.example/x.js", "https://news.example/", "*/*").withSecFetchDest("script").withSecFetchSite("cross-site")).getDecision());
    }

    @Test
    public void testPreprocessorConditionalsInFilterParser() throws IOException {
        String list = String.join("\n",
                "! Title: Test",
                "!#if env_mobile",
                "||mobile-only.example^",
                "!#else",
                "||desktop-active.example^",
                "!#endif",
                "!#if (ext_ublock || adguard)",
                "||ubo-active.example^",
                "!#endif",
                "!#if cap_html_filtering",
                "||html-only.example^",
                "!#endif"
        );
        List<Filter> filters = new FilterParser(EasyListLineParser::new)
                .parse(new ByteArrayInputStream(list.getBytes(StandardCharsets.UTF_8)));
        Assert.assertEquals(2, filters.size());
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(filters);
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://mobile-only.example/a.js").withSecFetchDest("script")).getDecision());
        Assert.assertEquals(Decision.NO_DECISION, index.filter(
                new TestContext("https://html-only.example/a.js").withSecFetchDest("script")).getDecision());
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://desktop-active.example/a.js").withSecFetchDest("script")).getDecision());
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://ubo-active.example/a.js").withSecFetchDest("script")).getDecision());
    }

    @Test
    public void testPublicSuffixThirdPartyAccuracy() {
        Assert.assertTrue(UrlUtils.isSameSite("www.bbc.co.uk", "static.bbc.co.uk"));
        Assert.assertFalse(UrlUtils.isSameSite("a.co.uk", "b.co.uk"));
        Assert.assertFalse(UrlUtils.isSameSite("foo.org.uk", "bar.org.uk"));
        Assert.assertTrue(UrlUtils.isSameSite("sub.example.com.au", "example.com.au"));
    }

    @Test
    public void testEndAnchoredDomainSeparatorDoesNotMatchArbitraryPaths() {
        NetworkFilterIndex index = NetworkFilterIndex.fromFilters(parseRules(
                "||googleadservices.com^",
                "@@||www.googleadservices.com^|"
        ));
        // Exact root with trailing slash matches @@||www.googleadservices.com^|
        Assert.assertEquals(Decision.PASS, index.filter(
                new TestContext("https://www.googleadservices.com/", "https://site.org/", "*/*")
                        .withSecFetchDest("script")).getDecision());
        // Subpath /pagead/conversion_async.js MUST NOT match @@||www.googleadservices.com^| (still blocked!)
        Assert.assertEquals(Decision.BLOCK, index.filter(
                new TestContext("https://www.googleadservices.com/pagead/conversion_async.js", "https://site.org/", "*/*")
                        .withSecFetchDest("script")).getDecision());
    }

    private List<Filter> parseRules(String... lines) {
        String joined = String.join("\n", lines);
        try {
            return new FilterParser(EasyListLineParser::new)
                    .parse(new ByteArrayInputStream(joined.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
