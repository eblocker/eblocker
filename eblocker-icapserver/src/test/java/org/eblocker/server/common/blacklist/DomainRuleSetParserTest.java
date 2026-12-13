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
package org.eblocker.server.common.blacklist;

import org.eblocker.server.common.blacklist.DomainRule.Tier;
import org.eblocker.server.common.blocker.Format;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DomainRuleSetParserTest {

    @Test
    void parsesEasyListAndAdGuardDnsRulesSafely() {
        List<String> lines = List.of(
                "[Adblock Plus 2.0]",
                "! Comment line",
                "# Hash comment line",
                "||ads.example.com^",
                "||tracker.example.com^|",
                "|https://exact-ad.example.org^",
                "|exact-pipe.example.org^",
                "://scheme-exact.example.net^",
                "-events-collector.spot.im^",
                "@@||safe.ads.example.com^",
                "@@|api.safe-pipe.example.org^|",
                "||vip-block.example.com^$important",
                "@@||vip-allow.example.com^$important",
                "||all-mod.example.net^$all",
                "||doc-mod.example.net^$document",
                // Path-specific & cosmetic & HTTP-only rules MUST be skipped to prevent overblocking
                "||example.com/ads/banner.js",
                "|https://example.org/pixel.gif",
                "example.com##.ad-banner",
                "example.com#@#.ad-banner",
                "example.com##^script:has-text(ad)",
                "||cloudfront.net^$third-party",
                "||googleapis.com^$domain=news.example.com",
                "||script-only.example.com^$script,xhr",
                "||ipv6-only.example.com^$dnstype=AAAA",
                ".120x600.",
                ".468x60/",
                ".160x600_",
                "||admulti.",
                "/\\/ads\\/banner/"
        );

        DomainRuleSetFilter filter = new DomainRuleSetFilter(1, "easylist",
                DomainRuleSetParser.parse(lines.stream(), Format.EASYLIST));

        assertEquals(Tier.BLOCK, filter.evaluate("ads.example.com", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("sub.ads.example.com", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("tracker.example.com", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("exact-ad.example.org", null, null));
        assertEquals(Tier.NONE, filter.evaluate("sub.exact-ad.example.org", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("exact-pipe.example.org", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("scheme-exact.example.net", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("my-events-collector.spot.im", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("admulti.ru", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("sub.admulti.com", null, null));
        assertEquals(Tier.ALLOW, filter.evaluate("safe.ads.example.com", null, null));
        assertEquals(Tier.ALLOW, filter.evaluate("cdn.safe.ads.example.com", null, null));
        assertEquals(Tier.ALLOW, filter.evaluate("api.safe-pipe.example.org", null, null));
        assertEquals(Tier.IMPORTANT_BLOCK, filter.evaluate("vip-block.example.com", null, null));
        assertEquals(Tier.IMPORTANT_ALLOW, filter.evaluate("vip-allow.example.com", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("all-mod.example.net", null, null));
        assertEquals(Tier.BLOCK, filter.evaluate("doc-mod.example.net", null, null));

        // Ignored HTTP/cosmetic/path rules must NOT block the root domains
        assertEquals(Tier.NONE, filter.evaluate("example.com", null, null));
        assertEquals(Tier.NONE, filter.evaluate("example.org", null, null));
        assertEquals(Tier.NONE, filter.evaluate("cloudfront.net", null, null));
        assertEquals(Tier.NONE, filter.evaluate("googleapis.com", null, null));
        assertEquals(Tier.NONE, filter.evaluate("script-only.example.com", null, null));
        assertEquals(Tier.NONE, filter.evaluate("ipv6-only.example.com", null, null));
        assertEquals(Tier.NONE, filter.evaluate("foo.120x600", null, null));
        assertEquals(Tier.NONE, filter.evaluate("foo.468x60", null, null));
        assertEquals(Tier.NONE, filter.evaluate("foo.160x600_", null, null));
    }

    @Test
    void handlesBadfilterAndPreprocessorDirectives() {
        List<String> lines = List.of(
                "!#if adguard_dns",
                "||dns-only.example.com^",
                "!#else",
                "||never-active.example.com^",
                "!#endif",
                "!#if env_mobile",
                "||mobile-only.example.com^",
                "!#endif",
                "||bad-rule.example.com^",
                "||bad-rule.example.com^$badfilter",
                "||kept-rule.example.com^",
                "||kept-rule.example.com^$important,badfilter" // different modifiers -> does NOT cancel non-important
        );

        DomainRuleSetFilter filter = new DomainRuleSetFilter(2, "preproc",
                DomainRuleSetParser.parse(lines.stream(), Format.EASYLIST));

        assertTrue(filter.isBlocked("dns-only.example.com").isBlocked());
        assertFalse(filter.isBlocked("never-active.example.com").isBlocked());
        assertFalse(filter.isBlocked("mobile-only.example.com").isBlocked());
        assertFalse(filter.isBlocked("bad-rule.example.com").isBlocked());
        assertTrue(filter.isBlocked("kept-rule.example.com").isBlocked());
    }

    @Test
    void parsesAutoMixedPiHoleAndAdGuardFormats() {
        List<String> lines = List.of(
                "\uFEFF! Mixed blocklist",
                "||adblock-sub.example.com^",
                "@@||allow.adblock-sub.example.com^",
                "0.0.0.0 hosts-v4-a.example.com hosts-v4-b.example.com # inline comment",
                ":: hosts-v6.example.com",
                "127.0.0.1 localhost localhost.localdomain broadcasthost",
                "address=/dnsmasq-ad.example.com/0.0.0.0",
                "local-zone: \"unbound-ad.example.com\" always_nxdomain",
                "rpz-exact.example.com CNAME .",
                "*.rpz-wild.example.com CNAME .",
                "*.wild-sub.example.net",
                "*beacon*.example.org",
                "/^ad[0-9]+\\.regex\\.test$/",
                "plain-exact.example.info"
        );

        DomainRuleSetFilter filter = new DomainRuleSetFilter(3, "auto",
                DomainRuleSetParser.parse(lines.stream(), Format.AUTO));

        assertTrue(filter.isBlocked("adblock-sub.example.com").isBlocked());
        assertTrue(filter.isBlocked("a.adblock-sub.example.com").isBlocked());
        assertFalse(filter.isBlocked("allow.adblock-sub.example.com").isBlocked());

        assertTrue(filter.isBlocked("hosts-v4-a.example.com").isBlocked());
        assertTrue(filter.isBlocked("hosts-v4-b.example.com").isBlocked());
        assertTrue(filter.isBlocked("hosts-v6.example.com").isBlocked());
        assertFalse(filter.isBlocked("localhost").isBlocked());
        assertFalse(filter.isBlocked("broadcasthost").isBlocked());

        assertTrue(filter.isBlocked("sub.dnsmasq-ad.example.com").isBlocked());
        assertTrue(filter.isBlocked("sub.unbound-ad.example.com").isBlocked());
        assertTrue(filter.isBlocked("rpz-exact.example.com").isBlocked());
        assertFalse(filter.isBlocked("sub.rpz-exact.example.com").isBlocked());
        assertTrue(filter.isBlocked("sub.rpz-wild.example.com").isBlocked());
        assertFalse(filter.isBlocked("rpz-wild.example.com").isBlocked());

        assertTrue(filter.isBlocked("x.wild-sub.example.net").isBlocked());
        assertFalse(filter.isBlocked("wild-sub.example.net").isBlocked());
        assertTrue(filter.isBlocked("my-beacon-1.example.org").isBlocked());
        assertTrue(filter.isBlocked("ad42.regex.test").isBlocked());
        assertFalse(filter.isBlocked("main.regex.test").isBlocked());
        assertTrue(filter.isBlocked("plain-exact.example.info").isBlocked());
        assertFalse(filter.isBlocked("sub.plain-exact.example.info").isBlocked());
    }

    @Test
    void parsesDedicatedDnsmasqUnboundRpzAndRegexFormats() {
        List<DomainRule> dnsmasq = DomainRuleSetParser.parse(StreamOf(
                "address=/one.example/two.example/#",
                "local=/three.example/",
                "server=/four.example/",
                "server=/passthrough.example/1.1.1.1"
        ), Format.DNSMASQ);
        assertEquals(4, dnsmasq.size());

        List<DomainRule> unbound = DomainRuleSetParser.parse(StreamOf(
                "local-zone: \"blocked-zone.example.\" always_null",
                "local-data: \"blocked-host.example. A 0.0.0.0\"",
                "local-zone: \"open-zone.example\" transparent"
        ), Format.UNBOUND);
        assertEquals(2, unbound.size());

        List<DomainRule> rpz = DomainRuleSetParser.parse(StreamOf(
                "$TTL 60",
                "@ SOA ns.example. hostmaster.example. 1 2 3 4 5",
                "; comment",
                "rpz1.example. 300 IN CNAME .",
                "*.rpz2.example. CNAME .",
                "rpz3.example A 0.0.0.0",
                "rpz4.example AAAA ::"
        ), Format.RPZ);
        assertEquals(4, rpz.size());

        List<DomainRule> regex = DomainRuleSetParser.parse(StreamOf(
                "# Pi-hole raw regexes",
                "^track[0-9]+\\.example\\.com$ # comment",
                "@@^safe\\.track[0-9]+\\.example\\.com$",
                "/^adservice-.*\\.net$/"
        ), Format.REGEX);
        DomainRuleSetFilter regexFilter = new DomainRuleSetFilter(4, "regex", regex);
        assertTrue(regexFilter.isBlocked("track99.example.com").isBlocked());
        assertTrue(regexFilter.isBlocked("adservice-eu.net").isBlocked());
        assertFalse(regexFilter.isBlocked("safe.track99.example.com").isBlocked());
    }

    @Test
    void normalizesInternationalizedDomainNamesToPunycode() {
        List<DomainRule> rules = DomainRuleSetParser.parse(StreamOf("||münchen.de^"), Format.EASYLIST);
        DomainRuleSetFilter filter = new DomainRuleSetFilter(5, "idn", rules);

        assertTrue(filter.isBlocked("münchen.de").isBlocked());
        assertTrue(filter.isBlocked("sub.xn--mnchen-3ya.de").isBlocked());
    }

    @Test
    void handlesDnsRewriteSinksAndPrefixRules() {
        List<DomainRule> rules = DomainRuleSetParser.parse(StreamOf(
                "||adfractal.com^$dnsrewrite=ad-block.dns.adguard.com",
                "||nx.example.com^$dnsrewrite=NXDOMAIN",
                "||refused.example.com^$dnsrewrite=REFUSED",
                "||zero.example.com^$dnsrewrite=NOERROR;A;0.0.0.0",
                // Non-block CNAME/IP rewrites (e.g. SafeSearch) and exceptions must NOT block
                "||bing.com^$dnsrewrite=strict.bing.com",
                "@@||safe-rewrite.example.com^$dnsrewrite=REFUSED",
                // Dandelion Sprout ://ww10. + human note inside denyallow
                "://ww10.$denyallow=ww10.autotask.net|practically_always_leads_to_a_domain_parking_service_known_for_malware.*"
        ), Format.AUTO);
        DomainRuleSetFilter filter = new DomainRuleSetFilter(6, "dnsrewrite-prefix", rules);

        assertTrue(filter.isBlocked("adfractal.com").isBlocked());
        assertTrue(filter.isBlocked("sub.adfractal.com").isBlocked());
        assertTrue(filter.isBlocked("nx.example.com").isBlocked());
        assertTrue(filter.isBlocked("refused.example.com").isBlocked());
        assertTrue(filter.isBlocked("zero.example.com").isBlocked());
        assertFalse(filter.isBlocked("bing.com").isBlocked());
        assertFalse(filter.isBlocked("safe-rewrite.example.com").isBlocked());
        assertTrue(filter.isBlocked("ww10.malware.example").isBlocked());
        assertFalse(filter.isBlocked("ww10.autotask.net").isBlocked());
    }

    private static java.util.stream.Stream<String> StreamOf(String... lines) {
        return List.of(lines).stream();
    }
}
