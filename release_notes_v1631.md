## Onyx Music 1.6.31 - stops all-liked-songs repagination on foreground resume + 1.6.30 fixes

### Why a 1.6.30 foreground launch still fired dozens of Spotify requests
- A live launch log showed **46 `fetchLibraryTracks` GETs in 23 seconds**: `SpotifyLikedSongsSync` compared the API's `totalCount` directly with `cachedEntries.size`. Whenever the parser skipped an unavailable/local item, the two numbers differed permanently, so **every foreground resume re-paginated all ~76 pages of Liked Songs** (and kept going after the app was backgrounded because `fetchLibraryTracks` is exempt from the metadata gate).
- Fixed:
  - `SpotifyLikedFetchResult` now carries the real API `totalCount`; the sync persists it in `liked_total_count` and compares the head snapshot against that stored total, not the parsed row count.
  - Legacy caches without a stored total do not trigger a full refresh when the newest liked track ID still matches; a changed newest track ID or stored total still refreshes.
  - Non-forced full likes refreshes are throttled to at most once per **10 minutes**; `force` and an empty cache still refresh immediately.
  - The pagination loop now stops immediately when Onyx leaves the interactive foreground, skips the Web API fallback for that abort, leaves the existing cache untouched, and does not start the playlist sync. The next foreground resume retries cleanly without a 10-minute partial backoff.
  - Last-sync timestamp only advances when the sync finishes in the foreground.

### Spotify link import order & Playlist page cleanup (from 1.6.30)
- **Original Spotify order fixed**: the embed fallback walker traversed JSON arrays backwards (LIFO pop), reversing `trackList` on imported/previewed playlists. It now visits the JSON tree in document order; regression test verifies First -> Second -> Third.
- **Removed the duplicate top-right link icon** from the Library/Playlists header. The single "Import a Spotify playlist by link" card remains as the one link-paste entry.

### Tesla / Grok / Bluetooth controls (from 1.6.30)
- External Pause commands during an in-flight resolve are deferred briefly (350 ms) so fast Play/Pause/Play bursts from Grok/Tesla no longer cancel and restart the track resolve; a lone Pause still pauses.
- Direction-aware 350 ms skip dedupe (Next -> Previous is always allowed); all external commands are logged (`external_pause`, `external_skip`, `external_seek`, `voice_search`, etc.).
- Restored-queue cold plays register `resolvingMediaIds`, so duplicate external Play presses do not restart the resolve.
- Resume grace is re-armed when a slow resolve actually starts playback, matches using `mediaIdKey()` for local/remote tracks, and uses proportional tolerance for short remaining tails - fixing "pressed Play in Tesla after reconnect and it skipped".
- Grok/Assistant voice play/restart: strips leading "play ", recognizes restart/replay phrases and current-queue title matches instantly, and cancels older voice-search jobs so a slow earlier lookup cannot hijack playback after a newer command.

### Background logs / battery (from 1.6.30)
- Spotify recently-played auto-sync only runs in the interactive foreground; repeated 429s escalate backoff (5m -> 10m -> ... -> 6h, reset on success) instead of logging a 429 every 15 minutes in the background.
- Hub sync loops back off in background: pull/push 60 s -> 5 min, downloads 20 s -> 2 min, audio upload 45 s -> 3 min, SSE reconnect 3 s -> 60 s.

### Infinite failed-track resolve loop stopped (found in the 09:55 diagnostics bundle)
- The device flight log for `HONEY PIE FUNK` (videoId `NxUf5zU0tME`) showed **117 `loader-resolve` attempts over 11 minutes** after playback auto-advanced to an unmatchable placeholder: every ~7 s the app timed out / got "No reliable YouTube Music match found", re-ran multiple YouTube/InnerTube calls, and Media3 retried forever without a terminal error classification (the thrown IOException discarded the original cause).
- Fixed:
  - The loader now preserves the original cause when throwing, so "No reliable YouTube Music match found"/"No playable match found" is recognized as a terminal unplayable verdict.
  - Added a per-placeholder circuit breaker: one terminal failure (or two transient timeouts) marks that placeholder unavailable for 5 minutes, records a single `placeholder_unplayable` flight event, and immediately routes the current item through the normal unavailable/skip path instead of re-resolving. Subsequent loader opens during the cooldown fail instantly without network calls; success clears the breaker. Duplicate `loader-resolve` flight logs are also capped.
  - `onPlayerError` no longer burns extra retry rounds on a track already proven unplayable before any audible playback; it advances/holds immediately.
- In the same usage log, Tesla reconnect (09:32:35 disconnect, 09:32:52 reconnect) produced fast `external_play` events and the 1.6.30 Home feed loaded in ~10 s (down from 23.6 s in 1.6.27); 1.6.31 adds the deferred-pause/grace hardening above.

### Packaging
- Single release from **leothefleo49/Onyx-Music**: Android APKs/AAB, Desktop 1.6.31 setup EXE/MSI/portable ZIP, Hub 0.2.8 EXE, `latest.json`, `SHA256SUMS-1.6.31.txt`, and source ZIP. Same release keystore.

Version **1.6.31** (Android versionCode 80).