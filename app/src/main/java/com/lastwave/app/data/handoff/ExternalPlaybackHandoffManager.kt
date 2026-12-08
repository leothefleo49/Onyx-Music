package com.lastwave.app.data.handoff

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import com.lastwave.app.data.local.SessionPreferences
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.toPlayableTrack
import com.lastwave.app.data.queue.PreviewQueueRepository
import com.lastwave.app.data.repository.HomeRepository
import com.lastwave.app.data.scrobble.ScrobbleEventDao
import com.lastwave.app.data.scrobble.ScrobbleEventEntity
import com.lastwave.app.data.scrobble.ScrobbleMetadata
import com.lastwave.app.data.scrobble.ScrobbleRulesEngine
import com.lastwave.app.data.scrobble.canonicalScrobbleKey
import com.lastwave.app.data.spotify.SpotifyAuthRepository
import com.lastwave.app.data.spotify.SpotifyPreferences
import com.lastwave.app.data.spotify.mirror.SpotifySilentMirrorManager
import com.lastwave.app.data.ytmusic.YtMusicAuthManager
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.playback.PlayableTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

enum class ExternalHandoffOrigin {
    ON_DEVICE_SESSION,
    SPOTIFY_CONNECT,
    YOUTUBE_MUSIC_SYNC,
    LASTFM_SYNC,
}

@Immutable
data class ExternalHandoffTrack(
    val title: String,
    val artist: String,
    val album: String = "",
    val artworkUrl: String? = null,
    val durationMs: Long = 0L,
    val videoId: String? = null,
    val spotifyId: String? = null,
    val isrc: String? = null,
    val previewUrl: String? = null,
    val queueId: Long = -1L,
) {
    fun canonicalKey(): String = canonicalScrobbleKey(artist, title)

    fun toPlayableTrack(): PlayableTrack = PlayableTrack(
        title = title,
        artist = artist,
        album = album,
        artworkUrl = artworkUrl?.takeIf { it.isNotBlank() },
        videoId = videoId?.takeIf { it.isNotBlank() },
        durationMs = durationMs.coerceAtLeast(0L),
        isrc = isrc?.takeIf { it.isNotBlank() },
        spotifyId = spotifyId?.takeIf { it.isNotBlank() },
        previewUrl = previewUrl?.takeIf { it.isNotBlank() },
    )
}

@Immutable
data class ExternalHandoffSession(
    val id: String,
    val appName: String,
    val packageName: String?,
    val deviceName: String? = null,
    val contextTitle: String? = null,
    val origin: ExternalHandoffOrigin,
    val currentTrack: ExternalHandoffTrack,
    val previousTracks: List<ExternalHandoffTrack> = emptyList(),
    val upcomingTracks: List<ExternalHandoffTrack> = emptyList(),
    val positionMs: Long = 0L,
    val positionCapturedAtElapsedMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val isPlaying: Boolean = false,
    val updatedAtEpochMs: Long = 0L,
) {
    val totalQueueCount: Int get() = previousTracks.size + 1 + upcomingTracks.size

    fun livePositionMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        val base = positionMs.coerceAtLeast(0L)
        val extrapolated = if (isPlaying && positionCapturedAtElapsedMs > 0L && nowElapsedMs > positionCapturedAtElapsedMs) {
            val delta = (nowElapsedMs - positionCapturedAtElapsedMs).coerceAtMost(MAX_EXTRAPOLATION_MS)
            base + (delta * playbackSpeed.coerceIn(0.5f, 2.0f)).toLong()
        } else {
            base
        }
        return if (currentTrack.durationMs > 0L) {
            extrapolated.coerceIn(0L, (currentTrack.durationMs - 1_500L).coerceAtLeast(0L))
        } else {
            extrapolated.coerceAtLeast(0L)
        }
    }

    companion object {
        private const val MAX_EXTRAPOLATION_MS = 10L * 60L * 1000L
    }
}

data class AssembledHandoffQueue(
    val tracks: List<PlayableTrack>,
    val startIndex: Int,
    val priorCount: Int,
    val upcomingCount: Int,
)

sealed interface ContinueHandoffResult {
    data class Success(
        val appName: String,
        val trackTitle: String,
        val priorCount: Int,
        val upcomingCount: Int,
        val resumedPositionMs: Long,
    ) : ContinueHandoffResult

    data class Failure(val reason: String) : ContinueHandoffResult
}

/**
 * Pure queue-assembly helper: merges previously played songs (oldest -> newest), the current
 * song at [AssembledHandoffQueue.startIndex], and upcoming queue songs into a deduplicated,
 * native Onyx queue so pressing Previous/Back steps smoothly through prior tracks.
 */
internal fun assembleExternalHandoffQueue(
    previousTracks: List<ExternalHandoffTrack>,
    currentTrack: ExternalHandoffTrack,
    upcomingTracks: List<ExternalHandoffTrack>,
    maxPrior: Int = 25,
    maxUpcoming: Int = 50,
): AssembledHandoffQueue {
    val currentKey = currentTrack.canonicalKey()

    // Collapse consecutive duplicate plays while preserving chronological replay order.
    val dedupedPrior = ArrayList<ExternalHandoffTrack>(previousTracks.size)
    for (track in previousTracks) {
        if (track.title.isBlank()) continue
        val key = track.canonicalKey()
        val prevKey = dedupedPrior.lastOrNull()?.canonicalKey()
        if (key.isNotBlank() && key == prevKey) continue
        dedupedPrior += track
    }
    // Never duplicate the currently playing track immediately before itself.
    while (dedupedPrior.isNotEmpty() && currentKey.isNotBlank() && dedupedPrior.last().canonicalKey() == currentKey) {
        dedupedPrior.removeAt(dedupedPrior.lastIndex)
    }
    val boundedPrior = if (dedupedPrior.size > maxPrior) {
        dedupedPrior.takeLast(maxPrior)
    } else {
        dedupedPrior
    }

    // Deduplicate upcoming items and drop leading duplicate of the current track.
    val dedupedUpcoming = ArrayList<ExternalHandoffTrack>(upcomingTracks.size)
    for (track in upcomingTracks) {
        if (track.title.isBlank()) continue
        val key = track.canonicalKey()
        if (dedupedUpcoming.isEmpty() && currentKey.isNotBlank() && key == currentKey) continue
        val prevKey = dedupedUpcoming.lastOrNull()?.canonicalKey()
        if (key.isNotBlank() && key == prevKey) continue
        dedupedUpcoming += track
        if (dedupedUpcoming.size >= maxUpcoming) break
    }

    val assembled = ArrayList<PlayableTrack>(boundedPrior.size + 1 + dedupedUpcoming.size)
    boundedPrior.forEach { assembled += it.toPlayableTrack() }
    assembled += currentTrack.toPlayableTrack()
    dedupedUpcoming.forEach { assembled += it.toPlayableTrack() }

    return AssembledHandoffQueue(
        tracks = assembled,
        startIndex = boundedPrior.size,
        priorCount = boundedPrior.size,
        upcomingCount = dedupedUpcoming.size,
    )
}

