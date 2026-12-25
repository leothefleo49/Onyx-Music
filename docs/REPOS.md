# Onyx Music repositories and GitHub Pages

Onyx Music ships from **one active repository**: [`leothefleo49/Onyx-Music`](https://github.com/leothefleo49/Onyx-Music).

| Folder | What it is |
| --- | --- |
| `/` (repo root) | Android app (Kotlin, Compose, Media3) + release tooling/scripts |
| `desktop/` | Onyx Music Desktop (Tauri 2, Svelte, Rust), `latest.json` updater consumer, bundled Onyx Hub |
| `hub/` | Onyx Hub (Go single binary) + embedded **Onyx Web** PWA (`hub/web/app/`) |
| `docs/` | This GitHub Pages site (`index.html`), the Last.fm sign-in redirect (`auth-callback.html`), docs |

## Releases

All release assets are attached to one GitHub Release per version in `leothefleo49/Onyx-Music`:

- Android: `universal`, `android7` (minSdk 24), `vivo-origin`, `quest3`, `play-store.aab`
- Desktop: Windows x64 setup EXE, MSI, portable ZIP
- Hub: `Onyx-Hub-0.2.8-windows-x64.exe`
- `latest.json` (Desktop updater), `SHA256SUMS-<version>.txt`, and the full source archive
- `v1.6.44` (current): downloaded songs no longer skipped on percent-encoded local paths (auto-repair + stream fallback when a file is missing), honest "all downloaded" highlight, Music & lyrics sources preferences sheet, lyrics providers + current-song lookups no longer blocked in the background, Spotify track matching via Pathfinder search, Spotify playlist remove via `removeFromPlaylist`, "Sync to Spotify" (link Onyx playlists to a Spotify playlist, manual + automatic push), SDK 36+ GPU blur/RenderEffect disabled (Samsung Vulkan HWUI crash follow-up), Local songs/Downloads heroes only in All & Imported tabs
- `v1.6.43`: single-flight Spotify playlist fetch (libraryV3 + Home concurrently, bounded count hydration, cancellable HTTP calls, partial-pagination tail kept), Library refresh no longer waits on Liked Songs re-pagination and keeps the last good Spotify list, consistent shared-service badges on every Library card ("Onyx + YouTube Music", "Spotify + Onyx + YouTube Music"), YT Music / Spotify / Imported / Generated tabs list shared playlists, ANDROID_VR 400 cooldown + repair-pass early stop
- `v1.6.42`: Spotify library ordering by added date, bounded/coalesced Home + Library refresh (no infinite spinner, no request storms), cancel-aware metadata lane, persisted artwork miss cache, Android 16+ software-bitmap mitigation for the Samsung Vulkan HWUI crash, single repository + single GitHub Page (Last.fm callback on main Pages)
- `v1.6.41`: queue protection (floating-button hold no longer wipes the queue, playlist Play buttons toggle instead of rebuilding, row taps / menu Play jump inside the live queue, stale vivo card queue ids validated), single unambiguous now-playing chrome (queue-switch notice chip never shows a song title, mini player vs floating button exclusive from first frame), log-driven fixes (cancelled resolves no longer flagged as HIGH playback faults, zero-volume blocked Play shows feedback)
- `v1.6.40`: download search-burst fix (paced/cached candidate discovery, primary-artist queries, YouTube video fallback), PlaybackSourceMemory ("if it plays, it downloads"), Spotify mirror auto-download + manual download, Jamendo (FLAC) + Internet Archive (FLAC/MP3) sources, persistent "all downloaded" and shuffle highlights
- `v1.6.39`: clean-version fix for every playback path, per-playlist overrides with selectable priority + playlist-only song overrides, manual audio-source and lyrics-file pickers, one-click Like all songs, Audius + SoundCloud streaming fallbacks, car/Android Auto zero-volume guard fix, trustworthy per-playlist shuffle

## One GitHub Page

<https://leothefleo49.github.io/Onyx-Music/> is the single GitHub Pages site, served from `docs/` on `main`:

- `/` — landing page (features, downloads, Jam, platform table)
- `/auth-callback.html` — Last.fm sign-in redirect (`?token=` → `onyxmusic://auth-callback`); Last.fm's `cb` parameter points here on the same registered domain

There are no other Onyx Music repositories or Pages sites: the old `Onyx-Music-Desktop`, `Onyx-Hub` and `Onyx-Music-Callback` repositories have been retired and everything ships from `leothefleo49/Onyx-Music`.
