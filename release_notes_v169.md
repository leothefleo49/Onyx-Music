## Onyx Music 1.6.9 — pair with just 8 digits, from anywhere

### Pairing now works away from home
- The PC shows an 8-digit code. On the phone, open **Pair with code** and enter **only the code** — the address field can stay blank.
- The Hub publishes its reachable addresses under that code using a temporary public rendezvous. The phone resolves the code, tries the public HTTPS address first, then LAN/Tailscale.
- Verified end to end: code → public HTTPS lookup → Android device claimed successfully.
- No ADB, no terminal, no port forwarding, and no Tailscale on the phone.
- On the same Wi-Fi, Quick Pair still works as before.

### Stable PC identity (no more syncing with itself)
- The Hub now keeps one stable device ID for the PC across token refreshes. Reconnecting no longer creates a new Windows device or makes the PC pull its own writes back as remote changes.
- Duplicate Windows device rows left by earlier builds are removed automatically.
- The phone will appear as an Android device after pairing, then its playlists, likes, stats and download metadata will sync.

### Automatic public address
- On Windows, Onyx now detects Tailscale and ensures its public Funnel points at the local Hub, writing the stable `https://…ts.net` address for pairing. The PC UI shows it first and the code resolver uses it.
- If Tailscale is unavailable, LAN and Tailscale-IP pairing remain as fallbacks.

### Notification and update fixes
- The media notification re-posts itself if the system or a notification cleaner removes it. Starting the playback service repairs it.
- The Android update dialog no longer shows a second **Finalize Update** after the download/install has already started.
- Windows updates remain silent (`/S`, no wizard/uninstall prompt) and keep `%APPDATA%\OnyxMusic` data.

### Performance
- Default **All** search is YouTube Music + local only; rich multi-provider results stay in dedicated tabs.
- Metadata requests are capped globally; audio streams bypass the cap.
- Search/feed/lyrics/artwork requests pause after 3 seconds in the background.
- Main-thread stall reports now include the exact stack for future diagnosis.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.9-universal.apk` | Android 10+ phone/tablet and Quest |
| `Onyx-Music-1.6.9-quest3.apk` | Quest 3 |
| `Onyx-Music-Desktop-1.6.9-x64-setup.exe` | Windows 10/11 desktop |

### Pairing steps
1. On the PC: **Settings → Integrations → Onyx Account & Sync → Pair another device**. Leave the card open.
2. On the phone: **Settings → Onyx Account & Sync → Pair with code**. Leave the address blank and enter the 8-digit code.
3. The phone finds the Hub and pairs. Keep Onyx open for a minute so the first library sync can finish.
