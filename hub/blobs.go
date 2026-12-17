package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

const maxBlobBytes = int64(4 << 30) // 4 GiB

type pendingUpload struct {
	ID          string
	AccountID   string
	Sha256      string
	Size        int64
	ContentType string
	Filename    string
	Received    int64
	TempPath    string
}

type uploadStore struct {
	mu   sync.Mutex
	dir  string
	byID map[string]*pendingUpload
}

func newUploadStore(dir string) *uploadStore {
	return &uploadStore{dir: dir, byID: map[string]*pendingUpload{}}
}

func (u *uploadStore) create(accountID, sha string, size int64, contentType, filename string) (*pendingUpload, error) {
	id, err := randomToken(16)
	if err != nil {
		return nil, err
	}
	path := filepath.Join(u.dir, id+".part")
	f, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR|os.O_TRUNC, 0o644)
	if err != nil {
		return nil, err
	}
	_ = f.Close()
	up := &pendingUpload{
		ID: id, AccountID: accountID, Sha256: lowerHex(sha), Size: size,
		ContentType: contentType, Filename: filename, TempPath: path,
	}
	u.mu.Lock()
	u.byID[id] = up
	u.mu.Unlock()
	return up, nil
}

func (u *uploadStore) get(id string) (*pendingUpload, bool) {
	u.mu.Lock()
	defer u.mu.Unlock()
	up, ok := u.byID[id]
	return up, ok
}

func (u *uploadStore) remove(id string) {
	u.mu.Lock()
	delete(u.byID, id)
	u.mu.Unlock()
}

type blobInitRequest struct {
	Sha256      string `json:"sha256"`
	Size        int64  `json:"size"`
	ContentType string `json:"contentType"`
	Filename    string `json:"filename"`
}

func (s *Server) handleBlobInit(w http.ResponseWriter, r *http.Request, ctx authContext) {
	var req blobInitRequest
	if !readJSON(w, r, &req, 1<<20) {
		return
	}
	req.Sha256 = lowerHex(strings.TrimSpace(req.Sha256))
	if !validSha256(req.Sha256) {
		writeError(w, http.StatusBadRequest, "sha256 must be 64 hex characters")
		return
	}
	if req.Size < 0 || req.Size > maxBlobBytes {
		writeError(w, http.StatusBadRequest, "file is too large (max 4 GB)")
		return
	}
	if len(req.ContentType) > 128 {
		req.ContentType = req.ContentType[:128]
	}
	if req.ContentType == "" {
		req.ContentType = "application/octet-stream"
	}
	if len(req.Filename) > 255 {
		req.Filename = req.Filename[len(req.Filename)-255:]
	}
	if req.Filename == "" {
		req.Filename = req.Sha256
	}
	if existing, ok := s.BlobExists(ctx.Account.ID, req.Sha256); ok {
		writeJSON(w, http.StatusOK, map[string]any{"exists": true, "blob": existing})
		return
	}
	up, err := s.uploads.create(ctx.Account.ID, req.Sha256, req.Size, req.ContentType, req.Filename)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "could not start upload")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"exists": false, "uploadId": up.ID, "offset": 0, "size": up.Size,
	})
}

