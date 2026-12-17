// Onyx Hub — the account, sync and music relay for Onyx Music.
//
// It is intentionally a single self-contained binary: the Windows app can run it
// locally, and the phone talks to it over the home network (or a tunnel).
package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"syscall"
	"time"
)

const (
	appName    = "Onyx Hub"
	appVersion = "0.2.8"
)

func main() {
	var (
		addr    = flag.String("addr", envOr("ONYX_HUB_ADDR", ":3769"), "listen address")
		dataDir = flag.String("data", envOr("ONYX_HUB_DATA", defaultDataDir()), "data directory")
		cert    = flag.String("tls-cert", os.Getenv("ONYX_HUB_TLS_CERT"), "optional TLS certificate")
		key     = flag.String("tls-key", os.Getenv("ONYX_HUB_TLS_KEY"), "optional TLS private key")
	)
	flag.Parse()

	log.SetFlags(log.Ldate | log.Ltime | log.Lmicroseconds)
	srv, err := NewServer(*dataDir)
	if err != nil {
		log.Fatalf("onyx hub: %v", err)
	}
	defer srv.Close()
	if owner, err := srv.EnsureOwnerAccount(); err != nil {
		log.Printf("owner account: %v", err)
	} else {
		log.Printf("owner account ready: %s", owner.Username)
	}
	hubLogPath := filepath.Join(srv.DataDir(), "hub.log")
	// hub.log used to grow forever (tens of MB). Rotate once at 8 MB, keeping
	// the previous file as hub.log.1.
	if info, err := os.Stat(hubLogPath); err == nil && info.Size() > 8<<20 {
		_ = os.Remove(hubLogPath + ".1")
		_ = os.Rename(hubLogPath, hubLogPath+".1")
	}
	if logFile, err := os.OpenFile(hubLogPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o644); err == nil {
		defer logFile.Close()
		log.SetOutput(io.MultiWriter(os.Stdout, logFile))
	}
	if removed, err := srv.CompactChangeLog(); err != nil {
		log.Printf("change-log compaction failed: %v", err)
	} else if removed > 0 {
		log.Printf("compacted %d obsolete sync snapshots", removed)
		if err := srv.Vacuum(); err != nil {
			log.Printf("database vacuum failed: %v", err)
		}
	}
	discoveryCtx, stopDiscovery := context.WithCancel(context.Background())
	defer stopDiscovery()
	go srv.StartDiscovery(discoveryCtx)

	mux := http.NewServeMux()
	srv.routes(mux)

	httpServer := &http.Server{
		Addr:              *addr,
		Handler:           withLogging(withCORS(mux)),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       90 * time.Second,
	}

	go func() {
		fmt.Printf("\n  %s %s\n", appName, appVersion)
		for _, u := range srv.URLs(*addr, *cert != "") {
			fmt.Printf("  %s\n", u)
		}
		fmt.Printf("  data: %s\n\n", srv.DataDir())
		var err error
		if *cert != "" && *key != "" {
			httpServer.TLSConfig = &tls.Config{MinVersion: tls.VersionTLS12}
			err = httpServer.ListenAndServeTLS(*cert, *key)
		} else {
			err = httpServer.ListenAndServe()
		}
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Fatalf("listen: %v", err)
		}
	}()

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, os.Interrupt, syscall.SIGTERM)
	<-stop
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = httpServer.Shutdown(ctx)
	fmt.Println("onyx hub stopped")
}

