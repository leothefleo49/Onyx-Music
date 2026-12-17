package main

import (
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	_ "modernc.org/sqlite"
)

type Account struct {
	ID          string `json:"id"`
	Username    string `json:"username"`
	DisplayName string `json:"displayName"`
	CreatedAt   int64  `json:"createdAt"`
}

type Device struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Platform   string `json:"platform"`
	CreatedAt  int64  `json:"createdAt"`
	LastSeenAt int64  `json:"lastSeenAt"`
}

type Doc struct {
	Collection string          `json:"collection"`
	ID         string          `json:"id"`
	Rev        int64           `json:"rev,omitempty"`
	UpdatedAt  int64           `json:"updatedAt"`
	DeviceID   string          `json:"deviceId,omitempty"`
	Deleted    bool            `json:"deleted,omitempty"`
	Payload    json.RawMessage `json:"payload,omitempty"`
}

type Blob struct {
	Sha256      string `json:"sha256"`
	Size        int64  `json:"size"`
	ContentType string `json:"contentType"`
	Filename    string `json:"filename"`
	CreatedAt   int64  `json:"createdAt"`
}

type Server struct {
	db        *sql.DB
	dataDir   string
	blobsDir  string
	uploads   *uploadStore
	events    *EventHub
	limiter   *rateLimiter
	startedAt time.Time

	ownerMu      sync.Mutex
	hostDeviceMu sync.Mutex

	nearbyMu        sync.Mutex
	nearbyAccountID string
	nearbyUntil     int64

	nowPlayingMu sync.Mutex
	nowPlaying   map[string]NowPlaying

	// last_seen_at is informational ("last seen" in device lists). Writing it
	// on every authenticated request meant a DB write every couple of seconds
	// per device (playback polls, sync polls). Throttle to once per 30s.
	touchMu sync.Mutex
	touched map[string]int64
}

var errConflict = errors.New("conflict")

func NewServer(dataDir string) (*Server, error) {
	dataDir, err := filepath.Abs(dataDir)
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Join(dataDir, "blobs"), 0o755); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Join(dataDir, "uploads"), 0o755); err != nil {
		return nil, err
	}
	dbPath := filepath.Join(dataDir, "hub.db")
	db, err := sql.Open("sqlite", "file:"+filepath.ToSlash(dbPath)+"?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=foreign_keys(1)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(4)
	db.SetMaxIdleConns(4)
	s := &Server{
		db:         db,
		dataDir:    dataDir,
		blobsDir:   filepath.Join(dataDir, "blobs"),
		uploads:    newUploadStore(filepath.Join(dataDir, "uploads")),
		events:     newEventHub(),
		limiter:    newRateLimiter(),
		startedAt:  time.Now(),
		nowPlaying: map[string]NowPlaying{},
		touched:    map[string]int64{},
	}
	if err := s.migrate(); err != nil {
		db.Close()
		return nil, err
	}
	return s, nil
}

func (s *Server) Close() error {
	return s.db.Close()
}

// CompactChangeLog keeps one current snapshot per synced document. Clients
// apply documents by key and persist the returned sequence cursor, so replaying
// every intermediate version only makes first sync slower and grows the DB.
// Device-local runtime settings are deliberately excluded from cross-device
// sync history.
func (s *Server) CompactChangeLog() (int64, error) {
	tx, err := s.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	result, err := tx.Exec(`DELETE FROM changes
		WHERE (collection = 'setting' AND doc_id IN (
			'lw_now_playing', 'ytm_last_sync_at', 'ytm_playlist_mappings',
			'ytm_library_playlist_cache', 'yt_liked_songs_journal_v1', 'lw_clarity_preset'
		)) OR seq NOT IN (
			SELECT MAX(seq) FROM changes
			WHERE NOT (collection = 'setting' AND doc_id IN (
				'lw_now_playing', 'ytm_last_sync_at', 'ytm_playlist_mappings',
				'ytm_library_playlist_cache', 'yt_liked_songs_journal_v1', 'lw_clarity_preset'
			))
			GROUP BY account_id, collection, doc_id
		)`)
	if err != nil {
		return 0, err
	}
	removed, _ := result.RowsAffected()
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return removed, nil
}

