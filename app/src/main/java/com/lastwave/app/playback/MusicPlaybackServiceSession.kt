package com.lastwave.app.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState as PlatformPlaybackState
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.RatingCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toBitmap
import androidx.media.MediaBrowserServiceCompat
import androidx.media.VolumeProviderCompat
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.lastwave.app.MainShellActivity
import com.lastwave.app.R
import com.lastwave.app.data.local.ScrobblerPreferences
import com.lastwave.app.data.local.ScrobblerSettings
import com.lastwave.app.data.playlist.LIKED_SONGS_MODE
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.playlist.SavedPlaylist
import com.lastwave.app.data.playlist.TrackLikeController
import com.lastwave.app.data.repository.ScrobbleRepository
import com.lastwave.app.data.repository.ThemeRepository
import com.lastwave.app.playback.resolve.MetadataLog

import com.lastwave.app.widget.ActiveMediaSessionHolder
import com.lastwave.app.widget.WidgetUpdater
import com.lastwave.app.widget.wave.WavePlaylistShortcut
import com.lastwave.app.widget.wave.WaveWidgetActions
import com.lastwave.app.widget.wave.WaveWidgetActionReceiver
import com.lastwave.app.widget.wave.WaveWidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.math.abs



internal fun MusicPlaybackService.handleWaveWidgetMediaButton(intent: Intent) {
        @Suppress("DEPRECATION")
        val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return
        if (event.action != KeyEvent.ACTION_DOWN) return
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK,
            -> musicPlayer.togglePlayPause()
            KeyEvent.KEYCODE_MEDIA_NEXT -> musicPlayer.next()
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> musicPlayer.previous()
        }
    }

internal fun MusicPlaybackService.cleanTrackMetadata(title: String, artist: String): CleanTrackMetadata {
        if (title == cleanedSourceTitle && artist == cleanedSourceArtist) return cleanedMetadata
        var cleanArtist = artist.trim()
            .replace(TOPIC_SUFFIX_REGEX, "")
            .replace(VEVO_SUFFIX_REGEX, "")
            .trim()
        if (com.lastwave.app.util.ArtistHelper.isPlayCountOrStat(cleanArtist)) {
            cleanArtist = ""
        }
        val cleanTitle = title.trim()
            .replace(TITLE_SUFFIX_REGEX, "")
            .trim()
        cleanedSourceTitle = title
        cleanedSourceArtist = artist
        return CleanTrackMetadata(
            cleanTitle.ifBlank { title },
            cleanArtist.ifBlank { artist },
        ).also { cleanedMetadata = it }
    }

private const val SCROBBLE_STATE_PREFS = "onyx_scrobble_state"
private const val KEY_LAST_SCROBBLE_CANONICAL = "last_canonical_key"
private const val KEY_LAST_SCROBBLE_STARTED_SEC = "last_started_sec"
private const val KEY_LAST_SCROBBLE_DURATION_MS = "last_duration_ms"
private const val KEY_LAST_SCROBBLE_SAVED_MS = "last_saved_ms"

private data class PersistedScrobbleState(
    val canonicalKey: String,
    val startedAtSec: Long,
    val durationMs: Long,
    val savedAtMs: Long,
)

private fun MusicPlaybackService.persistLastScrobbledPlay(
    canonicalKey: String,
    startedAtSec: Long,
    durationMs: Long,
) {
    if (canonicalKey.isBlank() || startedAtSec <= 0L) return
    runCatching {
        getSharedPreferences(SCROBBLE_STATE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_SCROBBLE_CANONICAL, canonicalKey)
            .putLong(KEY_LAST_SCROBBLE_STARTED_SEC, startedAtSec)
            .putLong(KEY_LAST_SCROBBLE_DURATION_MS, durationMs)
            .putLong(KEY_LAST_SCROBBLE_SAVED_MS, System.currentTimeMillis())
            .apply()
    }
}

private fun MusicPlaybackService.loadPersistedScrobbledPlay(): PersistedScrobbleState? =
    runCatching {
        val prefs = getSharedPreferences(SCROBBLE_STATE_PREFS, Context.MODE_PRIVATE)
        val key = prefs.getString(KEY_LAST_SCROBBLE_CANONICAL, null)?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val started = prefs.getLong(KEY_LAST_SCROBBLE_STARTED_SEC, 0L)
        val dur = prefs.getLong(KEY_LAST_SCROBBLE_DURATION_MS, 0L)
        val saved = prefs.getLong(KEY_LAST_SCROBBLE_SAVED_MS, 0L)
        if (started <= 0L || saved <= 0L) null else PersistedScrobbleState(key, started, dur, saved)
    }.getOrNull()