func envOr(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

func defaultDataDir() string {
	if runtime.GOOS == "windows" {
		if base := os.Getenv("LOCALAPPDATA"); base != "" {
			return filepath.Join(base, "OnyxHub")
		}
	}
	if base, err := os.UserConfigDir(); err == nil {
		return filepath.Join(base, "OnyxHub")
	}
	return filepath.Join(".", "onyx-hub-data")
}

// URLs returns every address a phone could use to reach this hub.
func (s *Server) URLs(addr string, tlsOn bool) []string {
	scheme := "http"
	if tlsOn {
		scheme = "https"
	}
	port := "3769"
	if host, p, err := net.SplitHostPort(addr); err == nil {
		if p != "" {
			port = p
		}
		_ = host
	}
	seen := map[string]bool{}
	var out []string
	for _, ip := range localIPv4s() {
		u := fmt.Sprintf("%s://%s:%s", scheme, ip, port)
		if !seen[u] {
			seen[u] = true
			out = append(out, u)
		}
	}
	if len(out) == 0 {
		out = append(out, fmt.Sprintf("%s://127.0.0.1:%s", scheme, port))
	}
	sort.Slice(out, func(i, j int) bool {
		return lanScore(out[i]) < lanScore(out[j]) || (lanScore(out[i]) == lanScore(out[j]) && out[i] < out[j])
	})
	// A stable public HTTPS address (Tailscale Funnel or a user-supplied
	// tunnel) must be shown first so pairing works away from home. The
	// desktop app writes this file when it enables the tunnel.
	if raw, err := os.ReadFile(filepath.Join(s.dataDir, "public-url")); err == nil {
		publicURL := strings.TrimSpace(string(raw))
		if publicURL != "" {
			out = append([]string{publicURL}, out...)
		}
	}
	return out
}

// lanScore keeps the address a phone on the home Wi-Fi is most likely to
// reach first: real private LANs beat VPN/CGNAT and virtual adapters.
func lanScore(raw string) int {
	host := strings.TrimPrefix(strings.TrimPrefix(raw, "http://"), "https://")
	if i := strings.LastIndex(host, ":"); i > 0 {
		host = host[:i]
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return 9
	}
	v4 := ip.To4()
	if v4 == nil {
		return 8
	}
	switch {
	case v4[0] == 192 && v4[1] == 168:
		return 0
	case v4[0] == 10:
		return 1
	case v4[0] == 172 && v4[1] >= 16 && v4[1] <= 31:
		return 2
	case v4[0] == 100 && v4[1] >= 64 && v4[1] <= 127:
		return 6
	default:
		return 5
	}
}

func localIPv4s() []string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	var out []string
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			var ip net.IP
			switch v := a.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip == nil || ip.IsLoopback() || ip.To4() == nil {
				continue
			}
			out = append(out, ip.String())
		}
	}
	return out
}

func withCORS(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Access-Control-Allow-Origin", "*")
		w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type")
		w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		next.ServeHTTP(w, r)
	})
}

type statusWriter struct {
	http.ResponseWriter
	status int
	bytes  int64
}

func (w *statusWriter) WriteHeader(code int) {
	w.status = code
	w.ResponseWriter.WriteHeader(code)
}

func (w *statusWriter) Write(p []byte) (int, error) {
	if w.status == 0 {
		w.status = http.StatusOK
	}
	n, err := w.ResponseWriter.Write(p)
	w.bytes += int64(n)
	return n, err
}

func (w *statusWriter) Flush() {
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func withLogging(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/v1/events" {
			next.ServeHTTP(w, r)
			return
		}
		start := time.Now()
		sw := &statusWriter{ResponseWriter: w}
		next.ServeHTTP(sw, r)
		if sw.status == 0 {
			sw.status = http.StatusOK
		}
		elapsed := time.Since(start)
		// Heartbeats and no-op sync pushes are routine. Logging every one of
		// them buried real failures under tens of megabytes of "200 1197B 600ms"
		// lines. Keep errors, slow requests, and pushes that changed documents.
		quietHeartbeat := r.URL.Path == "/api/v1/playback/now" || r.URL.Path == "/api/health" || r.URL.Path == "/api/v1/sync/changes"
		// Prefer the actual number of changed documents attached by handlePush;
		// statusWriter cannot see headers unless the handler exposed them.
		changed := ""
		if v, ok := w.Header()["X-Onyx-Changed"]; ok && len(v) > 0 {
			changed = v[0]
		}
		quietPush := r.URL.Path == "/api/v1/sync/push" && sw.status < http.StatusBadRequest &&
			(changed == "0" || changed == "") && elapsed < 500*time.Millisecond
		if quietHeartbeat && sw.status < http.StatusBadRequest && elapsed < 250*time.Millisecond {
			return
		}
		if quietPush {
			return
		}
		extra := ""
		if changed != "" {
			extra = " changed=" + changed
		}
		log.Printf("%s %s %d %dB %s%s", r.Method, r.URL.Path, sw.status, sw.bytes, elapsed.Round(time.Millisecond), extra)
	})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	if v != nil {
		_ = json.NewEncoder(w).Encode(v)
	}
}

func writeError(w http.ResponseWriter, status int, message string) {
	writeJSON(w, status, map[string]any{"error": message})
}

func readJSON(w http.ResponseWriter, r *http.Request, dst any, maxBytes int64) bool {
	if maxBytes <= 0 {
		maxBytes = 2 << 20
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxBytes)
	dec := json.NewDecoder(r.Body)
	if err := dec.Decode(dst); err != nil {
		writeError(w, http.StatusBadRequest, "invalid JSON: "+err.Error())
		return false
	}
	return true
}

func nowMs() int64 { return time.Now().UnixMilli() }
