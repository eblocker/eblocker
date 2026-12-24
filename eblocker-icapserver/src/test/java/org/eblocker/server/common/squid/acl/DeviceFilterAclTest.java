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
package org.eblocker.server.common.squid.acl;

import org.eblocker.server.common.data.Device;
import org.eblocker.server.common.data.IpAddress;
import org.eblocker.server.http.service.DeviceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeviceFilterAclTest {

    @Test
    void excludesIpv6LinkLocalAddressesFromSquidAcls(@TempDir Path tempDir) {
        Device device = Mockito.mock(Device.class);
        Mockito.when(device.getIpAddresses()).thenReturn(List.of(
                IpAddress.parse("192.168.50.60"),
                IpAddress.parse("2601:646:8200:e8af:cc11:c421:ef96:16d3"),
                IpAddress.parse("fd00::1234"),
                IpAddress.parse("fe80::ef39:6b68:4789:298"),
                IpAddress.parse("febf::1")
        ));

        DeviceService deviceService = Mockito.mock(DeviceService.class);
        Mockito.when(deviceService.getDevices(false)).thenReturn(List.of(device));

        Path aclPath = tempDir.resolve("sslclients");
        DeviceFilterAcl acl = new DevicePredicateFilterAcl(aclPath.toString(), deviceService, d -> true);

        Set<String> entries = acl.getAclEntries();
        assertEquals(Set.of(
                "192.168.50.60",
                "2601:646:8200:e8af:cc11:c421:ef96:16d3",
                "fd00::1234"
        ), entries);

        assertTrue(DeviceFilterAcl.isIpv6LinkLocal(IpAddress.parse("fe80::1")));
        assertTrue(DeviceFilterAcl.isIpv6LinkLocal(IpAddress.parse("febf:ffff::1")));
        assertFalse(DeviceFilterAcl.isIpv6LinkLocal(IpAddress.parse("fec0::1")));
        assertFalse(DeviceFilterAcl.isIpv6LinkLocal(IpAddress.parse("2601:646:8200:e8af::1")));
        assertFalse(DeviceFilterAcl.isIpv6LinkLocal(IpAddress.parse("192.168.50.60")));
    }
}
