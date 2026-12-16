## Onyx Music 1.6.22 — startup storm fix, remote diagnostics, all build variants

### Verified on-device fixes (from a live Tailscale ADB capture)
- **Startup network storm eliminated.** The 1.6.21 launch fired **507 YouTube `/search` requests in 70 seconds** plus 31 `/browse` calls because playlist videoId backfill re-searched every unpinned track on every launch. Backfill is now bounded to 12 paced lookups per foreground launch, at most 6 playlists, never in the background, and logs how many IDs it pinned.
- **No more full download re-scan each launch.** A filename-based "Artist - Title" key check skips `MediaMetadataRetriever` for files already in the downloads database (~830 metadata reads on the measured launch).
- **Hub address probing serialized.** Concurrent sync loops could each probe every unreachable candidate at once (208 `/api/health` calls in a 5-minute phone log). Probes now run one at a time, try the last known-good URL first, and HTTP errors no longer discard a working URL. The 1.6.21 phone capture showed zero `/api/health` bursts after the earlier cache fix.

### Remote diagnostics over Onyx Hub (works over Tailscale)
- **Automatic redacted diagnostics upload:** after startup, after every app update (logs from the version that was just replaced are kept), and every 6 hours, the app uploads a diagnostics zip to the paired Onyx Hub. It contains the Flight Recorder timeline/JSONL, app logs, crash records, playback diagnostics, startup trail, auto-bug report and process logcat.
- **Read them on the PC only:** Onyx Hub 0.2.7 stores the newest 30 bundles in `%LOCALAPPDATA%\OnyxHub\diagnostics`. `GET http://127.0.0.1:3769/api/v1/diagnostics` lists them; `GET /api/v1/diagnostics/{name}` downloads one. Requests through Tailscale Funnel are rejected (403).

### All Android/Quest build variants on this release
- Universal APK and Play Store AAB.
- Android 7.0+ legacy APK (`-PminSdk=24`).
- vivo Origin Island APK (`-PvivoOrigin=true`, package `com.tencent.qqmusic`).
- Meta Quest 3 APK (arm64-v8a).
- Matching Windows desktop 1.6.22 (bundles Hub 0.2.7) and Hub 0.2.7.

macOS and Linux desktop builds require native runners (WSL/Docker were unavailable on this PC), so only Windows is attached for desktop in this release.
