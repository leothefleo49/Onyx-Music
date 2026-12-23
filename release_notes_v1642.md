# Onyx Music 1.6.42

**Library shows newly added Spotify playlists in order, pull-to-refresh always finishes, the request storms behind the "infinite loading" are fixed, the Samsung Vulkan artwork crash is mitigated, and all Onyx Music repos are consolidated into one.**

## Library: new Spotify playlists appear at the top / in order
- **Root cause:** the Library's unified list sorted Onyx/YT playlists by `createdAt` when never played, but live Spotify playlists only by play history — so a newly added Spotify playlist had recency `0` and sank below every old local/YT playlist.
- **Fix:** shared `libraryRecencyMs(recencyMap, createdAtMs, keys…)` now gives Spotify cards the same rule (latest play, else `addedAt` date from Spotify's library). New Spotify playlists appear at the top in date order, and the header counts/links stay accurate.

## Manual refresh no longer spins forever
- **Home / Feed pull-to-refresh:** repeated pulls used to cancel the in-flight load and re-fire the whole heavy feed batch (the 19:38 device log shows ~226 YTM browse + 129 YTM search + 159 Spotify requests in 10 minutes with **no completed feed load**). Refreshing while a refresh is already running now coalesces instead of cancelling/restarting, and every Home load has a 25 s hard cap (plus per-request timeouts on the first batch) so the spinner always ends with either fresh data or a clear "timed out, showing latest loaded items" message.
- **Library refresh:** YT Music refresh and Spotify sync now run in parallel with hard timeouts (8 s / 12 s), the list is repainted from Room/live flows as soon as they return, `isRefreshing` is always cleared, and repeat pulls are coalesced. `loadSpotifyPlaylists` and `SpotifyLikedSongsSync.syncNow` (likes ≤ 25 s, playlists ≤ 15 s) are bounded so one slow Spotify pagination can never hold the mutex or the spinner hostage.
- **Cancelled requests no longer clog the 4-slot metadata lane:** the network priority interceptor acquired its semaphore with a blocking `acquire()`; cancelled requests from an abandoned refresh stayed parked in the FIFO queue and starved the next refresh / Library sync / artwork (the "loads infinitely, nothing happens" feel). It now waits in short slices and aborts the instant OkHttp cancels the call.
- **Artwork lookup storm stopped:** the 09:10 cold-start log showed ~200 artwork requests in 2 minutes (199 YT searches + 106 iTunes/Deezer hits) because every visible tile without cached art re-probed every provider on every launch. Persisted "no cover found" results are now honoured for 3 days (and new misses are persisted), cutting repeat cold-start bursts dramatically.

## Crash fix: Samsung Vulkan HWUI (app stopped playing / restarted)
- The 22 Dec bundle contained a native crash at 10:10:38 while a song was playing: `SIGSEGV` in `RenderThread` → `libhwui.so` → `/vendor/lib64/hw/vulkan.samsung.so` (`GrVkPipelineState::setAndBindTextures` inside `FillRectOpImpl::onExecute`) — the system killed the active playback session.
- **Mitigation:** on Android 16+ (where Samsung renders HWUI through the Vulkan driver) Coil now decodes artwork to software bitmaps (`allowHardware(false)` in the app ImageLoader and `StaticArtworkHero`) so artwork is never bound as an AHardwareBuffer texture on that buggy path. Older Android versions keep hardware bitmaps.

## One GitHub repository, one GitHub Page
- The Last.fm sign-in redirect moved to the main GitHub Pages site: `https://leothefleo49.github.io/Onyx-Music/auth-callback.html` (served from `docs/auth-callback.html`, already live); the app's `LAST_FM_AUTH_CALLBACK_URI` now points there.
- Docs, READMEs and the project page now describe a single repository (`leothefleo49/Onyx-Music`) and a single GitHub Page; references to the retired `Onyx-Music-Callback`, `Onyx-Music-Desktop` and `Onyx-Hub` repos were removed, and the old callback Pages site is disabled.

## Also
- `FeedViewModelChipsAndPaginationTest` was 14/20 failing in CI-style runs because JVM tests never set `AppVisibility` foreground; added a test-only visibility hook and a new regression test for refresh coalescing — all 21 tests pass.
- New `V1642RegressionTest` (3 tests: Spotify playlist ordering recency, recency edge cases, single-page Last.fm callback URL).

## Release details
- Version **1.6.42** (Android versionCode **91**; Desktop 1.6.42; Hub 0.2.8).
- Assets: four signed APKs (`universal`, `android7`, `vivo-origin`, `quest3`), `play-store.aab`, Desktop setup EXE / MSI / portable ZIP, Hub EXE, full source ZIP, `latest.json`, `SHA256SUMS-1.6.42.txt`.
- Tests: V1.6.38–1.6.42 regression suites, playback.*, ui.feed.* (21/21), QueueFeaturesTest, data.spotify.* and diagnostics.* — 483 tests, only the pre-existing `DiagnosticsAndCircuitBreakerTest` 429-vs-expected-third-party case failing (unrelated: its 429 storm uses `api-partner.spotify.com`, which the detector deliberately treats as an expected upstream rate limit).
