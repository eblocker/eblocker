package org.eblocker.server.icap.filter.content;

import org.eblocker.server.common.data.ContentSecurityPolicy;
import org.eblocker.server.common.util.HtmlUtils;
import org.eblocker.server.icap.service.ScriptletService;
import org.junit.Test;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class DomainCosmeticIndexTest {

    @Test
    public void matchesDomainSubdomainExclusionsAndRemovals() {
        DomainCosmeticIndex.Builder b = new DomainCosmeticIndex.Builder();
        b.acceptLine("! comment");
        b.acceptLine("##.generic-banner"); // generic skipped
        b.acceptLine("adblock.turtlecute.org##.test_block div[id$=\"_test\"]");
        b.acceptLine("turtlecute.org##.notice_stack > button[role=\"link\"]");
        b.acceptLine("example.com,~sub.example.com##.promo");
        b.acceptLine("example.com##.ad-box");
        b.acceptLine("sub.example.com#@#.ad-box");
        b.acceptLine("example.com##div:has-text(Sponsored)"); // procedural skipped
        b.acceptLine("example.com##+js(abort-on-property-read, ads)"); // indexed as scriptlet, NOT CSS

        DomainCosmeticIndex idx = b.build();
        assertFalse(idx.isEmpty());

        List<String> tc = idx.getMatchingSelectors("adblock.turtlecute.org");
        assertTrue(tc.contains(".test_block div[id$=\"_test\"]"));
        assertTrue(tc.contains(".notice_stack > button[role=\"link\"]"));

        List<String> ex = idx.getMatchingSelectors("www.example.com");
        assertTrue(ex.contains(".promo"));
        assertTrue(ex.contains(".ad-box"));
        assertEquals(2, ex.size());

        List<String> sub = idx.getMatchingSelectors("sub.example.com");
        assertTrue("excluded domain and #@# exception should both suppress selectors", sub.isEmpty());

        List<String> exScripts = idx.getMatchingScriptlets("www.example.com");
        assertEquals(List.of("abort-on-property-read, ads"), exScripts);
    }

    @Test
    public void indexesUboAndAdGuardScriptletsWithExceptionsAndTrustedGuard() {
        DomainCosmeticIndex.Builder b = new DomainCosmeticIndex.Builder();
        b.acceptLine("news.example.com##+js(aopr, adBlockDetected)");
        b.acceptLine("news.example.com##+js(set, canRunAds, true)");
        b.acceptLine("news.example.com##+js(trusted-set-cookie, foo, bar)"); // skipped for safety
        b.acceptLine("ag.example.com#%#//scriptlet('set-constant', 'window.canRunAds', 'true')");
        b.acceptLine("ag.example.com#%#//scriptlet('prevent-setTimeout', 'adblock,wall', '100')");
        b.acceptLine("ag.example.com#%#window.rawJs = 1;"); // raw AdGuard JS skipped
        b.acceptLine("exc.example.com##+js(aopr, foo)");
        b.acceptLine("exc.example.com#@#+js(aopr, foo)");
        b.acceptLine("wild.example.com##+js(aopr, foo)");
        b.acceptLine("wild.example.com##+js(set, bar, true)");
        b.acceptLine("wild.example.com#@#+js()");

        DomainCosmeticIndex idx = b.build();
        assertEquals(9, idx.scriptletSize());

        List<String> news = idx.getMatchingScriptlets("www.news.example.com");
        assertEquals(List.of("aopr, adBlockDetected", "set, canRunAds, true"), news);

        List<String> ag = idx.getMatchingScriptlets("ag.example.com");
        assertEquals(List.of("set-constant, window.canRunAds, true", "prevent-setTimeout, adblock\\,wall, 100"), ag);

        assertTrue(idx.getMatchingScriptlets("exc.example.com").isEmpty());
        assertTrue(idx.getMatchingScriptlets("wild.example.com").isEmpty());
    }

    @Test
    public void scriptletServiceResolvesAliasesBuiltinsAndEscapesSafely() throws Exception {
        Path dir = Files.createTempDirectory("scriptlets-test");
        try {
            Files.writeString(dir.resolve("nostif.js"), "(function(){ const x = '{{1}}'; const d = '{{2}}'; })();");
            ScriptletService svc = new ScriptletService(dir.toString());

            // AdGuard alias -> on-disk nostif.js + .js suffix stripping + escaping
            String aliased = svc.resolve("prevent-setTimeout.js, </script>'foo, 500");
            assertTrue(aliased.contains("<\\/script>\\'foo"));
            assertFalse(aliased.contains("</script>"));

            // Built-ins when not on disk
            assertTrue(svc.resolve("nowoif, popunder").contains("window.open"));
            assertTrue(svc.resolve("prevent-window-open, pop").contains("window.open"));
            assertTrue(svc.resolve("set-cookie, gdpr, 1").contains("document.cookie"));
            assertTrue(svc.resolve("set-local-storage-item, consent, accepted").contains("localStorage"));
            assertTrue(svc.resolve("bab-defuser").contains("blockAdBlock"));
            assertTrue(svc.resolve("rmnt, script, adblock").contains("MutationObserver"));
            assertTrue(svc.resolve("noeval").contains("window.eval"));
        } finally {
            Files.deleteIfExists(dir.resolve("nostif.js"));
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void contentFilterServiceInjectsCosmeticsScriptletsAndCspNonce() throws Exception {
        DomainCosmeticIndex.Builder b = new DomainCosmeticIndex.Builder();
        b.acceptLine("adblock.turtlecute.org##.test_block div[id$=\"_test\"]");
        b.acceptLine("adblock.turtlecute.org##+js(bab-defuser)");

        ScriptletService scriptletService = Mockito.mock(ScriptletService.class);
        Mockito.when(scriptletService.resolve("bab-defuser")).thenReturn("try { window.canRunAds = true; } catch (e) {}\n");
        ContentFilterService service = new ContentFilterService(scriptletService, "display: none;", 100);
        service.setPatternCosmeticIndex(b.build());

        String html = service.getHtmlToInject("adblock.turtlecute.org", "abc123nonce");
        assertTrue(html.contains("<style nonce=\"abc123nonce\">\n"));
        assertTrue(html.contains(".test_block div[id$=\"_test\"]"));
        assertTrue(html.contains("display: none !important;"));
        assertTrue(html.contains("<script type=\"text/javascript\" nonce=\"abc123nonce\">\n"));
        assertTrue(html.contains("window.canRunAds = true;"));

        service.setEnabled(false);
        assertEquals("", service.getHtmlToInject("adblock.turtlecute.org", "abc123nonce"));
    }

    @Test
    public void htmlHeadInjectionAndCspAllowNonceWorkTogether() {
        String html = "<!doctype html><html><header>nope</header><HEAD lang=\"en\"><script>detect();</script></HEAD><body>hi</body></html>";
        String injected = HtmlUtils.insertAfterHeadStart(html, "<script>arm();</script>");
        assertTrue(injected.indexOf("<script>arm();</script>") < injected.indexOf("<script>detect();</script>"));
        assertTrue(injected.indexOf("<HEAD lang=\"en\"><script>arm();</script>") > 0);

        ContentSecurityPolicy csp = ContentSecurityPolicy.from("default-src 'self'; script-src 'self' 'nonce-site'; style-src 'self'");
        csp.allowNonce("eblockernonce");
        String out = csp.toString();
        assertTrue(out.contains("script-src-elem 'self' 'nonce-site' 'nonce-eblockernonce'"));
        assertTrue(out.contains("style-src-elem 'self' 'nonce-eblockernonce'"));
    }

    @Test
    public void popupRulesSynthesizeDomainScopedNowoifAndInterceptAnchorClick() throws Exception {
        DomainCosmeticIndex.Builder b = new DomainCosmeticIndex.Builder();
        b.acceptLine("://kaa.lt^$frame,popup,1p");
        b.acceptLine("*$popup,3p,domain=vipbox.*");
        b.acceptLine("||bit.ly^$popup,domain=eurogamer.net");
        b.acceptLine("@@||ok.example^$popup,domain=eurogamer.net");
        b.acceptLine("||ignored.example^$popup,domain=eurogamer.net,badfilter");
        DomainCosmeticIndex idx = b.build();

        List<String> kaaScriptlets = idx.getMatchingScriptlets("kaa.lt");
        assertEquals(1, kaaScriptlets.size());
        assertTrue(kaaScriptlets.get(0).startsWith("nowoif, "));
        assertTrue(kaaScriptlets.get(0).contains("kaa\\.lt"));

        List<String> vipScriptlets = idx.getMatchingScriptlets("www.vipbox.lc");
        assertEquals(1, vipScriptlets.size());
        assertEquals("nowoif, __3P__", vipScriptlets.get(0));

        List<String> euroScriptlets = idx.getMatchingScriptlets("www.eurogamer.net");
        assertEquals(1, euroScriptlets.size());
        assertTrue(euroScriptlets.get(0).contains("bit\\.ly"));

        Path dir = Files.createTempDirectory("eblocker-nowoif-test");
        try {
            ScriptletService svc = new ScriptletService(dir.toString());
            String code = svc.resolve("nowoif, _blank");
            assertTrue(code.contains("HTMLElement.prototype.click"));
            assertTrue(code.contains("EventTarget.prototype.dispatchEvent"));
            assertTrue(code.contains("HTMLFormElement.prototype.submit"));
            String code3p = svc.resolve("nowoif, __3P__");
            assertTrue(code3p.contains("thirdPartyOnly"));
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void ancestorFrameRulesAndServerSideInlineScriptStripping() {
        DomainCosmeticIndex.Builder b = new DomainCosmeticIndex.Builder();
        b.acceptLine("avtub.net>>,vidara.*>>##+js(rmnt, script, /h=decodeURIComponent|popundersPerIP|popup|\\.onerror|WebAssembly/i)");
        b.acceptLine("vidara.so##^script[data-cfasync]:has-text(/h=decodeURIComponent|popundersPerIP/)");
        b.acceptLine("ex.example>>,~safe.example##+js(nowoif)");
        b.acceptLine("next.example##+js(rmnt, script, /__adblocker|html-load/, excludes, self.__next)");
        DomainCosmeticIndex idx = b.build();

        // Direct vidara.so matches both scriptlet and inline script patterns
        assertFalse(idx.getMatchingInlineScriptPatterns("vidara.so", null).isEmpty());
        // Child iframe oafsuwb.com loaded inside vidara.so matches vidara.*>>
        List<String> childPatterns = idx.getMatchingInlineScriptPatterns("oafsuwb.com", "vidara.so");
        assertEquals(1, childPatterns.size());
        assertEquals("/h=decodeURIComponent|popundersPerIP|popup|\\.onerror|WebAssembly/i", childPatterns.get(0));
        // Without ancestor (top-level document), oafsuwb.com does NOT match vidara.*>>
        assertTrue(idx.getMatchingInlineScriptPatterns("oafsuwb.com", null).isEmpty());
        // Exclusion on child target host is respected
        assertEquals(List.of("nowoif"), idx.getMatchingScriptlets("embed.example", "ex.example"));
        assertTrue(idx.getMatchingScriptlets("safe.example", "ex.example").isEmpty());
        // 4-arg rmnt with excludes is NOT indexed for blind server-side stripping (left to JS scriptlet)
        assertTrue(idx.getMatchingInlineScriptPatterns("next.example", null).isEmpty());
        assertEquals(1, idx.getMatchingScriptlets("next.example").size());

        ScriptletService scriptletService = Mockito.mock(ScriptletService.class);
        ContentFilterService service = new ContentFilterService(scriptletService, "display: none;", 100);
        service.setPatternCosmeticIndex(idx);

        StringBuilder html = new StringBuilder(
                "<!doctype html><html><head>"
                + "<script src=\"https://cdn.example/jwplayer.js\"></script>"
                + "<script>window._adb=0; s.onerror=function(){};</script>"
                + "<script>const player = jwplayer('v').setup({file:'master.m3u8'});</script>"
                + "<script>const mergedPopups=[{url:'https://bad.example'}]; window.open(u,'popupWindow');</script>"
                + "<script data-cfasync=\"false\">var cfg={popundersPerIP:1};</script>"
                + "</head><body><div id=\"v\"></div></body></html>");

        int stripped = service.stripMatchingInlineScripts("oafsuwb.com", "vidara.so", html);
        assertEquals(3, stripped);
        String out = html.toString();
        assertTrue("External script must remain", out.contains("cdn.example/jwplayer.js"));
        assertTrue("JWPlayer inline script must remain", out.contains("jwplayer('v').setup"));
        assertFalse("Adblock onerror script must be stripped", out.contains("window._adb"));
        assertFalse("mergedPopups script must be stripped", out.contains("mergedPopups"));
        assertFalse("popundersPerIP script must be stripped", out.contains("popundersPerIP"));
    }
}


