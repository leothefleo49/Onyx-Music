package com.lastwave.app.data.repository

import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import com.lastwave.app.data.local.db.SongPlayStatsEntity
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.playlist.SavedPlaylist
import kotlin.math.roundToInt

/**
 * One song's skip behaviour, ready to show in the Stats hub or a playlist's
 * "Skip insights" sheet. A skip is counted when playback moves on before 85%
 * of the track was heard; `playCount` counts completed plays.
 */
data class SkippedTrackInsight(
    val trackKey: String,
    val title: String,
    val artist: String,
    val artworkUrl: String?,
    val skipCount: Int,
    val playCount: Int,
    val totalListens: Int,
    val skipRatePercent: Int,
    val listenedMinutes: Long,
    val lastPlayedAtMillis: Long,
    val verdict: String,
    /** Index inside the playlist's original track list (-1 for overall stats). */
    val playlistTrackIndex: Int = -1,
)

data class PlaylistSkipInsights(
    val playlistId: Long,
    val playlistTitle: String,
    val trackCount: Int,
    val matchedTrackCount: Int,
    val skippedTrackCount: Int,
    val totalSkips: Int,
    val totalCompletes: Int,
    val skipRatePercent: Int,
    val mostSkipped: List<SkippedTrackInsight>,
)

data class OverallSkipInsights(
    val totalSkips: Int = 0,
    val totalCompletes: Int = 0,
    val overallSkipRatePercent: Int = 0,
    val tracksWithSkips: Int = 0,
    val skippedSongs: List<SkippedTrackInsight> = emptyList(),
    val playlistInsights: List<PlaylistSkipInsights> = emptyList(),
)

/** Minimal title/artist reference so local, YouTube and Spotify playlists share one calculator. */
data class SkipTrackRef(
    val title: String,
    val artist: String,
    val artworkUrl: String? = null,
    val videoId: String? = null,
    val index: Int = -1,
)

/** Fast lookup from a playlist track to its play/skip counters. */
class SkipStatsIndex(stats: List<SongPlayStatsEntity>) {
    private val byKey = HashMap<String, SongPlayStatsEntity>(stats.size * 2 + 8)
    private val byNorm = HashMap<String, SongPlayStatsEntity>(stats.size * 2 + 8)
    private val byVideo = HashMap<String, SongPlayStatsEntity>()

    init {
        for (stat in stats) {
            val key = rawKeyOf(stat.title, stat.artist) ?: stat.trackKey
            byKey.putIfAbsent(key, stat)
            byKey.putIfAbsent(stat.trackKey, stat)
            val norm = normKeyOf(stat.title, stat.artist)
            if (norm.isNotEmpty()) byNorm.putIfAbsent(norm, stat)
            stat.videoId?.takeIf { it.isNotBlank() }?.let { byVideo.putIfAbsent(it, stat) }
        }
    }

    fun lookup(title: String, artist: String, videoId: String? = null): SongPlayStatsEntity? {
        rawKeyOf(title, artist)?.let { key -> byKey[key]?.let { return it } }
        if (!videoId.isNullOrBlank()) byVideo[videoId]?.let { return it }
        val norm = normKeyOf(title, artist)
        return if (norm.isNotEmpty()) byNorm[norm] else null
    }

    private fun rawKeyOf(title: String, artist: String): String? {
        val t = title.trim()
        val a = artist.trim()
        if (t.isEmpty() || a.isEmpty()) return null
        return "${t}|${a}".lowercase()
    }

    private fun normKeyOf(title: String, artist: String): String {
        // baseTitle strips harmless packaging such as "(Remastered)" so a
        // remaster row in a playlist still matches the stats entry.
        val t = TextMatch.normalize(TextMatch.baseTitle(title))
        val a = TextMatch.normalize(TextMatch.baseTitle(artist))
        return if (t.isBlank() || a.isBlank()) "" else "$t|$a"
    }
}

object SkipInsightsCalculator {
    fun skipRatePercent(skipCount: Int, playCount: Int): Int {
        val total = skipCount + playCount
        if (total <= 0) return 0
        return ((skipCount.toDouble() * 100.0) / total.toDouble()).roundToInt().coerceIn(0, 100)
    }

    fun verdictFor(skipCount: Int, playCount: Int): String {
        val rate = skipRatePercent(skipCount, playCount)
        return when {
            skipCount >= 3 && rate >= 60 -> "Usually skipped"
            skipCount >= 2 && rate >= 50 -> "Often skipped"
            skipCount >= 1 && rate >= 50 -> "Skipped before finishing"
            skipCount >= 3 -> "Skipped sometimes"
            skipCount > 0 && rate < 30 && playCount >= 3 -> "Mostly finished"
            skipCount > 0 -> "Mixed"
            else -> "Finished"
        }
    }

