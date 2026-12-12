## Onyx Music 1.6.12 — live progress and live likes

### The PC dock now follows the phone live
- The phone publishes a tiny playback beacon every **1 second** while playing, and immediately on play, pause, seek and track changes.
- The Hub keeps that beacon in memory (no document writes, no change-log growth).
- The PC polls it once per second and drives the dock's **seekbar, time labels and paused/playing label** from the phone's real position, not from the PC's local 0:00.
- Between beacons the PC interpolates the position, so the bar moves smoothly instead of jumping every 15 seconds.
- Default mode is **One output** (phone is the speaker, PC mirrors the track). **Both** adds Play here; **Separate** hides the phone mirror. The same three buttons are in the dock and in Settings → Integrations → Onyx Account & Sync.

### Liked Songs sync (from 1.6.11)
- The unified Liked Songs document is **4,000+ tracks / ~1.1 MB**. It is no longer skipped by the old 512 KB per-document cap.
- Android, Windows and the Hub all allow up to **4 MB** per document now.
- The PC maps the synced `mode=liked` playlist to its local Liked Songs page and heart state.

### Refresh
- Android: pull down on Home/Stats or Feed; Home/Stats also has a refresh icon.
- Windows: the Home header has a permanent **Refresh** button.

### Still included
- Code-only 8-digit pairing from anywhere, Quick Pair on local Wi-Fi.
- Stable Windows host identity; public Funnel cannot adopt the host token.
- One SHA-256 hash path, so the phone no longer re-uploads the whole library.
- Background YouTube Music playlist and Liked Music sync.
- Silent Windows updates that keep `%APPDATA%\OnyxMusic`.
- Media notification repair.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.12-universal.apk` | Android 10+ phone/tablet and Quest |
| `Onyx-Music-1.6.12-quest3.apk` | Quest 3 |
| `Onyx-Music-Desktop-1.6.12-x64-setup.exe` | Windows 10/11 desktop |
