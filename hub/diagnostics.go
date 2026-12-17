package main

import (
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

// Diagnostics bundles are full, already-redacted debug zips uploaded by paired
// devices so their logs survive app reinstalls/"clear storage" and can be
// read on the Hub PC over Tailscale. Reading them is loopback-only: Funnel
// traffic must never be able to download another device's logs.
const (
	maxDiagBundleBytes = 24 << 20
	maxDiagBundles     = 30
)

type diagEntry struct {
	Name      string `json:"name"`
	Size      int64  `json:"size"`
	CreatedAt int64  `json:"createdAt"`
}

func (s *Server) diagnosticsDir() string { return filepath.Join(s.dataDir, "diagnostics") }

func sanitizeDiagPart(in string) string {
	var b strings.Builder
	for _, r := range in {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '-', r == '_':
			b.WriteRune(r)
		default:
			b.WriteByte('_')
		}
	}
	out := strings.Trim(b.String(), "._")
	if len(out) > 32 {
		out = out[:32]
	}
	if out == "" {
		out = "device"
	}
	return out
}

func (s *Server) pruneDiagnostics(dir string) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	type item struct {
		name string
		mod  time.Time
	}
	var zips []item
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".zip") {
			continue
		}
		if info, err := e.Info(); err == nil {
			zips = append(zips, item{name: e.Name(), mod: info.ModTime()})
		}
	}
	sort.Slice(zips, func(i, j int) bool { return zips[i].mod.After(zips[j].mod) })
	for i := maxDiagBundles; i < len(zips); i++ {
		_ = os.Remove(filepath.Join(dir, zips[i].name))
	}
}

func (s *Server) handleDiagnosticsUpload(w http.ResponseWriter, r *http.Request, ctx authContext) {
	r.Body = http.MaxBytesReader(w, r.Body, maxDiagBundleBytes)
	data, err := io.ReadAll(r.Body)
	if err != nil {
		writeError(w, http.StatusRequestEntityTooLarge, "diagnostics bundle too large (max 24 MB)")
		return
	}
	if len(data) < 4 || data[0] != 'P' || data[1] != 'K' {
		writeError(w, http.StatusBadRequest, "diagnostics upload must be a zip bundle")
		return
	}
	dir := s.diagnosticsDir()
	if err := os.MkdirAll(dir, 0o755); err != nil {
		writeError(w, http.StatusInternalServerError, "could not store diagnostics")
		return
	}
	now := time.Now()
	deviceID := ctx.Device.ID
	if len(deviceID) > 8 {
		deviceID = deviceID[:8]
	}
	name := now.Format("20060102-150405") + "-" + sanitizeDiagPart(ctx.Device.Name) + "-" + sanitizeDiagPart(deviceID) + ".zip"
	tmp := filepath.Join(dir, name+".tmp")
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		writeError(w, http.StatusInternalServerError, "could not store diagnostics")
		return
	}
	if err := os.Rename(tmp, filepath.Join(dir, name)); err != nil {
		_ = os.Remove(tmp)
		writeError(w, http.StatusInternalServerError, "could not finalize diagnostics")
		return
	}
	s.pruneDiagnostics(dir)
	log.Printf("diagnostics bundle stored: %s %dB from %s", name, len(data), ctx.Device.Name)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok": true, "name": name, "size": len(data), "createdAt": now.UnixMilli(),
	})
}

func (s *Server) listDiagnostics() []diagEntry {
	dir := s.diagnosticsDir()
	entries, err := os.ReadDir(dir)
	if err != nil {
		return []diagEntry{}
	}
	out := make([]diagEntry, 0, len(entries))
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".zip") {
			continue
		}
		if info, err := e.Info(); err == nil {
			out = append(out, diagEntry{Name: e.Name(), Size: info.Size(), CreatedAt: info.ModTime().UnixMilli()})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].CreatedAt > out[j].CreatedAt })
	return out
}

// handleDiagnosticsList is loopback-only so logs can be read on the Hub PC
// (for example over Tailscale SSH/RDP) without exposing them through Funnel.
func (s *Server) handleDiagnosticsList(w http.ResponseWriter, r *http.Request) {
	if !isLocalRequest(r) {
		writeError(w, http.StatusForbidden, "diagnostics are readable only on the Hub PC")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"bundles": s.listDiagnostics()})
}

func (s *Server) handleDiagnosticsGet(w http.ResponseWriter, r *http.Request) {
	if !isLocalRequest(r) {
		writeError(w, http.StatusForbidden, "diagnostics are readable only on the Hub PC")
		return
	}
	name := r.PathValue("name")
	if name == "" || strings.ContainsAny(name, `/\`) || strings.Contains(name, "..") || !strings.HasSuffix(name, ".zip") {
		writeError(w, http.StatusBadRequest, "invalid bundle name")
		return
	}
	path := filepath.Join(s.diagnosticsDir(), name)
	if _, err := os.Stat(path); err != nil {
		writeError(w, http.StatusNotFound, "bundle not found")
		return
	}
	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Disposition", `attachment; filename="`+name+`"`)
	http.ServeFile(w, r, path)
}
