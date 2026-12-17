package main

import (
	"archive/zip"
	"bytes"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func zipBytes(t *testing.T) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	w, err := zw.Create("hello.txt")
	if err != nil {
		t.Fatal(err)
	}
	_, _ = w.Write([]byte("diagnostics"))
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestDiagnosticsUploadListAndGet(t *testing.T) {
	s := newTestServer(t)
	acct, _ := s.CreateAccount("diag", "Diag", "hash")
	dev, _, _ := s.CreateDevice(acct.ID, "Tyler's Z Flip7", "android")

	body := zipBytes(t)
	req := httptest.NewRequest(http.MethodPost, "/api/v1/diagnostics", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	s.handleDiagnosticsUpload(rec, req, authContext{Account: acct, Device: dev})
	if rec.Code != http.StatusOK {
		t.Fatalf("upload status=%d body=%s", rec.Code, rec.Body.String())
	}

	// Non-zip bodies are rejected.
	req = httptest.NewRequest(http.MethodPost, "/api/v1/diagnostics", bytes.NewReader([]byte("not a zip")))
	rec = httptest.NewRecorder()
	s.handleDiagnosticsUpload(rec, req, authContext{Account: acct, Device: dev})
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("invalid upload status=%d, want 400", rec.Code)
	}

	list := s.listDiagnostics()
	if len(list) != 1 || list[0].Size != int64(len(body)) {
		t.Fatalf("diagnostics list = %+v", list)
	}
	matches, _ := filepath.Glob(filepath.Join(s.dataDir, "diagnostics", "*.zip"))
	if len(matches) != 1 {
		t.Fatalf("stored zip files = %v", matches)
	}
}

func TestDiagnosticsRemoteAccessRejected(t *testing.T) {
	s := newTestServer(t)
	req := httptest.NewRequest(http.MethodGet, "https://desktop.tail.ts.net/api/v1/diagnostics", nil)
	req.RemoteAddr = "127.0.0.1:5000"
	req.Host = "desktop.tail.ts.net"
	req.Header.Set("X-Forwarded-For", "203.0.113.9")
	rec := httptest.NewRecorder()
	s.handleDiagnosticsList(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("remote list status=%d, want 403", rec.Code)
	}
}

func TestDiagnosticsPruneKeepsNewest(t *testing.T) {
	s := newTestServer(t)
	dir := s.diagnosticsDir()
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < maxDiagBundles+5; i++ {
		name := filepath.Join(dir, fmt.Sprintf("bundle-%02d.zip", i))
		if err := os.WriteFile(name, []byte("PK\x03\x04"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	s.pruneDiagnostics(dir)
	if got := len(s.listDiagnostics()); got != maxDiagBundles {
		t.Fatalf("after prune bundles=%d, want %d", got, maxDiagBundles)
	}
}
