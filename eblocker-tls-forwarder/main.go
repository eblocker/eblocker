package main

import (
	"context"
	"crypto/x509"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"

	utls "github.com/refraction-networking/utls"
	"golang.org/x/net/http2"
)

type Config struct {
	ListenAddr         string
	Fingerprint        string
	DialTimeout        time.Duration
	HeaderTimeout      time.Duration
	IdleTimeout        time.Duration
	InsecureSkipVerify bool
	RootCAs            *x509.CertPool
}

// Hop-by-hop and proxy-identifying headers stripped before forwarding upstream.
var scrubbedReqHeaders = map[string]bool{
	"Connection":             true,
	"Proxy-Connection":       true,
	"Keep-Alive":             true,
	"Proxy-Authenticate":     true,
	"Proxy-Authorization":    true,
	"Te":                     true,
	"Trailer":                true,
	"Transfer-Encoding":      true,
	"Upgrade":                true,
	"Via":                    true,
	"X-Forwarded-For":        true,
	"Forwarded":              true,
	"X-Eblocker-Session-Id":  true,
	"X-Eblocker-Forward-Url": true,
}

var hopRespHeaders = map[string]bool{
	"Connection":          true,
	"Proxy-Connection":    true,
	"Keep-Alive":          true,
	"Proxy-Authenticate":  true,
	"Proxy-Authorization": true,
	"Te":                  true,
	"Trailer":             true,
	"Transfer-Encoding":   true,
	"Upgrade":             true,
}

type FingerprintTransport struct {
	cfg       Config
	helloID   utls.ClientHelloID
	h2Trans   *http2.Transport
	h1Trans   *http.Transport
	plainHTTP *http.Transport

	mu        sync.Mutex
	h2Conns   map[string]*http2.ClientConn
	alpnHint  map[string]alpnEntry
	dialMu    map[string]*sync.Mutex
	pendingH1 map[string]net.Conn
}

type alpnEntry struct {
	proto   string
	expires time.Time
}

func resolveHelloID(name string) (utls.ClientHelloID, error) {
	switch strings.ToLower(strings.TrimSpace(name)) {
	case "", "chrome", "chrome_auto":
		return utls.HelloChrome_Auto, nil
	case "firefox", "firefox_auto":
		return utls.HelloFirefox_Auto, nil
	case "safari", "safari_auto":
		return utls.HelloSafari_Auto, nil
	case "ios", "ios_auto":
		return utls.HelloIOS_Auto, nil
	case "randomized", "random":
		return utls.HelloRandomizedALPN, nil
	default:
		return utls.ClientHelloID{}, fmt.Errorf("unsupported fingerprint %q", name)
	}
}

func NewFingerprintTransport(cfg Config) (*FingerprintTransport, error) {
	helloID, err := resolveHelloID(cfg.Fingerprint)
	if err != nil {
		return nil, err
	}
	if cfg.DialTimeout <= 0 {
		cfg.DialTimeout = 10 * time.Second
	}
	if cfg.HeaderTimeout <= 0 {
		cfg.HeaderTimeout = 30 * time.Second
	}
	if cfg.IdleTimeout <= 0 {
		cfg.IdleTimeout = 90 * time.Second
	}

	ft := &FingerprintTransport{
		cfg:       cfg,
		helloID:   helloID,
		h2Conns:   make(map[string]*http2.ClientConn),
		alpnHint:  make(map[string]alpnEntry),
		dialMu:    make(map[string]*sync.Mutex),
		pendingH1: make(map[string]net.Conn),
	}

	ft.h2Trans = &http2.Transport{
		DisableCompression: true,
		AllowHTTP:          false,
		MaxHeaderListSize:  262144,
		ReadIdleTimeout:    30 * time.Second,
		PingTimeout:        10 * time.Second,
	}

	ft.h1Trans = &http.Transport{
		DisableCompression:    true,
		MaxIdleConns:          256,
		MaxIdleConnsPerHost:   16,
		IdleConnTimeout:       cfg.IdleTimeout,
		ResponseHeaderTimeout: cfg.HeaderTimeout,
		TLSHandshakeTimeout:   cfg.DialTimeout,
		ForceAttemptHTTP2:     false,
		DialTLSContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			ft.mu.Lock()
			c := ft.pendingH1[addr]
			if c != nil {
				delete(ft.pendingH1, addr)
			}
			ft.mu.Unlock()
			if c != nil {
				return c, nil
			}
			return ft.dialUTLS(ctx, network, addr)
		},
	}

	ft.plainHTTP = &http.Transport{
		DisableCompression:    true,
		MaxIdleConns:          128,
		MaxIdleConnsPerHost:   16,
		IdleConnTimeout:       cfg.IdleTimeout,
		ResponseHeaderTimeout: cfg.HeaderTimeout,
		DialContext: (&net.Dialer{
			Timeout:   cfg.DialTimeout,
			KeepAlive: 30 * time.Second,
		}).DialContext,
	}

	return ft, nil
}

