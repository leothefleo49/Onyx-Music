package com.lastwave.app.playback

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.lastwave.app.data.local.musicHapticsConfig
import com.lastwave.app.data.lyrics.LyricLine
import com.lastwave.app.data.lyrics.LyricsResult
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import android.media.MediaCodecList
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.ts.AdtsExtractor
import com.lastwave.app.R
import com.lastwave.app.data.download.Fmp4IndexBuilder
import com.lastwave.app.data.plugin.SegmentedMpdBuilder
import coil.imageLoader
import coil.request.ImageRequest
import com.lastwave.app.data.discover.DiscoverRepository
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import com.lastwave.app.data.local.MiscSettings
import com.lastwave.app.data.local.CacheStoragePolicy
import com.lastwave.app.data.local.AdaptiveCacheEvictor
import com.lastwave.app.data.local.EqualizerPreferences
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.data.local.db.DownloadedTrackEntity
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.ConfirmedUnplayableMediaException
import com.lastwave.app.data.music.YouTubeAudioStream
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.data.music.YOUTUBE_WEB_USER_AGENT
import com.lastwave.app.data.lossless.LosslessAudioStream
import com.lastwave.app.data.lossless.LosslessMusicApi
import com.lastwave.app.data.network.NetworkMonitor
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.plugin.ModuleDrmFactory
import com.lastwave.app.data.plugin.SegmentedDashBridge
import com.lastwave.app.data.plugin.stableCacheKey
import com.lastwave.app.data.recommend.RecommendationRepository
import com.lastwave.app.data.ytmusic.YtMusicAuthManager
import com.lastwave.app.playback.resolve.MetadataLog
import com.lastwave.app.playback.resolve.PlaybackStartupLog
import com.lastwave.app.playback.resolve.StreamCache
import com.lastwave.app.playback.resolve.StreamResolveCoordinator
import com.lastwave.app.playback.resolve.TrackIdentity
import com.lastwave.app.playback.resolve.playbackIdentity
import com.lastwave.app.playback.resolve.toYouTubeAudioStream
import com.lastwave.app.playback.usb.UsbExclusivePrefs
import com.lastwave.app.widget.WidgetUpdater
import kotlinx.coroutines.flow.first
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.isActive
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random


/**
 * Finds [track] in [queue] so "Play" on a row / menu entry that is already in
 * the active queue can jump to it instead of replacing the queue with a new
 * single-track radio session. Matches by video id, local/direct URL, full
 * title+artist credits, or title + primary artist (rows often carry only the
 * primary credit while queue entries list every featured artist).
 *
 * Pure and side-effect free so it can be unit tested without a player.
 */
internal fun findQueueIndexForTrack(queue: List<PlayableTrack>, track: PlayableTrack): Int {
    if (queue.isEmpty()) return -1
    val wantedVideoId = track.videoId?.takeIf { it.isNotBlank() }
    if (wantedVideoId != null) {
        val byVideo = queue.indexOfFirst { it.videoId == wantedVideoId }
        if (byVideo >= 0) return byVideo
    }
    val wantedUrl = track.playbackUrl?.takeIf { it.isNotBlank() }
    if (wantedUrl != null) {
        val byUrl = queue.indexOfFirst { it.playbackUrl == wantedUrl }
        if (byUrl >= 0) return byUrl
    }
    val wantedTitle = com.lastwave.app.data.music.TextMatch.normalize(track.title)
    if (wantedTitle.isBlank()) return -1
    val wantedArtist = com.lastwave.app.data.music.TextMatch.normalize(track.artist)
    val wantedPrimary = com.lastwave.app.data.music.TextMatch.normalize(
        com.lastwave.app.data.download.downloadPrimaryArtist(track.artist),
    )
    val exact = queue.indexOfFirst { candidate ->
        wantedArtist.isNotBlank() &&
            com.lastwave.app.data.music.TextMatch.normalize(candidate.title) == wantedTitle &&
            com.lastwave.app.data.music.TextMatch.normalize(candidate.artist) == wantedArtist
    }
    if (exact >= 0) return exact
    if (wantedArtist.isBlank() && wantedPrimary.isBlank()) return -1
    return queue.indexOfFirst { candidate ->
        if (com.lastwave.app.data.music.TextMatch.normalize(candidate.title) != wantedTitle) return@indexOfFirst false
        val candidateFull = com.lastwave.app.data.music.TextMatch.normalize(candidate.artist)
        val candidatePrimary = com.lastwave.app.data.music.TextMatch.normalize(
            com.lastwave.app.data.download.downloadPrimaryArtist(candidate.artist),
        )
        (wantedPrimary.isNotBlank() && candidatePrimary == wantedPrimary) ||
            (wantedArtist.isNotBlank() && candidateFull == wantedArtist) ||
            (wantedPrimary.isNotBlank() && candidateFull == wantedPrimary)
    }
}

    @MainThread
