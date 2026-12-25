# Onyx Music 1.6.44

**Downloaded playlists actually play their downloaded songs, songs no longer skip because a local file is missing, lyrics load while you listen in the background, you can pick your music & lyrics sources in one place, adding to playlists (Spotify + YouTube Music) works again, and Onyx playlists can now be synced to Spotify - manually or automatically.**

## From your phone logs (23-25 Dec)
- **Crash:** the Samsung Vulkan `RenderThread` crash happened again on 1.6.42 (23 Dec 09:31) - same `libhwui.so` → `vulkan.samsung.so` `setAndBindTextures` fault while music was playing. 1.6.43 ran ~2 days clean. As a follow-up, GPU blur passes (`RenderEffect` / `Modifier.blur`) are now skipped on Android 16+ and replaced with cheap CPU-blurred covers / plain scrims, with a tighter image cache on SDK 36+.
- **"This playlist is downloaded but won't play":** "Vibey Yet Upbeat" had 8 of 15 songs stored as percent-encoded local paths (`/storage/emulated/0/Music/Onyx%20Music/track/...`). The files are really there (with spaces); the app saved the download's `file://` path instead of the song's YouTube link when you added a downloaded song to a playlist, and then tried to open a file literally named `%20`. Result: `ERROR_CODE_IO_FILE_NOT_FOUND` every 3 seconds and automatic skipping.
- **Spotify Web API was 429 all day:** `/v1/search` 62×, `/v1/me/playlists` 31×, `/v1/me/player` 20× - while Pathfinder answered 3,232 times. That is why "Add to playlist" failed to match songs on Spotify and why removing songs did nothing.
- **Lyrics were paused in the background:** `SpotifyLyrics: Failed to fetch Spotify color lyrics ... Onyx metadata paused while app is in background` - the background traffic guard blocked LRCLIB, Musixmatch, Genius, lyrics mirrors, Spotify's lyric search and Apple's lyrics match whenever the app wasn't on screen.

## Downloaded songs play - and never lie about being downloaded
- Old playlists with `%20`-encoded local paths are repaired automatically on first load (including "Vibey Yet Upbeat" and the few Liked Songs rows), and playback decodes such paths on the fly.
- Adding a downloaded song to a playlist stores its normal `https://music.youtube.com/watch?v=...` URL again (only pure device files keep their storage path), so the playlist keeps working even if you delete the download.
- If a local file really is gone, the player no longer treats it as "permanently broken" and skips: it retries the song as a stream (by YouTube id or title/artist) once before moving on.
- The "all downloaded" highlight now checks that each file still exists and is readable before lighting up.

## Music & lyrics sources - now real general preferences
- **Settings → Music & lyrics sources** (right in Essentials):
  - Music source priority: *Downloads → Lossless → YT Music*, *Lossless → YT Music*, or *Downloads → YT Music*;
  - "Prefer lossless / Hi-Res when available" and "Also ask installed provider modules";
  - Lyrics source: Auto or any provider (Onyx, lrc.red, Apple Music, BetterLyrics, QQ Karaoke, Kugou, Syllable-Sync, Video-Match, Catalog, LRCLIB, LyricsPlus, Unison, YouTube Captions, YouTube Music, Megalobiz, Spotify, Genius) with automatic fallback;
  - "Word-by-word lyrics when available" and a shortcut to per-playlist / per-song overrides.
- Lyrics providers and the current-song matches (Spotify lyric search, Apple/LastWave track matching) are no longer paused when the app is in the background, so lyrics show up while the screen is off, in the car or in another app.

## Add to playlists & Sync to Spotify
- **Adding to Spotify playlists works again:** when Spotify's Web API search is rate-limited (429), track matching falls back to the web player's Pathfinder search - no more "Couldn't match 'X' on Spotify" for ordinary songs. Removing from a Spotify playlist uses the web player's `removeFromPlaylist` mutation, so unticking works too.
- **Adding to YouTube Music playlists:** songs without a YouTube id (from Spotify playlists or device files) get one strict title/artist match first, and if it still can't be added you get a clear reason instead of a silent failure.
- **New: Sync to Spotify.** In a playlist's menu choose **"Sync to Spotify…"** (or from a linked Spotify card: **"Onyx ↔ Spotify sync…"**), pick one of your Spotify playlists, and Onyx adds every song that's missing there, matched to real Spotify tracks. The link is remembered, and with **"Auto-sync new songs"** on (default) new songs you add to the Onyx playlist are pushed automatically. "Sync now" pushes on demand; "Unlink" stops syncing without touching either playlist. Nothing is ever removed from Spotify by the sync. (Spotify doesn't offer a usable create-playlist API for this account - its REST API is rate-limited and the web player creates playlists through an internal protobuf service - so the sync mirrors into an existing Spotify playlist of your choice.)

## Library polish
- Local songs and Downloads are only shown at the top of **All** and **Imported**; the YT Music, Spotify, Generated and Pinned tabs now show only their own playlists.

## Release details
- Version **1.6.44** (Android versionCode **93**; Desktop 1.6.44; Hub 0.2.8).
- New `SpotifyPlaylistMirror`, `MusicLyricsSourcesSheet`, `SpotifyMirrorDialog`, `OnyxBlur.kt`, `V1644RegressionTest` (8 tests).
- Assets: four signed APKs (`universal`, `android7`, `vivo-origin`, `quest3`), `play-store.aab`, Desktop setup EXE / MSI / portable ZIP, Hub EXE, full source ZIP, `latest.json`, `SHA256SUMS-1.6.44.txt`.
