package main

import (
	"bufio"
	"bytes"
	"crypto/tls"
	"crypto/x509"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func buildTestPool(t *testing.T, cert *x509.Certificate) *x509.CertPool {
	t.Helper()
	pool := x509.NewCertPool()
	pool.AddCert(cert)
	return pool
}

func startForwarder(t *testing.T, pool *x509.CertPool) (*httptest.Server, *FingerprintTransport) {
	t.Helper()
	ft, err := NewFingerprintTransport(Config{
		Fingerprint:   "chrome",
		DialTimeout:   5 * time.Second,
		HeaderTimeout: 5 * time.Second,
		IdleTimeout:   30 * time.Second,
		RootCAs:       pool,
	})
	if err != nil {
		t.Fatalf("NewFingerprintTransport: %v", err)
	}
	t.Cleanup(ft.CloseIdleConnections)
	fwd := httptest.NewServer(NewForwarderHandler(ft, 5*time.Second, false))
	t.Cleanup(fwd.Close)
	return fwd, ft
}

// Simulates Squid cache_peer plain-HTTP forwarding of a bumped HTTPS request:
// GET https://origin/path HTTP/1.1 sent over TCP to the forwarder.
func squidCachePeerDo(t *testing.T, fwdAddr string, method string, targetURL string, headers http.Header, body []byte) (*http.Response, []byte) {
	t.Helper()
	u, err := url.Parse(targetURL)
	if err != nil {
		t.Fatalf("parse targetURL: %v", err)
	}
	conn, err := net.DialTimeout("tcp", fwdAddr, 5*time.Second)
	if err != nil {
		t.Fatalf("dial forwarder %s: %v", fwdAddr, err)
	}
	defer conn.Close()

	var bodyReader io.Reader
	if body != nil {
		bodyReader = bytes.NewReader(body)
	}
	req, err := http.NewRequest(method, targetURL, bodyReader)
	if err != nil {
		t.Fatalf("NewRequest: %v", err)
	}
	req.Host = u.Host
	for k, vals := range headers {
		for _, v := range vals {
			req.Header.Add(k, v)
		}
	}
	if err := req.WriteProxy(conn); err != nil {
		t.Fatalf("WriteProxy: %v", err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(conn), req)
	if err != nil {
		t.Fatalf("ReadResponse: %v", err)
	}
	respBody, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	if err != nil {
		t.Fatalf("ReadAll: %v", err)
	}
	return resp, respBody
}

func TestHTTP2UpgradeAndHeaderScrubbing(t *testing.T) {
	var seenProto atomic.Value
	var seenVia atomic.Value
	var seenXFF atomic.Value
	var seenUA atomic.Value
	var seenGREASE atomic.Bool

	origin := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenProto.Store(r.Proto)
		seenVia.Store(r.Header.Get("Via"))
		seenXFF.Store(r.Header.Get("X-Forwarded-For"))
		seenUA.Store(r.Header.Get("User-Agent"))
		if r.ProtoMajor != 2 {
			http.Error(w, "Attention Required! HTTP/1.1 blocked", http.StatusForbidden)
			return
		}
		if r.Method == http.MethodPost {
			body, _ := io.ReadAll(r.Body)
			w.Header().Set("Content-Encoding", "zstd")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("POST:" + string(body)))
			return
		}
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	origin.EnableHTTP2 = true
	origin.TLS = &tls.Config{
		NextProtos: []string{"h2", "http/1.1"},
		GetConfigForClient: func(chi *tls.ClientHelloInfo) (*tls.Config, error) {
			for _, cs := range chi.CipherSuites {
				if (cs & 0x0f0f) == 0x0a0a { // TLS GREASE value present in Chrome ClientHello
					seenGREASE.Store(true)
					break
				}
			}
			return nil, nil
		},
	}
	origin.StartTLS()
	defer origin.Close()

	fwd, _ := startForwarder(t, buildTestPool(t, origin.Certificate()))
	fwdURL, _ := url.Parse(fwd.URL)

	hdrs := http.Header{}
	hdrs.Set("User-Agent", "Chrome-Test/131")
	hdrs.Set("Via", "1.1 squid")
	hdrs.Set("X-Forwarded-For", "192.168.178.25")
	resp, body := squidCachePeerDo(t, fwdURL.Host, http.MethodGet, origin.URL+"/api/v1/schedule/newest", hdrs, nil)

	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d (%s)", resp.StatusCode, string(body))
	}
	if string(body) != `{"ok":true}` {
		t.Fatalf("unexpected body: %q", string(body))
	}
	if seenProto.Load() != "HTTP/2.0" {
		t.Fatalf("expected origin to receive HTTP/2.0, got %v", seenProto.Load())
	}
	if !seenGREASE.Load() {
		t.Fatalf("expected Chrome uTLS GREASE cipher suite in ClientHello")
	}
	if seenVia.Load() != "" || seenXFF.Load() != "" {
		t.Fatalf("expected Via and X-Forwarded-For scrubbed, got via=%q xff=%q", seenVia.Load(), seenXFF.Load())
	}
	if seenUA.Load() != "Chrome-Test/131" {
		t.Fatalf("expected User-Agent preserved, got %v", seenUA.Load())
	}

	// Verify POST + raw Content-Encoding: zstd pass-through over reused H2 conn
	postHdrs := http.Header{}
	postHdrs.Set("Content-Type", "application/json")
	postResp, postBody := squidCachePeerDo(t, fwdURL.Host, http.MethodPost, origin.URL+"/api/v1/post", postHdrs, []byte(`{"q":1}`))
	if postResp.StatusCode != http.StatusOK || postResp.Header.Get("Content-Encoding") != "zstd" {
		t.Fatalf("expected raw zstd header passthrough and 200, got %d %v", postResp.StatusCode, postResp.Header)
	}
	if string(postBody) != `POST:{"q":1}` {
		t.Fatalf("unexpected POST body: %q", string(postBody))
	}

	// Verify concurrent requests succeed safely
	var wg sync.WaitGroup
	for i := 0; i < 12; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			r, b := squidCachePeerDo(t, fwdURL.Host, http.MethodGet, origin.URL+"/api/v1/schedule/newest", hdrs, nil)
			if r.StatusCode != http.StatusOK || string(b) != `{"ok":true}` {
				t.Errorf("concurrent GET status=%d body=%q", r.StatusCode, string(b))
			}
		}()
	}
	wg.Wait()
}