internal fun MusicPlayer.currentPlayOrder(target: Player = player): List<Int> {
        val timeline = target.currentTimeline
        if (timeline.isEmpty) return emptyList()
        val order = ArrayList<Int>(target.mediaItemCount)
        var cursor = timeline.getFirstWindowIndex(target.shuffleModeEnabled)
        while (cursor != C.INDEX_UNSET && order.size < target.mediaItemCount) {
            order.add(cursor)
            cursor = timeline.getNextWindowIndex(cursor, Player.REPEAT_MODE_OFF, target.shuffleModeEnabled)
        }
        return order
    }

    /**
     * Appends auto-added songs (radio / discover) after everything already
     * queued. With shuffle on, ExoPlayer would scatter them at random spots of
     * the shuffle order, including before the current song, so they either
     * never play or push unplayed queue songs behind them; here they always
     * follow the last song still waiting to be played.
     */
    @MainThread
internal fun MusicPlayer.appendToQueueEnd(items: List<MediaItem>) {
        if (items.isEmpty()) return
        val count = player.mediaItemCount
        val order = if (player.shuffleModeEnabled) currentPlayOrder() else emptyList()
        player.addMediaItems(items)
        if (player.shuffleModeEnabled && order.size == count) {
            val added = (count until player.mediaItemCount).toList()
            runCatching {
                player.setShuffleOrder(DefaultShuffleOrder((order + added).toIntArray(), Random.nextLong()))
            }
        }
    }

    /**
     * Under shuffle, an inserted timeline item lands at a random permutation
     * spot â€” "Play next" wouldn't play next and "Add to queue" wouldn't play
     * last. Splice [index] into the live shuffle permutation instead:
     * [last] = false puts it directly after the current track, true appends
     * it at the end of the play order. Main thread only.
     */
    @MainThread
internal fun MusicPlayer.placeInsertedIndexInShuffleOrder(
    index: Int,
    last: Boolean,
    afterQueueIndex: Int? = null,
) {
        if (!player.shuffleModeEnabled) return
        val timeline = player.currentTimeline
        if (timeline.isEmpty || index !in 0 until player.mediaItemCount) return
        val order = mutableListOf<Int>()
        var cursor = timeline.getFirstWindowIndex(true)
        var guard = 0
        while (cursor != C.INDEX_UNSET && guard++ < player.mediaItemCount + 1) {
            order.add(cursor)
            cursor = timeline.getNextWindowIndex(cursor, Player.REPEAT_MODE_OFF, true)
        }
        if (index !in order) return
        order.remove(index)
        val currentIndex = player.currentMediaItemIndex
        val anchor = afterQueueIndex ?: currentIndex
        val anchorPos = order.indexOf(anchor)
        if (last || anchorPos == -1) {
            order.add(index)
        } else {
            val at = (anchorPos + 1).coerceIn(0, order.size)
            order.add(at, index)
        }
        player.setShuffleOrder(DefaultShuffleOrder(order.toIntArray(), Random.nextLong()))
    }

    /**
     * In ExoPlayer, replaceMediaItem() internally removes and re-inserts the
     * item into ShuffleOrder at a completely random position (using
     * DefaultShuffleOrder.cloneAndInsert). This scrambles the upcoming order,
     * causes the current track to be placed into the future and repeat, or
     * changes which track plays next. Preserve the exact active permutation.
     */
    @MainThread