func (ft *FingerprintTransport) hostLock(addr string) *sync.Mutex {
	ft.mu.Lock()
	defer ft.mu.Unlock()
	m, ok := ft.dialMu[addr]
	if !ok {
		m = &sync.Mutex{}
		ft.dialMu[addr] = m
	}
	return m
}

func (ft *FingerprintTransport) dialUTLS(ctx context.Context, network, addr string) (*utls.UConn, error) {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		host = addr
	}
	dialer := &net.Dialer{
		Timeout:   ft.cfg.DialTimeout,
		KeepAlive: 30 * time.Second,
	}
	rawConn, err := dialer.DialContext(ctx, network, addr)
	if err != nil {
		return nil, err
	}

	uCfg := &utls.Config{
		ServerName:         host,
		InsecureSkipVerify: ft.cfg.InsecureSkipVerify,
		RootCAs:            ft.cfg.RootCAs,
	}
	uConn := utls.UClient(rawConn, uCfg, ft.helloID)
	if err := uConn.HandshakeContext(ctx); err != nil {
		_ = rawConn.Close()
		return nil, err
	}
	return uConn, nil
}

func canonicalHostPort(uHost string, scheme string) string {
	if _, _, err := net.SplitHostPort(uHost); err == nil {
		return uHost
	}
	if strings.EqualFold(scheme, "http") {
		return net.JoinHostPort(uHost, "80")
	}
	return net.JoinHostPort(uHost, "443")
}

func (ft *FingerprintTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	if strings.EqualFold(req.URL.Scheme, "http") {
		return ft.plainHTTP.RoundTrip(req)
	}

	addr := canonicalHostPort(req.URL.Host, "https")

	// Fast path 1: existing healthy H2 multiplexed connection
	ft.mu.Lock()
	cc := ft.h2Conns[addr]
	hint, hasHint := ft.alpnHint[addr]
	if hasHint && time.Now().After(hint.expires) {
		delete(ft.alpnHint, addr)
		hasHint = false
	}
	ft.mu.Unlock()

	if cc != nil && cc.CanTakeNewRequest() {
		resp, err := cc.RoundTrip(req)
		if err == nil {
			return resp, nil
		}
		ft.evictH2(addr, cc)
		if !isRetryableTransportErr(err) || req.Body != nil {
			return nil, err
		}
	}

	// Fast path 2: cached http/1.1 origin -> go straight through pooled h1Trans
	if hasHint && hint.proto == "http/1.1" {
		return ft.h1Trans.RoundTrip(req)
	}

	// Slow path: synchronize per-host dial so concurrent cold requests share the H2 connection
	lock := ft.hostLock(addr)
	lock.Lock()
	ft.mu.Lock()
	cc = ft.h2Conns[addr]
	hint, hasHint = ft.alpnHint[addr]
	if hasHint && time.Now().After(hint.expires) {
		delete(ft.alpnHint, addr)
		hasHint = false
	}
	ft.mu.Unlock()

	if cc != nil && cc.CanTakeNewRequest() {
		lock.Unlock()
		return cc.RoundTrip(req)
	}
	if hasHint && hint.proto == "http/1.1" {
		lock.Unlock()
		return ft.h1Trans.RoundTrip(req)
	}

	uConn, err := ft.dialUTLS(req.Context(), "tcp", addr)
	if err != nil {
		lock.Unlock()
		return nil, err
	}

	proto := uConn.ConnectionState().NegotiatedProtocol
	if proto == "h2" {
		newCC, err := ft.h2Trans.NewClientConn(uConn)
		if err != nil {
			_ = uConn.Close()
			lock.Unlock()
			return nil, err
		}
		ft.mu.Lock()
		ft.h2Conns[addr] = newCC
		ft.alpnHint[addr] = alpnEntry{proto: "h2", expires: time.Now().Add(10 * time.Minute)}
		ft.mu.Unlock()
		lock.Unlock()
		return newCC.RoundTrip(req)
	}

	// Origin negotiated HTTP/1.1: pass handshaked uConn to pooled h1Trans
	ft.mu.Lock()
	ft.alpnHint[addr] = alpnEntry{proto: "http/1.1", expires: time.Now().Add(10 * time.Minute)}
	if prev := ft.pendingH1[addr]; prev != nil {
		_ = prev.Close()
	}
	ft.pendingH1[addr] = uConn
	ft.mu.Unlock()
	lock.Unlock()

	return ft.h1Trans.RoundTrip(req)
}

