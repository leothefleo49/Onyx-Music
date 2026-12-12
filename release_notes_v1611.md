## Onyx Music 1.6.11 — likes, refresh, and the phone in the dock

### Liked Songs now reach the PC
- The unified Liked Songs list is **4,274 tracks** and about **1.26 MB** as one sync document. The old 512 KB per-document limit silently skipped it.
- Android, Windows and the Hub now allow up to **4 MB** per document, so the liked playlist syncs as `mode=liked`.
- The PC maps it to the local **Liked Songs** page and heart state, so liked tracks show as hearted there too.
- The Hub also stores the full Liked Songs list; new likes and unlikes continue to sync.

### Refresh is visible
- **Android:** pull down on Home/Stats or the Feed. Home/Stats also has a dedicated refresh icon in the top bar.
- **Windows:** the Home header now has a **Refresh** button instead of only showing one after an error.

### The phone's paused track appears in the PC player dock
- The phone publishes its current track, position and play/pause state through the Hub every ~15 seconds and immediately on track/play changes.
- When the PC is idle or paused, the dock shows the phone's track with **Playing/Paused on samsung SM-F766U**.
- Three small modes sit in the dock:
  - **One out** — default; the phone is the output, and the PC shows the same track.
  - **Both** — adds **Play here** so the PC can output the same track too.
  - **Separate** — hides the phone track and keeps the PC independent.
- The mode is stored in `lw_playback_mode` and syncs through the Hub.

### Still included from 1.6.10
- One SHA-256 hash path for change detection: no more full-library re-uploads.
- Hub change log compacted from 152,342 duplicate rows to 545 current documents.
- Stable Windows host identity; public Funnel requests cannot adopt the host token.
- Background YouTube Music playlist/Liked Music browse is allowed without reopening the feed storm.
- 8-digit code-only pairing, Quick Pair, silent Windows updates and media-notification repair.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.11-universal.apk` | Android 10+ phone/tablet and Quest |
| `Onyx-Music-1.6.11-quest3.apk` | Quest 3 |
| `Onyx-Music-Desktop-1.6.11-x64-setup.exe` | Windows 10/11 desktop |

### Pairing steps
1. On the PC: **Settings → Integrations → Onyx Account & Sync → Pair another device**.
2. On the phone: **Settings → Onyx Account & Sync → Pair with code**. Leave the address blank and enter the 8-digit code.
3. Keep Onyx open for the first sync so Liked Songs and downloads finish.