internal fun MusicPlayer.replaceMediaItemPreservingShuffle(index: Int, mediaItem: MediaItem) {
        if (index !in 0 until player.mediaItemCount) return
        if (!player.shuffleModeEnabled || player.currentTimeline.isEmpty) {
            player.replaceMediaItem(index, mediaItem)
        } else {
            val timeline = player.currentTimeline
            val count = player.mediaItemCount
            val order = mutableListOf<Int>()
            var cursor = timeline.getFirstWindowIndex(true)
            var guard = 0
            while (cursor != C.INDEX_UNSET && guard++ < count + 1) {
                order.add(cursor)
                cursor = timeline.getNextWindowIndex(cursor, Player.REPEAT_MODE_OFF, true)
            }
            player.replaceMediaItem(index, mediaItem)
            if (order.size == count && index in order) {
                runCatching {
                    player.setShuffleOrder(DefaultShuffleOrder(order.toIntArray(), Random.nextLong()))
                }
            }
        }
        // Use currentStandby() (never secondaryPlayer directly: after a deck swap,
        // secondaryPlayer IS the active player, so touching it here scrambled the
        // live player's shuffle order!).
        val standby = currentStandby()
        if (standby != null && standby !== player && crossfadeStandbyArmed && index in 0 until standby.mediaItemCount) {
            if (!standby.shuffleModeEnabled || standby.currentTimeline.isEmpty) {
                standby.replaceMediaItem(index, mediaItem)
            } else {
                val stOrder = currentPlayOrder(standby)
                standby.replaceMediaItem(index, mediaItem)
                if (stOrder.size == standby.mediaItemCount && index in stOrder) {
                    runCatching {
                        standby.setShuffleOrder(DefaultShuffleOrder(stOrder.toIntArray(), Random.nextLong()))
                    }
                }
            }
        }
    }

/**
 * Shuffled [indices] with songs not yet played this queue session first.
 * A plain random pick ignored history, so users heard the same songs again
 * and never reached the rest of the playlist.
 */
internal fun MusicPlayer.shuffledUnplayedFirst(indices: List<Int>, keyAt: (Int) -> String?): List<Int> {
        val played = playJournal.keys().toHashSet()
        return indices.shuffled().sortedBy { keyAt(it) in played }
    }

/** [wrap] = false stops at the end of the queue (shuffle: no replays) instead
 *  of starting the songs over; manual next keeps wrapping. */
internal fun MusicPlayer.nextQueueIndex(state: MusicPlayerState, wrap: Boolean = true): Int {
        val queue = state.queue
        if (queue.isEmpty()) return C.INDEX_UNSET
        val start = (state.currentIndex + 1).coerceAtLeast(0)
        val ordered = if (state.shuffleEnabled) {
            val played = if (wrap) emptySet() else playJournal.keys().toHashSet()
            shuffledUnplayedFirst(queue.indices.toList()) { queue[it].mediaIdKey() }
                .filter { queue[it].mediaIdKey() !in played }
        } else {
            (start until queue.size) + if (wrap) (0 until start) else emptyList()
        }
        return ordered.firstOrNull { it != state.currentIndex && queue[it].mediaIdKey() !in unavailableMediaIds }
            ?: C.INDEX_UNSET
    }

internal fun MusicPlayer.previousQueueIndex(state: MusicPlayerState, wrap: Boolean = true): Int {
        val queue = state.queue
        if (queue.isEmpty()) return C.INDEX_UNSET
        if (queue.size == 1) return 0
        val start = state.currentIndex - 1
        // Mirror nextQueueIndex(state, wrap = true): if skipping forward at the
        // end of an album/queue wraps to the first track, skipping backward from
        // the first track wraps cleanly to the last track.
        val shouldWrap = wrap || state.repeatMode == Player.REPEAT_MODE_ALL
        val ordered = (start downTo 0) + if (shouldWrap) (queue.lastIndex downTo 0) else emptyList()
        return ordered.firstOrNull { it != state.currentIndex && queue[it].mediaIdKey() !in unavailableMediaIds }
            ?: ordered.firstOrNull { queue[it].mediaIdKey() !in unavailableMediaIds }
            ?: C.INDEX_UNSET
    }

    @MainThread
