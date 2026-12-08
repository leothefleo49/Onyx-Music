package com.lastwave.app.ui.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lastwave.app.data.scrobble.ScrobbleEventDao
import com.lastwave.app.data.scrobble.ScrobbleEventEntity
import com.lastwave.app.data.scrobble.ScrobbleRulesEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Calendar
import javax.inject.Inject

enum class WrappedRange(val label: String) {
    WEEK("7 days"),
    MONTH("30 days"),
    YEAR("This year"),
    ALL("All time"),
}

data class WrappedItem(
    val title: String,
    val subtitle: String,
    val artworkUrl: String? = null,
    val plays: Int = 0,
)

data class OnyxWrappedUiState(
    val year: Int = Calendar.getInstance().get(Calendar.YEAR),
    val range: WrappedRange = WrappedRange.YEAR,
    val isLoading: Boolean = true,
    val hasData: Boolean = false,
    val totalMinutes: Long = 0L,
    val plays: Int = 0,
    val uniqueTracks: Int = 0,
    val uniqueArtists: Int = 0,
    val uniqueAlbums: Int = 0,
    val topArtists: List<WrappedItem> = emptyList(),
    val topTracks: List<WrappedItem> = emptyList(),
    val topAlbums: List<WrappedItem> = emptyList(),
    val topSource: String = "",
    val peakHour: String = "",
    val longestStreakDays: Int = 0,
    val personality: String = "",
)

