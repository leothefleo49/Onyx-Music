## Onyx Music 1.6.26 - pre-update log backup, cleaner diagnostics, smarter Hub reconnect

### Logs saved on your PC, then reset right before every update
- **Before the Android installer session is committed** for an update, Onyx builds a full redacted diagnostics bundle and uploads it to your paired Onyx Hub PC first.
- **Only after the bundle is safely stored on the PC** does Onyx reset the phone logs: flight timeline, operational app log, crash records and the detected-bug list start fresh for the new version. One `update.pre_install` record in the fresh log documents the handoff.
- If the Hub is unreachable or you are signed out, the backup is skipped and local logs are kept (never lost); the update itself is never blocked (upload wait is bounded to 45 seconds).
- **Desktop 1.6.26 does the same for PC logs**: right before launching the update installer it saves a desktop diagnostics zip (session logs + crash reports) to the Hub PC, then wipes the local log files and starts a fresh session log.
- The 6-hourly / post-update automatic diagnostics upload is unchanged and now also benefits from the clean log window after each update.

### Fewer false alarms, clearer failure reasons
- Auto-bug reports no longer flag healthy `external_play`, volume, audio-route or preload telemetry as HIGH `PLAYBACK_FAULT` (for example headset/Bluetooth play while paused logging `statePlaying=false error=false`). Real failures (IOException, HTTP errors, stalls, timeouts, `Playback error` entries) are still reported.
- Stream resolution failures now include a short single-line `reason=` (for example "No playable match found" or "Timed out resolving audio") in flight logs and logcat, so skipped tracks can be diagnosed without a stack trace.

### Hub sync while away from home
- On cellular (not Wi-Fi), Hub reconnection now tries your public HTTPS / Tailscale address first and LAN addresses last; when every candidate fails it backs off for 20 seconds instead of letting each sync loop hammer every dead LAN IP. This removes the `SocketTimeoutException` error storms and speeds up reconnects when you leave home. On Wi-Fi LAN addresses still come first.

### Notes
- Version bump to **1.6.26** (versionCode 75). Windows Desktop 1.6.26 bundles **Onyx Hub 0.2.8**, which ships **Onyx Web** at `/app/`: a cross-platform PWA (iPhone/iPad, macOS, Android, Windows, any browser) with your synced library, Hub download playback, now-playing beacons and LastWave Jam rooms. Hub 0.2.8 is also published separately.
- Carries every 1.6.25 change (Spotify Home / Made For You / AI generated playlists in the Spotify list, Skip insights in Stats and per-playlist), all 1.6.24 ANR/OOM/likes consistency fixes and the 1.6.23 Tesla/Bluetooth resume fixes. The existing release keystore is unchanged.
