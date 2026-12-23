<div align="center">

# Onyx Music Desktop

**The native Windows desktop companion to [Onyx Music](https://github.com/leothefleo49/Onyx-Music) — Tauri 2 + Svelte + Rust, with the Onyx Hub / Web PWA server bundled inside.**

[**Download for Windows**](https://github.com/leothefleo49/Onyx-Music/releases/latest) · [Main repository](https://github.com/leothefleo49/Onyx-Music) · [Project page](https://leothefleo49.github.io/Onyx-Music/) · [Last.fm sign-in page](https://leothefleo49.github.io/Onyx-Music/auth-callback.html)

</div>

> [!NOTE]
> Onyx Music Desktop is developed in [`desktop/`](https://github.com/leothefleo49/Onyx-Music/tree/main/desktop) of the single **Onyx-Music** repository. Android, Desktop, Hub + Web PWA and all releases ship together from there; this folder is the full Windows desktop source.

## What Onyx Music Desktop includes

| Area | Highlights |
| --- | --- |
| **Playback** | Stream tracks and videos from YouTube Music, native video playback, background audio with system media controls, skip silence, sleep timer, reliable queue &amp; shuffle (clicked song always plays first). |
| **Multi-source audio** | High-quality streaming and downloads with fallbacks — YouTube Music, lossless add-on providers, Audius and SoundCloud — plus a manual audio source picker per song / playlist, clean-version matching, and local `.lrc` lyrics files. |
| **Audiophile audio** | libmpv-based playback, Bit-Perfect output, Lossless FLAC add-on support, 15-band parametric EQ + AutoEQ presets, ReplayGain / LUFS normalization, tempo &amp; pitch, Automix transitions. |
| **Lyrics &amp; visuals** | Millisecond-synced lyrics (line + word timing), romanization, translation, multiple lyrics providers per song/playlist, album art, Canvas/animated backgrounds, Fluent / WinUI-inspired glass UI with light, dark and pure-black themes. |
| **Library &amp; sync** | Full library management, Spotify account login / liked songs / generated playlist merge, public playlist import (Spotify, Apple Music, YouTube Music), local &amp; cloud playlists, custom tags and cover art, and **Onyx Hub sync** with Android and the Web PWA (playlists, Liked Songs order, settings, playback, downloads). |
| **Overrides** | Every per-song setting can also be set per playlist, with user-selectable priority (song wins vs playlist wins) and playlist-only per-song overrides — synced with the main repo's data model. |
| **Jam &amp; social** | Listen together in real time by room code or via nearby discovery (the Desktop host broadcasts its open Jam room on the LAN so nearby phones and browsers can join), in-room chat, Discord Rich Presence, Last.fm scrobbling. |
| **Bundled Hub + PWA** | The Windows installer bundles **Onyx Hub 0.2.8** with the embedded **Onyx Web PWA** so iPhone/iPad/Mac/other devices can sync and Jam with you. |

## Install

Download the latest Windows x64 build from the [Onyx-Music releases page](https://github.com/leothefleo49/Onyx-Music/releases/latest):

- `Onyx-Music-Desktop-<version>-x64-setup.exe` — installer
- `Onyx-Music-Desktop-<version>-x64.msi` — MSI package
- `Onyx-Music-Desktop-<version>-x64-portable.zip` — portable build (keep `assets/` and `libmpv/` beside `lastwave.exe`)
- `latest.json` — auto-updater manifest (the app also updates itself from Onyx-Music releases)

## Build from source

Prerequisites: Rust stable, Bun, Visual Studio C++ Build Tools (Windows), and libmpv as staged by the build script.

```bash
git clone https://github.com/leothefleo49/Onyx-Music.git
cd Onyx-Music/desktop
bun install --frozen-lockfile
bun run tauri build
```

For development with hot reload: `bun run tauri dev`.

## Credits &amp; license

GNU General Public License v3.0 (GPL-3.0). Onyx Music Desktop is derived from the LastWave Desktop project and builds on open-source work including [Tauri](https://v2.tauri.app/), [media_kit](https://github.com/media-kit/media-kit) / libmpv, [Limusic](https://github.com/chenyandian/Limusic), [ytm-rs](https://github.com/grapedjuice/ytm-rs), [LRCLIB](https://lrclib.net/) and [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor). Not affiliated with YouTube, Google, Spotify, Apple or Last.fm.
