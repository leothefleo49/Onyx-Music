## Onyx Music 1.6.21 — playback, sync and diagnostics

### Playback & Bluetooth
- **Bluetooth handoffs stop re-buffering.** A BT→BT route report (including route-key flaps for the same headset) no longer forces a same-position seek; the sink is only re-anchored when audio is actually stalled.
- **Noisy-pause auto-resume fixed.** Bluetooth/noisy pauses stored a prefixed route key that never matched the collector's device key, so reconnecting could auto-resume onto the same device. Both sides now compare the same key.
- **No surprise auto-advance after a pause.** Radio/Discover refills that arrive after the last track reaches its tail no longer start the next song when playback was paused by you, Bluetooth, or audio focus.
- **Pauses clear stale buffering**, so Discord Rich Presence, desktop remote now-playing and wake-locks stop believing a paused player is still playing.
- **Downloaded songs play from disk first.** The next queued track now checks the downloaded copy before any YouTube/lossless preload, so a downloaded song that is next starts instantly from storage instead of streaming.
- **Skip and error trail.** Every auto-advance logs the expected next song vs what actually advanced and why; route-change resumes log "confirmed" vs "silent"; playback errors go to the persisted diagnostics log.

### Cross-device sync and battery
- **Works with Onyx Hub 0.2.6** to stop the every-20-seconds sync loop: no-op pushes no longer wake devices, canonical echoes no longer re-trigger uploads, and idle polling is slower.
- **Less radio/CPU in the background:** the working Hub URL is cached instead of probing `/health` on every tick, playback beacons stop while paused, and the playback ticker/AVRCP checks back off to 1.5 s / 15 s when idle.
- **Desktop 1.6.21** fixes the stale updater version, remote playback polling and bundles the new Hub.

### Search, home and diagnostics
- **Search in All merges Spotify/Deezer catalog tracks** with YouTube results (the playable YouTube row wins) and falls back to lyrics only when nothing strongly matches the title/artist. Failed providers are recorded instead of looking like "no results".
- **Logs now record expected vs actual outcomes** (`FlightRecorder.recordOutcome`): search query/result count/top hits/latency, home feed shelf counts/load time, download outcomes and Hub sync passes.
- **Detailed diagnostics are ON by default** on every install (Flight Recorder, Automatic Bug Detector, verbose log) and remain toggleable in Developer Options.
- **Swipe-to-queue feedback:** the backdrop flips colour/icon and text changes from "Keep swiping…" to "Release to add to queue" once the trigger is crossed (with the arming haptic).

The Windows/Linux/macOS ARM release runners were not run in this window and there is no native iOS target. The universal APK, Play Store AAB, Windows desktop packages and Hub binary are attached to the matching releases.