/**
 * Splits an Android [android.media.session.MediaController.getQueue] list into
 * `(priorTracks, upcomingTracks)` relative to [activeQueueItemId] or [currentTrack].
 */
internal fun splitControllerQueue(
    queueItems: List<ExternalHandoffTrack>,
    activeQueueItemId: Long,
    currentTrack: ExternalHandoffTrack,
): Pair<List<ExternalHandoffTrack>, List<ExternalHandoffTrack>> {
    if (queueItems.isEmpty()) return emptyList<ExternalHandoffTrack>() to emptyList()
    val byId = if (activeQueueItemId >= 0L) {
        queueItems.indexOfFirst { it.queueId == activeQueueItemId }
    } else {
        -1
    }
    val currentKey = currentTrack.canonicalKey()
    val matchIdx = when {
        byId >= 0 -> byId
        currentKey.isNotBlank() -> queueItems.indexOfFirst { it.canonicalKey() == currentKey }
        else -> -1
    }
    return if (matchIdx >= 0) {
        queueItems.subList(0, matchIdx) to queueItems.subList(matchIdx + 1, queueItems.size)
    } else {
        emptyList<ExternalHandoffTrack>() to queueItems
    }
}

/**
 * Merges two chronological (oldest -> newest) lists of prior tracks, preserving richer metadata
 * (videoId / spotifyId / artworkUrl) while removing adjacent duplicates.
 */
internal fun mergePriorTrackLists(
    olderSource: List<ExternalHandoffTrack>,
    newerSource: List<ExternalHandoffTrack>,
    maxCount: Int = 25,
): List<ExternalHandoffTrack> {
    if (olderSource.isEmpty()) return newerSource.takeLast(maxCount)
    if (newerSource.isEmpty()) return olderSource.takeLast(maxCount)

    // Build a richness lookup so we can upgrade bare titles with videoId/spotifyId/art.
    val metadataByKey = HashMap<String, ExternalHandoffTrack>()
    fun registerMeta(t: ExternalHandoffTrack) {
        val key = t.canonicalKey()
        if (key.isBlank()) return
        val existing = metadataByKey[key]
        if (existing == null) {
            metadataByKey[key] = t
        } else {
            metadataByKey[key] = existing.copy(
                album = existing.album.ifBlank { t.album },
                artworkUrl = existing.artworkUrl?.takeIf { it.isNotBlank() } ?: t.artworkUrl,
                durationMs = if (existing.durationMs > 0L) existing.durationMs else t.durationMs,
                videoId = existing.videoId?.takeIf { it.isNotBlank() } ?: t.videoId,
                spotifyId = existing.spotifyId?.takeIf { it.isNotBlank() } ?: t.spotifyId,
                isrc = existing.isrc?.takeIf { it.isNotBlank() } ?: t.isrc,
                previewUrl = existing.previewUrl?.takeIf { it.isNotBlank() } ?: t.previewUrl,
            )
        }
    }
    olderSource.forEach(::registerMeta)
    newerSource.forEach(::registerMeta)

    val newerKeys = newerSource.mapNotNull { it.canonicalKey().takeIf(String::isNotBlank) }.toHashSet()
    val merged = ArrayList<ExternalHandoffTrack>(olderSource.size + newerSource.size)
    for (track in olderSource) {
        val key = track.canonicalKey()
        if (key.isNotBlank() && key in newerKeys) continue
        val enriched = metadataByKey[key] ?: track
        if (merged.lastOrNull()?.canonicalKey() != key) merged += enriched
    }
    for (track in newerSource) {
        val key = track.canonicalKey()
        val enriched = metadataByKey[key] ?: track
        if (key.isBlank() || merged.lastOrNull()?.canonicalKey() != key) merged += enriched
    }
    return if (merged.size > maxCount) merged.takeLast(maxCount) else merged
}

internal fun canonicalHandoffSessionId(packageName: String?): String = when (packageName) {
    in SPOTIFY_PACKAGES -> SESSION_ID_SPOTIFY
    in YTMUSIC_PACKAGES -> SESSION_ID_YTMUSIC
    null, "" -> SESSION_ID_LASTFM
    else -> "pkg:$packageName"
}

internal fun buildHandoffSourceLabel(session: ExternalHandoffSession): String {
    val ctx = session.contextTitle?.trim()?.takeIf { it.isNotBlank() && !it.equals(session.appName, ignoreCase = true) }
    val dev = session.deviceName?.trim()?.takeIf { it.isNotBlank() }
    return when {
        ctx != null -> "${session.appName} \u2022 $ctx"
        dev != null -> "${session.appName} \u2022 $dev"
        else -> "Continued from ${session.appName}"
    }
}

private val SPOTIFY_PACKAGES = setOf("com.spotify.music", "com.spotify.lite", "com.spotify.music.api")
private val YTMUSIC_PACKAGES = setOf(
    "com.google.android.apps.youtube.music",
    "com.google.android.apps.youtube.music.history",
    "app.rvx.android.apps.youtube.music",
    "app.revanced.android.apps.youtube.music",
)
private const val SESSION_ID_SPOTIFY = "spotify"
private const val SESSION_ID_YTMUSIC = "ytmusic"
private const val SESSION_ID_LASTFM = "lastfm"

