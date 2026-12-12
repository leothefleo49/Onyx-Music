## Onyx Music 1.6.6 — playback fixes, pairing without accounts, Onyx-only branding

### Downloaded songs are local-first again
- A downloaded file is now checked **before** any remote playback URL, so a song that exists on the device can no longer start over the network.
- Local matching is punctuation-insensitive and tolerates featured-artist suffixes, so a metadata mismatch no longer hides the downloaded copy.
- Network changes no longer invalidate local or offline queue items. Turning Wi-Fi off will not make the next downloaded track re-resolve as a stream.
- New downloads default to **Music/Onyx Music**. Existing files in **Music/LastWave** remain readable and keep playing.

### Pairing is the account
- Onyx Hub now provisions its owner account automatically on a fresh data directory. There is no “create an account first” step.
- The PC that runs the Hub adopts its owner session through a loopback-only host endpoint, so a reset Hub database cannot lock the desktop out.
- The Android account screen opens on **Pair this phone** instead of a username/password form.
- If a Hub no longer recognizes a phone, Onyx signs the stale session out and shows the pairing screen instead of a dead account card.
- Quick Pair and 8-digit pairing continue to work across LAN and Tailscale addresses.

### Onyx-only branding
- Removed third-party names, handles and community links from the About screen, settings, share text, Windows title bar, tray menu, installer metadata, Discord presence, Last.fm scrobbling, lyrics credits and diagnostics.
- The Windows installer publisher is now **Onyx Music**.
- The Android app remains **Onyx Music** with the Onyx signing certificate.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.6-universal.apk` | Android 10+ phone/tablet and Quest (recommended) |
| `Onyx-Music-1.6.6-quest3.apk` | Quest 3 |
| `Onyx-Music-Desktop-1.6.6-x64-setup.exe` | Windows 10/11 desktop |

### Setup
1. Install/update Onyx Music Desktop. It starts Onyx Hub automatically.
2. On the phone, open **Settings → Onyx Account & Sync → Quick pair on this Wi-Fi**. No account creation is needed.
3. Away from home, keep Tailscale on on both devices; Onyx uses the PC's Tailscale address automatically.