// Vacuum reclaims pages occupied by obsolete full-document sync snapshots.
// It is only called during startup when compaction actually removed rows.
func (s *Server) Vacuum() error {
	if _, err := s.db.Exec(`PRAGMA wal_checkpoint(TRUNCATE)`); err != nil {
		return err
	}
	_, err := s.db.Exec(`VACUUM`)
	return err
}

func (s *Server) DataDir() string { return s.dataDir }

var schemaStatements = []string{
	`CREATE TABLE IF NOT EXISTS accounts (
		id TEXT PRIMARY KEY,
		username TEXT NOT NULL UNIQUE COLLATE NOCASE,
		display_name TEXT NOT NULL,
		password_hash TEXT NOT NULL,
		created_at INTEGER NOT NULL
	)`,
	`CREATE TABLE IF NOT EXISTS devices (
		id TEXT PRIMARY KEY,
		account_id TEXT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
		name TEXT NOT NULL,
		platform TEXT NOT NULL,
		token_hash TEXT NOT NULL UNIQUE,
		created_at INTEGER NOT NULL,
		last_seen_at INTEGER NOT NULL
	)`,
	`CREATE INDEX IF NOT EXISTS idx_devices_account ON devices(account_id)`,
	`CREATE TABLE IF NOT EXISTS docs (
		account_id TEXT NOT NULL,
		collection TEXT NOT NULL,
		doc_id TEXT NOT NULL,
		rev INTEGER NOT NULL,
		updated_at INTEGER NOT NULL,
		device_id TEXT NOT NULL,
		deleted INTEGER NOT NULL DEFAULT 0,
		payload TEXT NOT NULL DEFAULT 'null',
		PRIMARY KEY (account_id, collection, doc_id)
	)`,
	`CREATE TABLE IF NOT EXISTS changes (
		seq INTEGER PRIMARY KEY AUTOINCREMENT,
		account_id TEXT NOT NULL,
		collection TEXT NOT NULL,
		doc_id TEXT NOT NULL,
		rev INTEGER NOT NULL,
		updated_at INTEGER NOT NULL,
		device_id TEXT NOT NULL,
		deleted INTEGER NOT NULL,
		payload TEXT NOT NULL
	)`,
	`CREATE INDEX IF NOT EXISTS idx_changes_account_seq ON changes(account_id, seq)`,
	`CREATE INDEX IF NOT EXISTS idx_changes_doc ON changes(account_id, collection, doc_id, seq)`,
	`CREATE TABLE IF NOT EXISTS blobs (
		account_id TEXT NOT NULL,
		sha256 TEXT NOT NULL,
		size INTEGER NOT NULL,
		content_type TEXT NOT NULL,
		filename TEXT NOT NULL,
		created_at INTEGER NOT NULL,
		PRIMARY KEY (account_id, sha256)
	)`,
	`CREATE TABLE IF NOT EXISTS pair_codes (
		code TEXT PRIMARY KEY,
		account_id TEXT NOT NULL,
		expires_at INTEGER NOT NULL,
		claimed INTEGER NOT NULL DEFAULT 0
	)`,
}

func (s *Server) migrate() error {
	for _, stmt := range schemaStatements {
		if _, err := s.db.Exec(stmt); err != nil {
			return fmt.Errorf("schema: %w", err)
		}
	}
	return nil
}

