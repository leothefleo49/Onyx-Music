# Onyx Music 1.6.43

**Spotify playlists actually appear now, the Library refresh finishes in seconds and updates, every card shows which services a playlist is shared to, and the YT Music / Spotify tabs show shared playlists instead of only ones created there.**

## The crash from the logs
- The "crashed for no reason" report matches the **22 Dec 10:10:38 native crash** saved in the 1.6.41 bundle: `SIGSEGV` in `RenderThread` -> `libhwui.so` (`GrVkPipelineState::setAndBindTextures`) -> `/vendor/lib64/hw/vulkan.samsung.so` while music was playing (the system stopped the active playback session).
- **1.6.42 (installed 06:47 on 23 Dec) already mitigates it** - Android 16+ artwork is decoded to software bitmaps so it is never bound as an AHardwareBuffer texture on the buggy Samsung Vulkan path. The new 1.6.42 session logs show a clean start ("Previous session ended normally/at update"), **no crash and no auto-bugs**.
- Same logs, extra hardening: `ANDROID_VR /player` rejects even the clean-context request with HTTP 400 on this device, and startup `videoIdRepair` was firing it twice per check (40 x `InnerTube 400 for ANDROID_VR` in 30 s). Such clients are now skipped for 10 minutes so lookups go straight to the working client, and the background repair pass stops after 3 unavailable lookups in a row instead of grinding through its whole budget.

## Why Spotify playlists were missing - and the refresh heart that never updated
- **Three fetches at once, all timing out.** On cold start the live sync, Library `loadSpotifyPlaylists` and foreground resume each ran their own `libraryV3` + Home pagination (24 Pathfinder GET + 5 POST in 22 s; `library=161 home=60` only finished 22.6 s after launch), while `api.spotify.com/v1/me/playlists` returned 429 again. The 10 s / 15 s timeouts expired, `loadSpotifyPlaylists` fell back to an empty list, and the UI replaced your Spotify cards with just "Liked Songs". Now there is **one shared (single-flight) fetch**: library pages and Home feed run concurrently, the list is published as soon as it arrives, and missing track counts hydrate in a bounded 2.5 s second pass. A failed or timed-out fetch keeps the last known list instead of wiping it.
- **Refresh waited on Liked Songs first.** `refreshLibrary()` ran `syncNow(force = true)`, which re-paginated thousands of Liked Songs (~70 pages, 25 s budget) before it ever reached playlists - under a 12 s refresh timeout, so the timeout cancelled it during likes, playlists were never refreshed, and the spinner ran the full clock. Network calls were also blocking `execute()`, so coroutine timeouts could not cancel them. Now:
  - Library refresh runs YT Music (8 s cap) and Spotify playlists (15 s cap) in parallel and repaints from Room/live flows;
  - Spotify playlist refresh is its own fast pass (no liked-songs re-pagination);
  - Liked Songs sync runs in the background (head-check first, full pagination only when your likes actually changed);
  - Spotify HTTP calls are cancellable, and partial pagination keeps the cached tail so no playlist silently disappears.

## Library: shared playlists make sense everywhere
- **Every card now shows its services:** "Onyx" or "Onyx + YouTube Music" on your local lists (Onyx playlists mirror to YouTube Music automatically), "YouTube Music" on YouTube-only lists, and "Spotify", "Spotify + Onyx" or "Spotify + Onyx + YouTube Music" on Spotify cards. A Spotify playlist shows "+ Onyx" when it is also in Onyx and "+ YouTube Music" when that Onyx copy is mirrored/linked to YouTube Music - no more unexplained mix of "Spotify + Onyx" and bare "Spotify".
- **YT Music tab** lists everything available on YouTube Music, not just lists imported from it: YouTube-only lists, Onyx lists mirrored/linked to YouTube Music, and Spotify cards shared with YouTube Music.
- **Spotify tab** lists every live Spotify card including the shared "Spotify + Onyx (...)" ones and Liked Songs.
- **Imported** also shows Spotify lists that are imported into Onyx; **Generated** also shows Spotify Home / Made-For-You mixes.

## Release details
- Version **1.6.43** (Android versionCode **92**; Desktop 1.6.43; Hub 0.2.8).
- New `LibraryMerge.kt` (`mergeLibrarySources`, service badges, filter predicates) and `V1643RegressionTest` (8 tests).
- Assets: four signed APKs (`universal`, `android7`, `vivo-origin`, `quest3`), `play-store.aab`, Desktop setup EXE / MSI / portable ZIP, Hub EXE, full source ZIP, `latest.json`, `SHA256SUMS-1.6.43.txt`.