func (s *Server) handleBlobUpload(w http.ResponseWriter, r *http.Request) {
	ctx, err := s.authenticate(r)
	if err != nil {
		writeError(w, http.StatusUnauthorized, "not signed in")
		return
	}
	id := r.PathValue("id")
	up, ok := s.uploads.get(id)
	if !ok || up.AccountID != ctx.Account.ID {
		writeError(w, http.StatusNotFound, "upload not found")
		return
	}
	offset, _ := strconv.ParseInt(r.URL.Query().Get("offset"), 10, 64)
	if offset != up.Received {
		writeJSON(w, http.StatusConflict, map[string]any{
			"error": "offset mismatch", "offset": up.Received,
		})
		return
	}
	remaining := up.Size - up.Received
	if remaining < 0 {
		writeError(w, http.StatusBadRequest, "upload is already complete")
		return
	}
	f, err := os.OpenFile(up.TempPath, os.O_WRONLY|os.O_APPEND, 0o644)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "could not open upload")
		return
	}
	n, copyErr := io.Copy(f, io.LimitReader(r.Body, remaining+1))
	if syncErr := f.Sync(); syncErr != nil && copyErr == nil {
		copyErr = syncErr
	}
	_ = f.Close()
	up.Received += n
	if copyErr != nil {
		writeError(w, http.StatusBadRequest, "upload interrupted: "+copyErr.Error())
		return
	}
	if up.Received > up.Size {
		_ = os.Remove(up.TempPath)
		s.uploads.remove(id)
		writeError(w, http.StatusRequestEntityTooLarge, "uploaded more bytes than declared")
		return
	}
	if up.Received < up.Size {
		writeJSON(w, http.StatusOK, map[string]any{
			"complete": false, "offset": up.Received, "size": up.Size,
		})
		return
	}

	sum, err := fileSha256(up.TempPath)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "could not verify upload")
		return
	}
	if sum != up.Sha256 {
		_ = os.Remove(up.TempPath)
		s.uploads.remove(id)
		writeError(w, http.StatusBadRequest, fmt.Sprintf("checksum mismatch: got %s", sum))
		return
	}
	final := s.blobPath(up.Sha256)
	if err := os.MkdirAll(filepath.Dir(final), 0o755); err != nil {
		writeError(w, http.StatusInternalServerError, "could not store file")
		return
	}
	if err := os.Rename(up.TempPath, final); err != nil {
		writeError(w, http.StatusInternalServerError, "could not store file")
		return
	}
	blob := Blob{
		Sha256: up.Sha256, Size: up.Size, ContentType: up.ContentType,
		Filename: up.Filename, CreatedAt: nowMs(),
	}
	if err := s.InsertBlob(up.AccountID, blob, final); err != nil {
		writeError(w, http.StatusInternalServerError, "could not record file")
		return
	}
	s.uploads.remove(id)
	// A blob upload is not a sync-document change; waking every device here
	// only caused extra pulls while a file was uploading.
	writeJSON(w, http.StatusOK, map[string]any{"complete": true, "blob": blob})
}

func (s *Server) handleBlobList(w http.ResponseWriter, r *http.Request, ctx authContext) {
	blobs, err := s.ListBlobs(ctx.Account.ID)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"blobs": blobs})
}

func (s *Server) handleBlobGet(w http.ResponseWriter, r *http.Request) {
	ctx, err := s.authenticate(r)
	if err != nil {
		writeError(w, http.StatusUnauthorized, "not signed in")
		return
	}
	s.serveBlob(w, r, ctx, false)
}

func (s *Server) handleBlobHead(w http.ResponseWriter, r *http.Request) {
	ctx, err := s.authenticate(r)
	if err != nil {
		writeError(w, http.StatusUnauthorized, "not signed in")
		return
	}
	s.serveBlob(w, r, ctx, true)
}

func (s *Server) serveBlob(w http.ResponseWriter, r *http.Request, ctx authContext, headOnly bool) {
	sha := lowerHex(r.PathValue("sha"))
	if !validSha256(sha) {
		writeError(w, http.StatusBadRequest, "invalid sha256")
		return
	}
	blob, ok := s.BlobExists(ctx.Account.ID, sha)
	if !ok {
		writeError(w, http.StatusNotFound, "file not found")
		return
	}
	path := s.blobPath(sha)
	if _, err := os.Stat(path); err != nil {
		writeError(w, http.StatusGone, "file metadata exists but the file is missing")
		return
	}
	w.Header().Set("Content-Type", blob.ContentType)
	w.Header().Set("Content-Disposition", "attachment; filename=\""+sanitizeFilename(blob.Filename)+"\"")
	w.Header().Set("ETag", `"`+sha+`"`)
	w.Header().Set("Cache-Control", "private, max-age=31536000, immutable")
	if headOnly {
		http.ServeFile(w, r, path)
		return
	}
	http.ServeFile(w, r, path)
}

func fileSha256(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

func validSha256(s string) bool {
	if len(s) != 64 {
		return false
	}
	_, err := hex.DecodeString(s)
	return err == nil
}

func lowerHex(s string) string { return strings.ToLower(strings.TrimSpace(s)) }

func sanitizeFilename(name string) string {
	name = filepath.Base(name)
	name = strings.ReplaceAll(name, `"`, "_")
	name = strings.ReplaceAll(name, "\r", "")
	name = strings.ReplaceAll(name, "\n", "")
	if name == "." || name == ".." || name == "" {
		return "onyx-audio"
	}
	return name
}

// randomID is used by the upload sidecar (kept for future resumable restarts).
func randomID() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

var _ = errors.New
var _ = time.Now
