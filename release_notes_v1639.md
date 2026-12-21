# Onyx Music 1.6.39

**The polish update: clean versions that actually play, overrides for every song setting per playlist, one-click Like all songs, multi-source backups, car-aware volume, trustworthy shuffle, and a cleaner home for everything.**

## Clean versions now play everywhere (fixes "Loser" playing explicit)

- The explicit/clean preference is now applied inside **every** playback path — pressing Play on a playlist, tapping a row, auto-advance, the background loader and preloads. Before, only the manual row-tap resolver ran `findCleanMatch`, so the first track of a queue and auto-advanced tracks silently played explicit even with **Prefer clean** selected.
- `CleanMatchResolver` now also searches `"<title> <artist> clean"` / `"<title> clean"` and accepts clean-marked YouTube uploads (for example *Tame Impala - Loser (Clean)*) when YouTube Music has no non-explicit catalog twin. Independent uploads need an exact title + runtime, and cover/karaoke/slowed/sped-up edits are still rejected. The found clean upload is pinned to the song so it resolves instantly next time.
- **Explicit flags now survive imports:** Spotify playlist/prompted imports and YouTube Music playlist/CSV imports copy the explicit flag (from Spotify's `contentRating`/`explicit` field or the matched YouTube Music track) onto saved rows. Previously imported rows were always treated as non-explicit, so clean matching never ran for them — the other half of why *Loser* played explicit.
- **Downloaded explicit copies no longer win over clean:** when a play resolves to a different clean upload, title/artist-based local download lookup is skipped for that play so a downloaded explicit file cannot override *Prefer clean*.
- **Clean only** holds the song with a clear "No clean version found" message instead of playing explicit.

## Every song setting can be playlist-specific

- **New override layers:** per-playlist settings (`PlaylistOverride`) and per-song-in-one-playlist settings (`PlaylistTrackOverride`).
- **Per-playlist:** clean/explicit handling, lyrics provider, local lyrics file, default player view, disable video, disable Canvas, reduce motion — set once for every song while that playlist plays.
- **Playlist-only song override:** inside a playlist, open a song's ⋮ menu → **Per-song settings** → **Only in <playlist>**. It always beats both the song override and the playlist settings.
- **You choose who wins:** *Song wins* (default) or *Playlist wins* in Settings → Playback Overrides or the playlist settings dialog. Unset fields fall through to the other layer; disable flags accumulate.
- **New UI:** playlist ⋮ menu → **Playlist settings**; the per-song dialog now has an *Applies to* switch, player-look chips, audio source, lyrics file and scope; Settings → Playback Overrides has **Songs · Playlists · In playlists · Albums** tabs plus the priority selector.

## Manual audio source and lyrics file pickers

- **Audio source** (per song, playlist or playlist-only row): pick the exact upload from real candidates across **YouTube Music, YouTube, Audius and SoundCloud**, or enter a **YouTube video id** or a **direct audio URL** by hand. A manually selected source bypasses automatic matching, clean-version lookup and downloads, and pinned video ids are trusted (no second-guessing, no silent rematching).
- **Lyrics file:** choose a local `.lrc` or `.txt` file for a song or playlist; it wins over every online provider until you pick a provider or tap *Try another source* in the player sheet.
- Per-song lyrics provider, cover art, video/Canvas/motion and player-look settings are unchanged and now layered with the playlist overrides.

## One-click Like all songs

- New **Like all songs** action in the playlist ⋮ menu. It adds every not-yet-liked song in one atomic Liked Songs write, queues YouTube Music like intents in a single journal write, mirrors newly liked tracks to Spotify / Last.fm like individual hearts, and reports "Liked N songs" or "All songs in this playlist are already liked".

## Fewer "No reliable YouTube Music match" failures, more backup sources

- When YouTube Music cannot identify a track (soundtracks, anime OSTs, edits, blank-videoId Spotify rows), streaming now falls back through **Audius** and **SoundCloud** (progressive MP3 or HLS) in addition to YouTube Music, lossless add-ons and the YouTube video-search fallback. Songs that previously failed with *No reliable YouTube Music match found* now have multiple backup routes, and you can still pin the exact source manually.
- Downloads keep the same multi-source chain (YouTube Music → lossless add-ons → Audius → SoundCloud).

## Volume guard now understands cars and Android Auto

- The zero-volume pause/block guard now stands down whenever audio is routed to something that owns its own volume: **Android Auto / car mode projection (USB or wireless)**, **Bluetooth A2DP / SCO**, any Bluetooth route from the route monitor, and **any active `TYPE_REMOTE_SUBMIX` audio device** (the remote-submix device Android Auto creates even when only BT_SCO connects and the phone still thinks it is on speakers). The Dec 21 Subaru log showed exactly that: `TYPE_25:remote-submix` + `BT_SCO:Subaru BT`, no A2DP, phone volume at 0 → `play_blocked_zero_volume` twice. A phone sitting at 0% in the car no longer pauses playback or blocks Play.
- The "Increase volume idiot !" snackbar event no longer replays stale messages when the player screen reopens or the car connects — it only fires when the phone's own volume actually blocks playback on speakers/wired output.

## Shuffle that plays what you tapped

- `playQueue` now keeps the selected song first by default — Play buttons and row taps start what you chose and shuffle only the rest. Random-start reshuffling is limited to explicit reshuffle/replay paths.
- Shuffle is remembered **per playlist** (`PlaylistShuffleMemory`): the pill always matches what Play and row taps will do, switching playlists no longer looks like shuffle randomly turning itself off, and the Feed playlist Play button honors the shuffle pill.
- `toggleShuffle` reads the engine state on the main thread so a stale UI flag can never flip shuffle twice.

## Monorepo, Desktop, Hub & PWA sync

- Latest Hub/PWA sources (nearby Jam LAN discovery, Jam sync fixes, network-first app shell) are synced into the monorepo `hub/`.
- Onyx Music Desktop 1.6.39 bundles the updated **Onyx Hub 0.2.8** EXE (previously the bundled copy was older than the Hub release).
- `hub/` and `desktop/` in the source archive now match what is actually built.

## Two GitHub Pages, linked and explained

- New project landing page: **https://leothefleo49.github.io/Onyx-Music/** (served from `docs/index.html`) — features, every download shape, Jam, platforms and the repository map.
- The **Last.fm sign-in page** stays at **https://leothefleo49.github.io/Onyx-Music-Callback/** (OAuth redirect registered with Last.fm). Both pages now link to and explain each other, and so do the READMEs of **Onyx-Music**, **Onyx-Hub** and **Onyx-Music-Desktop**.
- Onyx-Music, Onyx-Hub and Onyx-Music-Desktop READMEs rebuilt: feature overviews, platform/download tables, Jam, overrides, sync and the why-are-there-two explanation.

## Release details

- Version **1.6.39** (Android versionCode **88**; Desktop 1.6.39; Hub 0.2.8).
- Assets: four signed APKs (`universal`, `android7`, `vivo-origin`, `quest3`), `play-store.aab`, Desktop setup EXE / MSI / portable ZIP, Hub EXE, full source ZIP, `latest.json`, `SHA256SUMS-1.6.39.txt`.
- Tests: `V1639RegressionTest` (10 tests) plus `V1638RegressionTest` and the playback, playlist, sync and matching suites pass.

## Thank-you note

Thank you for the detailed reports and logs — the phone diagnostics (via Hub over Tailscale) pinpointed the `No reliable YouTube Music match found` failures on the anime/OST playlist and the Bluetooth/car route transitions that drove this release.
