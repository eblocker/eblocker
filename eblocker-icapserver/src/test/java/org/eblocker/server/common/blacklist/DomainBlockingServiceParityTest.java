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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.base.Charsets;
import org.eblocker.registration.ProductFeature;
import org.eblocker.server.common.blocker.Format;
import org.eblocker.server.common.data.Device;
import org.eblocker.server.common.data.FilterMode;
import org.eblocker.server.common.data.IpAddress;
import org.eblocker.server.common.data.UserModule;
import org.eblocker.server.common.data.UserProfileModule;
import org.eblocker.server.common.data.parentalcontrol.Category;
import org.eblocker.server.common.data.parentalcontrol.ParentalControlFilterMetaData;
import org.eblocker.server.common.network.unix.EblockerDnsServer;
import org.eblocker.server.common.squid.SquidConfigController;
import org.eblocker.server.common.ssl.SslService;
import org.eblocker.server.common.util.FileUtils;
import org.eblocker.server.http.service.DeviceService;
import org.eblocker.server.http.service.ParentalControlFilterListsService;
import org.eblocker.server.http.service.ParentalControlService;
import org.eblocker.server.http.service.ProductInfoService;
import org.eblocker.server.http.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

class DomainBlockingServiceParityTest {

    private Path cacheDir;
    private ScheduledExecutorService executor;
    private DomainBlockingService domainBlockingService;
    private Device plugAndPlayDevice;
    private Device otherPlugAndPlayDevice;

    @BeforeEach
    void setUp() throws IOException {
        cacheDir = Files.createTempDirectory("domain-parity-test");
        Files.createDirectories(cacheDir.resolve("lists"));
        Files.createDirectories(cacheDir.resolve("profiles"));
        executor = Executors.newSingleThreadScheduledExecutor();

        Path list1Filter = cacheDir.resolve("src-1.filter");
        Path list1Bloom = cacheDir.resolve("src-1.bloom");
        Path list2Filter = cacheDir.resolve("src-2.filter");
        Path list2Bloom = cacheDir.resolve("src-2.bloom");

        BlacklistCompiler compiler = new BlacklistCompiler();
        // List 1: EasyList / AdGuard DNS blocklist (no HTTPS cert required)
        compiler.compileRuleSet(50, "AdGuard-DNS-Custom", Format.EASYLIST,
                () -> List.of(
                        "||ad-network.example^",
                        "||shared-cdn.example^$important",
                        "||tv-only-ads.example^$client='Living Room TV'",
                        "||builtin-override.example^"
                ).stream(),
                list1Filter.toString(), list1Bloom.toString());

        // List 2: Exception list overriding List 1 AND built-in legacy list
        compiler.compileRuleSet(51, "Custom-Exceptions", Format.AUTO,
                () -> List.of(
                        "@@||ok.ad-network.example^",
                        "@@||builtin-blocked.example^"
                ).stream(),
                list2Filter.toString(), list2Bloom.toString());

        // Legacy built-in domain list
        Path legacyFilter = cacheDir.resolve("legacy.filter");
        Path legacyBloom = cacheDir.resolve("legacy.bloom");
        compiler.compile(1, "builtin-ads", List.of(".builtin-blocked.example", ".legacy-ad.example"),
                legacyFilter.toString(), legacyBloom.toString());

        ParentalControlFilterMetaData m1 = new ParentalControlFilterMetaData(50, null, null, Category.ADS,
                List.of(list1Filter.toString(), list1Bloom.toString()), null, new Date(),
                "domainblacklist/rules", "blacklist", false, false, null, "AdGuard-DNS-Custom", null);
        ParentalControlFilterMetaData m2 = new ParentalControlFilterMetaData(51, null, null, Category.ADS,
                List.of(list2Filter.toString(), list2Bloom.toString()), null, new Date(),
                "domainblacklist/rules", "blacklist", false, false, null, "Custom-Exceptions", null);
        ParentalControlFilterMetaData mLegacy = new ParentalControlFilterMetaData(1, null, null, Category.ADS,
                List.of(legacyFilter.toString(), legacyBloom.toString()), null, new Date(),
                "domainblacklist/string", "blacklist", true, false, null, null, null);

        DomainBlacklistService blacklistService = new DomainBlacklistService(
                Charsets.UTF_8.name(), cacheDir.toString(), cacheDir.toString(), new ObjectMapper(), executor);
        // Load synchronously via executor
        blacklistService.setFilters(List.of(m1, m2, mLegacy));
        try {
            executor.submit(() -> null).get();
        } catch (Exception e) {
            throw new IOException(e);
        }

        plugAndPlayDevice = new Device();
        plugAndPlayDevice.setId("dev-tv");
        plugAndPlayDevice.setName("Living Room TV");
        plugAndPlayDevice.setOperatingUser(0);
        plugAndPlayDevice.setIpAddresses(List.of(IpAddress.parse("192.168.1.50")));
        plugAndPlayDevice.setFilterMode(FilterMode.AUTOMATIC);
        plugAndPlayDevice.setSslEnabled(false); // HTTPS cert NOT installed!
        plugAndPlayDevice.setFilterAdsEnabled(true);

        otherPlugAndPlayDevice = new Device();
        otherPlugAndPlayDevice.setId("dev-phone");
        otherPlugAndPlayDevice.setName("Phone");
        otherPlugAndPlayDevice.setOperatingUser(0);
        otherPlugAndPlayDevice.setIpAddresses(List.of(IpAddress.parse("192.168.1.51")));
        otherPlugAndPlayDevice.setFilterMode(FilterMode.PLUG_AND_PLAY);
        otherPlugAndPlayDevice.setSslEnabled(false);
        otherPlugAndPlayDevice.setFilterAdsEnabled(true);

        DeviceService deviceService = Mockito.mock(DeviceService.class);
        when(deviceService.getDeviceById("dev-tv")).thenReturn(plugAndPlayDevice);
        when(deviceService.getDeviceById("dev-phone")).thenReturn(otherPlugAndPlayDevice);
        when(deviceService.getDevices(false)).thenReturn(List.of(plugAndPlayDevice, otherPlugAndPlayDevice));

        UserService userService = Mockito.mock(UserService.class);
        when(userService.getUserById(0)).thenReturn(new UserModule(0, 0, "default", null, null, null, false, null, Collections.emptyMap(), null, null, null));

        UserProfileModule profile = new UserProfileModule(0, null, null, null, null, null, null,
                Collections.emptySet(), Collections.emptySet(), UserProfileModule.InternetAccessRestrictionMode.BLACKLIST,
                null, null, null, false, null);
        ParentalControlService parentalControlService = Mockito.mock(ParentalControlService.class);
        when(parentalControlService.getProfile(0)).thenReturn(profile);

        ParentalControlFilterListsService filterListsService = Mockito.mock(ParentalControlFilterListsService.class);
        when(filterListsService.getParentalControlFilterMetaData()).thenReturn(List.of(m1, m2, mLegacy));

        EblockerDnsServer dnsServer = Mockito.mock(EblockerDnsServer.class);
        when(dnsServer.isEnabled()).thenReturn(true);

        ProductInfoService productInfoService = Mockito.mock(ProductInfoService.class);
        when(productInfoService.hasFeature(ProductFeature.PRO)).thenReturn(true);
        when(productInfoService.hasFeature(ProductFeature.FAM)).thenReturn(true);

        SquidConfigController squidConfigController = Mockito.mock(SquidConfigController.class);
        SslService sslService = Mockito.mock(SslService.class);
        when(sslService.isSslEnabled()).thenReturn(false);

        domainBlockingService = new DomainBlockingService(
                "169.254.93.109", false, deviceService, blacklistService, dnsServer,
                parentalControlService, filterListsService, productInfoService, squidConfigController, sslService, userService);
        domainBlockingService.init();
    }