internal fun MusicPlayer.playPendingQueueItem(index: Int, pendingState: MusicPlayerState) {
        if (index !in pendingState.queue.indices) return
        if (index in 0 until player.mediaItemCount) {
            resolveAndPlayQueueItem(index)
        } else {
            val activeOrder = if (pendingState.shuffleEnabled) {
                currentPlayOrder().takeIf { it.size == pendingState.queue.size }.orEmpty()
            } else emptyList()
            startResolvedQueuePlayback(
                tracks = pendingState.queue,
                selectedIndex = index,
                startPositionMs = 0L,
                sourceLabel = pendingState.sourceLabel,
                endlessDiscover = pendingState.isEndlessQueue,
                startShuffled = pendingState.shuffleEnabled,
                savedShuffleOrder = activeOrder,
                sourcePlaylistId = pendingState.sourcePlaylistId,
            )
        }
    }

    /**
     * Takes over playback of [index] after (re)installing its media source.
     * The loader thread may have already opened its own resolve of this
     * placeholder and started audible playback while the app-level resolve
     * was still in flight: rewinding to zero then replays the intro seconds
     * ("plays a moment then jumps"). Only seek when still at the very start.
     */
    @MainThread
internal fun MusicPlayer.takeOverPlayback(
    index: Int,
    expectedMediaId: String,
    startPositionMs: Long = 0L,
    forceRestart: Boolean = false,
) {
        // A manual/external takeover (including a resume that had to re-resolve
        // its expired stream) gets a fresh grace window so a transient ENDED
        // during the Bluetooth wake-up cannot skip the song.
        if (forceRestart) armResumeGrace(expectedMediaId, startPositionMs.coerceAtLeast(0L))
        val alreadyAudible = player.currentMediaItemIndex == index &&
            player.currentMediaItem?.mediaId == expectedMediaId &&
            (player.isPlaying || player.currentPosition > 1_500L)
        if (forceRestart || startPositionMs <= 0L) {
            val snapshot = _state.value
            com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                action = "track_start",
                detail = "track='${snapshot.current?.title.orEmpty().take(60)}' index=$index start=${startPositionMs.coerceAtLeast(0L)}ms audible=$alreadyAudible",
                result = if (alreadyAudible && !forceRestart) "continued" else "from_start",
            )
        }
        if (!alreadyAudible || forceRestart) {
            val safeStart = startPositionMs.coerceAtLeast(0L)
            if (safeStart > 0L) {
                lastSeekTargetMs = safeStart
                lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
                player.seekTo(index, safeStart)
            } else {
                player.seekToDefaultPosition(index)
            }
        }
        resetRenderWatchdog()
        if (player.playbackState == Player.STATE_IDLE) {
            PlaybackStartupLog.prepareStart()
            player.prepare()
        }
        player.play()
    }

    @MainThread