@HiltViewModel
class OnyxWrappedViewModel @Inject constructor(
    private val scrobbleEventDao: ScrobbleEventDao,
) : ViewModel() {

    private val _state = MutableStateFlow(OnyxWrappedUiState())
    val state: StateFlow<OnyxWrappedUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load(range: WrappedRange = _state.value.range) {
        viewModelScope.launch {
            val events = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    scrobbleEventDao.getAll()
                }
            }.getOrDefault(emptyList())
            val wrapped = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                buildWrapped(events, range)
            }
            _state.value = wrapped
        }
    }

    fun setRange(range: WrappedRange) {
        _state.value = _state.value.copy(range = range, isLoading = true)
        load(range)
    }

    private fun buildWrapped(events: List<ScrobbleEventEntity>, range: WrappedRange): OnyxWrappedUiState {
        val year = Calendar.getInstance().get(Calendar.YEAR)
        val now = System.currentTimeMillis()
        val (start, end) = when (range) {
            WrappedRange.WEEK -> now - 7L * 24L * 60L * 60L * 1000L to now + 1L
            WrappedRange.MONTH -> now - 30L * 24L * 60L * 60L * 1000L to now + 1L
            WrappedRange.ALL -> Long.MIN_VALUE to Long.MAX_VALUE
            WrappedRange.YEAR -> Calendar.getInstance().apply {
                clear()
                set(Calendar.YEAR, year)
                set(Calendar.MONTH, Calendar.JANUARY)
                set(Calendar.DAY_OF_MONTH, 1)
            }.timeInMillis to Calendar.getInstance().apply {
                clear()
                set(Calendar.YEAR, year + 1)
                set(Calendar.MONTH, Calendar.JANUARY)
                set(Calendar.DAY_OF_MONTH, 1)
            }.timeInMillis
        }

        fun listenMs(event: ScrobbleEventEntity): Long = when {
            event.listenedMs > 0L -> event.listenedMs
            event.durationMs > 0L -> event.durationMs
            else -> 210_000L
        }

        class ArtistBucket(var plays: Int = 0, var ms: Long = 0L)
        class TrackBucket(
            var plays: Int = 0,
            var latestMs: Long = Long.MIN_VALUE,
            var title: String = "",
            var artist: String = "",
            var artworkUrl: String? = null,
        )
        class AlbumBucket(
            var plays: Int = 0,
            var latestMs: Long = Long.MIN_VALUE,
            var artist: String = "",
            var artworkUrl: String? = null,
        )

        val artistBuckets = HashMap<String, ArtistBucket>()
        val trackBuckets = HashMap<String, TrackBucket>()
        val albumBuckets = HashMap<String, AlbumBucket>()
        val sourceCounts = HashMap<String, Int>()
        val uniqueArtistsLower = HashSet<String>()
        val uniqueAlbumsLower = HashSet<String>()
        val hourCounts = IntArray(24)
        val timestamps = ArrayList<Long>()
        val cal = Calendar.getInstance()

        var playCount = 0
        var totalMs = 0L
        for (event in events) {
            if (!com.lastwave.app.data.scrobble.ScrobbleMediaCategory.isMusic(event.mediaCategory)) continue
            if (event.scrobbledAtMs !in start until end) continue
            playCount++
            val dur = listenMs(event)
            totalMs += dur
            timestamps += event.scrobbledAtMs

            val trimmedArtist = event.artist.trim()
            val artistName = trimmedArtist.ifBlank { "Unknown Artist" }
            val ab = artistBuckets.getOrPut(artistName) { ArtistBucket() }
            ab.plays++
            ab.ms += dur
            if (trimmedArtist.isNotBlank()) uniqueArtistsLower += trimmedArtist.lowercase()

            val tb = trackBuckets.getOrPut(event.trackKey) { TrackBucket() }
            tb.plays++
            if (event.scrobbledAtMs >= tb.latestMs) {
                tb.latestMs = event.scrobbledAtMs
                tb.title = event.title.ifBlank { "Unknown Title" }
                tb.artist = event.artist.ifBlank { "Unknown Artist" }
            }
            if (tb.artworkUrl.isNullOrBlank() && !event.artworkUrl.isNullOrBlank()) {
                tb.artworkUrl = event.artworkUrl
            }

            if (event.album.isNotBlank()) {
                val trimmedAlbum = event.album.trim()
                uniqueAlbumsLower += trimmedAlbum.lowercase()
                val alb = albumBuckets.getOrPut(trimmedAlbum) { AlbumBucket() }
                alb.plays++
                if (event.scrobbledAtMs >= alb.latestMs) {
                    alb.latestMs = event.scrobbledAtMs
                    alb.artist = event.artist.ifBlank { "Unknown Artist" }
                }
                if (alb.artworkUrl.isNullOrBlank() && !event.artworkUrl.isNullOrBlank()) {
                    alb.artworkUrl = event.artworkUrl
                }
            }

            val src = event.sourceAppName.ifBlank { "Onyx Music" }
            sourceCounts[src] = (sourceCounts[src] ?: 0) + 1

            cal.timeInMillis = event.scrobbledAtMs
            hourCounts[cal.get(Calendar.HOUR_OF_DAY)]++
        }

        if (playCount == 0) {
            return OnyxWrappedUiState(year = year, range = range, isLoading = false, hasData = false)
        }

        val artists = artistBuckets.entries
            .sortedByDescending { it.value.ms }
            .take(5)
            .map { (artist, b) ->
                WrappedItem(
                    title = artist,
                    subtitle = "${b.plays} plays \u2022 ${formatMinutes(b.ms)}",
                    plays = b.plays,
                )
            }
        val tracks = trackBuckets.values
            .sortedByDescending { it.plays }
            .take(5)
            .map { b ->
                WrappedItem(
                    title = b.title,
                    subtitle = "${b.artist} \u2022 ${b.plays} plays",
                    artworkUrl = b.artworkUrl,
                    plays = b.plays,
                )
            }
        val albums = albumBuckets.entries
            .sortedByDescending { it.value.plays }
            .take(5)
            .map { (album, b) ->
                WrappedItem(
                    title = album,
                    subtitle = "${b.artist} \u2022 ${b.plays} plays",
                    artworkUrl = b.artworkUrl,
                    plays = b.plays,
                )
            }
        val source = sourceCounts.maxByOrNull { it.value }?.key.orEmpty()
        val peakHourIndex = hourCounts.indices.maxByOrNull { hourCounts[it] } ?: 0
        val peakHour = when (peakHourIndex) {
            in 5..11 -> "Morning (${formatHour(peakHourIndex)})"
            in 12..16 -> "Afternoon (${formatHour(peakHourIndex)})"
            in 17..21 -> "Evening (${formatHour(peakHourIndex)})"
            else -> "Late night (${formatHour(peakHourIndex)})"
        }
        val personality = when (peakHourIndex) {
            in 5..8 -> "Early riser"
            in 9..11 -> "Morning commuter"
            in 12..16 -> "Afternoon listener"
            in 17..21 -> "Evening wind-down"
            else -> "Night owl"
        }
        val streaks = ScrobbleRulesEngine.computeStreaks(timestamps)

        return OnyxWrappedUiState(
            year = year,
            range = range,
            isLoading = false,
            hasData = true,
            totalMinutes = totalMs / 60_000L,
            plays = playCount,
            uniqueTracks = trackBuckets.size,
            uniqueArtists = uniqueArtistsLower.size,
            uniqueAlbums = uniqueAlbumsLower.size,
            topArtists = artists,
            topTracks = tracks,
            topAlbums = albums,
            topSource = source,
            peakHour = peakHour,
            longestStreakDays = streaks.longestStreakDays,
            personality = personality,
        )
    }

    private fun formatMinutes(ms: Long): String {
        val minutes = ms / 60_000L
        return if (minutes >= 60) "${minutes / 60}h ${minutes % 60}m" else "${minutes}m"
    }

    private fun formatHour(hour: Int): String {
        val normalized = if (hour % 12 == 0) 12 else hour % 12
        val suffix = if (hour < 12) "AM" else "PM"
        return "$normalized $suffix"
    }
}