func (ft *FingerprintTransport) evictH2(addr string, target *http2.ClientConn) {
	ft.mu.Lock()
	if ft.h2Conns[addr] == target {
		delete(ft.h2Conns, addr)
	}
	ft.mu.Unlock()
	_ = target.Close()
}

func (ft *FingerprintTransport) CloseIdleConnections() {
	ft.h1Trans.CloseIdleConnections()
	ft.plainHTTP.CloseIdleConnections()
	ft.mu.Lock()
	for k, cc := range ft.h2Conns {
		_ = cc.Close()
		delete(ft.h2Conns, k)
	}
	for k, c := range ft.pendingH1 {
		_ = c.Close()
		delete(ft.pendingH1, k)
	}
	ft.mu.Unlock()
}

func isRetryableTransportErr(err error) bool {
	if err == nil {
		return false
	}
	var netErr net.Error
	if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
		return true
	}
	if errors.As(err, &netErr) && netErr.Timeout() {
		return false
	}
	msg := err.Error()
	return strings.Contains(msg, "GOAWAY") || strings.Contains(msg, "closed") || strings.Contains(msg, "broken pipe")
}

type ForwarderHandler struct {
	transport   *FingerprintTransport
	dialTimeout time.Duration
	verbose     bool
}

func NewForwarderHandler(t *FingerprintTransport, dialTimeout time.Duration, verbose bool) *ForwarderHandler {
	return &ForwarderHandler{
		transport:   t,
		dialTimeout: dialTimeout,
		verbose:     verbose,
	}
}

func (h *ForwarderHandler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodConnect {
		h.handleConnect(w, r)
		return
	}

	outReq := r.Clone(r.Context())
	outReq.RequestURI = ""
	if fwdTarget := strings.TrimSpace(r.Header.Get("X-eBlocker-Forward-URL")); fwdTarget != "" {
		parsed, parseErr := url.Parse(fwdTarget)
		if parseErr != nil || parsed.Host == "" || (parsed.Scheme != "https" && parsed.Scheme != "http") {
			w.Header().Set("X-eBlocker-Proxy-Error", "1")
			http.Error(w, "Bad Request: invalid X-eBlocker-Forward-URL", http.StatusBadRequest)
			return
		}
		outReq.URL = parsed
		outReq.Host = parsed.Host
	} else {
		if outReq.URL.Scheme == "" {
			if r.TLS != nil || strings.HasSuffix(r.Host, ":443") {
				outReq.URL.Scheme = "https"
			} else {
				outReq.URL.Scheme = "http"
			}
		}
		if outReq.URL.Host == "" {
			outReq.URL.Host = r.Host
		}
		if outReq.Host == "" {
			outReq.Host = outReq.URL.Host
		}
	}

	cleanHeaders(outReq.Header, scrubbedReqHeaders)
	if connHdr := r.Header.Get("Connection"); connHdr != "" {
		for _, field := range strings.Split(connHdr, ",") {
			if f := strings.TrimSpace(field); f != "" {
				outReq.Header.Del(f)
			}
		}
	}

	resp, err := h.transport.RoundTrip(outReq)
	if err != nil {
		if h.verbose {
			log.Printf("upstream error %s %s: %v", outReq.Method, outReq.URL.String(), err)
		}
		w.Header().Set("X-eBlocker-Proxy-Error", "1")
		http.Error(w, "Bad Gateway: "+err.Error(), http.StatusBadGateway)
		return
	}
	defer resp.Body.Close()

	dst := w.Header()
	for k, vals := range resp.Header {
		if hopRespHeaders[http.CanonicalHeaderKey(k)] {
			continue
		}
		for _, v := range vals {
			dst.Add(k, v)
		}
	}
	if h.verbose {
		log.Printf("%s %s -> %d (%s)", outReq.Method, outReq.URL.String(), resp.StatusCode, resp.Proto)
	}
	w.WriteHeader(resp.StatusCode)
	_, _ = io.Copy(w, resp.Body)
}

