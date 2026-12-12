## Onyx Music 1.6.18 — playback, library and Jam

### Playback
- **Downloaded tracks resume instantly.** Local files no longer go through the Bluetooth re-anchor seek on pause/resume; the remaining gap is the output route, not the download.
- **Tesla/Bluetooth Play no longer skips the song.** A transient codec `ENDED` during an external Play is held at the resumed position instead of advancing.
- **Fixed the 5-second foreground-service crash** seen when pressing Play from Home (`ForegroundServiceDidNotStartInTimeException`).
- **Playlist end is explicit.** With autoplay off, the queue parks on the first song of the order you played, paused. Reopening the app shows “Playlist ended”, and repeat-all keeps the same shuffle order instead of reshuffling.
- **Audio boost** up to 125%, with a peak guard and a caution note. Bit-Perfect/USB-exclusive output stays bit-exact.

### Library & lyrics
- **Likes no longer disappear** when YouTube reports the same recording under another upload id.
- **Per-song lyrics source** is saved and restored.
- **Explicit/clean handling**:
  - E badge in the player when the source marks a song explicit.
  - Global default: Play explicit / Prefer clean / Clean only.
  - Per-song override for the same choices.
  - “Prefer clean”/“Clean only” search for a clean upload before playing; “Clean only” holds a song if none exists.
- **“Don’t recommend again”** now appears only on recommendations, never on search results, playlists, downloads or stats.

### Video & diagnostics
- **Search YouTube from the video picker** when none of the automatic matches are right.
- **Playlist diagnostics keep scanning** after you go back; the result is waiting when you reopen the sheet.
- Playlist scan/backup is available under **Developer Options**.

### Jam / PC
- **Browser PWA for Jam** at `/listen`: iPhone, iPad, Mac, Linux, Windows and Chromebooks can join a room and listen without installing the app.
- **Tailscale setup guide** for private remote Jam and Onyx Hub sync, plus an in-app “How to set up remote sync” dialog.
- **Windows 1.6.18** is included and auto-updates from this release.

### Note
- On one Samsung Android 17 device the platform codec stack (`libstagefright.so`, `MediaCodec::updateMediametrics`) aborted with a `ubsan: sub-overflow`. That is a Samsung firmware bug; the app cannot safely patch it.
