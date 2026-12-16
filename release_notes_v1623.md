## Onyx Music 1.6.23 — Tesla/Bluetooth playback, pause & skip fixes

### Pressing Play in the car no longer skips the song you were last playing
- **Resuming holds the same song.** External/car Play that needs to refresh a stale or expired stream now resolves with the "user-selected" rules: if resolution fails it stays on that song with a retry message instead of marking it unavailable and jumping to the next track. The old "retry interrupted playback" path rebuilt the whole queue and could skip after repeated failures; it now retries the same song in place.
- **No double auto-advance.** One natural track end can no longer cascade into two advances within 1.2 s even when the player index changes — the pattern found in the logs around the 3:34 skip (God's Plan ended, NUMB was prepared, then a transient ENDED on the replacement advanced again 341 ms later).
- **Resume grace protects the whole wake-up.** The grace window is 8 s, re-arms after a re-resolved stream takes over, and holds any ENDED that arrives before the song's remaining duration has actually elapsed — including songs paused in their last seconds, which previously skipped. Pause snapshots now capture ENDED-tail positions so Play finishes the last seconds.
- **Stalled audio holds instead of skipping.** If the AudioTrack stays wedged after Bluetooth handoffs and three recovery attempts fail, the song pauses with a retry message instead of auto-skipping.

### Pause button / progress bar honesty on Tesla
- A frozen playhead (ExoPlayer reports READY+isPlaying after a Bluetooth handoff but no audio advances) now counts as not playing after 1.8 s, so the MediaSession/AVRCP state and Tesla display switch to Paused instead of showing a fake Playing progress bar. The 3 s drift watcher republishes the corrected state.
- Pressing Play while the playhead is frozen now re-anchors the AudioTrack at the current position and resumes the same song immediately (instead of acting as Pause or waiting for the watchdog).

### Bluetooth / media controls respond reliably
- Play/Pause from Tesla/headsets decides based on the engine's actual state rather than a stale `state.isPlaying` flag, so "Play" no longer acts as "Pause" when the engine is paused.
- Duplicate AVRCP Play/Pause deliveries within 180 ms are ignored (one press toggled twice and looked dead).
- Repeated Play presses while a resolve is already running no longer cancel and restart the network work — that is why it took several presses before anything happened.
- Duplicate Play while audio is already advancing returns immediately; the post-Play verification check moved from 1.1 s to 1.8 s so it stops interrupting normal A2DP wake-ups.
- **Cold-start media-button crash fixed:** pressing Play from a car/Bluetooth button while the app process was dead could crash with `ForegroundServiceDidNotStartInTimeException` (found in the Dec 13 crash record from `MediaButtonReceiver`). The service now claims the foreground slot with a minimal notification immediately on `onStartCommand`, before the rich notification is built.

### Logging + startup
- New flight events: `external_play`, `external_toggle`, `resume_requires_resolution`, `resume_grace_hold`, `auto_advance suppressed`, `silent_recovery_gave_up` — each with expected vs actual context.
- **Liked Songs no longer paginates 35 `/browse` pages on every process start:** the last remote-pull timestamp/account is persisted, so full reconciliation only happens on first launch, account switch, pending likes, or when visible after the cooldown.
- Carries all 1.6.22 fixes: bounded playlist videoId backfill, downloads scan skipping known files, serialized Hub probes, automatic diagnostics upload to Onyx Hub 0.2.7.

### Builds
Universal APK, Play Store AAB, Android 7.0+ legacy APK, vivo Origin Island APK, Meta Quest 3 APK, matching Windows desktop 1.6.23, and Onyx Hub 0.2.7. macOS/Linux desktop builds were not produced (no native runner available on this PC).