internal fun MusicPlaybackService.detectTransition(state: MusicPlayerState) {
        val track = state.current
        if (track == null) {
            // Queue cleared/stopped: finalize any pending track cleanly and reset session state so
            // restarting the same track later starts fresh without leaking stale counters.
            finalizePendingPreviousTrack()
            detectedKey = ""
            pendingPreviousTrack = null
            pendingPreviousStartedAt = 0L
            nowPlayingAnnouncedKey = ""
            accumulatedMs = 0L
            lastPositionMs = 0L
            nearStartConfirmTicks = 0
            retryCount = 0
            startedAtEpochSec = 0L
            submissionAttempted = false
            return
        }
        val isEpisode = track.mediaType != com.lastwave.app.playback.MediaType.SONG ||
            !track.showId.isNullOrBlank() ||
            track.artist.equals("Podcast", ignoreCase = true)
        val (cleanTitle, cleanArtist) = cleanTrackMetadata(track.title, track.artist)
        val canonicalKey = com.lastwave.app.data.scrobble.canonicalScrobbleKey(cleanArtist, cleanTitle)
        val key = if (isEpisode) {
            "podcast:${track.videoId.orEmpty()}"
        } else {
            canonicalKey.ifBlank { "${cleanArtist.lowercase()}|${cleanTitle.lowercase()}" }
        }
        if (key == detectedKey) {
            if (state.isPlaying && key != nowPlayingAnnouncedKey) {
                announceNowPlaying(state)
            }
            return
        }

        // Finalize or submit deferred scrobble for the previous track before switching.
        finalizePendingPreviousTrack()

        val nowMs = System.currentTimeMillis()
        // If starting playback mid-song (e.g. external app handoff from Spotify/YT Music at 1:45
        // or resuming after service restart), back-anchor startedAtEpochSec by positionMs so our
        // timestamp aligns with the external app's play start time instead of double-counting!
        val effDur = state.durationMs.takeIf { it > 0L } ?: (track.durationMs?.takeIf { it > 0L } ?: 600_000L)
        val clampedResumePos = state.positionMs.coerceIn(0L, effDur)
        val initialStartedAtSec = if (clampedResumePos > 5_000L) {
            (nowMs - clampedResumePos) / 1000L
        } else {
            nowMs / 1000L
        }

        // Guard against service death / notification swipe / pause-resume re-scrobbling the
        // second half of a track that was already scrobbled in this ongoing play.
        var restoredAlreadyScrobbled = false
        var restoredStartedAtSec = initialStartedAtSec
        if (!isEpisode && clampedResumePos > 12_000L) {
            val saved = loadPersistedScrobbledPlay()
            if (saved != null && saved.canonicalKey == key) {
                val maxAgeMs = maxOf(saved.durationMs + 5 * 60_000L, 15 * 60_000L)
                val maxStartSkewSec = maxOf((saved.durationMs / 1000L) + 120L, 300L)
                if ((nowMs - saved.savedAtMs) in 0L..maxAgeMs &&
                    abs(initialStartedAtSec - saved.startedAtSec) <= maxStartSkewSec
                ) {
                    restoredAlreadyScrobbled = true
                    restoredStartedAtSec = saved.startedAtSec
                }
            }
        }

        detectedKey = key
        pendingPreviousTrack = if (isEpisode) null else track
        pendingPreviousStartedAt = restoredStartedAtSec
        nowPlayingAnnouncedKey = ""
        accumulatedMs = 0L
        lastPositionMs = clampedResumePos
        nearStartConfirmTicks = 0
        retryCount = 0
        startedAtEpochSec = restoredStartedAtSec
        submissionAttempted = restoredAlreadyScrobbled

        if (state.isPlaying) {
            announceNowPlaying(state)
        }
    }

