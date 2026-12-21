package com.lastwave.app.data.playlist

import com.lastwave.app.data.generate.LocalAudioFormats
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import com.lastwave.app.data.localmusic.LocalOfflineRepository
import com.lastwave.app.data.scrobble.ScrobbleSyncEngine
import com.lastwave.app.data.spotify.SpotifyLikedSongsSync
import com.lastwave.app.data.ytmusic.YtMusicAuthManager
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.playback.isLocalTrack
import com.lastwave.app.playback.toGeneratedTrack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Coordinates local heart state, YouTube Music Liked Songs, Spotify Liked Songs,
 * and Last.fm Loved Tracks with **instant 0 ms optimistic UI** and per-track
 * coalesced background persistence (rapid taps never queue behind sync locks).
 *
 * - Device-local files (no YouTube id) persist into [LocalOfflineRepository],
 *   isolated from online Liked Songs, Spotify, Last.fm, and YouTube sync.
 * - Online/streaming tracks flip instantaneously in an in-memory optimistic overlay
 *   on the same frame the user taps, then coalesce and persist to Room + YouTube
 *   Music + Spotify + Last.fm asynchronously on [Dispatchers.IO].
 */
@Singleton
class TrackLikeController @Inject constructor(
    private val likedSongsManager: LikedSongsManager,
    private val localOfflineRepository: LocalOfflineRepository,
    private val ytAuth: YtMusicAuthManager,
    private val spotifyLikedSongsSync: SpotifyLikedSongsSync,
    private val scrobbleSyncEngine: ScrobbleSyncEngine,
    private val applicationScope: CoroutineScope,
) {
    private data class OptimisticOverlay(
        val addedMarkers: Set<String> = emptySet(),
        val removedMarkers: Set<String> = emptySet(),
        val revision: Long = 0L,
    )

    private data class PendingEntry(
        val markers: Set<String>,
        val liked: Boolean,
        val generation: Long,
    )

    private val overlayLock = Any()
    private val generationCounter = AtomicLong(0L)
    private val pendingByTrackKey = HashMap<String, PendingEntry>()
    private val persistJobs = ConcurrentHashMap<String, Job>()
    private val _optimisticOverlay = MutableStateFlow(OptimisticOverlay())

    val youTubeConnection = ytAuth.connection

    val likedTrackKeys: StateFlow<Set<String>> = combine(
        likedSongsManager.likedTrackKeys,
        spotifyLikedSongsSync.likedTrackMarkers,
        localOfflineRepository.likedUrls,
        scrobbleSyncEngine.lovedTrackMarkers,
        _optimisticOverlay,
    ) { onlineKeys, spotifyKeys, offlineUrls, lastFmKeys, overlay ->
        val merged = HashSet<String>(
            onlineKeys.size + spotifyKeys.size + offlineUrls.size + lastFmKeys.size + overlay.addedMarkers.size + 8,
        )
        merged.addAll(onlineKeys)
        merged.addAll(spotifyKeys)
        merged.addAll(lastFmKeys)
        for (u in offlineUrls) merged.add("local:$u")
        if (overlay.removedMarkers.isNotEmpty()) merged.removeAll(overlay.removedMarkers)
        if (overlay.addedMarkers.isNotEmpty()) merged.addAll(overlay.addedMarkers)
        merged
    }.stateIn(
        scope = applicationScope,
        started = SharingStarted.Eagerly,
        initialValue = likedSongsManager.likedTrackKeys.value +
            spotifyLikedSongsSync.likedTrackMarkers.value +
            scrobbleSyncEngine.lovedTrackMarkers.value +
            localOfflineRepository.likedUrls.value.map { "local:$it" },
    )

    fun isLiked(track: PlayableTrack, likedKeys: Set<String> = likedTrackKeys.value): Boolean {
        val localNorm = deviceLocalUrl(track)
        if (localNorm != null) {
            val localMarker = "local:$localNorm"
            val overlay = _optimisticOverlay.value
            if (localMarker in overlay.addedMarkers) return true
            if (localMarker in overlay.removedMarkers) return false
            return localOfflineRepository.isLiked(localNorm) || localMarker in likedKeys
        }
        val gen = track.toGeneratedTrack()
        val markers = gen.likedMarkers()
        val overlay = _optimisticOverlay.value
        val spMarker = track.spotifyId?.trim()?.takeIf { it.isNotBlank() }?.let { "sp:$it" }
        val isrcMarker = track.isrc?.trim()?.uppercase()?.takeIf { it.length >= 10 }?.let { "isrc:$it" }

        // Optimistic overlay ALWAYS wins immediately for in-flight taps so the UI never lags.
        if ((spMarker != null && spMarker in overlay.addedMarkers) ||
            (isrcMarker != null && isrcMarker in overlay.addedMarkers) ||
            markers.any { it in overlay.addedMarkers }
        ) return true
        if ((spMarker != null && spMarker in overlay.removedMarkers) ||
            (isrcMarker != null && isrcMarker in overlay.removedMarkers) ||
            markers.any { it in overlay.removedMarkers }
        ) return false

        if (spMarker != null && spMarker in likedKeys) return true
        if (isrcMarker != null && isrcMarker in likedKeys) return true
        return markers.any { it in likedKeys }
    }

    /** Flips the heart instantly (0 ms UI) and coalesces persistence across Onyx, YTM, Spotify & Last.fm. */
    suspend fun toggle(track: PlayableTrack): Boolean {
        val currentlyLiked = isLiked(track)
        return setLiked(track, !currentlyLiked)
    }

    /** Idempotent local like for artwork double-tap: it never unlikes. */
    suspend fun like(track: PlayableTrack): Boolean = setLiked(track, true)

    /**
     * One-click bulk like (playlist "Like all songs"). Adds every track that is
     * not already liked to Liked Songs in one write, queues YouTube Music like
     * intents in one journal write, and mirrors to Spotify / Last.fm like a
     * single heart tap. Returns how many tracks were newly liked.
     */
    suspend fun likeAll(tracks: List<PlayableTrack>): Int {
        if (tracks.isEmpty()) return 0
        var added = 0
        val online = ArrayList<com.lastwave.app.data.generate.GeneratedTrack>(tracks.size)
        for (track in tracks) {
            val localUrl = deviceLocalUrl(track)
            if (localUrl != null) {
                val wasLiked = runCatching { localOfflineRepository.isLiked(localUrl) }.getOrDefault(false)
                val ok = runCatching { localOfflineRepository.setLiked(localUrl, true) }.isSuccess
                if (ok && !wasLiked) added++
                continue
            }
            if (!isLiked(track)) online += track.toGeneratedTrack()
        }
        if (online.isNotEmpty()) {
            val newlyLiked = likedSongsManager.likeAll(online)
            added += newlyLiked.size
            if (newlyLiked.isNotEmpty()) {
                val newlyMarkers = newlyLiked.flatMapTo(HashSet()) { it.likedMarkers() }
                val played = tracks.filter { track ->
                    val gen = track.toGeneratedTrack()
                    val markers = gen.likedMarkers()
                    markers.any { it in newlyMarkers }
                }
                for (track in played) {
                    runCatching { spotifyLikedSongsSync.onLocalLikeChanged(track, true) }
                    runCatching {
                        scrobbleSyncEngine.setTrackLoved(
                            artist = track.artist,
                            title = track.title,
                            loved = true,
                        )
                    }
                }
            }
        }
        return added
    }

    /** Idempotent media rating / explicit like command with instant optimistic UI. */
    suspend fun setLiked(track: PlayableTrack, liked: Boolean): Boolean {
        val localUrl = deviceLocalUrl(track)
        if (localUrl != null) {
            val marker = "local:$localUrl"
            val gen = recordOptimistic(marker, setOf(marker), liked)
            dispatchCoalesced(marker, gen) {
                localOfflineRepository.setLiked(localUrl, liked)
            }
            return liked
        }

        val generated = track.toGeneratedTrack()
        val allMarkers = buildSet {
            addAll(generated.likedMarkers())
            track.spotifyId?.trim()?.takeIf { it.isNotBlank() }?.let { add("sp:$it") }
            track.isrc?.trim()?.uppercase()?.takeIf { it.length >= 10 }?.let { add("isrc:$it") }
        }
        val trackBucketKey = track.videoId?.takeIf { it.isNotBlank() }?.let { "vid:$it" }
            ?: track.spotifyId?.takeIf { it.isNotBlank() }?.let { "sp:$it" }
            ?: generated.key.ifBlank { "${track.title.lowercase()}|${track.artist.lowercase()}" }

        val gen = recordOptimistic(trackBucketKey, allMarkers, liked)
        dispatchCoalesced(trackBucketKey, gen) {
            // Persist locally to Room + queue YouTube Music outbox, and push Spotify + Last.fm in parallel.
            val result = likedSongsManager.setLiked(generated, liked)
            spotifyLikedSongsSync.onLocalLikeChanged(track, result)
            runCatching {
                scrobbleSyncEngine.setTrackLoved(
                    artist = track.artist,
                    title = track.title,
                    loved = result,
                )
            }
        }
        return liked
    }

    private fun recordOptimistic(bucketKey: String, markers: Set<String>, liked: Boolean): Long {
        val gen = generationCounter.incrementAndGet()
        synchronized(overlayLock) {
            pendingByTrackKey[bucketKey] = PendingEntry(markers = markers, liked = liked, generation = gen)
            publishOverlayLocked(gen)
        }
        return gen
    }

    private fun clearOptimisticIfCurrent(bucketKey: String, expectedGen: Long) {
        synchronized(overlayLock) {
            val current = pendingByTrackKey[bucketKey]
            if (current != null && current.generation == expectedGen) {
                pendingByTrackKey.remove(bucketKey)
                publishOverlayLocked(generationCounter.incrementAndGet())
            }
        }
    }

    private fun publishOverlayLocked(revision: Long) {
        val added = HashSet<String>()
        val removed = HashSet<String>()
        // Apply entries in chronological generation order so newer taps supersede older ones.
        val ordered = pendingByTrackKey.values.sortedBy { it.generation }
        for (entry in ordered) {
            if (entry.liked) {
                removed.removeAll(entry.markers)
                added.addAll(entry.markers)
            } else {
                added.removeAll(entry.markers)
                removed.addAll(entry.markers)
            }
        }
        _optimisticOverlay.value = OptimisticOverlay(
            addedMarkers = added,
            removedMarkers = removed,
            revision = revision,
        )
    }

    private fun dispatchCoalesced(bucketKey: String, expectedGen: Long, block: suspend () -> Unit) {
        val previous = persistJobs[bucketKey]
        val job = applicationScope.launch(Dispatchers.IO) {
            // Wait briefly for any immediately preceding write on the SAME track to settle,
            // then skip if an even newer tap superseded this generation!
            previous?.join()
            val latestGen = synchronized(overlayLock) { pendingByTrackKey[bucketKey]?.generation }
            if (latestGen != expectedGen) return@launch
            try {
                block()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                android.util.Log.w("TrackLikeController", "Background like persist failed for $bucketKey: ${e.message}")
            } finally {
                clearOptimisticIfCurrent(bucketKey, expectedGen)
            }
        }
        persistJobs[bucketKey] = job
        job.invokeOnCompletion { persistJobs.remove(bucketKey, job) }
    }

    fun canUseYouTubeLike(track: PlayableTrack?): Boolean =
        track != null && ytAuth.connection.value.isConnected && youTubeIdOf(track) != null

    private fun isDeviceLocalTrack(track: PlayableTrack): Boolean = deviceLocalUrl(track) != null

    private fun deviceLocalUrl(track: PlayableTrack): String? {
        if (!track.videoId.isNullOrBlank() || !track.isLocalTrack()) return null
        return LocalAudioFormats.importedPathOrNull(track.playbackUrl)
    }

    private fun youTubeIdOf(track: PlayableTrack): String? =
        track.videoId?.takeIf { it.isNotBlank() } ?: track.toGeneratedTrack().youtubeVideoIdOrNull()
}
