# Onyx Music 1.6.40

**Download everything you can play. Fixed the songs that kept failing, added Jamendo (with real FLAC) and Internet Archive, made downloads follow whatever just played (including the Spotify Connect mirror), and made the "all downloaded" / "shuffled" highlights survive app restarts.**

## Fixed: songs that said "No downloadable source found" (from the 1.6.39 phone log)

The 16:48 diagnostics bundle showed 30+ downloads queued at once and three kinds of failures for blank-videoId rows: `Matthew 18:20` (Alex Jean, De La Cruz), `More Than Gold: THEME` (Alex Jean, Caleb Gordon), `HEAVEN ON THIS EARTH` (Forrest Frank, Torey D'Shaun), plus `Blossom` and `I Need Help`. Logs showed **138 YouTube Music searches in 38 seconds** and repeated visitor-refresh / empty-result fallbacks.

- **Search-burst soft blocks fixed** — downloads were firing four heavy catalog queries per song (each able to fan out to unfiltered, fresh-visitor and YouTube-web fallbacks) for five concurrent downloads. YouTube Music started answering HTTP 200 with empty results. New `DownloadSearchCache` + paced, single-flight, lightly spaced searches and lean queries (`allowFallbacks = false`) keep request volume low; empty responses are never cached; one backed-off retry runs the full fallback path when every catalog query returns nothing.
- **Primary artist first** — queries used the whole comma-separated credit list (`Alex Jean, De La Cruz`), which pushed the wanted song out of YouTube Music's song shelf. New `buildDownloadSearchQueries` starts with `"<title> <primary artist>"`, then the full credit list, then title variants.
- **YouTube video fallback with the primary artist** — when the YouTube Music songs shelf has no verified candidate, Onyx now searches YouTube videos (official uploads, Topic videos) using the same title/artist/runtime gate.
- **Verified live** against YouTube Music: `Matthew 18:20 Alex Jean` → `Matthew 18:20 (feat. De La Cruz)` #1, `More Than Gold: THEME Alex Jean` → `More Than Gold: THEME (feat. Caleb Gordon)` #1, `HEAVEN ON THIS EARTH Forrest Frank` → #1, `I Need Help Connor Price` → #1.

## "If I can play it, I can download it"

- **New `PlaybackSourceMemory`**: every stream MusicPlayer resolves for the current song is remembered for a short window, keyed by normalized title|artist — YouTube video id (trusted), or the exact direct URL/MIME/bitrate/headers of Audius, SoundCloud (progressive or HLS), Jamendo, Internet Archive, lossless add-ons and manual picks.
- **Downloads reuse it first**: before any search, the download manager checks the remembered source. If playback played it, the download starts immediately from the same source; a stale direct URL only skips attempt 1 and then falls back to the normal chain. Segmented DASH/DRM manifests and local files are never remembered as downloadable sources.

## Spotify Connect mirror: auto-download + manual download

- **Auto-download muted tracks** (new toggle in Spotify Silent Mirror settings, **on by default**): whenever a new track starts mirroring while Onyx is the Spotify Connect device, Onyx queues a download for it from its own DRM-free sources.
- **Download current track** button on the mirror sheet's last-match card, with feedback if it is already downloaded.
- Onyx does **not** rip Spotify's encrypted stream — it uses the mirrored track's identity (title, artist, album, duration) to fetch the file from YouTube / lossless add-ons / Audius / SoundCloud / Jamendo / Internet Archive, so the file is a normal playable download.

## More sources + true high-quality lossless

- **Jamendo public catalog** — full-length MP3/OGG streams plus **real FLAC** (`format=flac`, probed before use) when the artist allows downloads. Wired into the download chain and the streaming fallback, and preferred as lossless when the download/stream quality is Hi-Res or CD Lossless.
- **Internet Archive** — searches audio items by title/creator, inspects candidate files and picks the best matching recording, preferring **FLAC** over VBR/128k MP3, Ogg and AAC. Great for live recordings, classical and public-domain releases; also wired into streaming fallback.
- **Full download chain now**: lossless add-ons → YouTube Music catalog → YouTube video search → Audius → SoundCloud (progressive/HLS) → Jamendo (MP3 or FLAC) → Internet Archive (FLAC/MP3/Ogg/AAC), with every step paced and cached.
- **Streaming fallback chain** adds Jamendo and Internet Archive after YouTube, lossless add-ons, Audius and SoundCloud.

## Highlights that stay lit across restarts

- **"All downloaded" highlight** is no longer a transient toggle. A lightweight `DownloadedTrackIdentity` projection + `downloadedIdentities` flow feed `areAllPlaylistTracksDownloaded`, so both local playlists and feed/YouTube playlists show the highlighted "downloaded" state after closing and reopening the app — and it turns off by itself when a song is added or a download is removed. Local/imported files count as downloaded; tapping the lit button still offers to remove the playlist's downloads.
- **Shuffle highlight**: `MusicPlayer.setShuffleEnabled` now writes to `PlaylistShuffleMemory` directly, so toggling shuffle from the mini-player, queue panel, notification or car keeps the playlist shuffle pill in sync; the playlist list's play buttons also honor the remembered shuffle.

## Release details

- Version **1.6.40** (Android versionCode **89**; Desktop 1.6.40; Hub 0.2.8).
- Assets: four signed APKs (`universal`, `android7`, `vivo-origin`, `quest3`), `play-store.aab`, Desktop setup EXE / MSI / portable ZIP, Hub EXE, full source ZIP, `latest.json`, `SHA256SUMS-1.6.40.txt`.
- Tests: `V1640RegressionTest` (10 tests: primary-artist queries, search cache/soft-block handling, persistent downloaded highlights, playback source memory, Jamendo/Archive gates, mirror auto-download default) plus `V1639RegressionTest`, `V1638RegressionTest` and the download, music, YT Music, playlist, Spotify and playback regression suites pass.
- PWA note: Onyx Web stays embedded in Onyx Hub (`/app/`, reachable on LAN or through Tailscale Funnel). No Vercel deployment is needed.