private fun MusicPlaybackService.finalizePendingPreviousTrack() {
        val prev = pendingPreviousTrack ?: return
        val (prevTitle, prevArtist) = cleanTrackMetadata(prev.title, prev.artist)
        val prevStartedAt = pendingPreviousStartedAt
        val prevListened = accumulatedMs
        val prevDuration = prev.durationMs?.takeIf { it > 0L } ?: 180_000L
        val percent = if (settings.scrobblePercent in 25..90) settings.scrobblePercent else 50
        val threshold = minOf(prevDuration * percent / 100, 4 * 60_000L).coerceAtLeast(30_000L)
        val completedNaturally = prevListened >= (prevDuration * 0.85).toLong()
        if (submissionAttempted) {
            // Update the already-scrobbled event with full listened time & completion/skip status.
            scope.launch(Dispatchers.IO) {
                runCatching {
                    scrobbleRepository.finalizeScrobblePlayback(
                        artist = prevArtist,
                        track = prevTitle,
                        startedAtSec = prevStartedAt,
                        finalListenedMs = prevListened,
                        durationMs = prevDuration,
                        completedNaturally = completedNaturally,
                    )
                }
            }
        } else if (prevListened >= threshold) {
            val prevKey = com.lastwave.app.data.scrobble.canonicalScrobbleKey(prevArtist, prevTitle)
                .ifBlank { "${prevArtist.lowercase()}|${prevTitle.lowercase()}" }
            persistLastScrobbledPlay(prevKey, prevStartedAt, prevDuration)
            scope.launch(Dispatchers.IO) {
                runCatching {
                    scrobbleRepository.scrobble(
                        artist = prevArtist,
                        track = prevTitle,
                        album = prev.album,
                        timestampSec = prevStartedAt,
                        durationMs = prevDuration,
                        listenedMs = prevListened,
                    )
                }.onFailure { error ->
                    android.util.Log.e("MusicPlaybackService", "Deferred scrobble failed", error)
                }
            }
        }
    }

