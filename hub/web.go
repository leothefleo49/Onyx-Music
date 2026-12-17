package main

import (
	"embed"
	"io/fs"
	"net/http"
	"path"
	"strconv"
	"strings"
	"time"
)

// webAppFS holds the cross-platform Onyx Web PWA served at /app/.
//
//go:embed web/app
var webAppFS embed.FS

// handleWebApp serves the embedded PWA assets under /app/. The app is a static
// single-page shell that talks to the same-origin Hub APIs (/api/v1/*).
func (s *Server) handleWebApp(w http.ResponseWriter, r *http.Request) {
	p := r.URL.Path
	if p == "/app" {
		http.Redirect(w, r, "/app/", http.StatusMovedPermanently)
		return
	}
	rel := strings.TrimPrefix(p, "/app/")
	if rel == "" {
		rel = "index.html"
	}
	if strings.Contains(rel, "..") || strings.Contains(rel, "\\") || strings.HasPrefix(rel, "/") {
		http.NotFound(w, r)
		return
	}
	data, err := fs.ReadFile(webAppFS, "web/app/"+rel)
	if err != nil {
		http.NotFound(w, r)
		return
	}
	header := w.Header()
	header.Set("X-Content-Type-Options", "nosniff")
	header.Set("Referrer-Policy", "no-referrer")
	header.Set("Service-Worker-Allowed", "/app/")
	// The PWA is updated together with the Hub binary, so let browsers
	// revalidate the shell and service worker instead of pinning old JS.
	switch path.Ext(rel) {
	case ".html":
		header.Set("Content-Type", "text/html; charset=utf-8")
		header.Set("Cache-Control", "no-cache")
	case ".js":
		header.Set("Content-Type", "text/javascript; charset=utf-8")
		header.Set("Cache-Control", "no-cache")
	case ".css":
		header.Set("Content-Type", "text/css; charset=utf-8")
		header.Set("Cache-Control", "no-cache")
	case ".webmanifest":
		header.Set("Content-Type", "application/manifest+json; charset=utf-8")
		header.Set("Cache-Control", "no-cache")
	case ".png":
		header.Set("Content-Type", "image/png")
		header.Set("Cache-Control", "public, max-age=86400")
	case ".svg":
		header.Set("Content-Type", "image/svg+xml")
		header.Set("Cache-Control", "public, max-age=86400")
	case ".ico":
		header.Set("Content-Type", "image/x-icon")
		header.Set("Cache-Control", "public, max-age=86400")
	default:
		header.Set("Content-Type", "application/octet-stream")
	}
	header.Set("Content-Length", strconv.Itoa(len(data)))
	header.Set("Last-Modified", webAppBuildTime.UTC().Format(http.TimeFormat))
	if r.Method == http.MethodHead {
		return
	}
	_, _ = w.Write(data)
}

// webAppBuildTime gives embedded assets a stable Last-Modified value so
// conditional requests still work without touching the filesystem.
var webAppBuildTime = time.Now()
