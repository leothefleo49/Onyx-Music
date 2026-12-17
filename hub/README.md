# Onyx Hub

Current release: v0.2.8. Adds **Onyx Web**, a cross-platform PWA served by the
Hub at `/app/` for iPhone/iPad, macOS, Android, Windows and any modern browser:
sign in with the Onyx account, sync playlists and Hub downloads, play YouTube
tracks or downloaded blobs, announce now-playing to other devices and join
LastWave Jam rooms (`wss://jam.clashgram.org/ws`). The PWA is embedded in the
single Hub binary — no extra files to deploy. Root and `/install` pages now link
to Onyx Web.

v0.2.7 added `POST /api/v1/diagnostics` for paired devices to store redacted
debug bundles (readable only from the Hub PC via loopback `GET
/api/v1/diagnostics` and `/api/v1/diagnostics/{name}`). Sync pushes that change
no documents do not wake devices or flood the log, per-document change history
is pruned by key, and out-of-order playback beacons are ignored.

Onyx Hub is the local account and sync service used by Onyx Music on Android
and Windows. It stores account, playlist, download metadata, and sync state on
the Hub PC under `%LOCALAPPDATA%\OnyxHub`.

## Build

```powershell
go build -trimpath -ldflags="-s -w" -o onyx-hub.exe .
```

## Onyx Web (PWA)

- Open `http://<hub>:3769/app/` on the PC or `https://<your-funnel>/app/` on a
  phone/tablet/Mac. Add to Home Screen (iOS Safari: Share → Add to Home Screen)
  for a standalone app icon.
- Sign in with an existing Onyx account/password; the browser registers itself
  as a device (for example "iPhone · Safari"), pulls the synced library over
  `/api/v1/sync/changes` (cached in IndexedDB) and listens for live changes via
  SSE (`/api/v1/events`).
- Playback: YouTube tracks use the YouTube IFrame API; tracks matching a Hub
  download stream `/api/v1/blobs/{sha}`. Local-only device paths stay
  "App only". Playback beacons go to `POST /api/v1/playback/now`.
- Jam: enter a room code on the Jam tab. The browser connects to LastWave Jam,
  lists people/queue/chat and plays the host's YouTube tracks in sync.

## Pairing and reachability

- Nearby Quick Pair discovers an enabled Hub on the same Wi-Fi.
- Pair codes can resolve the Hub's reachable HTTPS address for remote pairing.
  The Hub must have a public URL configured (for example, through Tailscale
  Funnel), and both devices need internet access.
- The PC hosting the Hub adopts its owner account over loopback only.

The phone and desktop keep their music data local. The Hub stores sync
documents and uploaded files for this account.

## Sync behavior

Playback beacons remain in memory and are not sync documents. The change log
keeps only the newest snapshot for each document; clients still receive the
latest state whether they are current or returning after a long offline period.
Large playlist JSON is canonicalized so key ordering between Android and
Windows does not create repeated full-playlist writes.
