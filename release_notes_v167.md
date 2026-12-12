## Onyx Music 1.6.7 — personalized search, working pairing, playback modes, silent updates

### Search learns your taste
- Results are re-ranked using your actual listening history, liked songs and downloaded tracks, not just the provider's global order.
- Liked and downloaded songs get a strong boost, and artists you play or like rise above generic matches.
- Search suggestions now include your own artists and liked titles as you type, alongside YouTube autocomplete.
- The fast first-pass results are personalized too, so the first list you see already reflects your library.

### Pairing and sync actually connect
- The Windows app now bundles the current Onyx Hub. The old bundled Hub was the reason the PC showed “paired” while the phone saw nothing.
- The Hub auto-provisions its owner account, and the PC adopts it over loopback, so a reset database no longer leaves a dead session.
- Pairing shows every reachable address — LAN and the `100.x` Tailscale address — with a copy button for each.
- Windows Firewall rules now cover both the standalone and bundled Hub paths, including UDP Quick Pair.
- Android opens on **Pair this phone**, not a sign-up form, and clears a stale session instead of showing a dead account card.

### Three playback modes
Open **Settings → Onyx Account & Sync → Playback across devices**:
- **Independent** — each device plays its own queue and song. Library sync continues.
- **Together** — both devices play the same song in sync through Onyx Jam.
- **One output** — stay in sync but mute one device's speaker. In Onyx Jam, turn off **Play sound on this device** on the device that should stay silent; unmuting rejoins at the live position.

### Silent Windows updates
- Windows updates now download and install with NSIS `/S` in the background, then reopen Onyx Music.
- No installer wizard, no uninstall prompt, no “next/next/finish”.
- The old Flutter-migration uninstall hook was removed.
- Your library, playlists, settings and downloads live in `%APPDATA%\OnyxMusic` and are not touched by the installer. The silent install was verified to keep the database intact.

### Downloaded playback
- Downloaded files are always checked before any remote URL.
- Fuzzy local matching handles punctuation and featured-artist differences.
- Network changes no longer invalidate local queue items.
- New downloads use `Music/Onyx Music`; existing `Music/LastWave` files still play.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.7-universal.apk` | Android 10+ phone/tablet and Quest |
| `Onyx-Music-1.6.7-quest3.apk` | Quest 3 |
| `Onyx-Music-Desktop-1.6.7-x64-setup.exe` | Windows 10/11 desktop |

### Setup
1. Update Onyx Music Desktop. It starts the matching Hub automatically.
2. On the phone, open **Settings → Onyx Account & Sync** and tap **Quick pair** on the same Wi-Fi, or use the PC's `100.x` Tailscale address with the 8-digit code.
3. No account creation is needed. Pairing is the setup.
