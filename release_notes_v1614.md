## Onyx Music 1.6.14 — downloaded means local

### Downloaded songs now actually play from disk
- Onyx checks the organized `Music/LastWave/track` (and legacy) folders directly for `Artist - Title.opus/m4a/flac/…` before resolving a stream.
- This catches downloads whose Room path is a stale `content://` URI or was never indexed.
- Verified against `JVKE - ghost town.opus`: the file exists on the phone, and playback now selects the local copy instead of `googlevideo`.
- Truncated/short files are still rejected and fall back safely.

### Stops the phone-side sync/GC storm
- Likes, playlist edits and play/skip counters are coalesced into **one** library rebuild after a burst, instead of queuing a full rebuild per event.
- The safety push tick moved from **4 seconds to 15 seconds**; playback progress uses the 1-second in-memory beacon, not sync documents.
- Playlist documents are cached by a content fingerprint, so the 1.1 MB Liked Songs JSON is not rebuilt and SHA-256-hashed on every pass.
- Device-local runtime state (`lw_now_playing`, YouTube sync timestamps/mappings, liked journal, clarity preset) is no longer synced as a setting document. The Hub acknowledges it without creating change rows.
- The Hub was compacted again (2,040 → 548 change rows, 7 MB), so `/sync/changes` no longer returns 95 MB pages.

### Discord pause timer
- Discord has no paused activity state. On pause (and once after launch, to remove a stale card from a previous process), Onyx now explicitly clears the activity. The elapsed-time counter disappears instead of continuing while paused.
- Resuming republishes the card with a fresh timestamp.

### Phone responsiveness
- Type Keeper’s optional **Advanced text detection** was turned off (the accessibility service remains enabled and bound). Its CPU fell from ~31% to ~4.7%; the 128-level scan flood stopped.
- After the sync backlog was compacted and Onyx restarted, Onyx CPU fell from ~163–312% to ~33% on this phone.

### Still included
- Liked Songs sync (4,000+ tracks / ~1.1 MB) and PC heart state.
- Live phone now-playing in the PC dock with real position and the One out / Both / Separate buttons.
- Home refresh buttons, code-only 8-digit pairing, stable Windows host identity, background YouTube Music sync, silent Windows updates, media-notification repair.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.14-universal.apk` | Android 10+ phone/tablet and Quest |
| `Onyx-Music-1.6.14-quest3.apk` | Quest 3 |
| `Onyx-Music-Desktop-1.6.14-x64-setup.exe` | Windows 10/11 desktop |
