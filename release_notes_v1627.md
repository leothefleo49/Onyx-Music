## Onyx Music 1.6.27 - update dialog fix, manual Spotify link import, faster Home and instant play

### Update dialog no longer asks to "Authenticate & Install" again mid-install
- Once you tap **Authenticate & Install**, Android's confirm-install intent is consumed so coming back to Onyx can never resurrect the "Authenticate & Install" dialog.
- If Android's installer is still downloading/applying the update when Onyx is visible again, the locked screen now says **"Installing update - Installing vX in Android's installer"** (no button, nothing else to tap) and stays there until the installer reports a result or its session ends.
- The normal update dialog now reflects the real stage everywhere: header shows "Updating Onyx Music" and the button shows **Downloading / Verifying / Installing** instead of "Update Ready to Finalize" while a download is already running. The helper note no longer tells you to tap Finalize during a download.

### Spotify prompted / AI playlists: deeper discovery + manual import by link
- Spotify wraps generated, prompted and AI playlists in new nested wrapper shapes. Onyx now searches the whole playlist card subtree at any depth for the playlist payload - for both the Spotify **Home feed** and **library** responses - instead of only unwrapping one layer.
- Added diagnostic log lines (`SpotifyImport`) reporting how many Home-feed playlists were parsed and which ones were merged, so any future miss is visible in diagnostics.
- **Manual import is now one tap away**: Library -> Playlists shows an **"Import a Spotify playlist by link"** card (and a link icon in the header). Paste a Spotify **Share -> Copy link** link to import any playlist - including prompted/AI, private or public playlists when Spotify is connected. The existing link tab in Settings -> Spotify Playlists also explains this.

### Performance: less Home storm, faster play, fewer wasted requests
- **Home feed**: artist lookups and verified album lookups are now cached on disk, so cold starts no longer re-run ~8 artist searches + up to 10 album searches + ~14 album page fetches. Last.fm album verification is skipped when artist discographies already supplied albums, and discovery, artist, album-art and radio fallbacks are time-boxed. This removes the 50-70 request InnerTube burst, cuts the 10-15s Home load and the repeated stop-the-world GC pauses behind the laggy UI.
- **Instant play**: stream-resolution innerTube `/player` and NewPipe extraction requests are tagged `X-Onyx-Playback` and bypass the 4-slot metadata lane and the background gate. Tapping play no longer waits behind feed, search, artwork or lyrics calls.
- **Lyrics backoff**: providers that reject requests (401/402/403/429/5xx) are parked for 30 min - 6 hours instead of being retried for every track. This ends the per-song storm of 401/402/404/530 requests from `lyrics-api.boidu.dev`, `lyricsplus.*` mirrors, `unison.boidu.dev` and `api-lyrics.simpmusic.org`.
- **Startup liked-songs sync** (`fetchLibraryTracks`) is allowed through the background metadata gate, stopping the "Onyx metadata paused while app is in background" retry failures right after launch.
- **Cleaner logs**: Last.fm 403 debug stack traces are now a single line, removing false `EXCEPTION_LOGGED` entries from auto-bug reports.

### Notes
- Version **1.6.27** (versionCode 76), signed with the same release keystore. Carries all 1.6.26 changes (pre-update log backup to the Hub PC + phone log reset, cellular Hub reconnect backoff, false PLAYBACK_FAULT fix, stream failure reasons) plus 1.6.25 Spotify Home discovery / Skip insights. Windows Desktop 1.6.27 (same version for the updater) bundles Onyx Hub 0.2.8 with Onyx Web at `/app/`.
