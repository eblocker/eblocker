package org.eblocker.server.http.service;

import org.eblocker.server.common.blacklist.DomainBlockingService;
import org.eblocker.server.common.data.Device;
import org.eblocker.server.common.squid.FailedConnection;
import org.eblocker.server.common.squid.SquidWarningService;
import org.eblocker.server.common.transaction.TransactionContext;
import org.eblocker.server.http.ssl.AppWhitelistModule;
import org.eblocker.server.icap.filter.Category;
import org.eblocker.server.icap.filter.Filter;
import org.eblocker.server.icap.filter.FilterManager;
import org.eblocker.server.icap.filter.FilterResult;
import org.junit.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AutoTrustAppGuardTest {

    @Test
    public void autoTrustRefusesAndPurgesPatternBlockedAdDomains() {
        SquidWarningService warningService = mock(SquidWarningService.class);
        AppModuleService appModuleService = mock(AppModuleService.class);
        DomainBlockingService domainBlockingService = mock(DomainBlockingService.class);
        DeviceService deviceService = mock(DeviceService.class);
        FilterManager filterManager = mock(FilterManager.class);

        when(domainBlockingService.isDomainBlockedByMalwareAdsTrackersFilters(any()))
                .thenReturn(new DomainBlockingService.Decision(false, null, 0, 0, 0, null));

        Filter adsFilter = mock(Filter.class);
        when(adsFilter.filter(any())).thenAnswer(inv -> {
            TransactionContext ctx = inv.getArgument(0);
            String d = ctx.getDomain();
            if ("googleads.g.doubleclick.net".equals(d) || "ssl.google-analytics.com".equals(d)) {
                return FilterResult.block(adsFilter);
            }
            return FilterResult.NO_DECISION;
        });
        Filter noopFilter = mock(Filter.class);
        when(noopFilter.filter(any())).thenReturn(FilterResult.NO_DECISION);
        when(filterManager.getFilter(Category.ADS)).thenReturn(adsFilter);
        when(filterManager.getFilter(Category.TRACKER_BLOCKER)).thenReturn(noopFilter);
        when(filterManager.getFilter(Category.MALWARE)).thenReturn(noopFilter);

        Device dev = mock(Device.class);
        when(dev.isEnabled()).thenReturn(true);
        when(dev.isSslEnabled()).thenReturn(true);
        when(deviceService.getDeviceById("dev1")).thenReturn(dev);

        AppWhitelistModule module = mock(AppWhitelistModule.class);
        when(module.getId()).thenReturn(42);
        List<String> initialDomains = new ArrayList<>(Arrays.asList(
                "googleads.g.doubleclick.net",
                "pinned.bankapp.example"
        ));
        when(module.getWhitelistedDomains()).thenReturn(initialDomains);
        when(appModuleService.getAutoSslAppModule()).thenReturn(module);

        AutoTrustAppService svc = new AutoTrustAppService(warningService, appModuleService, domainBlockingService, deviceService);
        svc.setFilterManager(filterManager);

        FailedConnection adFail = new FailedConnection(
                Collections.singletonList("dev1"),
                Collections.singletonList("ssl.google-analytics.com"),
                Collections.singletonList("SQUID_TLS_ERR_ACCEPT+TLS_LIB_ERR=A000416+TLS_IO_ERR=1:failure"),
                Instant.now()
        );
        FailedConnection legFail = new FailedConnection(
                Collections.singletonList("dev1"),
                Collections.singletonList("api.goodapp.example"),
                Collections.singletonList("SQUID_TLS_ERR_ACCEPT+TLS_LIB_ERR=A000416+TLS_IO_ERR=1:failure"),
                Instant.now()
        );

        svc.onChange(Arrays.asList(adFail, legFail));

        verify(module).setWhitelistedDomains(Collections.singletonList("pinned.bankapp.example"));
        verify(appModuleService).update(module, 42);
        verify(appModuleService).addDomainsToModule(
                Mockito.argThat(list -> list.size() == 1 && "api.goodapp.example".equals(list.get(0).getUrl())),
                eq(42)
        );
    }

    @Test
    public void startupInitPurgesPreExistingBlockedAdDomains() {
        SquidWarningService warningService = mock(SquidWarningService.class);
        AppModuleService appModuleService = mock(AppModuleService.class);
        DomainBlockingService domainBlockingService = mock(DomainBlockingService.class);
        DeviceService deviceService = mock(DeviceService.class);
        FilterManager filterManager = mock(FilterManager.class);

        when(domainBlockingService.isDomainBlockedByMalwareAdsTrackersFilters(any()))
                .thenReturn(new DomainBlockingService.Decision(false, null, 0, 0, 0, null));
        Filter adsFilter = mock(Filter.class);
        when(adsFilter.filter(any())).thenAnswer(inv -> {
            TransactionContext ctx = inv.getArgument(0);
            return "pagead2.googlesyndication.com".equals(ctx.getDomain())
                    ? FilterResult.block(adsFilter)
                    : FilterResult.NO_DECISION;
        });
        Filter noopFilter = mock(Filter.class);
        when(noopFilter.filter(any())).thenReturn(FilterResult.NO_DECISION);
        when(filterManager.getFilter(Category.ADS)).thenReturn(adsFilter);
        when(filterManager.getFilter(Category.TRACKER_BLOCKER)).thenReturn(noopFilter);
        when(filterManager.getFilter(Category.MALWARE)).thenReturn(noopFilter);

        AppWhitelistModule module = mock(AppWhitelistModule.class);
        when(module.getId()).thenReturn(7);
        when(module.getWhitelistedDomains()).thenReturn(new ArrayList<>(Arrays.asList(
                "pagead2.googlesyndication.com", "safe.bank.example")));
        when(appModuleService.getAutoSslAppModule()).thenReturn(module);

        AutoTrustAppService svc = new AutoTrustAppService(warningService, appModuleService, domainBlockingService, deviceService);
        svc.setFilterManager(filterManager);
        svc.init();

        verify(module).setWhitelistedDomains(Collections.singletonList("safe.bank.example"));
        verify(appModuleService).update(module, 7);
    }
}