func TestHTTP11Fallback(t *testing.T) {
	origin := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("h1:" + r.Proto))
	}))
	origin.EnableHTTP2 = false
	origin.TLS = &tls.Config{NextProtos: []string{"http/1.1"}}
	origin.StartTLS()
	defer origin.Close()

	fwd, _ := startForwarder(t, buildTestPool(t, origin.Certificate()))
	fwdURL, _ := url.Parse(fwd.URL)

	for i := 0; i < 3; i++ {
		resp, b := squidCachePeerDo(t, fwdURL.Host, http.MethodGet, origin.URL+"/legacy", http.Header{}, nil)
		if resp.StatusCode != http.StatusOK || string(b) != "h1:HTTP/1.1" {
			t.Fatalf("unexpected H1 response %d %q", resp.StatusCode, string(b))
		}
	}
}

func TestUntrustedCertRejected(t *testing.T) {
	origin := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	}))
	defer origin.Close()

	fwd, _ := startForwarder(t, x509.NewCertPool())
	fwdURL, _ := url.Parse(fwd.URL)

	resp, _ := squidCachePeerDo(t, fwdURL.Host, http.MethodGet, origin.URL+"/", http.Header{}, nil)
	if resp.StatusCode != http.StatusBadGateway {
		t.Fatalf("expected 502 Bad Gateway for untrusted cert, got %d", resp.StatusCode)
	}
}

func TestConnectTunnelFallback(t *testing.T) {
	origin := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("tunnel-ok"))
	}))
	defer origin.Close()

	fwd, _ := startForwarder(t, x509.NewCertPool())
	fwdURL, _ := url.Parse(fwd.URL)
	proxyClient := &http.Client{
		Transport: &http.Transport{
			Proxy:           http.ProxyURL(fwdURL),
			TLSClientConfig: &tls.Config{RootCAs: buildTestPool(t, origin.Certificate())},
		},
	}
	resp, err := proxyClient.Get(origin.URL + "/")
	if err != nil {
		t.Fatalf("CONNECT GET failed: %v", err)
	}
	b, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK || string(b) != "tunnel-ok" {
		t.Fatalf("unexpected tunnel response %d %q", resp.StatusCode, string(b))
	}
}

func TestForwardHeaderUpgradeAndErrorMarker(t *testing.T) {
	var seenProto atomic.Value
	var seenHost atomic.Value
	var seenForwardHdr atomic.Value
	var seenSessionHdr atomic.Value

	origin := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenProto.Store(r.Proto)
		seenHost.Store(r.Host)
		seenForwardHdr.Store(r.Header.Get("X-eBlocker-Forward-URL"))
		seenSessionHdr.Store(r.Header.Get("X-eblocker-session-id"))
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"forwarded":true}`))
	}))
	origin.EnableHTTP2 = true
	origin.StartTLS()
	defer origin.Close()

	fwd, _ := startForwarder(t, buildTestPool(t, origin.Certificate()))
	req, err := http.NewRequest(http.MethodGet, fwd.URL+"/ignored-local-path", nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("X-eBlocker-Forward-URL", origin.URL+"/api/v1/schedule/newest")
	req.Header.Set("X-eblocker-session-id", "secret-session")
	resp, err := (&http.Client{}).Do(req)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()

	if resp.StatusCode != http.StatusOK || string(body) != `{"forwarded":true}` {
		t.Fatalf("unexpected response %d %q", resp.StatusCode, string(body))
	}
	if seenProto.Load() != "HTTP/2.0" {
		t.Fatalf("expected HTTP/2.0 upstream, got %v", seenProto.Load())
	}
	originParsed, _ := url.Parse(origin.URL)
	if seenHost.Load() != originParsed.Host {
		t.Fatalf("expected Host %q, got %v", originParsed.Host, seenHost.Load())
	}
	if seenForwardHdr.Load() != "" || seenSessionHdr.Load() != "" {
		t.Fatalf("expected internal headers scrubbed, got fwd=%q sess=%q", seenForwardHdr.Load(), seenSessionHdr.Load())
	}

	// Verify X-eBlocker-Proxy-Error header on upstream failure
	badFwd, _ := startForwarder(t, x509.NewCertPool())
	badReq, _ := http.NewRequest(http.MethodGet, badFwd.URL+"/", nil)
	badReq.Header.Set("X-eBlocker-Forward-URL", origin.URL+"/")
	badResp, err := (&http.Client{}).Do(badReq)
	if err != nil {
		t.Fatal(err)
	}
	badResp.Body.Close()
	if badResp.StatusCode != http.StatusBadGateway || badResp.Header.Get("X-eBlocker-Proxy-Error") != "1" {
		t.Fatalf("expected 502 + X-eBlocker-Proxy-Error=1, got %d %v", badResp.StatusCode, badResp.Header)
	}
}

