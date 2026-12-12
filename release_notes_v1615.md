## Onyx Music 1.6.15 — Android playback beacon hotfix

### PC showing "Paused" while the phone is playing
- The PC now gets its playing/paused flag from the same `MusicPlaybackService` snapshot that drives Android's media notification and MediaSession.
- Previously the beacon read a separately-injected player snapshot, which could say `isPlaying:false` while Android's own session and audio track were playing.
- The beacon also treats buffering as playing, so a stream that is audible while the next segment loads no longer flips the PC to Paused.
- Position continues to update once per second; the dock seekbar interpolates between beacons.

### Platform
- This is an **Android-only hotfix**. Windows remains **1.6.14**; `latest.json` still points at the 1.6.14 Windows setup.
- Android version: **1.6.15** (code 64).

### Still included from 1.6.14
- Downloaded songs use the local `Music/LastWave/track` file before any stream resolution.
- Sync rebuilds are coalesced, the safety tick is 15 seconds, and playlist docs are cached.
- Device-local settings are not synced as change rows; the Hub has no 95 MB change pages.
- Discord pause clears the presence card and its elapsed timer.
- Liked Songs, live now-playing in the dock, One out / Both / Separate, refresh buttons, pairing, stable host identity, background YouTube Music sync and silent Windows updates.
