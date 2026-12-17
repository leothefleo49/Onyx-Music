## Onyx Music 1.6.30 - Spotify link import keeps original order, Tesla/Grok voice & Bluetooth controls hardened

### Spotify link import order
- **Root cause found in the embed fallback parser**: `SpotifyPlaylistImporter.walk()` pushed JSON children forward onto a LIFO stack and popped from the end, so every JSON array was visited **backwards**. Playlists imported via the public Spotify embed page (the fallback used when REST/Pathfinder are rate-limited or the link is public) saved their `trackList` in reverse order. The walker now visits the JSON tree in document order.
- Preview rows, matched tracks, and saved playlists now preserve the original Spotify order. Pathfinder multi-page fetching remains offset-sorted; Web API and Apple Music matching remain order-preserving.
- Added a regression test with an embed `trackList` asserting First -> Second -> Third order and Spotify IDs.

### Playlist page cleanup
- Removed the duplicate top-right **link icon** from the Library/Playlists header. The single **"Import a Spotify playlist by link"** card remains as the one link-paste entry point on that page.

### Tesla / Grok / Bluetooth controls
- **Fast Play/Pause bursts no longer cancel and restart a track resolve**: external Pause commands received while the selected track is resolving/buffering are briefly deferred (350 ms) so a following Play from Grok/Tesla cancels the pause and lets the in-progress resolve finish. A pause with no follow-up still pauses normally.
- **Skip duplicate filtering is direction-aware**: same-direction external Next/Previous commands within 350 ms are treated as one press; Next then Previous (a deliberate correction) is never dropped. Every external command is now logged (`external_pause`, `external_skip`, `external_seek`, `voice_search`, etc.) for the next diagnostics bundle.
- **Play after reconnect no longer skips songs**:
  - Restored-queue playback now registers its resolving media item in `resolvingMediaIds`, so duplicate external Play presses from Tesla do not restart the network resolve.
  - The resume grace window is re-armed when a slow resolve finally starts playback (previously an expired stream resolving for more than 8 s outlived the grace and a transient A2DP-wake ENDED could advance to the next track).
  - Grace matching falls back to `mediaIdKey()` (so local/remote-URL tracks match too) and short remaining tails use a proportional tolerance instead of a fixed 1 s margin, stopping the reconnect "pressed Play and it skipped" glitch on songs paused near the end.
- **Grok/Assistant voice play & restart**: `playSearch` strips a leading "play ", recognizes restart/replay phrases ("restart the song", "replay", "start over", "play again", etc.) and current-queue title/title+artist matches without any network round-trip. Back-to-back voice searches cancel the previous job so a slow older result can never hijack playback after the newer command started its track.

### Background log / battery improvements from the phone logs
- **Spotify recently-played 429 loop stopped**: auto history sync ran every 15 minutes even with the screen off and logged a 429 every time. Auto-sync now only runs while Onyx is interactively foregrounded, and repeated 429s escalate backoff 5m -> 10m -> 20m ... up to 6 hours (reset on success).
- **Hub sync traffic backed off in background**: pull/push safety-net loops 60 s -> 5 min, download queue 20 s -> 2 min, audio upload 45 s -> 3 min, and SSE reconnect 3 s -> 60 s while backgrounded. Foreground cadence is unchanged.
- Existing 1.6.28/1.6.29 guards remain: Liquid Glass off on Android 16+, no background Spotify pagination/feed storm, single foreground-gated sync, scoped background-sync header.

### Packaging
- Single release from **leothefleo49/Onyx-Music**: Android APKs/AAB, Desktop 1.6.30 setup EXE/MSI/portable ZIP, Hub 0.2.8 EXE, `latest.json`, `SHA256SUMS-1.6.30.txt`, and source ZIP. Signed with the same release keystore.

Version **1.6.30** (Android versionCode 79).