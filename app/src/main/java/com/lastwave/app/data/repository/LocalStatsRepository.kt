package com.lastwave.app.data.repository

import com.lastwave.app.data.local.db.DownloadedTrackDao
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.scrobble.ScrobbleEventDao
import com.lastwave.app.data.scrobble.ScrobbleEventEntity
import com.lastwave.app.data.scrobble.ScrobbleMediaCategory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local Stats Mode for the Stats tab (HomeScreen).
 *
 * When Last.fm is NOT connected (or temporarily offline), the Stats page draws
 * first from real timestamped plays in [OnyxScrobbleDatabase] (both Onyx Music
 * and external apps via the built-in Pano-style scrobbler), falling back to
 * saved playlists and downloaded tracks when no scrobble events exist yet.
 */
@Singleton
class LocalStatsRepository @Inject constructor(
    private val playlistRepository: PlaylistRepository,
    private val downloadedTrackDao: DownloadedTrackDao,
    private val scrobbleEventDao: ScrobbleEventDao,
) {
    data class LocalStats(
        val stats: HomeStats,
        val topTracks: List<HomeTrack>,
        val topArtists: List<HomeArtistItem>,
        val topAlbums: List<HomeAlbum>,
        val recentTracks: List<HomeTrack> = emptyList(),
        val topTracks7Days: List<HomeTrack> = emptyList(),
        val topTracks30Days: List<HomeTrack> = emptyList(),
    )

    @Volatile private var cachedLoad: Pair<Long, LocalStats>? = null

    suspend fun load(): LocalStats = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        val now = System.currentTimeMillis()
        cachedLoad?.takeIf { now - it.first < 20_000L }?.let { return@withContext it.second }
        val scrobbleEvents = runCatching { scrobbleEventDao.getAll() }.getOrDefault(emptyList())
        val musicEvents = scrobbleEvents.filter { ScrobbleMediaCategory.isMusic(it.mediaCategory) }
        val result = if (musicEvents.isNotEmpty()) {
            buildFromMusicEvents(musicEvents)
        } else {
            buildFromLibraryFallback()
        }
        cachedLoad = now to result
        result
    }

    fun invalidateCache() {
        cachedLoad = null
    }

    private class TrackAgg(
        var count: Int = 0,
        var latestAtMs: Long = Long.MIN_VALUE,
        var title: String = "",
        var artist: String = "",
        var artworkUrl: String? = null,
        var album: String? = null,
        var durationMs: Long? = null,
    ) {
        fun record(ev: ScrobbleEventEntity) {
            count++
            if (ev.scrobbledAtMs >= latestAtMs) {
                latestAtMs = ev.scrobbledAtMs
                title = ev.title
                artist = ev.artist
            }
            if (artworkUrl.isNullOrBlank() && !ev.artworkUrl.isNullOrBlank()) {
                artworkUrl = ev.artworkUrl
            }
            if (album.isNullOrBlank() && ev.album.isNotBlank()) {
                album = ev.album
            }
            if (durationMs == null && ev.durationMs > 0L && ev.durationMs != 210_000L) {
                durationMs = ev.durationMs
            }
        }

        fun toHomeTrack(): HomeTrack = HomeTrack(
            name = title,
            artist = artist,
            artworkUrl = artworkUrl,
            timestampMillis = latestAtMs.takeIf { it != Long.MIN_VALUE },
            playCount = count,
            album = album,
            durationMs = durationMs,
        )
    }

    private class ArtistAgg(
        val name: String,
        var count: Int = 0,
        var artworkUrl: String? = null,
    )

    private class AlbumAgg(
        val name: String,
        val artist: String,
        var count: Int = 0,
        var artworkUrl: String? = null,
    )

    /**
     * Pure single-pass aggregation of music-only scrobble events into [LocalStats],
     * shared by both offline Local Stats Mode and unified multi-platform Home stats
     * (Spotify + YT Music + Last.fm).
     *
     * Aggregates in compact mutable accumulators instead of building 7 full-table
     * `groupBy`/`sortedByDescending` list copies (which caused OOM on large histories).
     */
    fun buildFromMusicEvents(events: List<ScrobbleEventEntity>): LocalStats {
        val now = System.currentTimeMillis()
        val cutoff7 = now - 7L * 86_400_000L
        val cutoff30 = now - 30L * 86_400_000L

        val byTrack = HashMap<String, TrackAgg>(512)
        val byTrack7 = HashMap<String, TrackAgg>(128)
        val byTrack30 = HashMap<String, TrackAgg>(256)
        val byArtist = HashMap<String, ArtistAgg>(256)
        val byAlbum = HashMap<String, AlbumAgg>(256)
        // Min-heap capped at 150 entries keeps the newest scrobbles without sorting the entire history.
        val recentHeap = java.util.PriorityQueue<ScrobbleEventEntity>(
            151,
            compareBy<ScrobbleEventEntity> { it.scrobbledAtMs },
        )

        var validCount = 0L
        for (ev in events) {
            if (!ScrobbleMediaCategory.isMusic(ev.mediaCategory)) continue
            if (ev.title.isBlank() || ev.artist.isBlank()) continue
            if (com.lastwave.app.util.ArtistHelper.isPlayCountOrStat(ev.artist)) continue
            validCount++

            byTrack.getOrPut(ev.trackKey) { TrackAgg() }.record(ev)
            if (ev.scrobbledAtMs >= cutoff30) {
                byTrack30.getOrPut(ev.trackKey) { TrackAgg() }.record(ev)
                if (ev.scrobbledAtMs >= cutoff7) {
                    byTrack7.getOrPut(ev.trackKey) { TrackAgg() }.record(ev)
                }
            }

            val trimmedArtist = ev.artist.trim()
            val artistKey = trimmedArtist.lowercase()
            val artistAgg = byArtist.getOrPut(artistKey) { ArtistAgg(name = trimmedArtist) }
            artistAgg.count++
            if (artistAgg.artworkUrl.isNullOrBlank() && !ev.artworkUrl.isNullOrBlank()) {
                artistAgg.artworkUrl = ev.artworkUrl
            }

            if (ev.album.isNotBlank()) {
                val trimmedAlbum = ev.album.trim()
                val albumKey = "$artistKey|${trimmedAlbum.lowercase()}"
                val albumAgg = byAlbum.getOrPut(albumKey) { AlbumAgg(name = trimmedAlbum, artist = trimmedArtist) }
                albumAgg.count++
                if (albumAgg.artworkUrl.isNullOrBlank() && !ev.artworkUrl.isNullOrBlank()) {
                    albumAgg.artworkUrl = ev.artworkUrl
                }
            }

            if (recentHeap.size < 150) {
                recentHeap.offer(ev)
            } else if (ev.scrobbledAtMs > recentHeap.peek()!!.scrobbledAtMs) {
                recentHeap.poll()
                recentHeap.offer(ev)
            }
        }

        if (validCount == 0L) return buildEmpty()

        val topTracks = byTrack.values
            .sortedByDescending { it.count }
            .take(50)
            .map { it.toHomeTrack() }
        val topTracks7 = byTrack7.values
            .sortedByDescending { it.count }
            .take(50)
            .map { it.toHomeTrack() }
        val topTracks30 = byTrack30.values
            .sortedByDescending { it.count }
            .take(50)
            .map { it.toHomeTrack() }

        val recentTracks = recentHeap
            .sortedByDescending { it.scrobbledAtMs }
            .map { ev ->
                HomeTrack(
                    name = ev.title,
                    artist = ev.artist,
                    artworkUrl = ev.artworkUrl,
                    timestampMillis = ev.scrobbledAtMs,
                    playCount = byTrack[ev.trackKey]?.count ?: 1,
                    album = ev.album.ifBlank { null },
                    durationMs = ev.durationMs.takeIf { it > 0L && it != 210_000L },
                )
            }

        val topArtists = byArtist.values
            .sortedByDescending { it.count }
            .take(30)
            .map { agg ->
                HomeArtistItem(
                    name = agg.name,
                    playCount = agg.count.toLong(),
                    artworkUrl = agg.artworkUrl,
                )
            }

        val topAlbums = byAlbum.values
            .sortedByDescending { it.count }
            .take(20)
            .map { agg ->
                HomeAlbum(
                    name = agg.name,
                    artist = agg.artist,
                    artworkUrl = agg.artworkUrl,
                    playCount = agg.count.toLong(),
                )
            }

        return LocalStats(
            stats = HomeStats(
                scrobbles = validCount,
                trackCount = byTrack.size.toLong(),
                artistCount = byArtist.size.toLong(),
                albumCount = byAlbum.size.toLong(),
                avatarUrl = null,
            ),
            topTracks = topTracks,
            topArtists = topArtists,
            topAlbums = topAlbums,
            recentTracks = recentTracks,
            topTracks7Days = topTracks7,
            topTracks30Days = topTracks30,
        )
    }

    private suspend fun buildFromLibraryFallback(): LocalStats {
        val playlists = runCatching { playlistRepository.getAll() }.getOrDefault(emptyList())
        val liked = runCatching { playlistRepository.getLikedSongs()?.tracks.orEmpty() }.getOrDefault(emptyList())
        val downloaded = runCatching { downloadedTrackDao.getAllList() }.getOrDefault(emptyList())

        val allTracks = (playlists.flatMap { it.tracks } + liked)
            .filter { it.name.isNotBlank() && it.artist.isNotBlank() && !com.lastwave.app.util.ArtistHelper.isPlayCountOrStat(it.artist) }

        val playCounts = allTracks.groupingBy { it.key }.eachCount()
        val totalPlays = playCounts.values.sum().toLong()
        val distinctTracks = playCounts.size.toLong()

        val artistPlays = allTracks.groupingBy { it.artist.trim().lowercase() }.eachCount()
        val artistDisplay = allTracks.groupBy { it.artist.trim().lowercase() }
            .mapValues { (_, tracks) -> tracks.firstOrNull()?.artist?.trim().orEmpty() }
        val distinctArtists = artistPlays.size.toLong()

        val albumKeys = allTracks.mapNotNull { it.album?.trim()?.takeIf(String::isNotBlank)?.lowercase() }
            .toSet().size.toLong()
        val downloadAlbums = downloaded.mapNotNull { it.album.trim().takeIf(String::isNotBlank)?.lowercase() }
            .toSet().size.toLong()
        val distinctAlbums = maxOf(albumKeys, downloadAlbums)
        val scrobbles = totalPlays + downloaded.size.toLong()

        val topTracks = playCounts.entries
            .sortedByDescending { it.value }
            .take(50)
            .mapNotNull { (key, count) ->
                val track = allTracks.firstOrNull { it.key == key } ?: return@mapNotNull null
                HomeTrack(
                    name = track.name,
                    artist = track.artist,
                    artworkUrl = track.artworkUrl,
                    timestampMillis = null,
                    playCount = count,
                    album = track.album?.takeIf { it.isNotBlank() },
                    durationMs = track.durationMs?.takeIf { it > 0L },
                )
            }

        val topArtists = artistPlays.entries
            .sortedByDescending { it.value }
            .take(30)
            .map { (key, count) ->
                val display = artistDisplay[key].orEmpty().ifBlank { key }
                val artwork = allTracks.firstOrNull {
                    it.artist.trim().lowercase() == key && !it.artworkUrl.isNullOrBlank()
                }?.artworkUrl
                HomeArtistItem(name = display, playCount = count.toLong(), artworkUrl = artwork)
            }

        data class AlbumSeed(val artist: String, val title: String, val artworkUrl: String?)
        val albumSeeds = allTracks.mapNotNull { t ->
            val album = t.album?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            AlbumSeed(t.artist.trim(), album, t.artworkUrl)
        } + downloaded.mapNotNull { d ->
            val album = d.album.trim().takeIf(String::isNotBlank) ?: return@mapNotNull null
            val cleanArtist = d.artist.trim().takeIf { !com.lastwave.app.util.ArtistHelper.isPlayCountOrStat(it) && it.isNotBlank() } ?: "Unknown artist"
            AlbumSeed(cleanArtist, album, d.artworkUrl)
        }
        val albumGroups = albumSeeds.groupBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }
        val topAlbums = albumGroups.entries
            .sortedByDescending { it.value.size }
            .take(10)
            .map { (_, seeds) ->
                val first = seeds.first()
                HomeAlbum(
                    name = first.title,
                    artist = first.artist,
                    artworkUrl = seeds.firstOrNull { !it.artworkUrl.isNullOrBlank() }?.artworkUrl,
                    playCount = seeds.size.toLong(),
                )
            }

        return LocalStats(
            stats = HomeStats(
                scrobbles = scrobbles,
                trackCount = distinctTracks,
                artistCount = distinctArtists,
                albumCount = distinctAlbums,
                avatarUrl = null,
            ),
            topTracks = topTracks,
            topArtists = topArtists,
            topAlbums = topAlbums,
        )
    }

    private fun buildEmpty(): LocalStats = LocalStats(
        stats = HomeStats(0L, 0L, 0L, 0L, null),
        topTracks = emptyList(),
        topArtists = emptyList(),
        topAlbums = emptyList(),
    )
}