internal fun MusicPlaybackService.announceNowPlaying(state: MusicPlayerState) {
        val track = state.current ?: return
        if (track.mediaType != com.lastwave.app.playback.MediaType.SONG ||
            !track.showId.isNullOrBlank() ||
            track.artist.equals("Podcast", ignoreCase = true)
        ) return
        if (!state.isPlaying || !settings.submitNowPlaying) return
        // One announcement in flight at a time: during a rate-limit cooldown
        // each write can wait seconds on the shared write mutex — without this
        // guard the 1s detector loop would stack duplicate announcements that
        // all fire once the cooldown clears.
        if (nowPlayingInFlight) return
        val (cleanTitle, cleanArtist) = cleanTrackMetadata(track.title, track.artist)
        val key = com.lastwave.app.data.scrobble.canonicalScrobbleKey(cleanArtist, cleanTitle)
            .ifBlank { "${cleanArtist.lowercase()}|${cleanTitle.lowercase()}" }
        nowPlayingAnnouncedKey = key
        nowPlayingInFlight = true
        scope.launch(Dispatchers.IO) {
            try {
                val result = scrobbleRepository.updateNowPlaying(cleanArtist, cleanTitle, track.album)
                when {
                    result is ScrobbleRepository.Result.Success -> Unit
                    result is ScrobbleRepository.Result.Failed && result.retryable -> {
                        // Transient (rate limit / network): clear the announced key so
                        // the 1s detector loop re-attempts once the rate shield
                        // clears, instead of leaving Now Playing silently dead for
                        // the rest of the track.
                        if (nowPlayingAnnouncedKey == key) nowPlayingAnnouncedKey = ""
                    }
                    else -> Unit
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A throw here used to escape via try/finally with no catch
                // and (before the scope handler existed) kill the process.

                android.util.Log.e("MusicPlaybackService", "updateNowPlaying failed", e)
            } finally {
                nowPlayingInFlight = false
            }
        }
    }

internal fun MusicPlaybackService.startDetector() {
        detectorJob?.cancel()
        detectorJob = scope.launch {
            var wasPlaying = false
            while (true) {
                // 1 s accounting is only needed while audio advances. Idle or
                // paused, poll every 5 s so the foreground service does not
                // wake the CPU every second all night.
                val before = musicPlayer.state.value
                delay(if (before.isPlaying || before.isBuffering) 1_000L else 5_000L)
                val state = musicPlayer.state.value
                val track = state.current

                if (track == null) {
                    if (wasPlaying || nowPlayingAnnouncedKey.isNotEmpty()) {
                        scrobbleRepository.clearNowPlaying()
                        nowPlayingAnnouncedKey = ""
                    }
                    wasPlaying = false
                    continue
                }

                val isPodcast = track.mediaType != com.lastwave.app.playback.MediaType.SONG ||
                    !track.showId.isNullOrBlank() ||
                    track.artist.equals("Podcast", ignoreCase = true)

                if (isPodcast) {
                    // Podcasts are tracked locally under Videos & Other (never pushed to Last.fm music charts)
                    // and clear music Now Playing when paused or stopped.
                    if (!state.isPlaying && (wasPlaying || nowPlayingAnnouncedKey.isNotEmpty())) {
                        scrobbleRepository.clearNowPlaying()
                        nowPlayingAnnouncedKey = ""
                    }
                    wasPlaying = state.isPlaying
                    lastPositionMs = state.positionMs
                    if (state.isPlaying && !state.isBuffering) {
                        accumulatedMs += 1_000L
                        if (!submissionAttempted && accumulatedMs >= 30_000L) {
                            submissionAttempted = true
                            val podTitle = track.title.trim()
                            val podArtist = track.artist.trim().ifBlank { "Podcast" }
                            val podDur = state.durationMs.takeIf { it > 0L } ?: (track.durationMs ?: 0L)
                            val podStarted = startedAtEpochSec
                            val podListened = accumulatedMs
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    scrobbleRepository.scrobble(
                                        artist = podArtist,
                                        track = podTitle,
                                        album = track.album,
                                        timestampSec = podStarted,
                                        durationMs = podDur,
                                        listenedMs = podListened,
                                        mediaCategory = com.lastwave.app.data.scrobble.ScrobbleMediaCategory.PODCAST,
                                    )
                                }
                            }
                        }
                    }
                    continue
                }

                val (cleanTitle, cleanArtist) = cleanTrackMetadata(track.title, track.artist)
                val key = com.lastwave.app.data.scrobble.canonicalScrobbleKey(cleanArtist, cleanTitle)
                    .ifBlank { "${cleanArtist.lowercase()}|${cleanTitle.lowercase()}" }

                // Announce Now Playing when transitioning to playing or if not yet announced
                if (state.isPlaying && (!wasPlaying || key != nowPlayingAnnouncedKey)) {
                    announceNowPlaying(state)
                }
                if (!state.isPlaying && (wasPlaying || nowPlayingAnnouncedKey.isNotEmpty())) {
                    // Clear Now Playing immediately on pause so Stats never shows a stale "Now Playing" banner.
                    scrobbleRepository.clearNowPlaying()
                    nowPlayingAnnouncedKey = ""
                }
                wasPlaying = state.isPlaying

                if (!state.isPlaying || state.isBuffering || musicPlayer.isStreamSwapInProgress()) {
                    nearStartConfirmTicks = 0
                    continue
                }

                // Calculate effective duration once for restart and threshold checks.
                val effectiveDuration = state.durationMs.takeIf { it > 0L }
                    ?: (track.durationMs?.takeIf { it > 0L } ?: 180_000L)
                val minPriorPosMs = maxOf(20_000L, (effectiveDuration * 0.35).toLong().coerceAtMost(75_000L))

                // Check for genuine track replay / restart (requires 2 consecutive playing ticks near
                // 0:00..0:05 so a single-tick stream swap, quality upgrade, or seek glitch NEVER resets
                // submissionAttempted and double-scrobbles the same play!).
                if (state.positionMs in 0L..5_000L && lastPositionMs >= minPriorPosMs && accumulatedMs >= 20_000L) {
                    nearStartConfirmTicks++
                    if (nearStartConfirmTicks >= 2) {
                        if (submissionAttempted) {
                            val doneListened = accumulatedMs
                            val doneStarted = startedAtEpochSec
                            val doneDur = effectiveDuration
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    scrobbleRepository.finalizeScrobblePlayback(
                                        artist = cleanArtist,
                                        track = cleanTitle,
                                        startedAtSec = doneStarted,
                                        finalListenedMs = doneListened,
                                        durationMs = doneDur,
                                        completedNaturally = doneListened >= (doneDur * 0.85).toLong(),
                                    )
                                }
                            }
                        }
                        val restartedAtSec = System.currentTimeMillis() / 1000L
                        accumulatedMs = 0L
                        startedAtEpochSec = restartedAtSec
                        pendingPreviousStartedAt = restartedAtSec
                        submissionAttempted = false
                        retryCount = 0
                        nearStartConfirmTicks = 0
                        lastPositionMs = state.positionMs
                        announceNowPlaying(state)
                    }
                    // On tick #1 keep lastPositionMs intact so tick #2 can confirm the genuine restart.
                } else {
                    nearStartConfirmTicks = 0
                    lastPositionMs = state.positionMs
                }

                accumulatedMs += 1_000

                // Heartbeat to keep listener alive on global map (backend expires in 60s)
                if (accumulatedMs > 0 && accumulatedMs % 45_000L == 0L) {
                }

                if (submissionAttempted) continue

                val percent = if (settings.scrobblePercent in 25..90) settings.scrobblePercent else 50
                val threshold = minOf(effectiveDuration * percent / 100, 4 * 60_000L).coerceAtLeast(30_000L)

                if (accumulatedMs < threshold) continue

                submissionAttempted = true
                val snapStartedAtSec = startedAtEpochSec
                val snapListenedMs = accumulatedMs
                val snapDurationMs = effectiveDuration
                val snapAlbum = track.album
                persistLastScrobbledPlay(key, snapStartedAtSec, snapDurationMs)
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        when (val result = scrobbleRepository.scrobble(
                            artist = cleanArtist,
                            track = cleanTitle,
                            album = snapAlbum,
                            timestampSec = snapStartedAtSec,
                            durationMs = snapDurationMs,
                            listenedMs = snapListenedMs,
                        )) {
                            ScrobbleRepository.Result.Success -> {

                                // Re-announce now playing so Last.fm keeps active status during ongoing playback
                                if (musicPlayer.state.value.isPlaying) {
                                    scrobbleRepository.updateNowPlaying(cleanArtist, cleanTitle, snapAlbum)
                                }
                            }
                            ScrobbleRepository.Result.NoSessionKey -> {

                            }
                            is ScrobbleRepository.Result.Failed -> {
                                // Already persisted as PENDING in Room by ScrobbleSyncEngine and will
                                // auto-flush on network restore — never reset submissionAttempted or
                                // a second duplicate Room row would be inserted.
                                android.util.Log.d("MusicPlaybackService", "Scrobble queued for retry: ${result.message}")
                            }
                        }
                    }.onFailure { error ->
                        android.util.Log.e("MusicPlaybackService", "Scrobble submission crashed", error)
                    }
                }
            }
        }
    }

