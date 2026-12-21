package main

import (
	"crypto/rand"
	"crypto/subtle"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/argon2"
)

type authContext struct {
	Account Account
	Device  Device
}

func (s *Server) routes(mux *http.ServeMux) {
	mux.HandleFunc("GET /", s.handleRoot)
	mux.HandleFunc("GET /app", s.handleWebApp)
	mux.HandleFunc("GET /app/{rest...}", s.handleWebApp)
	mux.HandleFunc("GET /install", s.handleInstallPage)
	mux.HandleFunc("GET /install/onyx.apk", s.handleInstallApk)
	mux.HandleFunc("GET /api/health", s.handleHealth)
	mux.HandleFunc("GET /api/v1/server-info", s.handleServerInfo)
	mux.HandleFunc("POST /api/v1/register", s.handleRegister)
	mux.HandleFunc("POST /api/v1/login", s.handleLogin)
	// The PC that runs the Hub can adopt the owner account without a password.
	// Every other device still has to pair with a code.
	mux.HandleFunc("POST /api/v1/host/session", s.handleHostSession)
	mux.HandleFunc("POST /api/v1/pair/start", s.withAuth(s.handlePairStart))
	mux.HandleFunc("POST /api/v1/pair/claim", s.handlePairClaim)
	mux.HandleFunc("POST /api/v1/pair/nearby/enable", s.withAuth(s.handleNearbyEnable))
	mux.HandleFunc("GET /api/v1/me", s.withAuth(s.handleMe))
	mux.HandleFunc("DELETE /api/v1/devices/{id}", s.withAuth(s.handleDeleteDevice))
	mux.HandleFunc("POST /api/v1/sync/push", s.withAuth(s.handlePush))
	mux.HandleFunc("GET /api/v1/sync/changes", s.withAuth(s.handleChanges))
	mux.HandleFunc("POST /api/v1/playback/now", s.withAuth(s.handleNowPlayingPost))
	mux.HandleFunc("GET /api/v1/playback/now", s.withAuth(s.handleNowPlayingGet))
	mux.HandleFunc("POST /api/v1/diagnostics", s.withAuth(s.handleDiagnosticsUpload))
	mux.HandleFunc("GET /api/v1/diagnostics", s.handleDiagnosticsList)
	mux.HandleFunc("GET /api/v1/diagnostics/{name}", s.handleDiagnosticsGet)
	mux.HandleFunc("GET /api/v1/jam/nearby", s.withAuth(s.handleJamNearby))
	mux.HandleFunc("GET /api/v1/events", s.handleEvents)
	mux.HandleFunc("POST /api/v1/blobs/init", s.withAuth(s.handleBlobInit))
	mux.HandleFunc("PUT /api/v1/blobs/upload/{id}", s.handleBlobUpload)
	mux.HandleFunc("GET /api/v1/blobs", s.withAuth(s.handleBlobList))
	mux.HandleFunc("GET /api/v1/blobs/{sha}", s.handleBlobGet)
	mux.HandleFunc("HEAD /api/v1/blobs/{sha}", s.handleBlobHead)
}

func (s *Server) withAuth(fn func(http.ResponseWriter, *http.Request, authContext)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		ctx, err := s.authenticate(r)
		if err != nil {
			writeError(w, http.StatusUnauthorized, "not signed in")
			return
		}
		s.TouchDevice(ctx.Device.ID)
		fn(w, r, ctx)
	}
}

func (s *Server) authenticate(r *http.Request) (authContext, error) {
	token := strings.TrimSpace(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer"))
	if token == "" {
		token = strings.TrimSpace(r.URL.Query().Get("token"))
	}
	if token == "" {
		return authContext{}, errors.New("missing token")
	}
	account, device, err := s.DeviceByToken(token)
	if err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return authContext{}, errors.New("invalid token")
		}
		return authContext{}, err
	}
	return authContext{Account: account, Device: device}, nil
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"ok": true, "name": appName, "version": appVersion,
		"startedAt": s.startedAt.UnixMilli(),
	})
}

func (s *Server) handleServerInfo(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"name":    appName,
		"version": appVersion,
		"urls":    s.URLs(":3769", false),
		"features": []string{
			"accounts", "devices", "pairing", "sync-docs", "sync-blobs", "sse", "host-session", "web-app",
		},
	})
}

