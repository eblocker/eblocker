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
import org.eblocker.server.common.data.IpAddress;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DomainRuleSetFilterTest {

    @Test
    void enforcesFourTierPriorityAndRoundTripsBinarySerialization() throws IOException {
        List<DomainRule> rules = DomainRuleSetParser.parse(List.of(
                "||ads.example.com^",
                "@@||ads.example.com^",
                "||forced.ads.example.com^$important",
                "@@||override.forced.ads.example.com^$important",
                "||scoped.example.net^$denyallow=ok.scoped.example.net",
                "||kids-block.example.org^$client=192.168.10.0/24|'Kids Tablet'|~192.168.10.99"
        ).stream(), Format.EASYLIST);

        DomainRuleSetFilter original = new DomainRuleSetFilter(42, "parity-test", rules);
        assertTrue(original.hasClientRules());

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        original.writeTo(baos);
        DomainRuleSetFilter reloaded = DomainRuleSetFilter.readFrom(new ByteArrayInputStream(baos.toByteArray()));

        assertEquals(42, reloaded.getListId());
        assertTrue(reloaded.hasClientRules());

        // Normal @@ beats normal ||
        assertEquals(Tier.ALLOW, reloaded.evaluate("ads.example.com", null, null));
        // $important block beats normal @@
        assertEquals(Tier.IMPORTANT_BLOCK, reloaded.evaluate("forced.ads.example.com", null, null));
        // @@$important beats $important block
        assertEquals(Tier.IMPORTANT_ALLOW, reloaded.evaluate("override.forced.ads.example.com", null, null));

        // $denyallow
        assertTrue(reloaded.evaluate("bad.scoped.example.net", null, null).isBlocked());
        assertFalse(reloaded.evaluate("ok.scoped.example.net", null, null).isBlocked());
        assertFalse(reloaded.evaluate("sub.ok.scoped.example.net", null, null).isBlocked());

        // $client CIDR, quoted device name, and negated IP
        assertTrue(reloaded.evaluate("kids-block.example.org", "Phone", List.of(IpAddress.parse("192.168.10.15"))).isBlocked());
        assertFalse(reloaded.evaluate("kids-block.example.org", "Parent Phone", List.of(IpAddress.parse("192.168.10.99"))).isBlocked());
        assertTrue(reloaded.evaluate("kids-block.example.org", "Kids Tablet", List.of(IpAddress.parse("10.0.0.5"))).isBlocked());
        assertFalse(reloaded.evaluate("kids-block.example.org", "Guest Laptop", List.of(IpAddress.parse("10.0.0.6"))).isBlocked());
    }

    @Test
    void supportsCatchAllDenyallowAndLocalhostClientException() {
        List<DomainRule> rules = DomainRuleSetParser.parse(List.of(
                "*$denyallow=allowed.tld|com",
                "@@||*^$client=127.0.0.1|fd00::/8"
        ).stream(), Format.EASYLIST);

        DomainRuleSetFilter filter = new DomainRuleSetFilter(7, "catchall", rules);

        assertTrue(filter.evaluate("tracker.xyz", "Client", List.of(IpAddress.parse("192.168.1.5"))).isBlocked());
        assertFalse(filter.evaluate("site.com", "Client", List.of(IpAddress.parse("192.168.1.5"))).isBlocked());
        assertFalse(filter.evaluate("sub.allowed.tld", "Client", List.of(IpAddress.parse("192.168.1.5"))).isBlocked());
        assertFalse(filter.evaluate("tracker.xyz", "Local", List.of(IpAddress.parse("127.0.0.1"))).isBlocked());
        assertFalse(filter.evaluate("tracker.xyz", "Local6", List.of(IpAddress.parse("fd12:3456::1"))).isBlocked());
    }
}