internal const val MAX_AVRCP_BUFFERING_STATE_MS = 2_200L

/**
 * Resolves the authoritative [PlaybackStateCompat] code for external Bluetooth / car AVRCP
 * displays (such as Tesla).
 *
 * - NEVER emits `STATE_BUFFERING` when `!state.isPlaying`: Android's Bluetooth AVRCP stack
 *   (`AvrcpTargetService`) maps `STATE_BUFFERING` to AVRCP `PlayStatus.PLAYING (0x01)` with
 *   `0x` speed, which made Tesla display "Not Paused" with a frozen progress bar while Onyx
 *   itself was paused!
 * - Caps `STATE_BUFFERING` on AVRCP to [MAX_AVRCP_BUFFERING_STATE_MS] so a stalled or blocked
 *   start drops cleanly to `STATE_PAUSED` until live PCM audio actually begins rendering.
 */
internal fun resolveSessionPlaybackState(
    state: MusicPlayerState,
    engineActuallyPlaying: Boolean,
    bufferingElapsedMs: Long = 0L,
): Int {
    val track = state.current
    return when {
        track == null -> PlaybackStateCompat.STATE_NONE
        state.error != null -> PlaybackStateCompat.STATE_PAUSED
        !state.isPlaying -> PlaybackStateCompat.STATE_PAUSED
        state.isBuffering || !engineActuallyPlaying -> {
            if (bufferingElapsedMs > MAX_AVRCP_BUFFERING_STATE_MS) {
                PlaybackStateCompat.STATE_PAUSED
            } else {
                PlaybackStateCompat.STATE_BUFFERING
            }
        }
        else -> PlaybackStateCompat.STATE_PLAYING
    }
}

/**
 * True when an AVRCP receiver extrapolating from the last published `(pos, elapsed, speed)`
 * has diverged by more than [thresholdMs] from the player's actual position.
 */
internal fun hasAvrcpPositionDrifted(
    lastPublishedPosMs: Long,
    lastPublishedElapsedMs: Long,
    lastPublishedSpeed: Float,
    actualPosMs: Long,
    nowElapsedMs: Long,
    thresholdMs: Long = 3_000L,
): Boolean {
    if (lastPublishedElapsedMs <= 0L || lastPublishedSpeed <= 0f) return false
    val deltaMs = (nowElapsedMs - lastPublishedElapsedMs).coerceAtLeast(0L)
    val extrapolatedPosMs = lastPublishedPosMs + (deltaMs * lastPublishedSpeed).toLong()
    return kotlin.math.abs(extrapolatedPosMs - actualPosMs) > thresholdMs
}