    private fun toInsight(
        stat: SongPlayStatsEntity,
        playlistTrackIndex: Int = -1,
        artworkFallback: String? = null,
    ): SkippedTrackInsight {
        val total = stat.skipCount + stat.playCount
        return SkippedTrackInsight(
            trackKey = stat.trackKey,
            title = stat.title.ifBlank { "Unknown title" },
            artist = stat.artist.ifBlank { "Unknown artist" },
            artworkUrl = stat.artworkUrl?.takeIf { it.isNotBlank() } ?: artworkFallback,
            skipCount = stat.skipCount,
            playCount = stat.playCount,
            totalListens = total,
            skipRatePercent = skipRatePercent(stat.skipCount, stat.playCount),
            listenedMinutes = stat.totalPlayTimeMs / 60_000L,
            lastPlayedAtMillis = stat.lastPlayedAtMillis,
            verdict = verdictFor(stat.skipCount, stat.playCount),
            playlistTrackIndex = playlistTrackIndex,
        )
    }

    private val insightOrder = compareByDescending<SkippedTrackInsight> { it.skipCount }
        .thenByDescending { it.skipRatePercent }
        .thenByDescending { it.lastPlayedAtMillis }

    fun buildOverall(
        stats: List<SongPlayStatsEntity>,
        playlists: List<SavedPlaylist>,
        maxSongs: Int = 40,
        maxPlaylists: Int = 24,
    ): OverallSkipInsights {
        if (stats.isEmpty()) return OverallSkipInsights()
        val index = SkipStatsIndex(stats)
        val totalSkips = stats.sumOf { it.skipCount }
        val totalCompletes = stats.sumOf { it.playCount }
        val skippedSongs = stats.asSequence()
            .filter { it.skipCount > 0 }
            .map { toInsight(it) }
            .sortedWith(insightOrder)
            .take(maxSongs)
            .toList()
        val playlistInsights = playlists.asSequence()
            .filter { it.tracks.isNotEmpty() }
            .map { playlist -> buildForPlaylist(playlist, index) }
            .filter { it.totalSkips > 0 }
            .sortedWith(
                compareByDescending<PlaylistSkipInsights> { it.totalSkips }
                    .thenByDescending { it.skipRatePercent }
                    .thenBy { it.playlistTitle.lowercase() },
            )
            .take(maxPlaylists)
            .toList()
        return OverallSkipInsights(
            totalSkips = totalSkips,
            totalCompletes = totalCompletes,
            overallSkipRatePercent = skipRatePercent(totalSkips, totalCompletes),
            tracksWithSkips = stats.count { it.skipCount > 0 },
            skippedSongs = skippedSongs,
            playlistInsights = playlistInsights,
        )
    }

    fun buildForPlaylist(playlist: SavedPlaylist, stats: List<SongPlayStatsEntity>): PlaylistSkipInsights =
        buildForPlaylist(playlist, SkipStatsIndex(stats))

    fun buildForPlaylist(playlist: SavedPlaylist, index: SkipStatsIndex): PlaylistSkipInsights {
        val refs = playlist.tracks.mapIndexed { i, track ->
            SkipTrackRef(
                title = track.name,
                artist = track.artist,
                artworkUrl = track.artworkUrl,
                videoId = track.youtubeVideoIdOrNull(),
                index = i,
            )
        }
        return buildForRefs(playlist.id, playlist.title, refs, index)
    }

    /**
     * Builds per-playlist skip stats for any playlist (local/YouTube saved,
     * Spotify, etc.) from title/artist/videoId references.
     */
    fun buildForRefs(
        playlistId: Long,
        playlistTitle: String,
        refs: List<SkipTrackRef>,
        stats: List<SongPlayStatsEntity>,
    ): PlaylistSkipInsights = buildForRefs(playlistId, playlistTitle, refs, SkipStatsIndex(stats))

    fun buildForRefs(
        playlistId: Long,
        playlistTitle: String,
        refs: List<SkipTrackRef>,
        index: SkipStatsIndex,
    ): PlaylistSkipInsights {
        var matched = 0
        var skippedTracks = 0
        var totalSkips = 0
        var totalCompletes = 0
        val insights = ArrayList<SkippedTrackInsight>()
        val seenTrackKeys = HashSet<String>()
        for (ref in refs) {
            val stat = index.lookup(ref.title, ref.artist, ref.videoId) ?: continue
            matched++
            totalSkips += stat.skipCount
            totalCompletes += stat.playCount
            if (stat.skipCount > 0 && seenTrackKeys.add(stat.trackKey + "@" + ref.index)) {
                skippedTracks++
                insights += toInsight(stat, playlistTrackIndex = ref.index, artworkFallback = ref.artworkUrl)
            }
        }
        insights.sortWith(insightOrder)
        return PlaylistSkipInsights(
            playlistId = playlistId,
            playlistTitle = playlistTitle,
            trackCount = refs.size,
            matchedTrackCount = matched,
            skippedTrackCount = skippedTracks,
            totalSkips = totalSkips,
            totalCompletes = totalCompletes,
            skipRatePercent = skipRatePercent(totalSkips, totalCompletes),
            mostSkipped = insights,
        )
    }

    fun buildForTracks(
        playlistId: Long,
        playlistTitle: String,
        tracks: List<GeneratedTrack>,
        stats: List<SongPlayStatsEntity>,
    ): PlaylistSkipInsights {
        val refs = tracks.mapIndexed { i, track ->
            SkipTrackRef(
                title = track.name,
                artist = track.artist,
                artworkUrl = track.artworkUrl,
                videoId = track.youtubeVideoIdOrNull(),
                index = i,
            )
        }
        return buildForRefs(playlistId, playlistTitle, refs, stats)
    }
}
