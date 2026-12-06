package org.eblocker.server.common.ssl;

import org.eblocker.server.common.data.Ip4Address;
import org.eblocker.server.common.network.BaseURLs;
import org.eblocker.server.common.network.NetworkInterfaceWrapper;
import org.eblocker.server.common.session.Session;
import org.eblocker.server.common.session.UserAgentInfo;
import org.eblocker.server.icap.transaction.Injections;
import org.eblocker.server.icap.transaction.Transaction;
import org.eblocker.server.icap.transaction.processor.InsertClientSslCheckProcessor;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigInteger;
import java.security.cert.X509Certificate;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CaInstallationDetectionTest {

    private static final String SSL_TEST_TEMPLATE = "classpath:html-inlays/out/js/ssl-test.min.js";

    private static EblockerCa mockCa(BigInteger serial) {
        EblockerCa ca = mock(EblockerCa.class);
        X509Certificate cert = mock(X509Certificate.class);
        when(cert.getSerialNumber()).thenReturn(serial);
        when(ca.getCertificate()).thenReturn(cert);
        return ca;
    }

    private static SslService mockSslService(BigInteger currentSerial, BigInteger renewalSerial) {
        SslService sslService = mock(SslService.class);
        if (currentSerial != null) {
            EblockerCa ca = mockCa(currentSerial);
            when(sslService.isCaAvailable()).thenReturn(true);
            when(sslService.getCa()).thenReturn(ca);
        }
        if (renewalSerial != null) {
            EblockerCa renewalCa = mockCa(renewalSerial);
            when(sslService.isRenewalCaAvailable()).thenReturn(true);
            when(sslService.getRenewalCa()).thenReturn(renewalCa);
        }
        return sslService;
    }

    private static SslService.SslStateListener captureListener(SslService sslService) {
        ArgumentCaptor<SslService.SslStateListener> captor = ArgumentCaptor.forClass(SslService.SslStateListener.class);
        verify(sslService).addListener(captor.capture());
        return captor.getValue();
    }

    @Test
    public void decryptedHttpsProofOverridesFalseNegativeProbeAndResetsOnCaRotation() {
        BigInteger serialV1 = BigInteger.valueOf(1001L);
        BigInteger serialV2 = BigInteger.valueOf(2002L);
        SslService sslService = mockSslService(serialV1, null);

        SslCertificateClientInstallationTracker tracker = new SslCertificateClientInstallationTracker(sslService);
        SslService.SslStateListener listener = captureListener(sslService);
        listener.onInit(true);

        // Initially UNKNOWN
        Assert.assertEquals(SslCertificateClientInstallationTracker.Status.UNKNOWN,
                tracker.isCaCertificateInstalled("dev-1", "Chrome/130"));

        // Decrypted HTTPS traffic proves client trusts current CA
        tracker.markCurrentCaObservedInHttpsTraffic("dev-1", "Chrome/130");
        Assert.assertEquals(SslCertificateClientInstallationTracker.Status.INSTALLED,
                tracker.isCaCertificateInstalled("dev-1", "Chrome/130"));

        // False-negative report from PNA/CSP-blocked ssl-test.js must NOT flip it back
        tracker.markCertificateAsInstalled("dev-1", "Chrome/130", serialV1, false);
        Assert.assertEquals(SslCertificateClientInstallationTracker.Status.INSTALLED,
                tracker.isCaCertificateInstalled("dev-1", "Chrome/130"));

        // Rotating to a genuinely new CA serial clears prior proof
        EblockerCa caV2 = mockCa(serialV2);
        when(sslService.getCa()).thenReturn(caV2);
        listener.onCaChange();

        Assert.assertEquals(SslCertificateClientInstallationTracker.Status.UNKNOWN,
                tracker.isCaCertificateInstalled("dev-1", "Chrome/130"));
    }

    @Test
    public void decryptedHttpsResponseSkipsInjectingSslCheckScript() {
        BigInteger serialV1 = BigInteger.valueOf(3003L);
        SslService sslService = mockSslService(serialV1, null);
        SslCertificateClientInstallationTracker tracker = new SslCertificateClientInstallationTracker(sslService);
        captureListener(sslService).onInit(true);

        BaseURLs baseURLs = mock(BaseURLs.class);
        when(baseURLs.selectURLForPage(anyString())).thenReturn("https://eblocker.box");
        NetworkInterfaceWrapper networkInterface = mock(NetworkInterfaceWrapper.class);
        Ip4Address ip = mock(Ip4Address.class);
        when(ip.toString()).thenReturn("192.168.50.250");
        when(networkInterface.getFirstIPv4Address()).thenReturn(ip);

        InsertClientSslCheckProcessor processor = new InsertClientSslCheckProcessor(
                SSL_TEST_TEMPLATE, 8443, 8444, baseURLs, networkInterface, sslService, tracker);

        Session session = mock(Session.class);
        UserAgentInfo uaInfo = mock(UserAgentInfo.class);
        when(uaInfo.isMsie()).thenReturn(false);
        when(uaInfo.isBrowser()).thenReturn(true);
        when(session.getUserAgentInfo()).thenReturn(uaInfo);
        when(session.getDeviceId()).thenReturn("dev-android");
        when(session.getUserAgent()).thenReturn("Chrome/130 Mobile");

        Injections injections = mock(Injections.class);
        Transaction tx = mock(Transaction.class);
        when(tx.isRequest()).thenReturn(false);
        when(tx.getContentType()).thenReturn("text/html; charset=utf-8");
        when(tx.getSession()).thenReturn(session);
        when(tx.getUrl()).thenReturn("https://example.com/");
        when(tx.getBaseUrl()).thenReturn("https://example.com");
        when(tx.getInjections()).thenReturn(injections);

        processor.process(tx);

        Assert.assertEquals(SslCertificateClientInstallationTracker.Status.INSTALLED,
                tracker.isCaCertificateInstalled("dev-android", "Chrome/130 Mobile"));
        verify(injections, never()).inject(anyString());
    }

    @Test
    public void renewalProbeDoesNotReprobeAlreadyVerifiedCurrentCa() {
        BigInteger serialCurrent = BigInteger.valueOf(4004L);
        BigInteger serialRenewal = BigInteger.valueOf(5005L);
        SslService sslService = mockSslService(serialCurrent, serialRenewal);
        SslCertificateClientInstallationTracker tracker = new SslCertificateClientInstallationTracker(sslService);
        captureListener(sslService).onInit(true);

        BaseURLs baseURLs = mock(BaseURLs.class);
        when(baseURLs.selectURLForPage(anyString())).thenReturn("https://eblocker.box");
        NetworkInterfaceWrapper networkInterface = mock(NetworkInterfaceWrapper.class);
        Ip4Address ip = mock(Ip4Address.class);
        when(ip.toString()).thenReturn("192.168.50.250");
        when(networkInterface.getFirstIPv4Address()).thenReturn(ip);

        InsertClientSslCheckProcessor processor = new InsertClientSslCheckProcessor(
                SSL_TEST_TEMPLATE, 8443, 8444, baseURLs, networkInterface, sslService, tracker);

        Session session = mock(Session.class);
        UserAgentInfo uaInfo = mock(UserAgentInfo.class);
        when(uaInfo.isMsie()).thenReturn(false);
        when(uaInfo.isBrowser()).thenReturn(true);
        when(session.getUserAgentInfo()).thenReturn(uaInfo);
        when(session.getDeviceId()).thenReturn("dev-renewal");
        when(session.getUserAgent()).thenReturn("Chrome/130");

        Injections injections = mock(Injections.class);
        Transaction tx = mock(Transaction.class);
        when(tx.isRequest()).thenReturn(false);
        when(tx.getContentType()).thenReturn("text/html; charset=utf-8");
        when(tx.getSession()).thenReturn(session);
        when(tx.getUrl()).thenReturn("https://example.com/");
        when(tx.getBaseUrl()).thenReturn("https://example.com");
        when(tx.getInjections()).thenReturn(injections);

        processor.process(tx);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(injections).inject(captor.capture());
        String script = captor.getValue();
        Assert.assertTrue("Renewal probe should keep testCurrent=false and testRenewal=true: " + script,
                script.contains("false") && script.contains("true"));
    }
}