internal fun MusicPlaybackService.publishSystemState(state: MusicPlayerState, force: Boolean = false) {
        val track = state.current
        // Transport-control target is cheap and must stay fresh every emission.
        val active = ActiveMediaSessionHolder.controller
        val otherAppIsPlaying = active?.packageName != packageName &&
            active?.playbackState?.state == PlatformPlaybackState.STATE_PLAYING
        if (track != null && (state.isPlaying || active == null || !otherAppIsPlaying)) {
            ActiveMediaSessionHolder.controller = ownController
        }

        val engineActuallyPlaying = musicPlayer.isAudioActuallyPlayingForSession(state)
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val bufferingElapsedMs = if (state.isPlaying && (state.isBuffering || !engineActuallyPlaying)) {
            if (bufferingSinceElapsedMs <= 0L) bufferingSinceElapsedMs = nowElapsedMs
            (nowElapsedMs - bufferingSinceElapsedMs).coerceAtLeast(0L)
        } else {
            bufferingSinceElapsedMs = 0L
            0L
        }
        val playbackState = resolveSessionPlaybackState(state, engineActuallyPlaying, bufferingElapsedMs)
        // Legacy stock-Android broadcasts KWGT/Tasker/Zooper-style widgets
        // still listen for. Sent even when the OEM media stack is broken
        // (session == null) so the fallback path keeps working.
        broadcastLegacyState(state)
        val session = mediaSession ?: return
        if (state.isPlaying && !session.isActive) {
            runCatching { session.isActive = true }
        }
        updateMediaSessionVolumeRouting(state.isCasting, state.appVolume)
        publishSessionQueue(session, state)
        val isLiked = track != null && trackLikeController.isLiked(track)
        val rawArt = artworkBitmap?.takeIf { !it.isRecycled }
        val artContentUriStr = artworkContentUri?.toString().orEmpty()
        val livePosMs = if (state.isPlaying && !state.isCasting) {
            musicPlayer.currentPositionMs()
        } else {
            state.positionMs
        }.coerceAtLeast(0L)
        val signature = buildString {
            append(track?.title).append('|')
            append(track?.artist).append('|')
            append(track?.album).append('|')
            append(state.durationMs).append('|')
            append(playbackState).append('|')
            append(state.shuffleEnabled).append('|')
            append(state.repeatMode).append('|')
            append(state.isCasting).append('|')
            append(state.appVolume).append('|')
            append(artworkUrl).append('|')
            append(System.identityHashCode(rawArt)).append('|')
            append(artContentUriStr).append('|')
            append(isLiked)
            if (playbackState != PlaybackStateCompat.STATE_PLAYING) append("|pos=").append(livePosMs)
        }
        if (!force && signature == systemStateSignature) return

        // Build a compact, immutable 320px bitmap for MediaSession metadata so
        // Bluetooth AVRCP (Tesla / car head units) receives cover art reliably
        // without risking TransactionTooLargeException across Binder IPC.
        val sessionArt: Bitmap? = rawArt?.let { src ->
            val limit = sessionArtworkLimitPx.coerceAtMost(320)
            val scaled = if (src.width > limit || src.height > limit) {
                val scale = limit.toFloat() / maxOf(src.width, src.height)
                Bitmap.createScaledBitmap(
                    src,
                    (src.width * scale).toInt().coerceAtLeast(1),
                    (src.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else src
            if (scaled.isMutable) {
                runCatching { scaled.copy(scaled.config ?: Bitmap.Config.ARGB_8888, false) }.getOrDefault(scaled)
            } else scaled
        }

        // Isolate setMetadata and setPlaybackState into separate runCatching blocks
        // so an OEM artwork IPC hiccup NEVER drops playback state / control sync.
        val metadataOk = runCatching {
            session.setMetadata(
                MediaMetadataCompat.Builder()
                    // Unique per track: the OriginOS music card ignores a new
                    // track whose media id is the same as the one before.
                    .putString(
                        MediaMetadataCompat.METADATA_KEY_MEDIA_ID,
                        track?.let { OriginOsMusicCard.mediaIdOf(state.currentIndex, it) } ?: state.currentIndex.toString(),
                    )
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, track?.title.orEmpty())
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, track?.artist.orEmpty())
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ARTIST, track?.artist.orEmpty())
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, track?.album.orEmpty())
                    .apply {
                        // Publish ONLY a real FileProvider content:// URI (granted to
                        // Bluetooth / SystemUI / Android Auto) in *_URI keys so AVRCP
                        // BIP (Tesla) can fetch it directly; never emit raw https://
                        // URLs that Bluetooth rejects and uses to hide the embedded art.
                        if (artContentUriStr.isNotBlank()) {
                            putString(MediaMetadataCompat.METADATA_KEY_ART_URI, artContentUriStr)
                            putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, artContentUriStr)
                            putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI, artContentUriStr)
                        }
                    }
                    .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, state.durationMs)
                    .putRating(MediaMetadataCompat.METADATA_KEY_RATING, RatingCompat.newHeartRating(isLiked))
                    .putLong(OriginOsMusicCard.KEY_SUPPORT_EVENT, OriginOsMusicCard.SUPPORTED_EVENTS)
                    .putLong(
                        OriginOsMusicCard.KEY_LOOP_MODE,
                        OriginOsMusicCard.loopModeOf(state.shuffleEnabled, state.repeatMode).toLong(),
                    )
                    .apply {
                        if (sessionArt != null) {
                            // METADATA_KEY_ART is checked FIRST by Android Bluetooth AVRCP;
                            // ALBUM_ART and DISPLAY_ICON cover car displays and SystemUI.
                            putBitmap(MediaMetadataCompat.METADATA_KEY_ART, sessionArt)
                            putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, sessionArt)
                            putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, sessionArt)
                        }
                    }
                    .build(),
            )
            true
        }.onFailure { error ->
            android.util.Log.w("MusicPlaybackService", "Media session metadata publish failed", error)
        }.getOrDefault(false)

        val playbackSpeed = if (playbackState == PlaybackStateCompat.STATE_PLAYING) state.speed else 0f
        val stateOk = runCatching {
            session.setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setActions(
                        PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                            PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SEEK_TO or
                            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                            PlaybackStateCompat.ACTION_FAST_FORWARD or PlaybackStateCompat.ACTION_REWIND or
                            PlaybackStateCompat.ACTION_SKIP_TO_QUEUE_ITEM or PlaybackStateCompat.ACTION_STOP or
                            PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH or
                            PlaybackStateCompat.ACTION_SET_SHUFFLE_MODE or PlaybackStateCompat.ACTION_SET_REPEAT_MODE or
                            PlaybackStateCompat.ACTION_SET_RATING,
                    )
                    .apply {
                        // Android 13+ takes the two outer buttons from session custom actions.
                        // Places Favorite on the far left and Repeat on the far right (replacing Shuffle).
                        if (track != null) {
                            val customActions = NotificationRepeatAction.buildCustomLayout(isLiked, state.repeatMode)
                            for (ca in customActions) {
                                addCustomAction(ca.action, ca.name, ca.iconRes)
                            }
                        }
                    }
                    .setActiveQueueItemId(state.currentIndex.toLong())
                    .setBufferedPosition(state.bufferedPositionMs)
                    .setState(playbackState, livePosMs, playbackSpeed)
                    .build(),
            )
            session.setShuffleMode(
                if (state.shuffleEnabled) PlaybackStateCompat.SHUFFLE_MODE_ALL
                else PlaybackStateCompat.SHUFFLE_MODE_NONE,
            )
            session.setRepeatMode(
                when (state.repeatMode) {
                    androidx.media3.common.Player.REPEAT_MODE_ONE -> PlaybackStateCompat.REPEAT_MODE_ONE
                    androidx.media3.common.Player.REPEAT_MODE_ALL -> PlaybackStateCompat.REPEAT_MODE_ALL
                    else -> PlaybackStateCompat.REPEAT_MODE_NONE
                },
            )
            true
        }.onFailure { error ->
            android.util.Log.w("MusicPlaybackService", "Media session playback state publish failed", error)
        }.getOrDefault(false)

        if (stateOk) {
            lastSessionPlaybackState = playbackState
            lastSessionPositionMs = livePosMs
            lastSessionElapsedMs = SystemClock.elapsedRealtime()
            lastSessionSpeed = playbackSpeed
        }
        // Only advance the dedup signature when both IPC calls succeeded so a
        // transient binder failure retries cleanly on the next tick.
        if (metadataOk && stateOk) {
            systemStateSignature = signature
        }
    }