func (s *Server) handleRoot(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != "/" {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	_, _ = w.Write([]byte(`<!doctype html>
<html><head><meta charset="utf-8"><title>Onyx Hub</title>
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
body{margin:0;min-height:100vh;display:grid;place-items:center;background:#08090c;color:#f4f4f5;font:15px/1.5 system-ui,sans-serif}
.card{max-width:520px;padding:36px 40px;border:1px solid #26272c;border-radius:20px;background:#111216;box-shadow:0 24px 80px #0008}
h1{margin:0 0 4px;font-size:28px}.dot{color:#b7f34a}.muted{color:#8b8d96}code{color:#b7f34a}
</style></head><body><div class="card">
<h1>Onyx <span class="dot">Hub</span></h1>
<p class="muted">Accounts, library sync and music relay for Onyx Music.</p>
<p>Server version <code>` + appVersion + `</code>. Open the Onyx app and add this server:</p>
<p><code id="u">loading…</code></p>
<a style="display:inline-block;margin:8px 0 4px;padding:11px 18px;border-radius:12px;background:#b7f34a;color:#0b0c10;font-weight:700;text-decoration:none" href="/app/">Open Onyx Web →</a>
<p class="muted">Onyx Web works in any browser (iPhone, iPad, Mac, Android, Windows): your synced library, Hub downloads and Jam rooms. Your music and account data stay on this PC or your own devices.</p>
<script>
fetch('/api/v1/server-info').then(r=>r.json()).then(d=>{
  document.getElementById('u').textContent = d.urls.join('  ·  ');
}).catch(()=>{document.getElementById('u').textContent='Onyx Hub is running.'});
</script>
</div></body></html>`))
}

func (s *Server) handleInstallPage(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	_, _ = w.Write([]byte(`<!doctype html>
<html><head><meta charset="utf-8"><title>Install Onyx Music</title>
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
body{margin:0;min-height:100vh;display:grid;place-items:center;background:#08090c;color:#f4f4f5;font:16px/1.55 system-ui,sans-serif}
.card{max-width:560px;padding:34px;border:1px solid #26272c;border-radius:20px;background:#111216}
h1{margin:0 0 8px}.dot{color:#b7f34a}.muted{color:#8b8d96}
a{display:inline-block;margin-top:18px;padding:14px 20px;border-radius:12px;background:#b7f34a;color:#0b0c0f;font-weight:700;text-decoration:none}
code{color:#b7f34a}
</style></head><body><div class="card">
<h1>Onyx <span class="dot">Music</span> in your browser</h1>
<p class="muted">Use <strong>Onyx Web</strong> on any device (iPhone, iPad, Mac, Android, Windows) to sync your library, stream Hub downloads and join Jam rooms. No install needed.</p>
<a href="/app/">Open Onyx Web</a>
<a style="background:#1c1f27;color:#f4f4f5;margin-left:10px" href="/install/onyx.apk">Download Android APK</a>
<p class="muted" style="margin-top:22px">Android will ask you to allow installs from this browser/app the first time. Accept, then open the downloaded file.</p>
<p class="muted">Phone setup after installing: <strong>Settings → Onyx Account &amp; Sync → Quick pair on this Wi-Fi</strong>. No account creation is needed — pairing is the setup.</p>
</div></body></html>`))
}

func (s *Server) handleInstallApk(w http.ResponseWriter, r *http.Request) {
	path := filepath.Join(s.DataDir(), "installers", "onyx.apk")
	if _, err := os.Stat(path); err != nil {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "application/vnd.android.package-archive")
	w.Header().Set("Content-Disposition", `attachment; filename="Onyx-Music.apk"`)
	http.ServeFile(w, r, path)
}

type registerRequest struct {
	Username    string `json:"username"`
	Password    string `json:"password"`
	DisplayName string `json:"displayName"`
	DeviceName  string `json:"deviceName"`
	Platform    string `json:"platform"`
}

func (s *Server) handleRegister(w http.ResponseWriter, r *http.Request) {
	var req registerRequest
	if !readJSON(w, r, &req, 1<<20) {
		return
	}
	username := strings.ToLower(strings.TrimSpace(req.Username))
	if !validUsername(username) {
		writeError(w, http.StatusBadRequest, "username must be 3-32 characters: letters, numbers, dot, dash or underscore")
		return
	}
	if len(req.Password) < 8 || len(req.Password) > 256 {
		writeError(w, http.StatusBadRequest, "password must be at least 8 characters")
		return
	}
	display := strings.TrimSpace(req.DisplayName)
	if display == "" {
		display = username
	}
	if len(display) > 48 {
		display = display[:48]
	}
	hash, err := hashPassword(req.Password)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "could not secure password")
		return
	}
	account, err := s.CreateAccount(username, display, hash)
	if err != nil {
		writeError(w, http.StatusConflict, err.Error())
		return
	}
	deviceName := cleanDeviceName(req.DeviceName)
	platform := cleanPlatform(req.Platform, r)
	device, token, err := s.CreateDevice(account.ID, deviceName, platform)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "account created, but device could not be registered")
		return
	}
	s.writeSession(w, account, device, token)
}

type loginRequest struct {
	Username   string `json:"username"`
	Password   string `json:"password"`
	DeviceName string `json:"deviceName"`
	Platform   string `json:"platform"`
}

