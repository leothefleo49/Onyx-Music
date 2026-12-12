## Onyx Music 1.6.8 — silent updates, reliable pairing, personalized search, playback modes

### Windows updates are now silent and safe
- Automatic updates download and run the NSIS installer with `/S`: **no wizard, no uninstall prompt, no next/next/finish**.
- The old Flutter-migration uninstall hook is removed from the installer.
- Onyx Music closes, installs in place, and reopens automatically.
- Library, playlists, settings, likes and downloads live in `%APPDATA%\OnyxMusic` and are **not** deleted by the installer. A silent install was verified to keep the database intact.

### Pairing and sync
- The Windows app now bundles the matching Onyx Hub. The old bundled Hub caused the PC to look paired while the phone saw nothing.
- The Hub provisions its owner account automatically; the PC adopts it over loopback, so a reset Hub database no longer leaves a dead session.
- Quick Pair tries **every** advertised address, so a phone away from home falls through the unreachable LAN address to the `100.x` Tailscale address instead of failing.
- The PC shows every pairing address (LAN and Tailscale) with a Copy button for each.
- Windows Firewall rules cover both Hub paths and UDP Quick Pair on all network profiles.
- Android opens on **Pair this phone**, not a sign-up form, and clears stale sessions automatically.

### Search that uses your taste — without the request storm
- Results are re-ranked from real listening history, liked songs and downloaded tracks.
- Liked/downloaded tracks get a strong boost; artists you play or like rise above generic matches.
- Autocomplete includes your own artists and liked titles, not just global YouTube suggestions.
- The fast first-pass results are personalized too.
- The default **All** search now uses YouTube Music + your local library only. The old path fanned out to Spotify, Apple, Deezer, Audius and lyrics for every keystroke — 100+ requests, 300% CPU and 5-second main-thread stalls. Rich multi-provider results remain in the dedicated tabs.

### Performance and notification fixes
- Metadata/API requests are capped globally; audio streams bypass the cap so playback never queues behind feeds or artwork.
- Search/feed/lyrics/artwork requests are paused after 3 seconds in the background. A search left open no longer keeps hammering providers while you use another app.
- The media notification now re-posts itself if the system or a notification-cleaner app removes it. Starting the playback service through ADB also repairs it.
- The Android update dialog no longer shows a second **Finalize Update** after download/install has already started.
- Windows no longer reports the wrong internal version (1.6.5), which caused repeated update checks after installing a newer build.

### Playback modes
**Settings → Onyx Account & Sync → Playback across devices**
- **Independent** — each device plays its own queue and song.
- **Together** — both devices play the same song in sync through Onyx Jam.
- **One output** — stay in sync but mute one device. In Onyx Jam, turn off **Play sound on this device** on the silent device; unmuting rejoins at the live position.

### Downloaded playback
- Local files are checked before remote URLs, with fuzzy matching for punctuation and featured artists.
- Network changes do not invalidate local queue items.
- New downloads use `Music/Onyx Music`; existing `Music/LastWave` files still play.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.8-universal.apk` | Android 10+ phone/tablet and Quest |
| `Onyx-Music-1.6.8-quest3.apk` | Quest 3 |
| `Onyx-Music-Desktop-1.6.8-x64-setup.exe` | Windows 10/11 desktop |

### Setup
1. Update Onyx Music Desktop. It starts the matching Hub automatically.
2. On the phone, open **Settings → Onyx Account & Sync** and tap **Quick pair** on the same Wi-Fi, or use the PC's `100.x` Tailscale address with the 8-digit code.
3. No account creation is needed. Pairing is the setup.