func (h *ForwarderHandler) handleConnect(w http.ResponseWriter, r *http.Request) {
	target := r.Host
	if target == "" {
		target = r.URL.Host
	}
	if _, _, err := net.SplitHostPort(target); err != nil {
		target = net.JoinHostPort(target, "443")
	}

	upstream, err := (&net.Dialer{Timeout: h.dialTimeout}).DialContext(r.Context(), "tcp", target)
	if err != nil {
		http.Error(w, "Bad Gateway: "+err.Error(), http.StatusBadGateway)
		return
	}

	hj, ok := w.(http.Hijacker)
	if !ok {
		_ = upstream.Close()
		http.Error(w, "Hijacking not supported", http.StatusInternalServerError)
		return
	}
	clientConn, _, err := hj.Hijack()
	if err != nil {
		_ = upstream.Close()
		return
	}

	_, _ = clientConn.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		_, _ = io.Copy(upstream, clientConn)
		if tc, ok := upstream.(*net.TCPConn); ok {
			_ = tc.CloseWrite()
		}
	}()
	go func() {
		defer wg.Done()
		_, _ = io.Copy(clientConn, upstream)
		if tc, ok := clientConn.(*net.TCPConn); ok {
			_ = tc.CloseWrite()
		}
	}()
	wg.Wait()
	_ = upstream.Close()
	_ = clientConn.Close()
}

func cleanHeaders(hdr http.Header, drop map[string]bool) {
	for k := range hdr {
		if drop[http.CanonicalHeaderKey(k)] {
			delete(hdr, k)
		}
	}
}

func main() {
	listenAddr := flag.String("listen", "127.0.0.1:3129", "listen address for Squid cache_peer HTTP proxy")
	fingerprint := flag.String("fingerprint", "chrome", "uTLS ClientHello profile (chrome, firefox, safari, ios, random)")
	dialTimeout := flag.Duration("dial-timeout", 10*time.Second, "upstream TCP+TLS handshake timeout")
	headerTimeout := flag.Duration("header-timeout", 30*time.Second, "upstream response header timeout")
	idleTimeout := flag.Duration("idle-timeout", 90*time.Second, "idle connection timeout")
	verbose := flag.Bool("verbose", false, "log each forwarded request")
	flag.Parse()

	cfg := Config{
		ListenAddr:    *listenAddr,
		Fingerprint:   *fingerprint,
		DialTimeout:   *dialTimeout,
		HeaderTimeout: *headerTimeout,
		IdleTimeout:   *idleTimeout,
	}
	transport, err := NewFingerprintTransport(cfg)
	if err != nil {
		log.Fatalf("init transport: %v", err)
	}

	srv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           NewForwarderHandler(transport, cfg.DialTimeout, *verbose),
		ReadHeaderTimeout: 30 * time.Second,
		IdleTimeout:       cfg.IdleTimeout,
	}

	ln, err := net.Listen("tcp", cfg.ListenAddr)
	if err != nil {
		log.Fatalf("listen %s: %v", cfg.ListenAddr, err)
	}
	log.Printf("eblocker-tls-forwarder listening on %s (fingerprint=%s)", ln.Addr().String(), cfg.Fingerprint)

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	go func() {
		<-ctx.Done()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdownCtx)
		transport.CloseIdleConnections()
	}()

	if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatalf("serve error: %v", err)
	}
}
