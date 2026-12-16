## Onyx Music 1.6.24 — ANR/lag/OOM fixes + Liked Songs that stay liked

### Why the phone kept saying "Onyx Music isn't responding"
Pulled the ANR trace and full bugreport from the phone (Android 17, Samsung SM-F766U). The main thread was blocked in `SearchRepository.personalize` → `TextMatch.normalize` waiting for GC, with four 5-second "main thread stalled" episodes, 507 MB/512 MB heap and the process burning 300–400% CPU across `TextMatch.normalize` / `likedMarkers` / regex workers. It ended in an `OutOfMemoryError` crash and a restart that immediately re-pulled the whole 35-page Liked Music playlist and ran a 12-million-comparison reconciliation loop.

### Performance & stability fixes
- **Search no longer blocks the UI**: personalisation is computed once per 30 s on `Dispatchers.Default` as a cached index shared across all provider lists; merging/ranking runs off the main thread; fast typing search only queries YouTube songs + the local index, with artists/albums/catalog providers arriving after the 800 ms settle. Debounces are 220 ms (suggestions) / 200 ms (fast) / 800 ms (full).
- **`TextMatch.normalize` rewritten for speed** with identical output: single-pass word filtering instead of regex replaces, one combined compound-variant regex instead of 15, ASCII fast path (no Unicode Normalizer), hoisted regex constants, and a bounded cache. `GeneratedTrack.key` is lazily cached and YouTube video-id extraction no longer runs `Uri.parse` + regex on every call.
- **`likedMarkers()` memoised** and used as hash sets in like-sync reconciliation — the 3,500-song O(n²) scan is now O(n), so the CPU no longer stays pegged after each Liked Music sync.
- **Like-sync journal cached in memory**, partial sync checks are read-only (no 1 MB DataStore rewrite when nothing changed), playlist edit bursts coalesce, the persisted pull timestamp is awaited before the account check, and foreground Liked Music reconciliation runs hourly (submitted-like confirmations and pending retries still pull immediately) so cold starts stop firing a 35-page browse storm.
- **Background work trimmed**: Spotify liked-marker rebuild has a per-entry cache, Local Stats is cached 20 s and runs on `Dispatchers.Default`, `ArtistHelper.isPlayCountOrStat` uses fast early-outs + cache, canonical liked/local playlists are cached instead of decoded from SQLite every lookup, local search uses cached lowercased haystacks.

### Liked Songs consistency
- **Hub sync never blanks or duplicates Liked Songs anymore**: empty liked snapshots from another device are ignored, remote likes merge into the one canonical local liked row, remote deletes of Liked Songs are ignored, and only the single non-empty canonical liked list is published. Its Hub payload is deterministically sorted to match the Hub's canonical JSON, so devices converge instead of re-uploading 1 MB snapshots. The repository now always prefers the richest liked row, so an empty duplicate cannot shadow the real list.
- **Mass-unlike protection**: a sudden disappearance of 20+ songs (or over half the library) in one capture is treated as a sync/read glitch — no `unlike` writes are sent to YouTube Music and the previous snapshot is kept. Missing playlist reads are ignored.
- **Desktop 1.6.24** gets the matching fixes: ignores empty liked snapshots, merges remote liked lists into the PC's single liked row, and never deletes Liked Songs from a remote tombstone.

### Carries forward
All 1.6.23 Tesla/Bluetooth playback, resume, skip, pause-state and media-control fixes, plus the cold-start foreground-service crash fix and startup/sync improvements. Windows desktop 1.6.24 bundles Onyx Hub 0.2.7.
