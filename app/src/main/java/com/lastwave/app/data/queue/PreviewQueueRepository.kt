package com.lastwave.app.data.queue

import android.content.Context
import com.lastwave.app.playback.PlayableTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class PreviewQueue(
    val id: String,
    val title: String,
    val timestamp: Long,
    val tracks: List<PlayableTrack>,
    val artworkUrl: String? = null,
    /** Queue index the listener was on when this snapshot was taken. */
    val startIndex: Int = 0,
    /** Playback position inside the track at [startIndex] when saved. */
    val positionMs: Long = 0L,
    /** Preserves shuffle mode and exact play order so replaying resumes forward, never scrambled/reversed. */
    val shuffleEnabled: Boolean = false,
    val shuffleOrder: List<Int> = emptyList(),
)

@Singleton
class PreviewQueueRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val applicationScope: CoroutineScope,
    private val settingsPreferences: com.lastwave.app.data.local.SettingsPreferences,
) {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val file by lazy { File(context.filesDir, "preview_queues.json") }
    @Volatile private var pendingWriteJob: Job? = null

    private val _previewQueues = MutableStateFlow<List<PreviewQueue>>(emptyList())
    val previewQueues: StateFlow<List<PreviewQueue>> = _previewQueues.asStateFlow()

    init {
        applicationScope.launch(Dispatchers.IO) {
            loadFromDisk()
        }
    }

    private fun scheduleDiskFlush() {
        pendingWriteJob?.cancel()
        pendingWriteJob = applicationScope.launch(Dispatchers.IO) {
            delay(DISK_FLUSH_DEBOUNCE_MS)
            val snapshot = mutex.withLock { _previewQueues.value }
            runCatching {
                val encoded = json.encodeToString(snapshot)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(encoded)
                if (!tmp.renameTo(file)) {
                    file.writeText(encoded)
                    tmp.delete()
                }
            }.onFailure {
                android.util.Log.w("PreviewQueueRepo", "Failed to persist preview queues", it)
            }
        }
    }

    private suspend fun loadFromDisk() = mutex.withLock {
        runCatching {
            if (file.exists()) {
                val text = file.readText()
                val list = json.decodeFromString<List<PreviewQueue>>(text)
                val trimmed = trimToPolicy(list)
                val unique = trimmed.withUniqueIds()
                _previewQueues.value = unique
                if (unique !== trimmed) scheduleDiskFlush()
            }
        }.onFailure {
            android.util.Log.w("PreviewQueueRepo", "Failed to load preview queues", it)
        }
    }

    /** Applies the user's retention count and age limits. */
    private suspend fun trimToPolicy(list: List<PreviewQueue>): List<PreviewQueue> {
        val settings = runCatching { settingsPreferences.settings.first() }.getOrNull()
        val maxCount = settings?.queueHistoryLimit ?: 30
        val maxAgeMs = (settings?.queueHistoryDays ?: 30).toLong() * 24L * 60L * 60L * 1000L
        val cutoff = System.currentTimeMillis() - maxAgeMs
        return list.filter { it.timestamp >= cutoff }.take(maxCount)
    }

    /**
     * Repairs ids written by older builds, which used `"<millis>_<trackCount>"`.
     * Two queues saved in the same millisecond collided, and the duplicate id
     * crashed Compose's lazy list ("Key ... was already used"). Fix the ids on
     * load so an already-corrupted `preview_queues.json` heals itself.
     */
    private fun List<PreviewQueue>.withUniqueIds(): List<PreviewQueue> {
        val seen = HashSet<String>(size)
        var changed = false
        val fixed = map { queue ->
            if (seen.add(queue.id)) {
                queue
            } else {
                changed = true
                queue.copy(id = UUID.randomUUID().toString())
            }
        }
        return if (changed) fixed else this
    }

    /** Keeps the most recent snapshot's resume position current as playback
     *  moves through it, without creating a second history entry. */
    fun updateActiveQueuePosition(
        tracks: List<PlayableTrack>,
        index: Int,
        positionMs: Long = 0L,
        shuffleEnabled: Boolean = false,
        shuffleOrder: List<Int> = emptyList(),
    ) {
        if (tracks.size < 2) return
        val snapshotTracks = tracks.take(MAX_TRACKS_PER_QUEUE)
        applicationScope.launch(Dispatchers.IO) {
            mutex.withLock {
                val current = _previewQueues.value.toMutableList()
                val top = current.firstOrNull() ?: return@withLock
                val topFirstKey = top.tracks.firstOrNull()?.let { it.videoId ?: (it.title + it.artist) }
                val snapFirstKey = snapshotTracks.firstOrNull()?.let { it.videoId ?: (it.title + it.artist) }
                val sameQueue = topFirstKey != null &&
                    topFirstKey == snapFirstKey &&
                    (top.tracks.size == snapshotTracks.size || snapshotTracks.size > top.tracks.size)
                if (!sameQueue) return@withLock
                val updatedTracks = if (snapshotTracks.size > top.tracks.size) snapshotTracks else top.tracks
                val safeIndex = index.coerceIn(0, updatedTracks.lastIndex)
                val safePos = positionMs.coerceAtLeast(0L)
                val safeOrder = if (shuffleEnabled && shuffleOrder.size == updatedTracks.size) {
                    shuffleOrder
                } else if (shuffleEnabled && updatedTracks.size == top.tracks.size && top.shuffleOrder.size == updatedTracks.size) {
                    top.shuffleOrder
                } else {
                    emptyList()
                }
                if (updatedTracks.size == top.tracks.size &&
                    top.startIndex == safeIndex &&
                    kotlin.math.abs(top.positionMs - safePos) < 2_000L &&
                    top.shuffleEnabled == shuffleEnabled &&
                    top.shuffleOrder == safeOrder
                ) return@withLock
                current[0] = top.copy(
                    tracks = updatedTracks,
                    startIndex = safeIndex,
                    positionMs = safePos,
                    shuffleEnabled = shuffleEnabled,
                    shuffleOrder = safeOrder,
                )
                _previewQueues.value = current
                scheduleDiskFlush()
            }
        }
    }

    fun recordQueue(
        tracks: List<PlayableTrack>,
        sourceLabel: String = "Queue",
        startIndex: Int = 0,
        positionMs: Long = 0L,
        shuffleEnabled: Boolean = false,
        shuffleOrder: List<Int> = emptyList(),
    ) {
        if (tracks.isEmpty()) return
        val snapshotTracks = tracks.take(MAX_TRACKS_PER_QUEUE)
        val firstTrack = snapshotTracks.firstOrNull() ?: return
        val title = if (sourceLabel.isNotBlank() && sourceLabel != "Onyx" && sourceLabel != "Home") {
            sourceLabel
        } else {
            val activeTrack = snapshotTracks.getOrNull(startIndex.coerceIn(0, snapshotTracks.lastIndex)) ?: firstTrack
            if (snapshotTracks.size > 1) "${activeTrack.title} & more" else activeTrack.title
        }
        val artwork = snapshotTracks.getOrNull(startIndex.coerceIn(0, snapshotTracks.lastIndex))?.artworkUrl?.takeIf(String::isNotBlank)
            ?: snapshotTracks.firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) }
        val safeOrder = if (shuffleEnabled && shuffleOrder.size == snapshotTracks.size) shuffleOrder else emptyList()
        val newEntry = PreviewQueue(
            // A collision here crashed Compose: ids were "<millis>_<size>" and
            // two queues could start in the same millisecond with the same size.
            id = UUID.randomUUID().toString(),
            title = title,
            timestamp = System.currentTimeMillis(),
            tracks = snapshotTracks,
            artworkUrl = artwork,
            startIndex = startIndex.coerceIn(0, snapshotTracks.lastIndex.coerceAtLeast(0)),
            positionMs = positionMs.coerceAtLeast(0L),
            shuffleEnabled = shuffleEnabled,
            shuffleOrder = safeOrder,
        )

        applicationScope.launch(Dispatchers.IO) {
            mutex.withLock {
                val current = _previewQueues.value.toMutableList()
                val topFirstVideoId = current.firstOrNull()?.tracks?.firstOrNull()?.let { it.videoId ?: (it.title + it.artist) }
                val newFirstVideoId = firstTrack.videoId ?: (firstTrack.title + firstTrack.artist)
                if (topFirstVideoId == newFirstVideoId && current.firstOrNull()?.tracks?.size == snapshotTracks.size) {
                    current.removeAt(0)
                }
                current.add(0, newEntry)
                val trimmed = trimToPolicy(current)
                _previewQueues.value = trimmed
                scheduleDiskFlush()
            }
        }
    }

    companion object {
        private const val MAX_TRACKS_PER_QUEUE = 600
        private const val DISK_FLUSH_DEBOUNCE_MS = 500L
    }
}
