## Onyx Music 1.6.16 — Android "Playing" beacon fix

### PC showed Paused while the phone was playing
- Root cause: the cross-device beacon read a separately-injected player snapshot, which could disagree with the `MusicPlaybackService` snapshot used by Android's notification and MediaSession.
- The service now writes the beacon every second from its own live state and playhead. The PC gets the exact `isPlaying`/position Android is rendering.
- Buffering is treated as playing, so a stream that is audible while the next segment loads does not flip the PC to Paused.
- Verified with a playing track: Android MediaSession `PLAYING` and the PC dock both read **“Khantrast · Playing on samsung SM-F766U.”**

### Platform
- **Android-only hotfix.**
- Android **1.6.16** (code 65).
- Windows remains **1.6.14**; `latest.json` still points at the 1.6.14 Windows setup.

### Still included
- Local downloaded playback, coalesced/cached sync, no 95 MB change pages, Discord clear-on-pause, Liked Songs, live dock progress, the three playback modes, refresh buttons, pairing and automatic updates.
