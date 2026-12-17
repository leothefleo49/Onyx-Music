package main

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"time"
)

// NowPlaying is the small, high-frequency playback beacon. It deliberately
// stays in memory: it is live presence, not user data, and should not create
// sync-document churn every second.
type NowPlaying struct {
	AccountID  string `json:"-"`
	DeviceID   string `json:"deviceId"`
	DeviceName string `json:"deviceName"`
	HasTrack   bool   `json:"hasTrack"`
	Title      string `json:"title"`
	Artist     string `json:"artist"`
	Album      string `json:"album"`
	VideoID    string `json:"videoId"`
	ArtworkURL string `json:"artworkUrl"`
	DurationMs int64  `json:"durationMs"`
	PositionMs int64  `json:"positionMs"`
	IsPlaying  bool   `json:"isPlaying"`
	UpdatedAt  int64  `json:"updatedAt"`
	ReceivedAt int64  `json:"receivedAt"`
	Stale      bool   `json:"stale,omitempty"`
}

func deviceLocalSetting(id string) bool {
	// Older Flutter desktop builds mirror every preference under "flutter.".
	id = strings.TrimPrefix(id, "flutter.")
	if strings.HasPrefix(id, "lw_lyrics_offset_") {
		return true
	}
	switch id {
	case "lw_now_playing",
		"ytm_last_sync_at",
		"ytm_playlist_mappings",
		"ytm_library_playlist_cache",
		"yt_liked_songs_journal_v1",
		"lw_clarity_preset",
		"lw_playback_mode",
		"lw_mini_pos_x",
		"lw_mini_pos_y",
		"lw_ignored_update_version":
		return true
	default:
		return false
	}
}

func (s *Server) handleNowPlayingPost(w http.ResponseWriter, r *http.Request, ctx authContext) {
	var req NowPlaying
	if err := json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid playback beacon")
		return
	}
	now := time.Now().UnixMilli()
	req.AccountID = ctx.Account.ID
	req.DeviceID = ctx.Device.ID
	if req.DeviceName == "" {
		req.DeviceName = ctx.Device.Name
	}
	req.ReceivedAt = now
	if req.UpdatedAt == 0 {
		req.UpdatedAt = now
	}
	if req.DurationMs > 0 {
		if req.PositionMs < 0 {
			req.PositionMs = 0
		}
		if req.PositionMs > req.DurationMs {
			req.PositionMs = req.DurationMs
		}
	}

	s.nowPlayingMu.Lock()
	// UDP-like beacons can arrive out of order (retry of an older request after
	// a newer one, or during a URL failover). Never let an older snapshot
	// rewind the live playback state other devices see.
	if prev, ok := s.nowPlaying[ctx.Device.ID]; ok &&
		req.UpdatedAt+1000 < prev.UpdatedAt && prev.UpdatedAt-req.UpdatedAt < 60_000 {
		s.nowPlayingMu.Unlock()
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "stale": true})
		return
	}
	s.nowPlaying[ctx.Device.ID] = req
	cutoff := now - 15*60*1000
	for id, state := range s.nowPlaying {
		if state.ReceivedAt < cutoff {
			delete(s.nowPlaying, id)
		}
	}
	s.nowPlayingMu.Unlock()

	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleNowPlayingGet(w http.ResponseWriter, r *http.Request, ctx authContext) {
	s.nowPlayingMu.Lock()
	var latest NowPlaying
	found := false
	for id, state := range s.nowPlaying {
		if state.AccountID != ctx.Account.ID || id == ctx.Device.ID {
			continue
		}
		if !found || state.ReceivedAt > latest.ReceivedAt {
			latest = state
			found = true
		}
	}
	s.nowPlayingMu.Unlock()

	if !found {
		writeJSON(w, http.StatusOK, map[string]any{"hasTrack": false})
		return
	}
	// A playing device beacons every few seconds. If the newest beacon claims
	// playback but has not been refreshed for 45s, the sender stopped (killed,
	// lost network, paused without sending); report it as paused instead of
	// letting other devices extrapolate a phantom playing position forever.
	if latest.IsPlaying && time.Now().UnixMilli()-latest.ReceivedAt > 45_000 {
		latest.IsPlaying = false
		latest.Stale = true
	}
	writeJSON(w, http.StatusOK, latest)
}
