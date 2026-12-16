## Onyx Music 1.6.25 — Spotify generated playlists + Skip insights

### Spotify generated playlists now appear in Onyx
- **Spotify Home feed discovery**: Spotify's generated playlists — Discover Weekly, Daily Mixes, Release Radar, Made For You shelves and AI / prompted playlists — are not always listed in the saved library playlists endpoint. Onyx now also reads Spotify's Home feed (Pathfinder `home`) and adds every playlist card there to the Spotify playlist list, deduped against your library playlists. They show up in Library → Spotify and in the Spotify import picker and open/play like any other Spotify playlist.
- **More reliable Spotify operation hashes**: Onyx discovers the live persisted-query hash for each Spotify operation by scanning the web player bundles (cached for the session, both declaration formats supported), so the Home operation works even when its hash moves to a route chunk.
- **Tolerant library parsing**: new wrapper shapes for prompted/generated playlists in Spotify's library list are unwrapped instead of being dropped.
- Home-discovered playlists are excluded from the per-playlist track-count hydration loop, so refreshing Spotify playlists stays cheap (one Home request, not dozens of extra lookups).
- Desktop 1.6.25 gets the matching Home-feed merge in its Spotify playlist list.

### Skip insights — know which songs you don't really like
- **Stats hub → Most skipped songs**: lifetime summary pills (total skips, songs skipped, overall skip rate), a **Most skipped / Highest skip %** switch, and a ranked list showing each song’s skips, skip rate, verdict (“Usually skipped”, “Often skipped”, “Skipped before finishing”, “Mostly finished”), completion count and minutes heard, with a progress bar. Tapping a song opens its track detail sheet.
- **Stats hub → Playlists with the most skips**: ranks your playlists by total skips and skip rate and shows the top skipped songs in each, so you can see where songs you skip are concentrated.
- **Per-playlist Skip insights**:
  - In any saved/local/YouTube Music playlist: open the overflow menu → **Skip insights** to see the playlist’s most-skipped songs with a one-tap **Remove** button for each (Liked Songs removals still unlike properly everywhere).
  - In Spotify/online playlists: a **Skip insights** row above the track list shows the playlist's skip summary and opens the same ranked list.
- **How it’s measured**: a skip is counted when you move on before 85% of the track was heard; a completed play is counted when it finishes naturally or after 85%. Skip rate = skips ÷ (skips + completed plays). Matching handles remastered/alternate titles and video IDs.
- Carries all 1.6.24 ANR/OOM fixes, search and background performance improvements, and Liked Songs consistency protections; Windows desktop 1.6.25 bundles Onyx Hub 0.2.7.
