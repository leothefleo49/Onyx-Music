# One repository: Onyx-Music

Onyx Music ships from this single repository (`leothefleo49/Onyx-Music`).

| Folder | What it is |
| --- | --- |
| `/` (repo root) | Android app (Kotlin, Compose, Media3) + release tooling/scripts |
| `desktop/` | Onyx Music Desktop (Tauri 2, Svelte, Rust), `latest.json` updater consumer |
| `hub/` | Onyx Hub (Go single binary) + embedded **Onyx Web** PWA (`hub/web/app/`) |
| `docs/` | Support pages (legacy Last.fm OAuth redirect page, docs) |

## Releases

All release assets are attached to one GitHub Release per version in `leothefleo49/Onyx-Music`:

- Android: `universal`, `android7` (minSdk 24), `vivo-origin`, `quest3`, `play-store.aab`
- Desktop: Windows x64 setup EXE, MSI, portable ZIP
- Hub: `Onyx-Hub-<version>-windows-x64.exe`
- `latest.json` (Desktop updater), `SHA256SUMS-<version>.txt`, and the full source archive

## Archived repositories

- `Onyx-Music-Desktop` — moved into [`desktop/`](../desktop)
- `Onyx-Hub` — moved into [`hub/`](../hub)
- `Onyx-Music-Callback` — page copied to `docs/lastfm/auth-callback.html`; the old GitHub Pages URL stays live for existing Last.fm OAuth app registrations.

The Onyx Web PWA is embedded in the Hub binary and served at `/app/`; it does not need its own repo.