internal fun MusicPlayer.resolveAndPlayQueueItem(
    index: Int,
    startPositionMs: Long = 0L,
    forceReResolve: Boolean = false,
    allowLocalDownloads: Boolean = true,
    manualNavigation: Boolean = false,
    allowCleanSearch: Boolean = true,
) {
        if (index !in 0 until player.mediaItemCount) {
            playPendingQueueItem(index, _state.value)
            return
        }
        if (manualNavigation) {
            // A user explicitly chose this row. Never let an earlier transient
            // failure mark it permanently unplayable, and never auto-skip away
            // from it on failure: hold it with a retry error instead.
            val targetId = player.getMediaItemAt(index).mediaId
            unavailableMediaIds.remove(targetId)
        }
        cancelCrossfade()
        ensureForegroundService()
        val generation = playRequestGeneration.incrementAndGet()
        playRequest?.cancel()
        cancelStaleResolverWork("queue-item")
        cancelActiveUpgrade()
        preloadJob?.cancel()
        unavailableSkipJob?.cancel()
        unavailableSkipJob = null
        val mediaItem = player.getMediaItemAt(index)
        val originalTrack = mediaItem.toPlayableTrack()
        // Effective override = song / playlist / playlist-only row layers.
        val effectiveAtEntry = effectiveOverrideFor(originalTrack)
        val explicitHandling = effectiveAtEntry.explicitPreference ?: latestPlaybackSettings.explicitHandling
        // No pinned clean id yet: look one up on the network before opening
        // the explicit stream. Only explicit songs with a clean preference pay
        // this extra search; everything else keeps the existing fast path.
        // A manually chosen audio source always wins over clean auto-detection.
        if (allowCleanSearch &&
            originalTrack.isExplicit &&
            !effectiveAtEntry.hasManualAudioSource &&
            explicitHandling != com.lastwave.app.data.local.ExplicitHandling.PLAY_EXPLICIT &&
            effectiveAtEntry.cleanVideoId.isNullOrBlank() &&
            !originalTrack.isLocalTrack()
        ) {
            ensureForegroundService()
            playRequest?.cancel()
            val searchGeneration = playRequestGeneration.incrementAndGet()
            playRequest = applicationScope.launch(Dispatchers.IO) {
                val clean = runCatching {
                    innerTube.findCleanMatch(
                        title = originalTrack.title,
                        artist = originalTrack.artist,
                        expectedDurationMs = originalTrack.durationMs,
                        excludedVideoId = originalTrack.videoId,
                    )
                }.getOrNull()
                withContext(Dispatchers.Main.immediate) {
                    if (searchGeneration != playRequestGeneration.get() ||
                        index !in 0 until player.mediaItemCount
                    ) {
                        return@withContext
                    }
                    if (clean != null) {
                        // Pin the verified clean twin so the next play opens it
                        // directly instead of searching the network again.
                        pinCleanVideoId(originalTrack, clean.videoId)
                        val cleanTrack = originalTrack.copy(
                            videoId = clean.videoId,
                            internalTrackId = clean.videoId,
                            isExplicit = false,
                            playbackUrl = null,
                        )
                        replaceMediaItemPreservingShuffle(index, cleanTrack.toMediaItem())
                        resolveAndPlayQueueItem(
                            index = index,
                            startPositionMs = startPositionMs,
                            forceReResolve = true,
                            allowLocalDownloads = allowLocalDownloads,
                            manualNavigation = manualNavigation,
                            allowCleanSearch = false,
                        )
                    } else if (explicitHandling == com.lastwave.app.data.local.ExplicitHandling.CLEAN_ONLY) {
                        _state.update {
                            it.copy(
                                current = originalTrack,
                                currentIndex = index,
                                isPlaying = false,
                                isBuffering = false,
                                error = "No clean version found for \"${originalTrack.title}\"",
                            )
                        }
                        persistPlaybackSession(immediate = true)
                    } else {
                        resolveAndPlayQueueItem(
                            index = index,
                            startPositionMs = startPositionMs,
                            forceReResolve = forceReResolve,
                            allowLocalDownloads = allowLocalDownloads,
                            manualNavigation = manualNavigation,
                            allowCleanSearch = false,
                        )
                    }
                }
            }
            return
        }
        val track = if (effectiveAtEntry.hasManualAudioSource) originalTrack else applyExplicitPreference(originalTrack)
        if (track == null) {
            _state.update {
                it.copy(
                    current = originalTrack,
                    currentIndex = index,
                    isPlaying = false,
                    isBuffering = false,
                    error = "No clean version found for \"${originalTrack.title}\"",
                )
            }
            persistPlaybackSession(immediate = true)
            return
        }
        PlaybackStartupLog.begin(
            trackId = track.internalTrackId?.takeIf { it.isNotBlank() } ?: track.videoId.orEmpty(),
            youtubeVideoId = track.videoId,
        )
        track.playbackIdentity()?.let { streamResolver.playback.begin(it) }
        val requestedQuality = selectedStreamingQuality(latestPlaybackSettings)
        val rawPrepared = mediaItem.localConfiguration?.customCacheKey?.let(preparedStreams::get)
            ?: preparedStreams.values.firstOrNull { it.url == mediaItem.localConfiguration?.uri?.toString() }
        val profileMismatch = rawPrepared != null &&
            !isStreamAllowedForQuality(rawPrepared, requestedQuality, latestPlaybackSettings)
        val prepared = rawPrepared?.takeUnless { profileMismatch }
            ?: findPreparedStreamFor(track, track.videoId, track.mediaIdKey() in losslessBypassMediaIds)
        val preparedMatches = (prepared?.youtubeCandidate?.videoId?.let { resolvedId ->
            track.videoId.isNullOrBlank() || resolvedId == track.videoId
        } ?: true) && (prepared == null || doesPreparedStreamDescribeTrack(track, prepared))
        if (!preparedMatches && prepared != null) {
            preparedStreams.remove(prepared.cacheKey)
            track.playbackIdentity()?.let { streamResolver.cache.invalidate(it) }
        }
        val isLocal = mediaItem.mediaId.startsWith("local:") || track.isLocalTrack()
        if (forceReResolve && !isLocal) {
            mediaItem.localConfiguration?.customCacheKey?.let(preparedStreams::remove)
            prepared?.let { preparedStreams.remove(it.cacheKey) }
            track.playbackIdentity()?.let { streamResolver.cache.invalidate(it) }
            track.videoId?.let { innerTube.invalidateCache(it) }
        }
        val hasNonPlaceholderUri = mediaItem.localConfiguration?.uri?.scheme?.let { it != "lastwave" } == true
        val isAlreadyResolved = if (isLocal) {
            // A truncated local file must be replaced by a streamed copy when
            // the queue decides the tail was cut. Plain seeks still reuse it.
            hasNonPlaceholderUri && !(forceReResolve && !allowLocalDownloads)
        } else {
            !forceReResolve && hasNonPlaceholderUri && !profileMismatch && (prepared != null && !prepared.isExpired())
        }
        if (preparedMatches && isAlreadyResolved) {
            // Already resolved: publish quality synchronously so the badge is
            // correct from the first frame (no transition may fire for a
            // same-item play to republish it later). The stream is also staged,
            // because takeOverPlayback's seek fires the transition reset that
            // clears these very fields.
            prepared?.let { stream ->
                stagePendingQuality(mediaItem.mediaId, stream)
                stagePendingQuality(track.mediaIdKey(), stream)
                track.videoId?.let { stagePendingQuality(it, stream) }
                publishResolvedQuality(stream, expectedMediaId = mediaItem.mediaId)
            }
            PlaybackStartupLog.cacheLookupStart()
            PlaybackStartupLog.cacheLookupEnd(hit = true)
            takeOverPlayback(index, mediaItem.mediaId, startPositionMs, forceRestart = manualNavigation)
            val playing = prepared
            scheduleStartupFollowUp { preloadNextQueueItem(index) }
            if (playing != null && !playing.isLossless && playing.audioCodec != "DOLBY ATMOS") {
                scheduleQualityUpgrade(
                    track = track,
                    expectedMediaId = mediaItem.mediaId,
                    generation = generation,
                    currentStream = playing,
                )
            }
            if (playing != null) {
                scheduleBeatVerification(
                    track = track,
                    resolved = playing,
                    activeVideoId = playing.youtubeCandidate?.videoId ?: track.videoId.orEmpty(),
                    generation = generation,
                )
            }
            return
        }

        // A manual skip/tap on an unresolved item used to leave the OLD song
        // audibly playing while the new track resolved, with ExoPlayer's old
        // duration/position still driving the seek bar. Silence the old item
        // immediately; the new track starts at 0:00 as soon as it is ready.
        if (playerDelegate.isInitialized() &&
            player.currentMediaItemIndex != index &&
            (player.isPlaying || player.playWhenReady)
        ) {
            runCatching { player.pause() }
        }
        val expectedMediaId = mediaItem.mediaId
        val targetStartPos = startPositionMs.coerceAtLeast(0L)
        resetPlayhead(targetStartPos, track.playheadKey())
        resetRenderWatchdog()
        resolvingMediaIds[expectedMediaId] = generation
        // Screen-off continuity: do NOT player.pause() here. Pausing drops
        // ExoPlayer's WAKE_MODE_NETWORK wake/wifi lock and lets refresh()
        // flip state to not-playing, which releases the service WifiLock â€”
        // then a locked-screen resolve stalls until unlock. The placeholder
        // at [index] has no audible output yet, and when jumping from a
        // different playing index keeping playback running avoids a silent
        // gap; the seek below cuts over once the lossless-first stream is
        // ready.
        _state.update {
            it.copy(
                current = track,
                currentIndex = index,
                positionMs = targetStartPos,
                bufferedPositionMs = 0L,
                durationMs = track.durationMs ?: findKnownDuration(track) ?: 0L,
                isPlaying = true,
                isBuffering = true,
                error = null,
                playlistEnded = false,
                // New track owns its badge: clear quality so the pill never
                // shows the previous song's format, and never lets a stale
                // explicit badge shield a generic publish via the
                // same-track guard in publishResolvedQuality.
                audioCodec = null,
                bitrateKbps = null,
                isLossless = false,
                bitDepth = null,
                samplingRateKHz = null,
            )
        }
        decodedSampleRateHz = 0
        playRequest = applicationScope.launch(Dispatchers.IO) {
            try {
                val resolved = resolveTrackAudioStreamWithRetry(
                    track = track,
                    videoId = track.videoId,
                    allowLossless = expectedMediaId !in losslessBypassMediaIds,
                    allowLocalDownloads = allowLocalDownloads,
                )
                currentCoroutineContext().ensureActive()
                withContext(Dispatchers.Main.immediate) {
                    if (generation != playRequestGeneration.get() ||
                        index !in 0 until player.mediaItemCount ||
                        player.getMediaItemAt(index).mediaId != expectedMediaId
                    ) {
                        return@withContext
                    }
                    registerPreparedStream(resolved)
                    // Staged so the transition reset fired by takeOverPlayback's
                    // seek hands the resolved depth straight back instead of
                    // blanking the pill.
                    val learnedVideoId = resolved.youtubeCandidate?.videoId?.takeIf { it.isNotBlank() }
                    val identifiedTrack = if (learnedVideoId != null &&
                        (track.videoId.isNullOrBlank() || track.videoId == resolved.rematchedFromVideoId)
                    ) {
                        track.copy(videoId = learnedVideoId, internalTrackId = learnedVideoId)
                    } else {
                        track
                    }
                    stagePendingQuality(expectedMediaId, resolved)
                    stagePendingQuality(identifiedTrack.mediaIdKey(), resolved)
                    identifiedTrack.videoId?.let { stagePendingQuality(it, resolved) }
                    publishResolvedQuality(resolved, expectedMediaId = expectedMediaId)
                    applyDacRoutingFor(resolved)
                    logStreamEvent("queue-prepare", resolved, retry = 0)
                    cacheCurrentTrackStream(resolved)
                    learnQueueVideoId(index, track, learnedVideoId, resolved.rematchedFromVideoId)
                    val updatedItem = identifiedTrack.toMediaItem(resolved)
                    replaceMediaItemPreservingShuffle(index, updatedItem)
                    takeOverPlayback(index, updatedItem.mediaId, targetStartPos, forceRestart = manualNavigation)
                    enrichUpcomingQueue(index)
                    if (!resolved.isLossless && resolved.audioCodec != "DOLBY ATMOS") {
                        scheduleQualityUpgrade(
                            track = identifiedTrack,
                            expectedMediaId = updatedItem.mediaId,
                            generation = generation,
                            currentStream = resolved,
                        )
                    }
                    if (resolved.youtubeCandidate == null && !identifiedTrack.videoId.isNullOrBlank()) {
                        healPoisonedTrackVideoIdInBackground(index, identifiedTrack, generation)
                    }
                    scheduleBeatVerification(
                        track = identifiedTrack,
                        resolved = resolved,
                        activeVideoId = learnedVideoId ?: identifiedTrack.videoId.orEmpty(),
                        generation = generation,
                    )
                    scheduleStartupFollowUp {
                        preloadNextQueueItem(index)
                        scheduleDeferredRecommendations()
                    }
                }
            } catch (error: Throwable) {
                if (error is CancellationException &&
                    (error !is com.lastwave.app.playback.resolve.StaleResolveException ||
                        !currentCoroutineContext().isActive ||
                        generation != playRequestGeneration.get())
                ) {
                    throw error
                }
                logResolutionFailure(track, "queue-resolve", 0, error)
                if (expectedMediaId !in losslessBypassMediaIds) {
                    losslessBypassMediaIds += expectedMediaId
                    val ytFallback = try {
                        resolveYoutubeTrackAudioStream(track, track.videoId)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Throwable) {
                        null
                    }
                    if (ytFallback != null && generation == playRequestGeneration.get()) {
                        withContext(Dispatchers.Main.immediate) {
                            if (generation != playRequestGeneration.get() ||
                                index !in 0 until player.mediaItemCount ||
                                player.getMediaItemAt(index).mediaId != expectedMediaId
                            ) {
                                return@withContext
                            }
                            val fallbackVideoId = ytFallback.youtubeCandidate?.videoId?.takeIf { it.isNotBlank() }
                            val identifiedFallback = if (fallbackVideoId != null &&
                                (track.videoId.isNullOrBlank() || track.videoId == ytFallback.rematchedFromVideoId)
                            ) {
                                track.copy(videoId = fallbackVideoId, internalTrackId = fallbackVideoId)
                            } else {
                                track
                            }
                            registerPreparedStream(ytFallback)
                            stagePendingQuality(expectedMediaId, ytFallback)
                            stagePendingQuality(identifiedFallback.mediaIdKey(), ytFallback)
                            identifiedFallback.videoId?.let { stagePendingQuality(it, ytFallback) }
                            publishResolvedQuality(ytFallback, expectedMediaId = expectedMediaId)
                            applyDacRoutingFor(ytFallback)
                            logStreamEvent("queue-prepare-yt-fallback", ytFallback, retry = 0)
                            cacheCurrentTrackStream(ytFallback)
                            learnQueueVideoId(index, track, fallbackVideoId, ytFallback.rematchedFromVideoId)
                            val fallbackItem = identifiedFallback.toMediaItem(ytFallback)
                            replaceMediaItemPreservingShuffle(index, fallbackItem)
                            takeOverPlayback(index, fallbackItem.mediaId, targetStartPos, forceRestart = manualNavigation)
                            enrichUpcomingQueue(index)
                            scheduleDeferredRecommendations()
                            preloadNextQueueItem(index)
                            scheduleBeatVerification(
                                track = identifiedFallback,
                                resolved = ytFallback,
                                activeVideoId = fallbackVideoId ?: identifiedFallback.videoId.orEmpty(),
                                generation = generation,
                            )
                            scheduleQualityUpgrade(
                                track = identifiedFallback,
                                expectedMediaId = fallbackItem.mediaId,
                                generation = generation,
                                currentStream = ytFallback,
                            )
                        }
                        return@launch
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    if (generation == playRequestGeneration.get()) {
                        // This item is audibly playing right now (TTL refresh or
                        // a mid-song re-resolve): a failed re-resolve must not
                        // stop or skip it. Hand it to the keep-alive loop, which
                        // restores the stream in place.
                        val aliveHere = playerDelegate.isInitialized() &&
                            player.isPlaying &&
                            player.currentMediaItemIndex == index &&
                            player.currentMediaItem?.mediaId == expectedMediaId
                        if (aliveHere) {
                            startPlaybackRecoveryLoop(
                                failedIndex = index,
                                failedMediaId = expectedMediaId,
                                track = track,
                                videoId = track.videoId,
                                generation = generation,
                                resumePositionMs = player.currentPosition.coerceAtLeast(0L),
                                failedLosslessStream = false,
                                rejectedUrl = null,
                            )
                            return@withContext
                        }
                        _state.update {
                            it.copy(
                                isPlaying = false,
                                isBuffering = false,
                                error = error.message ?: "Unable to resolve audio",
                            )
                        }
                        scheduleUnavailableMediaSkip(index, expectedMediaId, generation, error, allowAutoSkip = !manualNavigation, exhausted = true)
                    }
                }
            } finally {
                resolvingMediaIds.remove(expectedMediaId, generation)
            }
        }
    }

internal fun MusicPlayer.cancelActiveUpgrade() {
        activeUpgradeJob?.cancel()
        activeUpgradeJob = null
        activeUpgradeMediaId = null
        activeUpgradeTargetQuality = null
        activeUpgradeDeferred?.cancel()
        activeUpgradeDeferred = null
    }

internal fun MusicPlayer.cancelPendingPlaybackResolution() {
        playRequestGeneration.incrementAndGet()
        playRequest?.cancel()
        playRequest = null
        playbackRecoveryJob?.cancel()
        playbackRecoveryJob = null
        cancelStaleResolverWork("playback-cancelled")
        cancelActiveUpgrade()
        preloadJob?.cancel()
        preloadJob = null
        currentTrackCacheJob?.cancel()
        currentTrackCacheJob = null
        unavailableSkipJob?.cancel()
        unavailableSkipJob = null
    }

    /**
     * Drops every in-flight YouTube resolve except the one the caller is
     * about to start. Shared [resolutionRequests] live on [applicationScope],
     * so cancelling [playRequest] alone used to let them finish and publish.
     */
internal fun MusicPlayer.cancelStaleResolverWork(reason: String) {
        startupFallbackJob?.cancel()
        startupFallbackJob = null
        streamResolver.cancelAll(reason)
        resolutionRequests.values.forEach { it.second.cancel() }
        resolutionRequests.clear()
        queueEnrichmentJob?.cancel()
        queueEnrichmentJob = null
        startupFollowUp = null
    }

internal fun MusicPlayer.scheduleStartupFollowUp(block: () -> Unit) {
        startupFollowUp = block
    }

internal fun MusicPlayer.runStartupFollowUp() {
        val block = startupFollowUp ?: return
        startupFollowUp = null
        block()
    }