internal fun MusicPlaybackService.updateMediaSessionVolumeRouting(isCasting: Boolean, appVolume: Float) {
        val session = mediaSession ?: return
        if (isCasting) {
            val maxVolume = 100
            val current = (appVolume * maxVolume).toInt().coerceIn(0, maxVolume)
            val existing = castVolumeProvider
            if (existing != null) {
                existing.currentVolume = current
            } else {
                val newProvider = object : VolumeProviderCompat(
                    VOLUME_CONTROL_ABSOLUTE,
                    maxVolume,
                    current,
                ) {
                    override fun onSetVolumeTo(volume: Int) {
                        val target = volume.toFloat() / maxVolume
                        musicPlayer.setAppVolume(target)
                    }

                    override fun onAdjustVolume(direction: Int) {
                        val step = when (direction) {
                            android.media.AudioManager.ADJUST_RAISE -> 0.05f
                            android.media.AudioManager.ADJUST_LOWER -> -0.05f
                            else -> 0f
                        }
                        if (step != 0f) {
                            val currentVol = musicPlayer.state.value.appVolume
                            musicPlayer.setAppVolume((currentVol + step).coerceIn(0f, 1f))
                        }
                    }
                }
                castVolumeProvider = newProvider
                session.setPlaybackToRemote(newProvider)
            }
        } else {
            if (castVolumeProvider != null) {
                castVolumeProvider = null
                session.setPlaybackToLocal(android.media.AudioManager.STREAM_MUSIC)
            }
        }
    }

