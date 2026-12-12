## Onyx Music 1.6.13 — one output, one live progress bar

### The dock now really follows the phone
- The phone posts a **1-second playback beacon** to the Hub while playing, plus an immediate post on play, pause, seek and track change.
- The Hub keeps it in memory, so progress updates never create sync documents or grow the change log.
- The PC polls it once per second and drives the dock's **seekbar and time labels** from the phone's real position. Between beacons it interpolates, so the bar moves smoothly.
- Verified live: the dock showed **“80purppp · Playing on samsung SM-F766U”** and the clock advanced from **0:00 to 0:09**.

### Three modes that now behave like the names say
- **One out** (default): the phone owns the speaker. The PC shows the phone's track and pauses any stale local session.
- **Both**: the PC also offers **Play here** for the same track.
- **Separate**: the PC keeps its own queue; the phone mirror is hidden.
- The same three buttons are in the dock and in **Settings → Integrations → Onyx Account & Sync**.

### Live library changes
- Likes, playlist edits and external YouTube/Spotify imports push immediately through `PlaylistRepository.changes` instead of waiting for the periodic tick.
- Play/skip stat changes push immediately through a Room total-plays observer.
- Settings and remaining metadata still use the periodic safety pass.

### Liked Songs
- The unified Liked Songs document is now **4,000+ tracks / ~1.1 MB**, and the 4 MB per-document limit means it is no longer skipped.
- The PC maps it to the local **Liked Songs** page and heart state.

### Refresh and the rest
- Android: pull down on Home/Stats/Feed; Home/Stats also has a refresh icon.
- Windows: permanent **Refresh** button on Home.
- Stable Windows host identity, code-only 8-digit pairing, background YouTube Music sync, silent Windows updates, media-notification repair.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.13-universal.apk` | Android 10+ phone/tablet and Quest |
| `Onyx-Music-1.6.13-quest3.apk` | Quest 3 |
| `Onyx-Music-Desktop-1.6.13-x64-setup.exe` | Windows 10/11 desktop |
