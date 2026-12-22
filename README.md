<div align="center">

<img src="docs/badges/github_sponsors.svg" alt="GitHub Sponsors" height="22"> <img src="https://img.shields.io/badge/Android-10%2B%20%7C%20legacy%20Android%207%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android"> <img src="https://img.shields.io/badge/Windows-10%20%26%2011-0078D4?style=flat-square&logo=windows11&logoColor=white" alt="Windows"> <img src="https://img.shields.io/badge/Web-PWA%20%C2%B7%20any%20device-8B7BFF?style=flat-square&logo=pwa&logoColor=white" alt="PWA">

# Onyx Music

**An audiophile music player for Android, Windows, and the Web — with your own sync Hub, multi-source high-quality streaming &amp; downloads, clean-version detection, per-song / per-playlist overrides, one-click _Like all songs_, trustworthy shuffle, and Jam for friends nearby or by room code.**

[**Download the latest release**](https://github.com/leothefleo49/Onyx-Music/releases/latest) · [Project page](https://leothefleo49.github.io/Onyx-Music/) · [Last.fm sign-in page](https://leothefleo49.github.io/Onyx-Music-Callback/) · [Report a bug](https://github.com/leothefleo49/Onyx-Music/issues)

</div>

---

## Two GitHub Pages — what they are and why there are two

Onyx Music deliberately has **two** GitHub Pages sites. They have different jobs and link to each other:

| Page | URL | What it is |
| --- | --- | --- |
| **Onyx Music — project home** | <https://leothefleo49.github.io/Onyx-Music/> | This project's landing page (served from [`docs/index.html`](docs/index.html)): features, every download shape, Jam, platforms, and links to the callback page. Safe to redesign at any time. |
| **Onyx Music — Last.fm sign-in** | <https://leothefleo49.github.io/Onyx-Music-Callback/> | A single-purpose OAuth redirect page. Last.fm sends users here after approving sign-in; it forwards `?token=…` to `onyxmusic://auth-callback` to reopen the app. It stays on its original URL because Last.fm API apps have that callback URL registered, and it links back to the project page if the app is not installed. |

The project page links to the callback page (and explains the split); the callback page links back to the project page. Everything else ships from this one repository.

## One repository, one release train

`leothefleo49/Onyx-Music` is the single active repository. Every `vX.Y.Z` [GitHub Release](https://github.com/leothefleo49/Onyx-Music/releases) carries **all** platforms:

| Folder | What it contains |
| --- | --- |
| `/` (repo root) | **Android app** — Kotlin, Jetpack Compose, Media3/ExoPlayer, C++20/Oboe native audio DSP, release tooling and docs. |
| [`desktop/`](desktop/) | **Onyx Music Desktop** — Tauri 2 + Svelte + Rust (Windows x64 installer, MSI, portable ZIP), bundles Onyx Hub. |
| [`hub/`](hub/) | **Onyx Hub + Onyx Web PWA** — one Go binary: local account/sync server, diagnostics vault and the embedded cross-platform PWA served at `/app/`. |
| [`docs/`](docs/) | Project landing page ([`index.html`](docs/index.html)), legacy Last.fm redirect, badge assets. |

Archived reference repositories (read-only, clearly labelled, linking here):

- [`Onyx-Music-Desktop`](https://github.com/leothefleo49/Onyx-Music-Desktop) — desktop source now lives in [`desktop/`](desktop/) and ships from this repo's releases.
- [`Onyx-Hub`](https://github.com/leothefleo49/Onyx-Hub) — Hub/PWA source now lives in [`hub/`](hub/); its `v0.2.8` release mirrors the current Hub EXE and an Android APK.
- [`Onyx-Music-Callback`](https://github.com/leothefleo49/Onyx-Music-Callback) — powers the Last.fm redirect page above; kept at its original GitHub Pages URL.

## Download

Everything is on the [latest release](https://github.com/leothefleo49/Onyx-Music/releases/latest) with a `SHA256SUMS-<version>.txt` file:

| Need | Asset |
| --- | --- |
| Android 10+ phone / tablet | `Onyx-Music-<ver>-universal.apk` |
| Older Android 7–9 devices | `Onyx-Music-<ver>-android7.apk` (minSdk 24) |
| vivo / OriginOS media card | `Onyx-Music-<ver>-vivo-origin.apk` |
| Meta Quest 3 | `Onyx-Music-<ver>-quest3.apk` |
| Play Store bundle | `Onyx-Music-<ver>-play-store.aab` |
| Windows desktop | `Onyx-Music-Desktop-<ver>-x64-setup.exe`, `.msi`, `-portable.zip` |
| Hub + Web PWA server | `Onyx-Hub-0.2.8-windows-x64.exe` |
| Source / updater / checks | `Onyx-Music-v<ver>-source.zip`, `latest.json`, `SHA256SUMS-<ver>.txt` |

**Onyx Web (PWA):** run the Hub on your PC, then open `http://<hub-pc>:3769/app/` on your computer or `https://<your-tailscale-funnel>/app/` on a phone, tablet or Mac, sign in with your Onyx account and _Add to Home Screen_. It syncs your library, plays YouTube and Hub-downloaded tracks, publishes now-playing to your other devices and joins Jam rooms.

## Highlights

### Playback, sound &amp; polish
- **Clean versions that actually play** — with _Prefer clean_ selected, every path (Play button, row tap, auto-advance, preload, loader) resolves the clean version before audio opens. Clean-marked uploads are found and pinned even when YouTube Music has no non-explicit catalog twin.
- **Multi-source streaming &amp; downloads — if you can play it, you can download it** — YouTube Music, lossless add-on providers, Audius, SoundCloud, **Jamendo** (MP3/OGG and real **FLAC**) and the **Internet Archive** (FLAC/MP3/Ogg/AAC) back each other up. Every stream that plays is remembered (`PlaybackSourceMemory`) so a download can reuse the exact video id or direct provider URL; download candidate discovery is cached, paced and primary-artist-first so playlists download reliably even in large batches. You can also pin an exact audio source (YouTube Music result, YouTube video, Audius, SoundCloud, manual video id or direct URL) per song or per playlist.
- **Spotify Connect mirror downloads** — when Onyx is the Spotify Connect device, every mirrored track can be downloaded automatically (toggle in Silent Mirror settings, on by default) or with the *Download current track* button; Onyx fetches it from its own DRM-free sources.
- **Highlights that stick** — a fully downloaded playlist keeps its highlighted download button, and a shuffled playlist keeps its shuffle pill lit, across screen changes and app restarts until the playlist or downloads actually change.
- **Manual lyrics control** — per-song / per-playlist lyrics provider, plus pinning a local `.lrc` or `.txt` lyrics file that wins over every online provider.
- **Audiophile engine** — 24-bit Hi-Res Lossless FLAC add-ons, Bit-Perfect USB DAC output, 15-band Parametric EQ + AutoEQ presets, ReplayGain/LUFS normalization, DSD/soxr resampling, tempo &amp; pitch, 3-tier Automix and manual DJ remixing.
- **Car &amp; Android Auto aware zero-volume guard** — understands Bluetooth, Android Auto / car mode and USB projection; when the car controls volume, a phone at 0% no longer pauses playback or shows a stale warning.
- **Shuffle you can trust** — tapping a song always plays that song and shuffle orders the rest; shuffle is remembered per playlist and stays in sync with the engine state.

### Overrides — every song setting, everywhere
Every per-song setting can now be **playlist-specific** as well:

- **Per-song**: clean/explicit handling, audio source, lyrics source &amp; file, cover art, music video, Canvas, motion, default player view.
- **Per-playlist**: set any of those once for every song while the playlist plays.
- **Playlist-only song override**: inside a playlist, open a song's ⋮ menu → _Per-song settings_ → _Only in this playlist_ — that row differs only there and always beats the layers below.
- **Choose the winner**: _Song wins_ or _Playlist wins_ in Settings → Playback Overrides or the playlist settings dialog.
- Manage everything in **Settings → Playback Overrides** (Songs · Playlists · In playlists · Albums).

### Library, likes &amp; sync
- **Like all songs in one click** — playlist ⋮ menu → _Like all songs_. One atomic Liked Songs write, one YouTube Music like queue, mirrored to synced devices like individual hearts.
- **Liked Songs stay liked and in order** — order-preserving Hub sync with order-insensitive hashing, automatic repair of alphabetised lists from the like journal.
- **Onyx Hub sync** — playlists, Liked Songs, settings and playback state sync between Android, Desktop and Onyx Web PWA through your own Hub (LAN, Tailscale, Funnel or pair code). The Hub also stores redacted diagnostics bundles from your phone for remote troubleshooting.
- **Jam** — start or join by room code, or let devices on the same Wi-Fi within roughly 5–10 feet discover each other automatically (LAN probe/broadcast from Hub and Desktop). Android, Desktop and the Web PWA join the same room with synchronized queue, transport controls and chat.
- **Spotify &amp; YouTube Music integration** — Spotify silent Connect mirroring, generated / prompted playlist import, YT Music library/likes sync, stats hub, built-in scrobbler (Last.fm, ListenBrainz, imports) and skip insights per playlist.

## Repository layout (monorepo)

```text
.
├─ app/                  Android app (Kotlin, Compose, Media3, native audio in app/src/main/cpp)
├─ desktop/              Onyx Music Desktop (Tauri 2 · Svelte · Rust)
├─ hub/                  Onyx Hub (Go) + embedded Onyx Web PWA (hub/web/app)
├─ docs/                 GitHub Pages landing page, Last.fm redirect, badges, REPOS.md
├─ scripts/              Build and release helper scripts
└─ .github/workflows/    CI / release workflows
```

## Build from source

**Android** (JDK 17/21, Android SDK platform 37, build-tools 36/37, NDK 27, CMake 3.22.1):

```bash
./gradlew :app:assembleDebug
# release variants used for a release:
./gradlew :app:assembleRelease :app:bundleRelease
./gradlew :app:assembleRelease -PminSdk=24 -PtargetAbis=arm64-v8a,armeabi-v7a          # Android 7+
./gradlew :app:assembleRelease -PvivoOrigin=true -PtargetAbis=arm64-v8a                # OriginOS
./gradlew :app:assembleRelease -PtargetAbis=arm64-v8a                                  # Quest 3
```

Unit tests: `./gradlew :app:testDebugUnitTest` (regression suites live in `app/src/test/java/com/lastwave/app/`).

**Desktop** (Rust stable, Bun, Visual Studio C++ Build Tools on Windows):

```bash
cd desktop
bun install --frozen-lockfile
bun run tauri build
```

**Hub + PWA** (Go 1.22+):

```bash
cd hub
go test ./...
go build -trimpath -ldflags="-s -w" -o onyx-hub.exe .
```

## License &amp; attribution

Licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).
Derived from [Clash-Projects/LastWave-Native](https://github.com/Clash-Projects/LastWave-Native); upstream commit history and attribution are preserved. Onyx Music is not affiliated with YouTube, Google, Spotify, Apple or Last.fm.