internal fun MusicPlaybackService.publishSessionQueue(session: MediaSessionCompat, state: MusicPlayerState) {
        val signature = state.queue.joinToString(separator = "|") {
            "${it.videoId.orEmpty()}:${it.title}:${it.artist}"
        }
        if (signature == sessionQueueSignature) return
        sessionQueueSignature = signature
        val start = (state.currentIndex - MAX_CAR_QUEUE_BEFORE_CURRENT).coerceAtLeast(0)
        val end = (start + MAX_CAR_QUEUE_ITEMS).coerceAtMost(state.queue.size)
        val queue = (start until end).map { index ->
            val track = state.queue[index]
            MediaSessionCompat.QueueItem(
                MediaDescriptionCompat.Builder()
                    .setMediaId("queue:$index")
                    .setTitle(track.title)
                    .setSubtitle(track.artist)
                    .setDescription(track.album)
                    .build(),
                index.toLong(),
            )
        }
        runCatching {
            session.setQueue(queue)
            session.setQueueTitle(state.sourceLabel)
        }.onFailure { error ->
            android.util.Log.w("MusicPlaybackService", "Media session queue publish failed", error)
        }
    }

internal suspend fun MusicPlaybackService.loadWavePlaylistShortcuts(): List<WavePlaylistShortcut> =
        withContext(Dispatchers.IO) {
            val playlists = try {
                playlistRepository.getAll()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.w("MusicPlaybackService", "Wave playlist shortcuts unavailable", error)
                emptyList()
            }
            playlists
                .asSequence()
                .filter { playlist ->
                    playlist.mode != LIKED_SONGS_MODE &&
                        playlist.title.isNotBlank() &&
                        (playlist.tracks.isNotEmpty() || (playlist.remoteTrackCount ?: 0) > 0)
                }
                .sortedWith(
                    compareByDescending<SavedPlaylist> { it.isPinned }
                        .thenByDescending { it.createdAtMillis },
                )
                .take(MAX_WAVE_USER_PLAYLISTS)
                .map { playlist ->
                    WavePlaylistShortcut(
                        id = WaveWidgetActions.PLAYLIST_USER_PREFIX + playlist.id,
                        title = playlist.title.trim(),
                    )
                }
                .toList()
        }

    /**
     * The service's main collector deliberately drops ordinary playing-position
     * ticks. Watch the unfiltered stream only for a real discontinuity so a
     * seek can reset the Wave widget's extrapolation anchor without restoring
     * the high-frequency widget work that collector avoids.
     */
internal fun MusicPlaybackService.detectWaveSeek(state: MusicPlayerState) {
        val nowMs = SystemClock.elapsedRealtime()
        val previous = lastWaveObservedState
        if (
            previous != null &&
            previous.current == state.current &&
            previous.current != null &&
            previous.isPlaying &&
            state.isPlaying
        ) {
            val elapsedMs = (nowMs - lastWaveObservedAtMs).coerceAtLeast(0L)
            val expectedAdvanceMs = (elapsedMs * previous.speed.coerceAtLeast(0f)).toLong()
            val actualAdvanceMs = state.positionMs - previous.positionMs
            if (abs(actualAdvanceMs - expectedAdvanceMs) >= WAVE_SEEK_DISCONTINUITY_MS) {
                publishSystemState(state, force = true)
                publishWaveWidget(state, force = true)
            }
        }
        lastWaveObservedState = state
        lastWaveObservedAtMs = nowMs
    }

internal fun MusicPlaybackService.publishWaveWidget(state: MusicPlayerState, force: Boolean = false) {
        val track = state.current
        val isLiked = track?.let(trackLikeController::isLiked) == true
        val shortcuts = wavePlaylistShortcuts
        val resolvedArtworkUri = artworkUrl ?: track?.artworkUrl
        val bitmap = artworkBitmap
        val signature = buildString {
            append(track).append('|')
            append(state.queue.hashCode()).append('|')
            append(state.currentIndex).append('|')
            append(state.isPlaying).append('|')
            append(state.positionMs).append('|')
            append(state.durationMs).append('|')
            append(state.shuffleEnabled).append('|')
            append(state.repeatMode).append('|')
            append(isLiked).append('|')
            append(resolvedArtworkUri).append('|')
            append(bitmap?.let { System.identityHashCode(it) } ?: 0).append('|')
            append(shortcuts.hashCode())
        }
        if (!force && signature == waveWidgetSignature) return
        waveWidgetSignature = signature
        scope.launch {
            WaveWidgetUpdater.publish(
                context = this@publishWaveWidget,
                playerState = state,
                isLiked = isLiked,
                artworkUri = resolvedArtworkUri,
                bitmap = bitmap,
                playlists = shortcuts,
            )
        }
    }
