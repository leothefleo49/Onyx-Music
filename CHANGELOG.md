# Changelog

## [1.6.44] - 2026-12-25

### From the 23-25 Dec phone logs (1.6.42 + 1.6.43 sessions, 6-hourly bundles)
* **Native crash recurred on 1.6.42** (23 Dec 09:31:53, system time): same `RenderThread` SIGSEGV in `libhwui.so` -> `GrVkPipelineState::setAndBindTextures` -> `/vendor/lib64/hw/vulkan.samsung.so` while music was playing (`GrOpFlushState::executeDrawsAndUploadsForMeshDrawOp`), even with Coil software bitmaps. 1.6.43 ran ~2 days without a crash; the driver (Samsung Xclipse Vulkan / CMA texture pressure) still fails under heavy GPU texture load.
* **Downloaded songs skipped as `ERROR_CODE_IO_FILE_NOT_FOUND(2005)`** on 24 Dec 07:01-07:46 in "Vibey Yet Upbeat": 8 of its 15 tracks (`Homage`, `Too Sweet`, `I Want It (Lazywax Remix)`, `Heartbeat`, `no more regrets`, `Wait a Minute!`, `I Think I Left the Stove On`, `Time Slipping Away`) stored `/storage/emulated/0/Music/Onyx%20Music/track/...` (percent-encoded local path). The files exist with real spaces; `PlayableTrack.toGeneratedTrack()` had saved `file://` playback URLs (from a downloaded play) as `Uri.fromFile().path` instead of the YouTube URL, and `toPlayableTrack()` tried to open the literal `%20` path.
* **Spotify Web API 429 all day:** `api.spotify.com/v1/search` 62x 429, `/v1/me/playlists` 31x 429, `/v1/me/player` 20x 429 vs `api-partner.spotify.com/pathfinder` 3,232x 200. Adding songs to Spotify playlists fell back to the 429-limited catalog search and failed ("Couldn't match X on Spotify"); removing songs used the REST DELETE (429) only.
* **Lyrics blocked in the background:** "SpotifyLyrics: Failed to fetch Spotify color lyrics ... Onyx metadata paused while app is in background" - the traffic gate paused `api-partner.spotify.com`, `lrclib`, `musixmatch`, `genius`, `lyrics*` and `itunes.apple.com` (for Apple/LastWave lyrics) whenever the app wasn't visible, so lyrics for common songs often never loaded while playing on the lock screen / in the background / in the car.
* **ANDROID_VR**: the 1.6.43 400-cooldown works (400s dropped from 40/30 s to occasional clean-context retries); playback/preload 403 bursts on googlevideo remain covered by the seamless URL refresh.