func randomToken(n int) (string, error) {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

func tokenHash(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func (s *Server) CreateAccount(username, displayName, passwordHash string) (Account, error) {
	id, err := randomToken(16)
	if err != nil {
		return Account{}, err
	}
	now := nowMs()
	_, err = s.db.Exec(
		`INSERT INTO accounts(id, username, display_name, password_hash, created_at) VALUES(?,?,?,?,?)`,
		id, username, displayName, passwordHash, now,
	)
	if err != nil {
		if strings.Contains(strings.ToLower(err.Error()), "unique") {
			return Account{}, errors.New("that username is already taken")
		}
		return Account{}, err
	}
	return Account{ID: id, Username: username, DisplayName: displayName, CreatedAt: now}, nil
}

func (s *Server) AccountByUsername(username string) (Account, string, error) {
	var a Account
	var hash string
	err := s.db.QueryRow(
		`SELECT id, username, display_name, created_at, password_hash FROM accounts WHERE username = ? COLLATE NOCASE`,
		username,
	).Scan(&a.ID, &a.Username, &a.DisplayName, &a.CreatedAt, &hash)
	return a, hash, err
}

func (s *Server) AccountByID(id string) (Account, error) {
	var a Account
	err := s.db.QueryRow(
		`SELECT id, username, display_name, created_at FROM accounts WHERE id = ?`, id,
	).Scan(&a.ID, &a.Username, &a.DisplayName, &a.CreatedAt)
	return a, err
}

func (s *Server) ownerFilePath() string {
	return filepath.Join(s.dataDir, "owner")
}

func (s *Server) readOwnerID() string {
	b, err := os.ReadFile(s.ownerFilePath())
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

func (s *Server) writeOwnerID(id string) {
	_ = os.WriteFile(s.ownerFilePath(), []byte(id+"\n"), 0o600)
}

// EnsureOwnerAccount returns the account that owns this Hub. A fresh Hub gets
// one automatically with a random password (never shown): the PC receives its
// session through the loopback host endpoint, and every other device pairs with
// a code. That makes pairing the only setup step.
func (s *Server) EnsureOwnerAccount() (Account, error) {
	s.ownerMu.Lock()
	defer s.ownerMu.Unlock()

	if id := s.readOwnerID(); id != "" {
		if account, err := s.AccountByID(id); err == nil {
			return account, nil
		}
	}

	// Migrate hubs that already have an account but no owner marker.
	var id string
	err := s.db.QueryRow(`SELECT id FROM accounts ORDER BY created_at LIMIT 1`).Scan(&id)
	if err == nil && id != "" {
		s.writeOwnerID(id)
		return s.AccountByID(id)
	}
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return Account{}, err
	}

	password, err := randomToken(24)
	if err != nil {
		return Account{}, err
	}
	hash, err := hashPassword(password)
	if err != nil {
		return Account{}, err
	}
	username := "onyx"
	for i := 2; i <= 21; i++ {
		account, err := s.CreateAccount(username, "Onyx", hash)
		if err == nil {
			s.writeOwnerID(account.ID)
			return account, nil
		}
		if !strings.Contains(strings.ToLower(err.Error()), "already taken") {
			return Account{}, err
		}
		username = fmt.Sprintf("onyx-%d", i)
	}
	return Account{}, errors.New("could not allocate the Hub owner account")
}

func (s *Server) hostDeviceFilePath() string {
	return filepath.Join(s.dataDir, "host-device")
}

// EnsureHostDevice keeps one stable device identity for the PC that runs the
// Hub. Reissuing a fresh token must not change the device ID: sync records the
// writer's device ID, and a new ID makes the PC treat its own earlier writes as
// remote changes and echo them back.
func (s *Server) EnsureHostDevice(accountID, name, platform string) (Device, string, error) {
	s.hostDeviceMu.Lock()
	defer s.hostDeviceMu.Unlock()

	now := nowMs()
	var device Device
	if raw, err := os.ReadFile(s.hostDeviceFilePath()); err == nil {
		id := strings.TrimSpace(string(raw))
		if id != "" {
			err := s.db.QueryRow(
				`SELECT id, name, platform, created_at, last_seen_at FROM devices WHERE id = ? AND account_id = ?`,
				id, accountID,
			).Scan(&device.ID, &device.Name, &device.Platform, &device.CreatedAt, &device.LastSeenAt)
			if err == nil {
				token, err := randomToken(32)
				if err != nil {
					return Device{}, "", err
				}
				if _, err := s.db.Exec(
					`UPDATE devices SET token_hash = ?, last_seen_at = ? WHERE id = ?`,
					tokenHash(token), now, device.ID,
				); err != nil {
					return Device{}, "", err
				}
				device.LastSeenAt = now
				return device, token, nil
			}
			if !errors.Is(err, sql.ErrNoRows) {
				return Device{}, "", err
			}
		}
	}

	// Adopt the oldest existing host device and remove duplicates created by
	// older Hub builds that inserted a new row on every host-session call.
	err := s.db.QueryRow(
		`SELECT id, name, platform, created_at, last_seen_at FROM devices
		 WHERE account_id = ? AND name = ? AND platform = ?
		 ORDER BY created_at LIMIT 1`,
		accountID, name, platform,
	).Scan(&device.ID, &device.Name, &device.Platform, &device.CreatedAt, &device.LastSeenAt)
	if err == nil {
		_, _ = s.db.Exec(
			`DELETE FROM devices WHERE account_id = ? AND name = ? AND platform = ? AND id <> ?`,
			accountID, name, platform, device.ID,
		)
		token, err := randomToken(32)
		if err != nil {
			return Device{}, "", err
		}
		if _, err := s.db.Exec(
			`UPDATE devices SET token_hash = ?, last_seen_at = ? WHERE id = ?`,
			tokenHash(token), now, device.ID,
		); err != nil {
			return Device{}, "", err
		}
		_ = os.WriteFile(s.hostDeviceFilePath(), []byte(device.ID+"\n"), 0o600)
		device.LastSeenAt = now
		return device, token, nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return Device{}, "", err
	}

	created, token, err := s.CreateDevice(accountID, name, platform)
	if err != nil {
		return Device{}, "", err
	}
	_ = os.WriteFile(s.hostDeviceFilePath(), []byte(created.ID+"\n"), 0o600)
	return created, token, nil
}

func (s *Server) OwnerAccountID() string {
	account, err := s.EnsureOwnerAccount()
	if err != nil {
		return ""
	}
	return account.ID
}

func (s *Server) CreateDevice(accountID, name, platform string) (Device, string, error) {
	token, err := randomToken(32)
	if err != nil {
		return Device{}, "", err
	}
	id, err := randomToken(16)
	if err != nil {
		return Device{}, "", err
	}
	now := nowMs()
	_, err = s.db.Exec(
		`INSERT INTO devices(id, account_id, name, platform, token_hash, created_at, last_seen_at) VALUES(?,?,?,?,?,?,?)`,
		id, accountID, name, platform, tokenHash(token), now, now,
	)
	if err != nil {
		return Device{}, "", err
	}
	return Device{ID: id, Name: name, Platform: platform, CreatedAt: now, LastSeenAt: now}, token, nil
}

func (s *Server) DeviceByToken(token string) (Account, Device, error) {
	var a Account
	var d Device
	err := s.db.QueryRow(
		`SELECT a.id, a.username, a.display_name, a.created_at,
		        d.id, d.name, d.platform, d.created_at, d.last_seen_at
		 FROM devices d JOIN accounts a ON a.id = d.account_id
		 WHERE d.token_hash = ?`,
		tokenHash(token),
	).Scan(&a.ID, &a.Username, &a.DisplayName, &a.CreatedAt,
		&d.ID, &d.Name, &d.Platform, &d.CreatedAt, &d.LastSeenAt)
	return a, d, err
}

func (s *Server) TouchDevice(deviceID string) {
	now := nowMs()
	s.touchMu.Lock()
	if last, ok := s.touched[deviceID]; ok && now-last < 30_000 {
		s.touchMu.Unlock()
		return
	}
	if len(s.touched) > 4096 {
		s.touched = map[string]int64{}
	}
	s.touched[deviceID] = now
	s.touchMu.Unlock()
	_, _ = s.db.Exec(`UPDATE devices SET last_seen_at = ? WHERE id = ?`, now, deviceID)
}

func (s *Server) ListDevices(accountID string) ([]Device, error) {
	rows, err := s.db.Query(
		`SELECT id, name, platform, created_at, last_seen_at FROM devices WHERE account_id = ? ORDER BY created_at`,
		accountID,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Device{}
	for rows.Next() {
		var d Device
		if err := rows.Scan(&d.ID, &d.Name, &d.Platform, &d.CreatedAt, &d.LastSeenAt); err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, rows.Err()
}

func (s *Server) DeleteDevice(accountID, deviceID string) error {
	res, err := s.db.Exec(`DELETE FROM devices WHERE id = ? AND account_id = ?`, deviceID, accountID)
	if err != nil {
		return err
	}
	n, _ := res.RowsAffected()
	if n == 0 {
		return sql.ErrNoRows
	}
	return nil
}

// PushDocs applies a batch of documents. Conflicts return the server copy so the
// client can merge and try again on the next pass.
// PushDocs applies a batch of synced documents. changed is the number of
// documents whose stored payload/revision actually moved; unchanged (sameBody)
// pushes, device-local acknowledgements, conflicts and validation errors do not
// count. Callers must only wake other devices when changed > 0, otherwise a
// no-op push triggers an SSE event -> client pull -> client re-push loop.
func (s *Server) PushDocs(accountID, deviceID string, docs []Doc) (results []map[string]any, cursor int64, changed int, err error) {
	tx, err := s.db.Begin()
	if err != nil {
		return nil, 0, 0, err
	}
	defer tx.Rollback()

	results = make([]map[string]any, 0, len(docs))
	for _, doc := range docs {
		if err := validateDoc(doc); err != nil {
			results = append(results, map[string]any{
				"collection": doc.Collection, "id": doc.ID,
				"status": "error", "error": err.Error(),
			})
			continue
		}
		if doc.Collection == "setting" && deviceLocalSetting(doc.ID) {
			// Per-device runtime state. Syncing these turns every position
			// update or YouTube-sync timestamp into a change row and makes
			// phones download huge duplicate change pages. Acknowledge them
			// so clients mark them clean, but keep them local.
			results = append(results, map[string]any{
				"collection": doc.Collection, "id": doc.ID,
				"status": "applied", "rev": 0, "updatedAt": doc.UpdatedAt,
				"deleted": doc.Deleted,
			})
			continue
		}
		payload := string(doc.Payload)
		if len(payload) == 0 || payload == "null" {
			payload = "null"
		}
		payload, err = canonicalSyncPayload(doc.Collection, payload)
		if err != nil {
			results = append(results, map[string]any{
				"collection": doc.Collection, "id": doc.ID,
				"status": "error", "error": "payload could not be normalized",
			})
			continue
		}
		var existingRev, existingUpdated int64
		var existingPayload string
		var existingDeleted int
		err := tx.QueryRow(
			`SELECT rev, updated_at, deleted, payload FROM docs WHERE account_id=? AND collection=? AND doc_id=?`,
			accountID, doc.Collection, doc.ID,
		).Scan(&existingRev, &existingUpdated, &existingDeleted, &existingPayload)
		exists := err == nil
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return nil, 0, 0, err
		}

		if exists {
			// Rows written by this version are already canonical, so the common
			// case is a plain string compare that avoids re-parsing a 1 MB
			// playlist on every push. Fall back to normalization for rows
			// created by older hubs.
			samePayload := existingPayload == payload
			if !samePayload {
				existingCanonical, canonicalErr := canonicalSyncPayload(doc.Collection, existingPayload)
				samePayload = canonicalErr == nil && existingCanonical == payload
			}
			sameBody := samePayload && (existingDeleted != 0) == doc.Deleted
			if sameBody {
				updatedAt := existingUpdated
				if doc.UpdatedAt > updatedAt {
					updatedAt = doc.UpdatedAt
					if _, err := tx.Exec(
						`UPDATE docs SET updated_at=?, device_id=? WHERE account_id=? AND collection=? AND doc_id=?`,
						updatedAt, deviceID, accountID, doc.Collection, doc.ID,
					); err != nil {
						return nil, 0, 0, err
					}
				}
				results = append(results, map[string]any{
					"collection": doc.Collection, "id": doc.ID,
					"status": "applied", "rev": existingRev, "updatedAt": updatedAt,
					"deleted": existingDeleted != 0,
				})
				continue
			}
			if doc.UpdatedAt < existingUpdated {
				results = append(results, map[string]any{
					"collection": doc.Collection, "id": doc.ID,
					"status": "conflict", "rev": existingRev, "updatedAt": existingUpdated,
					"deleted": existingDeleted != 0, "payload": json.RawMessage(existingPayload),
				})
				continue
			}
		}

		updatedAt := doc.UpdatedAt
		if exists && updatedAt < existingUpdated {
			updatedAt = existingUpdated
		}
		newRev := existingRev + 1
		deletedInt := 0
		if doc.Deleted {
			deletedInt = 1
		}
		if exists {
			_, err = tx.Exec(
				`UPDATE docs SET rev=?, updated_at=?, device_id=?, deleted=?, payload=? WHERE account_id=? AND collection=? AND doc_id=?`,
				newRev, updatedAt, deviceID, deletedInt, payload, accountID, doc.Collection, doc.ID,
			)
		} else {
			_, err = tx.Exec(
				`INSERT INTO docs(account_id, collection, doc_id, rev, updated_at, device_id, deleted, payload) VALUES(?,?,?,?,?,?,?,?)`,
				accountID, doc.Collection, doc.ID, newRev, updatedAt, deviceID, deletedInt, payload,
			)
		}
		if err != nil {
			return nil, 0, 0, err
		}
		// Keep only the newest change row for this document. Deleting by key
		// uses idx_changes_doc, unlike the old full-table GROUP BY scan that ran
		// on every push and got slower as the log grew.
		if _, err := tx.Exec(
			`DELETE FROM changes WHERE account_id=? AND collection=? AND doc_id=?`,
			accountID, doc.Collection, doc.ID,
		); err != nil {
			return nil, 0, 0, err
		}
		res, err := tx.Exec(
			`INSERT INTO changes(account_id, collection, doc_id, rev, updated_at, device_id, deleted, payload) VALUES(?,?,?,?,?,?,?,?)`,
			accountID, doc.Collection, doc.ID, newRev, updatedAt, deviceID, deletedInt, payload,
		)
		if err != nil {
			return nil, 0, 0, err
		}
		changed++
		seq, _ := res.LastInsertId()
		if seq > cursor {
			cursor = seq
		}
		results = append(results, map[string]any{
			"collection": doc.Collection, "id": doc.ID,
			"status": "applied", "rev": newRev, "updatedAt": updatedAt, "deleted": doc.Deleted,
		})
	}
	if err := tx.Commit(); err != nil {
		return nil, 0, 0, err
	}
	if cursor == 0 {
		cursor, _ = s.LatestSeq(accountID)
	}
	return results, cursor, changed, nil
}

// canonicalSyncPayload removes object-key ordering from sync comparisons and
// canonicalizes the JSON text nested inside playlist.tracksJson. Both phone and
// desktop can then send the same logical playlist without alternately writing
// 1 MB snapshots just because their serializers order keys differently.
func canonicalSyncPayload(collection, payload string) (string, error) {
	raw := json.RawMessage(payload)
	if collection == "playlist" {
		var object map[string]json.RawMessage
		if err := json.Unmarshal(raw, &object); err != nil {
			return "", err
		}
		if tracksRaw, ok := object["tracksJson"]; ok {
			var tracks string
			if json.Unmarshal(tracksRaw, &tracks) == nil {
				if normalized, err := canonicalJSONObject(tracks); err == nil {
					object["tracksJson"], _ = json.Marshal(normalized)
				}
			}
		}
		var err error
		raw, err = json.Marshal(object)
		if err != nil {
			return "", err
		}
	}
	return canonicalJSONObject(string(raw))
}

func canonicalJSONObject(source string) (string, error) {
	decoder := json.NewDecoder(strings.NewReader(source))
	decoder.UseNumber()
	var value any
	if err := decoder.Decode(&value); err != nil {
		return "", err
	}
	var trailing any
	if err := decoder.Decode(&trailing); err != io.EOF {
		if err == nil {
			return "", errors.New("multiple JSON values")
		}
		return "", err
	}
	encoded, err := json.Marshal(value)
	if err != nil {
		return "", err
	}
	return string(encoded), nil
}

func validateDoc(doc Doc) error {
	if strings.TrimSpace(doc.Collection) == "" || len(doc.Collection) > 64 {
		return errors.New("invalid collection")
	}
	if strings.TrimSpace(doc.ID) == "" || len(doc.ID) > 256 {
		return errors.New("invalid document id")
	}
	if doc.UpdatedAt <= 0 {
		return errors.New("missing updatedAt")
	}
	if len(doc.Payload) > 4<<20 {
		return errors.New("document payload exceeds 4 MB")
	}
	if len(doc.Payload) > 0 && !json.Valid(doc.Payload) {
		return errors.New("payload is not valid JSON")
	}
	return nil
}

func (s *Server) ChangesSince(accountID string, since int64, limit int) ([]Doc, int64, bool, error) {
	if limit <= 0 || limit > 2000 {
		limit = 1000
	}
	rows, err := s.db.Query(
		`SELECT seq, collection, doc_id, rev, updated_at, device_id, deleted, payload
		 FROM changes WHERE account_id = ? AND seq > ? ORDER BY seq ASC LIMIT ?`,
		accountID, since, limit+1,
	)
	if err != nil {
		return nil, since, false, err
	}
	defer rows.Close()
	out := []Doc{}
	cursor := since
	hasMore := false
	for rows.Next() {
		if len(out) == limit {
			hasMore = true
			break
		}
		var seq int64
		var d Doc
		var deleted int
		var payload string
		if err := rows.Scan(&seq, &d.Collection, &d.ID, &d.Rev, &d.UpdatedAt, &d.DeviceID, &deleted, &payload); err != nil {
			return nil, since, false, err
		}
		d.Deleted = deleted != 0
		if payload != "null" {
			d.Payload = json.RawMessage(payload)
		}
		cursor = seq
		out = append(out, d)
	}
	return out, cursor, hasMore, rows.Err()
}

func (s *Server) LatestSeq(accountID string) (int64, error) {
	var seq int64
	err := s.db.QueryRow(`SELECT COALESCE(MAX(seq),0) FROM changes WHERE account_id = ?`, accountID).Scan(&seq)
	return seq, err
}

func (s *Server) CreatePairCode(accountID string, ttl time.Duration) (string, int64, error) {
	expires := time.Now().Add(ttl).UnixMilli()
	_, _ = s.db.Exec(`DELETE FROM pair_codes WHERE expires_at < ?`, nowMs())
	for i := 0; i < 20; i++ {
		code, err := randomDigits(8)
		if err != nil {
			return "", 0, err
		}
		_, err = s.db.Exec(`INSERT INTO pair_codes(code, account_id, expires_at) VALUES(?,?,?)`, code, accountID, expires)
		if err == nil {
			// Publish in the background: a slow rendezvous service must never
			// delay the code appearing on the PC.
			go s.publishPairCode(code)
			return code, expires, nil
		}
	}
	return "", 0, errors.New("could not allocate pairing code")
}

func randomDigits(n int) (string, error) {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	out := make([]byte, n)
	for i := range b {
		out[i] = '0' + (b[i] % 10)
	}
	return string(out), nil
}

func (s *Server) ClaimPairCode(code string) (string, error) {
	code = strings.TrimSpace(code)
	if len(code) != 8 {
		return "", errors.New("pairing code must be 8 digits")
	}
	now := nowMs()
	var accountID string
	var expires int64
	var claimed int
	err := s.db.QueryRow(`SELECT account_id, expires_at, claimed FROM pair_codes WHERE code = ?`, code).
		Scan(&accountID, &expires, &claimed)
	if err != nil {
		return "", errors.New("pairing code not found")
	}
	if claimed != 0 || expires < now {
		return "", errors.New("pairing code has expired")
	}
	res, err := s.db.Exec(`UPDATE pair_codes SET claimed = 1 WHERE code = ? AND claimed = 0`, code)
	if err != nil {
		return "", err
	}
	n, _ := res.RowsAffected()
	if n == 0 {
		return "", errors.New("pairing code was already used")
	}
	return accountID, nil
}

func (s *Server) BlobExists(accountID, sha string) (Blob, bool) {
	var b Blob
	err := s.db.QueryRow(
		`SELECT sha256, size, content_type, filename, created_at FROM blobs WHERE account_id=? AND sha256=?`,
		accountID, sha,
	).Scan(&b.Sha256, &b.Size, &b.ContentType, &b.Filename, &b.CreatedAt)
	return b, err == nil
}

func (s *Server) InsertBlob(accountID string, b Blob, path string) error {
	_, err := s.db.Exec(
		`INSERT OR IGNORE INTO blobs(account_id, sha256, size, content_type, filename, created_at) VALUES(?,?,?,?,?,?)`,
		accountID, b.Sha256, b.Size, b.ContentType, b.Filename, b.CreatedAt,
	)
	if err != nil {
		return err
	}
	_ = path
	return nil
}

func (s *Server) ListBlobs(accountID string) ([]Blob, error) {
	rows, err := s.db.Query(
		`SELECT sha256, size, content_type, filename, created_at FROM blobs WHERE account_id=? ORDER BY created_at`,
		accountID,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Blob{}
	for rows.Next() {
		var b Blob
		if err := rows.Scan(&b.Sha256, &b.Size, &b.ContentType, &b.Filename, &b.CreatedAt); err != nil {
			return nil, err
		}
		out = append(out, b)
	}
	return out, rows.Err()
}

func (s *Server) blobPath(sha string) string {
	if len(sha) < 2 {
		return filepath.Join(s.blobsDir, sha)
	}
	return filepath.Join(s.blobsDir, sha[:2], sha)
}

// EnableNearby marks an account as the one a phone on the same Wi-Fi may pair
// with using the no-code Quick Pair flow. The window is short and only exposed
// on the local network.
func (s *Server) EnableNearby(accountID string, ttl time.Duration) int64 {
	expires := time.Now().Add(ttl).UnixMilli()
	s.nearbyMu.Lock()
	s.nearbyAccountID = accountID
	s.nearbyUntil = expires
	s.nearbyMu.Unlock()
	return expires
}

// NearbyAccount returns the account currently allowed for Quick Pair. If the
// desktop app has not recently marked one, a Hub with exactly one account uses
// that account so a fresh install can pair without opening the PC UI.
func (s *Server) NearbyAccount() string {
	s.nearbyMu.Lock()
	accountID := s.nearbyAccountID
	until := s.nearbyUntil
	s.nearbyMu.Unlock()
	if accountID != "" && until >= nowMs() {
		return accountID
	}
	// A fresh Hub must still be pairable. The owner account is provisioned
	// automatically instead of asking the user to create an account first.
	return s.OwnerAccountID()
}

func (s *Server) Stats() (accounts, devices, docs, changes, blobs int64) {
	_ = s.db.QueryRow(`SELECT COUNT(*) FROM accounts`).Scan(&accounts)
	_ = s.db.QueryRow(`SELECT COUNT(*) FROM devices`).Scan(&devices)
	_ = s.db.QueryRow(`SELECT COUNT(*) FROM docs`).Scan(&docs)
	_ = s.db.QueryRow(`SELECT COUNT(*) FROM changes`).Scan(&changes)
	_ = s.db.QueryRow(`SELECT COUNT(*) FROM blobs`).Scan(&blobs)
	return
}
