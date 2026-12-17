package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestWebAppRoutes(t *testing.T) {
	s := newTestServer(t)
	mux := http.NewServeMux()
	s.routes(mux)
	h := withCORS(mux)

	cases := []struct {
		path        string
		wantStatus  int
		wantType    string
		wantContain string
	}{
		{"/app", http.StatusMovedPermanently, "", ""},
		{"/app/", http.StatusOK, "text/html", "Onyx Web"},
		{"/app/index.html", http.StatusOK, "text/html", "/app/app.js"},
		{"/app/app.js", http.StatusOK, "text/javascript", "onyx_web_session_v1"},
		{"/app/app.css", http.StatusOK, "text/css", ".player"},
		{"/app/sw.js", http.StatusOK, "text/javascript", "onyx-web-v1"},
		{"/app/manifest.webmanifest", http.StatusOK, "application/manifest+json", "standalone"},
		{"/app/icon-192.png", http.StatusOK, "image/png", ""},
		{"/app/icon-512.png", http.StatusOK, "image/png", ""},
		{"/app/missing.js", http.StatusNotFound, "", ""},
	}
	for _, tc := range cases {
		req := httptest.NewRequest(http.MethodGet, tc.path, nil)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != tc.wantStatus {
			t.Errorf("%s: status=%d want %d", tc.path, rec.Code, tc.wantStatus)
			continue
		}
		if tc.wantType != "" {
			ct := rec.Header().Get("Content-Type")
			if !strings.Contains(ct, tc.wantType) {
				t.Errorf("%s: content-type=%q want %q", tc.path, ct, tc.wantType)
			}
		}
		if tc.wantContain != "" && !strings.Contains(rec.Body.String(), tc.wantContain) {
			t.Errorf("%s: body missing %q", tc.path, tc.wantContain)
		}
	}

	// The PWA shell and service worker must revalidate so Hub upgrades are picked up.
	req := httptest.NewRequest(http.MethodGet, "/app/app.js", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if cc := rec.Header().Get("Cache-Control"); cc != "no-cache" {
		t.Errorf("app.js Cache-Control=%q want no-cache", cc)
	}
	if rec.Header().Get("X-Content-Type-Options") != "nosniff" {
		t.Errorf("missing nosniff header")
	}

	// Traversal attempts must never escape the embedded app directory.
	req = httptest.NewRequest(http.MethodGet, "/app/", nil)
	req.URL.Path = "/app/../auth.go"
	rec = httptest.NewRecorder()
	s.handleWebApp(rec, req)
	if rec.Code != http.StatusNotFound {
		t.Errorf("path traversal status=%d want 404", rec.Code)
	}
}

func TestRootAndServerInfoAdvertiseWebApp(t *testing.T) {
	s := newTestServer(t)
	mux := http.NewServeMux()
	s.routes(mux)
	h := withCORS(mux)

	req := httptest.NewRequest(http.MethodGet, "/", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `href="/app/"`) {
		t.Errorf("root page does not link to /app/ (status=%d)", rec.Code)
	}

	req = httptest.NewRequest(http.MethodGet, "/api/v1/server-info", nil)
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), "web-app") {
		t.Errorf("server-info does not advertise web-app feature: %s", rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), appVersion) {
		t.Errorf("server-info missing version %s", appVersion)
	}
}
