package com.lastwave.app.playback.jam

import android.os.SystemClock
import android.util.Log
import com.lastwave.app.data.jam.JamProtocolConstants
import com.lastwave.app.data.jam.JamRepository
import com.lastwave.app.data.jam.JamSessionState
import com.lastwave.app.data.jam.RemotePlaybackEvent
import com.lastwave.app.data.jam.TrackInfoPayload
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.playback.PlayableTrack
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Service-level synchronization bridge for LastWave Jam sessions.
 *
 * Runs as an application-scoped singleton to guarantee that playback synchronization
 * continues uninterrupted across the entire app lifecycle, surviving backgrounding,
 * screen off, and navigation away from Jam sheets/screens.
 */
@Singleton
class JamPlaybackSync @Inject constructor(
    private val musicPlayer: MusicPlayer,
    private val jamRepository: JamRepository,
) {
    companion object {
        private const val TAG = "JamPlaybackSync"
        private const val DRIFT_SEEK_THRESHOLD_MS = 1500L
        private const val MAX_LATENCY_COMPENSATION_MS = 3000L
        private val YOUTUBE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var quietUntilMs = 0L
    private var lastBroadcastTrackId: String? = null
    private var lastBroadcastIsPlaying: Boolean? = null
    private var lastBroadcastPositionMs = 0L
    private var lastBroadcastAtElapsed = 0L
    private var loadingTrackId: String? = null

    // Live position of a 24/7 station, used to snap listeners back.
    private var liveTrack: TrackInfoPayload? = null
    private var livePosMs = 0L
    private var liveAtMs = 0L
    private var livePlaying = false

    /**
     * A listener can stay in the room without making sound (for example when
     * the phone controls the queue but the PC speakers are the only output).
     * Playback events are still recorded so unmuting can join at the live
     * position instead of restarting the song.
     */
    @Volatile
    private var outputMuted = false

    fun setOutputMuted(muted: Boolean) {
        if (outputMuted == muted) return
        outputMuted = muted
        if (muted) {
            musicPlayer.pause()
        } else {
            resumeAtLivePosition()
        }
    }

    private fun resumeAtLivePosition() {
        val session = jamRepository.sessionState.value as? JamSessionState.Active ?: return
        val track = liveTrack ?: session.currentTrack
        val elapsed = if (livePlaying) {
            (SystemClock.elapsedRealtime() - liveAtMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val target = (livePosMs + elapsed).coerceAtLeast(0L)
        if (track != null) {
            applyTrackChange(track, target, livePlaying)
        } else if (livePlaying) {
            musicPlayer.resume()
        }
    }

    init {
        start()
    }

    @OptIn(FlowPreview::class)
    fun start() {
        // 1. Observe session state changes to reset broadcast history
        scope.launch {
            jamRepository.sessionState.collectLatest { session ->
                if (session !is JamSessionState.Active) {
                    lastBroadcastTrackId = null
                    lastBroadcastIsPlaying = null
                    lastBroadcastPositionMs = 0L; lastBroadcastAtElapsed = 0L
                    loadingTrackId = null
                    quietUntilMs = 0L
                    outputMuted = false
                } else {
                    Log.d(TAG, "Jam session active (${session.roomCode}), host=${session.isHost}")
                    if (session.isHost) {
                        val current = musicPlayer.state.value.current
                        if (current != null) {
                            val trackId = current.videoId?.takeIf { it.isNotBlank() } ?: current.title
                            val pos = musicPlayer.progressState.value.positionMs
                            val isPlaying = musicPlayer.state.value.isPlaying
                            lastBroadcastTrackId = trackId
                            lastBroadcastIsPlaying = isPlaying
                            lastBroadcastPositionMs = pos
                            lastBroadcastAtElapsed = SystemClock.elapsedRealtime()
                            jamRepository.broadcastChangeTrack(
                                TrackInfoPayload(
                                    id = trackId,
                                    title = current.title,
                                    artist = current.artist,
                                    album = current.album,
                                    artworkUrl = current.artworkUrl,
                                    durationMs = current.durationMs,
                                ),
                                positionMs = pos,
                                isPlaying = isPlaying,
                            )
                        }
                    }
                }
            }
        }

        // 1b. Admin only: share the upcoming queue with the room (read-only for others)
        scope.launch {
            combine(
                musicPlayer.state
                    .map { st ->
                        st.queue.drop(st.currentIndex + 1).take(5).map { t ->
                            TrackInfoPayload(
                                id = t.videoId?.takeIf { it.isNotBlank() } ?: t.title,
                                title = t.title,
                                artist = t.artist,
                                album = t.album,
                                artworkUrl = t.artworkUrl,
                                durationMs = t.durationMs,
                            )
                        }
                    }
                    .distinctUntilChanged(),
                jamRepository.sessionState
                    .map { (it as? JamSessionState.Active)?.let { a -> if (a.isMainHost) a.userId else null } }
                    .distinctUntilChanged(),
            ) { queue, adminId -> queue to adminId }
                .debounce(600L)
                .collect { (queue, adminId) ->
                    if (adminId != null) jamRepository.publishQueue(queue)
                }
        }

        // 1c. Live stations: keep listeners on the live position every 2 s.
        scope.launch {
            while (true) {
                delay(2000L)
                val session = jamRepository.sessionState.value as? JamSessionState.Active ?: continue
                runCatching { enforceLive(session) }
            }
        }

        // 2. Inbound: Listen for remote playback events and apply to MusicPlayer
        scope.launch {
            jamRepository.remotePlaybackEvents.collect { event ->
                val session = jamRepository.sessionState.value as? JamSessionState.Active ?: return@collect

                // Echo loop suppression: ignore events that originated from ourselves
                if (event.fromUserId != null && event.fromUserId == session.userId) {
                    return@collect
                }

                noteLive(event, session)

                // Still remember the live position while muted; only skip audio.
                if (outputMuted) return@collect

                // Inbound events from other peers should never be dropped by quietUntilMs,
                // otherwise play/seek events immediately following a track change get discarded.
                handleRemoteEvent(event, session)
            }
        }

        // 3. Outbound: Listen for local MusicPlayer changes and broadcast to Jam
        scope.launch {
            musicPlayer.state
                .map { StateSnapshot(it.isPlaying, it.current) }
                .distinctUntilChanged()
                .collect { snapshot ->
                    val session = jamRepository.sessionState.value as? JamSessionState.Active ?: return@collect
                    if (outputMuted) return@collect

                    // Only host or collaborative participants can control playback
                    val canControl = session.isHost || session.roomMode == JamProtocolConstants.MODE_COLLABORATIVE
                    if (!canControl) {
                        return@collect
                    }

                    // If local change was triggered by remote event application, suppress
                    if (SystemClock.elapsedRealtime() < quietUntilMs) {
                        return@collect
                    }

                    val current = snapshot.current
                    val isPlaying = snapshot.isPlaying
                    val pos = musicPlayer.progressState.value.positionMs

                    if (current != null) {
                        val trackId = current.videoId?.takeIf { it.isNotBlank() } ?: current.title
                        val trackChanged = trackId != lastBroadcastTrackId
                        val playStateChanged = isPlaying != lastBroadcastIsPlaying

                        if (trackChanged) {
                            lastBroadcastTrackId = trackId
                            lastBroadcastIsPlaying = isPlaying
                            lastBroadcastPositionMs = pos
                            lastBroadcastAtElapsed = SystemClock.elapsedRealtime()
                            quietUntilMs = SystemClock.elapsedRealtime() + 1000L

                            val payload = TrackInfoPayload(
                                id = trackId,
                                title = current.title,
                                artist = current.artist,
                                album = current.album,
                                artworkUrl = current.artworkUrl,
                                durationMs = current.durationMs,
                            )
                            jamRepository.broadcastChangeTrack(payload, positionMs = pos, isPlaying = isPlaying)
                        } else if (playStateChanged) {
                            // Do not broadcast pause if the player is simply buffering or resolving a stream
                            if (!isPlaying && musicPlayer.state.value.isBuffering) {
                                return@collect
                            }
                            lastBroadcastIsPlaying = isPlaying
                            lastBroadcastPositionMs = pos
                            lastBroadcastAtElapsed = SystemClock.elapsedRealtime()
                            quietUntilMs = SystemClock.elapsedRealtime() + 800L

                            if (isPlaying) {
                                jamRepository.broadcastPlay(pos)
                            } else {
                                jamRepository.broadcastPause(pos)
                            }
                        }
                    } else if (isPlaying != lastBroadcastIsPlaying) {
                        if (!isPlaying && musicPlayer.state.value.isBuffering) {
                            return@collect
                        }
                        lastBroadcastIsPlaying = isPlaying
                        val currentPos = musicPlayer.progressState.value.positionMs
                        lastBroadcastPositionMs = currentPos
                        lastBroadcastAtElapsed = SystemClock.elapsedRealtime()
                        quietUntilMs = SystemClock.elapsedRealtime() + 800L

                        if (isPlaying) {
                            jamRepository.broadcastPlay(currentPos)
                        } else {
                            jamRepository.broadcastPause(currentPos)
                        }
                    }
                }
        }

        // 3b. Outbound seeks: a host scrubbing the player must move the room
        // immediately, not only on the next play/pause/track change.
        scope.launch {
            musicPlayer.progressState.collect { progress ->
                val session = jamRepository.sessionState.value as? JamSessionState.Active ?: return@collect
                if (outputMuted) return@collect
                val canControl = session.isHost || session.roomMode == JamProtocolConstants.MODE_COLLABORATIVE
                if (!canControl) return@collect
                val now = SystemClock.elapsedRealtime()
                if (now < quietUntilMs) return@collect
                if (!musicPlayer.state.value.isPlaying) {
                    if (kotlin.math.abs(progress.positionMs - lastBroadcastPositionMs) >= 2_500L) {
                        lastBroadcastPositionMs = progress.positionMs
                        lastBroadcastAtElapsed = now
                        quietUntilMs = now + 400L
                        jamRepository.broadcastSeek(progress.positionMs)
                    } else {
                        lastBroadcastAtElapsed = now
                    }
                    lastBroadcastAtElapsed = now
                    return@collect
                }
                val expected = lastBroadcastPositionMs + (now - lastBroadcastAtElapsed)
                if (kotlin.math.abs(progress.positionMs - expected) < 2_500L) return@collect
                lastBroadcastPositionMs = progress.positionMs
                lastBroadcastAtElapsed = now
                quietUntilMs = now + 400L
                jamRepository.broadcastSeek(progress.positionMs)
            }
        }
    }

    /** Remembers where the live station is, from every server playback event. */
    private fun noteLive(event: RemotePlaybackEvent, session: JamSessionState.Active) {
        val now = System.currentTimeMillis()
        fun latency(serverTimeMs: Long): Long =
            if (serverTimeMs > 0 && now > serverTimeMs) (now - serverTimeMs).coerceAtMost(MAX_LATENCY_COMPENSATION_MS) else 0L
        when (event) {
            is RemotePlaybackEvent.ChangeTrack -> {
                liveTrack = event.track; livePosMs = event.positionMs; livePlaying = event.isPlaying
            }
            is RemotePlaybackEvent.FullSync -> {
                liveTrack = event.playback.currentTrack
                livePosMs = event.playback.positionMs + latency(event.playback.serverTimeMs)
                livePlaying = event.playback.isPlaying
            }
            is RemotePlaybackEvent.Play -> {
                if (liveTrack == null) liveTrack = session.currentTrack
                livePosMs = event.positionMs + latency(event.serverTimeMs); livePlaying = true
            }
            is RemotePlaybackEvent.Pause -> { livePosMs = event.positionMs; livePlaying = false }
            is RemotePlaybackEvent.Seek -> { livePosMs = event.positionMs }
        }
        liveAtMs = SystemClock.elapsedRealtime()
    }

    /**
     * Live-station listeners can't pause, seek or change the song from anywhere
     * (notification, mini player, headset): whatever the local player does on
     * its own is undone and it rejoins the live position.
     */
    private fun enforceLive(session: JamSessionState.Active) {
        if (!session.radio || session.isHost) return
        val live = liveTrack ?: return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed < quietUntilMs) return
        val expected = livePosMs + if (livePlaying) nowElapsed - liveAtMs else 0L
        val st = musicPlayer.state.value
        if (!isSameTrack(st.current, live)) {
            applyTrackChange(live, expected, livePlaying)
            return
        }
        if (livePlaying && !st.isPlaying && !st.isBuffering) {
            quietUntilMs = nowElapsed + 800L
            musicPlayer.resume()
        } else if (!livePlaying && st.isPlaying) {
            quietUntilMs = nowElapsed + 800L
            musicPlayer.pause()
        }
        if (abs(musicPlayer.progressState.value.positionMs - expected) > 4000L) {
            quietUntilMs = nowElapsed + 800L
            musicPlayer.seekTo(expected)
        }
    }

    private fun handleRemoteEvent(event: RemotePlaybackEvent, session: JamSessionState.Active) {
        when (event) {
            is RemotePlaybackEvent.ChangeTrack -> {
                applyTrackChange(event.track, event.positionMs, event.isPlaying)
            }
            is RemotePlaybackEvent.Play -> {
                val now = System.currentTimeMillis()
                val latency = if (event.serverTimeMs > 0 && now > event.serverTimeMs) {
                    (now - event.serverTimeMs).coerceAtMost(MAX_LATENCY_COMPENSATION_MS)
                } else 0L
                val targetPos = (event.positionMs + latency).coerceAtLeast(0L)

                val localCurrent = musicPlayer.state.value.current
                if (session.currentTrack != null && !isSameTrack(localCurrent, session.currentTrack)) {
                    applyTrackChange(session.currentTrack, targetPos, isPlaying = true)
                } else {
                    quietUntilMs = SystemClock.elapsedRealtime() + 800L
                    val currentPos = musicPlayer.progressState.value.positionMs
                    if (abs(currentPos - targetPos) > DRIFT_SEEK_THRESHOLD_MS) {
                        musicPlayer.seekTo(targetPos)
                    }
                    if (!musicPlayer.state.value.isPlaying) {
                        musicPlayer.resume()
                    }
                }
            }
            is RemotePlaybackEvent.Pause -> {
                quietUntilMs = SystemClock.elapsedRealtime() + 800L
                if (musicPlayer.state.value.isPlaying) {
                    musicPlayer.pause()
                }
                if (event.positionMs >= 0) {
                    val currentPos = musicPlayer.progressState.value.positionMs
                    if (abs(currentPos - event.positionMs) > DRIFT_SEEK_THRESHOLD_MS) {
                        musicPlayer.seekTo(event.positionMs)
                    }
                }
            }
            is RemotePlaybackEvent.Seek -> {
                quietUntilMs = SystemClock.elapsedRealtime() + 800L
                val currentPos = musicPlayer.progressState.value.positionMs
                if (abs(currentPos - event.positionMs) > DRIFT_SEEK_THRESHOLD_MS) {
                    musicPlayer.seekTo(event.positionMs)
                }
            }
            is RemotePlaybackEvent.FullSync -> {
                val remoteTrack = event.playback.currentTrack
                if (remoteTrack != null) {
                    val now = System.currentTimeMillis()
                    val latency = if (event.playback.serverTimeMs > 0 && now > event.playback.serverTimeMs) {
                        (now - event.playback.serverTimeMs).coerceAtMost(MAX_LATENCY_COMPENSATION_MS)
                    } else 0L
                    val targetPos = (event.playback.positionMs + if (event.playback.isPlaying) latency else 0L).coerceAtLeast(0L)
                    applyTrackChange(remoteTrack, targetPos, event.playback.isPlaying)
                }
            }
        }
    }

    private fun applyTrackChange(remoteTrack: TrackInfoPayload, positionMs: Long, isPlaying: Boolean) {
        val localCurrent = musicPlayer.state.value.current
        val sameSong = isSameTrack(localCurrent, remoteTrack)

        if (!sameSong) {
            if (loadingTrackId == remoteTrack.id) return
            loadingTrackId = remoteTrack.id

            quietUntilMs = SystemClock.elapsedRealtime() + 2500L
            lastBroadcastTrackId = remoteTrack.id
            lastBroadcastIsPlaying = isPlaying
            lastBroadcastPositionMs = positionMs
            lastBroadcastAtElapsed = SystemClock.elapsedRealtime()

            // If the ID matches a YouTube 11-char ID format, pass as direct videoId.
            // Otherwise pass null so that MusicPlayer automatically finds the best match via search.
            val isYoutubeId = remoteTrack.id.length == 11 && remoteTrack.id.matches(YOUTUBE_ID_REGEX)
            val playable = PlayableTrack(
                title = remoteTrack.title,
                artist = remoteTrack.artist,
                album = remoteTrack.album.orEmpty(),
                artworkUrl = remoteTrack.artworkUrl,
                durationMs = remoteTrack.durationMs ?: 0L,
                videoId = if (isYoutubeId) remoteTrack.id else null,
            )

            musicPlayer.play(
                track = playable,
                sourceLabel = "Onyx Jam",
                startRadio = false,
                startPositionMs = positionMs,
                playWhenReady = isPlaying,
            ).also { loadingTrackId = null }
        } else {
            loadingTrackId = null
            quietUntilMs = SystemClock.elapsedRealtime() + 800L
            val currentPos = musicPlayer.progressState.value.positionMs

            if (abs(currentPos - positionMs) > DRIFT_SEEK_THRESHOLD_MS) {
                musicPlayer.seekTo(positionMs)
            }

            if (isPlaying && !musicPlayer.state.value.isPlaying) {
                musicPlayer.resume()
            } else if (!isPlaying && musicPlayer.state.value.isPlaying) {
                musicPlayer.pause()
            }
        }
    }

    private fun isSameTrack(local: PlayableTrack?, remote: TrackInfoPayload): Boolean {
        if (local == null) return false
        // Distinct video IDs can be different edits with identical metadata.
        if (!local.videoId.isNullOrBlank() && remote.id.matches(YOUTUBE_ID_REGEX)) {
            return local.videoId == remote.id
        }
        val remoteDuration = remote.durationMs ?: 0L
        val localDuration = local.durationMs ?: 0L
        if (localDuration > 5000 && remoteDuration > 5000 &&
            abs(localDuration - remoteDuration) > maxOf(2500L, remoteDuration / 40)) return false
        if (local.title.equals(remote.title, ignoreCase = true)) {
            if (local.artist.isBlank() || remote.artist.isBlank()) return true
            if (local.artist.equals(remote.artist, ignoreCase = true)) return true
        }
        return false
    }

    private data class StateSnapshot(
        val isPlaying: Boolean,
        val current: PlayableTrack?,
    )
}