/**
 * Unified cross-app playback continuation & queue handoff engine.
 *
 * Aggregates live and recent playback from:
 * 1. On-device external [android.media.session.MediaController] sessions (Spotify, YouTube Music,
 *    Apple Music, TIDAL, Amazon Music, SoundCloud, Plexamp, Poweramp, etc.), including live
 *    `controller.queue`, exact playback position, and rolling session track history.
 * 2. Synced Spotify accounts across any device (Desktop, Web, Tesla, TV, Phone) via
 *    `/v1/me/player`, `/v1/me/player/queue`, and `/v1/me/player/recently-played`.
 * 3. Synced YouTube Music accounts across any device via `FEmusic_history` + `/next` Up Next radio.
 * 4. Synced Last.fm accounts (fallback for Apple Music Mac, Sonos, etc.).
 *
 * Continuing any session pauses the external player, builds a full native Onyx queue with
 * `[previously played...] + [current song at exact timestamp] + [upcoming queue...]`, seeds
 * Onyx's play journal so Back/Previous immediately reaches previously played songs, and saves
 * the session in Queue History just like a native Onyx queue.
 */
@Singleton
class ExternalPlaybackHandoffManager @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val spotifyAuth: SpotifyAuthRepository,
    private val spotifyPreferences: SpotifyPreferences,
    private val spotifySilentMirrorManager: SpotifySilentMirrorManager,
    private val ytAuth: YtMusicAuthManager,
    private val innerTube: InnerTubeMusicApi,
    private val homeRepository: HomeRepository,
    private val sessionPreferences: SessionPreferences,
    private val scrobbleEventDao: ScrobbleEventDao,
    private val previewQueueRepository: PreviewQueueRepository,
    private val musicPlayer: dagger.Lazy<MusicPlayer>,
    private val applicationScope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val stateLock = Any()
    private val refreshMutex = Mutex()

    private val onDeviceSessions = LinkedHashMap<String, ExternalHandoffSession>()
    private val cloudSessions = LinkedHashMap<String, ExternalHandoffSession>()
    private val onDeviceRollingHistory = LinkedHashMap<String, ArrayDeque<ExternalHandoffTrack>>()
    private val roomBackfilledPackages = ConcurrentHashMap.newKeySet<String>()
    private val pauseHandlers = ConcurrentHashMap<String, () -> Unit>()

    @Volatile private var lastRefreshElapsedMs = 0L

    private val _sessions = MutableStateFlow<List<ExternalHandoffSession>>(emptyList())
    val sessions: StateFlow<List<ExternalHandoffSession>> = _sessions.asStateFlow()

    private val _continuingSessionId = MutableStateFlow<String?>(null)
    val continuingSessionId: StateFlow<String?> = _continuingSessionId.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    fun registerPauseHandler(packageName: String, pauseAction: () -> Unit) {
        pauseHandlers[packageName] = pauseAction
    }

    fun unregisterPauseHandler(packageName: String) {
        pauseHandlers.remove(packageName)
    }

    /**
     * Called by [com.lastwave.app.data.scrobble.OnyxNotificationScrobblerService] whenever an
     * external music app updates metadata, playback state, or its live MediaSession queue.
     */
    fun onExternalControllerUpdate(
        packageName: String,
        appName: String,
        title: String,
        artist: String,
        album: String,
        artworkUrl: String?,
        durationMs: Long,
        positionMs: Long,
        positionCapturedAtElapsedMs: Long,
        playbackSpeed: Float,
        isPlaying: Boolean,
        queueTitle: String?,
        controllerQueue: List<ExternalHandoffTrack>,
        activeQueueItemId: Long,
    ) {
        if (title.isBlank() || artist.isBlank()) return
        if (packageName in SPOTIFY_PACKAGES && spotifySilentMirrorManager.isMirroringActive.value) return

        val cleaned = ScrobbleRulesEngine.cleanMetadata(ScrobbleMetadata(title, artist, album))
        val currentTrack = ExternalHandoffTrack(
            title = cleaned.title.ifBlank { title.trim() },
            artist = cleaned.artist.ifBlank { artist.trim() },
            album = cleaned.album,
            artworkUrl = artworkUrl?.takeIf { it.isNotBlank() },
            durationMs = durationMs.coerceAtLeast(0L),
        )
        val sessionId = canonicalHandoffSessionId(packageName)
        val (priorFromQueue, upcomingFromQueue) = splitControllerQueue(
            queueItems = controllerQueue,
            activeQueueItemId = activeQueueItemId,
            currentTrack = currentTrack,
        )

        val needsRoomBackfill: Boolean
        synchronized(stateLock) {
            val historyDeque = onDeviceRollingHistory.getOrPut(sessionId) { ArrayDeque() }
            val previousSession = onDeviceSessions[sessionId]
            val prevTrack = previousSession?.currentTrack
            if (prevTrack != null && prevTrack.canonicalKey() != currentTrack.canonicalKey()) {
                if (historyDeque.lastOrNull()?.canonicalKey() != prevTrack.canonicalKey()) {
                    historyDeque.addLast(prevTrack)
                    while (historyDeque.size > MAX_PRIOR_HISTORY) historyDeque.removeFirst()
                }
            }

            val combinedPrior = mergePriorTrackLists(
                olderSource = historyDeque.toList(),
                newerSource = priorFromQueue,
                maxCount = MAX_PRIOR_HISTORY,
            )
            // Keep existing upcoming tracks if controller didn't resend a queue on a simple pause/play tick.
            val effectiveUpcoming = when {
                upcomingFromQueue.isNotEmpty() -> upcomingFromQueue
                previousSession != null && previousSession.currentTrack.canonicalKey() == currentTrack.canonicalKey() ->
                    previousSession.upcomingTracks
                else -> emptyList()
            }

            onDeviceSessions[sessionId] = ExternalHandoffSession(
                id = sessionId,
                appName = appName,
                packageName = packageName,
                deviceName = "This phone",
                contextTitle = queueTitle?.trim()?.takeIf { it.isNotBlank() } ?: previousSession?.contextTitle,
                origin = ExternalHandoffOrigin.ON_DEVICE_SESSION,
                currentTrack = currentTrack,
                previousTracks = combinedPrior,
                upcomingTracks = effectiveUpcoming,
                positionMs = positionMs.coerceAtLeast(0L),
                positionCapturedAtElapsedMs = positionCapturedAtElapsedMs,
                playbackSpeed = playbackSpeed.coerceIn(0.5f, 2.0f),
                isPlaying = isPlaying,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
            needsRoomBackfill = roomBackfilledPackages.add(sessionId)
        }
        publishMergedSessions()

        if (needsRoomBackfill) {
            applicationScope.launch(Dispatchers.IO) {
                backfillPriorHistoryFromRoom(sessionId, packageName)
            }
        }
    }

    /**
     * Marks an on-device session as paused rather than erasing it, so users who pause/close
     * Spotify or YouTube Music right before opening Onyx can still tap Continue.
     */
    fun onExternalSessionDestroyed(packageName: String) {
        pauseHandlers.remove(packageName)
        val sessionId = canonicalHandoffSessionId(packageName)
        synchronized(stateLock) {
            val existing = onDeviceSessions[sessionId] ?: return
            onDeviceSessions[sessionId] = existing.copy(
                isPlaying = false,
                positionMs = existing.livePositionMs(),
                positionCapturedAtElapsedMs = SystemClock.elapsedRealtime(),
                updatedAtEpochMs = System.currentTimeMillis(),
            )
        }
        publishMergedSessions()
    }

    /**
     * Pulls latest playback/queue/history from synced cloud accounts (Spotify, YouTube Music,
     * Last.fm) in parallel. Safe to call on Home resume or pull-to-refresh (throttled when
     * [force] is false).
     */
    fun refreshSyncedApps(force: Boolean = false) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!force && nowElapsed - lastRefreshElapsedMs < MIN_REFRESH_GAP_MS) {
            publishMergedSessions()
            return
        }
        applicationScope.launch(Dispatchers.IO) {
            refreshSyncedAppsSuspend(force)
        }
    }

    suspend fun refreshSyncedAppsSuspend(force: Boolean = false) = refreshMutex.withLock {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!force && nowElapsed - lastRefreshElapsedMs < MIN_REFRESH_GAP_MS) {
            publishMergedSessions()
            return@withLock
        }
        lastRefreshElapsedMs = nowElapsed
        _isRefreshing.value = true
        try {
            coroutineScope {
                val spotifyJob = async(Dispatchers.IO) { runCatching { fetchSpotifySession() }.getOrNull() }
                val ytmJob = async(Dispatchers.IO) { runCatching { fetchYouTubeMusicSession() }.getOrNull() }
                val lastFmJob = async(Dispatchers.IO) { runCatching { fetchLastFmSession() }.getOrNull() }

                val spotify = spotifyJob.await()
                val ytm = ytmJob.await()
                val lastFm = lastFmJob.await()

                val spotifyConnected = !spotifyPreferences.getSpdc().isNullOrBlank()
                val ytConnected = ytAuth.connection.value.isConnected
                synchronized(stateLock) {
                    if (spotify != null) {
                        cloudSessions[SESSION_ID_SPOTIFY] = spotify
                    } else if (!spotifyConnected) {
                        cloudSessions.remove(SESSION_ID_SPOTIFY)
                    } else {
                        val old = cloudSessions[SESSION_ID_SPOTIFY]
                        if (old != null && System.currentTimeMillis() - old.updatedAtEpochMs > MAX_SESSION_AGE_MS) {
                            cloudSessions.remove(SESSION_ID_SPOTIFY)
                        }
                    }

                    if (ytm != null) {
                        cloudSessions[SESSION_ID_YTMUSIC] = ytm
                    } else if (!ytConnected) {
                        cloudSessions.remove(SESSION_ID_YTMUSIC)
                    } else {
                        val old = cloudSessions[SESSION_ID_YTMUSIC]
                        if (old != null && System.currentTimeMillis() - old.updatedAtEpochMs > MAX_SESSION_AGE_MS) {
                            cloudSessions.remove(SESSION_ID_YTMUSIC)
                        }
                    }

                    if (lastFm != null) {
                        cloudSessions[SESSION_ID_LASTFM] = lastFm
                    } else {
                        cloudSessions.remove(SESSION_ID_LASTFM)
                    }
                }
            }
        } finally {
            _isRefreshing.value = false
            publishMergedSessions()
        }
    }

    /**
     * Continues playback from the given synced/external app session directly inside Onyx Music
     * as a full native Onyx queue — preserving previously played songs before the current track,
     * picking up at the exact live playback timestamp, and loading upcoming songs cleanly.
     */
    suspend fun continueInOnyx(sessionId: String): ContinueHandoffResult {
        if (_continuingSessionId.value != null) {
            return ContinueHandoffResult.Failure("Already switching playback…")
        }
        _continuingSessionId.value = sessionId
        try {
            var session = _sessions.value.firstOrNull { it.id == sessionId }
                ?: return ContinueHandoffResult.Failure("Session is no longer available")

            // Perform a quick live enrichment right before handoff so we capture the exact
            // current playback position, Spotify's live /me/player/queue, recent Room prior plays,
            // and YouTube Music's Up Next radio if upcoming tracks aren't populated yet.
            val enriched = withTimeoutOrNull(HANDOFF_ENRICH_TIMEOUT_MS) {
                enrichSessionForHandoff(session)
            }
            if (enriched != null) {
                session = enriched
            }

            // Pause external playback cleanly so two apps never play over each other.
            pauseExternalSource(session)

            val assembled = assembleExternalHandoffQueue(
                previousTracks = session.previousTracks,
                currentTrack = session.currentTrack,
                upcomingTracks = session.upcomingTracks,
            )
            if (assembled.tracks.isEmpty()) {
                return ContinueHandoffResult.Failure("No playable track found in ${session.appName}")
            }

            val resumePosMs = session.livePositionMs()
            val label = buildHandoffSourceLabel(session)

            withContext(Dispatchers.Main.immediate) {
                musicPlayer.get().playQueue(
                    tracks = assembled.tracks,
                    startIndex = assembled.startIndex,
                    sourceLabel = label,
                    startShuffled = false,
                    enableRadioContinuation = true,
                    startPositionMs = resumePosMs,
                    isQueueReplay = true,
                )
            }

            // Ensure single-track handoffs also appear in Queue History immediately; multi-track
            // queues are already recorded inside MusicPlayer.playQueueInternal.
            if (assembled.tracks.size == 1) {
                previewQueueRepository.recordQueue(
                    tracks = assembled.tracks,
                    sourceLabel = label,
                    startIndex = assembled.startIndex,
                    positionMs = resumePosMs,
                )
            }

            // Mark the external session as paused locally so the UI updates immediately.
            synchronized(stateLock) {
                onDeviceSessions[sessionId]?.let { existing ->
                    onDeviceSessions[sessionId] = existing.copy(
                        isPlaying = false,
                        positionMs = resumePosMs,
                        positionCapturedAtElapsedMs = SystemClock.elapsedRealtime(),
                    )
                }
                cloudSessions[sessionId]?.let { existing ->
                    cloudSessions[sessionId] = existing.copy(
                        isPlaying = false,
                        positionMs = resumePosMs,
                        positionCapturedAtElapsedMs = SystemClock.elapsedRealtime(),
                    )
                }
            }
            publishMergedSessions()

            return ContinueHandoffResult.Success(
                appName = session.appName,
                trackTitle = session.currentTrack.title,
                priorCount = assembled.priorCount,
                upcomingCount = assembled.upcomingCount,
                resumedPositionMs = resumePosMs,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed continuing external session $sessionId: ${e.message}", e)
            return ContinueHandoffResult.Failure(e.message ?: "Unable to continue playback")
        } finally {
            _continuingSessionId.value = null
        }
    }

    private suspend fun enrichSessionForHandoff(session: ExternalHandoffSession): ExternalHandoffSession =
        withContext(Dispatchers.IO) {
            var working = session

            // 1. Live Spotify enrichment (exact ms position + live queue + recently played).
            if (working.id == SESSION_ID_SPOTIFY && !spotifyPreferences.getSpdc().isNullOrBlank()) {
                val freshSpotify = runCatching { fetchSpotifySession() }.getOrNull()
                if (freshSpotify != null) {
                    working = mergeOnDeviceAndCloud(onDevice = onDeviceSessions[SESSION_ID_SPOTIFY], cloud = freshSpotify)
                        ?: freshSpotify
                }
            }

            // 2. Backfill Room history for this app's packages so prior songs are never missing.
            val roomPackages = packagesForSession(working)
            if (roomPackages.isNotEmpty()) {
                val roomPrior = loadRecentRoomTracks(roomPackages)
                if (roomPrior.isNotEmpty()) {
                    working = working.copy(
                        previousTracks = mergePriorTrackLists(
                            olderSource = roomPrior,
                            newerSource = working.previousTracks,
                            maxCount = MAX_PRIOR_HISTORY,
                        ),
                    )
                }
            }

            // 3. If upcoming queue is empty for YouTube Music (or we already have a videoId),
            // pull YouTube Music's real Up Next continuation queue so the queue looks full right away.
            if (working.upcomingTracks.isEmpty() && working.id == SESSION_ID_YTMUSIC) {
                val videoId = working.currentTrack.videoId?.takeIf { it.isNotBlank() }
                    ?: runCatching {
                        innerTube.findBestMatchOrNull(
                            title = working.currentTrack.title,
                            artist = working.currentTrack.artist,
                            expectedDurationMs = working.currentTrack.durationMs.takeIf { it > 0L },
                        )?.videoId
                    }.getOrNull()
                if (!videoId.isNullOrBlank()) {
                    val radio = runCatching { innerTube.fetchRadio(videoId) }.getOrNull()
                    val radioTracks = radio?.tracks.orEmpty()
                        .map { yt ->
                            ExternalHandoffTrack(
                                title = yt.title,
                                artist = yt.artist,
                                album = yt.album.orEmpty(),
                                artworkUrl = yt.artworkUrl,
                                durationMs = yt.durationSeconds?.toLong()?.times(1_000L) ?: 0L,
                                videoId = yt.videoId,
                            )
                        }
                        .filterNot { it.videoId == videoId }
                        .take(25)
                    working = working.copy(
                        currentTrack = working.currentTrack.copy(videoId = videoId),
                        upcomingTracks = radioTracks,
                    )
                }
            }

            working
        }

    private fun pauseExternalSource(session: ExternalHandoffSession) {
        val pkg = session.packageName
        if (!pkg.isNullOrBlank()) {
            runCatching { pauseHandlers[pkg]?.invoke() }
        }
        // Also pause Spotify Connect remotely if we're taking over from Desktop / Web / Tesla / TV.
        if (session.id == SESSION_ID_SPOTIFY && session.isPlaying) {
            applicationScope.launch(Dispatchers.IO) {
                runCatching { pauseSpotifyRemote() }
            }
        }
    }

    private suspend fun backfillPriorHistoryFromRoom(sessionId: String, packageName: String) {
        val pkgs = packagesForSessionId(sessionId, packageName)
        if (pkgs.isEmpty()) return
        val roomPrior = loadRecentRoomTracks(pkgs)
        if (roomPrior.isEmpty()) return
        synchronized(stateLock) {
            val existing = onDeviceSessions[sessionId] ?: return
            val merged = mergePriorTrackLists(
                olderSource = roomPrior,
                newerSource = existing.previousTracks,
                maxCount = MAX_PRIOR_HISTORY,
            )
            onDeviceSessions[sessionId] = existing.copy(previousTracks = merged)
        }
        publishMergedSessions()
    }

    private suspend fun loadRecentRoomTracks(packages: List<String>): List<ExternalHandoffTrack> {
        val sinceMs = System.currentTimeMillis() - ROOM_PRIOR_WINDOW_MS
        val rows = runCatching {
            scrobbleEventDao.getRecentByPackages(packages = packages, sinceMs = sinceMs, limit = 30)
        }.getOrDefault(emptyList())
        if (rows.isEmpty()) return emptyList()
        // Rows are DESC; keep only the contiguous recent session (gap <= 90 minutes) and reverse to oldest -> newest.
        val sessionRows = ArrayList<ScrobbleEventEntity>(rows.size)
        var lastTimestamp = rows.first().scrobbledAtMs
        for (row in rows) {
            if (sessionRows.isNotEmpty() && lastTimestamp - row.scrobbledAtMs > SESSION_BREAK_GAP_MS) break
            sessionRows += row
            lastTimestamp = row.scrobbledAtMs
        }
        return sessionRows.asReversed().map { row ->
            ExternalHandoffTrack(
                title = row.title,
                artist = row.artist,
                album = row.album,
                artworkUrl = row.artworkUrl,
                durationMs = row.durationMs,
            )
        }
    }

    private fun packagesForSession(session: ExternalHandoffSession): List<String> =
        packagesForSessionId(session.id, session.packageName)

    private fun packagesForSessionId(sessionId: String, packageName: String?): List<String> = when (sessionId) {
        SESSION_ID_SPOTIFY -> SPOTIFY_PACKAGES.toList()
        SESSION_ID_YTMUSIC -> YTMUSIC_PACKAGES.toList()
        else -> listOfNotNull(packageName?.takeIf { it.isNotBlank() })
    }

    // -------------------------------------------------------------------------
    // Cloud Sync Fetchers: Spotify Connect, YouTube Music, Last.fm
    // -------------------------------------------------------------------------

    private val spotifyRateLimitedUntilMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val spotifyRateLimitStrikes = java.util.concurrent.atomic.AtomicInteger(0)

    private suspend fun fetchSpotifySession(): ExternalHandoffSession? {
        if (spotifySilentMirrorManager.isMirroringActive.value) return null
        if (spotifyPreferences.getSpdc().isNullOrBlank()) return null
        if (System.currentTimeMillis() < spotifyRateLimitedUntilMs.get()) return null
        var token = spotifyAuth.getPersonalToken() ?: return null

        suspend fun getJsonWithRetry(url: String): Pair<Int, JsonObject?> {
            if (System.currentTimeMillis() < spotifyRateLimitedUntilMs.get()) return 429 to null
            fun execute(bearer: String): Pair<Int, JsonObject?> {
                val req = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $bearer")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                okHttpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 429) {
                        val retryAfterSec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        val strikes = spotifyRateLimitStrikes.incrementAndGet().coerceAtMost(4)
                        val backoffMs = maxOf(
                            (retryAfterSec ?: 0L) * 1_000L,
                            90_000L * (1L shl (strikes - 1)),
                        ).coerceAtMost(10 * 60_000L)
                        spotifyRateLimitedUntilMs.set(System.currentTimeMillis() + backoffMs)
                        return 429 to null
                    }
                    if (resp.code == 204) {
                        spotifyRateLimitStrikes.set(0)
                        return 204 to null
                    }
                    if (!resp.isSuccessful) return resp.code to null
                    spotifyRateLimitStrikes.set(0)
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return resp.code to null
                    val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                    return resp.code to obj
                }
            }
            val first = execute(token)
            if (first.first == 401) {
                spotifyAuth.invalidatePersonalToken()
                val refreshed = spotifyAuth.getPersonalToken() ?: return first
                token = refreshed
                return execute(refreshed)
            }
            return first
        }

        return coroutineScope {
            // Check /player first: if Spotify returns 429, skip /queue and /recently-played
            // instead of firing 3 simultaneous 429s on every Home/Feed resume.
            val playerResult = runCatching { getJsonWithRetry(SPOTIFY_PLAYER_URL) }.getOrNull()
            if (playerResult?.first == 429 || System.currentTimeMillis() < spotifyRateLimitedUntilMs.get()) {
                return@coroutineScope null
            }
            val queueDef = async { runCatching { getJsonWithRetry(SPOTIFY_QUEUE_URL) }.getOrNull() }
            val recentDef = async { runCatching { getJsonWithRetry(SPOTIFY_RECENT_URL) }.getOrNull() }

            val playerResp = playerResult?.second
            val queueResp = queueDef.await()?.second
            val recentResp = recentDef.await()?.second

            val nowElapsed = SystemClock.elapsedRealtime()
            val nowEpoch = System.currentTimeMillis()

            val recentTracks = parseSpotifyRecentTracks(recentResp, nowEpoch)
            val upcomingTracks = parseSpotifyQueueTracks(queueResp)

            val activeItem = playerResp?.get("item") as? JsonObject
                ?: queueResp?.get("currently_playing") as? JsonObject
            val activeTrack = activeItem?.let(::parseSpotifyTrackObject)

            if (activeTrack != null) {
                val isPlaying = playerResp?.get("is_playing")?.jsonPrimitive?.booleanOrNull == true
                val progressMs = playerResp?.get("progress_ms")?.jsonPrimitive?.longOrNull ?: 0L
                val deviceName = (playerResp?.get("device") as? JsonObject)
                    ?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val contextType = (playerResp?.get("context") as? JsonObject)
                    ?.get("type")?.jsonPrimitive?.contentOrNull
                val contextLabel = when (contextType) {
                    "playlist" -> "Playlist"
                    "album" -> activeTrack.album.takeIf { it.isNotBlank() } ?: "Album"
                    "artist" -> activeTrack.artist
                    else -> null
                }
                ExternalHandoffSession(
                    id = SESSION_ID_SPOTIFY,
                    appName = "Spotify",
                    packageName = "com.spotify.music",
                    deviceName = deviceName,
                    contextTitle = contextLabel,
                    origin = ExternalHandoffOrigin.SPOTIFY_CONNECT,
                    currentTrack = activeTrack,
                    previousTracks = recentTracks,
                    upcomingTracks = upcomingTracks,
                    positionMs = progressMs.coerceAtLeast(0L),
                    positionCapturedAtElapsedMs = nowElapsed,
                    playbackSpeed = 1f,
                    isPlaying = isPlaying,
                    updatedAtEpochMs = nowEpoch,
                )
            } else if (recentTracks.isNotEmpty()) {
                // Spotify isn't actively open right now, but user recently listened on Spotify:
                // pick up right from the latest track with all earlier session songs behind it!
                val latest = recentTracks.last()
                val prior = recentTracks.dropLast(1)
                ExternalHandoffSession(
                    id = SESSION_ID_SPOTIFY,
                    appName = "Spotify",
                    packageName = "com.spotify.music",
                    deviceName = "Recent session",
                    origin = ExternalHandoffOrigin.SPOTIFY_CONNECT,
                    currentTrack = latest,
                    previousTracks = prior,
                    upcomingTracks = upcomingTracks,
                    positionMs = 0L,
                    positionCapturedAtElapsedMs = nowElapsed,
                    playbackSpeed = 1f,
                    isPlaying = false,
                    updatedAtEpochMs = nowEpoch,
                )
            } else {
                null
            }
        }
    }

    private suspend fun pauseSpotifyRemote() {
        val token = spotifyAuth.getPersonalToken() ?: return
        val req = Request.Builder()
            .url("$SPOTIFY_PLAYER_URL/pause")
            .header("Authorization", "Bearer $token")
            .put("".toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { okHttpClient.newCall(req).execute().close() }
    }

    private fun parseSpotifyTrackObject(obj: JsonObject): ExternalHandoffTrack? {
        val title = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (title.isBlank()) return null
        val artistsArr = obj["artists"] as? JsonArray
        val artist = artistsArr
            ?.mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.trim() }
            ?.filter { it.isNotBlank() }
            ?.joinToString(", ")
            .orEmpty()
        if (artist.isBlank()) return null
        val albumObj = obj["album"] as? JsonObject
        val album = albumObj?.get("name")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val images = albumObj?.get("images") as? JsonArray
        val artworkUrl = images
            ?.firstOrNull()
            ?.let { (it as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull }
        val durationMs = obj["duration_ms"]?.jsonPrimitive?.longOrNull ?: 0L
        val spotifyId = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val previewUrl = obj["preview_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val isrc = (obj["external_ids"] as? JsonObject)?.get("isrc")?.jsonPrimitive?.contentOrNull
        return ExternalHandoffTrack(
            title = title,
            artist = artist,
            album = album,
            artworkUrl = artworkUrl,
            durationMs = durationMs.coerceAtLeast(0L),
            spotifyId = spotifyId,
            isrc = isrc,
            previewUrl = previewUrl,
        )
    }

    private fun parseSpotifyQueueTracks(queueResp: JsonObject?): List<ExternalHandoffTrack> {
        val arr = queueResp?.get("queue") as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el -> (el as? JsonObject)?.let(::parseSpotifyTrackObject) }
            .take(MAX_UPCOMING_TRACKS)
    }

    private fun parseSpotifyRecentTracks(recentResp: JsonObject?, nowEpochMs: Long): List<ExternalHandoffTrack> {
        val items = recentResp?.get("items") as? JsonArray ?: return emptyList()
        // Spotify returns newest -> oldest; collect coherent recent listening session (within 12h,
        // and consecutive gap <= 90m) then reverse to oldest -> newest.
        val collected = ArrayList<ExternalHandoffTrack>(items.size)
        var prevPlayedAtMs: Long? = null
        for (el in items) {
            val row = el as? JsonObject ?: continue
            val trackObj = row["track"] as? JsonObject ?: continue
            val track = parseSpotifyTrackObject(trackObj) ?: continue
            val playedAtStr = row["played_at"]?.jsonPrimitive?.contentOrNull
            val playedAtMs = playedAtStr?.let(::parseIso8601Millis)
            if (playedAtMs != null) {
                if (collected.isEmpty() && nowEpochMs - playedAtMs > MAX_SESSION_AGE_MS) {
                    return emptyList()
                }
                if (prevPlayedAtMs != null && prevPlayedAtMs - playedAtMs > SESSION_BREAK_GAP_MS) {
                    break
                }
                prevPlayedAtMs = playedAtMs
            }
            collected += track
            if (collected.size >= MAX_PRIOR_HISTORY) break
        }
        return collected.asReversed()
    }

    private suspend fun fetchYouTubeMusicSession(): ExternalHandoffSession? {
        if (!ytAuth.connection.value.isConnected) return null
        val entries = innerTube.fetchFullListeningHistory(maxPages = 1)
        if (entries.isEmpty()) return null

        // Focus on the freshest shelf (e.g. "Today" / top bucket) so we don't pull weeks-old songs.
        val firstBucket = entries.first().bucketLabel
        val freshEntries = entries.takeWhile { it.bucketLabel == firstBucket }.take(18)
        if (freshEntries.isEmpty()) return null

        val current = freshEntries.first().track.let { yt ->
            ExternalHandoffTrack(
                title = yt.title,
                artist = yt.artist,
                album = yt.album.orEmpty(),
                artworkUrl = yt.artworkUrl,
                durationMs = yt.durationSeconds?.toLong()?.times(1_000L) ?: 0L,
                videoId = yt.videoId,
            )
        }
        // Remaining entries in that shelf are newest -> oldest, so reverse to oldest -> newest.
        val prior = freshEntries.drop(1).asReversed().map { entry ->
            val yt = entry.track
            ExternalHandoffTrack(
                title = yt.title,
                artist = yt.artist,
                album = yt.album.orEmpty(),
                artworkUrl = yt.artworkUrl,
                durationMs = yt.durationSeconds?.toLong()?.times(1_000L) ?: 0L,
                videoId = yt.videoId,
            )
        }

        return ExternalHandoffSession(
            id = SESSION_ID_YTMUSIC,
            appName = "YouTube Music",
            packageName = "com.google.android.apps.youtube.music",
            deviceName = firstBucket.takeIf { it.isNotBlank() } ?: "Synced history",
            origin = ExternalHandoffOrigin.YOUTUBE_MUSIC_SYNC,
            currentTrack = current,
            previousTracks = prior,
            upcomingTracks = emptyList(),
            positionMs = 0L,
            positionCapturedAtElapsedMs = SystemClock.elapsedRealtime(),
            playbackSpeed = 1f,
            isPlaying = false,
            updatedAtEpochMs = System.currentTimeMillis() - 60_000L, // slightly behind live on-device sessions
        )
    }

    private suspend fun fetchLastFmSession(): ExternalHandoffSession? {
        val session = runCatching { sessionPreferences.session.first() }.getOrNull()
        if (session == null || !session.isAuthenticated || !session.hasApiKey) return null
        val page = homeRepository.fetchRecentTracks(limit = 16, page = 1).getOrNull() ?: return null
        val nowPlaying = page.nowPlaying
        val nowSec = System.currentTimeMillis() / 1000L

        val activeRecent = when {
            nowPlaying != null -> nowPlaying
            else -> {
                val latest = page.tracks.firstOrNull() ?: return null
                val ts = latest.date?.uts?.toLongOrNull() ?: return null
                if (nowSec - ts > LASTFM_ACTIVE_WINDOW_SEC) return null
                latest
            }
        }

        val currentTrack = ExternalHandoffTrack(
            title = activeRecent.name,
            artist = activeRecent.artist.displayName,
            album = activeRecent.album.displayName,
            artworkUrl = activeRecent.artworkUrl,
        )
        val priorSource = if (nowPlaying != null) page.tracks else page.tracks.drop(1)
        val prior = priorSource.take(15).asReversed().map { item ->
            ExternalHandoffTrack(
                title = item.name,
                artist = item.artist.displayName,
                album = item.album.displayName,
                artworkUrl = item.artworkUrl,
            )
        }

        return ExternalHandoffSession(
            id = SESSION_ID_LASTFM,
            appName = "Last.fm",
            packageName = null,
            deviceName = if (nowPlaying != null) "Scrobbling now" else "Recent session",
            origin = ExternalHandoffOrigin.LASTFM_SYNC,
            currentTrack = currentTrack,
            previousTracks = prior,
            upcomingTracks = emptyList(),
            positionMs = 0L,
            positionCapturedAtElapsedMs = SystemClock.elapsedRealtime(),
            playbackSpeed = 1f,
            isPlaying = nowPlaying != null,
            updatedAtEpochMs = System.currentTimeMillis() - 90_000L,
        )
    }

    // -------------------------------------------------------------------------
    // Merging & Publishing
    // -------------------------------------------------------------------------

    private fun mergeOnDeviceAndCloud(
        onDevice: ExternalHandoffSession?,
        cloud: ExternalHandoffSession?,
    ): ExternalHandoffSession? {
        if (onDevice == null) return cloud
        if (cloud == null) return onDevice

        val sameCurrent = onDevice.currentTrack.canonicalKey().isNotBlank() &&
            onDevice.currentTrack.canonicalKey() == cloud.currentTrack.canonicalKey()

        // Prefer whichever session is actively playing or more recently updated as primary,
        // while combining metadata (videoId / spotifyId / artwork / queue / prior history).
        val cloudWins = (cloud.isPlaying && !onDevice.isPlaying) ||
            (cloud.origin == ExternalHandoffOrigin.SPOTIFY_CONNECT &&
                !onDevice.isPlaying &&
                cloud.updatedAtEpochMs > onDevice.updatedAtEpochMs)

        return if (sameCurrent) {
            val base = if (cloudWins) cloud else onDevice
            val mergedCurrent = base.currentTrack.copy(
                album = base.currentTrack.album.ifBlank { cloud.currentTrack.album.ifBlank { onDevice.currentTrack.album } },
                artworkUrl = base.currentTrack.artworkUrl?.takeIf { it.isNotBlank() }
                    ?: cloud.currentTrack.artworkUrl?.takeIf { it.isNotBlank() }
                    ?: onDevice.currentTrack.artworkUrl,
                durationMs = if (base.currentTrack.durationMs > 0L) base.currentTrack.durationMs
                else maxOf(cloud.currentTrack.durationMs, onDevice.currentTrack.durationMs),
                videoId = onDevice.currentTrack.videoId?.takeIf { it.isNotBlank() } ?: cloud.currentTrack.videoId,
                spotifyId = cloud.currentTrack.spotifyId?.takeIf { it.isNotBlank() } ?: onDevice.currentTrack.spotifyId,
                isrc = cloud.currentTrack.isrc?.takeIf { it.isNotBlank() } ?: onDevice.currentTrack.isrc,
                previewUrl = cloud.currentTrack.previewUrl?.takeIf { it.isNotBlank() } ?: onDevice.currentTrack.previewUrl,
            )
            base.copy(
                currentTrack = mergedCurrent,
                deviceName = cloud.deviceName?.takeIf { it.isNotBlank() } ?: onDevice.deviceName,
                contextTitle = onDevice.contextTitle ?: cloud.contextTitle,
                previousTracks = mergePriorTrackLists(
                    olderSource = cloud.previousTracks,
                    newerSource = onDevice.previousTracks,
                    maxCount = MAX_PRIOR_HISTORY,
                ),
                upcomingTracks = when {
                    cloud.upcomingTracks.isNotEmpty() -> cloud.upcomingTracks
                    else -> onDevice.upcomingTracks
                },
            )
        } else if (cloudWins) {
            cloud.copy(
                previousTracks = mergePriorTrackLists(
                    olderSource = onDevice.previousTracks,
                    newerSource = cloud.previousTracks,
                    maxCount = MAX_PRIOR_HISTORY,
                ),
            )
        } else {
            onDevice
        }
    }

    private fun publishMergedSessions() {
        val nowEpoch = System.currentTimeMillis()
        val ownState = runCatching { musicPlayer.get().state.value }.getOrNull()
        val ownCurrentKey = ownState?.current?.let { canonicalScrobbleKey(it.artist, it.title) }.orEmpty()
        val ownIsPlaying = ownState?.isPlaying == true

        val merged = synchronized(stateLock) {
            val allIds = LinkedHashSet<String>()
            allIds.addAll(onDeviceSessions.keys)
            allIds.addAll(cloudSessions.keys)

            val list = ArrayList<ExternalHandoffSession>(allIds.size)
            for (id in allIds) {
                val item = mergeOnDeviceAndCloud(onDeviceSessions[id], cloudSessions[id]) ?: continue
                if (nowEpoch - item.updatedAtEpochMs > MAX_SESSION_AGE_MS) continue
                list += item
            }
            list
        }

        // Hide Last.fm fallback if another primary synced app (Spotify / YT Music / on-device)
        // is already reporting the exact same track, and hide any external echo of Onyx's own
        // actively playing track.
        val primaryTrackKeys = merged
            .filter { it.id != SESSION_ID_LASTFM }
            .mapTo(HashSet()) { it.currentTrack.canonicalKey() }

        val filtered = merged.filter { session ->
            val key = session.currentTrack.canonicalKey()
            if (key.isBlank()) return@filter false
            if (ownIsPlaying && ownCurrentKey.isNotBlank() && key == ownCurrentKey) return@filter false
            if (session.id == SESSION_ID_LASTFM && key in primaryTrackKeys) return@filter false
            true
        }.sortedWith(
            compareByDescending<ExternalHandoffSession> { it.isPlaying }
                .thenByDescending { it.origin == ExternalHandoffOrigin.ON_DEVICE_SESSION || it.origin == ExternalHandoffOrigin.SPOTIFY_CONNECT }
                .thenByDescending { it.updatedAtEpochMs },
        )

        _sessions.value = filtered
    }

    private fun parseIso8601Millis(raw: String): Long? = runCatching {
        java.time.Instant.parse(raw).toEpochMilli()
    }.getOrNull()

    companion object {
        private const val TAG = "ExternalHandoff"
        private const val SPOTIFY_PLAYER_URL = "https://api.spotify.com/v1/me/player"
        private const val SPOTIFY_QUEUE_URL = "https://api.spotify.com/v1/me/player/queue"
        private const val SPOTIFY_RECENT_URL = "https://api.spotify.com/v1/me/player/recently-played?limit=20"
        private const val MIN_REFRESH_GAP_MS = 12_000L
        private const val HANDOFF_ENRICH_TIMEOUT_MS = 2_800L
        private const val MAX_PRIOR_HISTORY = 25
        private const val MAX_UPCOMING_TRACKS = 50
        private const val ROOM_PRIOR_WINDOW_MS = 6L * 60L * 60L * 1000L
        private const val SESSION_BREAK_GAP_MS = 90L * 60L * 1000L
        private const val MAX_SESSION_AGE_MS = 12L * 60L * 60L * 1000L
        private const val LASTFM_ACTIVE_WINDOW_SEC = 2L * 60L * 60L
    }
}