    @AfterEach
    void tearDown() throws IOException {
        executor.shutdownNow();
        FileUtils.deleteDirectory(cacheDir);
    }

    @Test
    void blocksAndAllowsAcrossCompiledRuleSetsAndBuiltinsWithoutHttpsCert() {
        DomainBlockingService.Decision adDecision = domainBlockingService.isBlocked(plugAndPlayDevice, "sub.ad-network.example");
        assertTrue(adDecision.isBlocked());
        assertEquals(50, adDecision.getListId());

        // Cross-list @@ exception overrides List 1
        assertFalse(domainBlockingService.isBlocked(plugAndPlayDevice, "ok.ad-network.example").isBlocked());

        // Cross-list @@ exception overrides built-in legacy list
        assertFalse(domainBlockingService.isBlocked(plugAndPlayDevice, "sub.builtin-blocked.example").isBlocked());

        // Legacy built-in still blocks other legacy domains
        DomainBlockingService.Decision legacyDecision = domainBlockingService.isBlocked(plugAndPlayDevice, "hit.legacy-ad.example");
        assertTrue(legacyDecision.isBlocked());
        assertEquals(1, legacyDecision.getListId());

        // Per-device $client isolation
        assertTrue(domainBlockingService.isBlocked(plugAndPlayDevice, "tv-only-ads.example").isBlocked());
        assertFalse(domainBlockingService.isBlocked(otherPlugAndPlayDevice, "tv-only-ads.example").isBlocked());
    }
}
