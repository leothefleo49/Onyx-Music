## Onyx Music 1.6.10 — sync that stays quiet

### Fixed: the phone re-uploading the whole library forever
- The phone was comparing the SHA-256 hash used by the push path against the raw JSON string stored when its own change came back. Those never match, so every song, playlist and setting looked "changed" and was pushed again every few seconds.
- The phone now uses the same SHA-256 hash in all three paths: own changes, remote changes and conflicts. The Hub change count stays flat after the first sync.
- Already-synced libraries are left alone; this only stops the repeated rewrites.
- The Hub was compacted from 152,342 duplicate change rows to 545 current documents (360 MB → 2.6 MB). A device that is behind still receives the latest version of every document.

### Fixed: PC pairing its own code created a duplicate Windows device
- A pair/claim that arrives from the Hub PC itself now reuses the stable Windows host identity instead of inserting a second Windows device.
- The loopback-only host-session route now rejects requests that arrive through a public proxy (Tailscale Funnel), so public traffic can never adopt the PC's host token.

### Fixed: background YouTube Music playlist sync
- Playlist reconciliation marks its own InnerTube requests. The background metadata gate now lets those through instead of failing them with `Onyx metadata paused while app is in background`.
- The gate still blocks abandoned feed, search and transcript requests from the UI.

### Kept from 1.6.9
- Code-only pairing from anywhere: enter the 8-digit code, leave the address blank, and the phone resolves the Hub's public HTTPS address.
- Stable PC device identity across token refreshes.
- Automatic public address via Tailscale Funnel.
- Silent Windows updates that preserve `%APPDATA%\OnyxMusic`.
- Media notification re-post repair.
- One **Finalize Update** prompt, not two.
- **All** search stays YouTube Music + local only.

### Packages
| File | Use |
| --- | --- |
| `Onyx-Music-1.6.10-universal.apk` | Android 10+ phone/tablet and Quest |
| `Onyx-Music-1.6.10-quest3.apk` | Quest 3 |
| `Onyx-Music-Desktop-1.6.10-x64-setup.exe` | Windows 10/11 desktop |

### Pairing steps
1. On the PC: **Settings → Integrations → Onyx Account & Sync → Pair another device**. Leave the card open.
2. On the phone: **Settings → Onyx Account & Sync → Pair with code**. Leave the address blank and enter the 8-digit code.
3. The phone finds the Hub and pairs. Keep Onyx open for a minute so the first library sync can finish.
