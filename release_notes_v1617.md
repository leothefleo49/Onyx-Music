## Onyx Music 1.6.17 — Android performance cleanup

### Pause/resume
- Measured pause → resume at **489 ms** on a downloaded track; ExoPlayer goes straight to `READY/isPlaying=true`. The app is not re-scanning the download on resume.
- The remaining delay is the Bluetooth route (`soundcore Space One Pro`) and system audio focus, not local-file resolution.

### Low-memory visual guard
- The automatic performance guard now reacts to **available system memory**, not only Android's `lowMemory` flag.
- Under pressure it disables Liquid Glass, fluid beat sync and edge glow on startup; the accessibility service, recording, playback and sync are untouched.

### Platform
- **Android-only**. Android **1.6.17** (code 66). Windows remains **1.6.14**.
- Includes the 1.6.16 fix: the PC now reads the playback service's own snapshot, so it no longer says Paused while the phone is playing.

### Note
- If the phone still feels heavy, the three decorative effects can be turned off manually in **Settings → Appearance & Visuals → Ambience**.