func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	var req loginRequest
	if !readJSON(w, r, &req, 1<<20) {
		return
	}
	key := clientIP(r) + "|" + strings.ToLower(strings.TrimSpace(req.Username))
	if !s.limiter.Allow(key, 12, 10*time.Minute) {
		writeError(w, http.StatusTooManyRequests, "too many attempts; wait a few minutes")
		return
	}
	account, hash, err := s.AccountByUsername(strings.TrimSpace(req.Username))
	if err != nil || !verifyPassword(hash, req.Password) {
		writeError(w, http.StatusUnauthorized, "wrong username or password")
		return
	}
	s.limiter.Reset(key)
	deviceName := cleanDeviceName(req.DeviceName)
	platform := cleanPlatform(req.Platform, r)
	device, token, err := s.CreateDevice(account.ID, deviceName, platform)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "could not register this device")
		return
	}
	s.writeSession(w, account, device, token)
}

type hostSessionRequest struct {
	DeviceName string `json:"deviceName"`
	Platform   string `json:"platform"`
}

// handleHostSession gives the machine running the Hub a device token for the
// owner account. It is loopback-only, so a phone or another PC cannot use it;
// those devices pair with an 8-digit code or Quick Pair.
func (s *Server) handleHostSession(w http.ResponseWriter, r *http.Request) {
	if !isLocalRequest(r) {
		writeError(w, http.StatusForbidden, "host session is only available on the Hub PC")
		return
	}
	var req hostSessionRequest
	if r.Body != nil {
		_ = json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req)
	}
	account, err := s.EnsureOwnerAccount()
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	device, token, err := s.EnsureHostDevice(
		account.ID,
		cleanDeviceName(req.DeviceName),
		cleanPlatform(req.Platform, r),
	)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "could not register this PC")
		return
	}
	s.writeSession(w, account, device, token)
}

// isLocalRequest reports whether a request came from this PC. Both the Host
// header and the socket address must be local, and no public proxy forwarding
// headers may be present. That keeps loopback-only routes loopback-only even
// when Tailscale Funnel proxies public traffic to 127.0.0.1:3769.
func isLocalRequest(r *http.Request) bool {
	if r.Header.Get("X-Forwarded-For") != "" ||
		r.Header.Get("X-Real-IP") != "" ||
		r.Header.Get("Tailscale-Forwarded-For") != "" {
		return false
	}
	host := r.Host
	if h, _, err := net.SplitHostPort(host); err == nil {
		host = h
	}
	if !isLocalHost(host) {
		return false
	}
	remote := r.RemoteAddr
	if h, _, err := net.SplitHostPort(remote); err == nil {
		remote = h
	}
	return isLocalHost(remote)
}

func isLocalHost(host string) bool {
	host = strings.Trim(strings.TrimSpace(host), "[]")
	if host == "" {
		return false
	}
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return false
	}
	if ip.IsLoopback() {
		return true
	}
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return false
	}
	for _, addr := range addrs {
		if ipnet, ok := addr.(*net.IPNet); ok && ipnet.IP.Equal(ip) {
			return true
		}
	}
	return false
}

func (s *Server) writeSession(w http.ResponseWriter, account Account, device Device, token string) {
	devices, _ := s.ListDevices(account.ID)
	writeJSON(w, http.StatusOK, map[string]any{
		"token":   token,
		"account": account,
		"device":  device,
		"devices": devices,
		"server": map[string]any{
			"name": appName, "version": appVersion, "urls": s.URLs(":3769", false),
		},
	})
}

func (s *Server) handleMe(w http.ResponseWriter, r *http.Request, ctx authContext) {
	devices, _ := s.ListDevices(ctx.Account.ID)
	seq, _ := s.LatestSeq(ctx.Account.ID)
	writeJSON(w, http.StatusOK, map[string]any{
		"account": ctx.Account,
		"device":  ctx.Device,
		"devices": devices,
		"cursor":  seq,
	})
}

func (s *Server) handleDeleteDevice(w http.ResponseWriter, r *http.Request, ctx authContext) {
	id := r.PathValue("id")
	if id == ctx.Device.ID {
		writeError(w, http.StatusBadRequest, "use sign out for the current device")
		return
	}
	if err := s.DeleteDevice(ctx.Account.ID, id); err != nil {
		writeError(w, http.StatusNotFound, "device not found")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handlePairStart(w http.ResponseWriter, r *http.Request, ctx authContext) {
	code, expires, err := s.CreatePairCode(ctx.Account.ID, 10*time.Minute)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"code":      code,
		"expiresAt": expires,
		"account":   ctx.Account,
		"urls":      s.URLs(":3769", false),
		"pairUri":   fmt.Sprintf("onyx://pair?code=%s&server=%s", code, firstNonEmpty(s.URLs(":3769", false))),
	})
}

