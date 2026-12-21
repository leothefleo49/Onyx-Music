<div align="center">

# Onyx Hub &nbsp;·&nbsp; Onyx Web PWA

**The self-hosted account, sync, diagnostics and Jam-discovery server for [Onyx Music](https://github.com/leothefleo49/Onyx-Music) — plus a complete cross-platform music PWA embedded in the same single Go binary.**

[**Onyx-Music (main repo &amp; releases)**](https://github.com/leothefleo49/Onyx-Music) · [Project page](https://leothefleo49.github.io/Onyx-Music/) · [Last.fm sign-in page](https://leothefleo49.github.io/Onyx-Music-Callback/) · [Download Hub](https://github.com/leothefleo49/Onyx-Hub/releases/tag/v0.2.8)

</div>

> [!IMPORTANT]
> **Why are there two Onyx repositories?** `Onyx-Hub` (this repository) is the **archived original home of the Hub/PWA server**, kept for reference and as a release mirror (`v0.2.8` carries the current `Onyx-Hub-0.2.8-windows-x64.exe`, source ZIP and an Android APK). The Hub/PWA source now lives in the single active monorepo **[`leothefleo49/Onyx-Music`](https://github.com/leothefleo49/Onyx-Music)** under [`hub/`](https://github.com/leothefleo49/Onyx-Music/tree/main/hub), and every new release — Android, Desktop, Hub and PWA — is published in [Onyx-Music Releases](https://github.com/leothefleo49/Onyx-Music/releases). The older `Onyx-Music-Desktop` repository is archived for the same reason.

> [!NOTE]
> **Why are there two GitHub Pages?** The [Onyx Music project page](https://leothefleo49.github.io/Onyx-Music/) is the landing page (features, downloads, Jam, platform table). The [Onyx Music Last.fm sign-in page](https://leothefleo49.github.io/Onyx-Music-Callback/) is a tiny OAuth redirect (`onyxmusic://auth-callback`) that stays at its original URL because Last.fm API apps have it registered. They link to each other and neither replaces the other.

---

## What Onyx Hub does

Onyx Hub is a local-first backend for Onyx Music on Android and Windows, and for **Onyx Web** on any browser. It stores account, playlist, Liked Songs, settings, download metadata, sync state and diagnostics on your own Hub PC under `%LOCALAPPDATA%\OnyxHub`.

| Capability | Details |
| --- | --- |
| **Accounts & devices** | Local owner account over loopback; paired devices get their own tokens. Devices identify themselves (e.g. `iPhone · Safari`, `Samsung SM-F766U`) and appear in the device list. |
| **Library &amp; settings sync** | `/api/v1/sync/push`, `/api/v1/sync/changes` with per-document versions, canonical JSON so Android/Windows/browser key order never causes upload loops, and order-preserving Liked Songs payloads with an order-insensitive equality hash. No-op pushes never wake devices. |
| **Live events** | Server-Sent Events at `/api/v1/events` wake clients when documents or playback change. |
| **File blobs** | Downloaded tracks are stored by SHA-256 and streamed from `/api/v1/blobs/{sha}` so phones, desktop and the PWA can play Hub downloads. |
| **Playback presence** | `POST /api/v1/playback/now` accepts now-playing beacons (in memory, never sync docs) with stale/out-of-order beacons ignored. |
| **Remote diagnostics** | Paired devices upload redacted debug bundles to `POST /api/v1/diagnostics` (newest 30 kept). Only loopback on the Hub PC can read `GET /api/v1/diagnostics` and `/api/v1/diagnostics/{name}` — never exposed through Funnel. |
| **Pairing &amp; reachability** | Nearby Quick Pair over LAN UDP discovery (port 3768), pair codes that resolve the Hub's reachable HTTPS URL (for example through Tailscale Funnel), and QR install page at `/install`. |
| **Jam discovery** | The Hub answers nearby-Jam LAN probes (UDP 3767) so phones and browsers on the same Wi-Fi — within a few feet of the Desktop host — can discover and join an open Jam room automatically. Manual room codes always work too. |
| **Embedded Onyx Web PWA** | Served at `/app/` from inside the binary (`go:embed`) — no separate web server or PWA repo. Root `/` and `/install` link to it. |

## Onyx Web (PWA)

1. Start the Hub on your PC, then open `http://<hub-pc>:3769/app/` locally or `https://<your-funnel-host>/app/` from a phone, tablet or Mac (Tailscale Funnel or LAN both work).
2. Sign in with an Onyx account. The browser registers itself as a device (for example `iPhone · Safari`), pulls the synced library over `/api/v1/sync/changes` (cached in IndexedDB for offline shell/library) and follows live changes via SSE.
3. On iOS Safari use **Share → Add to Home Screen**; on Android/desktop Chrome or Edge use **Install app**. It launches standalone with its own icon and service worker (`sw.js`).
4. **Playback:** YouTube tracks play through the YouTube IFrame API; tracks that match a Hub download stream from `/api/v1/blobs/{sha}`. Local-only device paths are shown as "App only". Now-playing beacons go to `POST /api/v1/playback/now`.
5. **Jam:** open the Jam tab, enter a room code (or pick a nearby room found through the Hub probe), see people/queue/chat and play the host's YouTube tracks in sync with Android and Desktop.
6. Works on iPhone/iPad, macOS, Windows, Linux, Android and any modern browser — so iOS/Mac friends can sync and Jam with you.

## Pairing and reachability

- **Nearby Quick Pair** discovers an enabled Hub on the same Wi-Fi.
- **Pair codes** can resolve the Hub's reachable HTTPS address for remote pairing. Configure a public URL on the Hub (for example through Tailscale Funnel); both devices need internet access.
- The PC hosting the Hub adopts its owner account over loopback only.

The phone and desktop keep their music data local; the Hub stores sync documents and uploaded files for this account.

## Sync behavior

- Playback beacons stay in memory and are not sync documents.
- The change log keeps only the newest snapshot per document, so clients receive the latest state whether they are current or returning after a long offline period.
- Large playlist JSON is canonicalised so key ordering between Android and Windows does not create repeated full-playlist writes.
- Push that changes no documents does not wake devices or flood the log; per-document change history is pruned by key.

## Build and test

```powershell
cd hub
go test ./...
go build -trimpath -ldflags="-s -w" -o onyx-hub.exe .
```

The PWA lives in `web/app/` (`index.html`, `app.js`, `app.css`, `sw.js`, `manifest.webmanifest`, icons) and is embedded with `go:embed`. Current version: **0.2.8**.

## Repository map

- **Main development &amp; all releases:** [`leothefleo49/Onyx-Music`](https://github.com/leothefleo49/Onyx-Music) → [`hub/`](https://github.com/leothefleo49/Onyx-Music/tree/main/hub) · [Releases](https://github.com/leothefleo49/Onyx-Music/releases)
- **This archived repo:** [`leothefleo49/Onyx-Hub`](https://github.com/leothefleo49/Onyx-Hub) · [v0.2.8 release mirror](https://github.com/leothefleo49/Onyx-Hub/releases/tag/v0.2.8)
- **Archived desktop repo:** [`leothefleo49/Onyx-Music-Desktop`](https://github.com/leothefleo49/Onyx-Music-Desktop)
- **Project page:** <https://leothefleo49.github.io/Onyx-Music/> · **Last.fm sign-in page:** <https://leothefleo49.github.io/Onyx-Music-Callback/>

## License

GNU General Public License v3.0 (GPL-3.0), like the rest of Onyx Music. Onyx Hub is not affiliated with YouTube, Google, Spotify, Apple or Last.fm.
