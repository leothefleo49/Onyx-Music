## Onyx Music 1.6.28 - crash/lag fixes, Spotify Home discovery fixed, single repo

### Native crash + GPU/memory lag fixes (found in the 23:05 tombstone)
- **Crash cause**: `SIGBUS` in `libhwui.so` (`GrVkResourceProvider::checkCommandBuffers` -> `GrVkGpu::submitCommandBuffer`) on the RenderThread. The phone is on Android 17 where HWUI renders through **Skia Vulkan**; the app was holding ~729 MB RSS with ~244 MB of GPU textures while the liquid-glass backdrop blur/lens layers were active.
- **Liquid Glass is now off by default on Android 16+ (SDK 36+)** and the glass drawing capability is disabled there, so translucent surfaces fall back to the lightweight solid style. This removes the heavy offscreen blur/lens layers that drove GPU memory, RenderThread jank (9.4% janky frames, 99th percentile 150 ms) and the Vulkan command-buffer crash. On Android 15 and below it stays on as before. Settings explains why it is off on Android 16+.
- Also cuts the 400-500 ms GC spikes: see the feed/recommendation fixes below.

### Spotify Home / prompted playlists: root cause found and fixed
- The logs (`Spotify playlists refreshed: library=161 home=0`) showed why generated/prompted playlists never appeared: a REST Web API 429 (`/v1/me/playlists`) set the **global** rate-limit flag, which immediately skipped the Pathfinder Home-feed fetch. Pathfinder itself was healthy (all 200s).
- **Separated REST Web API backoff from Pathfinder backoff** (`webApiRateLimitedUntilMs`): a Web API 429 now only pauses Web API calls, and the Home feed query always runs. This unlocks Discover Weekly, Daily Mixes, Made For You and prompted/AI playlists in the Spotify playlist list.
- Added precise Home-feed diagnostics: missing home hash, GET/POST variant used, response size, whether `sectionContainer` exists, and parsed playlist names/IDs.
- Manual import by link worked on device (prompted playlist `37i9dQZF1FwSZCZCz8Ewtr` imported); the Web API 429 on that path now also no longer blocks Pathfinder for 35 seconds.

### Home feed / "slow to play" performance
- **Recommendation storm fixed**: `RecommendationRepository` was matching up to 24 Spotify candidates per seed, each via multiple InnerTube searches (67 `/search` requests and a 2nd batch on every Home refresh). It now matches at most **8** candidates and caches results per seed for 15 minutes.
- **Sticky discovery seed**: the Spotify-seeded discovery seed stays the same for 20 minutes so refreshes reuse the cached recommendations; "Because you listen" reuses the discovery batch instead of launching a second search batch, and the single radio search is the only fallback.
- **Album art backfill** reduced to at most 8 albums with a 1.5 s budget (each album page is a large InnerTube response); artist/album verification caches from 1.6.27 remain persisted on disk.
- **Diagnostics noise**: the remaining Last.fm debug logs in `GenerateRepository` are now one-line messages instead of stack traces, removing false `EXCEPTION_LOGGED` entries from auto-bug reports.

### One repo
- Android, Desktop (`desktop/`), Hub + Onyx Web PWA (`hub/`) and docs now live in the single **Onyx-Music** repository. All release assets (Android APKs/AAB, Desktop setup/MSI/portable, Hub EXE, updater `latest.json`, checksums, full source zip) are published from that one release. The old `Onyx-Music-Desktop` and `Onyx-Hub` repos are archived.

Version **1.6.28** (Android versionCode 77), signed with the same release keystore. Carries all 1.6.26/1.6.27 fixes (pre-update log backup + reset, update dialog never re-asks to authenticate mid-install, manual Spotify link import, playback priority lane, lyrics backoff, cellular Hub reconnect backoff, etc.).