func (s *Server) handleNearbyEnable(w http.ResponseWriter, r *http.Request, ctx authContext) {
	expires := s.EnableNearby(ctx.Account.ID, 10*time.Minute)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":        true,
		"expiresAt": expires,
	})
}

type pairClaimRequest struct {
	Code       string `json:"code"`
	DeviceName string `json:"deviceName"`
	Platform   string `json:"platform"`
}

func (s *Server) handlePairClaim(w http.ResponseWriter, r *http.Request) {
	var req pairClaimRequest
	if !readJSON(w, r, &req, 1<<20) {
		return
	}
	accountID, err := s.ClaimPairCode(req.Code)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	account, err := s.AccountByID(accountID)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "account not found")
		return
	}
	name := cleanDeviceName(req.DeviceName)
	platform := cleanPlatform(req.Platform, r)
	var device Device
	var token string
	if isLocalRequest(r) && platform == "windows" {
		// The PC hosting the Hub uses a stable identity. Claiming a code from
		// that same PC must never create a second Windows device row.
		device, token, err = s.EnsureHostDevice(account.ID, name, "windows")
	} else {
		device, token, err = s.CreateDevice(account.ID, name, platform)
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, "could not register device")
		return
	}
	s.writeSession(w, account, device, token)
}

func validUsername(username string) bool {
	if len(username) < 3 || len(username) > 32 {
		return false
	}
	for i, c := range username {
		ok := (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
			c == '.' || c == '_' || c == '-'
		if i == 0 && !((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
			return false
		}
		if !ok {
			return false
		}
	}
	return true
}

func cleanDeviceName(name string) string {
	name = strings.TrimSpace(name)
	if name == "" {
		name = "Onyx device"
	}
	if len(name) > 64 {
		name = name[:64]
	}
	return name
}

func cleanPlatform(platform string, r *http.Request) string {
	platform = strings.TrimSpace(platform)
	if platform == "" {
		platform = strings.TrimSpace(r.Header.Get("X-Onyx-Platform"))
	}
	if platform == "" {
		platform = "unknown"
	}
	if len(platform) > 32 {
		platform = platform[:32]
	}
	return platform
}

func firstNonEmpty(values []string) string {
	if len(values) == 0 {
		return ""
	}
	return values[0]
}

func clientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err == nil {
		return host
	}
	return r.RemoteAddr
}

// --- password hashing -------------------------------------------------------

const (
	argonTime    = 1
	argonMemory  = 64 * 1024
	argonThreads = 4
	argonKeyLen  = 32
)

func hashPassword(password string) (string, error) {
	salt := make([]byte, 16)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	key := argon2.IDKey([]byte(password), salt, argonTime, argonMemory, argonThreads, argonKeyLen)
	return fmt.Sprintf("argon2id$v=19$m=%d,t=%d,p=%d$%s$%s",
		argonMemory, argonTime, argonThreads,
		base64.RawStdEncoding.EncodeToString(salt),
		base64.RawStdEncoding.EncodeToString(key)), nil
}

func verifyPassword(encoded, password string) bool {
	parts := strings.Split(encoded, "$")
	if len(parts) != 5 || parts[0] != "argon2id" || parts[1] != "v=19" {
		return false
	}
	var memory uint32
	var iterations uint32
	var threads uint8
	if _, err := fmt.Sscanf(parts[2], "m=%d,t=%d,p=%d", &memory, &iterations, &threads); err != nil {
		return false
	}
	salt, err := base64.RawStdEncoding.DecodeString(parts[3])
	if err != nil {
		return false
	}
	expected, err := base64.RawStdEncoding.DecodeString(parts[4])
	if err != nil {
		return false
	}
	actual := argon2.IDKey([]byte(password), salt, iterations, memory, threads, uint32(len(expected)))
	return subtle.ConstantTimeCompare(actual, expected) == 1
}

// --- tiny in-memory login throttle -----------------------------------------

type rateLimiter struct {
	mu       sync.Mutex
	attempts map[string][]int64
}

func newRateLimiter() *rateLimiter {
	return &rateLimiter{attempts: map[string][]int64{}}
}

func (l *rateLimiter) Allow(key string, max int, window time.Duration) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	cutoff := time.Now().Add(-window).UnixMilli()
	rows := l.attempts[key]
	keep := rows[:0]
	for _, t := range rows {
		if t >= cutoff {
			keep = append(keep, t)
		}
	}
	keep = append(keep, time.Now().UnixMilli())
	l.attempts[key] = keep
	return len(keep) <= max
}

func (l *rateLimiter) Reset(key string) {
	l.mu.Lock()
	delete(l.attempts, key)
	l.mu.Unlock()
}