### Downloaded / offline playback fixes
* `LocalAudioFormats.normalizeLocalAudioUrl()` decodes percent-encoded `file://` / bare local paths (spaces etc.); `importedPathOrNull()` uses it and `GeneratedTrack.toPlayableTrack()` now opens the decoded path. One-time `PlaylistRepository.repairEncodedLocalTrackUrlsOnce()` repairs old rows (`/Music/Onyx%20Music/...` -> real path) so "Vibey Yet Upbeat" and the 2-3 affected Liked Songs rows play their downloaded files again. Existing playlists with un-encoded local paths (Liked Songs) are fixed by the same decoder at playback time.
* `PlayableTrack.toGeneratedTrack()`: a song with a YouTube id always stores `https://music.youtube.com/watch?v=<id>` (never the download's file path), so newly added songs keep working even if the download is later deleted or moved. Only pure device-local files keep their storage path.
* `MusicPlayer.onPlayerError`: a missing/unreadable local file (`FILE_NOT_FOUND` / `NO_PERMISSION`) is no longer treated as a permanent "skip to next": the item is rebuilt without the local URL and streamed by video id or title/artist once; if that fails the normal skip path runs. No more 3-second skips through a downloaded playlist.
* `downloadedIdentities` ("all downloaded" highlight) now verifies each row's file is still present/readable (new DAO projection + `recordedReferencesAvailability`), so a playlist is never lit "downloaded" when the file vanished.

### Music & lyrics sources: real general preferences + lyrics that load in the background
* New **Settings -> Essentials -> Music & lyrics sources** sheet: music source priority (`Downloads -> Lossless -> YT Music`, `Lossless -> YT Music`, `Downloads -> YT Music`), "Prefer lossless / Hi-Res when available", "Also ask installed provider modules", the full lyrics provider list (Auto / Onyx / lrc.red / Apple Music / BetterLyrics / QQ Karaoke / Kugou / Syllable-Sync / Video-Match / Catalog / LRCLIB / LyricsPlus / Unison / YouTube Captions / YouTube Music / Megalobiz / Spotify / Genius), "Word-by-word lyrics when available" and a shortcut to per-playlist & per-song overrides.
* `TrafficPriorityInterceptor`: lyrics provider hosts are no longer treated as background-pausable "heavy metadata", and current-song lookups carry `X-Onyx-NowPlaying: 1` (Spotify Pathfinder lyric search via `SpotifyCanvas.searchTrack`, Apple/LastWave iTunes track matching) so they run while the screen is off / app is backgrounded.

### Add to playlists + Sync to Spotify
* Spotify track matching now falls back to the signed-in web player's Pathfinder search when the Web API search is 429-limited (`HttpSpotifyCatalogClient.pathfinderSearch`, `SpotifyPlaylistWriter.resolveSpotifyTrackUri` web-player fallback) - adding a YouTube song to a Spotify playlist resolves instead of failing with "Couldn't match".
* Removing from a Spotify playlist uses the web player's `removeFromPlaylist` mutation (playlist item `uid`s read via `fetchPlaylist`) before the REST fallback, so unticking works while REST is throttled. `addToPlaylist` supports batches of 20 URIs (`addTrackUrisViaPathfinder`).
* YouTube Music playlists no longer silently refuse songs without a YouTube id: a strict title/artist match is resolved once before adding (`PlayerViewModel.withResolvedYouTubeId`) and failures say why ("No YouTube match for X - can't add to YouTube Music playlists" / "read-only or unavailable").
* **New "Sync to Spotify":** Onyx playlist menu -> "Sync to Spotify..." (and Spotify card menu -> "Onyx <-> Spotify sync...") opens a dialog to pick one of your Spotify playlists; missing songs are matched and pushed immediately, the link is stored in `PlaylistSyncLinkStore`, and with "Auto-sync new songs" (default on, persisted in `spotifyPlaylistAutoSync`) edits to the Onyx playlist push new songs automatically (`SpotifyPlaylistMirror`, debounced, 45 s auto-sync gap, startup pass). Unlink stops syncing without touching either playlist. Spotify has no reachable playlist-creation API for this account (REST 429; web player creates via protobuf `playlist/v2`), so syncing targets an existing Spotify playlist.

### Crash mitigation follow-up (Samsung Vulkan HWUI)
* GPU `RenderEffect` / `Modifier.blur` passes are skipped on SDK 36+ (`ui/common/OnyxBlur.kt` `hwuiBlurSafe` / `safeBlur`): FullPlayer blurred backdrops (now CPU `BlurTransformation` on the small decoded cover), `BeatSyncFluidBackground` RenderEffect, and the dialog/background view blur in `EdgeToEdge`.
* Coil memory cache is tighter on SDK 36+ (8% vs 12%) and software bitmaps stay enabled.

### Library polish
* Local songs / Downloads hero cards only show in the All and Imported tabs (YT Music / Spotify / Generated / Pinned show their own lists only).

### Tests
* New `V1644RegressionTest` (8 tests: encoded path decode + repair, `file://` decoded playback, canonical YouTube URL when adding a downloaded song, local-file path kept, mirror link collapse + link map, sync disabled hides link, mirror plan unique/missing diff, Spotify-only badges).

## [1.6.43] - 2026-12-23

### From the 23 Dec phone logs (1.6.41 pre-update + 1.6.42 first session)
* **The "crashed for no reason" report is the 22 Dec 10:10:38 native crash** recorded in the 1.6.41 bundle (`RenderThread` SIGSEGV in `libhwui.so` -> `GrVkPipelineState::setAndBindTextures` -> `/vendor/lib64/hw/vulkan.samsung.so`, while music was playing). 1.6.42 (installed 06:47) already mitigates it with software bitmaps on Android 16+; the 1.6.42 session shows a clean start ("Previous session ended normally/at update"), no crash, no auto-bugs.
* **Why Spotify playlists kept not showing:** the 1.6.42 cold-start log shows three concurrent `fetchUserPlaylists` paginations at once (24 Pathfinder GET + 5 POST in 22 s; `Spotify playlists refreshed: library=161 home=60` only logged 22.6 s after launch) plus `api.spotify.com/v1/me/playlists [429]`. Each caller (live sync, Library `loadSpotifyPlaylists`, foreground resume) had its own fetch and its own 10/15 s timeout; all expired, `loadSpotifyPlaylists` returned `.orEmpty()`, and the UI was told there were zero Spotify playlists (only "Liked Songs") - "some it won't show".
* **Why refresh appeared to do nothing:** `refreshLibrary()` called `syncNow(force = true)`, which first re-paginated thousands of Liked Songs (~70 Pathfinder pages, 25 s budget) before touching playlists, under a 12 s outer timeout - the timeout cancelled the sync during likes, so playlists were never refreshed and the spinner just ran out the clock. The importer's OkHttp calls were blocking `execute()`, so coroutine timeouts could not interrupt them either.
* **`InnerTube 400` storm:** 40 x `InnerTube 400 for ANDROID_VR ... retrying with a clean context` in 30 s during `playlist.videoIdRepair` - ANDROID_VR `/player` rejects even a clean context on this Android 17 device, and every lookup burned two doomed requests.

### Spotify playlists actually load, and refresh finishes fast
* `SpotifyPlaylistImporter`: single-flight `fetchUserPlaylists` (mutex + 8 s forced-refresh reuse) so Library refresh, live sync and resume share one fetch; libraryV3 pagination and the Home feed run concurrently; partial pagination keeps the cached tail instead of dropping every playlist after the page that failed; missing-count hydration extracted into `hydrateMissingTrackCounts()` (12 playlists max, 2.5 s budget, single-flight, 30-min count cache) and no longer delays the list; Pathfinder GET, Home POST and Web API calls are cancellable (`awaitHttp`) so timeouts abort requests promptly.
* `SpotifyLikedSongsSync`: new `refreshPlaylists(force, hydrateCounts)` publishes the base list to `livePlaylists` as soon as it arrives, then republishes with hydrated counts; never publishes empty over a known list; `syncNow(force, forceLikes = false)` no longer re-paginates Liked Songs for a manual Library refresh (head check only; full pagination when count/newest like changed, or with `forceLikes`).
* `PlaylistViewModel.refreshLibrary()`: refreshes the YT Music library (8 s cap) and Spotify playlists (15 s cap) in parallel; Liked Songs sync runs in the background (45 s cap, never holds the spinner); `load()` repaints from Room/live flows. `loadSpotifyPlaylists()` coalesces jobs, has a 20 s budget, and keeps the last known Spotify cards if a fetch fails/times out instead of wiping them to "Liked Songs".

### Library: consistent shared-playlist cards and tabs
* New pure `mergeLibrarySources()` (`data/playlist/LibraryMerge.kt`) plus `savedCardMatchesFilter()` / `spotifyCardMatchesFilter()`.
* Every card now states the services it lives on: Onyx local lists show "Onyx" or "Onyx + YouTube Music" (mirrored via the YT sync mapping, linked, or folded with an account playlist), YouTube-only lists show "YouTube Music", and Spotify cards show "Spotify", "Spotify + Onyx" or "Spotify + Onyx + YouTube Music" when the imported Onyx copy is also mirrored to YouTube Music / explicitly linked.
* Filter chips follow service presence, not origin: **YT Music** lists YouTube-only lists, Onyx lists mirrored/linked to YouTube Music, and Spotify cards shared with YouTube Music; **Spotify** lists every live Spotify card (including shared "Spotify + Onyx..." ones) and Liked Songs; **Imported** also shows Spotify cards imported into Onyx; **Generated** includes Spotify Home / Made-For-You lists. `PlaylistViewModel` recomputes when the YT mirror mapping changes.

### Player / network noise from the same logs
* `InnerTubeMusicApi.post`: a client that rejects even the clean-context request with HTTP 400 is put on a 10-minute cooldown (`clientBlockedUntil`, cleared on network route change), so `fetchSongDetails` / player lookups skip ANDROID_VR instantly instead of burning 2 x 400 per call.
* `PlaylistRepository.repairMismatchedVideoIdsOnce`: stops the background repair pass after 3 consecutive unavailable metadata lookups instead of looping through the whole 40-check budget when the player isn't answering.

### Tests
* New `V1643RegressionTest` (8 tests: Onyx + YouTube Music shared badge/YTMUSIC filter, same-title account playlist folding, YT-only separation, three-service Spotify card, Spotify-only lists, explicit Spotify<->YT link, Spotify sync disabled, liked/local never collapsed). `SpotifyUserPlaylistsTest` passes with the single-flight importer.

## [1.6.42] - 2026-12-23

### Library: new Spotify playlists appear in order at the top
* Shared `libraryRecencyMs(recencyMap, createdAtMs, keys...)` in `PlaylistScreen.kt` gives Spotify cards the same date rule as Onyx/YT cards: latest play time, else the playlist's `createdAtMillis` (Spotify library `addedAt`). Previously Spotify items sorted only by play history, so a newly added but never-played Spotify playlist had recency 0 and sank below every dated Onyx/YT playlist — "my new Spotify stuff never shows up top".

### Manual refresh no longer hangs / storms
* `FeedViewModel.refresh()` coalesces: if a refresh is already in flight, it just shows the indicator and lets it finish instead of cancelling and re-firing the entire heavy feed batch (19:38 log: 226 YTM browse + 129 YTM search + 159 Spotify requests in 10 min, zero completed feed loads). A background cold-start load is still superseded by an explicit refresh.
* `FeedViewModel.fetchFeed` has a 25 s hard timeout (`FEED_FETCH_TIMEOUT_MS`) with a clear "Feed refresh timed out. Showing the latest loaded items." error, and `FeedRepository.loadFeed` first-batch awaits are bounded (`withTimeoutOrNull` 2–9 s) so no stuck request can hold the spinner open.
* `PlaylistViewModel.refreshLibrary()` is coalesced and runs YT Music refresh (`withTimeoutOrNull(8s)`) and Spotify sync (`withTimeoutOrNull(12s)`) in parallel, then repaints from Room/live flows; `loadSpotifyPlaylists` wraps its network calls in 10 s / 6 s timeouts and resets `isSpotifyLoading` in `finally`; `SpotifyLikedSongsSync.syncNow` caps the likes pagination at 25 s and playlist fetch at 15 s so one slow pagination cannot hold `syncMutex` or the pull-to-refresh spinner.
* `TrafficPriorityInterceptor` (NetworkModule) now waits for its 4-slot metadata lane with `tryAcquire(150ms)` loops that check `chain.call().isCanceled()` and release immediately on cancel, so cancelled/abandoned requests from an old refresh no longer squat the FIFO lane and starve the next refresh, Library sync or artwork.
* `ArtworkRepository` honours persisted negative results (`provider == "none"`, blank URL) for 3 days (`NEGATIVE_CACHE_TTL_MILLIS`) and persists new misses; stops the ~200-request artwork storm on every cold start (09:10 log: 199 YT searches + 106 iTunes/Deezer calls).

### Samsung Vulkan crash mitigation (playback stopped + app restarted mid-song)
* The 22 Dec bundle recorded a native crash at 10:10:38 while music was playing: `SIGSEGV` in RenderThread (`libhwui.so` → `GrVkPipelineState::setAndBindTextures` inside `FillRectOpImpl::onExecute` → `/vendor/lib64/hw/vulkan.samsung.so`). On Android 16+ (`SDK_INT >= 36`) Coil now uses software bitmaps (`allowHardware(false)` in `LastWaveApplication.newImageLoader()` and `StaticArtworkHero`), avoiding AHardwareBuffer texture binds on the buggy vendor Vulkan path.

### One GitHub repository, one GitHub Page
* `LAST_FM_AUTH_CALLBACK_URI` now points at `https://leothefleo49.github.io/Onyx-Music/auth-callback.html` (main repo Pages, `docs/auth-callback.html`); `docs/lastfm/` duplicate removed; `docs/index.html`, `README.md`, `docs/REPOS.md`, `desktop/README.md`, `hub/README.md` rewritten for a single repository (`leothefleo49/Onyx-Music`) and single GitHub Page. Archived/retired repos (`Onyx-Music-Callback`, `Onyx-Music-Desktop`, `Onyx-Hub`) are no longer referenced; the old callback Pages site is disabled.

### Tests
* `AppVisibility.setForegroundForTest()` test hook; `FeedViewModelChipsAndPaginationTest` fixed from 14/20 failing to 21/21 passing (incl. new `repeatedRefreshWhileARefreshIsInFlight_reusesTheRunningLoad`). New `V1642RegressionTest` (3 tests). Broader targeted run: 483 tests, only the pre-existing expected-third-party 429 detector test failing.

## [1.6.41] - 2026-12-22

### Queue protection: stop losing / ruining the queue
* **Floating now-playing button hold no longer destroys the queue** (`PlayerHost`, `DraggableNowPlayingButton`): the 10-second hold called `stopAndClear()`, wiping the queue, persisted session and notification. It now pauses and tucks the button away (`nowPlayingButtonTucked`); the queue, position, shuffle order and session are kept, and resuming playback / opening the player / changing track brings the button back.
* **Local hub hero Play button toggles instead of restarting** (`LocalMusicHub`): clicking the big button while the list was already playing rebuilt the queue from track 0 despite showing a Pause icon. It now pauses/resumes the active queue when `sourceLabel` matches; Shuffle still forces a fresh shuffled queue (`forceNewQueue = true`).
* **Feed / Spotify / YouTube playlist hero Play button toggles** (`FeedPlaylistDetailScreen`): pauses/resumes when the playlist is the active queue (icon swaps to Pause while playing) instead of rebuilding the queue from track 0.
* **Row taps in an already-playing playlist jump inside the live queue** (`MusicPlayer.jumpToTrackInActiveQueue`, `findQueueIndexForTrack` in `MusicPlayerQueue.kt`): applied to local playlists (`PlaylistDetailScreen`), feed playlists (`FeedPlaylistDetailViewModel.playTracks`) and the local-music hub (`LocalMusicHub`). No rebuild, no reshuffle, no lost manual edits or position. Matching prefers video id, then direct/local URL, then normalized full title+artist, then title + primary artist credit.
* **Track menu "Play" keeps the queue context** (`MusicPlayer.playOrJumpInQueue`, `TrackContextMenuSheet`): Quick Play / Play / Track details on a song already in the current queue jumps to its queue slot; only songs outside the queue start a fresh single-track radio session.
* **Stale vivo / OriginOS card queue ids are validated against the live queue** (`OriginOsMusicCard.resolveQueueMediaIndex`, `MusicPlaybackService.onPlayFromMediaId`): `queue:<index>:<identity>` ids relocate to the track's current slot or are ignored when the track was removed, so a stale card list can't play whatever song shifted into that slot. Plain Android Auto `queue:<index>` ids keep working while in range.

### One now-playing bar, never two "play bars" with different songs
* **Queue-switch undo pill redesigned as a notice chip** (`PlayerHost`, `QueueSwitchUndoSnapshot.displayLabel`): for unnamed queues (Home/radio/single-track play) it used to read "Back to <song title>" with a back-arrow icon and "Go back" button, sitting above the mini player / floating button and looking like a second play bar showing another song. `displayLabel` no longer falls back to the track title — generic labels (`Onyx`, `Home`, `Feed`, `Discover`, `Radio`, `Search`, `Downloads`, `Recent`, blank) become "previous queue"; the chip shows a History icon, "Queue switched · Undo restores your previous queue" (or "…goes back to <queue name>"), Undo and dismiss. It lifts clear of the mini player / floating button in button mode.
* **Mini player vs floating button are mutually exclusive by construction** (`PlayerHost.floatingNowPlayingMode`): one boolean chooses the chrome; the mini player condition is `!floatingNowPlayingMode`. Both wait for `PlayerViewModel.settingsReady` (first real DataStore snapshot) so button-now-playing users no longer see the classic mini-player bar flash on cold start / activity recreation. `LocalMiniPlayerScrollClearance` and `miniPlayerVisible` follow the same flag.
* Updated `OnyxGuideDialogs` help text for the new collapse/hold/undo behaviour.

### From the 22 Dec phone logs (1.6.40 diagnostics)
* **Auto-bug detector: cancelled resolves are not playback faults** (`AutoBugDetector.isBenignPlaybackCancellation`): the 21:55:02 bundle's only HIGH bug was `Stream … error=InterruptedException` on the abandoned resolve of a track skipped 0.7 s after an external Play. `InterruptedException` / `CancellationException` / `StaleResolveException` playback telemetry is now ignored as normal cancellation; real errors (HTTP, decode, timeouts) still report.
* **Zero-volume blocked Play now shows feedback** (`PlayerHost`): the log had 4–6 dead taps blocked by "Pause on zero volume" at volume 0 with no visible message. `zeroVolumePlaybackObserver.snackbarEvent` is now collected and shown as a toast.
* Confirmed in the log: the 1.6.40 batch of 11 downloads (including `Matthew 18:20`, `More Than Gold: THEME`, `HEAVEN ON THIS EARTH`, `Blossom`, `I Need Help`) completed, several as FLAC.

### Tests
* New `V1641RegressionTest` (8 tests): queue index matching (video id / primary artist / credits / local URL / wrong-artist rejection), undo label never a song title, vivo card stale queue-id resolution, benign playback-cancellation classification. `V1.6.38–1.6.40` suites, `com.lastwave.app.playback.*`, `QueueFeaturesTest` and `data.spotify.*` (377 tests) pass.

## [1.6.40] - 2026-12-21

### Downloads: fixed "No downloadable source found" for playable songs (from the 16:48 phone log)
* **Search-burst soft blocks**: Downloads used to run 4 heavy fallback-enabled catalog queries per song across 5 concurrent downloads (the phone logged 138 YouTube Music searches in 38 s, many returning HTTP 200 with empty results and triggering visitor-refresh storms). New `DownloadSearchCache` (`DownloadCandidateFinder.kt`) caches non-empty results for 10 minutes, coalesces identical in-flight searches, spaces network queries (~140 ms) and never caches empty soft-blocked responses. Catalog queries run lean (`allowFallbacks = false`); if every query returns zero raw results one 700 ms-backed-off retry runs the full fallback chain.
* **Primary artist first**: `buildDownloadSearchQueries` queries `"<base title> <primary artist>"` first, then the full credit list, then title variants. Queries with the whole comma-separated credit list ("Alex Jean, De La Cruz") pushed the wanted row out of the YouTube Music song shelf. `downloadPrimaryArtist` handles commas, `&`, `/`, `feat.`/`ft.`/`with`, `x`.
* **YouTube video fallback with primary artist**: when the YT Music songs shelf has no verified candidate, `findDownloadCandidatesResilient` searches regular YouTube videos (Topic/official uploads) with the same title/artist/runtime gate (`isPlausibleDownloadCandidate`). Live-verified #1 hits for previously failing tracks: `Matthew 18:20` (`kKiYNFdY7eA`), `More Than Gold: THEME` (`ZddtcYyXvJ0`), `HEAVEN ON THIS EARTH` (`vZ1u1HamLTc`), `I Need Help` (`5NA0CY03pAw`).
* `InnerTubeMusicApi.findDownloadCandidatesImpl` now delegates to `findDownloadCandidatesResilient` (also used by the manual audio-source picker).

### "If I can play it, I can download it": PlaybackSourceMemory
* New `PlaybackSourceMemory` records the stream MusicPlayer actually resolves for the current song (normalized title|artist key): YouTube video id, or direct provider URL/MIME/bitrate/headers (Audius, SoundCloud progressive/HLS, Jamendo, Internet Archive, lossless add-ons, manual URLs), lossless quality tier, HLS flag and expiry. Local files and segmented DASH/DRM manifests are excluded. Wired in `MusicPlayer.resolveTrackAudioStream`.
* `TrackDownloadManager.runFallbackStage` consults the memory before searching: a remembered direct/HLS/lossless URL becomes the download source on attempt 1 (HLS via `downloadHls`, FLAC detected for lossless output); a remembered YouTube id joins the trusted candidate set. Stale URLs only expire attempt 1 and the normal search runs on attempt 2.

### Spotify Connect mirror: auto-download + manual download
* `SpotifyMirrorSettings.autoDownloadMirroredTracks` (default **true**, persisted as `spotify_mirror_auto_download`). `SpotifySilentMirrorManager` observes `state` and queues `downloadTrack` whenever a new track starts `MIRRORING`; `SpotifyMirrorSettingsSheet` adds the "Auto-download muted tracks" switch and a "Download current track" button backed by `SpotifyMirrorViewModel.downloadCurrentTrack()`. Downloads are fetched from Onyx's own DRM-free sources — Spotify's encrypted stream is never captured.

### New sources + real lossless: Jamendo and Internet Archive
* **`JamendoApi`** (`OpenMusicSources.kt`): public Jamendo catalog, full-length MP3/OGG and real **FLAC** (`https://prod-1.storage.jamendo.com/?trackid=<id>&format=flac`, probed with a ranged request for `audio/flac` before use) when `audiodownload_allowed`; strict title/artist/runtime gate `isPlausibleJamendoTrack`.
* **`InternetArchiveApi`**: advancedsearch + metadata inspection; classifies files (`internetArchiveAudioKind`: FLAC, VBR/320/128 MP3, AAC, Ogg), parses durations (`parseArchiveLengthMs`), derives titles (`internetArchiveCandidateTitle`), gates matches (`isPlausibleArchiveFile`) and prefers FLAC when lossless quality is requested.
* Both are injected into `TrackDownloadManager` and `MusicPlayer`. Download fallback order is now lossless add-ons → YouTube Music → YouTube video search → Audius → SoundCloud → Jamendo → Internet Archive; error messages list all seven. Streaming fallback adds Jamendo and Internet Archive after SoundCloud.

### Persistent highlights for "all downloaded" and "shuffled"
* `DownloadedTrackDao.getAllIdentities()` projection (`DownloadedTrackIdentity`) + `TrackDownloadManager.downloadedIdentities` flow + pure helpers in `DownloadedState.kt` (`downloadedRowIdentities`, `isTrackDownloadedIn`, `areAllPlaylistTracksDownloaded`) replace the transient `downloadToggleOn` / `downloadTriggered` booleans in `PlaylistDetailScreen` and `FeedPlaylistDetailScreen`. The highlight is derived from the actual downloads table, survives closing/reopening the app, and clears automatically when a song is added or a download is removed; local/imported files count as downloaded.
* `PlaylistShuffleMemory` is now also written from `MusicPlayer.setShuffleEnabled`, so shuffle toggled from the mini-player, queue panel, notification or car keeps the playlist shuffle highlight consistent.
* `AudioRestoreScanTest` / `ClearAllDownloadsTest` updated for the new constructor dependencies; new `V1640RegressionTest` (10 tests) added.

## [1.6.39] - 2026-12-21

### Clean versions play on every path (fixes "Loser" playing explicit with Prefer clean)
* **Explicit/clean resolution moved into the shared resolution pipeline** (`MusicPlayer.resolveExplicitVersion`, `resolveRemoteTrackAudioStream`, `startResolvedQueuePlayback`, `MusicPlayerQueue`): pressing Play on a playlist, tapping a row, auto-advance, the background loader and preloads now all find and play the clean version when the effective preference is *Prefer clean* or *Clean only*. Previously only `resolveAndPlayQueueItem` (manual row taps) ran `findCleanMatch`, so queue starts and auto-advanced explicit songs silently played explicit.
* **`CleanMatchResolver`** now queries `"<title> <artist> clean"` and `"<title> clean"` in addition to the catalog query, and accepts clean-marked YouTube uploads when YouTube Music has no non-explicit catalog twin (e.g. Tame Impala's *Loser*). Independent uploads require an exact title + runtime, derivative channels/takes (cover, karaoke, slowed, sped-up, remix, nightcore, reverb...) are rejected, and the winning clean id is pinned to the song override. `stripCleanAndNoiseMarkers` / `titleNamesArtist` helpers are unit-tested.
* Clean swaps clear `playbackUrl`, update the visible queue row/state to the clean track, and `CLEAN_ONLY` holds with "No clean version found" instead of playing explicit.
* **Explicit flag propagation on import**: `ExternalTrackRow.isExplicit` is parsed from Spotify Pathfinder `contentRating` / Web API `explicit`; `SpotifyPlaylistImporter.matchRowsToTracks` sets `isExplicit = row.isExplicit || match?.isExplicit == true`; YouTube Music playlist imports (`PlaylistImportManager`) and CSV imports (`CsvPlaylistImporter.trackFrom`) copy `yt.isExplicit` (and runtime). Imported rows were previously always non-explicit, so `findCleanMatch` was skipped for them.

### Playlist overrides for every song setting + selectable priority
* **Data model (`TrackOverridesRepository.kt`)**: new `PlaylistOverride`, `PlaylistTrackOverride`, `OverridePriority` (Song wins / Playlist wins), `EffectiveTrackOverride` and pure `resolveEffectiveOverride` / `mergeEffectiveOverrides` helpers. A playlist-only row override always wins; otherwise the chosen priority decides, with unset fields falling through and disable flags accumulating.
* **Player integration**: `MusicPlayerState.sourcePlaylistId` (persisted in the session) carries the playlist context; explicit handling, pinned clean ids, manual audio sources, presentation defaults (via `PlayerHost`), lyrics providers and local lyrics files all resolve through the effective override layer.
* **UI**: `PlaylistOverrideDialog` (playlist ⋮ → Playlist settings) for per-playlist explicit handling, lyrics source/file, player look, video/Canvas/motion; `TrackOverrideDialog` gains an *Applies to: Everywhere / Only in this playlist* switch, player-look chips and the new source pickers; Settings → Playback Overrides now has Songs / Playlists / In playlists / Albums tabs and the priority selector.

### Manual audio source & lyrics file pickers
* **Audio source** (`preferredAudioVideoId`, `preferredAudioUrl`, `preferredAudioMime`, `preferredAudioLabel`): real candidates are gathered from YouTube Music catalog search, YouTube video search, Audius and SoundCloud plus manual video-id / direct-URL entry. A manual pick beats downloads, lossless providers and clean auto-detection; pinned video ids are passed as `trustedVideoId` so they are never rejected/rematched by the title/artist/runtime gate.
* **Lyrics file** (`customLyricsUri`, `customLyricsName`): pick a local `.lrc`/`.txt` file (persisted URI permission) per song, playlist or playlist-only row; it wins over online providers until a provider is selected or *Try another source* is used.

### One-click Like all songs
* Playlist ⋮ → **Like all songs** (`PlaylistViewModel.likeAllSongs` → `TrackLikeController.likeAll` → `LikedSongsManager.likeAll`): O(n) marker-based dedupe, one CAS write to Liked Songs, one `YtLikedSongsSync.recordIntents` journal write, `SpotifyLikedSongsSync` + Last.fm mirrored for newly liked tracks, local-only files routed to `LocalOfflineRepository`.

### Backup streaming sources
* When YouTube resolution fails, the fallback chain now tries **Audius** (320 kbps MP3) and then **SoundCloud** (progressive MP3 or HLS with `Referer` header) in addition to YouTube / lossless providers. `MusicPlayer` now injects `SoundCloudApi`. Manual pinned sources surface their error instead of silently using another source.

### Car / Android Auto zero-volume guard
* `isRemoteVolumeRoute` (`AudioOutputRouteMonitor.kt`): remote when the route is Bluetooth **or** `AudioManager.isBluetoothA2dpOn`/`isBluetoothScoOn` **or** `UiModeManager` reports car mode (Android Auto projection, USB or wireless) **or** an output device of type `AudioDeviceInfo.TYPE_REMOTE_SUBMIX` is active (the Android Auto remote-submix case seen in the Dec 21 Subaru log: `TYPE_25:remote-submix` + `BT_SCO:Subaru BT`, no A2DP, phone volume 0 -> `play_blocked_zero_volume`). The zero-volume pause/block guard stands down on all remote-volume routes.
* `ZeroVolumePlaybackObserver` snackbar flow uses `replay = 0` so a stale "Increase volume idiot !" message never resurfaces in the car or when the player screen reopens.

### Shuffle fixes
* `playQueue` defaults `preserveStartIndex = true`: Play buttons and row taps always start the selected song, shuffle only orders the rest (Feed playlist Play button updated too). `FeedPlaylistDetailViewModel.playTracks` passes `sourcePlaylistId`.
* New `PlaylistShuffleMemory` (per-playlist shared prefs) drives `PlaylistDetailScreen` and `FeedPlaylistDetailScreen`: the shuffle pill always matches what Play/row taps will do and never appears to disable itself when switching playlists.
* `toggleShuffle` now reads engine state on the main thread.

### Monorepo, docs, GitHub Pages
* Synced the latest Hub/PWA sources (`jam_nearby.go`, nearby Jam broadcast, PWA shell) into `hub/`; Desktop bundles the current Hub 0.2.8 EXE (previously older than the Hub release); refreshed desktop/hub sources in the monorepo.
* New project landing page `docs/index.html` (GitHub Pages `/docs`), cross-linked with the Last.fm sign-in page; READMEs for Onyx-Music, Onyx-Hub and Onyx-Music-Desktop rewritten with features, downloads, Jam, overrides and the two-pages explanation.

## [1.6.25] - 2026-12-16

### Spotify generated / Made For You / AI playlists now show up
* **Spotify Home feed discovery** (`SpotifyPlaylistImporter`, `SpotifyWebPlayer`): Spotify's generated playlists (Discover Weekly, Daily Mix, Release Radar, Made For You, AI/prompted/auto-generated playlists) are not always part of `libraryV3`'s saved-playlists list. Onyx now also fetches the Spotify Pathfinder `home` feed (Made For You / generated shelves), extracts every playlist card, and appends those not already in the library to the Spotify playlist list in Library and the Spotify import picker. Home-discovered playlists are skipped by the missing-count hydrator so refresh stays one cheap Home request instead of hundreds of extra lookups.
* **Live persisted-query hash discovery** (`SpotifyWebPlayer.findHash`): scans the web player's bundles for an operation's hash in both declaration formats (`"name","query","hash"` and `name:..., operation:"query", sha256Hash:...`) and caches it for the session, so the Home operation (and future operations declared in route chunks) resolve reliably.
* **Tolerant playlist parsing** (`parseUserPlaylists`, desktop `user_playlists`): no longer requires the exact `PlaylistResponseWrapper` typename and unwraps nested `data.data` wrappers, so newly shaped Spotify-generated / prompted playlist entries already in the library are not skipped.
* **Desktop 1.6.25** merges Home-feed playlist cards into `spotify_user_playlists` with the same dedupe rules as Android.

### Skip insights — most skipped songs overall and per playlist
* **Stats hub**: new **Most skipped songs** card with lifetime summary pills (total skips, songs skipped, overall skip rate), a **Most skipped / Highest skip %** toggle, skip count + skip rate + verdict + progress bar per song, and a tap-through to the existing track detail sheet. New **Playlists with the most skips** card ranks your saved/local/YT playlists by skips, skip rate, skipped-song count and top skipped songs.
* **Per-playlist Skip insights**:
  * Saved/local/YouTube-Music playlists: new **Skip insights** item in the playlist overflow menu opens a bottom sheet with that playlist's skip summary and its most-skipped songs, each with a one-tap **Remove** action (uses the existing remove path, including unified Liked Songs unlike handling).
  * Spotify/online playlists in the playlist detail screen: a **Skip insights · skips · skip rate · songs** entry above the track list opens the same sheet (informational: remove from Spotify itself).
* **Skip analytics engine** (`SkipInsightsCalculator`): skip rate = skips / (skips + completed plays); verdicts from "Usually skipped" to "Mostly finished"; matches stats rows by exact key, video ID, or normalized title/artist with base-title stripping so remastered/alternate titles still line up; pure unit-tested logic.

## [1.6.24] - 2026-12-16

### ANR / freeze / OOM fixes (root causes from the Dec 15 ANR trace + bugreport)
* **Fixed the main-thread ANR during search** (`SearchRepository`, `TextMatch`): search personalisation re-normalised all ~3,500 liked songs (twice), downloads, stats and history on the main thread for every search/keystroke with regex-heavy `TextMatch.normalize` — the ANR trace showed the main thread blocked in `SearchRepository.personalize` → `TextMatch.normalize` waiting for GC, with four 5-second "Main thread stalled" stalls and 500 MB+ GC thrash. Personalisation now builds one cached index on `Dispatchers.Default` (shared across all provider lists for 30 s), all search merging/ranking runs off the main thread, and typed searches only hit YouTube songs + the local index before the 800 ms settled search.
* **Rewrote `TextMatch.normalize` for speed** without changing results: single-pass word filtering instead of three regex replaces, one combined compound-variant regex instead of fifteen, ASCII fast path skipping Unicode Normalizer, plain-char fast paths, per-call `Regex` constants hoisted, and a bounded normalisation cache. `GeneratedTrack.key` / `youtubeVideoIdOrNull()` are now cached/fast-pathed (no `Uri.parse` + regex per call). `ArtistHelper.isPlayCountOrStat` uses cheap early-outs + a bounded cache instead of running regexes on every scrobble event.
* **Liked heart markers are memoised** (`likedMarkers` cache): heart-state scans across 3,500+ liked tracks (like-sync capture, reconciliation, refresh, search personalisation) no longer recompute base-title/normalisation markers every time.
* **Like-sync reconciliation is O(n) instead of O(n²)**: `reconcileLikedTracks` previously ran `remote.any { it.sameSongAs(localTrack) }` across every local×remote pair (~12 million URL-parsing comparisons on 3,500 songs) inside the sync lock, pegging a CPU core for minutes after each Liked Music pull. It now matches on hash sets of cached identity markers. The like-sync journal is cached in memory, steady-state syncs no longer rewrite the ~1 MB DataStore journal, playlist edit bursts are coalesced, the persisted remote-pull timestamp is loaded before the account comparison, and foreground Liked Music reconciliation now runs hourly (confirmations after submitted likes and pending retries still pull immediately) instead of firing a 35-page browse storm on every cold start.
* **Background CPU drains removed**: `SpotifyLikedSongsSync.rebuildMarkers` uses a per-entry marker cache (only changed likes recompute); `LocalStatsRepository.load` is cached for 20 s and runs on `Dispatchers.Default`; playlist-change refreshes are coalesced with `collectLatest`; canonical liked/local playlists are served from an invalidated-on-write cache instead of copying/decoding their ~1 MB JSON from SQLite on every lookup.
* **Search request storm reduced**: fast pass fires only the single YouTube songs search + local index (artists/albums/catalog arrive with the settled search), suggestion/fast/full debounces are 220/200/800 ms, local search uses cached lowercased haystacks, and all full-search CPU work runs on `Dispatchers.Default`.

### Liked Songs stay liked across Onyx and synced devices
* **Hub sync no longer blanks or duplicates Liked Songs**: the root cause of vanished likes was a second device's empty `Liked Songs` playlist doc being applied over the real list, and duplicate liked rows shadowing the real one. `OnyxSyncManager` now never applies empty liked snapshots, never creates a second liked row, never accepts a remote delete of Liked Songs, merges remote likes additively into the canonical liked row, and only publishes the single canonical non-empty liked list. The Hub payload for Liked Songs is sorted deterministically (matching the Hub's canonical JSON) so devices converge instead of repeatedly re-uploading 1 MB snapshots. `PlaylistRepository` selects the richest liked/local row, so an empty duplicate can never shadow the real list.
* **Like-sync capture cannot mass-unlike**: if more than half of a large liked library (20+ songs) suddenly disappears in one diff, it is treated as a sync/read glitch and no `unlike` writes are sent to YouTube Music; the previous snapshot is kept. A missing playlist read is ignored instead of looking like "unliked everything".
* **Desktop 1.6.24** applies the same rules when receiving Hub docs: blank liked snapshots are ignored, remote liked lists merge into the single existing PC liked row instead of creating duplicates, and remote deletes never remove Liked Songs.

## [1.6.23] - 2026-12-15

### Tesla / Bluetooth external Play, pause and skip fixes
* **Pressing Play in the car no longer skips the paused song** (`MusicPlayer.resume`, `resolveAndPlayQueueItem`, `startResolvedQueuePlayback`): resuming the current track now uses `manualNavigation = true` so a failed re-resolve of a stale/expired stream holds the same song with a retry error instead of marking it unavailable and advancing to the next track. `retryInterruptedPlayback()` now retries the same song in place instead of rebuilding the whole queue (which could auto-skip after repeated failures).
* **No more cascade skip on track change** (`handleNaturalTrackEnd`): a natural end can no longer advance twice within 1.2 s even when the player index changes (the 15:34 skip pattern: God's Plan ended, NUMB was prepared, then a transient ENDED on the replacement advanced again 341 ms later).
* **Resume grace actually protects the resumed song** (`armResumeGrace`, `handleNaturalTrackEnd`): the grace window is 8 s, re-arms when a re-resolved stream takes over, and holds any ENDED that arrives earlier than the song's remaining duration — including songs paused in their final seconds, which previously skipped. A genuine end after the remaining time still advances normally. Pause snapshots now also capture ENDED-tail positions so Play finishes the last seconds instead of restarting/skipping.
* **Stalled-audio watchdog no longer skips songs** (`recoverSilentAdvance`): after 3 failed recovery attempts the song is held paused with a retry message instead of silently auto-advancing.
* **Truthful car/MediaSession state** (`isAudioActuallyPlayingForSession`, `publishSystemState`): a frozen playhead (ExoPlayer READY+isPlaying after a Bluetooth handoff but no audio advancing) now counts as not playing after 1.8 s, so AVRCP/Tesla shows Paused instead of a fake Playing progress bar; the drift watcher republishes the corrected state.
* **Play recovers a frozen track immediately** (`isEffectivelyPlaying`, `resume`): a frozen playhead also counts as not playing for Play/Pause decisions, so pressing Play re-anchors the AudioTrack at the current position and resumes the same song instead of acting as Pause or waiting for the watchdog.
* **Responsive, idempotent Bluetooth controls** (`MusicPlaybackService`): Play/Pause decisions use the engine's actual state (`isEffectivelyPlaying`) instead of a stale `state.isPlaying` flag; duplicate AVRCP Play/Pause deliveries within 180 ms are ignored; repeated Play presses while a resolve is already in flight no longer cancel and restart the network work; duplicate Play while audio is already advancing returns immediately; the post-Play verification check moved from 1.1 s to 1.8 s so it stops interrupting normal A2DP wake-ups.
* **Cold-start media button crash fixed** (`MusicPlaybackService.onStartCommand`): a Play from a car/Bluetooth button while the process is dead could trip `ForegroundServiceDidNotStartInTimeException` (found in the Dec 13 crash record from `MediaButtonReceiver`) because the rich notification was built before claiming the foreground slot. `onStartCommand` now claims it immediately with a minimal notification and upgrades right after.
* **More external-control logging**: `external_play`, `external_toggle`, `resume_requires_resolution`, `resume_grace_hold`, `auto_advance suppressed`, and `silent_recovery_gave_up` events record what was expected vs what happened for the next bundle.

### Startup and sync polish
* **Liked Songs full pagination no longer runs on every process start** (`YtLikedSongsSync`): the last remote pull time is persisted (`onyx_yt_liked_last_pull_v1`), so a 3,500-song Liked Music playlist (35 `/browse` pages) is only fetched on first launch, an account change, pending likes, or when visible after the cooldown.
* **1.6.22 startup fixes retained**: bounded playlist videoId backfill, downloads scan skipping known files, serialized Hub address probes, and automatic diagnostics upload to Onyx Hub 0.2.7.

## [1.6.22] - 2026-12-15

### Stops the startup network/disk storm (verified on-device)
* **Playlist videoId backfill is bounded and paced** (`PlaylistRepository`, `GeneratedTrack.pinnedWithVideoIdsPreserving`): opening the app after 1.6.21 fired **507 YouTube searches in 70 seconds** because every unpinned track in every playlist was re-searched on each launch and never remembered as unmatchable. It now runs only while the UI is visible, at most 12 lookups per launch (concurrency 2, 150 ms apart, at most 6 playlists) and records the outcome.
* **Storage scan no longer re-reads every downloaded file** (`TrackDownloadManagerStorage`): a filename-based "Artist - Title" key pre-check skips `MediaMetadataRetriever` when the track is already in the downloads table (previously ~830 tag/artwork reads on a single launch).
* **One-at-a-time Hub address resolution** (`OnyxSyncManager`): concurrent sync loops could each probe every unreachable candidate at once (208 `/api/health` calls in a 5-minute phone log). Probes are serialized, the last known-good URL is tried first, and HTTP errors no longer invalidate a working URL.

### Remote diagnostics over Onyx Hub (Tailscale-friendly)
* **The phone uploads a redacted diagnostics bundle to the paired Hub** shortly after startup, after every app update (so logs from the previous version are preserved), and every 6 hours. The Hub 0.2.7 stores the newest 30 bundles under `%LOCALAPPDATA%\OnyxHub\diagnostics` and exposes them only to loopback requests (`GET /api/v1/diagnostics`, `GET /api/v1/diagnostics/{name}`), never through Funnel.
* Uploads reuse the redacted Debug Bundle contents (flight logs, app logs, crashes, playback diagnostics, startup trail, bug report, process logcat).

## [1.6.21] - 2026-12-15

### Playback reliability (Bluetooth, skips, downloads)
* **Bluetooth handoffs stop re-buffering** (`MusicPlayer`): a BT→BT route report (including route-key flaps for the same headset) no longer forces an unconditional same-position seek; the AudioSink is only re-anchored when audio is actually stalled.
* **Noisy-pause auto-resume fixed** (`MusicPlayer`): `AUDIO_BECOMING_NOISY` stored a prefixed route key while the route collector compared bare device keys, so any later non-speaker route event could auto-resume onto the same device. Both paths now use the same key format.
* **No phantom auto-advance after a pause** (`MusicPlayer.shouldAutoResumeAppendedQueue`): radio/Discover refills arriving after the last track reached its tail no longer start the next song if the user (or Bluetooth/focus loss) paused playback.
* **Pause clears stale buffering** (`MusicPlayer.onPlayWhenReadyChanged`): system/Bluetooth pauses clear `isBuffering`, so Discord Rich Presence, remote now-playing and wake-locks stop believing a paused player is still playing.
* **Downloads play from disk first** (`MusicPlayer.preloadNextTrack`): the next queued track now checks the downloaded copy before YouTube/lossless preloading, so a downloaded song that is next starts instantly instead of streaming.
* **Skip diagnosis** (`MusicPlayer`): every auto-advance logs expected next track vs actual transition and why (ENDED / tail-pin watchdog / queue end), route-change resumes log confirmed vs silent outcome, and playback errors go to the persisted diagnostics log.

### Cross-device sync and battery
* **Ended the 20-second sync loop** (Onyx Hub 0.2.6 + Android + Desktop): no-op sync pushes no longer publish SSE events, own canonicalized echoes no longer overwrite local content hashes, and the Hub prunes change history per document key instead of scanning the whole log on every push.
* **Less background radio/CPU**: Android caches the working Hub URL instead of probing `/health` on every tick, slows idle sync timers, stops sending playback beacons while paused, and uses a 1.5 s idle ticker/15 s AVRCP drift checks instead of waking the CPU every second.
* **Desktop sync & updater**: fixed the stale `APP_VERSION` (1.6.18) that made auto-update reinstall 1.6.20 forever, fixed updater manifest asset matching, skipped device-local prefs and `flutter.*` aliases, stopped rewriting sync/prefs files on empty polls, and made remote playback polling visibility-aware with backoff.

### Search, home and diagnostics
* **Search in All now merges Spotify/Deezer catalog tracks** with YouTube results (playable YouTube row wins) and falls back to lyrics only when no strong title/artist match exists. Provider failures are recorded instead of looking like "no results".
* **Diagnostics log what was expected and what actually happened** (`FlightRecorder.recordOutcome`): search queries/results/top hits, home feed shelves/counts/load time, download outcomes and Hub sync passes are recorded with duration and outcome.
* **Detailed diagnostics default ON** (`LogConfig`): Flight Recorder, Automatic Bug Detector, and verbose disk logging stay enabled out of the box (still toggleable); Flight Recorder no longer rebuilds UI snapshots when nothing observes them.
* **Swipe-to-queue clarity** (`SwipeToQueue`): the backdrop flips colour/icon and reads "Keep swiping…" → "Release to add to queue" once the trigger is crossed, alongside the existing arming haptic.

## [1.6.20] - 2026-12-14

### Cross-device playback and sync
* **Fewer live playback requests** (`NowPlayingPublisher`): Android publishes progress every two seconds while preserving immediate track/play-state updates.
* **Less polling and less UI churn** (`remotePlaybackStore`): desktop refreshes remote playback every two seconds instead of once per second.
* **Duplicate playlists stop bouncing between devices** (Onyx Hub): sync payloads are canonicalized across Android and Windows, identical snapshots no longer create new revisions, and the Hub retains only each document's latest change.
* **Recovery after long offline periods stays complete**: compacted sync pages still contain the newest state and tombstone for every document.
* **Quieter, safer Hub logs**: successful heartbeat/health/sync polls are not logged individually, slow requests and errors remain visible, and pairing codes/URLs are no longer written to logs.

## [1.6.19] - 2026-12-14

### Queue and search reliability
* Manual queue entries and ordering persist across sessions and queue reorders.
* Play Next and Add to Queue preserve the explicit queue block, and bulk queue changes no longer replace playlist remainder.
* Search shows fresh local results while online enrichment is pending and no longer moves text suggestions under a tap.

## [1.6.18] - 2026-12-11

### Playback
* **No more 5-second foreground-service crash** (`MusicPlaybackService`): the service claims its foreground notification in `onCreate` before the media session/artwork/Hilt setup, so pressing Play from Home cannot trip `ForegroundServiceDidNotStartInTimeException`.
* **Downloaded songs resume instantly** (`MusicPlayer`): local files no longer go through the Bluetooth re-anchor seek on resume, and a transient `ENDED` during an external (Tesla/Bluetooth) Play is held at the resumed position instead of advancing a track.
* **Playlist end is explicit** (`MusicPlayer`): with autoplay off the queue now parks on the first song of the played order, paused, and persists a `Playlist ended` state across restarts instead of leaving the player on the last song.
* **Audio boost** (`LoudnessStage`, `AudioEffectsEngine`): a bounded 100–125% output boost with peak safety, exposed in the player audio sheet.

### Library & lyrics
* **Likes survive aliases** (`YtLikedSongsSync`): a remote snapshot no longer drops a local heart when the same recording is reported under another YouTube upload id.
* **Per-song lyrics source** (`TrackOverride`, `PlayerViewModel`): the source chosen in the lyrics sheet is saved for that song and restored on every play.
* **Per-song explicit handling** (`TrackOverride`, `MusicPlayer`): Default / Play explicit / Prefer clean / Clean only, with E badges and automatic clean-version lookup.
* **Recommendation exclusions are scoped** (`TrackMiniTraySheet`, `FullPlayer`): "Don't recommend again" only appears for feed/radio/discovery suggestions, never for search results, playlists or stats.

### Video & diagnostics
* **Manual video search in the picker** (`SyncedVideoRepository`, `SyncedVideoViewModel`): when automatic matches miss, search YouTube from the picker without pasting a link.
* **Diagnostics keep scanning** (`PlaylistDiagnosticSheet`, `SettingsViewModel`): backing out of the sheet no longer cancels an in-flight scan; the result is waiting when it is reopened. The playlist diagnostic entry also appears under Developer Options.

## [1.6.10] - 2026-12-09

### Stops the repeated full-library upload
* **One hash for change detection** (`OnyxSyncManager`): own-write, remote-apply and conflict paths stored the raw JSON payload in the sync hash field while the push path compared a SHA-256 hash. The mismatch made every document look changed and re-upload it every few seconds. All paths now use the same `hashPayload()` helper.
* **Hub compaction**: 152,342 duplicate change rows were reduced to the latest 545 documents (360 MB → 2.6 MB). Devices that are behind still receive the latest version of every document.

### Pairing identity
* **PC self-claim reuses the host device** (`handlePairClaim`): a Windows claim from the Hub PC itself updates the stable host identity instead of inserting a second Windows device.
* **Host-session lockdown** (`isLocalRequest`): loopback-only host adoption now rejects requests carrying public-proxy forwarding headers, so Tailscale Funnel traffic cannot adopt the host token.

### Background YouTube Music sync
* **Sync requests bypass the background metadata pause**: `YtMusicSyncManager`, `YtLikedSongsSync` and `YtMusicLibraryManager` mark their InnerTube calls, so playlist reconciliation and Liked Music browse no longer fail with `Onyx metadata paused while app is in background`.
* Abandoned feed/search/transcript requests from the UI still pause after 3 seconds in the background.

## [1.6.1.3] - 2026-12-08

### Stops the 24/7 background sync storm
* **Bounded YouTube Liked Songs outbox** (`YtLikedSongsSync`): unmatchable pending tracks and accepted `setVideoLike` writes whose video ID was not echoed by `LM` (or when `LM` pagination returned incomplete) previously stayed at the head of the outbox forever — generating 38,000+ `/browse`, 28,000+ `/search`, and 7,000+ `/like/like` requests in 24 hours. Pending writes now use exponential backoff, bounded retry/unconfirmed retirement caps, and stop incomplete merges from re-triggering immediate sync loops.

### Stops OOM crashes and 600 ms UI freezes
* **Single-pass local stats & Wrapped aggregation** (`LocalStatsRepository`, `OnyxWrappedViewModel`): replaced 7 full-table `groupBy`/`sortedByDescending` copies with compact single-pass accumulators and a 150-item recents heap, eliminating the 512 MB heap OOM during scrobble stats computation.
* **Bounded UI scrobble preview & on-demand tab composition** (`HomeViewModel`, `MainShell`): capped `recentScrobbleEvents` retained in `HomeUiState` to 500 items, reused already-aggregated stats in `tryLoadLocalStats`, and removed the blind 1.6 s timer that eagerly composed Stats + Library during cold start.
* **No more 1,250 `MediaMetadataRetriever` launches on startup** (`TrackDownloadManagerStorage`, `LastWaveApplication`): removed the duplicate `restoreDownloadsAfterReinstall()` call and pre-indexed existing MediaStore downloads by path and `(displayName, size)` before walking download folders.
* **Lazy remote playlist track loading** (`YtMusicLibraryManager`, `LastWaveApplication`): stopped eagerly JSON-decoding every cached remote playlist's full track list on startup and wired `trimMemoryCache()` into `onTrimMemory`.

### No more 403/429 & dead-host error storms
* **iTunes & Artwork backoff** (`ITunesSearchClient`, `ITunesArtworkProvider`, `ArtworkRepository`): added HTTP 403/429 backoff (honoring `Retry-After`), reduced concurrent artwork lookups to 4, and probed Apple first instead of launching all 4 providers simultaneously per track.
* **Spotify handoff backoff** (`ExternalPlaybackHandoffManager`): honored HTTP 429 `Retry-After` and checked `/player` before fanning out to `/queue` and `/recently-played`.
* **Lyrics mirror circuit breakers** (`LyricsPlusLyricsApi`, `MusixmatchLyricsApi`, `BetterLyricsApi`): removed SSL-broken `lyricsplus.atomix.one`, probed the last healthy mirror before fanning out, and added per-host backoff for 401/403/429/5xx/TLS errors.
* **Cached Feed album verification** (`FeedRepository`): cached verified album matches/misses and bounded cold-start artist/album lookup concurrency.

### Search stops shifting mid-tap and clarifies songs vs. details
* **Text-only search suggestions** (`SearchScreen`, `SearchViewModel`): removed asynchronous `songSuggestions` injection from the text suggestion strip so song rows can no longer shove text suggestions down right under your thumb.
* **No surprise keyboard pop-up & scroll dismissal** (`SearchScreen`): returning from album/artist detail or closing the full player no longer re-opens the keyboard over existing results; scrolling results automatically dismisses the suggestion strip.
* **Clear Song vs. Album / Artist / Playlist cues** (`SearchRepository`, `SearchScreen`): included top matching artists and albums in `searchFast(ALL)` using a unified `composeAllResults()` layout that surfaces strong album/artist matches near the top instead of burying them beneath 10 songs, labeled every row's type (`Song`, `Album`, `Artist`, `Playlist`, `Podcast`, `Local`) in `ALL`, and added chevrons on navigable detail rows.
* **Long-press mini tray & catalog queue resolution** (`SearchScreen`, `SearchViewModel`): wired long-press on track rows to `TrackMiniTraySheet` (**Go to album / Go to artist / Play next / Add to queue**), routed swipe-to-queue through `queueResult()` so Spotify/Deezer/Apple rows resolve a playable stream before queueing, and made the `My Mix` quick tile in `FeedScreen` open playlist details when it has a playlist ID.

### Reliable swipe-to-queue everywhere
* **Responsive right-only swipe gesture** (`SwipeToQueue`, `ExpressiveGroup`): lowered the trigger threshold from 45% (~180 dp) to 24% clamped to 64–96 dp, added arming haptic + visual feedback, fixed stale callback capture with `rememberUpdatedState`, stopped consuming leftward drags, and unified `ExpressiveGroupTrackRow` onto `SwipeToQueueContainer`.
* **Expanded coverage** (`FeedTiles`, `GenresScreen`, `FriendProfileScreen`, `PodcastComponents`, `ScrobbleHistorySheet`): added swipe-to-queue to Quick Picks (at carousel start), Genre tracks, Friend profile tracks, Podcast episodes, and Scrobble History music rows.

## [1.6.1.2] - 2026-12-06

### Search is fast while you type
* **Results appear on the first pause** (`SearchViewModel`, `SearchRepository`): a lightweight YouTube Music + on-device search paints songs after ~160 ms. The full multi-source search now waits until typing settles for 650 ms instead of firing every 180 ms.
* **Cancelled searches really stop** (`SearchRepository`, `InnerTubeMusicApi`): provider failures still fall back quietly, but `CancellationException` is no longer swallowed. That bug let every old keystroke keep running and launch its own fallback requests (one session issued 847 YouTube search calls).
* **Fewer background stream warm-ups** (`MusicPlayer`): search now warms only two visible songs after a longer dwell, so it no longer competes with playback resolution.
* **Lower JSON memory** (`InnerTubeJsonExtensions`, `InnerTubeMusicApiParsers`): renderers are collected in one iterative pass instead of five recursive walks, and suggestion detection allocates no intermediate lists. The 512 MB heap crash in playlist parsing is gone.

### Player and search no longer overlap
* **Search focus is released on play** (`SearchScreen`, `PlayerHost`): tapping a result clears the field and hides the keyboard; opening the full player also clears focus and hides the IME.
* **Keyboard can no longer pop back over the player** (`SearchScreen`, `PlayerHost`): the search screen now observes the full-player visibility state and never requests focus while the player sheet is open, including after an activity or inset recreation.
* **Taps cannot reach the screen underneath** (`PlayerHost`): a full-size pointer shield sits below the player layer, so blank areas of the sheet can no longer activate the search pill or other rows behind it.

### Catalog rows always find something to play
* **Duplicate Spotify/Deezer rows removed** (`SearchRepository`): mixed search merged songs by provider ID, so the same song could appear twice - a playable YouTube row and a catalog row with no video ID. Tracks are now deduped by normalized title + artist, with the playable row winning.
* **No more "No playable match found" on tap** (`SearchRepository`, `SearchViewModel`): a catalog row without a video ID is resolved before playback. If YouTube has no match, Audius is tried as a full-length stream fallback.
* **Downloads get the same last resort** (`TrackDownloadManager`): when YouTube candidates exist but every rendition fails, the download now falls back to Audius instead of reporting the whole song as unrecognised.

### Less background churn
* **Liked Music and library sync paced** (`YtLikedSongsSync`, `YtMusicLibraryManager`, `YtMusicSyncManager`): a large account was paginating Liked Music every 15-30 seconds (1,300+ browse calls in one session). Writes remain immediate; remote reconciliation is now 3-10 minutes.
* **Spotify reconciliation paced** (`SpotifyLikedSongsSync`): background polls moved from 2 to 5 minutes, with a 60-second resume cooldown, reducing HTTP 429 storms.
* **High-heap guard** (`MusicPlayer`, `LyricsRepository`): under memory pressure the player reuses its queue snapshot and trims non-essential image/InnerTube caches instead of allocating a fresh queue on every event. Lyrics caches are smaller and bounded.

### Update handoff is immediate and blocking
* **Finalize no longer leaves a tappable dialog behind** (`AppUpdateManager`, `AppUpdateDialog`): pressing Finalize immediately replaces the update dialog with a non-dismissible "Opening Android installer" surface and disables the button.
* **No repeated Finalize prompts during install** (`AppUpdateManager`): the pending-confirmation callback keeps the handoff surface instead of re-showing the update dialog under Android's prompt.
* **The handoff clears when Android is done** (`AppUpdateManager`): success, cancel, and failure all release the surface; returning from a FileProvider installer also clears it instead of leaving it up for several extra seconds.

## [1.6.1.1] - 2026-12-06

### Car → headphones handoff no longer skips the rest of a song
* **External-output loss is not a track end** (`MusicPlayer`): when a car/Bluetooth device disconnects and Android falls back to the phone speaker, a transient `STATE_ENDED` can no longer auto-advance to the next song. The current song is held until playback resumes.
* **Resume continues the same song and position** (`MusicPlayer`): the paused media id and playhead are captured when the output disappears. If the player reports `ENDED` after a handoff, resuming seeks back to that position instead of restarting at 0:00 or jumping to the next track.
* **Handoff marker** (`MusicPlayer`, `AudioOutputRouteMonitor`): external → speaker fallback now records the noisy-pause marker, so the existing headphone/car auto-resume path works even when a zero-volume event races the Bluetooth disconnect.

## [1.6.1] - 2026-12-06

### Adding one song to many Spotify playlists
* **Resolve the Spotify track once per batch** (`PlayerViewModel`, `SpotifyPlaylistWriter`): “Add to playlists” no longer runs a Spotify catalog search for every playlist. One resolved `spotify:track:` URI is reused for all selected Spotify playlists.
* **Stop the overlapping forced syncs** (`SpotifyLikedSongsSync`): each successful playlist add used to schedule its own forced Spotify library sync, which competed with the remaining writes for the same rate limit. The sync is now debounced into one trailing refresh.
* **Space out writes and honour 429s** (`SpotifyPlaylistWriter`): playlist additions are paced 450 ms apart, and both Pathfinder and REST paths retry once using Spotify's `Retry-After` header instead of silently failing the third or fourth playlist.

## [1.6.0] - 2026-12-06

### Search is now results-first and personalised
* **No default filter** (`SearchScreen`, `SearchRepository`, `SearchViewModel`): search opens on **All** and returns songs, local matches, artists, albums and playlists together. Choosing a filter still narrows the list exactly as before.
* **Suggestions no longer take over the page** (`SearchScreen`): at most three compact suggestions sit above live results. Results start after a much shorter 180 ms debounce and stay visible while typing.
* **Spotify-style ranking** (`SearchRepository`): exact title/artist hits stay on top, while songs by artists you actually play, recently played tracks and results matching your previous searches move up.
* **Search field caret fix** (`SearchScreen`): focusing a long query places the caret at the end so backspacing is immediate; once focused, tapping or dragging still moves to any earlier position.

### Stable artwork with a per-song pin
* **Pinned artwork** (`TrackOverrideDialog`, `TrackOverridesRepository`, `ArtworkRepository`): per-song settings now show alternate covers from Apple Music, Tidal, Deezer, Spotify, YouTube Music and Last.fm. Choose one and Onyx keeps it instead of letting a later provider response switch the cover.
* **Provider pin is persistent** (`ArtworkRepository`, `ArtworkCacheDao`): the chosen image is stored as the user's cover, survives restarts and is never replaced by "Refresh Cover Art".

### Spotify playlist adds find the right track
* **ANYWHERE fixed** (`SpotifyTrackMatcher`, `SpotifyPlaylistWriter`): exact title+artist matches now win even when the YouTube duration is wrong, title-only search is used when artist credits differ, and Spotify's own web-player Pathfinder search is the final fallback before reporting "couldn't match".

### Faster Library and Stats
* **Instant Library snapshots** (`PlaylistViewModel`): returning to the Library paints the last reconciled list immediately while Room and the live services refresh quietly behind it.
* **Stats first paint no longer waits for the network** (`ListeningStatsViewModel`): local play history renders first; taste tags and download fallbacks load afterward without blocking the screen.

### Quick access and new audio sources
* **One Liked Songs tile** (`FeedRepository`): Quick access no longer shows a separate "Liked on YT" collection; YouTube likes are already merged into Liked Songs.
* **Audius source** (`AudiusApi`, `SearchRepository`, `MusicPlayer`, `TrackDownloadManager`): Audius results appear in search with direct 320 kbps MP3 streams. Tracks with no YouTube match can now download from Audius, and direct remote streams play without being forcibly rematched to YouTube.

### Verification
* Added `SearchResultTypeTest` and ANYWHERE/Elevation Residents coverage to `SpotifyTrackMatcherTest`.

## [1.5.9] - 2026-12-06

### Playback starts where you tapped, every time
* **Fixed songs starting 6-7 seconds in** (`MusicPlayer`, `MusicPlayerQueue`): an explicit row tap, queue tap, Previous/Next, Android Auto or widget skip now always seeks to the requested start position instead of preserving a loader-started position from a preloaded/reused player item.
* **Previous/Next no longer skip past the track you asked for** (`MusicPlayer`): manual navigation no longer consults the transient "unavailable" blacklist or history-skip filters. If the chosen track genuinely fails, it stays selected with a retryable error instead of jumping to a different song.
* **Manual navigation gets a fresh attempt** (`MusicPlayerQueue`): a user-selected row clears its previous failure marker and disables auto-advance for that attempt, so one bad network moment cannot permanently blacklist a song.

### "family ties" and songs already playing now download
* **Playback identity fallback** (`InnerTubeMusicApi`, `MusicPlayer`, `TrackDownloadManager`): playback now records the exact YouTube upload it resolved. Downloads try that proven identity first, including the persistent beat-match confirmation, instead of re-running a stricter search that can reject the same upload.
* **YouTube-wide download fallback** (`TrackDownloadManager`): when the YouTube Music catalog gate finds nothing, the official YouTube search is tried with a safe title match or verified-artist + runtime check, so official videos with featured-artist clauses are still downloadable.
* **Featured "with" clauses are packaging, not a different song** (`TextMatch`): `(with Kendrick Lamar)` is stripped the same way as `(feat. ...)` for matching, which fixes Family Ties and similar credits.

### Real quality in the pill, and higher-quality sources
* **The decoder MIME is now authoritative for lossy audio** (`MusicPlayer`): a stale `MP3 60 kbps` pill from the previous track can no longer overwrite an OPUS/AAC decoder, and the displayed bitrate now tracks the actual decoded stream.
* **Highest real rendition wins** (`InnerTubeMusicApiStreamResolver`): the audio selector no longer prefers a 128 kbps progressive stream (or standard 160 kbps Opus) over a higher-bitrate adaptive AAC rendition. Equal-rate ties still prefer Opus.

### Library cold start is complete on the first frame
* **No more half-library flash** (`PlaylistViewModel`): YouTube Music and Spotify collectors can no longer publish a remote-only library before Room has finished reading local playlists. The initial Library update includes local playlists, Liked Songs and Downloads together.

### Playlist action buttons are toggles
* **Shuffle, Download and Bookmark toggle without starting playback** (`FeedPlaylistDetailScreen`, `PlaylistDetailScreen`, `FeedPlaylistDetailViewModel`, `PlaylistViewModel`): tapping Shuffle only sets the mode used by the next Play; Download turns on/off with a confirmation before removing copies; the library bookmark turns off through the existing warning dialog. Feed/imported playlists now recognize when they are already saved.

### Verification
* Added `AudioStreamPreferenceTest` and Family Ties title-credit coverage in `TextMatchTest`.

## [1.5.8] - 2026-12-05

### Playback never gets stuck on a dead exclusive output
* **Fixed the silent "refuses to play" state** (`DirectOutputStream.cpp`, `InternalDirectOutput`, `NativeProcessingAudioSink`): when a bit-perfect AAudio/MMAP stream was stolen mid-song, `requestStart()` returned `ErrorDisconnected`/`ErrorInvalidState` but the stream still reported itself alive. The player kept feeding a dead endpoint, the playhead froze, and ExoPlayer retried/replaced the item, which is what caused the back-and-forth and total silence. A failed start now marks the endpoint dead, the sink rebuilds on the normal mixer path immediately, and the failed direct path cools down for 45 seconds (10 minutes after a second failure) instead of poisoning every following track.
* **Restored the real playhead after a fallback** (`MusicPlayer.reanchorAfterInternalDirectLoss`): the last rendered exclusive position is reported to the player, which re-seeks there when the mixer takes over. This stops the counter jumping back to 0:00 and prevents the audio clock offset that made queue songs end a second or two early.
* **Fixed the repeat tail cut** (`MusicPlayer.handleNaturalTrackEnd`): premature ends are now detected against the longer catalog/metadata duration as well as the player duration, replay the missing tail from a fresh (non-local) stream, and allow two recovery passes. A file that is genuinely short no longer causes the queue to cut the final seconds of every following song.

### Downloaded songs start locally, immediately
* **Downloads are verified before playback** (`MusicPlayer.resolveLocalDownloadedAudioStream`, `MusicPlayer.startResolvedQueuePlayback`): a stale MediaStore URI or truncated file is detected off-main and replaced with another local copy or a stream before ExoPlayer opens it, instead of failing after a multi-second delay. Rows whose on-disk file is shorter than the completed download are skipped as truncated.

### Downloads actually finish, survive restarts, and can be retried
* **Persistent download queue** (`TrackDownloadManager`, `TrackDownloadQueue`, `LastWaveApplication`): every request is written to disk before it starts. A process kill, OEM background sweep or reboot no longer silently loses "queued" downloads; the next launch resumes them.
* **Failed downloads are visible and retryable** (`DownloadsScreen`, `DownloadsLists`, `DownloadsCards`, `DownloadsViewModel`): failures now stay in a "Needs Attention" section with the real reason and a Retry button instead of disappearing.
* **Queue waits are bounded** (`TrackDownloadManager`): a request can no longer sit forever behind wedged workers; a timeout releases the slot, marks the song failed, and offers Retry.
* **Bulk playlist downloads keep track identity** (`PlaylistViewModel`): the existing YouTube videoId and duration are passed through instead of searching by title alone, which is what made otherwise playable songs skip during a playlist/album download.

### Diagnostics export can never be empty
* **Atomic debug ZIP export** (`DebugBundleExporter`, `DeveloperOptionsSection`): exports are serialized, written to a temporary archive, fsynced, ZIP-validated, then atomically renamed; the Save flow verifies the copied byte count and removes a failed Documents-provider placeholder. A double tap or process kill can no longer leave a 0-byte `onyx-debug-bundle-*.zip` behind.

### Crash polish
* **Fixed duplicate Compose keys in Preview Queues** (`FeedScreen`): repeated queue ids no longer crash the Feed with `Key ... was already used`.

## [1.4.11] - 2026-12-04

### 🎛️ Queue & Now Playing Polish
* **Queue now shows strictly "Up next" in actual playback order** (`QueuePanel`, `MusicPlayer`, `MusicPlayerState`): replaced the raw original-playlist dump (and duplicate shuffle strip) with a single clean Up Next list showing only upcoming tracks in the exact order they will actually play (shuffle, Play Next, and Repeat aware). Added `moveInPlayOrder` + `playOrderVersion` so drag-to-reorder directly controls upcoming playback order even while shuffled, and fixed `peekUpcomingIndices` when Repeat One is active.
* **Hidden album title when Queue is open** (`FullPlayer`): the centered album title in the top player bar is now hidden while viewing Queue so the Up Next header stays uncluttered.

### ⬇️ Hideable Floating Download Indicator
* **Made the floating download circle hideable** (`DraggableDownloadOverlay`, `PlayerHost`): added a one-tap `X` close badge on the top-left of the floating download bubble plus a bottom drag-to-hide drop zone so you can tuck the download circle away anytime while downloads keep running uninterrupted in the background (re-enabling automatically for future download batches).

### 🎵 Fixed Home Song Tap Switching to Another Song
* **Fixed clicking a song on Home jumping to a different radio track** (`MusicPlayer`): deferred `startRadioQueue` until after the clicked song has finished resolving and started preparing in `startResolvedQueuePlayback`, ignored stale `STATE_ENDED` events from a previously finished queue while a new song is loading, and guarded `startRadioQueue` / `extendRadioQueueIfNeeded` / `appendMissingDiscoverTracks` with `shouldAutoResumeAppendedQueue` so background radio/discover refills can never cancel or skip the song you just tapped.

### ✅ Verification
* Added `V1411RegressionTest` covering Up Next queue ordering (shuffled & linear), shuffle-aware `reorderPlayOrder`, and `shouldAutoResumeAppendedQueue` race guards.

## [1.4.10] - 2026-12-04

### 💥 Crash, OOM Memory Leak & Background Sync Storm Fixes (From Device Logs)
* **Fixed 512 MB OutOfMemoryError crash & lag spikes** (`YtMusicSyncManager`, `SpotifyPlaylistImporter`, `SpotifyLikedSongsSync`, `PlaylistRepository`, `ListeningStatsViewModel`, `LastWaveApplication`):
  * Stopped `YtMusicSyncManager` from re-searching 90 unmatched tracks on YouTube Music every 60 seconds forever (cached unpushable fuzzy matches for 6h, capped per-pass fuzzy searches to 20 at concurrency 3, relaxed periodic sweep from 1 min to 5 min while keeping 750ms live edit sync, and skipped sweeps under high heap pressure).
  * Bounded `SpotifyPlaylistImporter.playlistCache` to 16 entries, added a 10-minute backoff after partial/HTTP 429 Spotify Liked Songs fetches (eliminating 45s infinite 300-song loops while keeping 3s instant resume sync), cached decoded Room playlist track lists in `PlaylistRepository` so repeated reads stop re-parsing thousands of JSON tracks, capped `ListeningStatsViewModel.recentScrobbles` in UI state to 2,000 items, lowered Coil's memory cache budget from 18% to 12%, and added proactive memory trimming across Coil, Spotify, Artwork, Playlist, and InnerTube caches on `onTrimMemory`.
* **Eliminated Last.fm HTTP 403 storms & playlist-tile artwork lookups** (`LastFmRateGuard`, `LastFmTrackInfoProvider`, `NetworkModule`, `ArtworkNormalizer`, `ArtworkRepository`, `ArtworkImage`, `AutoBugDetector`):
  * Added a 30-minute HTTP 401/403 circuit breaker in `LastFmRateGuard` + `NetworkModule`, rejected non-track playlist subtitles (e.g., `"100 songs"`, `"30 songs"`, `"Spotify"`, `"Playlist"`) from triggering 6-provider artwork lookups, and fixed `AutoBugDetector` falsely flagging benign `stage=next-prepared ... error=` telemetry as `PLAYBACK_FAULT`.

### 🎧 Seamless Car-to-Headphones (Tesla → Home Wi-Fi) Audio Handoff
* **Fixed playback freezing after switching from car Bluetooth/Cellular to home headphones/Wi-Fi** (`MusicPlayer`, `MusicPlayerQueue`):
  * Tracked network changes while paused (`networkChangedWhilePaused` + `shouldRefreshRemoteStreamOnResume`) and last audio-rendering output device (`lastRenderedOutputRouteKey`) across intermediate Bluetooth → Speaker → Headphones hops so resuming on a new IP/audio route immediately forces a fresh stream resolution (`forceReResolve = true`) and clean AudioTrack re-anchor on the very first Play tap.
  * Fixed `resolveAndPlayQueueItem` bypassing re-resolution when `preparedStreams` had been cleared on route handoff, and added a 7.5s stalled-buffering/loading watchdog so dead sockets auto-recover cleanly.

### 🛡️ 750 ms Screen-On / Unlock Accidental Touch Buffer & Fresh Reshuffle
* **Added 750 ms (3/4 second) unlock/wake touch buffer** (`UnlockTouchGuard`, `MainActivity`): absorbs stray single/double taps (and their full `MOVE`/`UP` sequences) for 750 ms after waking or unlocking the phone into Onyx so accidental touches never skip songs, double-tap like, or press controls.
* **Fixed reshuffle replaying old songs and the currently playing song** (`MusicPlayer`): stopped `setShuffleEnabled(true)` from restoring a stale `savedShuffleOrder`, added session-wide played track & normalized song-signature tracking (`pickFreshShuffleStartIndex` & `buildFreshShuffleOrder`), kept the currently playing track at slot 0 (never replayed later in the cycle), and placed all unplayed tracks ahead of previously played tracks on both toggle-reshuffle and playlist Shuffle taps.

### 🔧 Prominently Visible Playlist Export, Debug & Upgraded Smart Auto Fix
* **Restored easy-to-find Playlist Export, Debug & Auto Fix inside Settings** (`SettingsScreen`, `SettingsSearchIndex`): placed directly under **Connected Services & Scrobbling** on the main Settings landing screen (plus inside **Settings → YouTube**, **Settings → Spotify**, and **Settings → Data & Backup** — keeping the Library header clean).
* **Major Smart Auto Fix & Diagnostic Scanner upgrades** (`PlaylistDiagnosticAndFixManager`, `PlaylistDiagnosticSheet`, `SpotifyPlaylistImporter`):
  * Prevented transitive mega-clustering across unrelated same-service playlists (e.g., distinct Spotify playlists no longer chain into a single giant group).
  * Fixed >100-track Spotify playlist truncation via automatic Web API fallback when Pathfinder stops at 100 tracks.
  * Upgraded Auto Fix to sync the full track union across Onyx, Spotify, and YT Music in paced 50-track batches (raising the safe cap from 50 to 250 tracks per playlist), rename generic `"Playlist"` YT Music mirrors reversibly, update `YtMusicPreferences` mappings alongside `PlaylistSyncLinkStore` so duplicates stay merged, show Duplicate Groups preview + per-action checkboxes in the sheet, and preserve automatic pre-fix snapshot backup & full Undo.

### ✅ Verification
* Added `V1410RegressionTest` covering the 750 ms `UnlockTouchGuard`, fresh unplayed-first reshuffle & start-index picking, Tesla→Headphones network/route handoff resume logic, Last.fm 403 circuit breaker, playlist-subtitle artwork rejection, `AutoBugDetector` `error=` sanitization, and anti-mega-clustering + >50-track Smart Auto Fix planning.

## [1.4.9] - 2026-12-04

### 💥 Crash, ANR, Lag & Log-Driven Sync Fixes
* **Fixed 512 MB OutOfMemoryError crash during large playlist diagnostics & backups** (`PlaylistDiagnosticAndFixManager`, `FileExportHelper`, `SettingsViewModel`): switched diagnostic JSON, full services backup export/import, and Undo checkpoint persistence to streaming `OutputStream`/`InputStream` I/O (16 KB chunks instead of allocating 100+ MB UTF-16 `String`s and `ByteArray`s in RAM), and automatically release diagnostic track trees from memory when the sheet closes.
* **Fixed 5-second ANRs & background network/sync storms** (`PlaylistViewModel`, `YtLikedSongsSync`, `SpotifyLikedSongsSync`, `PlayerHost`, `AmbientAnimations`): memoized unified Liked Songs enrichment (4,262+ tracks) and forced off-Main execution whenever total tracks > 100, coalesced rapid Library recomputations, capped YouTube Music pending `/like/like` writes to 20 per pass without re-serializing DataStore on every track, eased idle Spotify foreground polling to 45s (keeping 3s instant resume sync), relaxed background YT push cooldown to 90s, coalesced rapid `Toast.show` calls to prevent Binder stalls, and bounded `scrollMarquee` list cycles so idle screens stop burning continuous vsync frames.
* **Fixed Spotify >100-track playlist truncation & mega-playlist duplicate chaining** (`SpotifyPlaylistImporter`, `PlaylistDiagnosticAndFixManager`, `PlaylistSyncLinkStore`): paced bulk Spotify scans & multi-page fetches to prevent mid-scan HTTP 429 fallback to Spotify's 100-track embed limit, preserved emoji-only playlist names (`"🦋"`) instead of flagging them as generic placeholders, and required symmetric Jaccard similarity (≥ 0.65) for differently-named playlists with two-phase stub attachment so a 1,300-track mega-playlist can never transitively chain unrelated playlists together.

### 🎨 Artist Profile & Search Polish
* **Artist Profile contrast + clickable `"Liked Songs (N)"`** (`ArtistDetailScreen`, `ArtistViewModel`): wrapped `ArtistDetailScreen` in a Material `Surface` and applied explicit `onBackground`/`onSurface` colors to `"Songs (N)"`, `"Albums"`, `"Singles & EPs"`, `"Fans also like"`, and release/similar-artist cards; added a prominent clickable **`Liked Songs (N)`** row on every artist page that opens a bottom sheet displaying all of your liked songs by that artist (with Play, Shuffle, tap-to-play, instant unlike, and 3-dot/long-press actions).
* **Song-title-first Search ranking & high-contrast suggestions** (`SearchRepository`, `InnerTubeMusicApi`, `SearchScreen`): added a title-first relevance ranker across YouTube Music, Spotify, Deezer, and Local results so exact song titles like `"sad!"` always place `SAD!` by XXXTENTACION right at #1 ahead of partial matches, moods/vibes, or lyrics hits; wrapped `SearchScreen` and its suggestions list in high-contrast `Surface` containers with explicit `onSurface` text colors and song artist subtitles.

### 🎵 Accurate Remix & Indie Matching (Lyrics, Cover Art & Video/Canvas)
* **Stopped wrong lyrics, wrong cover art & wrong Canvas/video on remixes and compound titles** (`SpotifyCanvas`, `CanvasArtwork`, `LrclibLyricsApi`, `LyricsRepository`, `GeniusLyricsApi`, `MegalobizLyricsApi`, `LyricsPlusLyricsApi`, `LastFmTrackInfoProvider`, `ArtworkRepository`, `ArtworkNormalizer`, `SyncedVideoRepository`):
  * Strictly verified returned track title, artist credits, and version/take markers (`remix`, `hoodtrap`, `mashup`, `bootleg`, `flip`, `slowed`, `sped up`, etc.) across Spotify Canvas, Spotify Lyrics, Genius, Megalobiz, LyricsPlus, Last.fm (`autocorrect=0`), Tidal, Deezer, YouTube Music, and Synced Video — stopping `"wrong things- (shut up my mom is calling)"` by Cuna from pulling another song's lyrics, art, or looping video while preserving all liked tracks intact.
  * Fixed `stripLeadingArtistPrefix` so compound titles aren't truncated to their parenthesized subtitle, guarded metadata-less fuzzy lyrics backends on high-mismatch-risk remix titles, and bumped the artwork cache provider marker (`v3`) so stale mismatched covers refresh cleanly.

### 🎛️ Queue Swipe-Down, Add-to-Playlist Checklist & Settings-Only Diagnostics
* **Swipe down to close Queue** (`QueuePanel`, `FullPlayer`): added `NestedScrollConnection` + header drag handling so swiping down when scrolled to the top of Queue smoothly dismisses Queue back to Now Playing (matching swipe-up to open) without interfering with scrolling or drag-to-reorder.
* **Add-to-Playlist pre-checked boxes & visual unlike sync** (`AddToPlaylistDialog`, `PlayerViewModel`, `PlaylistViewModel`): playlists that already contain the song — including **Liked Songs** whenever liked across any connected service — now appear with **checked checkboxes** (removing the confusing `"Already added"` subtitle); unchecking Liked Songs (or removing a track inside Liked Songs) immediately unlikes the song visually everywhere.
* **Sync Diagnostics & Quick Fix moved to Settings only** (`PlaylistScreen`, `SettingsScreen`, `SettingsViewModel`, `SettingsSearchIndex`): removed the `CloudSync` icon from the Library header and moved Playlist Sync Diagnostics, Full Snapshot Backup/Restore & Quick Fix exclusively to **Settings → Data & Backup** (and indexed in Settings Search).

### ✅ Verification
* Added `V149BugfixesRegressionTest` covering `"sad!"` → `SAD!` title-first ranking, remix/compound-title lyrics/artwork/canvas/video rejection (`"wrong things- (shut up my mom is calling)"` by Cuna), mega-playlist anti-chaining & `"🦋"` emoji title preservation, and Add-to-Playlist membership diffs; full unit suite green (**1,399 tests, 0 failures**).

## [1.4.8] - 2026-12-03

### ⚡ Instant Likes & Reliable Cross-Service Liked Sync
* **Zero-lag instant hearts** (`TrackLikeController`, `LikedSongsManager`, `SpotifyLikedSongsSync`): tapping Like flips immediately in an in-memory optimistic overlay with per-track coalescing (rapid taps never queue behind sync locks or snap back), while Room, YouTube Music, Spotify, and Last.fm sync asynchronously in the background.
* **Complete cross-service liked sync** (`InnerTubeMusicApi`, `YtLikedSongsSync`, `SpotifyPlaylistImporter`, `SpotifyLikedSongsSync`, `ScrobbleSyncEngine`, `LastWaveApplication`): fixed YouTube Music brand/delegated channel auth & `"LM"` fallback (blocking false-empty wipes), added dynamic Spotify Pathfinder hash recovery + Web API `/v1/me/tracks` fallback + partial-429 tail preservation, added multi-page Last.fm loved track sync, added ISRC & stylized artist marker matching (`P!nk`↔`Pink`, `Ke$ha`↔`Kesha`, `AC/DC`↔`ACDC`), and loaded cached likes immediately on startup.

### 🔍 Spotify-Style Fuzzy Lyrics Search & Cleaner Search Results
* **Fuzzy lyrics search** (`SearchRepository`, `GeniusLyricsApi`, `MusixmatchLyricsApi`, `DownloadedTrackDao`): tracks can now be found by partial or non-exact lyrics across Genius, Musixmatch (`quorum_factor=0.75`), offline downloaded lyrics, and YouTube Music lyrics fallback — automatically promoted to the top when title/artist matches are weak and annotated with the matched lyric line.
* **Removed "Top Song" card** (`SearchScreen`): removed the Top Result hero card (which lacked a 3-dot queue menu) so best matches sit cleanly at the top as standard rows with full 3-dot and long-press actions.

### 📚 Playlists Deduplication, Live Auto-Sync, Diagnostics, Full Backup/Restore & Quick Fix Undo
* **Three-way playlist deduplication & live auto-sync** (`PlaylistSyncLinkStore`, `PlaylistViewModel`, `SpotifyPlaylistImporter`, `SpotifyLikedSongsSync`): deduplicates Onyx local, YouTube Music mirrors, and Spotify playlists together (merging count-mismatched mirrors like 111 vs 110, truncated 10-track `"Playlist"` stubs, and renamed/duplicate copies via explicit links + track-overlap backtracking), fixes bare `"Spotify"` subtitles with accurate track counts & creation dates, removes side Play buttons from Library playlist cards, and tightens live auto-sync polling/resume checks to ~3–5 seconds.
* **Fixed false "Now Playing" Library playlist badge** (`PlaylistRecencyStore`, `MusicPlayer`, `PlaylistCards`): starting playback from Search, Home, Album, or Recognition immediately clears any active Library playlist highlight.
* **Playlist Diagnostic Export, Full Pre-Change Backup/Restore & Quick Fix with Persistent Undo** (`PlaylistDiagnosticAndFixManager`, `PlaylistDiagnosticSheet`, `SpotifyPlaylistWriter`, `PlaylistRepository`): export a full JSON diagnostic report of all playlists across Onyx, Spotify, and YouTube Music (tracks, lengths, images, per-service creation dates, duplicate groups, anomalies); export & deterministically import/restore a complete pre-change snapshot backup across Onyx + connected services; and run a safe Quick Fix planner backed by a persistent on-disk **Undo** button that reverts both local and remote changes.

### ✨ Performance, UX Polish & Always-On Display Reactivity
* **Smoother Library switching, faster playlist open & low-data playback** (`MainShell`, `PlaylistViewModel`, `PlaylistCover`, `PlaylistDetailScreen`, `NetworkMonitor`, `MusicPlayer`): pre-warms tabs gently, skips cross-blur multi-page jumps, moves heavy playlist reconciliation off-Main, downsamples cover thumbnails, defers prefetch warming on playlist open, tunes `DefaultLoadControl` buffers (`35s`/`90s`/`450ms` start), and adapts quality/preloading automatically on cellular/Data Saver connections.
* **Long-press = 3-dot menu everywhere & smooth marquee scrolling** (`AmbientAnimations.scrollMarquee`, `SearchScreen`, `PlaylistCards`, `PlaylistDetailScreen`, `AlbumDetailScreen`, `ArtistDetailScreen`, `FeedPlaylistDetailScreen`, `QueuePanel`, `GenresScreen`, `FullPlayer`, `FullPlayerLandscape`, `MiniPlayer`, `AlwaysOnDisplay`): holding any track or playlist opens the full action menu, and truncated song/artist/album/playlist titles scroll smoothly across the screen.
* **Centered permanent album header in Now Playing** (`FullPlayer`): removed `"NOW PLAYING"` text and the 10-second fade-out; the album name now stays permanently centered horizontally.
* **AOD audio reactivity fixed for all songs** (`MusicHapticsAnalyzer`, `FluidRhythmEngine`, `NativeProcessingAudioSink`, `ExclusiveUsbOutput`, `AmbientEdgeGlow`, `AlwaysOnDisplay`): double-precision Hi-Res/adaptive-decimation biquads, Float32 NaN/Inf immunity, PCM 8-bit & Big-Endian support, clamped >5s Bluetooth lead times, blended bass + vocal + full-spectrum visual pulse for acoustic/piano/quiet tracks, OLED luminance lifting for dark/monochrome album art, and Cast/Atmos harmonic fallback.

### 🎧 Screen-Share Song Detection & Non-Intrusive Updates
* **Upgraded Screen-Share Song Detection + `"Detected Songs"` playlist** (`ScreenAudioRecognitionService`, `ScreenAudioRecognitionManager`, `MusicRecognitionViewModel`, `MusicRecognitionButton`, `MainActivity`, `PlaylistRepository`): live notification updates (`Listening…` → `Searching…` → `Found: Title – Artist`), tapping the notification opens Onyx's detection popup and stops screen sharing immediately, strict 30-second automatic stop timer, quick **Add to Liked Songs** and **Confirm Match ("That's right")** buttons on all detection modes (Mic, Screen/BT, Lyrics), and a dedicated `"Detected Songs"` playlist that records tracks ONLY when liked or confirmed.
* **No more intrusive OS/biometric update popups outside Onyx** (`AppUpdateManager`, `OnyxAutoUpdateJobService`, `AppUpdateDialog`, `SettingsScreen`): background jobs now strictly download, verify, and stage APKs silently without ever invoking `PackageInstaller` or Android's fingerprint popup while using other apps; Android authentication only starts when you open Onyx and explicitly tap **Finalize Update**.

### ✅ Verification
* Added `V148OverhaulRegressionTest` covering cross-service deduplication (`111 vs 110`, 10-track `"Playlist"` stubs), stylized artist liked markers, Search clearing Library active playlist highlight, AOD NaN immunity / mid-band reactivity / long BT lead-time clamping / OLED dark-art luminance lifting, 30s screen-share auto-stop, and non-intrusive background updater rules; full unit suite green (**1,389 tests, 0 failures**).

## [1.4.7] - 2026-12-03

### 🎯 Wrong-Song Playback & Heart State Fixed Across New and Existing Queues
* **Track-scoped videoId trust memory** (`BeatMatchVerifier`, `MusicPlayer`): stored-id metadata verdicts are now scoped strictly to `(videoId, trackKey)` instead of bare `videoId`, so a valid ID from Song A can never bypass verification when Song B in a playlist was poisoned with Song A's ID — and legacy `v1.4.6` bare-ID entries are bypassed automatically.
* **Synchronous `/player` title & artist verification before 0:00** (`YouTubeAudioStream`, `StreamCache`, `InnerTubeMusicApiStreamResolver`, `InnerTubeXStreamExtractor`, `YouTubeStreamExtractor`, `MusicPlayer`): every YouTube stream now carries its authoritative `resolvedTitle` and `resolvedArtist` straight from YouTube's player response / extractor (zero extra latency), rejecting remixes, piano covers, and wrong songs even when a playlist row already persisted a poisoned duration or `fetchSongDetails` timed out.
* **Fast `ANDROID_VR` metadata lookup & safe `oEmbed` parsing** (`InnerTubeMusicApi.fetchSongDetails`): checks direct `ANDROID_VR /player` before signed-in `WEB_REMIX` and guards `oEmbed` dash splitting so `"Song - Piano Version"` or `"Song - Remix"` is never misparsed.
* **Brand-new queue healing & cache isolation** (`MusicPlayer.startResolvedQueuePlayback`, `resolveTrackAudioStream`, `findPreparedStreamFor`, `ResolvingDataSource`): fixed brand-new queues keeping poisoned `videoId`s on `MediaItem` after rematching, isolated `resolutionRequests` and lossless `preparedStreams` keys by normalized `(title, artist)` so two songs sharing a poisoned `videoId` never collide, and added background `videoId` healing when Lossless wins so heart state, synced lyrics, canvas, and saved playlists repair cleanly in place.
* **Stricter Lossless catalog matching & DASH beat verification** (`LosslessMusicApi`, `MusicPlayer.extractDirectDashAudioUrl`): blocked single-word artist false positives (e.g. `"Lisa"` matching `"Lisa Ono"`, `"Future"` matching `"Odd Future"`), enforced per-word title fidelity (preventing short-word/digit swaps and English transliteration collisions), caught version tags inside credit brackets (`"(with Piano)"`, `"(feat. X Remix)"`), unconditionally rejected unlabeled DJ/remix brackets even at identical runtimes, filtered the fake `210s` placeholder duration, and wired `file://...mpd` DASH manifests into background multi-band spectral + onset beat verification.
* **Consistent Liked Songs heart state** (`LikedSongsManager`, `SpotifyLikedSongsSync`): normalized harmless YouTube display suffixes (`(Official 4K Music Video)`, `- Single`, `(From "...")`) without dropping real take markers so genuine studio tracks reliably light up hearted while remixes/covers stay unhearted.

### 🚗 Tesla & Bluetooth AVRCP Media Controls + Quiet Startup
* **No more "Not Paused + Frozen Progress Bar" on Tesla** (`MusicPlaybackServiceSession`, `MusicPlaybackService`): a paused player never emits `PlaybackStateCompat.STATE_BUFFERING` (which Android Bluetooth AVRCP maps to `PlayStatus.PLAYING` with `0x` speed), prolonged silent buffering drops to `STATE_PAUSED` after 2.2s until live PCM renders, `KEYCODE_MEDIA_PLAY_PAUSE` checks `isPlaying` instead of stale `isBuffering`, and external Play commands force-republish authoritative state after verification.
* **No more `0:00` replay jump or ghost playback from other apps** (`MusicPlayer.playerDelegate`, `resume`, `requestMediaAudioFocus`, `MusicPlayerQueue.takeOverPlayback`): restored session positions and resume seeks stamp `lastSeekTargetMs` before `setMediaItems`/`seekTo` so `onMediaItemTransition` never rewinds to `0:00`, external controllers never silently stall on zero phone volume, and refused audio focus pauses cleanly instead of desyncing Tesla from the app.
* **No unprompted update ownership popup on app open** (`MainActivity`): removed the automatic `claimSilentUpdateOwnership` launch on `onCreate` so install prompts only appear when a staged update is actually ready.

### ✅ Verification
* New `v147` regression suite covering track-scoped trust memory, `StreamCache` metadata round-trips, single-word artist / strict word / credit-bracket / DJ-bracket Lossless guards, heart-state suffix normalization, and Tesla AVRCP state truth; full unit suite green (**1,380 tests, 0 failures**).

## [1.4.6] - 2026-12-02

### 🎯 Wrong-Song Fix for Pre-Existing Queues
* **Stored videoIds must re-prove their identity before they may play** (`MusicPlayer.storedVideoIdStillDescribesTrack`, `TextMatch.isAcceptedPlaybackMatch`): a queue or playlist saved before audio verification existed carried whatever videoId it had — so playing from an *old* queue could still replay a remix or a completely different song even though fresh library plays resolved correctly. Every stored id now has to pass the exact title/artist/runtime gate fresh playback search uses, judged against freshly fetched YouTube catalog metadata, before it wins.
* **Poisoned ids heal in place — the queue is never cleared** (`resolveRematchedYoutubeStream`, `learnQueueVideoId`): on a metadata mismatch the stored id is discarded, the track rematches through the strict search path, and the queue item (plus its pinned playlist copy) is rewritten with the verified id right where it sits. Queue order, position and history stay intact.
* **Trust memory now survives restarts** (`BeatMatchVerifier` → playback prefs): audio verdicts (confirmed/rejected videoIds), cached reference previews and stored-id metadata verdicts are written through to disk, so an id proven wrong once is never re-trusted after an app restart — the old-queue correction sticks permanently instead of being re-learned every launch, and background beat verification finds its reference preview immediately.
* **One shared catalog gate** (`TextMatch.isCatalogCandidate` / `isAcceptedPlaybackMatch`): playback search, download search and stored-id validation now run a single identical acceptance gate, so what search may pick and what a stored id may keep can never drift apart.
* Fail-open by design: if catalog metadata cannot be fetched (offline, timeout), playback proceeds and the background audio verification remains the backstop — the fix never adds a failure mode to starting a song.

### ✅ Verification
* New `v146` regression suite covering remix / same-artist / shifted-runtime / cover-channel / album-take metadata rejection, the restart round-trip of the trust memory, corrupt-memory fail-safety and write-through persistence; full unit suite green.

## [1.4.5] - 2026-12-02

### 🎯 Right Song, Every Time
* **Strict title / remix / duration matching across every resolver** (`TextMatch`, `InnerTubeMusicApi*`, `LosslessMusicApi`, `LinkPlaybackResolver`, `InnerTubeMusicApiStreamResolver`): a remix, cover, sped-up, nightcore or same-artist-different-song result is rejected instead of being played — the candidate has to be the *take* you asked for, whatever service it originally came from.
* **Multi-band spectral + onset audio verification** (`BeatMatchVerifier`, `AudioEnvelopeReader`): candidates are checked against the wanted audio in the background and only pass at a ~99.5 % match, so a wrong stream never wins the race for playback.
* **videoId pinning, overnight resume and stream re-verification** (`MusicPlayer`, `MusicPlayerQueue`, `PlayerViewModel`): the selected video identity is pinned for the whole session, and a swapped or expired stream is re-verified before it keeps playing.
* **No more phantom playlist songs** (`YtMusicLibraryManager.addTrack`): a track with no YouTube identity is never resolved by a fuzzy InnerTube guess any more — a wrong guess used to land in your real YouTube Music playlist and then get synced straight back into Onyx as a song you never added. Duplicate detection now also reports "not added" instead of a false success.

### 🔊 Bluetooth & Network Handoff
* **Exact active-device routing on Android 13+** plus BLE headset/speaker/broadcast and A2DP device callbacks (`AudioOutputRouteMonitor`), so switching between two connected Bluetooth sinks — or waking a sink out of sniff mode — is picked up immediately instead of leaving playback on the old route.
* **Wi-Fi ↔ mobile handoff no longer drops the route** (`NetworkMonitor`): losing the default network now re-reads the real active route rather than emitting an empty one, and regaining it re-publishes immediately.
* **AVRCP drift resync tuning + resync verification** (`MusicPlaybackService`): a Bluetooth progress bar that runs ahead of the real playhead is corrected without spamming resyncs, and an external Play command is re-verified at 1.1 s / 2 s so a car head unit never keeps counting up while audio is stalled.

### ⬆️ Updater & AOD Quality of Life
* **Deferred update prompt** (`MainActivity`, `AppUpdateManager`): Android's install permission dialog only appears when you next open Onyx, instead of popping up over your screen at any moment and interrupting whatever you are doing.
* **New "AOD quick toggles" setting** (`SettingsPreferences`, `AmbienceSettings`, `SettingsScreen`): switch off the on-screen style cycler and the Lyrics On/Off pills inside the always-on display so it stays locked to your saved defaults — cleaner and consistent.

### ✅ Verification
* New `v145` regression suite (15 tests) covering wrong-song/remix rejection, audio-verification sizing, the deferred update prompt and the AOD toggle; full unit suite re-baselined and green.

## [1.3.5] - 2026-11-30

### ✨ Added
* **Continue Playing from Any Synced App Directly Inside Onyx Music (`ExternalPlaybackHandoffManager`, `ContinueFromAppsSection`, `QueuePanel`):**
  * Pick up playback seamlessly from **Spotify** (live cross-device `/v1/me/player` + `/v1/me/player/queue` + `/v1/me/player/recently-played` across Phone, Desktop, Web, Tesla, TV), **YouTube Music** (live `MediaController` + synced `FEmusic_history` + `/next` Up Next radio), **Apple Music / TIDAL / Amazon Music / SoundCloud / Plexamp / Poweramp / etc.** (live `MediaController` state + `controller.queue` + rolling session history + Room scrobble history), and **Last.fm** directly inside Onyx Music.
  * Automatically pauses the external app on handoff, builds a full native Onyx queue (`[previously played songs…] + [current song at exact live timestamp] + [upcoming queue…]`), seeds `PlayJournal` so pressing **Back / Previous** steps straight through previously played tracks, and saves the session into Queue History.
  * Upgraded **QueuePanel** with clear **`Previously played (N)`**, **`Now playing`**, and **`Up next (M)`** dividers (preserving 100% drag-and-drop reorder compatibility), subtle dimming on already-played rows, a 1-song prior peek on open, a 1-tap **`N played`** header toggle pill, and a **"Continue from synced apps"** section inside **Recent queues**.
  * Fixed `FeedViewModel.playPreviewQueue` to pass `isQueueReplay = true` so replaying queues from Home also populates Back history.

### 🛠️ Fixed
* **Auto-Update `"The source file doesn't exist."` & Stuck Update Popup Fix (`AppUpdateManager`, `AppUpdateDialog`):**
  * Fixed the critical `v1.3.3` staging bug where `cleanupOldStagedApks()` matched `onyx_dl_tmp_*` and deleted the freshly downloaded temporary APK right before `renameTo` / `copyTo` — causing Kotlin's `NoSuchFileException("The source file doesn't exist.")`. Cleanup now runs strictly **after** atomic staging verification.
  * Fixed the stuck update dialog where overflowing content hid `"Later"` and failed downloads could re-open a dismissed popup: added an explicit top-right **Close (`X`)** button, scrollable dialog body keeping action buttons always visible, explicit `BackHandler` + `dismissOnBackPress = true`, a **Copy error** button on failures, and a `dialogDismissedByUser` guard so dismissed popups stay dismissed.
  * Hardened `AppUpdateManager.selectBestAsset()` so phones never accidentally select Quest VR or wrong-ABI APKs when multi-platform artifacts are attached to a release.
* **Unified Always-On Display (AOD), Hardware-Matched Curved Edge Lighting & Strict Quick Double-Tap Exit (`AmbientEdgeGlow`, `AlwaysOnDisplay`, `PlayerHost`, `FullPlayer`, `AmbienceSettings`):**
  * Removed the Half AOD vs Full AOD split and unified everything into one crisp **Always-On Display (AOD)** accessible in 1 tap from the open music player (displaying cleanly right on top of the player).
  * Rebuilt `AmbientEdgeGlow` using Android 12+ physical screen corner radii (`WindowInsets.getRoundedCorner`) and a continuous `PathMeasure` rounded-rectangle perimeter:
    * **Zero corner overlap & zero misaligned corner seam** across Lumn Glow (concentric hardware-matched rings), Smooth Curve (`EvenOdd` continuous silk ribbon), Aurora Silk, and **Edge EQ Beat Bars** (bars now curve smoothly along all 4 physical rounded corners along exact inward normals with automatic corner convergence anti-overlap).
  * Replaced the loose 3-second two-tap exit and instant Back exit with **full sticky immersive lock** (`FLAG_KEEP_SCREEN_ON`, hidden system bars, Back consumed) and a **strict quick double-tap** (`<= 250 ms` within `56 dp`) so slow taps or stray touches never exit AOD or switch apps.
  * Polished AOD layout with a 3-line animated synced lyrics window (`previous / active / next`), subtle accent progress bar with timestamps, a quick **Lyrics On/Off** pill beside the visualizer switcher, and more generous spacing around playback controls.

### ⚡ Performance & Snappiness
* **Instant Playlist Bootup & App-Wide Snappiness:**
  * Shared `MainShell`'s already-hydrated `PlaylistViewModel` with `PlaylistDetailScreen` (frame-1 local opens with zero reload storm), removed unconditional `LifecycleResumeEffect` reloads on Library & Feed playlist back-navigation, wired `primeMetadataHint()` from playlist cards, moved Room JSON decoding & unified likes merging off the Main thread, switched `downloadedCount` to SQL `COUNT(*)`, and filtered before sorting in `playlistTrackDisplayIndices`.
  * Accelerated Spotify & YouTube Music playlists: frame-1 `sp_liked` display from cached `SpotifyLikedSongsSync.likedTracks`, parallel Spotify token + clientToken fetch, 4-way parallel Pathfinder pagination, capped background count hydration (eliminating 429 storms), authenticated-first YT private playlist browse, true first-hit-wins RD/Mix race, `O(N)` incremental continuation dedupe, and cached disk reads in `YtMusicLibraryManager`.
  * Eliminated default release-build `FlightRecorder` / `AutoBugDetector` per-touch view-tree walks & 20-regex HTTP redaction overhead, staggered startup subsystems, isolated Coil's `OkHttpClient` from the main API dispatcher/cache, raised main OkHttp concurrency (`64` total / `16` per host), stopped `ArtworkImage` from double-downloading 1200px art on 52dp rows, fixed blocking Tidal calls, made `warmLikelyPlays` concurrent, added 10-minute LRU caches for Albums & Artists, moved `LocalOfflineRepository` / `LocalMusicLibrary` / `MusicPlayerSession` commits off Main, debounced `PreviewQueueRepository` disk flushes, and eliminated per-frame `Path()` allocations in `FeedScreen`.

### 📦 Multi-Platform Release Matrix Restored
* Shipped the full multi-device release matrix again: **Universal Android**, **`arm64-v8a`**, **`armeabi-v7a`**, **`x86_64`** (Windows WSA / Linux Waydroid / ChromeOS), **`x86`**, **Meta Quest 3 / Horizon OS VR (`Onyx-Quest3-1.3.5.apk`)**, **Android 7–9 Legacy (`minSdk 24`)**, **vivo OriginOS**, plus verified **`SHA256SUMS.txt`**.

## [1.3.4] - 2026-11-30

### 🛠️ Fixed
* **Tesla / Bluetooth AVRCP Play & Audio Resume Fix:**
  * Fixed the Tesla Bluetooth bug where pressing **Play** on the Tesla caused the car's progress bar to advance while Onyx Music stayed stuck with zero audio.
  * `MusicPlaybackService.onPlay()` now immediately promotes to foreground before resuming (preventing Android 12–17 background throttling when the phone screen is off), consumes both `ACTION_DOWN` and `ACTION_UP` media button events cleanly, and runs an AVRCP state/drift verifier so Tesla's progress bar stays 100% locked to real audio rendering (never publishing `STATE_PLAYING` with `speed > 0` while buffering, errored, or stalled).
  * `MusicPlayer.resume()` now handles external Bluetooth/car Play cleanly (bypassing silent zero-volume blocks on Bluetooth A2DP, requesting AudioFocus synchronously before `player.play()`, clearing stale unplugged USB DAC routes, re-resolving remote streams paused past expiry windows, and re-anchoring `AudioTrack` via a clean same-position seek whenever the audio output route changed while paused).
* **Replay Queue Back Arrow Fix (Navigate Back Through Earlier Songs in Any Replayed Queue):**
  * Fixed replaying a saved/recent queue (or resuming after an app restart / Undo Queue Switch) where pressing the **Back / Previous** arrow refused to step back to songs that were already played before the stopping point.
  * `MusicPlayer` now seeds `PlayJournal` with every track preceding the stopping point in exact chronological play order (both shuffled and linear), falls back through ExoPlayer's active shuffle order before restarting at `0:00`, uses `settleSeekPosition()` so fast double-tap Previous works immediately after `seekTo(0)`, and flushes the latest stopping point + shuffle order into `PreviewQueueRepository` on pause and queue growth.
* **Screen & Bluetooth Audio Song Detector Overhaul + Faster Microphone Song Detection:**
  * Fixed every root cause that caused Screen / Bluetooth audio recognition (`AudioPlaybackCapture`) to capture silence on Android 14–17 / Samsung One UI:
    * Added `FOREGROUND_SERVICE_MICROPHONE` alongside `FOREGROUND_SERVICE_MEDIA_PROJECTION` on `ScreenAudioRecognitionService` so Android 14–17 stops muting `AudioRecord` to all-zeros the instant you switch to TikTok, Reels, Shorts, or YouTube.
    * Passed `MediaProjectionConfig.createConfigForDefaultDisplay()` on Android 14+ so the system capture prompt grants full-screen audio instead of defaulting to a single app.
    * Switched capture format priority to native AudioFlinger **48 kHz stereo → 44.1 kHz stereo → 48 kHz mono → 44.1 kHz mono → 16 kHz mono** with live stereo-to-mono downmixing (`PcmResampler.stereoToMono`), non-blocking reads, automatic format cycling if the HAL returns silence while system music is active, and fast MediaSession fallback for DRM-blocked apps.
    * Reopening the recognition button while Screen/BT detection is active or just found a track now opens straight to the **Screen / BT** tab.
  * Sped up both Microphone and Screen song detection: pre-warms TLS/DNS to Shazam the instant listening starts (`RecognitionClient.warmConnection()`), switches mic streaming to 50 ms chunks, tightens `MIN_INTERVAL_MS` (`400 ms → 150 ms`), fires the first Shazam probe at **1.6s** (with overlapping probes at `1.6s, 2.8s, 4.2s, 6.0s, 8.2s`), and caps server `retryMs` delays.
* **YouTube, YouTube Music & Spotify Full Data Imports Now Immediately Update Scrobble Count & Statistics:**
  * Fixed Google Takeout `watch-history.html` parsing where trailing whitespace/newlines before `</div>` caused `textNodes().lastOrNull()` to return blank and skip 100% of Takeout HTML rows; added reverse non-blank date scanning, broader timezone parsing (`MST`, `GMT-07:00`, `\u202F`), `products: ["YouTube Music"]` detection, standalone `MyActivity.json` streaming support, and multi-object JSON array detection.
  * Wrapped large batch Room imports in atomic 2,500-row `@Transaction` commits (`commitImportChunk`) with `.conflate()` flow observation, queued sequential file imports instead of cancelling an in-progress import when picking another file, and added streaming fallback if seekable ZIP returns 0 items.
  * Updated `HomeViewModel` so the main Home / Stats **Scrobbles, Tracks, Artists, Albums** card and charts (**Most Played, 7 Days, 30 Days, Top Artists, Top Albums, Recent**) immediately merge and display unified multi-platform music totals (Spotify + YouTube Music + Last.fm + Onyx) even when signed into Last.fm, while keeping non-music YouTube videos strictly separated in the **Videos** tab.

## [1.3.3] - 2026-11-29

### 🛠️ Fixed (Updater Overhaul — Reliable Manual Updates & True Background Auto-Updates)
* **Removed Broken DEX Hot-Swap Bootstrap (`v1.3.0` Crash / Force-Stop / Not-Updated Fix):**
  * Removed `OnyxShellComponentFactory` / `OnyxPayloadClassLoader` and `MainShellActivity.getTheme()` / `LastWaveApplication.getResources()` payload overrides that conflicted with Android 14–17 Safer Dynamic Code Loading, R8 resource ID tables, and persistent `NotificationListenerService` restarts (which caused `v1.3.0` to break until Force Stop and roll right back to `v1.3.0`).
  * Bumped `SHELL_VERSION = 2` (`<!-- onyx-shell: 2 -->`) so existing `v1.3.0` installations automatically bypass the old broken hot-swap path and use standard Android APK updates, and automatically cleaned up any leftover `filesDir/onyx_runtime` files on startup.
* **Restored Normal, Rock-Solid Manual Updates (Samsung/Android Installer Prompt):**
  * Tapping **Update now** / **Install update** downloads the signed APK into persistent `filesDir/updates/` (never evicted by Android while granting permission), verifies its RSA-4096 signing certificate against the installed app, and opens the normal Android/Samsung install prompt via `PackageInstaller.Session` (`USER_ACTION_REQUIRED` + `setRequestUpdateOwnership(true)`) with an automatic **4.5-second watchdog fallback** to standard `FileProvider` `Intent.ACTION_VIEW` so manual installs NEVER fail.
  * Returning from Android's `"Allow from this source"` toggle now automatically resumes installing the update without re-downloading.
* **True Background Auto-Updater (`OnyxAutoUpdateJobService`) — Default ON & Runs Even When App Is Closed:**
  * Added an Android SDK built-in `JobScheduler` service (`OnyxAutoUpdateJobService`) running periodically every **15 minutes** on any network connection — even when Onyx Music is closed — with ETag caching plus a GitHub `/releases/latest` HTML redirect fallback (immune to GitHub's 60/hr API rate limit).
  * Pre-downloads & cryptographically verifies new APKs silently in the background, commits silently via `USER_ACTION_NOT_REQUIRED` when idle/backgrounded (`MainShellActivity.onStop()` or `JobService`) once installer ownership is granted, or posts a single clean 1-tap ready notification if OS/Samsung confirmation is required.
  * Enabled **by default** (`autoInstallUpdates = true`) unless manually turned off; toggling **Automatic Background Updates** back ON immediately clears throttles/dismissals, re-schedules `JobScheduler`, and starts checking & updating in the background right away.

## [1.3.2] - 2026-11-29

### 🔒 Security & Code Hygiene
* **Removed Hardcoded Upstream Tidal Public Embed Token (Fixes GitGuardian Secret Alert):**
  * Removed the legacy revoked Tidal embed token originally introduced in upstream commit `31230ec3` (`2026-09-26 16:07:36 UTC`) from `TidalCanvas.kt` and `ArtworkRepository.kt`.
  * Gated Tidal canvas and artwork lookups behind an optional runtime token (`TidalCanvas.activeTokenOrNull()`) with zero hardcoded credentials anywhere in the codebase (eliminating both secret-scanner alerts and dead unauthenticated HTTP 401 requests).

### ✨ What's New
* **Multi-Source Catalog Search (40–80+ Playlists & Richer Songs, Albums, and Artists):**
  * Fixed `InnerTubeMusicApi.searchPlaylists()` — previously restricted to YouTube Music's ~5 Featured Playlists (`Eg-KAQwIABAAGAAgACgB`) — to fan out **in parallel** across **YouTube Music Community Playlists** (with automatic continuation page), **YouTube Music Featured Playlists**, and **YouTube Web Playlists** (`playlistRenderer` + modern `lockupViewModel` parsing).
  * Added `MultiSourceCatalogSearch` querying **Deezer** (public catalog + instant single-request `dz_<id>` playlist loading), **Spotify** (when connected, with HTTP 429 backoff), and **Apple Music / iTunes** (albums + HD artwork) in parallel alongside YouTube Music and Local library across Playlists, Tracks, Albums, and Artists, interleaved and deduplicated fairly.
* **Multi-File Simultaneous History Import:**
  * Upgraded file pickers in **Listening Stats → Sync Hub** and **Scrobbler Settings** to `ActivityResultContracts.OpenMultipleDocuments()` and added Android `ACTION_SEND_MULTIPLE` share-intent support in `MainActivity` so you can select and import multiple Spotify ZIPs, Google Takeout YouTube/YT Music archives, Last.fm/ListenBrainz/CSV/JSON exports all in one batch.
  * `UniversalHistorySyncManager.importFromUris()` reports live `"File X/N"` progress, isolates per-file errors, runs a single convergent `ALL_SAFE_OVERLAPS` duplicate cleanup at the end, and summarizes Music / Video / Podcast totals via banner & Toast.
* **Dedicated `Videos` Stats Tab & Strict YouTube Music vs Normal YouTube Video Separation:**
  * Hardened `MediaCategoryClassifier` so regular YouTube non-music videos (reviews, unboxings, tutorials, gaming, vlogs, commentary, clips, Shorts, tech videos with loose words like `"audio"` or `"cover"`) NEVER pollute Music stats — only genuine YouTube Music plays, Official Music Videos, `- Topic` / `VEVO` uploads, and verified music-artist songs count toward Music.
  * Added a dedicated **Videos** tab (`Music | Videos | Podcasts & Other | All`) in both **Listening Stats / Insights** and **Scrobble History**, complete with video-tailored metrics (**Watch Time**, **Videos Watched**, **Top Videos**, **Top Channels**, **Watching by source app**, **Watch timeline**, **Watch habits**, and **Watch concentration**).
  * Added an automatic one-time upgrade migration (`reclassifyYouTubeVideoCategories()`) that cleanly moves previously imported normal YouTube videos out of Music stats into the new **Videos** tab without overwriting future manual user overrides.

### ⚡ Performance
* **Near-Instant Playlist Loading (Eliminated ~15-Second Delay):**
  * Fixed a double-load race in `FeedPlaylistDetailScreen` where `LifecycleResumeEffect` immediately cancelled the opening `LaunchedEffect` and force-reloaded every playlist on frame 1.
  * Added `FeedPlaylistDetailViewModel.primeMetadataHint()` from Search results for instant 0 ms header paint, raced anonymous `browseRoot` + `fetchPlaylistViaNext` in parallel with tight call timeouts for `RDCLAK`/public YouTube playlists, streamed Spotify Page 1 immediately via `onPageLoaded` in `SpotifyPlaylistImporter` (capping eager YTM pre-matching to the first 6 tracks instead of blocking on 100+ tracks), and raised resolved playlist cache TTL to 5 minutes.
  * Maintained `SHELL_VERSION = 1` + `<!-- onyx-shell: 1 -->` with zero `AndroidManifest.xml` changes so `v1.3.0`/`v1.3.1` devices hot-swap to `v1.3.2` silently inside the Shell with **zero Samsung UI prompts**.

## [1.3.1] - 2026-11-29

### 🛠️ Fixed (From On-Device Error Log & User Feedback)
* **Single-Pass Convergent Duplicate Cleanup (`0` Leftovers!) + All-Time Broken 1–15s Doubles + Auto-Clean After Imports:**
  * Fixed the exact root cause behind "Clear Duplicates shrinks step-by-step instead of going straight to 0": removed the bogus `endA - startB` collision in `ScrobbleDeduplicator` (which could falsely match a back-to-back replay starting right when Play #1 ended), added **Phase 0 broken rapid-double collapsing (`<= 15s`, e.g., 1–4s glitches, even all-time & same-origin!)**, and wrapped `planDeduplication()` in a bounded fixed-point convergence loop so **1 click ALWAYS cleans all the way to `0`** while keeping every legitimate back-to-back replay 100% safe!
  * Added a dedicated **"Broken Rapid Doubles Only (<= 15s, All-Time)"** scope alongside the new default **"Smart All-Time Cleanup (Recommended)"**, **"Cross-Source + Broken <=15s Doubles"**, and **"Since Onyx Installed Only"**.
  * Wired **automatic post-import duplicate cleanup** into `UniversalHistorySyncManager` for every Spotify ZIP/JSON, YouTube / YT Music Takeout, Google Drive stream, Last.fm, ListenBrainz, and recent history import — automatically reporting `"Imported X plays · auto-cleaned Y duplicates"`.
* **Sticky Live Progress & Unmistakable Completion Feedback Across Deep Settings:**
  * Pinned live progress spinners and green-check completion banners to the **top** of **Scrobbler Settings**, **Listening Stats / Insights**, **Storage**, and **Settings** (outside scrollable lists so status is ALWAYS visible no matter how far down you scrolled!) plus clear completion Android Toasts on Clean Duplicates, Reset History, Imports/Exports, Queue Flush, Loved Track Sync, Cache Clear, Backups/Restores, Debug Bundles, and Manual Update Checks.
* **Eliminated Spotify HTTP 429 & YouTube Music Polling Storms (Proved from Device Debug Bundle):**
  * Fixed the 20s full-library Spotify poll storm (`1,669` Pathfinder calls + `93x HTTP 429` + `8x` recently-played `429` in 8 minutes): added an HTTP 429 `Retry-After` backoff circuit breaker in `SpotifyPlaylistImporter` & `UniversalHistorySyncManager`, 15-minute playlist track-count caching, a **1-call `fetchLikedSongsHeadSnapshot()`** check so background/resume polls skip multi-page pagination whenever nothing changed, a 15s resume cooldown, and a polite 3-minute foreground heartbeat.
  * Fixed the 8s/30s YouTube Music `/youtubei/v1/browse` storm (`247` browse calls in 8 minutes): raised `YtMusicLibraryManager` foreground cadence to 2 minutes (with 20s resume cooldown) and added a 90s remote `VLLM` pull cooldown in `YtLikedSongsSync` while keeping local heart/unlike pushes instant.
* **Stopped Tidal 401 & Spotify Web Playback SDK Auth Error Loops:**
  * Added a shared 6-hour 401/403 `TidalApiCircuitBreaker` across `ArtworkRepository` and `TidalCanvas` (eliminating `43x HTTP 401` storms against Tidal's revoked public embed token and speeding up cover-art fallbacks).
  * Added `SpotifyAuthRepository.invalidatePersonalToken()` and consecutive auth-error protection in `MutedWebPlaybackReceiver` so the offscreen Web Playback SDK refreshes once on a stale token and cleanly pauses instead of spamming `authentication_error` every hour (`40x` in logs).
* **Cleaner Diagnostics, Zero False Doze ANRs & Cross-Platform Debug ZIPs:**
  * Fixed `AnrWatchdog` to skip background/App-Freezer sleep (`!AppVisibility.isVisible`) and ignore idle `MessageQueue.nativePollOnce` stacks (eliminating false 6s–22s Doze ANR crash reports).
  * Updated `AutoBugDetector` to ignore normal Coil `IOException: Canceled` image scroll cancellations and generic Compose root `AndroidViewsHandler` / `TextureView` taps while still catching real HTTP 429/5xx storms, rage taps, playback stalls, and runtime errors.
  * Sanitized `:` characters out of crash filenames (`CrashRecorder`) and ZIP entries (`DebugBundleExporter`) so exported debug `.zip` bundles extract cleanly on Windows too.
* **Zero-Prompt Shell Hot-Swap Auto-Update (`SHELL_VERSION = 1` Maintained):**
  * Tightened `OnyxShellBridge.enforceReadOnly()` to POSIX `0400` (strictest Android 14–17 Safer DCL owner-read-only compliance) while keeping `SHELL_VERSION = 1` + `<!-- onyx-shell: 1 -->` so **v1.3.0** auto-updates to **v1.3.1** silently inside the Shell with **ZERO Samsung UI prompts**!
  * Kept automatic Shell hot-swap enabled by default and added an optional **"APK Installer"** secondary button in `AppUpdateDialog` only if you ever manually want to install via Android/Samsung's system installer.

## [1.3.0] - 2026-11-29

### ✨ What's New
* **MiniMuse-Style Evergreen Shell + Zero-Prompt Hot-Swappable App Auto-Updater (`SHELL_VERSION = 1`):**
  * Added a pure-Java evergreen Android Shell bootstrap (`OnyxShellComponentFactory`, `OnyxPayloadClassLoader`, `OnyxShellBridge`) registered via Android's public `AppComponentFactory.instantiateClassLoader` API (Android 10+ / API 29+).
  * Routine GitHub releases (or custom feed releases signed with your release key — even a completely different app!) now download in the background, verify their **RSA-4096 signing certificate** against the installed Shell via `GET_SIGNING_CERTIFICATES`, lock strictly read-only (`chmod 0444`, Android 14+ DCL compliant), and hot-swap directly inside the Shell with **ZERO Samsung / Android PackageInstaller prompts**!
  * Only rare native Shell/Manifest upgrades explicitly declaring `<!-- onyx-shell: N -->` (`N > BuildConfig.SHELL_VERSION`) trigger an APK reinstall — matching MiniMuse's exact shell-vs-app update protocol.
  * Added automatic crash-loop boot watchdog (`MAX_BOOT_ATTEMPTS = 2` with SHA-256 quarantine & instant rollback to `previous/payload.apk` or bundled Shell), payload `Resources` wrapping with Shell-pinned SystemUI notification/icon resolution, and one-tap **Roll Back App Version** / **Reset to Bundled Shell App** controls in **Settings → About & Updates**.
* **Safe 1-to-1 Duplicate Cleanup Tool with Live Preview (`SafeDuplicateCleanupDialog`):**
  * Built a pure-Kotlin `ScrobbleDeduplicator` that uses **strict 1-to-1 closest-pair cross-origin matching** — if you played a song twice in a row on BOTH Onyx and Last.fm (4 raw rows), it reduces cleanly to **2 plays** (never 1!), and **pre-Onyx back-to-back replays from the same source are NEVER deleted**.
  * Added an interactive **"Preview & Clean Duplicate Plays…"** sheet in both **Stats → Sync Hub** and **Scrobbler Settings** with 3 safe scopes (**Cross-Source Doubles Only [Safest]**, **Since Onyx Installed Only**, and **Cross-Source + Rapid Glitch Doubles [< 30s]**), showing exact counts, source-pair breakdowns, and sample matched pairs before deleting a single row.
* **Danger Zone: Reset All Listening History + Clean All-Time Rebuild (`DangerResetHistoryDialog`):**
  * Added a double-confirmed (type `RESET`) **Reset All Listening History** control in **Scrobbler Settings → Danger Zone** and **Stats → Sync Hub** that wipes `scrobble_events`, `song_play_stats`, and sync cursors while keeping connected accounts, playlists, liked songs, downloads, settings, and auto-edit rules 100% safe — with a one-tap **"Reset & Re-Sync All-Time Last.fm"** flow and a clean 0-play state (no phantom plays synthesized from downloads).

### 🛠️ Fixed
* **Eliminated All Root Causes of Double-Logged Songs:**
  * Stopped the 15-minute background auto-sync from repeatedly polling YouTube Music's `FEmusic_history` endpoint (which lacks real timestamps and was re-importing Onyx listens with shifting synthetic `20:00` timestamps that bypassed deduplication), tagged manual `FEmusic_history` rows cleanly as `YouTube Music History`, and added legacy v1.2.x synthetic bucket detection so cleanup removes all old broken duplicates.
  * Broadened `ScrobbleSyncEngine.isDoubleScrobbleGuardActive` to pause outbound Last.fm pushes across **all** sources whenever an external NotificationListener scrobbler (official Last.fm app, Pano Scrobbler, etc.) is active, added a **Skip pushing Spotify plays to Last.fm** toggle (default ON to prevent doubling with Last.fm's built-in server-side Spotify scrobbling), and prevented `OnyxNotificationScrobblerService` from tracking echoes of tracks actively playing inside Onyx Music.
  * Replaced the 90s live dedup check with origin-aware start/mid/end alignment (`±120s` cross-origin, `<30s` same-origin glitch only) and tagged distinct pipeline origins (`onyx`, `lastfm_sync`, `lastfm_import`, `spotify_live`, `spotify_api`, `spotify_export`, `ytm_takeout`, `yt_takeout`, `ytm_synthetic`) while preserving clean app names in Stats.
* **Unfiltered YouTube / YouTube Music Takeout + Spotify Extended + Last.fm All-Time Import Accuracy:**
  * Added a low-memory **streaming JSON array parser** (`parseStreamingJsonArray`) so massive 50–250 MB unfiltered Google Takeout `watch-history.json` and Spotify Extended History files import smoothly without OOMing, explicitly routing YouTube Shorts to `Videos & Other` while promoting unfiltered YouTube songs by the user's known music artists (from Last.fm / Spotify / YT Music) to `Music`.
  * Upgraded `syncLastFmFullHistory()` with a single indexed `BatchImportSession` across all pages (eliminating repeated full-table reloads), `totalScrobbles` progress reporting, and 6-attempt backoff retries so full ALL-TIME Last.fm pulls preserve every legitimate back-to-back replay and show exact totals.

## [1.2.9] - 2026-11-29

### 🛠️ Fixed
* **Stopped Piano Remixes, Lo-Fi & Relaxing Covers Replacing Original Spotify Tracks + Beat/Onset Verification:**
  * Hardened `TextMatch`, `InnerTubeMusicApiStreamResolver`, and `LosslessMusicApi` to reject unmarked piano, lo-fi, relaxing, sleep, lullaby, tribute, music-box, and instrumental covers across titles, albums, and derivative channel/artist names (fixing compound terms like `lo-fi` and removing the bug where `candidate.artist` accidentally ignored cover markers).
  * Passed Spotify's authoritative `durationMs`, `isrc`, `spotifyId`, and `previewUrl` end-to-end (`SpotifyPlaylistImporter`, `FeedPlaylistDetailViewModel`, `LinkPlaybackResolver`, `MusicPlayer`) while tolerating extended intro/outro pauses on verified official artist uploads.
  * Added pause-tolerant, quality-invariant `BeatMatchVerifier` (sliding onset-envelope cross-correlation against Spotify's preview) running asynchronously with 0 ms startup overhead — if an unmarked remix slips past text matching, Onyx automatically rejects that video ID and swaps to the beat-matched original recording.
* **Immediate Live Sync for Spotify & YouTube Music:**
  * Upgraded `AppVisibility` with reactive `visibilityFlow` so switching back from Spotify or YouTube Music immediately refreshes playlists and likes (no more missed 15s polling windows), tightened foreground sync cadence to 20s, invalidated `FeedPlaylistDetailViewModel` caches automatically whenever any playlist track count changes, and added pull-to-refresh + `LifecycleResumeEffect` + header Refresh on `FeedPlaylistDetailScreen`.
* **Unified All-Source Liked Songs & True Red Heart Button Everywhere:**
  * Merged Onyx, Spotify, YouTube Music, and Local liked tracks into Onyx's single **Liked Songs** playlist under **Library → All** (hiding duplicate Spotify/YTM liked cards in `All` while keeping them under their respective filters) and stopped `YtLikedSongsSync` from dropping Spotify-sourced likes or partial continuation pages.
  * Fixed cross-service heart matching (`SpotifyTrackNormalizer` apostrophes like `Don't` → `dont`, joined `VEVO` channel splitting, collaborator-order invariance, and local-file canonical keys) and changed `PlayerLikeButton` to a vibrant true **Red (`#FF2442`)** heart.
* **Library Recent Bumping & Stale Playlist Deduplication (25-Song vs 70+ Song Fix):**
  * Added persisted `PlaylistRecencyStore` tracking last-played/modified timestamps and active playlist keys across Onyx, Spotify, and YouTube Music; unified **Library → Recent** sorting so playing any Spotify, YTM, or Onyx playlist immediately bumps it to the top and highlights the active live playlist card with animated wave bars.
  * Deduplicated stale static local Spotify snapshots against live synced Spotify playlists and stopped `FeedPlaylistDetailViewModel` / `SpotifyPlaylistImporter` from dropping unmatched Spotify tracks (preserving all 70+ songs with authoritative Spotify metadata).
* **Fixed `"Import failed: invalid block lengths"` on Official Spotify Extended History & Google Takeout Exports:**
  * Replaced Android `java.util.zip.ZipInputStream` with Apache Commons Compress random-access `ZipFile` (Central Directory jump skipping multi-GB non-music entries in 0 ms) and data-descriptor-safe `ZipArchiveInputStream` plus `.tgz`/`.tar.gz`/`.gz`, nested `.zip`, and per-entry fault isolation.
  * Registered direct **"Send / Share to Onyx"** (`ACTION_SEND` / `ACTION_VIEW`) for `.zip`, `.tgz`, `.gz`, `.json`, `.csv`, `.html`, and `drive.google.com` links.
* **Cleaned Up Already-Granted Inline Permission Redirects:**
  * Hid granted Notification Access cards in Scrobbler Settings, granted Zero-Tap Update setup banners in About & Update Dialog, and added `ON_RESUME` permission refreshes for Battery Optimization and Contacts prompts.

### ✨ What's New
* **Add Songs Directly to Spotify Playlists from Onyx:**
  * Added `SpotifyPlaylistWriter` (Pathfinder v2 `addToPlaylist` / `addToLibrary` / `removeFromLibrary` with live web-player mutation hash discovery + REST Web API fallback) wired directly into Onyx's global **Add to Playlist** sheet (`PlayerViewModel` + `AddToPlaylistDialog`) with instant track-count updates and recency bumping.
* **On-Screen / Bluetooth Internal Audio Song Detector (`Screen / BT` Mode):**
  * Added `ScreenAudioRecognitionService` (`AudioPlaybackCapture` on Android 10+, excluding Onyx's own UID) so you can identify music playing on TikTok, Instagram Reels, YouTube Shorts, or any app on your screen — even when sound only plays through Bluetooth headphones — with a 60s wait window, `MediaSession` DRM fallback, **[Detect Again] / [Stop]** controls, and heads-up **[Play in Onyx]** match notifications.
* **Zero-Download Google Drive Cloud Streaming Imports:**
  * Added `GoogleDriveStreamImporter` and **"Import from Google Drive (No Download)"** in Stats & Scrobbler Settings supporting both signed-in Google Drive SAF streaming and direct `drive.google.com` link streaming (handling large-file confirmation forms) without writing multi-hundred-MB archives to local storage.
* **Dedicated 24/7 Permissions & System Access Hub (`Settings → Permissions & System Access`):**
  * Centralized live status and 1-tap management for Notification Access, Unrestricted Battery, Unknown Apps / Silent Updates, Notifications, Microphone, Local Audio, and Contacts.
* **Developer Options, Full Action Flight Recorder & Auto-Bug Detector (`Settings → Developer Options`):**
  * Added `FlightRecorder` capturing every tap, swipe, key press, screen navigation, playback event, background sync, network response, and error (with automatic secret/token/cookie/email redaction via `DiagnosticsRedactor`), real-time & log-scan `AutoBugDetector` (rage taps, unresponsive controls, playback stalls, import failures, HTTP error storms, ANR freezes), and 1-tap **Share / Save `.zip` Debug Bundle** export (`DebugBundleExporter`).

## [1.2.8] - 2026-11-24

### 🛠️ Fixed
* **Fixed Headphone Playback Freeze at 0:00 (Bluetooth & Wired):**
  * Removed off-looper `AudioSink.flush()` calls fired from `internalDirectOutput.availability` on route transitions (and 6 additional Main-thread `playerToSink[player]?.flush()` calls) that destroyed Media3's `DefaultAudioSink` `AudioTrack` behind `MediaCodecAudioRenderer`'s back and left playback stuck in Play mode at `0:00` with working headphone controls but zero audio or playhead movement.
  * Replaced off-thread `sink.setPreferredDevice(...)` calls in `applyDacRoutingFor` with ExoPlayer's thread-safe `player.setPreferredAudioDevice(...)`, dispatched only when a USB DAC device ID actually changes so Bluetooth/wired headphone connections never churn audio routing.
  * Fixed the render-stall watchdog blind spot where a frozen `0:00` playhead with `player.isPlaying == true` (or while `player.isLoading == true` pre-buffering ahead) was never rescued: added a 2.5s `FROZEN_PLAYHEAD_TIMEOUT_MS` guard with tiered recovery (clean ExoPlayer-owned seek reset, followed by automatic PCM16 compatibility sink & platform-decoder rebuild if a Bluetooth HAL silently stalls Float32 `AudioTrack`).

### ✨ What's New
* **True Zero-Tap Silent Full-APK Self-Updater (Android 12+):**
  * Rebuilt `AppUpdateManager` with ETag (`If-None-Match`) zero-quota release checks on `MainShellActivity.onResume()` (15-min cooldown) and a 2-hour background check loop, verified staging downloads (Content-Length + ZIP/APK header check + stale session abandonment), and non-interrupting playback-aware installation (commits silently immediately when paused/idle, or automatically 2s after playback pauses).
  * Fixed Android 10+ / Samsung One UI blocked confirmation dialogs by replacing background BroadcastReceiver `startActivity` with 3-layer delivery (direct foreground `Activity` launch via `AppVisibility.resumedActivity`, in-app dialog `"Confirm"` button, and high-priority notification fallback when backgrounded).
  * Added **One-Tap Offline Silent Update Ownership Claim** (`Settings → About → Claim Silent Update Ownership`): streams Onyx's own already-installed APK (`applicationInfo.sourceDir`, 0 MB download) with `setRequestUpdateOwnership(true)` + `PACKAGE_SOURCE_STORE` + `USER_ACTION_NOT_REQUIRED` so confirming **one** prompt permanently transfers installer ownership from Chrome/Files to Onyx Music — every future GitHub release then installs 100% silently with zero taps.
  * Added `PackageReplacedReceiver` (`ACTION_MY_PACKAGE_REPLACED`) for post-update cache cleanup, clean confirmation notification/toast, and foreground relaunch, plus an optional **Custom GitHub Release Feed** setting so Onyx can seamlessly auto-update into any signed APK published on your chosen repository.

## [1.2.7] - 2026-11-24

### 🛠️ Fixed
* **Eliminated 30+ Second Playback Delays (Even for Downloaded Songs & Minimal Data):**
  * Removed the blocking `Music/` FUSE directory walk (`deepScan = true`) that ran on every Fast Start playback attempt and forced the candidate race to stall 10–30+ seconds before YouTube fallback could start.
  * Added a scheme-routing `DataSource.Factory` so local downloads (`file://` / `content://`) play straight from `DefaultDataSource`, completely bypassing `SimpleCache` locks, cache eviction, and `ChunkedRangeDataSource`.
  * Deferred fragmented-MP4 index healing (`Fmp4IndexBuilder.finalizeFmp4`) and skipped redundant `MediaMetadataRetriever` parsing on Room-indexed downloads; removed main-thread `File.exists()` calls in `DownloadsViewModel`.
  * Gave `mediaHttpClient` a dedicated 64-slot OkHttp `Dispatcher` so Home metadata, artwork, lyrics, and background probes can never starve live audio; tightened stacked timeouts across `MusicPlayer`, `HybridMediaServer`, `ChunkedRangeDataSource`, and `Ipv4FirstDnsResolver` (including immediate offline DoH short-circuit).
* **Fixed Infinite Quality Switching / Never-Playing Loop:**
  * Added `failedQualitySwitches` lock per `(mediaId, targetQuality)` and paused `AdaptiveQualityController` while an upgrade or hot-swap is active, completely stopping the 60ms infinite retry loop and quality ping-ponging.
  * Bounded mid-song quality promotion to a single clean attempt within 5–9s (`AUDITION_MIN_BUFFER_MS = 3s`, `LOSSLESS_BACKGROUND_BUDGET_MS = 9s`), skipped mid-song lossy-to-lossy hops when settings don't require higher quality, skipped 2× 4×-speed PCM probes on cellular/low buffer, moved the `qualitySwitch` banner so it only appears when a swap actually commits, recorded `qualityUpgradedMediaIds` on `OverlapSwap.Swapped`, and allowed pre-resolved DASH/DRM lossless streams during `preloadNextTrack` so upcoming queue items start immediately at best quality.
* **Tesla / Bluetooth Artwork & External Playback Controls:**
  * Capped `MediaSessionCompat` artwork to an immutable 320px bitmap, populated `METADATA_KEY_ART`, `METADATA_KEY_ALBUM_ART`, and `METADATA_KEY_DISPLAY_ICON`, and exposed a `FileProvider` `content://` URI granted directly to Bluetooth AVRCP BIP, SystemUI, and Android Auto (no more raw `https://` URIs or `TransactionTooLargeException` killing state sync).
  * Isolated `setMetadata()` and `setPlaybackState()` into independent `runCatching` blocks, wired explicit `MediaButtonReceiver` + `onMediaButtonEvent` (Play/Pause works reliably even during `STATE_BUFFERING`), added cold-start session restoration in `onPlay()`, added Fast Forward / Rewind actions, sent speed `0f` during `STATE_BUFFERING`, and synced `MediaSessionCompat` on user seeks.
* **Samsung / System UI Media Popup Opens Full Player:**
  * Added `ACTION_OPEN_NOW_PLAYING` + `open_player` extra to `openAppPendingIntent()` and `WidgetActions.openAppPending()` (targeting `MainShellActivity` instead of disabled `MainActivity`) with history-launch guard so tapping the Samsung / system media notification card opens Onyx directly into the expanded FullPlayer.
* **Eliminated Remaining Green Logo in Notifications & Deep System UI:**
  * Updated manifest `<application>` and `MusicPlaybackService` fallback icons to `@mipmap/ic_launcher_black`, honored user-selected `AppIcon.BLACK` / `WHITE` in notification accent colors and fallback large icons, updated API 33+ Recents `TaskDescription.Builder().setIcon(appIcon.mipmapRes)`, and replaced neon-green widget preview drawables and fallback accents.
* **Smartphone Landscape Mode Lyrics Visibility:**
  * Added `isCompactHeightLandscape` (`screenHeightDp < 500`) two-column lyrics layout placing compact cover art + transport controls in the left pane so the right pane dedicates full vertical screen height to scrolling lyrics; scaled lyric typography, clamped `lyricsFadingEdge` proportionally, and tightened landscape `LazyColumn` padding and header height.
* **Real Direct Sharing (No Fake Links, No Manual Copying):**
  * Built `ShareHelper` with strict 11-character YouTube video ID and 22-character Spotify ID validation (never fabricating broken links from internal/local IDs) and native `Intent.createChooser(ACTION_SEND)` sharing across Track context menu, Friends, Albums, and Playlists.
* **Queue Previous Wrap-Around:**
  * Updated `previousQueueIndex` to wrap symmetrically from the first track to the last track (mirroring Next wrap-around) and seek to `0:00` on single-track queues.
* **Consistent Spotify & YouTube Music Library UI:**
  * Unified `FeedPlaylistDetailScreen` hero controls (Play FAB, Shuffle, Download All, Share) to match `AlbumDetailScreen` and hid the redundant `"Save to library"` button on already-synced Spotify (`sp_*`) and YouTube Music (`yt_liked`, `yt_recent`) playlists.
* **Full Spotify & Google Takeout Exports + Last.fm Cross-Deduplication:**
  * Hardened ZIP archive classification to allowlist real streaming/watch history files while safely skipping Spotify `Spotify Technical Log Information/` error/telemetry logs and non-YouTube Google Takeout services, ads, playlists CSVs, and search history; automatically deduplicates overlapping Spotify Account History when Extended History is present in the same ZIP; added chunked streaming HTML parsing for massive multi-year Takeout files; fixed YouTube Music `" - "` title/artist splitting and tightened `MediaCategoryClassifier`.
  * Upgraded `ScrobbleSyncEngine` cross-source deduplication (`importScrobbleEvents` & `deduplicateDatabase`) with dynamic duration-aware window matching across BOTH `startedAtMs` and `scrobbledAtMs`, expanded edition-tag normalization (`Deluxe`, `Bonus Track`, `Radio Edit`, etc.), synthetic YT History day-bucket collapsing, and automatic metadata merging so Last.fm scrobbles never double-count against full Spotify / YouTube Takeout imports.

### ✨ What's New
* **Shazam-Speed Song Recognition (~3s) & Working Sing/Lyrics + Hum-to-Search:**
  * Rebuilt live audio recognition around native 16 kHz streaming capture (`UNPROCESSED` → `VOICE_RECOGNITION` → `MIC`), a 512-phase precomputed polyphase sinc resampler LUT, 150 Hz car-rumble high-pass filtering + adaptive RMS auto-gain, fixed millisecond timestamps + shared session UUIDs + `retryms` handling, and progressive Shazam probes at **2.8s → 5.0s → 7.5s → 10.5s** with immediate cancel-on-match and 1-tap start.
  * Replaced broken humming-to-Shazam with real **Sing / Lyrics** recognition (voice or typed lyric snippet matching via Genius multi-search + YouTube Music fallback with Play Now & alternate matches) plus 1-tap **Hum a Tune** launching Google's neural Hum-to-Search.
* **Whole-Album Playback Defaults & Album Download Button:**
  * Added **Download Album**, **Share Album**, and **Album Playback Defaults** (`AlbumOverride` + `DefaultPlayerMode`: App Default, Fullscreen, Lyrics Visible, Music Video, Live Background, or Minimal/None + album-wide Video/Canvas/Motion toggles) directly to `AlbumDetailScreen`, enforced automatically via Track → Album → Global precedence in `PlayerHost` & `FullPlayer`, and manageable under Settings → Playback Overrides (**Songs** & **Albums** tabs).

## [1.2.6] - 2026-11-23

### ✨ What's New
* **Overhauled Vibe Mode (Half AOD & Full AOD) + Lumn-Inspired Edge Glow:** rebuilt `AmbientEdgeGlow` and `AlwaysOnDisplay` with real-time PCM beat energy (`FluidRhythmEngine`), organic multi-layer bloom/wave/bars/aurora shaders, and customizable per-edge masks. Vibe Mode now defaults to **Half AOD** (keeps screen awake while allowing manual sleep and free tab/app switching) with a 1-tap toggle to **Full AOD** (immersive OLED display).
* **Instant 0.25s Best-Quality Startup & Anti-Flip-Flop Audio Stability:** tracks now check cached/best-quality lossless streams within a crisp 250ms head-start window and immediately fall back to YouTube if slower, upgrading seamlessly **once** when best quality finishes; tightened YouTube cold-start visitor/PoToken/client-wave/probe timeouts; stopped `autoBestAudioOutput` from silently downgrading explicit quality picks or flip-flopping codecs mid-song on audio device callbacks.
* **Live Spotify Sync & Unified Auto-Hearted Liked Songs:** added `SpotifyLikedSongsSync` with a 60-second foreground heartbeat, instant connect/resume/pull-to-refresh sync, REST fallbacks, and two-way like syncing; every track liked on Spotify or YouTube Music automatically shows as hearted across Onyx without overwriting each other.
* **Onyx-Native Friends & Opt-In Contacts Discovery:** replaced the "Last.fm Friends" screen with native Onyx Friends (`OnyxFriendsStore` with `@handle`, `ONX-XXXX-XXXX` friend codes, and `onyxmusic://friend/add` deep links), Jam & track sharing, plus an opt-in privacy-preserving **Contacts Discovery** tab (local SHA-256 contact matching, never uploading raw contacts).
* **Expanded Manual DJ Mix Studio with Live DSP:** wired `SpectralCrossoverAudioProcessor` directly into `NativeProcessingAudioSink` (both float and PCM16 paths) and expanded `ManualDjMixSheet` with 5 one-tap DJ style presets, live Mix Now / Drop Cut / Abort deck controls, full ±15% tempo + nudge chips, musical bar length buttons, 3-band EQ Kill & Bass Swap punch, HPF/LPF Filter Sweep modes, Deck A/B gain trims, Set Cue-Out Here, and a Saved Recipes manager — accessible directly from the player's Audio Controls sheet.
* **Reorganized Settings, Two-Tier Simple/Pro UX & 3-Step Welcome Tour:** reorganized Settings into clear Essentials / Connected Services / Social / Data groups; moved **Recommendation Provider** out of Spotify into **Home, Feed & Library**; moved Discord Rich Presence into Social and added a direct Universal Scrobbler & History Hub card; added a top-level **Pro & Audiophile Settings** switch (tucking heavy jargon away for basic users while keeping 1-tap access & search discovery for audiophiles), streamlined onboarding into a 3-step Welcome Tour (no back-to-back login popup), and split the Help Center into **Getting Started** and **Pro & Audiophile** tabs.

### 🛠️ Fixed
* **Stats & Genres Complete Overhaul:** rewrote the Stats tab into a single smooth `LazyColumn` (eliminating nested-scroll lockups), moved heavy stats computation off the main thread onto `Dispatchers.Default`, fixed calendar-keyed timelines, Light-theme Wrapped backdrop contrast, DateRangePicker UTC shift, and wired clickable Genres, Albums, and Source cards. Added persistent normalized `GenreResolver` caching (`Last.fm` → `Deezer` → `iTunes`), Room-first instant stats with background backfill, and working Most Played / Recommended / A–Z genre detail sorting.
* **Double-Scrobble Protection & Full Past History Import:** added automatic external scrobbler detection (Last.fm, Pano, Simple, Finale, etc.) with a Double-Scrobble Guard so external Last.fm apps never double-count Onyx plays; expanded `ScrobbleEventEntity` (Room v3 migration) with `outputDevice`, `skipped`, `listenedPercent`, and `audioCodec`; added streaming ZIP & Google Takeout HTML/JSON/CSV import, paginated YT Music & Spotify history sync, 15-minute auto-sync, Installed App Picker, and Ignored Artists manager.
* **Settings Gear, Scroll Bounce, Home Feed Freeze & Player Open Smoothness:** top-right Settings gear now opens Settings directly across all tabs; fixed `ChromeCollapse` nested-scroll bounce/oscillation and widened docked MiniPlayer titles; froze visible Home shelves on background updates until manual pull-to-refresh or tapping `"New Home picks ready"`; deferred heavy `FullPlayer` effects until expansion settles to eliminate open stutter.
* **Dynamic App Icon Branding & Squished Text Cleanups:** propagated user-selected App Icon color to Recents (`setTaskDescription`), PackageInstaller update sessions, notification fallbacks, and all popups/dialogs; fixed squished headers, buttons, search bars, queue rows, and settings subtitles across the app; persisted Queue Lock across restarts; fixed Equalizer draft Reset/Rename/Delete, Music Recognition retry parameters, Track Overrides switch polarity/toast, and remaining legacy "LastWave" strings.

## [1.2.5] - 2026-11-23

### 🛠️ Fixed
* **Network handoff (Wi-Fi ↔ Cellular) & runtime errors:** leaving home Wi-Fi onto cellular data now immediately evicts stale Wi-Fi-bound `googlevideo.com` URLs and sockets, refreshes chunk streams in place across network boundaries, and treats transient runtime/loader errors as retryable instead of showing `"Unexpected runtime error"` and auto-skipping songs.
* **Stop unwanted reshuffling:** fixed a deck-swap bug where `replaceMediaItemPreservingShuffle` touched `secondaryPlayer` after it had become the active player (scrambling the live shuffle order on preloads, artwork enrichment, quality upgrades, and network switches); preserved `savedShuffleOrder` across all fallback/retry/resume paths and fixed `appendTracksToQueue` / `appendSearchRecommendations` / `insertQueueItem` to preserve shuffle order.
* **Deep Transition Mix instant crash:** removed the recursive `.liquidGlassChrome` self-capture from the Deep Mix Builder CTA and Manual DJ Preview buttons, hardened `AcousticSignatureExtractor` with concurrency throttling (`Semaphore(2)`), dynamic `KEY_MAX_INPUT_SIZE`, `try/finally` release, and OOM guards, and fixed `abs(hashCode())` `Int.MIN_VALUE` overflow.
* **Exact song position persistence & Recent Queue replay:** playback position is now persisted every 2s, on pause/stop/task-removed, and via a pre-crash emergency hook; resuming after an app close/crash or replaying a Recent Queue restores the exact timestamp and shuffle order; playing from Stats → Recent history now plays chronologically forward instead of backwards.
* **Accidental background taps & sudden queue switch Undo:** absorbed stray taps behind the MiniPlayer + bottom navigation bar gap, and added a floating `"↩ Back to <Previous Queue>"` pill (available for the first 2 songs after any queue switch) that restores the previous queue at its exact track, timestamp, and shuffle order.
* **Stats Now Playing, Genres 100% bug & arrow label:** Now Playing in Stats now reflects live playback state only and clears immediately on pause/stop; replaced the unlabeled stats arrow with an explicit `"Genres →"` pill + genre preview chips; fixed `GenresRepository` so the #1 genre shows its true percentage share instead of forcing `100%`, and integrated local Room scrobbles + multi-source genre backfill (`Last.fm`, `MusicBrainz`, `Deezer`, `iTunes`).
* **Third-party branding removed:** removed the startup third-party Telegram/Discord support popup, third-party `"More from us"` app cards, and external team channels; directed **Report a Bug / Request a Feature** and **GitHub Releases** straight to `github.com/leothefleo49/Onyx-Music`.

### ✨ What's New
* **Faster song & playlist startup:** reduced initial playback buffer threshold to 250ms, capped stream probe windows within the 512 KB bounded-range limit (4 KB probe read), fixed `warmLikelyPlays` to register prepared streams and pre-warm tracks without pre-existing video IDs, added instant 10-minute in-memory caching for resolved YouTube & Spotify playlists (including Liked Songs), and pre-warmed top tracks immediately when opening any library playlist.
* **Decluttered Queue & FullPlayer headers:** moved upfront Queue header buttons (Smooth Transitions with real ON/OFF switch, Lock Queue, Jump to Current, Recent Queues, Save as Playlist, Clear Upcoming, and Queue Help) into a single `⋮` Queue Options sheet; moved Lyrics Sync Offset into the track `⋮` menu and widened FullPlayer header title space.
* **Universal Multi-Platform History Sync & Music vs. Videos filtering:** added **Music | Videos & Other | All** tabs to Stats & Scrobble History (automatic media classification keeps non-music videos/podcasts out of music stats and external scrobblers); fixed full Last.fm history sync (`artist.displayName` / `album.displayName`, unlimited pages, live incremental Room commits) and added universal `.zip`/`.json`/`.jsonl`/`.csv` import for Spotify Extended History, YouTube / Google Takeout, SoundCloud, stats.fm, Pano Scrobbler, ListenBrainz, Last.fm, and Apple Music.
* **Overhauled Always-On Display (AOD) & Custom Sleep Timer:** upgraded AOD with distinct `AutoAwesome` sparkle icon, multi-layered beat-reactive neon Wave ribbons, Bars, Aurora, and Glow modes, dynamic artwork palette colors, synced lyrics preview, OLED pixel shift, and in-AOD style switcher; added custom hours/minutes Sleep Timer dialog.
* **Unified Settings headers, Dynamic App Icon Branding & Interactive Help:** unified the top-right action icon across Feed, Stats, and Library to the Settings gear (moving Friends into Settings and removing the duplicate Library top search icon); made in-app brand logos follow your selected App Icon color; added a 6-step Interactive App Tour and searchable Help & Feature Guide.
* **Smart Auto-Best Audio Output & Silent Android 12+ Auto-Updater:** added `AudioOutputRouteMonitor` + Smart Output & Advanced Audio sheet (hardware route capabilities, source priority, `libsoxr` resampler precision, 24→16-bit TPDF dither, clarity profile) and Android 12+ silent background self-updates via `PackageInstaller` (`USER_ACTION_NOT_REQUIRED` + `setRequestUpdateOwnership`).

## [1.2.4] - 2026-11-22

### 🛠️ Fixed
* **Lyrics can be closed:** the player’s top-left button and system Back now exit inline lyrics instead of minimising the whole player.
* **Play no longer inherits shuffle:** starting a playlist or album explicitly clears shuffle unless you used the shuffle button; the album shuffle button now lights up and toggles while that album is playing.
* **Jam sync:** host seeks now broadcast immediately to the room, and the outbound position baseline stays accurate across play/pause/track changes.
* **Deep Transition Mix crashes:** local audio analysis failures, native extractor errors and signature-cache errors now fall back to the deterministic acoustic prior instead of killing the app; repeated Build taps are ignored while a build is running.
* **Library header:** Search, Recognition, Profile, Friends and Create use the same glass header buttons as the other tabs, and Sort sits beside the source filters at the same height.

### ✨ What's New
* **Recognition tabs:** the Listen sheet now has Music vs Humming tabs with sensitivity, and auto-adapts (one longer, more lenient pass) when the first match fails.
* **Replay the app tour:** Settings → Help & navigation → Replay the app tour.
* **Friends in Library:** the Friends screen is one tap from the Library header.

## [1.2.3] - 2026-11-21

### 🛠️ Fixed
* **Last.fm callback URL:** hosted on a public redirect page (`leothefleo49.github.io/Onyx-Music-Callback/auth-callback.html`) because GitHub Pages is unavailable on the private app repository. Last.fm’s account form now accepts it.

## [1.2.2] - 2026-11-21

### 🛠️ Fixed
* **Last.fm setup:** the callback is now a valid HTTPS URL (`https://leothefleo49.github.io/Onyx-Music-Callback/auth-callback.html`) that forwards the token into the app, so Last.fm’s account form accepts it.
* **Custom colours stay put:** a custom four-colour palette now wins over the per-song artwork theme, the picker reopens with the palette already in use, and secondary/tertiary roles use the picked colours instead of generated tones.
* **Spotify playlists no longer say “YouTube Music”** in the detail header, and Spotify playlist lists/details are cached for 10 minutes so reopening the library is much faster.
* **Cast icon:** both cast quick actions use the themed accent glyph; the hidden MediaRouteButton is fully transparent and zero-sized.
* **Genres with no tags:** the Genres stat page falls back to ranked artists with a clear “genre tags unavailable” note instead of showing an empty page.
* **Library header:** search, music recognition, profile and create now live in the Library header; the sort pill moved beside the source filters at the same height.

### ✨ What's New
* **Last.fm history import:** connected accounts can pull their entire past scrobble history into Onyx Stats from Settings → Last.fm.
* **Recognition options where you use them:** tapping Listen now opens a sheet with song/speaker vs humming/instrument mode and a sensitivity slider before capture.
* **Mixing where it belongs:** Generator now has **Deep transition mix** and **Manual DJ remix** entries; the queue header has a one-tap **Mix this queue** (improved Automix) button.
* **Onyx Wrapped ranges:** 7 days, 30 days, this year and all time.

## [1.2.1] - 2026-11-21

### ✨ What's New
* **Onyx Wrapped:** a yearly recap built from Onyx's own scrobble history — minutes, plays, unique tracks/artists/albums, top artists, top songs, top albums, peak listening time, most-used source and longest streak, with sharing.
* **Per-song overrides:** any song can disable its synced video, Canvas and motion independently of the global defaults. Manage them in Settings → Output & Loudness → Per-song overrides with search, toggles and delete.
* **AOD visualizer modes:** Glow, Bars, Wave or Off, plus switches for artwork and playback controls, under Visuals, AOD & glass.
* **Spatial audio has its own sheet** with fixed/head-tracked modes, Narrow / Balanced / Wide / Concert presets, crossfeed, width and bass centring.
* **Queue clear undo:** clearing the queue shows an Undo that restores the queue at the same song and position.
* **AutoEQ profile import:** import any AutoEQ `ParametricEQ.txt` for headphones missing from the index (e.g. Soundcore Space One Pro).
* **In-app updates:** Onyx now downloads the release APK into a PackageInstaller session and opens the system installer directly (the Android confirmation prompt remains).
* **Stats source filter:** All sources is still the default; chips let you narrow every stat to one app/source.

### ⚡ Improved
* Settings search now indexes spatial audio, per-song overrides, hearing protection, recognition, AOD, queue history and the swipe gesture.
* Signed release build path handling and in-app installer progress.

## [1.2.0] - 2026-11-21

### ✨ What's New
* **Per-surface Liquid Glass control now actually applies to headers and the mini player**, with a theme-tinted header rim instead of the stock white outline.
* **Custom accent palettes:** the Custom tile now exposes all four theme roles (Accent, Light, Deep, Highlight) and manual accents use the full-chroma palette instead of the muted 8–16 chroma clamp.
* **Music recognition settings:** default sensitivity slider plus a humming / solo-instrument mode with a longer, more lenient capture.
* **Hearing protection:** optional in-app volume cap with an adjustable 40–100% limit.
* **Recent queue history:** retention is configurable (count and days), recent queues resume at the song you were on, and any recent queue can be saved as a playlist with one tap.
* **Queue panel:** lock button moved beside Back; shuffle now shows the full play order with shuffle-aware remaining time.
* **Always-on player:** distinct icon, two-tap exit, and playback controls.
* **Friends:** share what a friend is playing, or open a Jam from their profile.
* **First-run tour** covering tabs, queue access, mini-player collapse and settings.

### ⚡ Improved
* Tab switching is tap-only; the horizontal pager no longer changes tabs on accidental swipes.
* EQ changes are a preview until you tap Save; dismissing restores the previous curve.
* Swipe-to-change-track is now a setting, off by default.
* Cast uses the themed quick-action icon instead of the framework's white glyph.
* AutoEQ search accepts near-miss model names (e.g. “Space One Pro” finds “Space One”).
* Stats listening time now records real track duration/listened time instead of a fixed 3m30s, and the duplicate window is shorter so repeated short songs count.
* Settings action rows support long-press explanations and two-line subtitles.
* Boot logo follows the chosen accent colour; leftover LastWave labels in user-facing text were rebranded.
* Signed release builds now configure with checkout paths that contain spaces (libsoxr CMake fix).

## [1.1.0] - 2026-11-21

### ✨ What's New
* **Ambient screen glow (Lumn-style):** screen edges glow and pulse with the song's bass — artwork, custom or gradient colours, adjustable intensity and thickness, beat/breathing/static motion.
* **Aurora seekbar:** layered translucent waves of different heights and colours over a flat baseline; fourth seekbar style with live preview.
* **Always-on player:** full-screen clock, artwork, track and current lyric line that keeps the screen awake; open it from the moon button in the player.
* **App backgrounds:** subtly animated artwork glow, glossy accent sheen, or plain — gloss applied outside the immersive player.
* **Headphone spatial audio:** fixed or head-tracked soundstage (rotation sensor), crossfeed, stereo width and bass-centring.
* **One-tap Spotify import:** every playlist in the account plus Liked Songs, with progress and a per-playlist failure report.
* **Quest 3 / Horizon OS:** installs as a resizable 2D panel; touchscreen/camera/telephony no longer required.
* **Smart Previous:** after a queued song plays, Previous offers the queued song or the playlist order (Ask / Always queue / Always context).
* **Sleep at end of queue** with queue-length previews in both timer dialogs.

### ⚡ Improved
* Queue panel shows remaining songs/time and a Recent queues strip, with an explicit Back button.
* Search includes on-device files in the Tracks tab, uses token matching and returns up to 120 results.
* Per-surface Liquid Glass toggles (navigation, mini player, player controls, floating buttons, headers).
* Progress-bar colours can match the artwork or use two custom colours.

## [5.2.1] - 2026-11-13

### ✨ What's New

* **Downloads in Library:** Find your saved music and download count directly in **Library**.

---

### ⚡ Improved

* **Queue & Navigation Motion:** Smoother drag reordering and release, with swipe-to-remove and undo. Navigation and the mini player now collapse together while scrolling, with matching glass styling.
* **Quality Switching & Wavy Seekbar:** More reliable selected-quality startup, preloading and Bit-Perfect transitions. Restored the lighter wavy seekbar in player and lyrics views (**Experimental; off by default**).

---

### 🛠️ Fixed

* **Downloads & 59-Second Stops:** Restored YouTube downloads, improved interrupted-download recovery, and corrected stream selection behind premature playback stops.
* **Addon Playback & Offline Audio:** Prevented upgrades to a different recording or language. Corrected Atmos download labels and restored seeking/duration for newly downloaded FLAC tracks.
* **Local Library:** Folder scans now follow your selected locations, remove out-of-scope entries and filter recordings while retaining likes and playlists.
* **Likes, Playlists & Mixes:** Fixed guest/YouTube like sync, restored notification like/shuffle controls, corrected playlist sorting/counts, and made Start Mix update the queue correctly.
* **Player, Lyrics & Appearance:** Fixed black screens when reopening the player mid-close, cleaned malformed fallback lyrics, and corrected artwork colours, widget layouts and header seams.
* **Audio & Playback Crashes:** Fixed Parametric EQ and BotGuard crashes, and restored external Dolby/EQ session support.
* **Listen Together:** Updated Jam server and invitation links. Also refreshed Italian translations.

> [!NOTE]
> Previously affected FLAC downloads need to be downloaded again to gain the seeking fix.

## [5.2.0] - 2026-11-12

### ✨ What's New

* **Signature Liquid Glass Navigation Bar:** A new refractive glass selector lets you tap or drag between Feed, Stats and Library, with fluid motion and support for both navigation layouts. Available on **Android 13+** with **Settings → Appearance & Visuals → Liquid Glass** enabled.
* **Local Music Hub & Library:** The Playlists tab is now **Library**, with a dedicated Local Songs hub for browsing songs, albums, artists and folders. Create offline playlists, keep local likes, search your device music, and view embedded or `.lrc` lyrics. Local playback now also supports **DSD (DSF / DFF) and AIFF** files.
* **Adaptive Streaming & Per-Network Quality:** Keep listening on slower mobile connections with **Auto** streaming quality, which adjusts to your connection speed and buffer health to help reduce buffering. Choose separate quality settings for Wi-Fi and mobile data; mobile Auto stays within your Wi-Fi selection. The new **Settings → Audio & Playback → Auto upgrade to Hi-Res** toggle lets you control automatic lossless upgrades.
* **Vietnamese Language Support:** Added Vietnamese to the app's language options.

---

### ⚡ Improved

* **Performance & Background Resource Usage:** Reduced unnecessary redraws, CPU work and playback wakeups throughout the app. Hidden animations and background YouTube library polling now pause when they are not needed, while progress updates follow the visible player to keep playback responsive with less overhead.
* **Smoother Scrolling & Player Opening:** Optimized Home shelves, artwork backgrounds, loading shimmers, downloads lists and mini-player gestures. The full player is prepared before its opening animation, reducing the initial stutter when expanding Now Playing.
* **Faster Startup & Smarter Cache Controls:** Moved artwork cache scans and storage calculations off the main thread. Artwork and streamed audio now share one configurable cache budget, with limits up to **4 GB**, while saved downloads remain separate.
* **Faster, Cleaner Quality Switching:** Improved stream alignment and sample-rate handling for mid-song quality changes, with faster repeat switches and a reliable **"Upgrading to" / "Switching to"** indicator. Refined handoffs also reduce jumps and crackling during lossless upgrades.
* **Glass Headers, Artwork Themes & Synced Videos:** Content now scrolls beneath glass headers across more screens, and artist/album pages use unified full-bleed artwork. Now Playing artwork blends into the wallpaper theme with better color selection for monochrome covers. Synced music videos have improved matching and correct fullscreen landscape proportions.

---

### 🛠️ Fixed

* **YouTube Music Playback Stopping Around 59 Seconds:** Fixed the stream and retry issues that could leave a song stuck around **59 seconds / one minute**. Playback now uses bounded media requests and can refresh expired or rejected stream URLs mid-song. Failed YouTube downloads also retry with a freshly resolved stream.
* **VPN & Age-Restricted Playback:** Improved recovery through VPN/network drops, signed-in age-restricted stream resolution, and YouTube request retries so a failed request does not break later searches or playback.
* **USB DAC, Loudness & Spatial Audio:** Fixed delayed volume changes on exclusive USB output, corrected loudness normalization and Dolby gain, and improved Cayin RU3 clock/feedback handling and spatial-audio routing. Added ALAC DASH playback support and improved selection of full-volume YouTube audio streams.
* **Shuffle, Likes & Playlist Sync:** Shuffle now prioritizes unplayed songs. Fixed duplicate-song removal and saved playlist ordering, restored reliable connected YouTube playlist deletion, and combined local/YouTube likes into one heart button. Spotify playlist counts and live sync are more reliable.
* **Search, Imports & Downloads:** Fixed stale search results and playlist previews, incorrect recording selection from track menus, and imports using a different playlist from the reviewed preview. Custom download folders retain their access permissions.
* **Account & UI Stability:** Fixed false Last.fm logouts, older-Android notification and startup crashes, stale cover art, and several pagination and floating-control issues. Lyrics sharing keeps the selected song consistent, and player volume, lyric offsets and sleep-timer interactions now behave correctly.

## [Unreleased]

### Added & Improved
- **Recommendation Provider Switch:** Settings → Spotify now offers a recommendation provider choice. Pick Spotify to seed Home shelves, Quick Picks, radio, Discover and mixes from your Spotify taste; the switch applies everywhere and invalidates the cached home feed. Spotify only supplies the seeds — tracks are matched back to playable YouTube Music, and any failure or empty answer silently keeps the YouTube Music graph, so playback never breaks.

## [5.0.0] - 2026-10-30

### Added & Improved
- **LastWave Jam (Listen Together & Live Chat):** Host or join real-time synchronized listening rooms with friends, featuring low-latency playback sync, shared queue control, and built-in live room chat.
- **Synced Music & Podcast Videos (With Lossless Audio):** Watch full Official Music Videos and video podcasts directly inside the player via a native high-frame-rate video surface, seamlessly synchronized to your active Hi-Res Lossless FLAC or Opus audio stream without sacrificing audio fidelity.
- **Native Spotify Integration & Canvas:** Connect your Spotify account for native one-tap playlist and liked-track transfers alongside looping high-resolution Spotify Canvas visuals inside Now Playing.
- **Full Podcast Support:** Browse, stream, and follow podcast shows and episodes with dedicated episode queues, chapter navigation, and persistent playback progress.
- **Harmonic Automixing & Enhanced Crossfade:** Added intelligent beat- and tempo-aware automixing with upgraded dual-deck crossfade transitions for seamless, gap-free track blending.
- **Overhauled Homepage & Discovery Algorithm:** Redesigned the Home screen with a dynamic YouTube Music–style feed backed by an upgraded recommendation and taste-matching engine for smarter daily mixes, quick picks, and personalized shelves.

### Changed & Fixed
- **Bit-Perfect & Zero-Distortion Audio Fixes:** Resolved USB DAC Exclusive Mode routing issues, hardware sample rate handshakes, and FLAC/PCM clipping or distortion artifacts across devices for a clean, untouched signal path.
- **Refined Lyrics UI & Sync Stability:** Upgraded the real-time synchronized lyrics interface with smoother scroll physics, cleaner typography, improved word-by-word karaoke timing alignment, and higher overall rendering stability.
- **Performance, Stability & Bug Fixes:** Eliminated idle recomposition overhead, scroll hitches, and UI glitches across the app alongside extensive under-the-hood stability and memory optimizations.
- **Version Bump:** Bumped version to 5.0.0 (versionCode 27).

## [4.3.1] - 2026-10-18

### Added & Improved
- **YouTube Music Cookie Login:** Support for raw `Cookie` headers, Netscape `cookies.txt`, and browser extension JSON exports with clipboard paste helpers and real-time validation (matching Desktop).
- **Poweramp-Style Signal Path Redesign:** Reorganized the Output Detector dialog into Poweramp's 5-stage pipeline flow (Source $\to$ DSP $\to$ Volume Control $\to$ Output $\to$ Output Device) with status cards.
- **Smart Feed Queues & Continuation:** Tapping any track in feed shelves now starts context-aware radio (`startRadio = true`) for dynamic playback, while "Play All" and "Shuffle" continuously auto-extend queues.
- **Discovery Recommendation Quality:** Added strict deduplication against listening history and saved playlists, capped artists to 1 per batch, and removed raw history feed injection.
- **Faster Feed Loading:** Eliminated blocking artist page network fetches, added in-memory artist caching, and bounded discovery graph queries with timeouts for near-instant rendering.

### Changed & Fixed
- **Crossfade Audio Focus:** Fixed pause loop in standby player handoff by preventing ExoPlayer focus manager collisions.
- **USB DAC Bit-Perfect Alignment:** Aligned bit-perfect detection with Poweramp definitions and protected against read-only direct buffer crashes.
- **Version Bump:** Bumped version to 4.3.1 (versionCode 26).

## [4.3.0] - 2026-10-17

### Added & Improved
- **Share Lyrics Card:** Select up to 5 lines from synced or plain lyrics to generate styled lyric cards. Choose between Song Mode (album art header + track metadata + lyrics) and Lyrics Mode (clean typography), customize with dynamic palette extraction (cover tones, dominant, muted, dark, accent, or LastWave Lime), and export via the system share sheet or save directly to Pictures/LastWave with full multilingual font rendering (Latin, Devanagari, Arabic, CJK).
- **Lyrics Romanization & Translation:** Added inline romanization and real-time translation support for non-Latin scripts directly within the lyrics view.
- **Expanded Lyrics Providers:** Integrated additional lyrics sources for broader catalog coverage, higher match rates, and more reliable synced timestamps.
- **Faster Playback & Multi-Provider Addons:** Optimized stream initialization for faster playback startup and introduced simultaneous multi-provider addon support for an expanded, unified library.
- **Motion Lyrics Background:** Added dynamic, fluid motion canvas backgrounds synchronized to the active album art inside the lyrics screen.
- **UAC1 & USB DAC Bit-Perfect Fixes:** Resolved UAC1 compatibility issues, improved hardware sample rate handshakes, and stabilized bit-perfect USB DAC audio routing.
- **Local Device Library Support:** Added full on-device audio scanning, metadata parsing, and seamless local song playback right alongside your streaming library.
- **100% Localization Coverage:** Complete translation across all 12 supported locales.
- **Dynamic APK Variant Selection:** Automatically detects device architecture and system version to download the appropriate APK variant (universal, uncompressed, or android7).
- **Audio Fallback:** Falls back to stereo lossless when Dolby Atmos is unavailable.

### Changed & Fixed
- **Version Bump:** Bumped version to 4.3.0 (versionCode 25).

## [4.2.4] - 2026-10-05

### Added & Improved
- **Resource Usage & Smooth UI:** Optimized rendering pipelines, reduced background resource contention, and smoothed UI interactions.
- **Fast YouTube Search:** Restored instant 2-pass YouTube search resolution, eliminating multi-stage search fallback delays.
- **Dolby Atmos Downloads:** Aligned spatial audio capability detection in `TrackDownloadManager` with `MusicPlayer`'s system `Spatializer` check, resolving Atmos download skips on Android 12L+ devices.
- **DASH Manifest Parser Robustness:** Added resilient XML attribute matching, case-insensitive tag handling, and strict URL scheme checks to prevent malformed segment URLs during segmented downloads.
- **Playback Warmup & Retry Gating:** Implemented first-song OPUS warmup and tap-to-retry gating to prevent premature auto-skips on transient stream hiccups.

### Changed & Fixed
- **Bit-Perfect Audio Issues:** Resolved bit-perfect DAC routing, format lockups, and hardware sample rate mismatches.
- **Lyrics Sync:** Stabilized lyrics synchronization, eliminated drift, and improved word-by-word timing alignment.
- **Stretchy Cover Arts:** Fixed stretchy full-bleed cover art visual artifacts, canvas fade transitions, and fluid backdrop rendering.
- **Version Bump:** Bumped version to 4.2.4 (versionCode 24).

## [4.2.3] - 2026-10-03

### Added
- **Stretchy Artwork Fade:** Implemented responsive stretchy artwork fade on Now Playing full bleed view, vertically stretching and smoothly dissolving into the dark backdrop with an offscreen gradient mask and dark scrim.
- **Addon Bit Depth & Clock Rate Extraction:** Parsed bit depth and clock rate metadata across camelCase and snake_case properties from addons, preserving source-reported 24-bit depth on standard 44.1/48kHz tracks.

### Changed & Fixed
- **Settings Reorganization:** Relocated System Audio Effects from Appearance to Audio → Output & Loudness right beside Equalizer.
- **Version Bump:** Bumped version to 4.2.3 (versionCode 23).

## [4.2.2] - 2026-09-27

### Added
- **System Audio Effects mode (Experimental, default OFF):** publishes the audio session for external equalizer apps and OEM Dolby, flattens in-app DSP airtight on mixer routes, auto-suspends on bit-perfect / USB exclusive.
- **Diagnostics capture:** crash-guard log and startup trail included in the diagnostics export; startup stage breadcrumbs for instant-kill diagnosis.

### Fixed
- **Settings organization:** Equalizer and Studio Clarity moved to Audio → Output & Loudness, liquid glass to Appearance, Experimental reindexed.
- **Playlist duplication races:** serialized add/remove, auto-suffix same-title siblings, monotonic ids.
- **Atmos honesty:** JOC-only capability check plus spatial-manifest veto with step-down cascade to stereo / Opus.
- **Hi-res reporting:** sample-rate driven 24-bit depth inference across resolve, quality pill, signal path, and track details.
- **Lyrics readability:** lyrics-tab blur boost plus readability veil; adaptive transport row no longer clips Next on small screens.
- **Build:** missing YouTubeMusicTrack import, composable-safe backdrop guard.

## [4.2.1] - 2026-09-26

### Added
- **True Bit-Perfect Audio Pipeline:** Introduced true bit-perfect hardware output with native C++ round-to-nearest-even conversion (`lrintf` / `llround`) in `usb-audio-output.cpp`, eliminating 1-LSB negative sample truncation on 24-bit FLAC streams. Added direct C++ integer bit-depth packing to bypass JVM conversion overhead.
- **Dual-Crystal UAC2 Hardware Clock Switching:** Integrated automatic parsing of UAC2 `CLOCK_SOURCE` and `CLOCK_SELECTOR` descriptors to switch dynamically between 44.1 kHz and 48 kHz oscillator families on supported DACs. Added smart Soxr resampling fallback for single-crystal DACs.
- **Expanded Lyrics Ecosystem:** Added support for Apple Music, Better Lyrics, Bini, Musixmatch, and SimpMusic lyrics providers, accompanied by TTML Rich Sync syllable parsing and word-by-word karaoke line splitting.
- **Fluid Artwork Background & Large Widget:** Added animated fluid gradient mesh backgrounds to the player sheet and introduced a new Large Now Playing home screen widget.

### Changed & Improved
- **Audio Download Matching Precision:** Overhauled the download matching engine to apply strict artist penalties, expected duration validation (within 5 seconds), and direct video ID routing from track menus, preventing cross-artist mismatches during downloads.
- **Signal Path Diagnostics:** Signal path dialog now displays exact DAC resampled status, original source bit depth (preventing 32-bit float decoder representation from masking track depth), active hardware sample rates, and detailed USB exclusive open failure diagnostics.
- **Volume & Output Unity Gain:** Removed the restrictive `ignoreStreamMusicMax` cap in `ExclusiveUsbOutput` so 100% volume consistently achieves true 1.0f unity gain.

### Fixed
- **YouTube Liked Music & Playlist Crash:** Fixed a fatal `LazyColumn` key collision and layout edge-reorder crash when opening connected YouTube playlists (`LM` / `yt_liked`). Replaced unstable keys with synchronized, collision-proof occurrence suffixes and guarded layout info reads during progressive track streaming.
- **USB Audio Timing & Glitches:** Corrected exclusive output timing to eliminate buzzing, forward-seek audio cutoffs, runaway seekbar animations, and pause spinner hangs.
- **Player UI Fixes:** Resolved seekbar buffering clock glitches, repeat-one track skipping, and pill button white-out visual issues.

## [4.2.0] - 2026-09-23

### Added
- **Dolby Atmos Playback:** Added Dolby Atmos playback support for compatible devices and audio configurations, providing an enhanced spatial audio experience.
- **Enhanced Liquid Glass:** Completely reworked the Liquid Glass system. The previous implementation was primarily a translucent blur effect; the new implementation introduces significantly improved depth, translucency, reflections, layering, highlights, and overall visual polish for a more refined glass experience.
- **Playlist Downloads:** Added support for downloading complete playlists for offline listening, making it easier to manage and save large collections.
- **True Bit-Perfect Playback:** Improved bit-perfect playback with untouched DAC routing, preserving the audio output path without unnecessary modification or processing.
- **YouTube Recommendation Algorithm:** The entire recommendation system has been shifted from Last.fm to YouTube, providing a new recommendation backend while making Last.fm completely optional.
- **Guest Login:** Added Guest Login, allowing users to use LastWave without creating or connecting an account.
- **Native Spotify & Apple Music Playlist Import:** Added native playlist importing from Spotify and Apple Music, allowing users to bring their existing playlists directly into LastWave.

### Changed & Improved
- **Playback & Audio Improvements:** Improved playback reliability, audio handling, DAC behavior, and various edge cases across the playback pipeline.
- **UI & Performance Improvements:** Refined multiple parts of the interface with improved responsiveness, animations, visual consistency, and overall performance.
- **Under-the-Hood Improvements:** A large number of architectural, performance, reliability, and quality-of-life improvements have been made throughout the app.

### Fixed
- **Stability & Bug Fixes:** Fixed numerous reported issues across playback, downloads, recommendations, authentication, UI, and background behavior.

## Unreleased

### Fixed
- **Playback continuing after LastWave was swiped from Recents.**
  `MusicPlaybackService.onTaskRemoved()` was a no-op that relied on
  `android:stopWithTask="true"`, but the service deliberately stays a
  media-playback foreground service whenever a track is loaded (even paused),
  and Android does not stop a foreground service on task removal. Task removal
  is now handled explicitly: playback stops and the service, cast session,
  notification and wake/wifi locks are torn down, while the last queue is kept
  restorable for the next launch. A new Audio & Playback toggle — "Stop
  Playback When Swiped Away", on by default — preserves background playback
  for users who want it.

  Files changed:
  `app/src/main/java/com/lastwave/app/playback/MusicPlaybackService.kt`,
  `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt`,
  `app/src/main/java/com/lastwave/app/data/local/SettingsPreferences.kt`,
  `app/src/main/java/com/lastwave/app/ui/settings/SettingsViewModel.kt`,
  `app/src/main/java/com/lastwave/app/ui/settings/SettingsScreen.kt`,
  `app/src/main/java/com/lastwave/app/ui/settings/SettingsSearchIndex.kt`,
  `app/src/main/res/values/strings.xml`,
  `app/src/main/AndroidManifest.xml`

### Added
- **One-tap "Save album to library" on the album detail screen (#79).**
  Previously an album could only be kept by adding its songs one by one to
  a custom playlist. The album hero now has a save button that stores all
  tracks via `PlaylistRepository`, mirroring the feed playlist detail's
  save flow (saving / saved / error states). Shared-playlist pages already
  had this via the feed detail screen.

  Follow-up: the button now detects an already-saved album on every load
  (reopening shows "Saved to library") and saving is idempotent — a
  same-title library copy with overlapping tracks is reused instead of
  stacking duplicates when the tracklist loads progressively.

  Files changed:
  `app/src/main/java/com/lastwave/app/ui/album/AlbumViewModel.kt`
  `app/src/main/java/com/lastwave/app/ui/album/AlbumDetailScreen.kt`
  `app/src/main/java/com/lastwave/app/data/playlist/PlaylistRepository.kt` (`findByTitle`)

### Fixed
- **Search returning no results for Cyrillic / non-Latin queries (#102).**
  Title/artist matching used a Latin-only word pattern (`[^a-z0-9]+`),
  reducing every non-Latin query to blank, and the Songs-filtered search had
  no fallback when the filter matched nothing. Matching now uses a
  Unicode-aware pattern (letters + numbers from any script) with
  locale-independent case folding, and an empty filtered search retries once
  unfiltered. Matching helpers were extracted to `TextMatch` with unit tests
  covering Cyrillic, CJK and Arabic input.

  Files changed:
  `app/src/main/java/com/lastwave/app/data/music/TextMatch.kt` (new),
  `app/src/main/java/com/lastwave/app/data/music/InnerTubeMusicApi.kt`,
  `app/src/test/java/com/lastwave/app/data/music/TextMatchTest.kt` (new)

### Fixed
- **Home-screen widget stuck on the previous song (#94).**
  Two publishers wrote the same widget snapshot with independent dedup
  guards: the playback service (authoritative, fires on every player-state
  transition) and the scrobble listener (watches all media sessions,
  including our own, on an async binder timeline). During a track change
  the listener could still see the previous track's session metadata and
  overwrite the fresh snapshot last, with nothing re-firing afterwards.
  The listener now yields while our own session is active and otherwise
  only elects external packages, and snapshot write + refresh in
  `WidgetUpdater` is mutex-serialized against interleaved publishers.

  Files changed:
  `app/src/main/java/com/lastwave/app/service/MediaScrobbleListenerService.kt`
  `app/src/main/java/com/lastwave/app/widget/WidgetUpdater.kt`

### Fixed
- **Logged-out YouTube Music playlists collapsing to a dead "Tap Retry" error.**
  `InnerTubeMusicApi.fetchPlaylist()` treated ANY single continuation-page
  failure (rate-limit/offline blip while paging a large playlist) as a total
  failure and returned null — discarding tracks already loaded — so the
  detail screen showed `Error` and every retry re-fetched from scratch into
  the same failure. Continuation failures now keep the collected prefix and
  return it with `isComplete = false` (null is kept only when zero tracks
  loaded, preserving every caller's existing contract); failures are logged
  to logcat under `LastWavePlaylist` with browseId + stage for diagnosis.
  `FeedPlaylistDetailViewModel` shows truncated results with an inline
  "Some tracks couldn't load. Retry." affordance instead of the dead error,
  and `YtMusicLibraryManager` no longer poisons the disk cache / track
  count with truncated snapshots (null count forces a network refresh next
  open).

  Files changed:
  `app/src/main/java/com/lastwave/app/data/music/InnerTubeMusicApi.kt`
  `app/src/main/java/com/lastwave/app/ui/feed/FeedPlaylistDetailViewModel.kt`
  `app/src/main/java/com/lastwave/app/data/ytmusic/YtMusicLibraryManager.kt`

### Author: musaibbhat120605
**Date:** September 16, 2026

###Musaib Bhat will step down as the developer of LastWave on 16 September 2026. His contributions have been invaluable, and his work will always remain a cornerstone for our community.

#### Added
- **SongPlayStatsEntity + SongPlayStatsDao** — local per-track listening stats (total play time, skip count, play count, last played).
- **SongPlayStatsRepository** — records listened time and skips.
- **LocalTasteSuggestionEngine** — local, Last.fm-free recommendation engine (ported scoring model: play time, skip penalty, liked bonus, recency, time-of-day), seeded via existing `InnerTubeMusicApi.fetchRelatedSongs`.
- **Room migration 12 → 13** — creates `song_play_stats` table without wiping existing data.

#### Changed
- **MusicPlayer.kt** — hooks `onMediaItemTransition` to record listened duration and detect skips (non-AUTO transition + <85% played).
- **AppDatabase.kt / DatabaseModule.kt** — registers the new entity/DAO, bumps DB version, adds migration.
- **FeedScreen.kt** — redesigned `QuickTilesGrid`/`QuickTileCard` (Liked Songs / Mix / New Releases): equal-width scrollable cards with per-type gradient icons, replacing the old grid-chunked layout that left an orphaned half-row.

#### Not yet wired
- `LocalTasteSuggestionEngine.run()` isn't called from any screen yet — integration notes are in the file itself (Feed's discover section or as a Last.fm fallback in `GenerateRepository`).

### Fixed
- **Player state and cached track lost after leaving the app in the background with nothing playing.** (Fix by [@musaibbhat120605](https://github.com/musaibbhat120605))

  `MusicPlaybackService.onTaskRemoved()` unconditionally called
  `musicPlayer.stopAndClear()` whenever the task left Recents — even when
  nothing was playing. `stopAndClear()` wipes both the in-memory player
  state and the persisted session in SharedPreferences
  (`clearPersistedPlaybackSession()`), so the next launch had nothing to
  restore: the player appeared closed and the last track wasn't cached,
  regardless of battery-optimization settings.

  Fixed by (1) skipping the stop entirely when something is actively
  playing, so playback isn't killed just because the task left Recents,
  and (2) giving `stopAndClear()` an optional `clearSession` parameter
  (default `true`, unchanged for every other call site) so the
  paused/idle case can stop the service without deleting the persisted
  session — leaving it restorable on the next launch.

  Files changed:
  `app/src/main/java/com/lastwave/app/playback/MusicPlaybackService.kt`,
  `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt`

- **Songs silently disappearing from the Home listing during background polling.** (Fix by [@musaibbhat120605](https://github.com/musaibbhat120605))

  `HomeViewModel`'s 12-second background refresh loop merged newly
  polled recent tracks with the existing in-memory history and then
  truncated the **entire combined list** to `HOME_TRACK_HISTORY_CAP`
  (500 entries). `loadNextPage()` (triggered by scrolling) appends
  paginated tracks without any cap of its own — so once a user
  scrolled far enough to load more than 500 tracks, the very next
  background poll would silently drop everything past position 500,
  including tracks the user had just scrolled into view seconds
  earlier. This made songs appear to randomly vanish from the Home
  listing with no user action to explain it.

  Fixed by making the background poll's cap dynamic: it now only
  bounds organic growth from polling (`max(HOME_TRACK_HISTORY_CAP,
  currentListSize)`), so it can never truncate below what pagination
  has already legitimately loaded into view.

  Files changed:
  `app/src/main/java/com/lastwave/app/ui/home/HomeViewModel.kt`

- **Duplicate/overlapping "now playing" notification on Android 10 (One UI 2.x).**
  `buildNotification()` used `Notification.DecoratedMediaCustomViewStyle`
  with a `MediaSession` attached, alongside a fully custom `RemoteViews`
  player (own artwork, title, artist, transport buttons). On Android 10 +
  Samsung One UI 2.x, SystemUI's older media-notification renderer drew
  its own full media chrome as a second layer instead of just framing the
  custom view, producing two overlapping players in the notification
  shade/quick controls.

  Now version-gated: Android 11+ keeps `DecoratedMediaCustomViewStyle`
  with the session attached as before; Android 10 and below uses
  `Notification.DecoratedCustomViewStyle` (no session tag on the
  notification itself). Lock screen controls, Bluetooth, Android Auto,
  and the in-app widget are unaffected, since they all read from
  `mediaSession` directly rather than this notification's `Style` object.

### Added
- **Offline playback priority across all screens (Fixes #31).**
  `MusicPlayer.resolveTrackAudioStream()` now checks the local Room database (`DownloadedTrackDao`) and verifies file presence on disk before attempting remote network resolution (Lossless / YouTube Music / InnerTube). When a track has already been downloaded, LastWave plays the local media file directly without making network calls, enabling seamless offline playback across Home, Search, Playlists, Album, and Artist screens and saving cellular data when online.

  Files changed:
  `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt`

- **Download state awareness and duplicate download prevention.**
  - Added `DownloadedTrackDao.findByTrackKey` and deduplication checks in `TrackDownloadManager.downloadTrack` to prevent duplicate download jobs, redundant network requests, and duplicate files (e.g. `(1).flac`) in MediaStore.
  - The 3-dot context menu sheet (`TrackContextMenuSheet`) now dynamically reflects the track's status (`Downloaded` with check icon, `Downloading…`, or `Download (Max Quality)`), giving instant visual feedback and preventing accidental re-downloads.

  Files changed:
  `app/src/main/java/com/lastwave/app/data/local/db/DownloadedTrackDao.kt`
  `app/src/main/java/com/lastwave/app/data/download/TrackDownloadManager.kt`
  `app/src/main/java/com/lastwave/app/ui/common/TrackContextMenuSheet.kt`

- **Direct navigation from download notifications to the Downloads screen.**
  `TrackDownloadManager` now fires pending intents with `ACTION_VIEW_DOWNLOADS` targeting `DownloadsScreen` (`AppRoute.Downloads`). Integrated an `AppRouteNavigator` singleton and `AppRouteNavBridge` into `NavGraph` and `MainActivity` so tapping download notifications opens the Downloads screen directly instead of only bringing the app to the foreground.

  Files changed:
  `app/src/main/java/com/lastwave/app/data/download/TrackDownloadManager.kt`
  `app/src/main/java/com/lastwave/app/MainActivity.kt`
  `app/src/main/java/com/lastwave/app/ui/navigation/AppRouteNavigator.kt`
  `app/src/main/java/com/lastwave/app/ui/navigation/NavGraph.kt`

## 2026-09-02 — musaibbhat120605

### Fixed
- **WebM/Opus downloads not showing metadata in external players/file managers.**
  `AudioTagWriter.embedIntoWebm()` previously appended the `Tags`/`Attachments`
  elements at the very end of the file, after all audio `Cluster` data. This
  produced structurally valid EBML, but many players and file managers only
  scan the header region of a WebM/Matroska file (stopping once they reach
  audio data) instead of reading the whole file, so the tags were effectively
  invisible outside the app.

  Metadata is now spliced in right before the first `Cluster`, matching where
  real muxers place it:
  - Any existing `SeekHead` is dropped instead of left with stale offsets —
    compliant readers fall back to a normal sequential scan when it's absent.
  - Any existing `Tags`/`Attachments` elements are removed so duplicates
    aren't left behind.
  - The `Segment` size field is patched to match the new layout.
  - If a `Cues` index is present (rare for YouTube's DASH audio, but possible
    for other muxed sources), the old end-of-file append is used instead,
    since rewriting `Cues` byte offsets safely is out of scope for this fix.

  Files changed: `app/src/main/java/com/lastwave/app/data/download/AudioTagWriter.kt`

### Fixed
- **Home screen (Last.fm) lag / stutter.**
  `HomeUiState.visibleRows()` (filters, day-groups, sorts, and dedupes the
  full track history) was being recomputed inline inside a Compose
  `remember` block, which runs on the UI thread. Last.fm's now-playing and
  recent-tracks polling ticks every 12–30 seconds, so every time a track
  scrobbled in, this fairly expensive rebuild ran right on the frame meant
  to update the screen, causing a visible stutter tied directly to
  scrobbling. On top of that, the "Recent" track list was never capped, so
  it kept growing (and getting more expensive to rebuild) the longer Home
  stayed open in a session.

  - `HomeViewModel` now recomputes the row list on a background dispatcher
    (`Dispatchers.Default`) and exposes it as its own `StateFlow`, so the UI
    thread just collects a finished list instead of building it.
  - The 30-second recent-tracks poll now caps the merged track history at
    500 entries instead of growing it indefinitely.

  Files changed:
  `app/src/main/java/com/lastwave/app/ui/home/HomeViewModel.kt`,
  `app/src/main/java/com/lastwave/app/ui/home/HomeScreen.kt`

### Fixed
- **Downloaded tracks appearing twice in the Downloads list.**
  `TrackDownloadManager.downloadTrack()` had no check against tracks that
  were already downloaded — it only guarded against the *same* download
  running twice concurrently (`activeKeys`), which is cleared as soon as a
  download finishes. Re-downloading a track you already had correctly
  overwrote the file on disk, but `downloadedTrackDao.insert()` always
  created a brand-new row: `DownloadedTrackEntity.id` is an
  autoincrement primary key with no other unique constraint, so
  `OnConflictStrategy.REPLACE` never had anything to actually collide
  with.

  - Added a normalized `trackKey` column (`"${artist}_${title}"`,
    lowercased/trimmed) with a **unique index**, so the database itself
    can no longer hold two rows for the same track.
  - Migration `10 → 11` backfills `trackKey` for existing rows, deletes
    any duplicate rows already present (keeping the most recently
    downloaded copy of each), then creates the unique index.
  - `downloadTrack()` now checks the database first; if the track is
    already downloaded and its file still exists, it skips re-downloading
    entirely instead of re-fetching and duplicating. If the file was
    removed outside the app, it falls through and re-downloads, and the
    unique index makes that insert safely `REPLACE` the stale row instead
    of duplicating it.

  Files changed:
  `app/src/main/java/com/lastwave/app/data/local/db/DownloadedTrackEntity.kt`,
  `app/src/main/java/com/lastwave/app/di/DatabaseModule.kt`,
  `app/src/main/java/com/lastwave/app/data/download/TrackDownloadManager.kt`

### Fixed
- **Skipping to the next track did nothing when playing from Downloads.**
  `DownloadsViewModel.playTrack()` started playback via `MusicPlayer.play()`,
  which always builds a single-track queue (`listOf(track)`) regardless of
  how many tracks are downloaded. So the moment you played anything from the
  Downloads screen, the player's queue had exactly one item — there was
  never a "next" track to advance to, so `next()` correctly found no
  following item and silently did nothing.

  `playTrack()` now builds the full queue from every currently downloaded
  track (in the same order shown on screen), starting at the tapped
  track's position, via `MusicPlayer.playQueue()` instead of `play()`.
  Next/previous now move through the rest of your downloads normally.

  Files changed:
  `app/src/main/java/com/lastwave/app/ui/settings/DownloadsViewModel.kt`
