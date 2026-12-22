# Onyx Music repositories and GitHub Pages

Onyx Music ships from **one active repository**: [`leothefleo49/Onyx-Music`](https://github.com/leothefleo49/Onyx-Music).

| Folder | What it is |
| --- | --- |
| `/` (repo root) | Android app (Kotlin, Compose, Media3) + release tooling/scripts |
| `desktop/` | Onyx Music Desktop (Tauri 2, Svelte, Rust), `latest.json` updater consumer, bundled Onyx Hub |
| `hub/` | Onyx Hub (Go single binary) + embedded **Onyx Web** PWA (`hub/web/app/`) |
| `docs/` | This GitHub Pages site (`index.html`), support pages (legacy Last.fm OAuth redirect), docs |

## Releases

All release assets are attached to one GitHub Release per version in `leothefleo49/Onyx-Music`:

- Android: `universal`, `android7` (minSdk 24), `vivo-origin`, `quest3`, `play-store.aab`
- Desktop: Windows x64 setup EXE, MSI, portable ZIP
- Hub: `Onyx-Hub-0.2.8-windows-x64.exe`
- `latest.json` (Desktop updater), `SHA256SUMS-<version>.txt`, and the full source archive
- `v1.6.41` (current): queue protection (floating-button hold no longer wipes the queue, playlist Play buttons toggle instead of rebuilding, row taps / menu Play jump inside the live queue, stale vivo card queue ids validated), single unambiguous now-playing chrome (queue-switch notice chip never shows a song title, mini player vs floating button exclusive from first frame), log-driven fixes (cancelled resolves no longer flagged as HIGH playback faults, zero-volume blocked Play shows feedback)
- `v1.6.40`: download search-burst fix (paced/cached candidate discovery, primary-artist queries, YouTube video fallback), PlaybackSourceMemory ("if it plays, it downloads"), Spotify mirror auto-download + manual download, Jamendo (FLAC) + Internet Archive (FLAC/MP3) sources, persistent "all downloaded" and shuffle highlights
- `v1.6.39`: clean-version fix for every playback path, per-playlist overrides with selectable priority + playlist-only song overrides, manual audio-source and lyrics-file pickers, one-click Like all songs, Audius + SoundCloud streaming fallbacks, car/Android Auto zero-volume guard fix, trustworthy per-playlist shuffle

## Two GitHub Pages

Onyx Music has two GitHub Pages sites with different jobs. They link to each other:

| Page | URL | Why it exists |
| --- | --- | --- |
| Onyx Music project page | <https://leothefleo49.github.io/Onyx-Music/> | Landing page (features, downloads, Jam, platform table), served from `docs/index.html` on `main`. Redesignable at any time. |
| Onyx Music Last.fm sign-in | <https://leothefleo49.github.io/Onyx-Music-Callback/> | Tiny OAuth redirect (`?token=` → `onyxmusic://auth-callback`) that must stay at its original URL because Last.fm API apps have it registered. Hosted from the archived `Onyx-Music-Callback` repo; links back to the project page. |

## Archived repositories (reference mirrors, all point to Onyx-Music)

- `Onyx-Music-Desktop` — desktop-only history, last standalone release `v1.6.27`; source now in [`desktop/`](../desktop). Its README explains the split and links to Onyx-Music.
- `Onyx-Hub` — original Hub/PWA repo; `v0.2.8` release mirrors the current Hub EXE, source ZIP and an Android APK. Source now in [`hub/`](../hub). Its README explains the split and links to Onyx-Music.
- `Onyx-Music-Callback` — powers the Last.fm sign-in GitHub Page above; kept unarchived only for that URL's stability, source of truth is `docs/lastfm/auth-callback.html`.
