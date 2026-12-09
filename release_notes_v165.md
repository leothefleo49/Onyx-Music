## Onyx Music 1.6.5 — Onyx accounts, Windows desktop, shuffled queueing

This build adds the missing cross-device layer instead of another local-only
feature.

### Onyx Hub — your own account + sync server
- **Private accounts** (username + password) with per-device sign-in and 8-digit
  phone pairing. No cloud subscription and no third-party account.
- **Instant library sync**: playlists, likes, settings, EQ/automix preferences,
  recommendation exclusions and download metadata.
- **Quick Pair**: both devices on the same Wi-Fi can pair with one tap — no
  address or code. LAN discovery is UDP-only and only answers private-network
  devices; the phone receives a short-lived code.
- **Away from home**: the phone stores the PC's LAN and Tailscale addresses and
  automatically fails over between them, so sync continues on another Wi-Fi or
  cellular when Tailscale is on on both devices.
- **Music sync**: downloaded/local audio is uploaded once by content hash and
  fetched by the other device on demand. Wi-Fi-only option on the phone.
- **Runs on the PC**: the Windows app starts Onyx Hub automatically, and it also
  starts at Windows login so the phone can keep syncing.
- **Local-first**: data is stored under `%LOCALAPPDATA%\OnyxHub`; the PC and
  phone talk directly over the home network.

### Windows — Onyx Music Desktop
- Native Windows app (Rust + Tauri + Svelte) with the same YouTube Music
  streaming, lossless add-ons, EQ, automix, lyrics and downloads.
- **Settings → Integrations → Onyx Account & Sync** creates/signs into the
  account and shows the phone address + pairing code.
- Downloads and playlists from the phone appear on the PC, and queueing works
  with the desktop player.

### Layout
- Settings now uses the full window/display width instead of a narrow centered column on tablets, foldables and the Windows app.

### Mobile account screen
- The sign-in screen now clears the mini-player and navigation bar, so the
  bottom buttons are reachable on every screen size.
- **Quick pair on this Wi-Fi** sits at the top of the sign-in card.
- A clear note explains the Tailscale switch for syncing away from home.

### Queue a playlist/album shuffled
- **Android**: playlist menu → **Add all to queue shuffled**; album header →
  shuffle-queue button.
- **Windows**: album context menu → **Add to queue shuffled**; playlist, album,
  YouTube playlist, Spotify playlist and Liked Songs pages have the same action.
- It appends a real shuffled copy to the current queue. It never changes the
  global shuffle toggle or restarts the current song.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.5-universal.apk` | Android 10+ phone/tablet (recommended) |
| `Onyx-Music-1.6.5-arm64-v8a.apk` | Most modern phones |
| `Onyx-Music-1.6.5-x86_64.apk` | Windows emulator / Chromebook |
| `Onyx-Music-Desktop-1.6.5-x64-setup.exe` | Windows 10/11 desktop |

### Setup
1. Install Onyx Music Desktop and open **Settings → Integrations → Onyx Account
   & Sync**; create the account.
2. Install the Android APK and open **Settings → Onyx Account & Sync**; use the
   same username/password and the displayed PC address, or **Pair with code**.
3. Keep both devices on the same Wi-Fi. Allow TCP 3769 through Windows Firewall
   once (`C:\OnyxHub\Allow-Phone-Access.cmd`).

### Updates
- **Android** keeps checking this GitHub release feed every 15 minutes in the
  background, downloads the matching APK, verifies Onyx's signing certificate,
  and stages it for the normal Onyx Finalize Update prompt.
- **Windows** checks the same release feed at startup, downloads the x64 setup
  from `latest.json`, and launches the Onyx installer when you accept it.

### Pair any two devices
- Pairing is now symmetric. Any signed-in device � PC, Quest, or Android � can generate an 8-digit code under Onyx Account & Sync.
- Any other device can claim it with Pair with code, or use Quick pair nearby when both are on the same Wi-Fi.
- Windows now has both sides too: "Pair another device" shows the code and Hub addresses, while signed-out PCs have Pair with code and Quick pair nearby. PC?PC, PC?Quest, PC?Android, Quest?Quest and Quest?Android all pair into the same account.
