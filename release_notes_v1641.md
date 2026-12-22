# Onyx Music 1.6.41

**Queue protection, a single unambiguous now-playing bar, and fixes taken straight from the 22 Dec phone diagnostics.**

## Queue no longer gets ruined or lost

- **The floating now-playing button can no longer wipe your queue.** Holding it for 10 seconds used to call `stopAndClear()` — the destructive stop that throws away the queue, the persisted session and the notification. The hold gesture now just pauses and tucks the button away; the queue, position, shuffle order and session stay intact, and resuming playback (or opening the player / changing track) brings the button back.
- **Hero Play buttons pause/resume instead of restarting the queue.** On the local-music hub (folders, local playlists, offline lists) the big button showed Pause while playing but tapping it rebuilt the queue from track 0. On feed/Spotify/YouTube playlists the round Play button always started a brand-new queue. Both now toggle play/pause when that list is already the active queue and only start a new queue otherwise.
- **Tapping a row in a playlist that is already playing jumps inside the live queue.** No more rebuilding the queue, reshuffling, resetting manual edits or throwing away your place — this applies to local playlists, feed/Spotify/YouTube playlists and the local-music hub. A shared, unit-tested `findQueueIndexForTrack` matches by video id, local URL, full credits or title + primary artist.
- **"Play" in track menus keeps the context.** Quick Play / Play / Track details on a song that is already in the current queue now jumps to that slot instead of replacing the queue with a single-track radio session; songs outside the queue still start a fresh queue as before.
- **Stale car / vivo music-card queue entries can't play the wrong song.** The vivo/OriginOS card sends `queue:<index>:<identity>` ids; they are now resolved against the live queue (relocating the track if it moved, ignoring it if it was removed) instead of blindly seeking to the old slot index. Android Auto's plain `queue:<index>` ids keep working.

## One clear now-playing bar (no more "two bars showing different songs")

- **The queue-switch notice is now a small "Queue switched · Undo" chip**, not a second song bar. Previously, when the previous queue had no real name (Home quick picks, radio, single-track play), the undo pill read **"Back to <song title>"** with a back-arrow icon, a "Go back" button and "Tap to resume where you left off" — sitting right above the mini player / floating button and looking like a second play bar showing a different song. It now shows a History icon, a compact "Queue switched · Undo restores your previous queue / goes back to \<queue name\>" line, Undo and dismiss. The display label can never fall back to a song title.
- **Mini player and floating button are mutually exclusive by construction** — a single `floatingNowPlayingMode` decides which chrome is drawn, and both wait for the first real settings snapshot (`settingsReady`) so button-now-playing users no longer see the classic mini-player bar flash on cold start/activity recreation.

## From the 22 Dec phone logs (1.6.40 session)

- **Phantom HIGH `PLAYBACK_FAULT` fixed.** The auto-bug detector flagged `Stream … error=InterruptedException` at 21:55:02 as a crash-level fault; it was the abandoned resolve of a track the user skipped 0.7 s after an external Play. Cancelled resolves (`InterruptedException`, `CancellationException`, `StaleResolveException`) are now recognised as normal control flow, while real transport/decode errors still report.
- **Zero-volume blocked taps now explain themselves.** The log showed 4–6 taps in a row silently blocked by "Pause on zero volume" at volume 0. The observer's message is now surfaced as a toast so the tap is never a dead click.
- Confirmed in the same log: the fixed 1.6.40 batch of 11 downloads (including the previously failing `Matthew 18:20`, `More Than Gold: THEME`, `HEAVEN ON THIS EARTH`, `Blossom`, `I Need Help`) completed — several as true FLAC.

## Release details

- Version **1.6.41** (Android versionCode **90**; Desktop 1.6.41; Hub 0.2.8).
- Assets: four signed APKs (`universal`, `android7`, `vivo-origin`, `quest3`), `play-store.aab`, Desktop setup EXE / MSI / portable ZIP, Hub EXE, full source ZIP, `latest.json`, `SHA256SUMS-1.6.41.txt`.
- Tests: new `V1641RegressionTest` (8 tests: queue index matching, undo label never a song title, vivo/OriginOS stale queue-id resolution, benign-resolve classification) plus the V1.6.38–1.6.40 regression suites and 377 playback/player/Spotify/download tests pass.
