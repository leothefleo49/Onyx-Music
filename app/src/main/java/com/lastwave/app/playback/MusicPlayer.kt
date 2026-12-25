package com.lastwave.app.playback

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Network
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
import kotlinx.coroutines.sync.withPermit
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
import androidx.media3.extractor.Extractor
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
import com.lastwave.app.data.local.PreviousNavigationMode
import com.lastwave.app.data.local.HiResStart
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
import com.lastwave.app.data.lossless.AddonTrackMatched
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
import com.lastwave.app.playback.resolve.PrefetchItem
import com.lastwave.app.playback.resolve.PrefetchResolver
import com.lastwave.app.playback.resolve.StreamCache
import com.lastwave.app.playback.resolve.StreamResolveCoordinator
import com.lastwave.app.playback.resolve.TrackIdentity
import com.lastwave.app.playback.resolve.playbackIdentity
import com.lastwave.app.playback.resolve.toStreamCache
import com.lastwave.app.playback.resolve.toYouTubeAudioStream
import com.lastwave.app.data.music.meetsBitrateLimit
import com.lastwave.app.data.music.racePlaybackCandidates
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.isActive
import java.io.EOFException
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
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
 * Process-wide native ExoPlayer engine. A foreground service publishes its
 * platform MediaSession/notification while this object owns the actual
 * queue, ensuring the app UI and system controls always operate on the same
 * player instance.
 */
@OptIn(UnstableApi::class)
@Singleton
class MusicPlayer @Inject constructor(
    @ApplicationContext context: Context,
    internal val http: OkHttpClient,
    internal val innerTube: InnerTubeMusicApi,
    internal val audiusApi: com.lastwave.app.data.music.AudiusApi,
    internal val soundCloudApi: com.lastwave.app.data.download.SoundCloudApi,
    internal val jamendoApi: com.lastwave.app.data.download.JamendoApi,
    internal val internetArchiveApi: com.lastwave.app.data.download.InternetArchiveApi,
    internal val recommendationRepository: RecommendationRepository,
    internal val losslessMusicApi: LosslessMusicApi,
    internal val moduleDrmFactory: ModuleDrmFactory,
    internal val moduleManager: com.lastwave.app.data.plugin.ModuleManager,
    internal val offlineLicense: com.lastwave.app.data.plugin.ModuleOfflineLicense,
    private val segBridge: SegmentedDashBridge,
    internal val settingsPreferences: SettingsPreferences,
    private val trackOverridesRepository: com.lastwave.app.data.local.TrackOverridesRepository,
    internal val equalizerPreferences: EqualizerPreferences,
    private val discoverRepository: DiscoverRepository,
    private val playlistRepository: PlaylistRepository,
    internal val nativeAudioEngine: dagger.Lazy<NativeAudioEngine>,
    internal val audioEffectsEngine: AudioEffectsEngine,
    internal val applicationScope: CoroutineScope,
    internal val downloadedTrackDao: dagger.Lazy<com.lastwave.app.data.local.db.DownloadedTrackDao>,
    private val downloadManager: dagger.Lazy<com.lastwave.app.data.download.TrackDownloadManager>,
    internal val usbDacMonitor: UsbDacMonitor,
    internal val exclusiveUsbOutput: ExclusiveUsbOutput,
    private val songPlayStatsRepository: dagger.Lazy<com.lastwave.app.data.repository.SongPlayStatsRepository>,
    internal val internalDirectOutput: InternalDirectOutput,
    private val podcastProgressStore: com.lastwave.app.data.podcast.PodcastProgressStore,
    /** AutoEQ: started with the player so the saved correction is published before playback. */
    private val autoEqController: com.lastwave.app.data.autoeq.AutoEqController,
    internal val lyricsRepository: dagger.Lazy<com.lastwave.app.data.lyrics.LyricsRepository>,
    private val jamRepository: dagger.Lazy<com.lastwave.app.data.jam.JamRepository>,
    internal val autoMixCoordinator: dagger.Lazy<com.lastwave.app.playback.automix.engine.DualDeckTransportCoordinator>,
    internal val musicHapticsController: com.lastwave.app.playback.haptics.MusicHapticsController,
    private val networkMonitor: NetworkMonitor,
    private val ytMusicAuthManager: YtMusicAuthManager,
    private val loudnessPrefs: LoudnessPrefs,
    internal val previewQueueRepository: dagger.Lazy<com.lastwave.app.data.queue.PreviewQueueRepository>,
    private val headTracker: com.lastwave.app.playback.spatial.HeadTracker,
    internal val iTunesSearchClient: com.lastwave.app.data.network.ITunesSearchClient,
    private val playlistRecencyStore: com.lastwave.app.data.playlist.PlaylistRecencyStore,
) {

    private class VpnYoutubeLoginRequiredException(message: String) : java.io.IOException(message)

    val hapticsController: com.lastwave.app.playback.haptics.MusicHapticsController
        get() = musicHapticsController

    internal val primaryCrossoverProcessor =
        com.lastwave.app.playback.automix.engine.SpectralCrossoverAudioProcessor()
    internal val secondaryCrossoverProcessor =
        com.lastwave.app.playback.automix.engine.SpectralCrossoverAudioProcessor()

    internal val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    /**
     * Playback resolver is the only path allowed to publish a YouTube URL for
     * the selected track. Prefetch may fill the next track's cache entry and
     * must not replace a playback result.
     */
    internal val streamResolver = StreamResolveCoordinator(
        cacheDir = File(appContext.cacheDir, "playback_stream_cache"),
        scope = applicationScope,
        extract = { videoId -> innerTube.resolveAudioStream(videoId) },
    )
    private val streamResolutionWakeLock by lazy {
        (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "LastWave:StreamResolutionWakeLock",
        )?.apply { setReferenceCounted(false) }
    }
    private val extractorsFactory: ExtractorsFactory by lazy {
        val defaults = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setMp3ExtractorFlags(
                Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING or
                    Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING
            )
            .setAdtsExtractorFlags(
                AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING
            )
        object : ExtractorsFactory {
            override fun createExtractors(): Array<Extractor> = arrayOf(
                com.lastwave.app.playback.dsd.DsdMedia3Extractor(),
                AiffMedia3Extractor(),
                *defaults.createExtractors(),
            )

            override fun createExtractors(
                uri: Uri,
                responseHeaders: Map<String, List<String>>,
            ): Array<Extractor> = arrayOf(
                com.lastwave.app.playback.dsd.DsdMedia3Extractor(),
                AiffMedia3Extractor(),
                *defaults.createExtractors(uri, responseHeaders),
            )
        }
    }
    internal var castPlayback: com.lastwave.app.playback.cast.CastPlayback? = null
    internal val isCasting: Boolean get() = castPlayback?.active == true || _state.value.isCasting

    fun initializeCast(): Boolean = initializeCastImpl()
    fun requestUsbPermission() = usbDacMonitor.requestPermission()
    fun usbDiagnosticReport(): String = exclusiveUsbOutput.diagnosticReport()

    internal val playbackPreferences = appContext.getSharedPreferences(
        PLAYBACK_PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )
    internal val persistenceJson = Json { ignoreUnknownKeys = true }
    internal var lastPersistedSignature = ""
    internal var playbackPersistenceJob: Job? = null
    internal var pendingRestoredSession: PersistedPlaybackSession? = null
    @Volatile internal var persistenceGeneration = 0L
    internal val playbackPersistenceLock = Any()
    private var ticker: Job? = null
    internal var playRequest: Job? = null
    @Volatile private var pausedResolutionMediaId: String? = null
    /**
     * Keep-alive for a stream that died mid-track: re-resolves in place with
     * backoff while the track stays buffered, instead of parking the player on
     * "Unable to resolve" (mid-song stop). Cancelled by any explicit
     * navigation, pause or stop through [cancelPendingPlaybackResolution].
     */
    internal var playbackRecoveryJob: Job? = null
    /** Set by a play-button tap during a recovery backoff to retry immediately. */
    @Volatile private var recoveryRetryNow = false
    internal val playRequestGeneration = AtomicLong()
    /** Work that must not compete with the first audio buffer. Runs on READY. */
    internal var startupFollowUp: (() -> Unit)? = null
    internal var activeUpgradeJob: Job? = null
    internal var activeUpgradeMediaId: String? = null
    internal var activeUpgradeTargetQuality: Int? = null
    internal var activeUpgradeDeferred: Deferred<ResolvedStream?>? = null
    internal var beatVerifyJob: Job? = null
    @Volatile private var lastBeatVerifySignature: String? = null
    internal fun isStreamSwapInProgress(): Boolean = swappingMediaId != null || hotSwapActive
    /** Verified source-master offsets, so a repeat upgrade skips the silent probe. */
    private val swapOffsetCache = SwapOffsetCache()
    /**
     * Audition and offset probe hold three decoders at once. On a low-RAM
     * device they run sequentially instead; the probe then starts after the
     * audition has released its player.
     */
    private val swapProbesConcurrent: Boolean by lazy {
        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        activityManager?.isLowRamDevice != true
    }
    /** Selected track's fallback resolve, kept briefly after a provider win. */
    @Volatile internal var startupFallbackJob: Job? = null
    @Volatile internal var latestPlaybackSettings = MiscSettings()
    private data class AdaptiveQualityTarget(val network: Network, val profile: Int, val quality: Int)
    @Volatile private var adaptiveTargetQuality: AdaptiveQualityTarget? = null
    private val adaptiveController = AdaptiveQualityController(
        cooldownMs = 45_000L,
        pressureHoldMs = 5_000L,
        lowBufferMs = 4_000L,
        healthyHoldMs = 30_000L,
        repeatStallWindowMs = 120_000L,
    )
    /** Tracks already downshifted once due to real stall — never ping-pong them back up/down mid-song. */
    private val qualityDownshiftedMediaIds = ConcurrentHashMap.newKeySet<String>()
    /** Tracks already upgraded once to a better stream — avoid repeated mid-song codec hops. */
    private val qualityUpgradedMediaIds = ConcurrentHashMap.newKeySet<String>()
    /** (mediaId:targetQuality) pairs that failed to switch — prevents infinite 60ms retry loops. */
    private val failedQualitySwitches = ConcurrentHashMap.newKeySet<String>()
    private data class MeasuredBandwidth(val network: Network?, val kbps: Int, val atMs: Long)
    @Volatile private var measuredBandwidth: MeasuredBandwidth? = null

    /**
     * ExoPlayer's default meter is this process-wide singleton, so listening to
     * it sees every deck's media downloads without changing the player setup.
     */
    private val playbackBandwidthSampling = lazy {
        androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(appContext).also { meter ->
            meter.addEventListener(android.os.Handler(Looper.getMainLooper())) { _, bytes, bitrateEstimate ->
                // Tiny reads (headers, cache hits) say nothing about the link.
                if (bytes >= MIN_BANDWIDTH_SAMPLE_BYTES && bitrateEstimate > 0L) {
                    val previous = measuredBandwidth
                    val sample = MeasuredBandwidth(
                        network = networkMonitor.activeRoute.value.network,
                        kbps = (bitrateEstimate / 1_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        atMs = SystemClock.elapsedRealtime(),
                    )
                    // Servers pace a stream to a few times its bitrate, so a
                    // low-tier song reads as a slow link (776 kbps on 100 Mbps
                    // Wi-Fi) and blocked every upgrade. Throughput is a lower
                    // bound on the link: keep the route's best fresh sample.
                    val best = previous?.takeIf {
                        it.network == sample.network && it.kbps > sample.kbps &&
                            sample.atMs - it.atMs <= MEASURED_BANDWIDTH_MAX_AGE_MS
                    }
                    measuredBandwidth = best ?: sample
                    if (previous == null || sample.atMs - lastBandwidthLogMs >= 30_000L) {
                        lastBandwidthLogMs = sample.atMs
                        android.util.Log.i(
                            "MusicPlayer",
                            "[ADAPTIVE] measured ${sample.kbps}kbps from ${bytes / 1024}KB (route best ${(best ?: sample).kbps}kbps)",
                        )
                    }
                }
            }
        }
    }

    /** Measured speed on this route when recent, bounded by Android's link estimate. */
    private fun adaptiveBandwidthKbps(route: NetworkMonitor.ActiveRoute): Int? {
        val measured = measuredBandwidth?.takeIf {
            it.network == route.network && SystemClock.elapsedRealtime() - it.atMs <= MEASURED_BANDWIDTH_MAX_AGE_MS
        }?.kbps
        return StreamingQualityPolicy.combineBandwidth(measured, route.downstreamBandwidthKbps)
    }
    private var lastQualityDeferLogMs = 0L
    private var lastBandwidthLogMs = 0L
    @Volatile private var swappingMediaId: String? = null
    /** True while the standby is preparing or fading in for a quality hot-swap. */
    internal var hotSwapActive = false
    internal var queueEnrichmentJob: Job? = null
    private var recommendationJob: Job? = null
    internal var preloadJob: Job? = null
    private var searchWarmJob: Job? = null
    private var searchResultWarmJob: Job? = null
    @Volatile private var lastMemoryTrimAtMs = 0L
    internal var currentTrackCacheJob: Job? = null
    internal val resolutionRequests = ConcurrentHashMap<List<Any?>, Pair<Long, Deferred<ResolvedStream>>>()
    internal var discoverQueueLoadJob: Job? = null
    internal var discoverQueueActive = false
    internal var radioQueueLoadJob: Job? = null
    private val radioQueueMutex = Mutex()
    internal var radioQueueActive = false
    private val radioUsedSeeds = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var currentRadioContinuationToken: String? = null
    @Volatile
    private var currentRadioAutomixPlaylistId: String? = null
    internal var unavailableSkipJob: Job? = null
    internal val unavailableMediaIds = mutableSetOf<String>()
    /**
     * Consecutive failure count per mediaId for auto-skip gating. First
     * transient failure (timeout, throttled OPUS URL, slow first resolve)
     * holds with tap-to-retry; only proven-dead or repeatedly failing
     * items auto-advance. Cleared on audible success / new queue.
     * Main-thread only.
     */
    private val unavailableAttemptCounts = mutableMapOf<String, Int>()
    /**
     * Explicit listening history (mediaIdKeys, oldest first) so Previous
     * under shuffle returns the song actually heard, and so smart Previous
     * can tell a played user-queue insertion from original context order.
     * ExoPlayer's internal shuffle permutation is rebuilt on toggle,
     * crossfade handoff and queue edits, so previousMediaItemIndex rarely
     * points at the last-heard song. Keys (not indices) survive queue
     * insertions/removals; stale keys are skipped on pop. Main-thread only.
     */
    internal val playJournal = PlayJournal()
    /** mediaIdKeys inserted by the user via play-next / add-to-queue this queue context. */
    internal val userQueuedKeys = mutableSetOf<String>()
    /** Guards the near-end late-preload so it fires once per upcoming item. */
    private var latePreloadKey: String? = null
    /** Last steady-state preload retry (elapsedRealtime); throttles the 30s ensure. */
    private var lastPreloadRetryMs = 0L
    /**
     * Debounce for the natural-end auto-advance safety net: ExoPlayer can
     * emit STATE_ENDED repeatedly (plus the ticker watchdog) for the same
     * stuck item. Without this, handleNaturalTrackEnd would re-launch
     * resolveAndPlayQueueItem every 60ms, churning generations.
     */
    private var lastAutoAdvanceKey: String? = null
    private var lastAutoAdvanceAtMs = 0L
    /** Debounces re-seeks after the exclusive (MMAP) output was stolen. */
    private var lastInternalDirectReanchorAtMs = 0L
    /**
     * Rendering watchdog (silent-advance safety net): ExoPlayer position at
     * the last ticker sample, buffer at the last sample, and when the
     * current stall began (0 = rendering or not monitored). See the ticker
     * check below for the full contract.
     */
    private var lastRenderPositionMs = -1L
    private var lastRenderBufferedMs = -1L
    private var renderStallSinceMs = 0L
    /** Timestamp when an actively-playing (STATE_READY + isPlaying) playhead stopped advancing. */
    private var frozenPlayheadSinceMs = 0L
    private var lastFrozenPositionMs = -1L
    /** Same, for the inaudible-but-rendering branch + its position cursor. */
    private var inaudibleSinceMs = 0L
    private var lastAdvancingPositionMs = -1L
    private var lastMusicActiveCheckMs = 0L
    /** Recovery attempts per mediaId, so a hopeless window stops at 2 and
     *  the existing error/unavailable machinery owns it from there. */
    private val silentRecoveries = mutableMapOf<String, Int>()
    /** One same-track re-resolve for a stream that reported ENDED well before its known duration. */
    private val prematureEndRecoveries = mutableMapOf<String, Int>()
    /** Tail-pin watchdog cursor: window key + when the tail park began
     *  (0 = not parked). A track change always starts a fresh grace. */
    private var tailPinnedKey: String? = null
    private var tailPinnedSinceMs = 0L
    private var sleepTimerDeadlineMs: Long? = null
    private var sleepTimerStep = 0
    /** Sleep-at-end-of-queue mode: no deadline, stops when the queue runs out. */
    private var sleepTimerEndOfQueue = false
    @Volatile
    internal var crossfadeEnabled = false
    /** Settings -> Autoplay similar songs. Off: the queue ends where the user left it. */
    @Volatile internal var autoplaySimilarEnabled = true
    /** Settings -> how Previous resolves a played user-queued track (ask / queue / context). */
    @Volatile internal var previousNavigationMode = PreviousNavigationMode.ASK
    @Volatile
    internal var crossfadeDurationMs = 5_000L
    /**
     * Mirror of [MiscSettings.stopPlaybackOnTaskRemoved] for the playback
     * service, which cannot block on DataStore from onTaskRemoved(). The
     * default matches the preference's default so a task removal that races
     * the first settings emission still stops playback.
     */
    @Volatile
    // Off by default: a music player keeps playing after it is swiped out of
    // Recents. Users who turn the setting on get the stop behaviour.
    private var stopPlaybackOnTaskRemovedPref = false

    /**
     * Where the song was when [stopAndClear] stopped it while keeping the
     * session. stop() + clearMediaItems() make the player (and every later
     * progress tick) report 0, so resume() would restart the song from the
     * beginning; this is the position to start from instead.
     */
    private var resumeAfterStopPositionMs: Long? = null
    /** One-shot start position override consumed by the next [resume] call. */
    private var resumeStartOverrideMs: Long? = null
    private val downloadRepairsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val stopPlaybackOnTaskRemoved: Boolean
        get() = stopPlaybackOnTaskRemovedPref
    internal var activePlayer: ExoPlayer? = null
        set(value) {
            val previousSink = com.lastwave.app.playback.rhythm.FluidRhythmEngine.liveSink
            val nextSink = value?.let { playerToSink[it] }
            field = value
            com.lastwave.app.playback.rhythm.FluidRhythmEngine.liveSink = nextSink
            if (previousSink !== nextSink) {
                com.lastwave.app.playback.rhythm.FluidRhythmEngine.onAnalysisFlushed()
            }
        }
    internal var secondaryPlayer: ExoPlayer? = null
    internal var secondaryNativeEngine: NativeAudioEngine? = null
    internal var secondaryEffects: AudioEffectsEngine? = null
    internal var outgoingPlayer: ExoPlayer? = null
    internal var overlapDurationMs = 0L
    internal var standbyQueue: List<MediaItem> = emptyList()
    internal var standbyIndex = C.INDEX_UNSET
    /**
     * True once the standby holds the upcoming queue and is preparing it, i.e.
     * [standbyIndex] / [standbyQueue] are live. Cleared by [cancelCrossfade]
     * and by the hand-off.
     */
    @Volatile internal var crossfadeStandbyArmed = false
    /**
     * True while an armed standby has not reached STATE_READY yet, so the
     * current-track downloader yields the connection. Only large lossless files
     * ran long enough to compete for bandwidth, which is why this never showed
     * up with Opus. Narrower than [crossfadeStandbyArmed] on purpose: once the
     * standby is buffered, background caching of the outgoing track resumes.
     */
    @Volatile internal var crossfadeStandbyPreparing = false
    /** Spacing for next-track resolve kicks, so a failing module is not hammered. */
    internal var lastCrossfadeResolveKickMs = 0L
    internal var lastCrossfadeResolveIndex = C.INDEX_UNSET
    internal var lastCrossfadeLogKey: String? = null
    internal var lastCrossfadeLogAtMs = 0L
    private var cachedTickerNextMediaItem: androidx.media3.common.MediaItem? = null
    private var cachedTickerNextTrack: PlayableTrack? = null
    internal val _state = MutableStateFlow(MusicPlayerState())
    val state: StateFlow<MusicPlayerState> = _state.asStateFlow()
    /** Smart-Previous ask: queue index of the played user-queued track awaiting a choice. */
    data class PreviousChoice(val queuedIndex: Int)
    val previousChoiceEvents = MutableSharedFlow<PreviousChoice>(extraBufferCapacity = 1)
    /** Album identity for ALBUM loudness mode: one measurement spans the album. */
    private val loudnessAlbumKey: StateFlow<String?> = _state
        .map { it.current?.album }
        .distinctUntilChanged()
        .map { it?.trim()?.lowercase()?.takeIf(String::isNotEmpty) }
        .distinctUntilChanged()
        .stateIn(applicationScope, SharingStarted.Eagerly, null)
    val chromeState: StateFlow<PlaybackChromeState> = state
        .map {
            PlaybackChromeState(
                current = it.current,
                sourceLabel = it.sourceLabel,
                isPlaying = it.isPlaying,
                isBuffering = it.isBuffering,
                queueSize = it.queue.size,
                shuffleEnabled = it.shuffleEnabled,
                deckBlendTelemetry = it.deckBlendTelemetry,
                isCrossfading = it.isCrossfading,
            )
        }
        .distinctUntilChanged()
        .stateIn(applicationScope, SharingStarted.Eagerly, PlaybackChromeState())
    /** See [ListPlaybackState]: what list rows need, nothing that ticks. */
    val listPlaybackState: StateFlow<ListPlaybackState> = chromeState
        .map {
            ListPlaybackState(
                current = it.current,
                sourceLabel = it.sourceLabel,
                isPlaying = it.isPlaying,
                shuffleEnabled = it.shuffleEnabled,
            )
        }
        .distinctUntilChanged()
        .stateIn(applicationScope, SharingStarted.Eagerly, ListPlaybackState())
    val progressState: StateFlow<PlaybackProgressState> = state
        .map {
            val dur = if (it.durationMs > 0L) it.durationMs else (it.current?.durationMs ?: findKnownDuration(it.current) ?: 0L)
            PlaybackProgressState(positionMs = it.positionMs, durationMs = dur)
        }
        .distinctUntilChanged()
        .stateIn(applicationScope, SharingStarted.Eagerly, PlaybackProgressState())
    /**
     * [state] with the per-tick playhead fields zeroed. UI that only needs
     * play/pause, volume, speed, sleep timer etc. collects this instead of
     * [state], so it no longer recomposes on every 60ms progress tick
     * (progress-driven UI reads [progressState] in leaf composables).
     */
    val stateWithoutProgress: StateFlow<MusicPlayerState> = state
        .map { it.withoutProgress() }
        .distinctUntilChanged()
        .stateIn(applicationScope, SharingStarted.WhileSubscribed(5_000), _state.value.withoutProgress())

    /** Snapshot of the previous queue right before a sudden track/queue switch,
     *  surfaced prominently for 1-2 tracks so accidental taps are 1-tap reversible. */
    private val _undoQueueSwitch = MutableStateFlow<QueueSwitchUndoSnapshot?>(null)
    val undoQueueSwitch: StateFlow<QueueSwitchUndoSnapshot?> = _undoQueueSwitch.asStateFlow()

    fun dismissQueueSwitchUndo() {
        _undoQueueSwitch.value = null
    }

    /** Synchronously flushes exact current playback position to disk (pause, app stop, crash). */
    fun persistPlaybackSessionNow() {
        runCatching { persistPlaybackSession(immediate = true) }
    }

    private fun captureOutgoingQueueBeforeSwitch(incomingFirstTrack: PlayableTrack?, incomingSize: Int) {
        val prev = _state.value
        val prevQueue = prev.queue.ifEmpty { prev.current?.let(::listOf).orEmpty() }
        if (prevQueue.isEmpty() || prev.current == null) return
        val prevIndex = prev.currentIndex.coerceIn(prevQueue.indices)
        val prevPosMs = if (
            Looper.myLooper() == Looper.getMainLooper() &&
            playerDelegate.isInitialized() &&
            player.playbackState != Player.STATE_IDLE &&
            isCurrentMediaMatch(player, prev.current)
        ) {
            runCatching { player.currentPosition.coerceAtLeast(0L) }
                .getOrDefault(prev.positionMs)
                .takeIf { it > 0L || prev.positionMs <= 0L }
                ?: prev.positionMs
        } else {
            prev.positionMs
        }.coerceAtLeast(0L)
        val prevShuffleOrder = if (
            prev.shuffleEnabled &&
            Looper.myLooper() == Looper.getMainLooper() &&
            playerDelegate.isInitialized() &&
            player.shuffleModeEnabled &&
            player.mediaItemCount == prevQueue.size
        ) currentPlayOrder() else emptyList()

        // Don't offer undo when restarting the exact same single track.
        val sameSingleTrack = prevQueue.size == 1 && incomingSize == 1 &&
            prev.current.mediaIdKey() == incomingFirstTrack?.mediaIdKey()
        if (!sameSingleTrack) {
            _undoQueueSwitch.value = QueueSwitchUndoSnapshot(
                tracks = prevQueue.toList(),
                currentIndex = prevIndex,
                positionMs = prevPosMs,
                sourceLabel = prev.sourceLabel,
                shuffleEnabled = prev.shuffleEnabled,
                shuffleOrder = prevShuffleOrder,
                isEndlessQueue = prev.isEndlessQueue,
                tracksRemainingBudget = 2,
            )
            // Also persist the outgoing queue's exact spot & shuffle order into Recent Queues.
            if (prevQueue.size >= 2) {
                runCatching {
                    previewQueueRepository.get().recordQueue(
                        tracks = prevQueue,
                        sourceLabel = prev.sourceLabel,
                        startIndex = prevIndex,
                        positionMs = prevPosMs,
                        shuffleEnabled = prev.shuffleEnabled,
                        shuffleOrder = prevShuffleOrder,
                    )
                }
            }
        }
    }

    /** Restores the exact queue, track, shuffle order, and song position from before a sudden switch. */
    fun undoQueueSwitch() = onMain {
        val snap = _undoQueueSwitch.value ?: return@onMain
        _undoQueueSwitch.value = null
        if (snap.tracks.isEmpty()) return@onMain
        playQueueInternal(
            tracks = snap.tracks,
            startIndex = snap.currentIndex,
            endlessDiscover = snap.isEndlessQueue && snap.sourceLabel == "Discover",
            sourceLabel = snap.sourceLabel,
            startShuffled = snap.shuffleEnabled,
            enableRadioContinuation = snap.isEndlessQueue && snap.sourceLabel != "Discover",
            startPositionMs = snap.positionMs,
            savedShuffleOrder = snap.shuffleOrder,
            captureUndo = false,
            isQueueReplay = true,
        )
    }

    private var errorRetryCount = 0
    /**
     * Items whose missing local file was already swapped for a stream attempt
     * (keyed by index + mediaId + title) so a missing download is retried once
     * instead of looping between the local path and the stream fallback.
     */
    private val localMissingFallbackAttempts = HashSet<String>()
    /** Local in-app playback volume (persisted). Never holds the cast level. */
    var appVolume: Float = 1f
        private set
    /** Last volume of the cast receiver; only meaningful while casting. */
    internal var castVolume: Float = 1f
    private var appVolumePersistJob: Job? = null
    private var retryMediaId: String? = null
    internal val losslessBypassMediaIds = ConcurrentHashMap.newKeySet<String>()
    /** Per-song explicit/clean and presentation overrides, read on the main thread. */
    private val trackOverrides = ConcurrentHashMap<String, com.lastwave.app.data.local.TrackOverride>()
    /** Playlist-wide override layer (all song settings can be set per playlist). */
    private val playlistOverrides = ConcurrentHashMap<String, com.lastwave.app.data.local.PlaylistOverride>()
    /** Single-song overrides scoped to one playlist, keyed by playlistTrackOverrideId. */
    private val playlistTrackOverrides = ConcurrentHashMap<String, com.lastwave.app.data.local.PlaylistTrackOverride>()
    @Volatile
    private var overridePriority: com.lastwave.app.data.local.OverridePriority =
        com.lastwave.app.data.local.OverridePriority.TRACK_WINS
    // Written by the settings collector, read on the main thread.
    @Volatile
    internal var bitPerfectEnabled = false
    /** PCM rate reported by the decoder. Wins over a catalog tag that guessed 44.1. */
    @Volatile
    internal var decodedSampleRateHz = 0
    /**
     * Whether the native layer actually honors the current Bit-Perfect
     * request (read back after every [updateBitPerfectState], not just the
     * DataStore wish). The verdict ANDs this with the sinks' direct-path
     * state so the badge can never claim Bit-Perfect on a pref alone.
     */
    @Volatile
    internal var nativeBitPerfectApplied = false
    /** Previous system level saved when DAC mode auto-maxed it; -1 = untouched. */
    internal var savedSystemVolume = -1
    internal var dacVolumeManaged = false
    internal val audioManager: AudioManager? by lazy {
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    @Volatile
    internal var cachedSysMaxVolume: Int = -1
    @Volatile
    internal var cachedSysFixedVolume: Boolean? = null
    @Volatile
    internal var lastCachedSysVolume: Int = 0
    @Volatile
    internal var lastSysVolumeCheckMs: Long = 0L

    @Volatile
    internal var pauseOnZeroVolumePref: Boolean = false

    internal val zeroVolumePlaybackObserver: ZeroVolumePlaybackObserver by lazy {
        ZeroVolumePlaybackObserver(
            context = appContext,
            audioManager = audioManager,
            // Cars / Bluetooth sinks (Tesla) own their volume (absolute-volume AVRCP often reports 0
            // while parked), so the zero-volume guard must never pause or block playback there.
            isPauseOnZeroVolumeEnabled = { pauseOnZeroVolumePref && !isOnRemoteVolumeRoute() },
            isPlaying = { _state.value.isPlaying },
            onPausePlayback = { pauseInternal(focusInitiated = false, zeroVolumeInitiated = true) },
            onResumePlayback = { resume() },
        )
    }

    /**
     * True while audio goes somewhere that owns its own volume: Bluetooth sinks,
     * Android Auto / car mode projection (USB or wireless) and anything else
     * remote. The phone's STREAM_MUSIC level can read 0 there while the car is
     * playing loudly, so the zero-volume pause/block guard must stand down.
     */
    @Suppress("DEPRECATION")
    internal fun isOnRemoteVolumeRoute(): Boolean = runCatching {
        outputRouteMonitor.refresh()
        val routeKind = outputRouteMonitor.activeOutput.value.routeKind
        val uiMode = appContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val carMode = uiMode?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        val am = audioManager
        val bluetoothActive = am?.isBluetoothA2dpOn == true || am?.isBluetoothScoOn == true
        // Android Auto / car projection (and cast audio) expose a remote-submix
        // output device (TYPE_REMOTE_SUBMIX = 25) even when A2DP never connects
        // and the route monitor still reports phone speakers. The phone log from
        // the Subaru showed exactly that: TYPE_25:remote-submix + BT_SCO:Subaru BT,
        // no A2DP, phone STREAM_MUSIC at 0 -> playback was blocked in the car.
        val remoteSubmixActive = runCatching {
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                ?.any { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX } == true
        }.getOrDefault(false)
        isRemoteVolumeRoute(routeKind, carMode, bluetoothActive, remoteSubmixActive)
    }.getOrDefault(false)

    internal fun shouldBlockPlayForZeroVolume(): Boolean {
        if (isOnRemoteVolumeRoute()) return false
        return zeroVolumePlaybackObserver.shouldBlockPlayAction()
    }

    /**
     * Hard recovery for "the car/UI says playing but nothing is rendering": tears the player down
     * and restarts the current track from its current position on a fresh audio session, optionally
     * skipping lossless/addon resolution (the usual cause of a resolve that never completes).
     */
    internal fun recoverStalledPlayback(reason: String, forceYouTube: Boolean) = onMain {
        if (isCasting) return@onMain
        val snap = _state.value
        val track = snap.current ?: return@onMain
        val queue = snap.queue.ifEmpty { listOf(track) }
        val index = snap.currentIndex.takeIf { it in queue.indices }
            ?: queue.indexOfFirst { it.mediaIdKey() == track.mediaIdKey() }.takeIf { it >= 0 }
            ?: 0
        val pos = currentPositionMs().takeIf { it > 0L } ?: snap.positionMs
        android.util.Log.w(
            "MusicPlayer",
            "Recovering stalled playback ($reason) '${track.title}' at ${pos}ms forceYouTube=$forceYouTube",
        )
        pausedResolutionMediaId = null
        resumeAfterStopPositionMs = null
        focusPauseAwaitingRecovery = false
        requestMediaAudioFocus()
        startResolvedQueuePlayback(
            tracks = queue,
            selectedIndex = index,
            startPositionMs = pos,
            sourceLabel = snap.sourceLabel,
            endlessDiscover = snap.isEndlessQueue,
            startShuffled = snap.shuffleEnabled,
            savedShuffleOrder = currentPlayOrder().takeIf { it.size == queue.size }.orEmpty(),
            forceYouTube = forceYouTube,
            sourcePlaylistId = snap.sourcePlaylistId,
        )
    }
    // ---- App-owned audio focus -------------------------------------------------
    // The player is built with handleAudioFocus=false (see createPlayer), so
    // Media3 never answers a focus change itself. Its automatic handling parks
    // playback in a suppression state â€” playWhenReady stays true, nothing
    // renders, the clock freezes, the pause icon shows, and it only recovers if
    // the other app sends AUDIOFOCUS_GAIN. Holders that never do are the
    // "song pauses and stays paused" bug. Owning focus here turns every state
    // into an explicit, recoverable one.
    private val audioFocusLock = Any()
    private val audioFocusAttributes: android.media.AudioAttributes? by lazy {
        runCatching {
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setHapticChannelsMuted(false)
                    }
                }
                .build()
        }.getOrNull()
    }
    private var audioFocusRequest: AudioFocusRequest? = null
    /** True while a focus pause waits for GAIN to restore playback. */
    @Volatile private var focusPauseAwaitingRecovery = false
    /** Guard so pause() inside pauseForAudioFocus doesn't drop the restore flag. */
    @Volatile private var pausingForAudioFocus = false
    /** Volume to re-apply when a duck ends; null when not ducked. */
    @Volatile private var unduckedVolume: Float? = null
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        handleAudioFocusChange(change)
    }
    /** Every ExoPlayer audio sink, so DAC routing/rate follow player rebuilds. */
    internal val audioSinks = CopyOnWriteArrayList<NativeProcessingAudioSink>()
    internal val playerToSink = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Player, NativeProcessingAudioSink>())
    /**
     * Automatically engaged when FFmpeg or AudioSink fails to initialize/decode
     * on the current device/stream so the player transparently rebuilds onto
     * Android's platform MediaCodecAudioRenderer without skipping the track.
     */
    @Volatile private var forcePlatformDecoderFallback = false
    /** True while the usbdevfs exclusive session owns output. */
    @Volatile internal var usbExclusiveSinkActive = false
    val isUsbExclusiveActive: Boolean get() = usbExclusiveSinkActive || exclusiveUsbOutput.isActive()

    fun updateMusicHapticsConfig(newConfig: com.lastwave.app.playback.haptics.MusicHapticsConfig) {
        musicHapticsController.updateConfig(newConfig)
        applicationScope.launch {
            settingsPreferences.updateMusicHapticsConfig(newConfig)
        }
    }
    @Volatile internal var usbExclusivePrefEnabled = false
    /** Raw "USB Exclusive Output" toggle, before the Bit-Perfect gate. */
    @Volatile internal var usbExclusiveRawPref = false
    /** Fork: "Sortie directe interne" toggle (only effective with Bit-Perfect on). */
    @Volatile internal var internalDirectPrefEnabled = false
    /** Availability of the internal exclusive endpoint (settings + signal path). */
    val internalDirectAvailability: StateFlow<InternalDirectAvailability> = internalDirectOutput.availability
    val internalDirectSession: StateFlow<InternalDirectSession?> = internalDirectOutput.session

    /** Re-checks what the current output accepts (settings / signal-path page opened). */
    fun refreshInternalDirectAvailability() = internalDirectOutput.refreshAvailability(probe = true)

    fun internalDirectUnderruns(): Long = internalDirectOutput.underruns()

    val isInternalDirectPrefEnabled: Boolean get() = bitPerfectEnabled && internalDirectPrefEnabled
    /** System audio-effects mode pref (Settings -> Experimental, default OFF). */
    @Volatile internal var systemEffectsModePref = false
    /** Effective mode: pref ON and on a mixer route (bypass routes suspend). */
    @Volatile internal var systemEffectsEffective = false
    internal val systemEffectsBridge by lazy { SystemEffectsBridge(appContext) }
    /** AudioDeviceInfo id currently requested via setPreferredDevice, if any. */
    internal var routedDacDeviceId: Int? = null
    internal val healthTracker = StreamHealthTracker()
    internal var lastHealthTrackKey: String? = null
    private var lastSignalPathMs = 0L
    /**
     * Last explicit seek target + when it was issued. ExoPlayer applies seeks
     * asynchronously: for a few hundred ms after seekTo() it still reports
     * the pre-seek position, which the ticker would flash onto the slider
     * (jump back, then jump forward). [settleSeekPosition] masks those stale
     * reads with the target until the window expires or the track changes.
     */
    @Volatile internal var lastSeekTargetMs = -1L
    @Volatile internal var lastSeekAtElapsedMs = 0L
    @Volatile internal var playheadPosMs = 0L
    @Volatile internal var playheadWallMs = 0L
    @Volatile private var playheadMoving = false
    @Volatile private var playheadKey: String? = null
    /** Elapsed-realtime when playback was last paused, for stale-stream & Bluetooth route re-anchor checks. */
    @Volatile private var lastPausedAtElapsedMs = 0L
    /** Audio output route signature captured at pause time (e.g., Speaker vs Tesla Bluetooth A2DP). */
    @Volatile private var lastPausedOutputRouteKey: String? = null
    /** Audio output route signature where audio last actively rendered (survives BT -> Speaker -> Headphones hops). */
    @Volatile private var lastRenderedOutputRouteKey: String? = null
    /** Item + position captured when an output route was lost, so a later
     *  headphone/car resume continues the same song instead of its successor. */
    @Volatile private var lastPausedMediaId: String? = null
    @Volatile private var lastPausedPositionMs = 0L
    /** External Play can make ExoPlayer emit a transient ENDED while A2DP wakes. */
    @Volatile private var resumeGraceUntilMs = 0L
    @Volatile private var resumeGracePositionMs = 0L
    @Volatile private var resumeGraceMediaId: String? = null
    @Volatile private var resumeGraceStartedAtMs = 0L
    @Volatile private var resumeGraceRemainingMs = 0L
    /** Set when the active network changed (e.g. Cellular in car -> Home Wi-Fi) while playback was paused. */
    @Volatile private var networkChangedWhilePaused = false
    /** Tracks frozen STATE_BUFFERING / isLoading stalls where neither playhead nor buffer advances. */
    private var stalledBufferSinceMs = 0L
    private var lastStalledBufferPosMs = -1L
    private var lastStalledBufferBufMs = -1L
    private var savedShuffleOrder: List<Int> = emptyList()
    /** Session-wide played track keys & normalized signatures so reshuffling never replays recent songs. */
    private val sessionPlayedMediaKeys = LinkedHashSet<String>()
    private val sessionPlayedSongSignatures = LinkedHashSet<String>()
    internal val _signalPath = MutableStateFlow(SignalPathReport.initial())
    /** Verified signal-path report; BIT-PERFECT shows only when all checks pass. */
    val signalPath: StateFlow<SignalPathReport> = _signalPath.asStateFlow()
    val usbDacState: StateFlow<UsbDacMonitor.State> = usbDacMonitor.state
    internal val resolvingMediaIds = ConcurrentHashMap<String, Long>()
    // Loader placeholder resolution circuit breaker: a dead/unmatchable track used
    // to be re-resolved by Media3 for minutes (117 loader attempts / 11 min in
    // device logs). Remember failures, back off, and skip/hold after one terminal or
    // two transient failures instead of hammering the network forever.
    private val placeholderResolveAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val placeholderResolveCooldownUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val placeholderUnplayableReported = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    internal val preparedStreams = ConcurrentHashMap<String, ResolvedStream>()

    /**
     * Stream resolved for a track we are about to hand over to ExoPlayer, plus
     * the mediaId it belongs to.
     *
     * [takeOverPlayback] calls `seekToDefaultPosition`, which fires
     * [onMediaItemTransition]; that callback resets the quality fields so the
     * pill can never show the previous song's format. With the decoder no longer
     * permitted to write depth, that reset was the last chance to wipe a
     * perfectly good resolved depth, and the republish that used to run
     * afterwards only fired when `preparedStreams[customCacheKey]` happened to
     * resolve. Stashing the stream here lets the transition reset hand the
     * depth straight back, so the pill is correct from the first frame
     * regardless of cache-key bookkeeping.
     */
    private val pendingQualities = ConcurrentHashMap<String, ResolvedStream>()

    internal fun stagePendingQuality(mediaId: String, stream: ResolvedStream) {
        pendingQualities[mediaId] = stream
    }

    /** Stashed stream for [mediaId], clearing the stash so it is used once. */
    private fun consumePendingQuality(mediaId: String): ResolvedStream? {
        return pendingQualities.remove(mediaId)
    }

    /**
     * Known track durations (ms) keyed by MediaItem customCacheKey and by
     * mediaId/videoId. ExoPlayer reports TIME_UNSET until it has parsed
     * enough of a throttled progressive stream to infer duration â€” for some
     * YouTube WebM/MP4 URLs that takes 30-40s, during which the progress bar
     * sat frozen at 0 with seeking disabled. Seeding the resolve-time
     * duration here (approxDurationMs / lossless durationSeconds / the exact
     * player duration once learned) keeps progress + seek alive from t=0.
     */
    private val knownDurations = ConcurrentHashMap<String, Long>()

    /**
     * Media id of the item that produced the currently published
     * [MusicPlayerState.durationMs]. A published duration is only reusable while
     * this still matches the item playing: without it, the outgoing track's
     * length became the incoming track's seek-bar ceiling *and* its crossfade
     * timer, which handed off to the next item seconds into a full-length track.
     * Written and read on the main thread alongside the state it describes.
     */
    internal var durationOwnerMediaId: String? = null
    private var isOverlapMixActive = false

    private val mediaCache: Cache by lazy {
        val cacheDir = java.io.File(appContext.cacheDir, "media_stream_cache")
        // Streamed audio and artwork share the Storage screen's selected cap.
        // The audio side receives whatever the artwork cache is not using.
        val evictor = AdaptiveCacheEvictor(CacheStoragePolicy.streamCacheLimitBytes())
        CacheStoragePolicy.setStreamLimitListener(evictor::setMaxBytes)
        val dbProvider = StandaloneDatabaseProvider(appContext)
        SimpleCache(cacheDir, evictor, dbProvider).also(evictor::attach)
    }

    /** Size of the bounded streamed-audio cache. Call from an IO dispatcher. */
    fun playbackCacheSpaceBytes(): Long = runCatching { mediaCache.cacheSpace }.getOrDefault(0L)

    /** Clear streamed bytes and resolved stream URLs without touching offline downloads. */
    fun clearPlaybackCache() {
        runCatching {
            mediaCache.keys.toList().forEach { key -> mediaCache.removeResource(key) }
        }
        streamResolver.cache.clear()
    }

    private val mediaHttpClient: OkHttpClient by lazy {
        // Use a dedicated high-capacity Dispatcher so Home metadata, artwork,
        // lyrics, and background probes can NEVER starve live audio playback,
        // while keeping the shared DNS policy and connection pool from `http`.
        val mediaDispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }
        http.newBuilder()
            .dispatcher(mediaDispatcher)
            .cache(null)
            .apply {
                interceptors().clear()
                networkInterceptors().clear()
            }
            .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * Shared media transport. Defaults stay provider-neutral: each request
     * carries its own stream's headers (see [mediaRequestHeaders]), so a
     * YouTube client's headers can never ride along to a provider CDN or the
     * other way round. No factory User-Agent either, since Media3 appends it
     * after the per-request one.
     */
    private val httpUpstreamFactory: OkHttpDataSource.Factory by lazy {
        OkHttpDataSource.Factory(mediaHttpClient)
            .setUserAgent(null)
            .setContentTypePredicate(HttpDataSource.REJECT_PAYWALL_TYPES)
            .setDefaultRequestProperties(NEUTRAL_MEDIA_HEADERS)
    }

    private val localDirectDataSourceFactory: androidx.media3.datasource.DefaultDataSource.Factory by lazy {
        androidx.media3.datasource.DefaultDataSource.Factory(appContext, httpUpstreamFactory)
    }

    private val cacheDataSourceFactory: CacheDataSource.Factory by lazy {
        val chunkedUpstreamFactory = androidx.media3.datasource.DataSource.Factory {
            ChunkedRangeDataSource(localDirectDataSourceFactory.createDataSource(), refresher = ::refreshRejectedYouTubeUrl)
        }
        CacheDataSource.Factory()
            .setCache(mediaCache)
            .setUpstreamDataSourceFactory(chunkedUpstreamFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /**
     * Routes local downloads (file://, content://, asset://, rawresource://, bare paths)
     * directly to DefaultDataSource — bypassing SimpleCache locking, cache eviction,
     * and ChunkedRangeDataSource so downloaded songs start playing instantaneously.
     */
    private val playbackDataSourceFactory: androidx.media3.datasource.DataSource.Factory by lazy {
        androidx.media3.datasource.DataSource.Factory {
            object : androidx.media3.datasource.DataSource {
                private val localSource by lazy { localDirectDataSourceFactory.createDataSource() }
                private val cachedRemoteSource by lazy { cacheDataSourceFactory.createDataSource() }
                private var active: androidx.media3.datasource.DataSource? = null
                private val listeners = mutableListOf<androidx.media3.datasource.TransferListener>()

                override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
                    listeners += transferListener
                }

                override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
                    val scheme = dataSpec.uri.scheme?.lowercase()
                    val isLocal = scheme == null ||
                        scheme == "file" ||
                        scheme == "content" ||
                        scheme == "asset" ||
                        scheme == "rawresource" ||
                        scheme == "android.resource"
                    val target = if (isLocal) localSource else cachedRemoteSource
                    listeners.forEach { target.addTransferListener(it) }
                    active = target
                    return target.open(dataSpec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

                override fun getUri(): Uri? = active?.uri

                override fun getResponseHeaders(): Map<String, List<String>> =
                    active?.responseHeaders ?: emptyMap()

                override fun close() {
                    active?.close()
                    active = null
                }
            }
        }
    }

    /** Refused googlevideo URL -> the same-file replacement already minted for it. */
    private val refreshedYouTubeUrls = ConcurrentHashMap<String, ChunkedRangeDataSource.Replacement>()
    /** Tracks YouTube stream metadata across multi-hop seamless URL replacements (url1 -> url2 -> url3). */
    private val youtubeCandidateByUrl = ConcurrentHashMap<String, YouTubeAudioStream>()
    @Volatile private var lastNetworkRouteChangeAtMs = 0L
    @Volatile private var pausedForTransientOfflineAtMs = 0L
    @Volatile private var lastNoisyPauseAtElapsedMs = 0L
    @Volatile private var lastNoisyPauseDeviceKey: String? = null
    private var btSwitchVerifyJob: Job? = null

    /**
     * Seamless mid-song URL swap, called on the loader thread when a chunk is
     * refused (403/410) or dropped across a Wi-Fi <-> Cellular route handoff.
     * Re-resolves the same video and accepts the result if it is byte-identical
     * in layout — same itag and same content length — so the read continues at
     * the same offset with no error, no re-buffer and no gap.
     */
    private fun refreshRejectedYouTubeUrl(failedUri: Uri): ChunkedRangeDataSource.Replacement? {
        val failedUrl = failedUri.toString()
        refreshedYouTubeUrls[failedUrl]?.let { return it }
        val candidate = preparedStreams.values.firstOrNull { it.url == failedUrl }?.youtubeCandidate
            ?: youtubeCandidateByUrl[failedUrl]
            ?: return null
        val itag = candidate.itag ?: return null
        val contentLength = candidate.contentLength?.takeIf { it > 0L } ?: return null
        val recentRouteChange = SystemClock.elapsedRealtime() - lastNetworkRouteChangeAtMs <= 30_000L
        val fresh = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(SEAMLESS_URL_REFRESH_TIMEOUT_MS) {
                // On a Wi-Fi <-> Cellular IP change, try re-minting on the SAME preferred client
                // first so we get the exact same itag (e.g. 251 Opus) instead of cooling it down!
                val sameClientAttempt = if (recentRouteChange) {
                    runCatching { innerTube.resolveAudioStream(candidate.videoId) }.getOrNull()
                        ?.takeIf { it.itag == itag && it.contentLength == contentLength && it.url != failedUrl }
                } else null
                sameClientAttempt ?: runCatching {
                    // Cools down the client that minted the refused URL, so the
                    // re-resolve lands on a different one.
                    innerTube.reportPlaybackFailure(candidate.videoId, candidate)
                    innerTube.resolveAudioStream(candidate.videoId)
                }.getOrNull()
            }
        } ?: return null
        if (fresh.itag != itag || fresh.contentLength != contentLength || fresh.url == failedUrl) {
            android.util.Log.i(
                "MusicPlayer",
                "[SEAMLESS] no same-file replacement for ${candidate.videoId} " +
                    "(itag ${fresh.itag}/$itag, length ${fresh.contentLength}/$contentLength)",
            )
            return null
        }
        android.util.Log.i(
            "MusicPlayer",
            "[SEAMLESS] swapped refused URL for ${candidate.videoId}: ${candidate.clientProfile} -> ${fresh.clientProfile}",
        )
        val replacement = ChunkedRangeDataSource.Replacement(
            uri = Uri.parse(fresh.url),
            requestHeaders = fresh.requestHeaders + ("User-Agent" to fresh.userAgent),
        )
        if (refreshedYouTubeUrls.size > MAX_REFRESHED_URL_ENTRIES) refreshedYouTubeUrls.clear()
        if (youtubeCandidateByUrl.size > MAX_REFRESHED_URL_ENTRIES * 2) youtubeCandidateByUrl.clear()
        refreshedYouTubeUrls[failedUrl] = replacement
        youtubeCandidateByUrl[fresh.url] = fresh
        return replacement
    }

    /** Headers for one media request, scoped to the stream that owns the URL. */
    private fun mediaRequestHeaders(stream: ResolvedStream?): Map<String, String> = buildMap {
        putAll(NEUTRAL_MEDIA_HEADERS)
        stream?.requestHeaders?.forEach { (name, value) ->
            if (!name.equals("User-Agent", ignoreCase = true)) put(name, value)
        }
        val ua = stream?.userAgent?.takeIf(String::isNotBlank)
            ?: stream?.requestHeaders?.entries?.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            ?: YOUTUBE_WEB_USER_AGENT
        put("User-Agent", ua)
    }

    /**
     * Persists the resume position of the playing podcast episode. Only
     * podcast episodes are stored: songs have no resume semantics. Positions
     * under 10s are ignored (a tap-through is not a listen) and anything
     * past 95% counts as finished.
     */
    private fun persistPodcastProgress(
        track: PlayableTrack?,
        positionMs: Long,
        durationMs: Long,
        completed: Boolean = false,
    ) {
        val episode = track?.takeIf { it.mediaType == MediaType.PODCAST_EPISODE } ?: return
        val videoId = episode.videoId?.takeIf { it.isNotBlank() } ?: return
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                podcastProgressStore.save(
                    videoId = videoId,
                    showId = episode.showId,
                    positionMs = positionMs,
                    durationMs = durationMs,
                    completed = completed,
                )
            }.onFailure { error ->
                android.util.Log.w("MusicPlayer", "Failed to save podcast progress", error)
            }
        }
    }

    /** Snapshot of the currently playing episode, for progress checkpoints. */
    private fun checkpointPodcastProgress(completed: Boolean = false) {
        val snapshot = _state.value
        val track = snapshot.current ?: return
        if (track.mediaType != MediaType.PODCAST_EPISODE) return
        val livePosition = runCatching { player.currentPosition.coerceAtLeast(0L) }.getOrNull()
        val position = livePosition?.takeIf { it > 0L } ?: snapshot.positionMs
        val duration = snapshot.durationMs.takeIf { it > 0L }
            ?: track.durationMs
            ?: 0L
        persistPodcastProgress(track, position, duration, completed)
    }

    /**
     * Feeds SongPlayStatsRepository â€” the real "how much did you actually
     * listen to this" + skip signal that LocalTasteSuggestionEngine scores
     * on. Called right before onMediaItemTransition overwrites [_state],
     * since that's the last moment the outgoing track's position is known.
     * AUTO transition = the track played out naturally; anything else
     * (SEEK, via next()/previous()/tapping the queue) with < 85% played is
     * counted as a skip.
     */
    private fun recordLocalListenSignal(reason: Int) {
        val previousTrack = _state.value.current ?: return
        val previousPositionMs = _state.value.positionMs
        val previousDurationMs = _state.value.durationMs
        if (previousTrack.mediaType == MediaType.PODCAST_EPISODE ||
            !previousTrack.showId.isNullOrBlank() ||
            previousTrack.artist.equals("Podcast", ignoreCase = true)
        ) {
            // Podcast episodes are not songs: they never feed the local taste
            // graph. They only persist a resume position. A natural advance
            // (the episode played out) counts as finished; an explicit skip
            // does not.
            val playedRatio = if (previousDurationMs > 0L) {
                previousPositionMs.toDouble() / previousDurationMs.toDouble()
            } else {
                0.0
            }
            val finished = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                playedRatio >= PODCAST_FINISHED_RATIO
            persistPodcastProgress(previousTrack, previousPositionMs, previousDurationMs, completed = finished)
            return
        }
        if (previousPositionMs <= 0L) return
        val playedRatio = if (previousDurationMs > 0L) {
            (previousPositionMs.toDouble() / previousDurationMs.toDouble()).coerceIn(0.0, 1.0)
        } else 1.0
        val completedNaturally = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || playedRatio >= 0.85
        val wasSkip = !completedNaturally
        applicationScope.launch(Dispatchers.IO) {
            val repo = songPlayStatsRepository.get()
            repo.recordListenedMs(
                title = previousTrack.title,
                artist = previousTrack.artist,
                videoId = previousTrack.videoId,
                artworkUrl = previousTrack.artworkUrl,
                listenedMs = previousPositionMs,
                completed = completedNaturally,
            )
            if (wasSkip) {
                repo.recordSkip(previousTrack.title, previousTrack.artist, previousTrack.videoId)
            }
        }
    }

    internal val listener: Player.Listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (player === this@MusicPlayer.player) {
                refresh(player)
            }
        }
        override fun onRepeatModeChanged(repeatMode: Int) {
            if (player !== this@MusicPlayer.player) return
            _state.update { it.copy(repeatMode = repeatMode) }
        }
        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            if (player !== this@MusicPlayer.player) return
            val audioFormats = tracks.groups
                .filter { it.type == C.TRACK_TYPE_AUDIO }
                .flatMap { group ->
                    (0 until group.length).map { index ->
                        val format = group.getTrackFormat(index)
                        "${format.sampleMimeType ?: "?"}/${format.codecs ?: "?"}" +
                            ":selected=${group.isTrackSelected(index)}" +
                            ":supported=${group.isTrackSupported(index)}"
                    }
                }
            android.util.Log.i(
                "LastWaveDecode",
                "track='${_state.value.current?.title}' audioFormats=${audioFormats.joinToString().ifBlank { "none" }}",
            )
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (isCasting) return
            val live = player
            // Ignore stale outgoing/standby player callbacks: only the
            // active player owns auto-advance. Outgoing ENDED is expected
            // after a handoff and is cleaned by cancelCrossfade().
            if (player.playbackState != playbackState) return
            val stateName = when (playbackState) {
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_READY -> "READY"
                Player.STATE_ENDED -> "ENDED"
                else -> "UNKNOWN($playbackState)"
            }
            val audioTracks = live.currentTracks.groups
                .filter { it.type == C.TRACK_TYPE_AUDIO }
                .flatMap { group ->
                    (0 until group.length).map { index ->
                        val format = group.getTrackFormat(index)
                        "${format.sampleMimeType ?: "?"}/${format.codecs ?: "?"}" +
                            ":selected=${group.isTrackSelected(index)}" +
                            ":supported=${group.isTrackSupported(index)}"
                    }
                }.joinToString().ifBlank { "none" }
            android.util.Log.i("MusicPlayer", "Playback state changed: $stateName, isPlaying=${player.isPlaying}, currentPos=${player.currentPosition}ms / ${player.duration}ms, bufferedPos=${player.bufferedPosition}ms, track='${_state.value.current?.title}', audioTracks=$audioTracks")
            if (playbackState == Player.STATE_BUFFERING) {
                // BUFFERING begins preparation; only READY ends the startup interval.
                android.util.Log.w("MusicPlayer", "Track BUFFERING / STALLED: '${_state.value.current?.title}' at ${live.currentPosition}ms (buffered=${live.bufferedPosition}ms)")
            }
            if (playbackState == Player.STATE_READY) {
                PlaybackStartupLog.prepareEnd()
                PlaybackStartupLog.ready()
                onMain { runStartupFollowUp() }
                // Started paused: nothing competes for bandwidth any more.
                onMain { if (!player.playWhenReady) releaseDeferredPreload() }
            }
            // Natural-end safety net: ExoPlayer auto-advances while a next
            // window exists, but when the queue truly ends â€” or the next
            // placeholder failed to open and ExoPlayer gave up â€” playback
            // parks in STATE_ENDED with isPlaying=false and never moves.
            // Users saw "song is over, never skips to next". Force a
            // lossless-first advance; the call is debounced and a no-op
            // when ExoPlayer already moved on.
            if (playbackState == Player.STATE_ENDED) {
                if (playRequest?.isActive == true) {
                    refresh(live)
                    return
                }
                checkpointPodcastProgress(completed = true)
                if (live.repeatMode == Player.REPEAT_MODE_ONE || _state.value.repeatMode == Player.REPEAT_MODE_ONE) {
                    onMain {
                        runCatching {
                            live.seekTo(live.currentMediaItemIndex, 0L)
                            live.prepare()
                            live.play()
                        }
                        resetPlayhead(0L, _state.value.current?.mediaIdKey())
                        _state.update { it.copy(positionMs = 0L, isPlaying = true) }
                    }
                } else {
                    android.util.Log.i("MusicPlayer", "Playback STATE_ENDED for '${_state.value.current?.title}' -> advancing to next")
                    onMain { handleNaturalTrackEnd() }
                }
            }
            refresh(live)
        }
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            // A seek flushes the sink; queued haptic pulses belong to audio that
            // will never play and the tap's timeline must re-anchor. Gapless
            // auto-transitions keep the timeline continuous.
            if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                musicHapticsController.onPositionDiscontinuity()
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            musicHapticsController.onIsPlayingChanged(isPlaying, player.volume)
            outgoingPlayer?.playWhenReady = isPlaying
            if (isPlaying) {
                onMain { releaseDeferredPreload() }
                unavailableSkipJob?.cancel()
                unavailableSkipJob = null
                player.currentMediaItem?.mediaId?.let {
                    unavailableMediaIds.remove(it)
                    unavailableAttemptCounts.remove(it)
                }
                lastPausedAtElapsedMs = 0L
                lastPausedOutputRouteKey = null
                lastRenderedOutputRouteKey = currentAudioRouteKey()
                networkChangedWhilePaused = false
                lastPausedMediaId = null
                lastPausedPositionMs = 0L
                recordSessionPlayedTrack(_state.value.current)
                resetRenderWatchdog()
            }
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, playWhenReadyChangeReason: Int) {
            // Hold focus exactly while playback is intended: requesting it
            // anywhere else just fights the other apps that own focus.
            //
            // A pause caused by a *focus change* must not abandon the request:
            // the platform only delivers AUDIOFOCUS_GAIN back to the app that
            // still owns the lost request, so abandoning here killed
            // PauseTransiently's recovery path — the song paused for a call or
            // a notification ding and never resumed. restoreAfterAudioFocus()
            // drops the request itself on the user's own pause.
            if (playWhenReady) {
                requestMediaAudioFocus()
            } else {
                if (!pausingForAudioFocus) abandonMediaAudioFocus()
                // Record pause wall-clock and active audio route even for ExoPlayer-internal pauses
                // (e.g. Bluetooth disconnect via ACTION_AUDIO_BECOMING_NOISY) so overnight pauses
                // refresh expired streams and re-anchor AudioTrack on next-day resume.
                if (lastPausedAtElapsedMs <= 0L) {
                    lastPausedAtElapsedMs = SystemClock.elapsedRealtime()
                    lastPausedOutputRouteKey = currentAudioRouteKey()
                    if (playerDelegate.isInitialized()) {
                        val pausedPos = runCatching { player.currentPosition }
                            .getOrDefault(0L)
                            .coerceAtLeast(0L)
                        if (pausedPos > 0L || player.playbackState != Player.STATE_ENDED) {
                            lastPausedMediaId = player.currentMediaItem?.mediaId
                            lastPausedPositionMs = pausedPos
                        }
                    }
                }
                if (playWhenReadyChangeReason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                    lastNoisyPauseAtElapsedMs = SystemClock.elapsedRealtime()
                    // currentAudioRouteKey() is "KIND:deviceKey"; the collector
                    // compares plain deviceKey values, so store the same shape.
                    lastNoisyPauseDeviceKey = lastPausedOutputRouteKey?.substringAfter(':')
                        ?.takeIf { it.isNotBlank() }
                }
                // A pause delivered by ExoPlayer/system (noisy, focus) must not
                // leave a stale buffering flag behind: Discord presence, remote
                // now-playing and wake-lock decisions all read it.
                if (_state.value.isBuffering) {
                    _state.update { it.copy(isBuffering = false) }
                }
            }
            // Every pause / play path (button, notification, headset, focus
            // loss, a new song) lands here: an AutoMix blend must pause and
            // resume with the transport instead of finishing on its own.
            runCatching { autoMixCoordinator.get().setTransportPaused(!playWhenReady) }
        }
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            _state.update { it.copy(speed = playbackParameters.speed, pitch = playbackParameters.pitch) }
        }
        override fun onVolumeChanged(volume: Float) {
            musicHapticsController.onIsPlayingChanged(player.isPlaying, volume)
        }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (isCasting) return
            val targetPlayer = player
            // In-place quality swap replaces the playing item with the same
            // song at the same position from a better source. It reports as
            // a playlist change but is not the queue moving on: skip history,
            // scrobble and re-resolve bookkeeping for it.
            if ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED ||
                 reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) &&
                mediaItem?.mediaId != null &&
                mediaItem.mediaId == swappingMediaId
            ) {
                swappingMediaId = null
                return
            }
            recordLocalListenSignal(reason)
            // Settle target or sanitize raw position from ExoPlayer
            val rawPos = player.currentPosition.coerceAtLeast(0L)
            val seekSettling = lastSeekTargetMs >= 0L &&
                (SystemClock.elapsedRealtime() - lastSeekAtElapsedMs <= SEEK_SETTLE_WINDOW_MS)
            val targetPos = when {
                seekSettling -> lastSeekTargetMs
                else -> if (rawPos > 1_500L && reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && !autoMixCoordinator.get().telemetry.value.isArmedOrBlending) 0L else rawPos
            }
            lastSeekTargetMs = -1L
            playheadPosMs = targetPos
            playheadWallMs = SystemClock.elapsedRealtime()
            if (mediaItem == null) return
            // Natural advances (track end, repeat-all wrap, crossfade
            // handoff) are the only transitions the explicit next()/queue-tap
            // paths don't record â€” manual seeks arrive as SEEK, not AUTO.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                recordHistory(_state.value.current?.mediaIdKey())
                // Repeat-all + shuffle wrapped to the first shuffled song after
                // playing through the queue: deal a new order, or every round
                // replays the same "shuffled" sequence.
                if (player.shuffleModeEnabled && player.repeatMode == Player.REPEAT_MODE_ALL &&
                    player.mediaItemCount > 2 &&
                    synchronized(playJournal) { playJournal.keys().size } >= player.mediaItemCount - 1 &&
                    player.currentMediaItemIndex == player.currentTimeline.getFirstWindowIndex(true)
                ) {
                    reshuffleFrom(player.currentMediaItemIndex)
                }
            }
            losslessBypassMediaIds.retainAll(setOf(mediaItem.mediaId))
            silentRecoveries.remove(mediaItem.mediaId)
            prematureEndRecoveries.remove(mediaItem.mediaId)
            if (retryMediaId != mediaItem.mediaId) {
                retryMediaId = mediaItem.mediaId
                errorRetryCount = 0
            }
            if (localMissingFallbackAttempts.size > 128) localMissingFallbackAttempts.clear()
            val currentIndex = player.currentMediaItemIndex
            resetRenderWatchdog()
            val currentTrack = mediaItem.toPlayableTrack()
            val currentQueue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).toPlayableTrack() }
            // Decrement sudden-switch undo visibility as the user moves past the first 1-2 tracks.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                _undoQueueSwitch.update { snap ->
                    if (snap == null) null
                    else if (snap.tracksRemainingBudget <= 1) null
                    else snap.copy(tracksRemainingBudget = snap.tracksRemainingBudget - 1)
                }
            }
            val activeShuffleOrder = if (player.shuffleModeEnabled && player.mediaItemCount == currentQueue.size) {
                currentPlayOrder()
            } else emptyList()
            runCatching {
                previewQueueRepository.get().updateActiveQueuePosition(
                    tracks = currentQueue,
                    index = currentIndex,
                    positionMs = 0L,
                    shuffleEnabled = player.shuffleModeEnabled,
                    shuffleOrder = activeShuffleOrder,
                )
            }
            // The stream we staged for this exact mediaId, if any. Taken
            // before the reset so the badge survives it.
            val stagedQuality = consumePendingQuality(mediaItem.mediaId)
                ?: currentTrack.mediaIdKey().let(::consumePendingQuality)
                ?: currentTrack.videoId?.let(::consumePendingQuality)
            val itemStream = mediaItem.localConfiguration?.customCacheKey?.let(preparedStreams::get)
                ?: preparedStreams.values.firstOrNull { it.url == mediaItem.localConfiguration?.uri?.toString() }
            val streamCandidate = stagedQuality ?: itemStream
            val requestedQuality = selectedStreamingQuality(latestPlaybackSettings)
            val stream = streamCandidate
                ?.takeIf { isStreamAllowedForQuality(it, requestedQuality, latestPlaybackSettings) }
                ?: findPreparedStreamFor(currentTrack, currentTrack.videoId, currentTrack.mediaIdKey() in losslessBypassMediaIds)
            val profileMismatch = streamCandidate != null &&
                !isStreamAllowedForQuality(streamCandidate, requestedQuality, latestPlaybackSettings)
            _state.update {
                it.copy(
                    current = currentTrack,
                    currentIndex = currentIndex,
                    positionMs = targetPos,
                    bufferedPositionMs = targetPlayer.bufferedPosition.coerceAtLeast(0L),
                    durationMs = effectiveDuration(targetPlayer.duration, targetPlayer, it.durationMs),
                    queue = if (currentQueue.isNotEmpty()) currentQueue else it.queue,
                    isBuffering = true,
                    error = null,
                    audioCodec = stream?.audioCodec,
                    bitrateKbps = stream?.bitrateKbps,
                    isLossless = stream?.isLossless == true,
                    bitDepth = stream?.bitDepth,
                    samplingRateKHz = if (isSpatialAudioCodec(stream?.audioCodec)) 48.0 else stream?.samplingRateKHz,
                )
            }
                decodedSampleRateHz = 0
                    stream?.let { s ->
                    publishResolvedQuality(s, expectedMediaId = mediaItem.mediaId)
                    applyDacRoutingFor(dacRateFor(s), s.audioCodec)
                    if (!s.isLossless && s.audioCodec != "DOLBY ATMOS") {
                        scheduleQualityUpgrade(
                            track = currentTrack,
                            expectedMediaId = mediaItem.mediaId,
                            generation = playRequestGeneration.get(),
                            currentStream = s,
                        )
                    }
                    scheduleBeatVerification(
                        track = currentTrack,
                        resolved = s,
                        activeVideoId = s.youtubeCandidate?.videoId ?: currentTrack.videoId.orEmpty(),
                        generation = playRequestGeneration.get(),
                    )
                } ?: run {
                    applyDacRoutingFor(currentSourceRateHz())
                }
                if (outgoingPlayer == null) cancelCrossfade()
                // Queue placeholders are intentionally non-playable until
                // their signed stream has been resolved. Resolve an item
                // before Media3 can attempt to open its lastwave:// URI.
                val prepared = stream
                    ?: findPreparedStreamFor(currentTrack, currentTrack.videoId, currentTrack.mediaIdKey() in losslessBypassMediaIds)
                val isLocal = currentTrack.isLocalTrack() || mediaItem.mediaId.startsWith("local:")
                val hasNonPlaceholderUri = mediaItem.localConfiguration?.uri?.scheme?.let { it != "lastwave" } == true
                val isStreamExpired = prepared?.isExpired() == true
                val needsResolution = !hasNonPlaceholderUri || (!isLocal && isStreamExpired) || (!isLocal && profileMismatch)
                if (needsResolution) {
                    // During lazy-player construction a restored queue is
                    // installed before the lazy value is published. Defer
                    // resolution until the first explicit playback action.
                    if (playerDelegate.isInitialized() && targetPlayer.playWhenReady) {
                        resolveAndPlayQueueItem(currentIndex)
                    }
                    return
                }
                if (currentTrack.playbackUrl != null) {
                    applicationScope.launch(Dispatchers.IO) {
                        publishLocalTrackQuality(currentTrack)
                    }
                }
                updateBitPerfectState()
                enrichUpcomingQueue(currentIndex)
                scheduleDeferredRecommendations()
                if (player.repeatMode != Player.REPEAT_MODE_ONE && _state.value.repeatMode != Player.REPEAT_MODE_ONE) {
                    val nextIndex = if (player.shuffleModeEnabled) {
                        player.nextMediaItemIndex
                    } else {
                        currentIndex + 1
                    }
                    if (nextIndex != C.INDEX_UNSET && nextIndex in 0 until player.mediaItemCount && nextIndex != currentIndex) {
                        preloadNextTrack(nextIndex, player.getMediaItemAt(nextIndex).toPlayableTrack())
                    }
                }
            }
        override fun onPlayerError(error: PlaybackException) {
            if (isCasting) return
            cancelCrossfade()
            resolutionRequests.clear()
            val currentTrack = _state.value.current
            val currentPos = player.currentPosition.coerceAtLeast(0)
            android.util.Log.e("MusicPlayer", "Playback ERROR on track '${currentTrack?.title}': code=${error.errorCodeName} (${error.errorCode}), msg=${error.message}, pos=${currentPos}ms", error)
            com.lastwave.app.diagnostics.AppLog.e(
                "MusicPlayer",
                "Playback error on '${currentTrack?.title}' by '${currentTrack?.artist}': " +
                    "code=${error.errorCodeName}(${error.errorCode}) pos=${currentPos}ms",
                error,
            )
            // A track that demonstrably played must never be auto-skipped as
            // "unavailable": mid-stream failures (throttled/rotated URLs,
            // network blips) are transient, while genuinely dead tracks fail
            // before producing audible playback. Holding with tap-to-retry
            // stops one bad stretch from eating the whole queue 3s at a time.
            val playedAudibly = currentPos >= MIN_AUDIBLE_PLAYBACK_MS
            val trackVideoId = currentTrack?.videoId
            val failedIndex = player.currentMediaItemIndex
            val failedMediaId = player.currentMediaItem?.mediaId
            val selectedMediaId = currentTrack?.mediaIdKey()
            val selectedResolution = selectedMediaId?.let(resolvingMediaIds::get)
            if (selectedResolution == playRequestGeneration.get() &&
                (selectedMediaId != failedMediaId || player.currentMediaItem?.localConfiguration?.uri?.scheme == "lastwave")
            ) return
            val rejectedStream = player.currentMediaItem
                ?.localConfiguration
                ?.customCacheKey
                ?.let(preparedStreams::get)
            val customCacheKey = player.currentMediaItem?.localConfiguration?.customCacheKey
            val isGenuineLocal = currentTrack?.isLocalTrack() == true || failedMediaId?.startsWith("local:") == true
            val failedLocalStream = isGenuineLocal && player.currentMediaItem?.localConfiguration?.uri?.scheme in setOf("file", "content")
            val isCachedManifest = player.currentMediaItem?.localConfiguration?.uri?.toString()?.let {
                it.contains("tidal_mpd") || it.contains("segdrm_mpd")
            } == true
            val failedLosslessStream = !failedLocalStream && (
                rejectedStream?.isLossless == true || customCacheKey?.startsWith("lossless:") == true ||
                    isCachedManifest || (rejectedStream == null && _state.value.isLossless)
                )
            val rejectedYouTubeCandidate = rejectedStream?.youtubeCandidate
            val videoId = rejectedYouTubeCandidate?.videoId ?: trackVideoId
            val httpStatus = error.httpStatusCodeOrNull()

            if (isGenuineLocal) {
                val localMissing = error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION
                val localAttemptKey = "$failedIndex:${failedMediaId.orEmpty()}:${currentTrack?.title.orEmpty()}"
                if (localMissing && currentTrack != null &&
                    failedIndex in 0 until player.mediaItemCount &&
                    localMissingFallbackAttempts.size < 64 &&
                    localMissingFallbackAttempts.add(localAttemptKey)
                ) {
                    // The local copy is gone (deleted download, stale path from an old build).
                    // Never eat through the queue just because a file vanished: rebuild the
                    // item without the local URL so the normal resolver streams the song by
                    // its video id or title/artist instead.
                    val healed = currentTrack.copy(playbackUrl = null, playbackMimeType = null).withYoutubeArtwork()
                    val healedItem = healed.toMediaItem()
                    android.util.Log.i(
                        "MusicPlayer",
                        "Local file missing for '${currentTrack.title}'; retrying as stream",
                    )
                    swappingMediaId = healedItem.mediaId
                    replaceMediaItemPreservingShuffle(failedIndex, healedItem)
                    _state.update { stateNow ->
                        stateNow.copy(
                            current = if (stateNow.current?.mediaIdKey() == selectedMediaId) healed else stateNow.current,
                            queue = stateNow.queue.mapIndexed { idx, t -> if (idx == failedIndex) healed else t },
                            error = null,
                        )
                    }
                    runCatching {
                        player.seekTo(failedIndex, 0L)
                        player.prepare()
                        player.play()
                    }
                    return
                }
                _state.update { it.copy(error = error.message ?: "Local file playback error (${error.errorCodeName})", isPlaying = false, isBuffering = false) }
                scheduleUnavailableMediaSkip(failedIndex, failedMediaId, failure = error, allowAutoSkip = !playedAudibly)
                return
            }

            rejectedStream?.let {
                logStreamEvent(
                    stage = "player-error",
                    stream = it,
                    retry = errorRetryCount,
                    httpStatus = httpStatus,
                    error = error,
                )
            } ?: currentTrack?.let { logResolutionFailure(it, "player-error", errorRetryCount, error) }

            if (isDecoderOrAudioSinkFailure(error) &&
                !forcePlatformDecoderFallback &&
                FfmpegCompat.isUsable &&
                errorRetryCount < MAX_PLAYBACK_RETRIES &&
                failedIndex in 0 until player.mediaItemCount
            ) {
                errorRetryCount++
                android.util.Log.w(
                    "MusicPlayer",
                    "Decoder/AudioSink failure (${error.errorCodeName}) on '${currentTrack?.title}'; falling back to platform MediaCodecAudioRenderer at ${currentPos}ms",
                )
                rebuildPlayerWithPlatformDecoderFallback(
                    failedIndex = failedIndex,
                    resumePosMs = currentPos,
                    shouldPlay = player.playWhenReady || _state.value.isPlaying,
                )
                return
            }

            if (error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
            ) {
                // Never call AudioSink.flush() off ExoPlayer's playback looper — ExoPlayer
                // flushes/rebuilds the sink safely during seekTo()/prepare()/release().
                android.util.Log.w("MusicPlayer", "AudioTrack error ${error.errorCodeName}; deferring sink reset to ExoPlayer")
            }

            val isTransientIo = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                error.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK ||
                error.errorCode == PlaybackException.ERROR_CODE_UNSPECIFIED ||
                httpStatus == 408
            val isFatalHttp = httpStatus == 401 || httpStatus == 403 || httpStatus == 404 || httpStatus == 410 || httpStatus == 416
            if (errorRetryCount == 0 && isTransientIo && !isFatalHttp && (!failedLosslessStream || playedAudibly) &&
                rejectedStream != null && !rejectedStream.isExpired() && failedIndex in 0 until player.mediaItemCount
            ) {
                errorRetryCount = 1
                android.util.Log.i("MusicPlayer", "Transient network glitch for '${currentTrack?.title}', retrying same stream at ${currentPos}ms")
                player.prepare()
                player.seekTo(failedIndex, currentPos)
                player.play()
                return
            }

            // Transport failures (expired signed URL, 401/403/410, network
            // blip) say nothing about the addon's FLAC being unplayable: the
            // addon can mint a fresh URL. Only decode/format failures may pin
            // the track to YouTube for the session.
            val losslessTransportFailure = failedLosslessStream && isTransportFailure(error)
            if (failedLosslessStream) {
                if (failedMediaId != null && !losslessTransportFailure &&
                    (errorRetryCount > 0 || !isRetryablePlaybackFailure(error))
                ) {
                    losslessBypassMediaIds += failedMediaId
                }
            } else if (!failedLocalStream && !videoId.isNullOrBlank()) {
                if (rejectedYouTubeCandidate == null || httpStatus == 403 || httpStatus == 416) {
                    innerTube.invalidateCache(videoId)
                }
                innerTube.reportPlaybackFailure(videoId, rejectedYouTubeCandidate)
                currentTrack?.playbackIdentity()?.let { identity ->
                    streamResolver.cache.invalidate(identity)
                }
                val fallbackIdentity = TrackIdentity(
                    trackId = currentTrack?.internalTrackId?.takeIf(String::isNotBlank) ?: videoId,
                    youtubeVideoId = videoId,
                )
                streamResolver.cache.invalidate(fallbackIdentity)
                streamResolver.cache.invalidate(TrackIdentity(videoId, videoId))
            }

            val confirmedUnplayable = isExplicitlyUnplayableFailure(error)
            // A track already proven unplayable before any audible playback must not
            // burn MAX_PLAYBACK_RETRIES more resolve attempts; route it straight to
            // the unavailable/skip path.
            val skipDeadImmediately = confirmedUnplayable && !playedAudibly

            if (currentTrack != null &&
                !skipDeadImmediately &&
                errorRetryCount < MAX_PLAYBACK_RETRIES &&
                (failedLocalStream || failedLosslessStream || confirmedUnplayable || isRetryablePlaybackFailure(error))
            ) {
                errorRetryCount++
                val retry = errorRetryCount
                val generation = playRequestGeneration.incrementAndGet()
                playRequest?.cancel()
                cancelActiveUpgrade()
                playRequest = applicationScope.launch(Dispatchers.IO) {
                    var retryResolutionFailure: Throwable? = null
                    try {
                        rejectedStream?.cacheKey?.let { cacheKey ->
                            runCatching { mediaCache.removeResource(cacheKey) }
                            preparedStreams.remove(cacheKey)
                        }
                        val retryDelayMs = if (failedLocalStream || (failedLosslessStream && !playedAudibly)) {
                            0L
                        } else {
                            playbackRetryDelayMs(error, retry)
                        }
                        if (retryDelayMs > 0L) delay(retryDelayMs)
                        currentCoroutineContext().ensureActive()
                        val updated = currentTrack.copy(
                            playbackUrl = null,
                            playbackMimeType = null,
                        )
                        val stream = withFallbackAttempts {
                            resolveTrackAudioStream(
                                track = updated,
                                allowLocalDownloads = false,
                                videoId = videoId,
                                allowLossless = failedMediaId !in losslessBypassMediaIds,
                                excludedLosslessUrls = if (failedLosslessStream) {
                                    setOfNotNull(rejectedStream?.url)
                                } else emptySet(),
                                // A dead stream must be replaced now: the fast
                                // module walk used to eat the whole throttle
                                // window and land on "Unable to resolve".
                                // Exception: the first retry of a lossless
                                // stream that died in transport mid-song
                                // re-asks the addon (raced against YouTube) so
                                // a hi-res listener isn't dropped to Opus by an
                                // expired URL. Before first audio the fallback
                                // plays now and the upgrade job retries the
                                // provider in the background.
                                losslessBudget = if (retry == 1 && losslessTransportFailure && playedAudibly) {
                                    LosslessBudget.Interactive
                                } else {
                                    LosslessBudget.Disabled
                                },
                            )
                        }
                        withContext(Dispatchers.Main.immediate) {
                            if (generation != playRequestGeneration.get() ||
                                player.currentMediaItemIndex != failedIndex ||
                                player.currentMediaItem?.mediaId != failedMediaId
                            ) {
                                return@withContext
                            }
                            if (failedIndex in 0 until player.mediaItemCount) {
                                registerPreparedStream(stream)
                                publishResolvedQuality(stream, expectedMediaId = failedMediaId)
                                applyDacRoutingFor(dacRateFor(stream))
                                logStreamEvent("player-retry", stream, retry = retry)
                                cacheCurrentTrackStream(stream)
                                learnQueueVideoId(failedIndex, updated, stream.youtubeCandidate?.videoId, stream.rematchedFromVideoId)
                                val retryTrack = stream.youtubeCandidate?.videoId?.takeIf { it.isNotBlank() }?.let { vid ->
                                    if (updated.videoId.isNullOrBlank() || updated.videoId == stream.rematchedFromVideoId) {
                                        updated.copy(videoId = vid, internalTrackId = vid)
                                    } else updated
                                } ?: updated
                                val retryItem = retryTrack.toMediaItem(stream)
                                swappingMediaId = retryItem.mediaId
                                lastSeekTargetMs = currentPos
                                lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
                                replaceMediaItemPreservingShuffle(failedIndex, retryItem)
                                player.seekTo(failedIndex, currentPos)
                                player.prepare()
                                player.play()
                                preloadNextQueueItem(failedIndex)
                                if (!stream.isLossless && stream.audioCodec != "DOLBY ATMOS") {
                                    scheduleQualityUpgrade(
                                        track = retryTrack,
                                        expectedMediaId = retryItem.mediaId,
                                        generation = generation,
                                        currentStream = stream,
                                    )
                                }
                                scheduleBeatVerification(
                                    track = retryTrack,
                                    resolved = stream,
                                    activeVideoId = stream.youtubeCandidate?.videoId ?: retryTrack.videoId.orEmpty(),
                                    generation = generation,
                                )
                            }
                        }
                        return@launch
                    } catch (e: Throwable) {
                        if (e is CancellationException &&
                            (e !is com.lastwave.app.playback.resolve.StaleResolveException ||
                                !currentCoroutineContext().isActive ||
                                generation != playRequestGeneration.get())
                        ) {
                            throw e
                        }
                        retryResolutionFailure = e
                        logResolutionFailure(currentTrack, "player-retry-resolve", retry, e)
                    }
                    withContext(Dispatchers.Main.immediate) {
                        if (generation != playRequestGeneration.get() ||
                            player.currentMediaItemIndex != failedIndex ||
                            player.currentMediaItem?.mediaId != failedMediaId
                        ) {
                            return@withContext
                        }
                        val retryProvenUnplayable = retryResolutionFailure != null &&
                            isExplicitlyUnplayableFailure(retryResolutionFailure)
                        // Mid-track death: keep the song alive. The single
                        // retry above was the fast path; this keeps
                        // re-resolving in place instead of stopping the track
                        // with "Unable to resolve".
                        if ((playedAudibly || isTransportFailure(error)) &&
                            !retryProvenUnplayable &&
                            !confirmedUnplayable &&
                            !isUnsupportedMediaFailure(error) &&
                            failedMediaId != null
                        ) {
                            startPlaybackRecoveryLoop(
                                failedIndex = failedIndex,
                                failedMediaId = failedMediaId,
                                track = currentTrack,
                                videoId = videoId,
                                generation = generation,
                                resumePositionMs = currentPos,
                                failedLosslessStream = failedLosslessStream,
                                rejectedUrl = rejectedStream?.url,
                            )
                            return@withContext
                        }
                        _state.update { it.copy(error = error.message ?: "Playback error (${error.errorCodeName})", isBuffering = false) }
                        scheduleUnavailableMediaSkip(
                            failedIndex = failedIndex,
                            failedMediaId = failedMediaId,
                            expectedGeneration = generation,
                            failure = retryResolutionFailure ?: error,
                            // Only a proven-dead/unsupported source may skip.
                            // Network failures keep the song and pause with a
                            // retry message instead of consuming the queue.
                            allowAutoSkip = retryProvenUnplayable ||
                                confirmedUnplayable ||
                                isUnsupportedMediaFailure(error),
                            exhausted = true,
                        )
                    }
                }
                _state.update { it.copy(isBuffering = true, error = null) }
                return
            }

            // Retries weren't even attempted (non-retryable error, or already
            // exhausted on a previous one). A track that was audibly playing
            // still goes through the keep-alive loop rather than stopping.
            if ((playedAudibly || isTransportFailure(error)) &&
                !confirmedUnplayable &&
                !isUnsupportedMediaFailure(error) &&
                currentTrack != null &&
                failedMediaId != null
            ) {
                startPlaybackRecoveryLoop(
                    failedIndex = failedIndex,
                    failedMediaId = failedMediaId,
                    track = currentTrack,
                    videoId = videoId,
                    generation = playRequestGeneration.get(),
                    resumePositionMs = currentPos,
                    failedLosslessStream = failedLosslessStream,
                    rejectedUrl = rejectedStream?.url,
                )
                return
            }
            _state.update { it.copy(error = error.message ?: "Playback error (${error.errorCodeName})", isBuffering = false) }
            val retriesExhausted = errorRetryCount >= MAX_PLAYBACK_RETRIES
            scheduleUnavailableMediaSkip(
                failedIndex,
                failedMediaId,
                failure = error,
                allowAutoSkip = confirmedUnplayable || shouldAutoSkipForPlaybackError(error, playedAudibly, confirmedUnplayable),
                exhausted = retriesExhausted,
            )
        }
    }

    // USB exclusive output is engaged from [applyDacRoutingFor] while
    // Bit-Perfect (or the USB Exclusive toggle) is on and a DAC is granted.
    // The sink graph is always NativeProcessingAudioSink so exclusive can
    // start mid-session without rebuilding ExoPlayer.
    private fun createAudioMediaSourceFactory(dataSourceFactory: DataSource.Factory): MediaSource.Factory {
        val drmProvider = DrmSessionManagerProvider { mediaItem ->
            val stream = mediaItem.localConfiguration?.customCacheKey?.let(preparedStreams::get)
            val descriptor = stream?.segmentedDrm
            if (descriptor?.drm == null) DrmSessionManager.DRM_UNSUPPORTED
            else moduleDrmFactory.sessionManagerFor(descriptor)
        }
        val defaultFactory = DefaultMediaSourceFactory(appContext, extractorsFactory)
            .setDataSourceFactory(dataSourceFactory)
            .setDrmSessionManagerProvider(drmProvider)
        val dashFactory = DashMediaSource.Factory(dataSourceFactory)
            .setManifestParser(com.lastwave.app.data.plugin.AlacDashManifestParser())
            .setDrmSessionManagerProvider(drmProvider)

        return object : MediaSource.Factory {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                val config = mediaItem.localConfiguration
                val mimeType = config?.mimeType.orEmpty()
                val extension = config?.uri?.lastPathSegment
                    ?.substringBefore('?')
                    ?.substringAfterLast('.', "")
                    ?.lowercase()
                    .orEmpty()
                val prepared = config?.customCacheKey?.let(preparedStreams::get)
                val isDash = mimeType == MimeTypes.APPLICATION_MPD ||
                    mimeType.contains("dash", ignoreCase = true) ||
                    extension == "mpd" ||
                    prepared?.mimeType == MimeTypes.APPLICATION_MPD ||
                    prepared?.segmentedDrm != null
                return if (isDash) {
                    dashFactory.createMediaSource(mediaItem)
                } else {
                    defaultFactory.createMediaSource(mediaItem)
                }
            }

            override fun getSupportedTypes(): IntArray = defaultFactory.supportedTypes

            override fun setDrmSessionManagerProvider(
                provider: DrmSessionManagerProvider,
            ): MediaSource.Factory {
                defaultFactory.setDrmSessionManagerProvider(provider)
                dashFactory.setDrmSessionManagerProvider(provider)
                return this
            }

            override fun setLoadErrorHandlingPolicy(
                policy: LoadErrorHandlingPolicy,
            ): MediaSource.Factory {
                defaultFactory.setLoadErrorHandlingPolicy(policy)
                dashFactory.setLoadErrorHandlingPolicy(policy)
                return this
            }
        }
    }

    internal fun createPlayer(
        engineProvider: () -> NativeAudioEngine? = { null },
        effects: AudioEffectsEngine = audioEffectsEngine,
        handleAudioFocus: Boolean = true,
    ): ExoPlayer {
        playbackBandwidthSampling.value
        val resolving = ResolvingDataSource.Factory(playbackDataSourceFactory) { dataSpec ->
            try {
            val placeholder = dataSpec.uri.takeIf { it.scheme == "lastwave" }
            var lastPlaceholderFailure: Throwable? = null
            val resolvedPlaceholder = placeholder?.let { uri ->
                val videoId = uri.lastPathSegment.takeIf { uri.host == "youtube" }
                val title = uri.getQueryParameter("title").orEmpty()
                val artist = uri.getQueryParameter("artist").orEmpty()

                val track = when {
                    !videoId.isNullOrBlank() -> _state.value.queue.firstOrNull {
                        it.videoId == videoId && (title.isBlank() || it.title == title)
                    } ?: _state.value.current?.takeIf {
                        it.videoId == videoId && (title.isBlank() || it.title == title)
                    } ?: _state.value.queue.firstOrNull { it.videoId == videoId && title.isBlank() }
                        ?: PlayableTrack(
                            title = title,
                            artist = artist,
                            videoId = videoId,
                            internalTrackId = streamResolver.playback.requested
                                ?.takeIf { it.youtubeVideoId == videoId }
                                ?.trackId,
                        )
                    // Queue rows without a video id: Media3 can open the next one
                    // before its transition, so match on the row's own title and
                    // artist. Never fall back to whatever is currently playing.
                    else -> (_state.value.queue.asSequence() + listOfNotNull(_state.value.current))
                        .firstOrNull { it.videoId.isNullOrBlank() && it.title == title && it.artist == artist }
                        ?: PlayableTrack(title = title, artist = artist).takeIf { title.isNotBlank() }
                }?.let { resolvedTrack ->
                    resolvedTrack.copy(durationMs = resolvedTrack.durationMs ?: findKnownDuration(resolvedTrack))
                } ?: throw java.io.IOException("Refusing title-only placeholder resolve")
                // Media3 can open the next item before its transition callback.
                // Resolve queue placeholders on its loader thread as well.
                val placeholderKey = track.mediaIdKey() + "|" + track.title + "|" + track.artist
                val cooldownUntil = placeholderResolveCooldownUntilMs[placeholderKey] ?: 0L
                if (SystemClock.elapsedRealtime() < cooldownUntil) {
                    throw java.io.IOException(
                        "No playable match found for ${track.title} by ${track.artist} (resolution cooldown)",
                    )
                }
                val bypassLossless = track.mediaIdKey() in losslessBypassMediaIds
                // An already-prepared stream for this track skips the blocking
                // re-resolve entirely (worst-case loader stall was 30-90s).
                val preparedHit = findPreparedStreamFor(track, videoId, bypassLossless)
                    ?.takeUnless { hit ->
                        val resolvedId = hit.youtubeCandidate?.videoId
                        (!videoId.isNullOrBlank() && resolvedId != null && resolvedId != videoId) ||
                            !doesPreparedStreamDescribeTrack(track, hit)
                    }
                if (preparedHit != null) {
                    android.util.Log.i("MusicPlayer", "[MEDIA3] loader prepared-hit '${track.title}' key=${preparedHit.cacheKey}")
                    applicationScope.launch(Dispatchers.Main.immediate) {
                        stagePendingQuality(track.mediaIdKey(), preparedHit)
                        track.videoId?.let { stagePendingQuality(it, preparedHit) }
                    }
                    preparedHit
                } else {
                    runCatching {
                        runBlocking(Dispatchers.IO) {
                            withTimeoutOrNull(8_000L) {
                                resolveTrackAudioStreamWithRetry(
                                    track,
                                    track.videoId,
                                    allowLossless = false,
                                    losslessBudget = LosslessBudget.Disabled,
                                    // An upcoming item claiming playback is rejected as stale,
                                    // retried by Media3 every 5 s, and ended up marked lossless-bypass.
                                    claimPlayback = track.mediaIdKey() == _state.value.current?.mediaIdKey(),
                                )
                            }?.also { resolved ->
                                placeholderResolveAttempts.remove(placeholderKey)
                                placeholderResolveCooldownUntilMs.remove(placeholderKey)
                                placeholderUnplayableReported.remove(placeholderKey)
                                logStreamEvent("loader-prepared", resolved, retry = 0)
                                android.util.Log.i("MusicPlayer", "[MEDIA3] loader resolved '${track.title}' key=${resolved.cacheKey} codec=${resolved.audioCodec}")
                                applicationScope.launch(Dispatchers.Main.immediate) {
                                    registerPreparedStream(resolved)
                                    stagePendingQuality(track.mediaIdKey(), resolved)
                                    track.videoId?.let { stagePendingQuality(it, resolved) }
                                    val isCurrentlyPlaying = track.mediaIdKey() == _state.value.current?.mediaIdKey()
                                    if (isCurrentlyPlaying) {
                                        publishResolvedQuality(resolved, expectedMediaId = track.mediaIdKey())
                                        // The loader starts instantly on YouTube/local; if the user wants
                                        // lossless/hi-res, promote ONCE cleanly in the background.
                                        val reqQuality = selectedStreamingQuality(latestPlaybackSettings)
                                        if (!bypassLossless && !resolved.isLossless && resolved.audioCodec != "DOLBY ATMOS" &&
                                            reqQuality >= LosslessMusicApi.QUALITY_CD_LOSSLESS
                                        ) {
                                            scheduleQualityUpgrade(
                                                track = track,
                                                expectedMediaId = track.mediaIdKey(),
                                                generation = playRequestGeneration.get(),
                                                currentStream = resolved,
                                            )
                                        }
                                        scheduleBeatVerification(
                                            track = track,
                                            resolved = resolved,
                                            activeVideoId = resolved.youtubeCandidate?.videoId ?: track.videoId.orEmpty(),
                                            generation = playRequestGeneration.get(),
                                        )
                                    }
                                    learnQueueVideoId(-1, track, resolved.youtubeCandidate?.videoId, resolved.rematchedFromVideoId)
                                }
                            }
                        }
                    }.getOrElse { failure ->
                        losslessBypassMediaIds += track.mediaIdKey()
                        lastPlaceholderFailure = failure
                        val attempts = placeholderResolveAttempts.merge(placeholderKey, 1, Int::plus) ?: 1
                        val explicit = isExplicitlyUnplayableFailure(failure)
                        // One log entry is enough; the old code logged 117 identical
                        // failures into the flight recorder over 11 minutes.
                        if (attempts == 1 || attempts == 3 || attempts % 10 == 0) {
                            logResolutionFailure(track, "loader-resolve", attempts, failure)
                        }
                        val maxAttempts = if (explicit) 1 else 2
                        if (attempts >= maxAttempts) {
                            placeholderResolveCooldownUntilMs[placeholderKey] =
                                SystemClock.elapsedRealtime() + 5 * 60_000L
                            if (placeholderUnplayableReported.size > 200) placeholderUnplayableReported.clear()
                            if (placeholderUnplayableReported.add(placeholderKey)) {
                                com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                                    action = "placeholder_unplayable",
                                    detail = "track='${track.title.take(40)}' attempts=$attempts explicit=$explicit " +
                                        "error=${(failure.message ?: failure.javaClass.simpleName).take(100)}",
                                    result = "skipping_or_holding",
                                )
                                onMain {
                                    val snapshot = _state.value
                                    val currentKey = snapshot.current?.mediaIdKey()
                                    val activeMediaId = player.currentMediaItem?.mediaId
                                    if (currentKey == track.mediaIdKey() || activeMediaId == track.mediaIdKey()) {
                                        val failedIndex = player.currentMediaItemIndex
                                            .takeIf { it in 0 until player.mediaItemCount } ?: snapshot.currentIndex
                                        scheduleUnavailableMediaSkip(
                                            failedIndex = failedIndex,
                                            failedMediaId = activeMediaId ?: track.mediaIdKey(),
                                            expectedGeneration = playRequestGeneration.get(),
                                            failure = failure,
                                            allowAutoSkip = true,
                                            exhausted = true,
                                        )
                                    }
                                }
                            }
                        }
                        null
                    }
                }
            }
            if (placeholder != null && resolvedPlaceholder == null) {
                throw java.io.IOException(
                    "Unable to resolve stream for ${placeholder.getQueryParameter("title") ?: placeholder}",
                    lastPlaceholderFailure,
                )
            }
            val stream = resolvedPlaceholder ?: dataSpec.key?.let(preparedStreams::get)
                ?: preparedStreams.values.firstOrNull { it.url == dataSpec.uri.toString() }
            if (stream?.isExpired() == true) {
                throw java.io.IOException("Signed stream expired before open")
            }
            when {
                resolvedPlaceholder != null -> dataSpec.buildUpon()
                    .setUri(resolvedPlaceholder.url)
                    .setKey(resolvedPlaceholder.cacheKey)
                    .build()
                    .withRequestHeaders(mediaRequestHeaders(resolvedPlaceholder))
                stream != null -> dataSpec.withRequestHeaders(mediaRequestHeaders(stream))
                // Unmatched URLs (DASH segments, redirects) get neutral headers only.
                else -> dataSpec
            }
            } catch (io: java.io.IOException) {
                throw io
            } catch (err: Throwable) {
                throw java.io.IOException(err.message ?: "Stream resolution failed", err)
            }
        }
        // The standby becomes the active player after every crossfade /
        // AutoMix / stream-upgrade swap and stays active for the following
        // songs, so it needs the same deep buffer: the old 15-30s window ran
        // dry on any network dip and stalled songs mid-way.
        val baseLoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 35_000,
                /* maxBufferMs = */ 90_000,
                /* bufferForPlaybackMs = */ 450,
                /* bufferForPlaybackAfterRebufferMs = */ 1_500,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(20_000, true)
            .build()
        var builtSink: NativeProcessingAudioSink? = null
        // One haptics analyser per player sink. It is fed from
        // NativeProcessingAudioSink.handleBuffer: Media3 1.2.1 drops custom
        // AudioProcessors on its float output path, so a DefaultAudioSink tap
        // never receives audio here.
        val hapticTaps = mutableListOf<com.lastwave.app.playback.haptics.MusicHapticsAnalyzer>()
        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): androidx.media3.exoplayer.audio.AudioSink {
                val bufferSizing = OutputBufferSizing()
                fun pcmSink(floatOutput: Boolean) = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(floatOutput)
                    .setEnableAudioTrackPlaybackParams(true)
                    .setAudioCapabilities(AudioCapabilities.getCapabilities(context))
                    .setAudioTrackBufferSizeProvider(bufferSizing)
                    .build()
                val fallbackSink = pcmSink(floatOutput = false)
                val engine = runCatching(engineProvider).getOrNull()
                val enhancedSink = try {
                    pcmSink(floatOutput = !forcePlatformDecoderFallback)
                } catch (error: Exception) {
                    android.util.Log.w("MusicPlayer", "Enhanced audio sink unavailable; using PCM16", error)
                    effects.setFallbackRequired(true)
                    pcmSink(floatOutput = false)
                } catch (error: LinkageError) {
                    android.util.Log.w("MusicPlayer", "Enhanced audio sink linkage failed; using PCM16", error)
                    effects.setFallbackRequired(true)
                    pcmSink(floatOutput = false)
                }
                if (engine?.isAvailable == true) {
                    effects.setFallbackRequired(false)
                } else {
                    effects.setFallbackRequired(true)
                }
                val processorEngine = engine ?: nativeAudioEngine.get()
                val sink = NativeProcessingAudioSink(
                    enhancedDelegate = enhancedSink,
                    fallbackDelegate = fallbackSink,
                    processor = NativePcmAudioProcessor(processorEngine),
                    outputBufferSizing = bufferSizing,
                    onPlatformEffectsRequired = effects::setFallbackRequired,
                    usbOutput = if (handleAudioFocus) UsbBitPerfectOutput(audioManager) else null,
                    // The crossfade standby must not share the DAC. Its
                    // volume is 0, and a second configure() retunes the clock
                    // to the next track (44.1 PCM written into a 96 kHz alt).
                    exclusiveUsb = if (handleAudioFocus) exclusiveUsbOutput else null,
                    // Both decks: after an overlap swap the standby is the one
                    // playing. applyDacRoutingFor lets only the live deck claim it.
                    internalDirect = internalDirectOutput,
                    onInternalDirectLost = { positionUs ->
                        onMain { reanchorAfterInternalDirectLoss(positionUs) }
                    },
                    loudness = LoudnessStage(loudnessPrefs.settings, loudnessAlbumKey),
                ).also { createdSink ->
                    createdSink.hapticsAnalyzer = musicHapticsController.createAnalyzer().also(hapticTaps::add)
                    createdSink.djCrossoverProcessor = if (handleAudioFocus) {
                        primaryCrossoverProcessor
                    } else {
                        secondaryCrossoverProcessor
                    }
                    createdSink.onConfiguredFormat = { rateHz, _, _ ->
                        // The crossfade standby arms early and configures its
                        // sink while the OUTGOING track is still the live one.
                        // Only the active player may publish sample rate and
                        // re-settle bit-perfect/system volume, otherwise the
                        // next track's rate lands on the current track's pill.
                        if (handleAudioFocus && (activePlayer == null || (playerDelegate.isInitialized() && activePlayer === playerDelegate.value))) {
                            onDecodedPcmFormatConfigured(rateHz)
                        }
                    }
                    createdSink.bitDepthHintProvider = {
                        val stateSnapshot = _state.value
                        val hintRate = stateSnapshot.samplingRateKHz
                            ?: (if (decodedSampleRateHz > 0) decodedSampleRateHz / 1000.0 else 0.0)
                        // Output sizing biases UP safely: an unknown depth must not size a
                        // 16-bit output that would truncate a true 24-bit source,
                        // so only a genuinely reported depth is used as-is and
                        // everything else falls through to the up-biasing
                        // rate guess. A reported 16 is trusted even at >48kHz â€”
                        // 16/96 and 16/192 are real, and the sources no longer
                        // send a placeholder 16.
                        val hintKnown = stateSnapshot.bitDepth?.takeIf { it > 0 }
                        val fallbackDepth: Int? = when {
                            hintRate > 192.0 -> 32
                            hintRate > 48.0 -> 24
                            else -> null
                        }
                        parseQualityFromCodec(stateSnapshot.audioCodec)?.substringBefore('/')?.toIntOrNull()
                            ?: hintKnown
                            ?: inferBitDepth(stateSnapshot.copy(bitDepth = hintKnown))
                            ?: fallbackDepth
                    }
                    val isSpatial = isSpatialAudioCodec(_state.value.audioCodec)
                    createdSink.setBitPerfectRequested(!isSpatial && bitPerfectEnabled)
                    createdSink.syncExclusiveUsb(handleAudioFocus && !isSpatial && exclusiveUsbWanted())
                    createdSink.syncInternalDirect(handleAudioFocus && !isSpatial && internalDirectWanted())
                    if (forcePlatformDecoderFallback) {
                        createdSink.forcePcm16CompatibilityOutput("Platform decoder fallback active")
                    }
                    audioSinks.add(createdSink)
                    runCatching {
                        routedDacDeviceId?.let { id -> findOutputDevice(id)?.let(createdSink::setPreferredDevice) }
                    }
                }
                builtSink = sink
                return sink
            }

            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>,
            ) {
                // Hardware/platform Dolby Atmos & Spatial audio MediaCodec renderer:
                // Placed ahead of FFmpeg so Android's native Dolby Atmos HAL and Spatializer
                // decode E-AC-3 JOC with hardware dialogue normalization, full volume
                // (no -8 dB FFmpeg downmix attenuation), and system spatial virtualization.
                // Standard codecs (FLAC, Opus, AAC, MP3, Vorbis) return FORMAT_UNSUPPORTED_TYPE
                // here so FFmpeg retains priority for them.
                val dolbySpatialRenderer = object : MediaCodecAudioRenderer(
                    context,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    audioSink,
                ) {
                    override fun supportsFormat(
                        mediaCodecSelector: MediaCodecSelector,
                        format: androidx.media3.common.Format,
                    ): Int {
                        val mime = format.sampleMimeType?.lowercase().orEmpty()
                        val isDolbyOrSpatial = mime.contains("eac3") || mime.contains("ec-3") ||
                            mime.contains("ac-3") || mime.contains("ac3") || mime.contains("ac4") ||
                            mime.contains("mha1") || mime.contains("mhm1")
                        if (!isDolbyOrSpatial) {
                            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
                        }
                        return super.supportsFormat(mediaCodecSelector, format)
                    }
                }
                out.add(dolbySpatialRenderer)

                super.buildAudioRenderers(
                    context,
                    extensionRendererMode,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    audioSink,
                    eventHandler,
                    eventListener,
                    out,
                )
                // Explicit software decoder fallback for MediaTek / ColorOS,
                // bypassed when automatic platform decoder fallback is engaged.
                val useFfmpeg = FfmpegCompat.isUsable && !forcePlatformDecoderFallback
                if (useFfmpeg) try {
                    // Direct dependency (org.jellyfin.media3:media3-ffmpeg-decoder):
                    // construct it typed instead of via reflection.
                    out.add(
                        androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer(eventHandler, eventListener, audioSink),
                    )
                } catch (_: Throwable) {
                }
            }
        }.apply {
            // FFmpeg-first decoding unless runtime fallback switched to the
            // platform MediaCodecAudioRenderer after an FFmpeg/sink error.
            setExtensionRendererMode(
                if (FfmpegCompat.isUsable && !forcePlatformDecoderFallback) {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                } else {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                },
            )
            setEnableDecoderFallback(true)
            setEnableAudioTrackPlaybackParams(false)
            setMediaCodecSelector(accurateAudioMediaCodecSelector)
        }

        return ExoPlayer.Builder(appContext, renderersFactory)
            .setMediaSourceFactory(createAudioMediaSourceFactory(resolving))
            .setLoadControl(baseLoadControl)
            // Decode from a sync point but discard audio before the requested time.
            // Addon DASH segments are 10 s, so CLOSEST_SYNC could land seconds early.
            .setSeekParameters(SeekParameters.EXACT)
            .build().apply {
                musicHapticsController.registerPlayerTaps(this, hapticTaps)
                // Feed ReplayGain container tags into loudness normalization.
                // Additive listener: never touches playback, 0 dB without tags.
                addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                    override fun onAudioPositionAdvancing(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        playoutStartSystemTimeMs: Long,
                    ) {
                        if (activePlayer != null && this@apply !== activePlayer) return
                        if (eventTime.windowIndex != currentMediaItemIndex) return
                        PlaybackStartupLog.audioAdvancing(playoutStartSystemTimeMs)
                    }

                    override fun onLoadError(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                        mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
                        error: java.io.IOException,
                        wasCanceled: Boolean,
                    ) {
                        if (wasCanceled || this@apply !== activePlayer) return
                        if (eventTime.windowIndex != currentMediaItemIndex) return
                        rescueFailingProviderStream(this@apply, error)
                    }

                    override fun onAudioInputFormatChanged(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        format: androidx.media3.common.Format,
                    ) {
                        // Crossfade standby or background players must NEVER publish format or rate to active state.
                        if (!handleAudioFocus || (activePlayer != null && this@apply !== activePlayer)) return
                        // Only the live player feeds the process-wide AudioFX gain: the standby's
                        // next-track tags used to replace the playing track's correction.
                        runCatching { effects.setReplayGainFromFormat(format) }
                        // Pre-buffering of the next track in the playlist must NOT leak into the active track's quality pill.
                        if (eventTime.windowIndex != currentMediaItemIndex) return
                        val rateHz = format.sampleRate
                        val sampleMime = format.sampleMimeType?.lowercase().orEmpty()
                        val detectedCodec = when {
                            sampleMime.contains("eac3") || sampleMime.contains("ec-3") ||
                                sampleMime.contains("ac-3") || sampleMime.contains("ac3") -> "DOLBY ATMOS"
                            sampleMime.contains("mha1") || sampleMime.contains("mhm1") -> "SPATIAL AUDIO"
                            sampleMime.contains("opus") -> "OPUS"
                            sampleMime.contains("flac") -> "FLAC"
                            sampleMime.contains("mp4a") || sampleMime.contains("aac") -> "AAC"
                            sampleMime.contains("mp3") || sampleMime.contains("mpeg") -> "MP3"
                            else -> null
                        }
                        val bitrate = format.bitrate.takeIf { it > 0 }?.let { (it + 500) / 1000 }
                        _state.update { snapshot ->
                            var updated = snapshot
                            val isSpatial = isSpatialAudioCodec(detectedCodec) || isSpatialAudioCodec(updated.audioCodec)
                            if (isSpatial) {
                                decodedSampleRateHz = 48000
                                updated = updated.copy(samplingRateKHz = 48.0)
                            } else if (rateHz > 0) {
                                decodedSampleRateHz = rateHz
                                val kHz = rateHz / 1000.0
                                if (updated.samplingRateKHz != kHz) updated = updated.copy(samplingRateKHz = kHz)
                            }
                            // The pill describes the SONG, not the decoder.
                            // format.pcmEncoding is the decoder's OUTPUT width: a
                            // 24-bit FLAC routinely decodes to 16-bit PCM on a
                            // device whose decoder (or mixer) cannot carry more,
                            // so reading it here reported the phone's limits as
                            // the file's depth. Only the source depth already
                            // resolved by publishResolvedQuality / the local
                            // retriever is used, through the shared hi-res rule
                            // (a rate above 48kHz is 24-bit in practice, so a
                            // reported 16 is corrected there).
                            val manifestDepth = player.currentMediaItem?.localConfiguration?.customCacheKey
                                ?.let(preparedStreams::get)?.url
                                ?.let { runCatching { renditionDepthFromStreamUrl(it) }.getOrNull() }
                            val sourceDepth = manifestDepth
                                ?: resolveDepthForDisplay(
                                    updated.bitDepth,
                                    updated.samplingRateKHz ?: (if (rateHz > 0) rateHz / 1000.0 else null),
                                ) ?: parseQualityFromCodec(updated.audioCodec)?.substringBefore('/')?.toIntOrNull()
                              ?: if ((detectedCodec == "FLAC" || updated.isLossless) && rateHz > 48_000) 24 else null
                            if (isSpatialAudioCodec(detectedCodec)) {
                                updated = updated.copy(audioCodec = detectedCodec, isLossless = false)
                            } else if (!isSpatialAudioCodec(updated.audioCodec) && detectedCodec != null) {
                                val currentCodec = updated.audioCodec?.uppercase(java.util.Locale.ROOT).orEmpty()
                                val currentIsExplicit = isExplicitQuality(updated.audioCodec, updated.bitDepth, updated.samplingRateKHz)
                                val detectedBadge = when {
                                    detectedCodec == "FLAC" && rateHz > 0 && sourceDepth != null -> {
                                        "$sourceDepth/${formatSampleRateKHz(rateHz / 1000.0)}kHz"
                                    }
                                    detectedCodec == "FLAC" &&
                                        ((sourceDepth ?: 0) > 16 || rateHz > 48_000) -> "HI-RES FLAC"
                                    else -> detectedCodec
                                }
                                // The decoder MIME is the truth for lossy audio.
                                // A stale pill ("MP3 60 kbps") left over from the
                                // previous track must never survive a decoder that
                                // now says OPUS/AAC: it also blocked honest
                                // bitrate upgrades from showing at all.
                                val finalCodec = if (detectedCodec == "FLAC") {
                                    if (detectedBadge == "FLAC" && currentIsExplicit && updated.audioCodec?.contains("/") == true) {
                                        updated.audioCodec
                                    } else {
                                        detectedBadge
                                    }
                                } else {
                                    detectedBadge
                                }
                                val codecMatchesDecoder = currentCodec == detectedCodec ||
                                    (detectedCodec == "AAC" && currentCodec.startsWith("AAC"))
                                // format.bitrate is the decoder's measured rate. Prefer
                                // it; only reuse the resolved stream's rate when the
                                // pill described this same codec. A nominal fallback
                                // keeps a real codec from displaying with no rate.
                                val lossyBitrate = bitrate
                                    ?: updated.bitrateKbps.takeIf { codecMatchesDecoder }
                                    ?: when (detectedCodec) {
                                        "OPUS" -> 160
                                        else -> null
                                    }
                                updated = updated.copy(
                                    audioCodec = finalCodec,
                                    bitDepth = manifestDepth ?: updated.bitDepth ?: sourceDepth,
                                    bitrateKbps = if (detectedCodec == "FLAC") (updated.bitrateKbps ?: bitrate) else lossyBitrate,
                                    isLossless = detectedCodec == "FLAC",
                                )
                            }
                            android.util.Log.i("MusicPlayer", "AudioInputFormatChanged: mime=${format.sampleMimeType}, rate=${rateHz}Hz, bitrate=${format.bitrate}, detectedCodec=$detectedCodec -> qualityPill=[codec=${updated.audioCodec}, depth=${updated.bitDepth}, bitrate=${updated.bitrateKbps}kbps, rate=${updated.samplingRateKHz}kHz]")
                            updated
                        }
                        if (isSpatialAudioCodec(detectedCodec)) {
                            onMain { applyDacRoutingFor(48000, detectedCodec) }
                        }
                    }
                })
                // Focus is app-owned (see requestMediaAudioFocus): Media3's
                // automatic handling answers a transient loss with a playback
                // suppression that freezes the clock behind a pause icon and
                // never recovers when the holder withholds AUDIOFOCUS_GAIN.
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .setAllowedCapturePolicy(C.ALLOW_CAPTURE_BY_ALL)
                        .build(),
                    /* handleAudioFocus = */ false,
                )
                setHandleAudioBecomingNoisy(true)
                setWakeMode(C.WAKE_MODE_NETWORK)
                addListener(object : Player.Listener {
                    override fun onAudioSessionIdChanged(audioSessionId: Int) {
                        effects.attach(audioSessionId)
                        runCatching { systemEffectsBridge.onSessionChanged(audioSessionId) }
                        musicHapticsController.onAudioSessionIdChanged(audioSessionId)
                    }
                })
            }.also { playerInstance ->
                builtSink?.let { s -> playerToSink[playerInstance] = s }
            }
    }

    private fun onDecodedPcmFormatConfigured(rateHz: Int) {
        if (rateHz <= 0) return
        // The sink's format.pcmEncoding (the callback's second argument) is the
        // DECODER's output width, not the song's depth, and is deliberately
        // dropped: the bundled FFmpeg decoder only ever emits
        // ENCODING_PCM_16BIT or ENCODING_PCM_FLOAT, so treating it as source
        // depth relabelled every 24-bit track as 16-bit a moment after playback
        // started. Only the sample rate (preserved end to end) is recorded; the
        // pill's depth comes from publishResolvedQuality / the local retriever,
        // which describe the song itself.
        decodedSampleRateHz = rateHz
        val rateKHz = rateHz / 1000.0
        _state.update { current ->
            val isSpatial = isSpatialAudioCodec(current.audioCodec)
            if (isSpatial) return@update current
            if (current.samplingRateKHz == rateKHz) current else current.copy(samplingRateKHz = rateKHz)
        }
        updateBitPerfectState()
    }

    internal val playerDelegate = ResettableLazy {
        createPlayer({ nativeAudioEngine.get() }, audioEffectsEngine, true)
            .also { restoredPlayer ->
                activePlayer = restoredPlayer
                musicHapticsController.bindToPlayer(restoredPlayer)
                restoredPlayer.addListener(listener)
                val restoredSession = pendingRestoredSession
                pendingRestoredSession = null
                if (restoredSession != null && restoredSession.queue.isNotEmpty()) {
                    val restoredIndex = restoredSession.currentIndex.coerceIn(restoredSession.queue.indices)
                    val restoredPos = restoredSession.positionMs.coerceAtLeast(0L)
                    if (restoredPos > 0L) {
                        lastSeekTargetMs = restoredPos
                        lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
                    }
                    restoredPlayer.setMediaItems(
                        restoredSession.queue.map(PlayableTrack::toMediaItem),
                        restoredIndex,
                        restoredPos,
                    )
                    if (restoredSession.shuffleEnabled && restoredSession.queue.size > 1) {
                        // Resume the same shuffle instead of a fresh one that
                        // replays songs already heard before the restart.
                        val saved = restoredSession.shuffleOrder
                        val order = if (saved.size == restoredSession.queue.size &&
                            saved.sorted() == restoredSession.queue.indices.toList()
                        ) {
                            saved
                        } else {
                            listOf(restoredIndex) + restoredSession.queue.indices.filter { it != restoredIndex }.shuffled()
                        }
                        runCatching {
                            restoredPlayer.setShuffleOrder(DefaultShuffleOrder(order.toIntArray(), Random.nextLong()))
                        }
                    }
                    restoredPlayer.shuffleModeEnabled = restoredSession.shuffleEnabled
                    restoredPlayer.repeatMode = restoredSession.repeatMode.takeIf {
                        it in Player.REPEAT_MODE_OFF..Player.REPEAT_MODE_ALL
                    } ?: _state.value.repeatMode
                    val restoredSpeed = restoredSession.speed.coerceIn(0.25f, 3f)
                    val restoredPitch = restoredSession.pitch.coerceIn(0.25f, 3f)
                    restoredPlayer.playbackParameters = PlaybackParameters(
                        if (bitPerfectEnabled) 1f else restoredSpeed,
                        if (bitPerfectEnabled) 1f else restoredPitch,
                    )
                    restoredPlayer.pause()
                    _state.update {
                        it.copy(
                            positionMs = restoredPos,
                            isPlaying = false,
                            isBuffering = false,
                        )
                    }
                } else {
                    restoredPlayer.repeatMode = _state.value.repeatMode
                    restoredPlayer.shuffleModeEnabled = _state.value.shuffleEnabled
                }
                restoredPlayer.volume = appVolume
                runCatching { nativeAudioEngine.get().setOutputVolume(if (bitPerfectEnabled) 1f else appVolume) }
                runCatching { autoMixCoordinator.get().setBaseVolume(appVolume) }
            }
    }

    internal val player: ExoPlayer
        get() = activePlayer ?: playerDelegate.value

    @MainThread
    fun release() {
        zeroVolumePlaybackObserver.unregister()
        cancelCrossfade()
        activePlayer?.removeListener(listener)
        activePlayer?.release()
        activePlayer = null
        secondaryPlayer?.removeListener(listener)
        secondaryPlayer?.release()
        secondaryPlayer = null
        playerDelegate.reset()
    }

    val outputRouteMonitor = AudioOutputRouteMonitor(appContext)

    init {
        zeroVolumePlaybackObserver.register()
        // Restore persisted trust memory (audio verdicts, poisoned queue ids,
        // cached previews) so a wrong-song id learned before a restart is never
        // re-trusted, then keep writing it back on every new verdict.
        runCatching {
            com.lastwave.app.playback.resolve.BeatMatchVerifier.hydrateMemory(
                playbackPreferences.getString(BEAT_MATCH_MEMORY_KEY, null),
            )
            com.lastwave.app.playback.resolve.BeatMatchVerifier.setMemoryWriter { json ->
                playbackPreferences.edit().putString(BEAT_MATCH_MEMORY_KEY, json).apply()
            }
        }
        applicationScope.launch {
            var lastOutputTier: Int? = null
            var previousOutput: ActiveAudioOutput? = null
            outputRouteMonitor.activeOutput.collect { output ->
                val prev = previousOutput
                previousOutput = output
                val settings = latestPlaybackSettings
                if (settings.autoBestAudioOutput) {
                    if (settings.clarityPreset != output.recommendedClarityPreset) {
                        runCatching { settingsPreferences.setClarityPreset(output.recommendedClarityPreset) }
                    }
                    val tierChanged = lastOutputTier != null && lastOutputTier != output.recommendedQualityTier
                    lastOutputTier = output.recommendedQualityTier
                    onMain {
                        if (tierChanged && isAdaptive(settings, networkMonitor.activeRoute.value)) {
                            resetAdaptiveQuality()
                            considerAdaptiveNetworkQuality(networkMonitor.activeRoute.value, routeChanged = true)
                        }
                        updateSignalPath()
                    }
                } else {
                    lastOutputTier = output.recommendedQualityTier
                }

                if (prev != null && prev.deviceKey != output.deviceKey) {
                    onMain {
                        if (!playerDelegate.isInitialized() || isCasting) return@onMain
                        // Car/headset disappeared and Android fell back to the
                        // phone speaker. Mark this as a handoff pause so a
                        // later headphone connection can resume the SAME song,
                        // and so a transient STATE_ENDED cannot advance it.
                        if (prev.routeKind != AudioRouteKind.SPEAKER &&
                            output.routeKind == AudioRouteKind.SPEAKER &&
                            lastPausedAtElapsedMs == 0L
                        ) {
                            lastNoisyPauseAtElapsedMs = SystemClock.elapsedRealtime()
                            lastNoisyPauseDeviceKey = output.deviceKey
                        }
                        applyDacRoutingFor(currentSourceRateHz())
                        updateSignalPath()

                        // 1) Multipoint / Output-Switcher BECOMING_NOISY recovery:
                        // If Android emitted a brief BECOMING_NOISY pause while handing off from
                        // Bluetooth Device A to Bluetooth Device B (NOT falling back to phone speakers!),
                        // seamlessly resume onto the newly selected external sink.
                        val noisyElapsed = SystemClock.elapsedRealtime() - lastNoisyPauseAtElapsedMs
                        if (lastNoisyPauseAtElapsedMs > 0L && !player.playWhenReady) {
                            val shouldResume = noisyElapsed in 0L..10_000L &&
                                output.routeKind != AudioRouteKind.SPEAKER &&
                                output.deviceKey != lastNoisyPauseDeviceKey
                            com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                                action = "route_change_paused",
                                detail = "noisyElapsed=${noisyElapsed}ms prev=${prev.deviceKey} next=${output.deviceKey} " +
                                    "expected=${if (shouldResume) "resume_on_new_route" else "stay_paused"}",
                                result = if (shouldResume) "resume_requested" else "staying_paused",
                            )
                        }
                        if (lastNoisyPauseAtElapsedMs > 0L &&
                            // Handoffs (especially Bluetooth -> headphones / car)
                            // can take several seconds; 1.8s left the player
                            // silently paused after the device was connected.
                            noisyElapsed in 0L..10_000L &&
                            output.routeKind != AudioRouteKind.SPEAKER &&
                            output.deviceKey != lastNoisyPauseDeviceKey &&
                            !player.playWhenReady
                        ) {
                            lastNoisyPauseAtElapsedMs = 0L
                            lastNoisyPauseDeviceKey = null
                            android.util.Log.i("MusicPlayer", "Seamless external audio handoff (${prev.deviceKey} -> ${output.deviceKey}); resuming playback")
                            resume(fromExternalController = true)
                            // Confirm what actually happened instead of leaving
                            // the log claiming "resuming" when audio stayed silent.
                            val expectedRoute = output.deviceKey
                            applicationScope.launch(Dispatchers.Main.immediate) {
                                delay(1_200L)
                                val resumed = playerDelegate.isInitialized() && player.playWhenReady &&
                                    isAudioActuallyPlayingForSession(_state.value)
                                com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                                    category = com.lastwave.app.diagnostics.FlightRecorder.CAT_PLAYBACK,
                                    action = "route_change_resume",
                                    expected = "audio playing on $expectedRoute",
                                    actual = if (resumed) "audio advancing" else
                                        "silent (playWhenReady=${runCatching { player.playWhenReady }.getOrDefault(false)}, " +
                                            "isPlaying=${_state.value.isPlaying}, buffering=${_state.value.isBuffering}, " +
                                            "error=${_state.value.error ?: "none"})",
                                    target = expectedRoute,
                                    result = if (resumed) "confirmed" else "not_confirmed",
                                )
                            }
                            return@onMain
                        }

                        // 2) Active Bluetooth-to-Bluetooth (or Speaker/Wired -> Bluetooth) live handoff:
                        // If playback was running across an A2DP device switch and the codec renegotiation
                        // stalled the AudioTrack, re-anchor at the exact current millisecond cleanly.
                        if (player.playWhenReady && !isTransitionRunning() && !hotSwapActive &&
                            output.routeKind == AudioRouteKind.BLUETOOTH
                        ) {
                            btSwitchVerifyJob?.cancel()
                            btSwitchVerifyJob = applicationScope.launch(Dispatchers.Main.immediate) {
                                delay(350L)
                                if (!playerDelegate.isInitialized() || !player.playWhenReady || isTransitionRunning() || hotSwapActive) {
                                    return@launch
                                }
                                // Only re-anchor when audio is actually stalled.
                                // Flushing the AudioSink and re-opening the source
                                // for every BT->BT route report (including flaps of
                                // the same headset's route key) caused a multi-second
                                // rebuffer right after a handoff that was working fine.
                                val stalledAfterSwitch = !isAudioActuallyPlayingForSession(_state.value)
                                if (stalledAfterSwitch) {
                                    val idx = player.currentMediaItemIndex
                                    if (idx in 0 until player.mediaItemCount) {
                                        val posMs = runCatching { player.currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
                                        android.util.Log.i("MusicPlayer", "Re-anchoring AudioTrack after Bluetooth device switch (${prev.deviceKey} -> ${output.deviceKey}, pos=${posMs}ms)")
                                        resetRenderWatchdog()
                                        runCatching {
                                            player.seekTo(idx, posMs)
                                            player.prepare()
                                            player.play()
                                        }.onFailure { error ->
                                            com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                                                category = com.lastwave.app.diagnostics.FlightRecorder.CAT_PLAYBACK,
                                                action = "bt_reanchor",
                                                expected = "re-anchor at ${posMs}ms on ${output.deviceKey}",
                                                actual = "${error.javaClass.simpleName}: ${error.message.orEmpty().take(120)}",
                                                target = output.deviceKey,
                                                result = "err",
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        applicationScope.launch {
            autoMixCoordinator.get().telemetry.collect { tel ->
                _state.update { it.copy(deckBlendTelemetry = tel) }
            }
        }
        val autoMixCoord = autoMixCoordinator.get()
        autoMixCoord.attachCrossoverProcessors(primaryCrossoverProcessor, secondaryCrossoverProcessor)
        autoMixCoord.onPerformDeckSwap = { outgoing, incoming ->
            autoMixCoord.swapCrossoverDecks()
            // Carry the exact play order across. Walking only from the
            // incoming song onward produced a partial order that failed the
            // size check, so the new deck kept its own random shuffle and
            // already-played songs came round again.
            val shuffleOrder = currentPlayOrder(outgoing)
            if (shuffleOrder.size == incoming.mediaItemCount && incoming.mediaItemCount > 0) {
                runCatching {
                    incoming.setShuffleOrder(DefaultShuffleOrder(shuffleOrder.toIntArray(), Random.nextLong()))
                }
            }
            incoming.shuffleModeEnabled = outgoing.shuffleModeEnabled
            incoming.repeatMode = outgoing.repeatMode
            incoming.playbackParameters = outgoing.playbackParameters
            crossfadeStandbyArmed = false
            crossfadeStandbyPreparing = false
            outgoingPlayer = outgoing
            activePlayer = incoming
            outgoing.removeListener(listener)
            outgoing.repeatMode = Player.REPEAT_MODE_OFF
            outgoing.shuffleModeEnabled = false
            incoming.addListener(listener)
            incoming.setAudioAttributes(incoming.audioAttributes, false)
            // The swap happens mid-blend; it must never un-pause the user.
            if (outgoing.playWhenReady) incoming.play() else incoming.pause()
            listener.onMediaItemTransition(incoming.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            refresh(incoming)
        }
        autoMixCoord.onTransitionComplete = {
            val toStop = outgoingPlayer
            outgoingPlayer = null
            toStop?.stop()
            toStop?.clearMediaItems()
        }
        setupSpatializerListener()
        com.lastwave.app.diagnostics.CrashHandler.onEmergencyPersist = {
            persistPlaybackSessionNow()
        }
        runCatching { restorePlaybackSession() }.getOrElse { error ->
            // A corrupt session or OEM media-stack failure must not become a
            // permanent launch-crash loop. Discard only the resumable session.
            android.util.Log.e("MusicPlayer", "Playback restore disabled", error)
            _state.update { live -> MusicPlayerState().withSubsystemStateFrom(live) }
            clearPersistedPlaybackSession()
            false
        }
        ticker = applicationScope.launch(Dispatchers.Main.immediate) {
            var lastTickerPersistMs = 0L
            var lastPodcastProgressMs = 0L
            while (true) {
                // The ticker is the sole driver of progress-bar updates: it
                // must never die (one escaping exception used to kill the
                // 60ms cadence permanently, leaving the bar to update only on
                // rare player events) and every path must reach the delay
                // below, including crossfade handoffs and track mismatches.
                var cadenceMs = 500L
                // Nothing loaded and the lazy player has never been built:
                // there is no progress, watchdog or session to maintain, so
                // sleep instead of waking the main looper twice a second for
                // the entire process lifetime (battery drain in background).
                if (!playerDelegate.isInitialized() && _state.value.current == null) {
                    delay(1_500L)
                    continue
                }
                try {
                    val usbAlive = !exclusiveUsbOutput.isActive() || exclusiveUsbOutput.isStreamingAudio()
                    // Seek-bar clock keeps running while the track is
                    // BUFFERING (e.g. TIME_UNSET at track start while the
                    // container parses): the notification/system session
                    // extrapolates position from speed and keeps moving, so
                    // freezing the wall clock here pinned the main-player bar
                    // at 0:00 while the notification looked normal. Paused /
                    // ended states still freeze via isPlaying=false.
                    if (!isCasting) {
                        val playingNow = _state.value.isPlaying &&
                            !exclusiveUsbOutput.isPaused() &&
                            usbAlive
                        val playhead = advancePlayhead(playingNow)
                        if (playhead != _state.value.positionMs) {
                            _state.update { it.copy(positionMs = playhead) }
                        }
                    }
                    if (!isCasting && exclusiveUsbOutput.isActive()) {
                        // Never touch ExoPlayer here. Its playback thread holds
                        // the player lock inside the blocking USB write, so a
                        // currentPosition read froze the seek bar after the
                        // first buffer and left drift on "measuringâ€¦".
                        publishExclusiveDrift()
                        cadenceMs = if (exclusiveUsbOutput.isPaused()) 250L else 60L
                    } else if (isCasting) {
                        val remaining = sleepTimerDeadlineMs?.minus(SystemClock.elapsedRealtime())
                        if (remaining != null && remaining <= 0) {
                            sleepTimerDeadlineMs = null
                            sleepTimerStep = 0
                            pause()
                        }
                        _state.update { it.copy(sleepTimerRemainingMs = remaining?.coerceAtLeast(0)) }
                        cadenceMs = 500L
                    } else if (_state.value.current != null && playerDelegate.isInitialized()) {
                        val remaining = sleepTimerDeadlineMs?.minus(SystemClock.elapsedRealtime())
                        if (remaining != null && remaining <= 0) {
                            sleepTimerDeadlineMs = null
                            sleepTimerStep = 0
                            player.pause()
                        }
                        if (outgoingPlayer != null) {
                            updateCrossfade(player.currentPosition.coerceAtLeast(0L))
                            cadenceMs = 50L
                        }
                        if (!isCurrentMediaMatch(player, _state.value.current) && !player.isPlaying) {
                            _state.update { it.copy(sleepTimerRemainingMs = remaining?.coerceAtLeast(0)) }
                            cadenceMs = 60L
                        } else {
                            val dur = effectiveDuration(player.duration, player, _state.value.durationMs)
                            val pos = _state.value.positionMs
                            val buf = player.bufferedPosition.coerceAtLeast(0)
                            val sleepRemaining = remaining?.coerceAtLeast(0)
                            maybeAdaptQualityForBuffer(player, pos, buf)

                            val upcomingIdx = player.nextMediaItemIndex
                            val nextItem = if (upcomingIdx != C.INDEX_UNSET && upcomingIdx in 0 until player.mediaItemCount) {
                                player.getMediaItemAt(upcomingIdx)
                            } else null
                            val nextTrk = if (nextItem === cachedTickerNextMediaItem) {
                                cachedTickerNextTrack
                            } else {
                                cachedTickerNextMediaItem = nextItem
                                nextItem?.toPlayableTrack().also { cachedTickerNextTrack = it }
                            }

                            val stream = nextItem?.localConfiguration?.customCacheKey?.let(preparedStreams::get)
                                ?: preparedStreams.values.firstOrNull { it.url == nextItem?.localConfiguration?.uri?.toString() }
                            val nextStreamUrl = stream?.url ?: nextItem?.localConfiguration?.uri?.toString()

                            val transitionActive = crossfadeEnabled || autoMixCoordinator.get().isEnabled
                            if (transitionActive && upcomingIdx != C.INDEX_UNSET && nextItem != null) {
                                val remainingMs = dur - pos
                                if (dur > 0L && (pos > dur * 0.25f || remainingMs < 90_000L)) {
                                    val isNextNonPlaceholder = nextItem.localConfiguration?.uri?.scheme?.let { it != "lastwave" } == true
                                    val isStreamDead = stream?.isExpired() == true
                                    val isNextResolved = isNextNonPlaceholder && !isStreamDead

                                    if (!isNextResolved) {
                                        val nowMs = SystemClock.elapsedRealtime()
                                        val dueForKick = lastCrossfadeResolveIndex != upcomingIdx ||
                                            nowMs - lastCrossfadeResolveKickMs >= CROSSFADE_RESOLVE_RETRY_MS
                                        if (dueForKick && preloadJob?.isActive != true) {
                                            lastCrossfadeResolveIndex = upcomingIdx
                                            lastCrossfadeResolveKickMs = nowMs
                                            preloadNextTrack(upcomingIdx, nextTrk)
                                        }
                                    } else {
                                        val standby = standbyOrCreate()
                                        val standbyStale = !crossfadeStandbyArmed ||
                                            standbyIndex != upcomingIdx ||
                                            standby.playbackState == Player.STATE_IDLE ||
                                            standby.mediaItemCount != player.mediaItemCount ||
                                            standbyQueue.getOrNull(upcomingIdx)?.mediaId != nextItem.mediaId
                                        // A quality hot-swap owns the standby until it commits.
                                        if (!hotSwapActive && standbyStale) {
                                            armCrossfadeStandby(upcomingIdx, nextItem)
                                        }
                                    }
                                }
                            }

                            // Use resolved stream duration when ExoPlayer still reports TIME_UNSET
                            // on progressive YouTube WebM/MP4 streams so AutoMix still arms and blends.
                            val mixDurationMs = player.duration.takeIf { it > 0L }
                                ?: player.currentMediaItem?.localConfiguration?.customCacheKey
                                    ?.let(preparedStreams::get)?.durationMs?.takeIf { it > 0L }
                                ?: 0L
                            autoMixCoordinator.get().onTrackProgressTick(
                                primaryPlayer = player,
                                // A quality hot-swap is playing this same song on the standby.
                                secondaryPlayer = currentStandby().takeUnless { hotSwapActive },
                                currentTrack = _state.value.current,
                                nextTrack = nextTrk,
                                positionMs = runCatching { player.currentPosition }.getOrDefault(pos).coerceAtLeast(0L),
                                durationMs = mixDurationMs,
                                nextTrackStreamUrl = nextStreamUrl,
                            )
                            if (updateCrossfade(pos)) {
                                cadenceMs = 60L
                            } else {

                    // Steady-state ensure: if the track-start preload failed or
                    // was cancelled, don't wait for the 30s second-chance â€”
                    // retry every 30s so the next track is resolved well
                    // BEFORE the fade window (crossfade needs processed
                    // bytes, not a last-second scramble). Stops firing once
                    // the item is replaced; also tightens gapless natural
                    // advances, not just fades.
                    if (player.isPlaying && outgoingPlayer == null && preloadJob?.isActive != true) {
                        val nowMs = SystemClock.elapsedRealtime()
                        if (nowMs - lastPreloadRetryMs >= 30_000L) {
                            val upcomingIndex = player.nextMediaItemIndex
                            if (upcomingIndex != C.INDEX_UNSET &&
                                upcomingIndex in 0 until player.mediaItemCount &&
                                upcomingIndex != player.currentMediaItemIndex &&
                                player.getMediaItemAt(upcomingIndex).localConfiguration?.uri?.scheme == "lastwave"
                            ) {
                                lastPreloadRetryMs = nowMs
                                preloadNextQueueItem(player.currentMediaItemIndex)
                            }
                        }
                    }

                    // Second-chance preload: the track-start preload may have
                    // failed, been skipped (paused then) or resolved too slowly.
                    // Without this, the natural transition lands on an
                    // unresolved placeholder -> audible gap, then an error and
                    // an auto-skip to the following song ("glitch then skips").
                    // Fires once per upcoming item inside the last 30s.
                    if (player.isPlaying && dur > 0L) {
                        val remainingMs = dur - pos
                        if (remainingMs in 1..30_000L && preloadJob?.isActive != true) {
                            val upcomingIndex = player.nextMediaItemIndex
                            if (upcomingIndex != C.INDEX_UNSET &&
                                upcomingIndex in 0 until player.mediaItemCount &&
                                upcomingIndex != player.currentMediaItemIndex
                            ) {
                                val upcomingItem = player.getMediaItemAt(upcomingIndex)
                                if (upcomingItem.localConfiguration?.uri?.scheme == "lastwave" &&
                                    upcomingItem.mediaId != latePreloadKey
                                ) {
                                    latePreloadKey = upcomingItem.mediaId
                                    preloadNextQueueItem(player.currentMediaItemIndex)
                                }
                            }
                        }
                    }

                    // End-of-track watchdog: onPlaybackStateChanged(ENDED)
                    // already forces a lossless-first advance, but events can
                    // be missed while the ticker is the only observer (e.g.
                    // crossfade handoff, OEM binder stalls). If ExoPlayer is
                    // parked at ENDED â€” or pinned READY at the duration tail
                    // with playWhenReady and a next window â€” drive the same
                    // debounced lossless-first advance. BUFFERING is
                    // deliberately excluded: the next lossless resolve may
                    // still be in flight and must never be skipped for speed.
                    if (player.playbackState == Player.STATE_ENDED) {
                        handleNaturalTrackEnd()
                    } else if (player.duration > 0L &&
                        // Pinned-tail advance only on the TRUE ExoPlayer
                        // duration: a seeded/approximate denominator can sit
                        // below the real end and would otherwise "advance"
                        // mid-track on any transient pause (freeze, then jump
                        // to the next song). Genuine ends still arrive via the
                        // STATE_ENDED branch above.
                        pos >= player.duration - END_OF_TRACK_STALL_THRESHOLD_MS &&
                        player.playWhenReady &&
                        !player.isPlaying &&
                        player.playbackState == Player.STATE_READY &&
                        _state.value.error == null &&
                        (player.nextMediaItemIndex != C.INDEX_UNSET || player.repeatMode == Player.REPEAT_MODE_ONE || _state.value.repeatMode == Player.REPEAT_MODE_ONE)
                    ) {
                        handleNaturalTrackEnd()
                    }

                    // Tail-pin watchdog: parked AT the duration tail with
                    // playWhenReady but no ENDED and no advance - BUFFERING
                    // on a stalled next-resolve, or READY-frozen while still
                    // reporting playing. The ENDED branch above, the
                    // pinned-tail advance (!isPlaying only) and the render
                    // watchdog (parked branch needs !isPlaying; rendering
                    // branch treats a frozen clock as "wait longer") all miss
                    // this shape, so the bar sits at -0:00 with Pause showing
                    // until the user taps next. After a grace window, drive
                    // the same debounced lossless-first advance, which no-ops
                    // for repeat-one, paused, actively-resolving, lastwave
                    // placeholders and end-of-queue states.
                    val tailNow = SystemClock.elapsedRealtime()
                    val tailKey = "${player.currentMediaItem?.mediaId}|${player.currentMediaItemIndex}"
                    val tailPinned = player.duration > 0L &&
                        pos >= player.duration - END_OF_TRACK_STALL_THRESHOLD_MS &&
                        player.playWhenReady &&
                        _state.value.error == null &&
                        player.playbackState != Player.STATE_ENDED &&
                        (player.nextMediaItemIndex != C.INDEX_UNSET || player.repeatMode == Player.REPEAT_MODE_ONE || _state.value.repeatMode == Player.REPEAT_MODE_ONE)
                    if (!tailPinned || tailKey != tailPinnedKey) {
                        tailPinnedKey = tailKey.takeIf { tailPinned }
                        tailPinnedSinceMs = 0L
                    } else if (tailPinnedSinceMs == 0L) {
                        tailPinnedSinceMs = tailNow
                    } else if (tailNow - tailPinnedSinceMs >= TAIL_PIN_TIMEOUT_MS) {
                        tailPinnedSinceMs = 0L
                        handleNaturalTrackEnd()
                    }

                    // Stream-health sampling: effective clock drift + glitch
                    // watch, 1 Hz while playing. Feeds the signal-path popup.
                    val tickerNow = SystemClock.elapsedRealtime()
                    updateRenderStallWatchdog(tickerNow)
                    val healthPlaying = player.isPlaying || _state.value.isPlaying
                    if (healthPlaying && tickerNow - lastSignalPathMs >= SIGNAL_PATH_TICK_MS) {
                        lastSignalPathMs = tickerNow
                        val exclusiveRate = exclusiveUsbOutput.currentRateHz()
                        if (exclusiveUsbOutput.isActive() && exclusiveRate > 0) {
                            val drift = healthTracker.sampleExclusive(
                                exclusiveUsbOutput.framesWritten(),
                                exclusiveRate,
                                tickerNow,
                                true,
                            )
                            checkExclusiveHealth(drift)
                        } else {
                            exclusiveBadDriftTicks = 0
                            healthTracker.sample(pos, tickerNow, true)
                        }
                        updateSignalPath()
                    }

                    if (isOverlapMixActive) {
                        cadenceMs = 60L
                    } else {

                    val previous = _state.value
                    val unchanged = !_state.value.isPlaying &&
                        previous.positionMs == pos &&
                        previous.bufferedPositionMs == buf &&
                        previous.durationMs == dur &&
                        previous.sleepTimerRemainingMs == sleepRemaining
                    if (!unchanged) {
                                _state.update {
                                    it.copy(
                                        positionMs = pos,
                                        bufferedPositionMs = buf,
                                        durationMs = dur,
                                        sleepTimerRemainingMs = sleepRemaining,
                                    )
                                }
                                // Session persistence rebuilds a queue slice every call â€”
                                // throttling it from every tick to 2s removes constant
                                // main-thread allocation with zero UX difference.
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastTickerPersistMs >= TICKER_PERSIST_INTERVAL_MS) {
                                    lastTickerPersistMs = now
                                    persistPlaybackSession()
                                }
                            }
                            // Podcast resume positions are checkpointed on
                            // their own cadence, outside the "state changed"
                            // gate: a paused episode must still be saved.
                            val podcastNow = SystemClock.elapsedRealtime()
                            if (_state.value.isPlaying &&
                                podcastNow - lastPodcastProgressMs >= PODCAST_PROGRESS_INTERVAL_MS
                            ) {
                                lastPodcastProgressMs = podcastNow
                                checkpointPodcastProgress()
                            }
                            // Preserve lazy player startup when there is no
                            // restored or active queue. The short-circuit
                            // avoids touching ExoPlayer.
                            // 60ms only matters for an on-screen seek bar /
                            // lyrics. With no screen visible, a 250ms cadence
                            // keeps notification, widget, scrobble and Jam
                            // positions accurate while waking the CPU ~4x less.
                            // Transitions keep full precision near the tail.
                            val nearTransition = transitionActive && dur > 0L && dur - pos < 90_000L
                            val screenOn = powerManager?.isInteractive == true
                            cadenceMs = when {
                                !_state.value.isPlaying && playRequest?.isActive != true -> 1_500L
                                !_state.value.isPlaying -> 500L
                                nearTransition -> 60L
                                screenOn && com.lastwave.app.util.AppVisibility.isVisible ->
                                    if (PlaybackUiDemand.needsHighFrequency) 60L else VISIBLE_TICKER_CADENCE_MS
                                else -> BACKGROUND_TICKER_CADENCE_MS
                            }
                    }
                            }
                        }
                    }
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    android.util.Log.w("MusicPlayer", "Progress ticker recovered", error)
                    cadenceMs = 500L
                }
                delay(cadenceMs)
            }
        }

        applicationScope.launch {
            runCatching { settingsPreferences.resetAppVolumeAfterCastFixOnce() }
            settingsPreferences.appVolume.collect { vol ->
                onMain {
                    // Ignore our own (debounced) writes coming back and any
                    // stale value emitted while a newer one is pending.
                    if (appVolumePersistJob?.isActive == true) return@onMain
                    if (kotlin.math.abs(vol - appVolume) < 1e-4f && _state.value.appVolume == appVolume) return@onMain
                    appVolume = vol
                    _state.update { if (it.isCasting) it else it.copy(appVolume = vol) }
                    if (playerDelegate.isInitialized() && unduckedVolume == null) {
                        runCatching { player.volume = vol }
                    }
                    runCatching { nativeAudioEngine.get().setOutputVolume(if (bitPerfectEnabled) 1f else vol) }
                    runCatching { autoMixCoordinator.get().setBaseVolume(vol) }
                }
            }
        }

        applicationScope.launch {
            trackOverridesRepository.overrides.collect { overrides ->
                trackOverrides.clear()
                trackOverrides.putAll(overrides)
            }
        }
        applicationScope.launch {
            trackOverridesRepository.playlistOverrides.collect { overrides ->
                playlistOverrides.clear()
                playlistOverrides.putAll(overrides)
            }
        }
        applicationScope.launch {
            trackOverridesRepository.playlistTrackOverrides.collect { overrides ->
                playlistTrackOverrides.clear()
                playlistTrackOverrides.putAll(overrides)
            }
        }
        applicationScope.launch {
            trackOverridesRepository.overridePriority.collect { priority ->
                overridePriority = priority
            }
        }
        applicationScope.launch {
            settingsPreferences.settings.collect { settings ->
                val previousPlaybackSettings = latestPlaybackSettings
                latestPlaybackSettings = settings
                if (previousPlaybackSettings.hiResStart == HiResStart.FAST && settings.hiResStart != HiResStart.FAST) {
                    cancelActiveUpgrade()
                }
                musicHapticsController.updateConfig(settings.musicHapticsConfig)
                crossfadeEnabled = settings.crossfadeEnabled
                if (autoplaySimilarEnabled && !settings.autoplaySimilarEnabled) {
                    withContext(Dispatchers.Main.immediate) { disableRadioQueue() }
                }
                autoplaySimilarEnabled = settings.autoplaySimilarEnabled
                previousNavigationMode = settings.previousNavigationMode
                applySpatialSettings(settings)
                crossfadeDurationMs = settings.crossfadeSeconds.coerceIn(1, 12) * 1000L
                stopPlaybackOnTaskRemovedPref = settings.stopPlaybackOnTaskRemoved
                pauseOnZeroVolumePref = settings.pauseOnZeroVolume
                if (settings.wifiStreamingQuality != previousPlaybackSettings.wifiStreamingQuality ||
                    settings.cellularStreamingQuality != previousPlaybackSettings.cellularStreamingQuality
                ) {
                    onMain {
                        resetAdaptiveQuality(clearTrackLocks = true)
                        // A profile change is applied like a handoff: down now, up once.
                        considerAdaptiveNetworkQuality(networkMonitor.activeRoute.value, routeChanged = true)
                    }
                }
                val wasBitPerfect = bitPerfectEnabled
                bitPerfectEnabled = settings.isBitPerfectEnabled
                systemEffectsModePref = settings.systemEffectsMode
                updateBitPerfectState()
                recomputeUsbExclusivePref()
                if (bitPerfectEnabled && settings.isStudioMasterClarityEnabled) {
                    // Self-heal: both must never be on â€” Bit-Perfect wins.
                    settingsPreferences.setStudioMasterClarity(false)
                }
                if (bitPerfectEnabled && !wasBitPerfect) {
                    // Freshly engaged: ask for direct USB access right away so
                    // the DAC route is usable without hunting for the dialog.
                    maybeRequestUsbPermission()
                } else if (!bitPerfectEnabled) {
                    if (usbExclusivePrefEnabled) {
                        usbExclusivePrefEnabled = false
                    }
                    internalDirectPrefEnabled = false
                    applicationScope.launch {
                        runCatching { UsbExclusivePrefs.setEnabled(appContext, false) }
                        runCatching {
                            com.lastwave.app.playback.usb.InternalDirectPrefs.setEnabled(appContext, false)
                        }
                    }
                }
                onMain {
                    applyDacRoutingFor(currentSourceRateHz())
                    updateSignalPath()
                }
                if (playerDelegate.isInitialized()) {
                    onMain {
                        if ((!crossfadeEnabled && !autoMixCoordinator.get().isBlending) || bitPerfectEnabled) {
                            cancelCrossfade()
                        }
                        if (bitPerfectEnabled) {
                            // Tempo stretch resamples, which defeats bit-perfect.
                            // Volume is left alone: the direct sinks scale it in
                            // software, and pinning it to 1 killed the in-app mute.
                            if (runCatching { player.playbackParameters.speed }.getOrDefault(1f) != 1f) {
                                runCatching { player.setPlaybackSpeed(1f) }
                            }
                        }
                    }
                }
            }
        }

        applicationScope.launch(Dispatchers.Main.immediate) {
            networkMonitor.isOnline.collect { online ->
                if (!online) return@collect
                val pausedAt = pausedForTransientOfflineAtMs
                if (pausedAt <= 0L) return@collect
                pausedForTransientOfflineAtMs = 0L
                val offlineDurationMs = SystemClock.elapsedRealtime() - pausedAt
                if (offlineDurationMs in 0L..45_000L && playerDelegate.isInitialized() && !player.playWhenReady) {
                    android.util.Log.i("MusicPlayer", "Network restored after ${offlineDurationMs}ms transient drop; resuming playback automatically")
                    resume()
                }
            }
        }

        applicationScope.launch(Dispatchers.Main.immediate) {
            var previousRoute: NetworkMonitor.ActiveRoute? = null
            networkMonitor.activeRoute.collectLatest { route ->
                val previous = previousRoute
                val routeChanged = previous != null && (
                    route.network != previous.network || route.isCellular != previous.isCellular
                    )
                previousRoute = route
                if (routeChanged && route.network != null) {
                    onNetworkRouteChanged()
                }
                // Bandwidth estimates flap; only a settled estimate moves the target.
                if (routeChanged) resetAdaptiveQuality() else delay(2_500L)
                considerAdaptiveNetworkQuality(route, routeChanged)
            }
        }

        applicationScope.launch(Dispatchers.Main.immediate) {
            jamRepository.get().sessionState.collect { session ->
                val isJam = session is com.lastwave.app.data.jam.JamSessionState.Active
                if (isJam != _state.value.isJamActive) {
                    _state.update { it.copy(isJamActive = isJam) }
                }
            }
        }

        applicationScope.launch {
            usbDacMonitor.state.collect {
                if (bitPerfectEnabled && usbExclusivePrefEnabled) {
                    maybeRequestUsbPermission()
                }
                onMain {
                    applyDacRoutingFor(currentSourceRateHz())
                    updateSignalPath()
                }
            }
        }

        applicationScope.launch {
            UsbExclusivePrefs.enabledFlow(appContext).collect { enabled ->
                if (enabled && !usbExclusiveRawPref) exclusiveUsbOutput.clearBlockedDevices()
                usbExclusiveRawPref = enabled
                recomputeUsbExclusivePref()
                if (usbExclusivePrefEnabled) maybeRequestUsbPermission()
                onMain {
                    applyDacRoutingFor(currentSourceRateHz())
                    updateSignalPath()
                }
            }
        }

        applicationScope.launch {
            com.lastwave.app.playback.usb.InternalDirectPrefs.enabledFlow(appContext).collect { enabled ->
                internalDirectPrefEnabled = enabled
                onMain {
                    applyDacRoutingFor(currentSourceRateHz())
                    updateSignalPath()
                }
            }
        }

        applicationScope.launch {
            com.lastwave.app.playback.usb.InternalDirectPrefs.forceSoftwareVolumeFlow(appContext).collect { force ->
                exclusiveUsbOutput.setForceSoftwareVolume(force)
                onMain { updateSignalPath() }
            }
        }

        applicationScope.launch {
            // Route changes (jack, Bluetooth, USB): never call AudioSink.flush() off
            // ExoPlayer's playback looper — doing so destroys DefaultAudioSink's AudioTrack
            // behind MediaCodecAudioRenderer's back and freezes playback at 0:00 on
            // headphone connect. Android natively reroutes mixed AudioTrack seamlessly;
            // only active direct/exclusive bypass streams need an ExoPlayer-owned seek.
            var lastRoute: InternalRoute? = null
            internalDirectOutput.availability.collect { availability ->
                val previousRoute = lastRoute
                if (availability.route == previousRoute) return@collect
                lastRoute = availability.route
                if (previousRoute == null) return@collect
                audioSinks.forEach { sink ->
                    runCatching { sink.retryInternalDirect() }
                }
                onMain {
                    if (playerDelegate.isInitialized() && unduckedVolume == null) {
                        val safeVol = AudioFocusPolicy.sanitizedVolume(appVolume)
                        runCatching { player.volume = safeVol }
                    }
                    val hadBypass = internalDirectOutput.isActive() || exclusiveUsbOutput.isActive()
                    applyDacRoutingFor(currentSourceRateHz())
                    updateSignalPath()
                    if (hadBypass && playerDelegate.isInitialized() && player.playWhenReady &&
                        player.currentMediaItemIndex in 0 until player.mediaItemCount
                    ) {
                        val posMs = runCatching { player.currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
                        runCatching {
                            player.seekTo(player.currentMediaItemIndex, posMs)
                            player.play()
                        }
                    }
                }
            }
        }

        applicationScope.launch {
            discoverRepository.feed.collect { feed ->
                if (discoverQueueActive) appendMissingDiscoverTracks(feed.map(GeneratedTrack::toPlayableTrack))
            }
        }
    }

    fun play(
        track: PlayableTrack,
        sourceLabel: String = "Onyx",
        startRadio: Boolean = true,
        startPositionMs: Long = 0L,
        playWhenReady: Boolean = true,
    ) {
        if (playWhenReady && shouldBlockPlayForZeroVolume()) return
        playlistRecencyStore.onPlaybackContextChanged(sourceLabel)
        zeroVolumePlaybackObserver.onManualAction()
        captureOutgoingQueueBeforeSwitch(incomingFirstTrack = track, incomingSize = 1)
        pendingRestoredSession = null
        disableDiscoverQueue()
        disableRadioQueue()
        queueEnrichmentJob?.cancel()
        unavailableSkipJob?.cancel()
        unavailableMediaIds.clear()
        unavailableAttemptCounts.clear()
        synchronized(playJournal) { playJournal.clear() }
        userQueuedKeys.clear()
        latePreloadKey = null
        lastPreloadRetryMs = 0L
        // A podcast episode never seeds a music radio.
        val radioAllowed = startRadio && autoplaySimilarEnabled && track.mediaType == MediaType.SONG
        radioQueueActive = radioAllowed
        startResolvedQueuePlayback(
            tracks = listOf(track),
            selectedIndex = 0,
            startPositionMs = startPositionMs,
            sourceLabel = sourceLabel,
            endlessDiscover = false,
            playWhenReady = playWhenReady,
            radioSeedAfterPrepare = if (radioAllowed) track else null,
        )
    }

    /**
     * "Play" from a track menu: when [track] is already part of the active
     * queue, jump to that exact queue slot (keeping the queue, its order and
     * any songs added/removed) instead of replacing the queue with a
     * single-track radio session. Falls back to [play] when the song isn't
     * queued.
     */
    fun playOrJumpInQueue(
        track: PlayableTrack,
        sourceLabel: String = "Onyx",
        startRadio: Boolean = true,
    ) {
        val snapshot = _state.value
        val index = findQueueIndexForTrack(snapshot.queue, track)
        if (index >= 0) {
            seekToQueueItem(index)
        } else {
            play(track, sourceLabel = sourceLabel, startRadio = startRadio)
        }
    }

    /**
     * Tap on a row inside a list that is currently playing as the app's queue
     * (playlist detail, local hub, feed playlist, ...): make that row the
     * current song inside the existing queue so the rest of the queue, its
     * order, shuffle position and manual edits survive. Returns false when
     * this source isn't the active queue or the track is no longer in it.
     */
    fun jumpToTrackInActiveQueue(
        sourceLabel: String,
        sourcePlaylistId: String? = null,
        track: PlayableTrack,
    ): Boolean {
        val snapshot = _state.value
        if (snapshot.queue.isEmpty() || snapshot.current == null) return false
        val activePlaylistId = snapshot.sourcePlaylistId?.takeIf { it.isNotBlank() }
        val sourceMatches = if (!sourcePlaylistId.isNullOrBlank() && activePlaylistId != null) {
            activePlaylistId == sourcePlaylistId
        } else {
            snapshot.sourceLabel == sourceLabel
        }
        if (!sourceMatches) return false
        val index = findQueueIndexForTrack(snapshot.queue, track)
        if (index < 0) return false
        seekToQueueItem(index)
        return true
    }

    fun playQueue(
        tracks: List<PlayableTrack>,
        startIndex: Int = 0,
        sourceLabel: String = "Onyx",
        startShuffled: Boolean = false,
        enableRadioContinuation: Boolean = false,
        startPositionMs: Long = 0L,
        savedShuffleOrder: List<Int> = emptyList(),
        isQueueReplay: Boolean = false,
        /**
         * True (the default) means the selected [startIndex] always plays first,
         * even with shuffle on — shuffle only orders the rest afterwards. This
         * applies to row taps AND Play buttons: "play what I clicked, shuffle
         * the rest". Only explicit reshuffle/replay paths pass false.
         */
        preserveStartIndex: Boolean = true,
        /** Playlist id for playlist-specific overrides; null for non-playlist queues. */
        sourcePlaylistId: String? = null,
    ) {
        playlistRecencyStore.onPlaybackContextChanged(sourceLabel)
        if (!enableRadioContinuation) disableRadioQueue()
        playQueueInternal(
            tracks = tracks,
            startIndex = startIndex,
            endlessDiscover = false,
            sourceLabel = sourceLabel,
            startShuffled = startShuffled,
            enableRadioContinuation = enableRadioContinuation,
            startPositionMs = startPositionMs,
            savedShuffleOrder = savedShuffleOrder,
            isQueueReplay = isQueueReplay,
            preserveStartIndex = preserveStartIndex,
            sourcePlaylistId = sourcePlaylistId,
        )
    }

    /**
     * Starts a podcast episode queue. Unlike [playQueue] this never grows the
     * queue with radio continuations and never marks the queue endless, so the
     * episode list the user picked is exactly what plays.
     */
    fun playPodcastQueue(
        tracks: List<PlayableTrack>,
        startIndex: Int = 0,
        startPositionMs: Long = 0L,
        sourceLabel: String = "Podcasts",
    ) {
        if (tracks.isEmpty()) return
        playlistRecencyStore.onPlaybackContextChanged(sourceLabel)
        disableRadioQueue()
        disableDiscoverQueue()
        pendingRestoredSession = null
        playRequest?.cancel()
        queueEnrichmentJob?.cancel()
        unavailableSkipJob?.cancel()
        unavailableMediaIds.clear()
        unavailableAttemptCounts.clear()
        synchronized(playJournal) { playJournal.clear() }
        userQueuedKeys.clear()
        latePreloadKey = null
        lastPreloadRetryMs = 0L
        val selectedIndex = startIndex.coerceIn(tracks.indices)
        startResolvedQueuePlayback(
            tracks = tracks,
            selectedIndex = selectedIndex,
            startPositionMs = startPositionMs.coerceAtLeast(0L),
            sourceLabel = sourceLabel,
            endlessDiscover = false,
        )
    }

    fun playDiscoverQueue(tracks: List<PlayableTrack>, startIndex: Int = 0) {
        disableRadioQueue()
        playQueueInternal(tracks, startIndex, endlessDiscover = true, sourceLabel = "Discover", startShuffled = false)
    }

    private fun playQueueInternal(
        tracks: List<PlayableTrack>,
        startIndex: Int,
        endlessDiscover: Boolean,
        sourceLabel: String = if (endlessDiscover) "Discover" else "Onyx",
        startShuffled: Boolean = false,
        enableRadioContinuation: Boolean = false,
        startPositionMs: Long = 0L,
        savedShuffleOrder: List<Int> = emptyList(),
        captureUndo: Boolean = true,
        isQueueReplay: Boolean = false,
        preserveStartIndex: Boolean = false,
        sourcePlaylistId: String? = null,
    ) {
        if (tracks.isEmpty()) return
        // Snapshot the currently playing song & session play history BEFORE replacing the queue
        // so tapping Shuffle / reshuffling a playlist never immediately replays the current song
        // or recently played songs while unplayed tracks remain.
        val outgoingCurrent = _state.value.current
        recordSessionPlayedTrack(outgoingCurrent)
        val (playedKeysSnapshot, playedSigsSnapshot) = synchronized(playJournal) {
            val keys = HashSet<String>(sessionPlayedMediaKeys.size + playJournal.size + 2)
            keys.addAll(sessionPlayedMediaKeys)
            keys.addAll(playJournal.keys())
            outgoingCurrent?.mediaIdKey()?.takeIf { it.isNotBlank() }?.let { keys.add(it) }
            val sigs = HashSet<String>(sessionPlayedSongSignatures.size + 2)
            sigs.addAll(sessionPlayedSongSignatures)
            outgoingCurrent?.let { track ->
                normalizedSongSignature(track.title, track.artist).takeIf { it.isNotBlank() }?.let { sigs.add(it) }
            }
            keys to sigs
        }
        val requestedIndex = startIndex.coerceIn(tracks.indices)
        val selectedIndex = if (!preserveStartIndex && startShuffled && !isQueueReplay && savedShuffleOrder.isEmpty() && tracks.size > 1) {
            pickFreshShuffleStartIndex(
                totalCount = tracks.size,
                requestedIndex = requestedIndex,
                currentKey = outgoingCurrent?.mediaIdKey(),
                currentSignature = outgoingCurrent?.let { normalizedSongSignature(it.title, it.artist) },
                mediaKeyAt = { tracks[it].mediaIdKey() },
                songSignatureAt = { normalizedSongSignature(tracks[it].title, tracks[it].artist) },
                playedKeys = playedKeysSnapshot,
                playedSignatures = playedSigsSnapshot,
            )
        } else {
            requestedIndex
        }
        if (captureUndo) {
            captureOutgoingQueueBeforeSwitch(incomingFirstTrack = tracks[selectedIndex], incomingSize = tracks.size)
        }
        val effectiveShuffleOrder = if (
            startShuffled &&
            savedShuffleOrder.size == tracks.size &&
            savedShuffleOrder.sorted() == tracks.indices.toList()
        ) {
            savedShuffleOrder
        } else if (startShuffled && isQueueReplay && selectedIndex > 0) {
            // Replaying an older saved shuffled queue whose shuffleOrder was not captured:
            // keep tracks before the stopping point ahead of selectedIndex so Back reaches them.
            val before = (0 until selectedIndex).toList()
            val after = (selectedIndex + 1 until tracks.size).shuffled()
            before + listOf(selectedIndex) + after
        } else if (startShuffled && tracks.size > 1) {
            buildFreshShuffleOrder(
                totalCount = tracks.size,
                currentIndex = selectedIndex,
                mediaKeyAt = { tracks[it].mediaIdKey() },
                songSignatureAt = { normalizedSongSignature(tracks[it].title, tracks[it].artist) },
                playedKeys = playedKeysSnapshot,
                playedSignatures = playedSigsSnapshot,
            )
        } else {
            savedShuffleOrder
        }
        if (tracks.size >= 2) {
            runCatching {
                previewQueueRepository.get().recordQueue(
                    tracks = tracks,
                    sourceLabel = sourceLabel,
                    startIndex = selectedIndex,
                    positionMs = startPositionMs.coerceAtLeast(0L),
                    shuffleEnabled = startShuffled,
                    shuffleOrder = effectiveShuffleOrder,
                )
            }
        }
        pendingRestoredSession = null
        discoverQueueLoadJob?.cancel()
        discoverQueueActive = endlessDiscover
        if (!enableRadioContinuation || !autoplaySimilarEnabled) {
            disableRadioQueue()
        } else {
            radioQueueActive = true
            radioUsedSeeds.clear()
            tracks.getOrNull(selectedIndex)?.videoId?.takeIf(String::isNotBlank)?.let { radioUsedSeeds.add(it) }
        }
        playRequest?.cancel()
        queueEnrichmentJob?.cancel()
        unavailableSkipJob?.cancel()
        unavailableMediaIds.clear()
        unavailableAttemptCounts.clear()
        // Fresh queue context: reset journal, then seed any songs that preceded
        // the stopping point in a replayed queue so the Back arrow steps right
        // through those earlier songs in exact order (both linear and shuffled).
        synchronized(playJournal) { playJournal.clear() }
        if (isQueueReplay || (startShuffled && effectiveShuffleOrder.size == tracks.size)) {
            seedPlayJournalBeforeStart(
                tracks = tracks,
                selectedIndex = selectedIndex,
                shuffleEnabled = startShuffled,
                savedShuffleOrder = effectiveShuffleOrder,
            )
        }
        userQueuedKeys.clear()
        latePreloadKey = null
        lastPreloadRetryMs = 0L
        startResolvedQueuePlayback(
            tracks = tracks,
            selectedIndex = selectedIndex,
            startPositionMs = startPositionMs.coerceAtLeast(0L),
            sourceLabel = sourceLabel,
            endlessDiscover = endlessDiscover || (enableRadioContinuation && autoplaySimilarEnabled),
            startShuffled = startShuffled,
            savedShuffleOrder = effectiveShuffleOrder,
            sourcePlaylistId = sourcePlaylistId,
        )
    }

    internal fun seedPlayJournalBeforeStart(
        tracks: List<PlayableTrack>,
        selectedIndex: Int,
        shuffleEnabled: Boolean,
        savedShuffleOrder: List<Int>,
    ) {
        val priorIndices = priorQueueIndicesForJournal(
            trackCount = tracks.size,
            selectedIndex = selectedIndex,
            shuffleEnabled = shuffleEnabled,
            savedShuffleOrder = savedShuffleOrder,
        )
        if (priorIndices.isEmpty()) return
        synchronized(playJournal) {
            for (idx in priorIndices) {
                tracks.getOrNull(idx)?.mediaIdKey()?.let { key ->
                    playJournal.record(key, wasUserQueued = false)
                }
            }
        }
    }

    internal fun startResolvedQueuePlayback(
        tracks: List<PlayableTrack>,
        selectedIndex: Int,
        startPositionMs: Long,
        sourceLabel: String,
        endlessDiscover: Boolean,
        startShuffled: Boolean = false,
        playWhenReady: Boolean = true,
        savedShuffleOrder: List<Int> = emptyList(),
        forceYouTube: Boolean = false,
        radioSeedAfterPrepare: PlayableTrack? = null,
        /** False for resume/retry of an existing song: a failed resolve holds instead of skipping. */
        allowFailureSkip: Boolean = true,
        /** Playlist id for playlist-specific overrides; null for non-playlist queues. */
        sourcePlaylistId: String? = null,
    ) {
        if (playWhenReady && shouldBlockPlayForZeroVolume()) return
        if (playWhenReady) zeroVolumePlaybackObserver.onManualAction()
        val selectedTrack = tracks[selectedIndex].withYoutubeArtwork()
        PlaybackStartupLog.begin(
            trackId = selectedTrack.internalTrackId?.takeIf { it.isNotBlank() } ?: selectedTrack.videoId.orEmpty(),
            youtubeVideoId = selectedTrack.videoId,
        )
        if (isCasting) {
            onMain {
                cancelPendingPlaybackResolution()
                ensureForegroundService()
                _state.value = _state.value.copy(current = selectedTrack, queue = tracks,
                    currentIndex = selectedIndex, positionMs = startPositionMs,
                    durationMs = selectedTrack.durationMs ?: findKnownDuration(selectedTrack) ?: 0L,
                    sourceLabel = sourceLabel, sourcePlaylistId = sourcePlaylistId,
                    isEndlessQueue = endlessDiscover,
                    shuffleEnabled = startShuffled, error = null)
                durationOwnerMediaId = selectedTrack.mediaIdKey()
                castPlayback?.load(_state.value)
            }
            return
        }
        warmArtwork(selectedTrack)
        val generation = playRequestGeneration.incrementAndGet()
        playRequest?.cancel()
        cancelStaleResolverWork("queue-playback")
        tracks.getOrNull(selectedIndex)?.playbackIdentity()?.let { streamResolver.playback.begin(it) }
        cancelActiveUpgrade()
        beatVerifyJob?.cancel()
        lastBeatVerifySignature = null
        preloadJob?.cancel()
        onMain {
            if (generation != playRequestGeneration.get()) return@onMain
            ensureForegroundService()
            // drop any running automix blend, the old decks are going away
            autoMixCoordinator.get().cancelTransition(revertToPrimary = true)
            cancelCrossfade()
            losslessBypassMediaIds.clear()
            if (forceYouTube) losslessBypassMediaIds += selectedTrack.mediaIdKey()
            errorRetryCount = 0
            retryMediaId = null
            if (playerDelegate.isInitialized()) {
                player.stop()
                player.clearMediaItems()
            }
            resetPlayhead(startPositionMs, selectedTrack.playheadKey())
            resetRenderWatchdog()
            _state.update { live -> MusicPlayerState(
                current = selectedTrack,
                queue = tracks,
                currentIndex = selectedIndex,
                sourceLabel = sourceLabel,
                sourcePlaylistId = sourcePlaylistId,
                isEndlessQueue = endlessDiscover || radioQueueActive,
                isBuffering = true,
                isPlaying = playWhenReady,
                positionMs = startPositionMs.coerceAtLeast(0L),
                // Seed duration so the main-player seek bar has a denominator
                // from t=0 when one is known (repeat plays, enriched metadata,
                // knownDurations). Without this the bar sat at 0:00/disabled
                // until ExoPlayer parsed the container (TIME_UNSET -> READY),
                // while the notification extrapolated via speed and looked fine.
                durationMs = selectedTrack.durationMs ?: findKnownDuration(selectedTrack) ?: 0L,
                shuffleEnabled = startShuffled,
                repeatMode = live.repeatMode,
                playlistEnded = false,
            ).withSubsystemStateFrom(live) }
            durationOwnerMediaId = selectedTrack.mediaIdKey()
            persistPlaybackSession()
        }
        // Register the selected item the same way resolveAndPlayQueueItem does.
        // Without this, duplicate external Play presses (Tesla resends Play) while
        // a restored queue was still resolving restarted the whole network resolve.
        val selectedMediaId = selectedTrack.mediaIdKey()
        resolvingMediaIds[selectedMediaId] = generation
        playRequest = applicationScope.launch(Dispatchers.IO) {
            var playSource = selectedTrack
            try {
                // Honour the explicit/clean preference before ANY resolution,
                // including the very first song of a queue. Previously only
                // row taps ran findCleanMatch, so pressing Play on an explicit
                // song (or letting the queue auto-advance) played it explicit
                // even with "Prefer clean" selected.
                val effectiveTrack = try {
                    resolveExplicitVersion(selectedTrack, sourcePlaylistId)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Throwable) {
                    selectedTrack
                }
                if (effectiveTrack == null) {
                    withContext(Dispatchers.Main.immediate) {
                        if (generation == playRequestGeneration.get()) {
                            _state.update {
                                it.copy(
                                    current = selectedTrack,
                                    isPlaying = false,
                                    isBuffering = false,
                                    error = "No clean version found for \"${selectedTrack.title}\"",
                                )
                            }
                        }
                    }
                    return@launch
                }
                playSource = effectiveTrack
                // Always resolve through the local-first path, even when the
                // track arrived from Downloads with a playbackUrl. A stale
                // MediaStore URI used to be handed straight to ExoPlayer, fail
                // a few seconds later, and then fall back to YouTube — the
                // "downloaded song isn't instant" bug. Resolving here checks
                // the file/row off-main and falls back before the player opens.
                val resolved = resolveTrackAudioStreamWithRetry(
                    track = effectiveTrack,
                    videoId = effectiveTrack.videoId,
                    allowLossless = selectedTrack.mediaIdKey() !in losslessBypassMediaIds,
                    playlistId = sourcePlaylistId,
                )
                currentCoroutineContext().ensureActive()
                if (generation != playRequestGeneration.get()) return@launch
                withContext(Dispatchers.Main.immediate) {
                    if (generation != playRequestGeneration.get()) return@withContext
                    val isShuffle = startShuffled
                    if (resolved != null) {
                        registerPreparedStream(resolved)
                        stagePendingQuality(playSource.mediaIdKey(), resolved)
                        publishResolvedQuality(resolved, expectedMediaId = playSource.mediaIdKey())
                        applyDacRoutingFor(dacRateFor(resolved))
                        logStreamEvent("player-prepare", resolved, retry = 0)
                        cacheCurrentTrackStream(resolved)
                    }
                    val learnedVideoId = resolved.youtubeCandidate?.videoId?.takeIf { it.isNotBlank() }
                    val playbackTrack = if (learnedVideoId != null &&
                        (playSource.videoId.isNullOrBlank() || playSource.videoId == resolved.rematchedFromVideoId)
                    ) {
                        playSource.copy(videoId = learnedVideoId, internalTrackId = learnedVideoId)
                    } else {
                        playSource
                    }
                    if (playSource === selectedTrack) {
                        learnQueueVideoId(selectedIndex, selectedTrack, learnedVideoId, resolved?.rematchedFromVideoId)
                    }
                    if (playSource !== selectedTrack || playbackTrack !== selectedTrack) {
                        // Clean swap or learned id: keep the visible queue row
                        // and now-playing state in sync with what is playing.
                        _state.update { live ->
                            val queue = live.queue.toMutableList()
                            if (selectedIndex in queue.indices) queue[selectedIndex] = playbackTrack
                            val currentMatches = live.current == null ||
                                live.current?.videoId == selectedTrack.videoId ||
                                live.current?.title == selectedTrack.title
                            live.copy(
                                queue = queue,
                                current = if (currentMatches) playbackTrack else live.current,
                            )
                        }
                    }
                    val mediaItems = tracks.mapIndexed { index, track ->
                        val itemTrack = if (index == selectedIndex) playbackTrack else track
                        itemTrack.toMediaItem(if (index == selectedIndex) resolved else null)
                    }
                    val targetStartCue = startPositionMs.coerceAtLeast(0L)
                    if (targetStartCue > 0L) {
                        lastSeekTargetMs = targetStartCue
                        lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
                    }
                    resetPlayhead(targetStartCue, playbackTrack.playheadKey())
                    player.setMediaItems(mediaItems, selectedIndex, targetStartCue)
                    if (isShuffle) {
                        if (mediaItems.size > 1) {
                            val order = if (
                                savedShuffleOrder.size == mediaItems.size &&
                                savedShuffleOrder.sorted() == mediaItems.indices.toList()
                            ) {
                                savedShuffleOrder.toIntArray()
                            } else {
                                val remaining = mediaItems.indices.filter { it != selectedIndex }.shuffled()
                                (listOf(selectedIndex) + remaining).toIntArray()
                            }
                            player.setShuffleOrder(DefaultShuffleOrder(order, Random.nextLong()))
                        }
                        player.shuffleModeEnabled = true
                    } else {
                        player.shuffleModeEnabled = false
                    }
                    player.repeatMode = _state.value.repeatMode
                    PlaybackStartupLog.prepareStart()
                    resetRenderWatchdog()
                    player.prepare()
                    if (playWhenReady) {
                        // Re-arm at the moment playback really starts: a slow resolve
                        // (e.g. expired stream after Tesla reconnect) used to outlive
                        // the grace armed by resume(), letting a transient ENDED skip.
                        armResumeGrace(playbackTrack.mediaIdKey(), targetStartCue)
                        player.play()
                    } else player.pause()
                    enrichUpcomingQueue(selectedIndex)
                    resolved?.let { stream ->
                        if (!stream.isLossless && stream.audioCodec != "DOLBY ATMOS") {
                            scheduleQualityUpgrade(
                                track = playbackTrack,
                                expectedMediaId = playbackTrack.mediaIdKey(),
                                generation = generation,
                                currentStream = stream,
                            )
                        }
                        if (stream.youtubeCandidate == null && !playbackTrack.videoId.isNullOrBlank()) {
                            healPoisonedTrackVideoIdInBackground(selectedIndex, playbackTrack, generation)
                        }
                        scheduleBeatVerification(
                            track = playbackTrack,
                            resolved = stream,
                            activeVideoId = stream.youtubeCandidate?.videoId ?: playbackTrack.videoId.orEmpty(),
                            generation = generation,
                        )
                    }
                    scheduleStartupFollowUp {
                        preloadNextQueueItem(selectedIndex)
                        scheduleDeferredRecommendations()
                    }
                    if (radioSeedAfterPrepare != null && radioQueueActive && generation == playRequestGeneration.get()) {
                        _state.update { it.copy(isEndlessQueue = true) }
                        startRadioQueue(playbackTrack)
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
                currentCoroutineContext().ensureActive()
                if (generation != playRequestGeneration.get()) return@launch
                if (error is VpnYoutubeLoginRequiredException) {
                    withContext(Dispatchers.Main.immediate) {
                        if (generation == playRequestGeneration.get()) {
                            _state.update {
                                it.copy(
                                    isPlaying = false,
                                    isBuffering = false,
                                    error = error.message,
                                )
                            }
                        }
                    }
                    return@launch
                }
                logResolutionFailure(selectedTrack, "resolve-before-prepare", 0, error)
                val alreadyTimedOut = error.message?.contains("Timed out", ignoreCase = true) == true ||
                    error.cause is kotlinx.coroutines.TimeoutCancellationException
                if (!alreadyTimedOut && selectedTrack.mediaIdKey() !in losslessBypassMediaIds) {
                    losslessBypassMediaIds += selectedTrack.mediaIdKey()
                    val ytFallback = try {
                        withTimeoutOrNull(8_000L) {
                            resolveYoutubeTrackAudioStream(playSource, playSource.videoId)
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Throwable) {
                        null
                    }
                    if (ytFallback != null && generation == playRequestGeneration.get()) {
                        withContext(Dispatchers.Main.immediate) {
                            if (generation != playRequestGeneration.get()) return@withContext
                            val isShuffle = startShuffled
                            val fallbackLearnedId = ytFallback.youtubeCandidate?.videoId?.takeIf { it.isNotBlank() }
                            val fallbackTrack = if (fallbackLearnedId != null &&
                                (playSource.videoId.isNullOrBlank() || playSource.videoId == ytFallback.rematchedFromVideoId)
                            ) {
                                playSource.copy(videoId = fallbackLearnedId, internalTrackId = fallbackLearnedId)
                            } else {
                                playSource
                            }
                            if (playSource === selectedTrack) {
                                learnQueueVideoId(selectedIndex, selectedTrack, fallbackLearnedId, ytFallback.rematchedFromVideoId)
                            }
                            registerPreparedStream(ytFallback)
                            stagePendingQuality(fallbackTrack.mediaIdKey(), ytFallback)
                            publishResolvedQuality(ytFallback, expectedMediaId = fallbackTrack.mediaIdKey())
                            cacheCurrentTrackStream(ytFallback)
                            val mediaItems = tracks.mapIndexed { index, track ->
                                val itemTrack = if (index == selectedIndex) fallbackTrack else track
                                itemTrack.toMediaItem(if (index == selectedIndex) ytFallback else null)
                            }
                            val fallbackStartCue = startPositionMs.coerceAtLeast(0L)
                            if (fallbackStartCue > 0L) {
                                lastSeekTargetMs = fallbackStartCue
                                lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
                            }
                            player.setMediaItems(mediaItems, selectedIndex, fallbackStartCue)
                            if (isShuffle) {
                                if (mediaItems.size > 1) {
                                    val order = if (
                                        savedShuffleOrder.size == mediaItems.size &&
                                        savedShuffleOrder.sorted() == mediaItems.indices.toList()
                                    ) {
                                        savedShuffleOrder.toIntArray()
                                    } else {
                                        val remaining = mediaItems.indices.filter { it != selectedIndex }.shuffled()
                                        (listOf(selectedIndex) + remaining).toIntArray()
                                    }
                                    player.setShuffleOrder(DefaultShuffleOrder(order, Random.nextLong()))
                                }
                                player.shuffleModeEnabled = true
                            } else {
                                player.shuffleModeEnabled = false
                            }
                            player.repeatMode = _state.value.repeatMode
                            player.prepare()
                            if (playWhenReady) {
                                armResumeGrace(fallbackTrack.mediaIdKey(), fallbackStartCue)
                                player.play()
                            } else player.pause()
                            enrichUpcomingQueue(selectedIndex)
                            if (endlessDiscover) {
                                appendMissingDiscoverTracks(discoverRepository.getCachedFeed().map(GeneratedTrack::toPlayableTrack))
                            }
                            scheduleQualityUpgrade(
                                track = fallbackTrack,
                                expectedMediaId = fallbackTrack.mediaIdKey(),
                                generation = generation,
                                currentStream = ytFallback,
                            )
                            scheduleBeatVerification(
                                track = fallbackTrack,
                                resolved = ytFallback,
                                activeVideoId = ytFallback.youtubeCandidate?.videoId ?: fallbackTrack.videoId.orEmpty(),
                                generation = generation,
                            )
                            scheduleDeferredRecommendations()
                            preloadNextQueueItem(selectedIndex)
                            if (radioSeedAfterPrepare != null && radioQueueActive && generation == playRequestGeneration.get()) {
                                _state.update { it.copy(isEndlessQueue = true) }
                                startRadioQueue(fallbackTrack)
                            }
                        }
                        return@launch
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    if (generation == playRequestGeneration.get()) {
                        val failedKey = selectedTrack.mediaIdKey()
                        val attempts = (unavailableAttemptCounts[failedKey] ?: 0) + 1
                        unavailableAttemptCounts[failedKey] = attempts
                        val provenDead = isExplicitlyUnplayableFailure(error) || isUnsupportedMediaFailure(error)
                        if (!allowFailureSkip || (!provenDead && attempts < MIN_UNAVAILABLE_ATTEMPTS_BEFORE_SKIP)) {
                            val isOffline = isNetworkException(error)
                            _state.update {
                                it.copy(
                                    isPlaying = false,
                                    isBuffering = false,
                                    error = if (isOffline) "Track not available offline"
                                    else error.message?.takeIf(String::isNotBlank)
                                        ?: "Couldn't load this track. Tap play to retry.",
                                )
                            }
                            return@withContext
                        }
                        unavailableMediaIds += failedKey
                        val isShuffle = startShuffled
                        val preservedShuffleOrder = if (
                            isShuffle &&
                            savedShuffleOrder.size == tracks.size &&
                            savedShuffleOrder.sorted() == tracks.indices.toList()
                        ) {
                            savedShuffleOrder
                        } else if (isShuffle && tracks.size > 1) {
                            listOf(selectedIndex) + tracks.indices.filter { it != selectedIndex }.shuffled()
                        } else emptyList()
                        val nextIndex = if (isShuffle && preservedShuffleOrder.isNotEmpty()) {
                            val curPos = preservedShuffleOrder.indexOf(selectedIndex).coerceAtLeast(0)
                            val ordered = preservedShuffleOrder.drop(curPos + 1) + preservedShuffleOrder.take(curPos)
                            ordered.firstOrNull { tracks[it].mediaIdKey() !in unavailableMediaIds }
                        } else if (isShuffle) {
                            tracks.indices
                                .filter { tracks[it].mediaIdKey() !in unavailableMediaIds }
                                .randomOrNull()
                        } else {
                            val ordered = (selectedIndex + 1 until tracks.size) + (0 until selectedIndex)
                            ordered.firstOrNull { tracks[it].mediaIdKey() !in unavailableMediaIds }
                        }
                        if (nextIndex != null) {
                            playRequest = null
                            startResolvedQueuePlayback(
                                tracks = tracks,
                                selectedIndex = nextIndex,
                                startPositionMs = 0L,
                                sourceLabel = sourceLabel,
                                endlessDiscover = endlessDiscover,
                                startShuffled = isShuffle,
                                savedShuffleOrder = preservedShuffleOrder,
                                sourcePlaylistId = sourcePlaylistId,
                            )
                        } else {
                            val isOffline = isNetworkException(error)
                            val userMessage = if (isOffline) {
                                "Track not available offline"
                            } else {
                                error.message ?: "Unable to resolve audio"
                            }
                            _state.update {
                                it.copy(
                                    isPlaying = false,
                                    isBuffering = false,
                                    error = userMessage,
                                )
                            }
                        }
                    }
                }
            } finally {
                resolvingMediaIds.remove(selectedMediaId, generation)
            }
        }
    }

    fun playNext(track: PlayableTrack) = onMain {
        val enriched = track.withYoutubeArtwork()
        userQueuedKeys.add(enriched.mediaIdKey())
        if (isCasting) {
            _state.update { snapshot ->
                val queue = snapshot.queue.toMutableList()
                queue.add((snapshot.currentIndex + 1).coerceIn(0, queue.size), enriched)
                snapshot.copy(queue = queue)
            }
            persistPlaybackSession()
            return@onMain
        }
        val wasEnded = player.playbackState == Player.STATE_ENDED
        val wasEmpty = player.mediaItemCount == 0
        val currentIndex = player.currentMediaItemIndex
        val index = (currentIndex + 1).coerceIn(0, player.mediaItemCount)
        player.addMediaItem(index, enriched.toMediaItem())
        // Under shuffle the insert lands at a random permutation spot;
        // pin it directly after the current track so it truly plays next.
        placeInsertedIndexInShuffleOrder(index, last = false)
        refresh(player)
        bumpPlayOrderVersion()
        enrichUpcomingQueue(currentIndex.coerceAtLeast(0))
        val nextIndex = if (player.shuffleModeEnabled) player.nextMediaItemIndex else (currentIndex + 1)
        if (nextIndex != C.INDEX_UNSET && nextIndex in 0 until player.mediaItemCount) {
            preloadNextTrack(nextIndex, player.getMediaItemAt(nextIndex).toPlayableTrack())
        }
        if (wasEmpty || wasEnded) {
            player.seekToDefaultPosition(index)
            player.prepare()
            player.play()
        }
        persistPlaybackSession()
    }

    fun addToQueue(track: PlayableTrack) = onMain {
        val enriched = track.withYoutubeArtwork()
        userQueuedKeys.add(enriched.mediaIdKey())
        if (isCasting) {
            _state.update { snapshot ->
                val queue = snapshot.queue.toMutableList()
                var insertIndex = (snapshot.currentIndex + 1).coerceIn(0, queue.size)
                while (insertIndex < queue.size && queue[insertIndex].mediaIdKey() in userQueuedKeys) {
                    insertIndex++
                }
                queue.add(insertIndex, enriched)
                snapshot.copy(queue = queue)
            }
            persistPlaybackSession()
        } else {
            val wasEnded = player.playbackState == Player.STATE_ENDED
            val wasEmpty = player.mediaItemCount == 0
            val previousCount = player.mediaItemCount
            val currentIndex = player.currentMediaItemIndex
            // Add to queue lands after the block of explicitly queued songs
            // (Play next + earlier Add to queue), not at the end of the
            // playlist. Play Next inserts at current+1, so the block is the
            // contiguous run of userQueuedKeys after the current track.
            var insertIndex = (currentIndex + 1).coerceIn(0, player.mediaItemCount)
            while (insertIndex < player.mediaItemCount &&
                player.getMediaItemAt(insertIndex).mediaId in userQueuedKeys
            ) {
                insertIndex++
            }
            player.addMediaItem(insertIndex, enriched.toMediaItem())
            placeInsertedIndexInShuffleOrder(
                index = insertIndex,
                last = false,
                afterQueueIndex = (insertIndex - 1).coerceAtLeast(0),
            )
            refresh(player)
            bumpPlayOrderVersion()
            enrichUpcomingQueue(currentIndex.coerceAtLeast(0))
            val nextIndex = if (player.shuffleModeEnabled) player.nextMediaItemIndex else currentIndex + 1
            if (nextIndex != C.INDEX_UNSET && nextIndex in 0 until player.mediaItemCount) {
                preloadNextTrack(nextIndex, player.getMediaItemAt(nextIndex).toPlayableTrack())
            }
            if (wasEmpty || (wasEnded && currentIndex >= previousCount - 1)) {
                player.seekToDefaultPosition(insertIndex)
                player.prepare()
                player.play()
            }
            persistPlaybackSession()
        }
    }

    /** Adds multiple explicit tracks after the manual queue block, before the source playlist remainder. */
    fun appendTracksToQueue(tracks: List<PlayableTrack>) = onMain {
        if (tracks.isEmpty()) return@onMain
        val seenQueueKeys = (0 until player.mediaItemCount).mapTo(mutableSetOf()) {
            player.getMediaItemAt(it).toPlayableTrack().queueKey()
        }
        val fresh = tracks.filter { track ->
            track.title.isNotBlank() && track.artist.isNotBlank() && seenQueueKeys.add(track.queueKey())
        }
        if (fresh.isEmpty()) return@onMain
        if (isCasting) {
            _state.update { snapshot ->
                val queue = snapshot.queue.toMutableList()
                var insertIndex = (snapshot.currentIndex + 1).coerceIn(0, queue.size)
                while (insertIndex < queue.size && queue[insertIndex].mediaIdKey() in userQueuedKeys) {
                    insertIndex++
                }
                fresh.forEach { userQueuedKeys.add(it.mediaIdKey()) }
                queue.addAll(insertIndex, fresh)
                snapshot.copy(queue = queue)
            }
            persistPlaybackSession()
        } else {
            val wasEmpty = player.mediaItemCount == 0
            val wasEnded = player.playbackState == Player.STATE_ENDED
            val previousCount = player.mediaItemCount
            val currentIndex = player.currentMediaItemIndex
            var insertIndex = (currentIndex + 1).coerceIn(0, player.mediaItemCount)
            while (insertIndex < player.mediaItemCount &&
                player.getMediaItemAt(insertIndex).mediaId in userQueuedKeys
            ) {
                insertIndex++
            }
            fresh.forEach { userQueuedKeys.add(it.mediaIdKey()) }
            player.addMediaItems(insertIndex, fresh.map(PlayableTrack::toMediaItem))
            fresh.indices.forEach { offset ->
                val insertedIndex = insertIndex + offset
                placeInsertedIndexInShuffleOrder(
                    index = insertedIndex,
                    last = false,
                    afterQueueIndex = if (offset == 0) (insertIndex - 1).coerceAtLeast(0) else insertedIndex - 1,
                )
            }
            refresh(player)
            enrichUpcomingQueue(currentIndex.coerceAtLeast(0))
            if (wasEmpty || (wasEnded && currentIndex >= previousCount - 1)) {
                player.seekToDefaultPosition(insertIndex)
                player.prepare()
                player.play()
            }
            persistPlaybackSession()
        }
    }

    /**
     * "Start Mix": the playing song carries on untouched and everything after
     * it becomes [tracks]. One main-thread step, so nothing can be queued
     * between the clear and the append; clearing also stops radio/discover
     * from refilling the queue around the mix. With nothing playing, the
     * append starts the mix itself.
     */
    fun replaceUpcoming(tracks: List<PlayableTrack>) {
        if (tracks.isEmpty()) return
        onMain {
            clearUpcoming()
            appendTracksToQueue(tracks)
        }
    }

    /** Adds the varied continuation loaded for a search-started track.
     * A stale response can never modify a newer playback queue. */
    fun appendSearchRecommendations(seed: PlayableTrack, tracks: List<PlayableTrack>) {
        if (tracks.isEmpty()) return
        onMain {
            val current = player.currentMediaItem?.toPlayableTrack() ?: return@onMain
            val sameSeed = if (!seed.videoId.isNullOrBlank()) {
                seed.videoId == current.videoId
            } else {
                seed.title.equals(current.title, ignoreCase = true) &&
                    seed.artist.equals(current.artist, ignoreCase = true)
            }
            if (!sameSeed || _state.value.sourceLabel != "Search") return@onMain

            val seenQueueKeys = (0 until player.mediaItemCount).mapTo(mutableSetOf()) {
                player.getMediaItemAt(it).toPlayableTrack().queueKey()
            }
            val seenTitles = (0 until player.mediaItemCount).mapTo(mutableSetOf()) {
                player.getMediaItemAt(it).toPlayableTrack().searchQueueTitleKey()
            }
            val fresh = tracks.filter { track ->
                track.title.isNotBlank() && track.artist.isNotBlank() &&
                    seenQueueKeys.add(track.queueKey()) &&
                    seenTitles.add(track.searchQueueTitleKey())
            }
            if (fresh.isEmpty()) return@onMain

            appendToQueueEnd(fresh.map(PlayableTrack::toMediaItem))
            refresh(player)
            val currentIndex = player.currentMediaItemIndex
            enrichUpcomingQueue(currentIndex)
            val nextIndex = if (player.shuffleModeEnabled) player.nextMediaItemIndex else currentIndex + 1
            if (nextIndex != C.INDEX_UNSET && nextIndex in 0 until player.mediaItemCount) {
                preloadNextTrack(nextIndex, player.getMediaItemAt(nextIndex).toPlayableTrack())
            }
        }
    }

    private fun currentAudioRouteKey(): String {
        val out = outputRouteMonitor.activeOutput.value
        return "${out.routeKind.name}:${out.deviceKey}"
    }

    /** True while audio that was rendering on a car/headset is falling back to the phone speaker. */
    private fun externalOutputJustLost(): Boolean {
        val out = outputRouteMonitor.activeOutput.value
        if (out.routeKind != AudioRouteKind.SPEAKER) return false
        val rendered = lastRenderedOutputRouteKey ?: return false
        return !rendered.startsWith("${AudioRouteKind.SPEAKER.name}:")
    }

    /**
     * Authoritative check for external MediaSession / Bluetooth AVRCP (e.g., Tesla):
     * returns true ONLY when audio output is genuinely advancing (not parked in IDLE,
     * paused, buffering, or waiting on an uninitialized player), preventing car head units
     * from extrapolating the seek bar forward while Onyx isn't actually playing.
     */
    internal fun isAudioActuallyPlayingForSession(state: MusicPlayerState = _state.value): Boolean {
        if (state.error != null || state.isBuffering || !state.isPlaying) return false
        if (isCasting) return true
        if (exclusiveUsbOutput.isActive()) return !exclusiveUsbOutput.isPaused()
        if (!playerDelegate.isInitialized()) return false
        if (Looper.myLooper() != Looper.getMainLooper()) return state.isPlaying && !state.isBuffering
        // ExoPlayer can report READY + isPlaying=true with a wedged AudioTrack
        // after a Bluetooth handoff while the playhead is frozen. Do not let
        // MediaSession/AVRCP publish "Playing" with a moving progress bar for
        // audio that is not actually advancing.
        if (frozenPlayheadSinceMs != 0L &&
            SystemClock.elapsedRealtime() - frozenPlayheadSinceMs >= FROZEN_PLAYHEAD_REPORT_MS
        ) return false
        val p = player
        return p.playWhenReady && p.playbackState == Player.STATE_READY && p.isPlaying
    }

    /**
     * Arms the short "external resume" grace window. While armed, an ENDED that
     * arrives far earlier than the remaining track duration is treated as a
     * Bluetooth/AudioTrack wake-up hiccup and the same song is held at the
     * resume position instead of auto-advancing to the next track.
     */
    internal fun armResumeGrace(mediaId: String?, positionMs: Long) {
        val now = SystemClock.elapsedRealtime()
        val state = _state.value
        val durMs = listOfNotNull(
            state.durationMs.takeIf { it > 0L },
            state.current?.durationMs?.takeIf { it > 0L },
            runCatching {
                if (playerDelegate.isInitialized()) player.duration else 0L
            }.getOrDefault(0L).takeIf { it > 0L },
        ).maxOrNull() ?: 0L
        val safePos = positionMs.coerceAtLeast(0L)
        resumeGraceStartedAtMs = now
        resumeGracePositionMs = safePos
        resumeGraceRemainingMs = if (durMs > 0L) (durMs - safePos).coerceAtLeast(0L) else 0L
        resumeGraceUntilMs = now + RESUME_GRACE_WINDOW_MS
        resumeGraceMediaId = mediaId
    }

    /** A resolve / recovery started by Play is still in flight. */
    internal fun hasPendingPlayRequest(): Boolean = playRequest?.isActive == true

    /**
     * Authoritative "playing" for toggle/Play-Pause decisions on external
     * controllers. `state.isPlaying` can lag behind a system/Bluetooth pause
     * (so a Play-Pause press acted as Pause and seemed dead), while a wedged
     * AudioTrack can leave state saying playing when the engine is stopped.
     */
    @MainThread
    internal fun isEffectivelyPlaying(): Boolean {
        if (isCasting) return _state.value.isPlaying
        val st = _state.value
        if (st.error != null) return false
        if (playerDelegate.isInitialized()) {
            val p = player
            // A wedged AudioTrack (READY + isPlaying=true but the playhead is
            // frozen after a Bluetooth handoff) is NOT playing for control
            // decisions: a Play/Pause press must start/recover playback, not
            // act as Pause on a song the car already shows as paused.
            val frozen = frozenPlayheadSinceMs != 0L &&
                SystemClock.elapsedRealtime() - frozenPlayheadSinceMs >= FROZEN_PLAYHEAD_REPORT_MS
            if (frozen) return false
            if (p.playWhenReady && (
                    p.isPlaying ||
                        p.playbackState == Player.STATE_BUFFERING ||
                        p.playbackState == Player.STATE_READY
                    )
            ) return true
            if (p.playWhenReady && playRequest?.isActive == true) return true
        }
        return st.isPlaying
    }

    fun resume(fromExternalController: Boolean = false, forceStart: Boolean = false) = onMain {
        val forcedStartPosition = if (forceStart) {
            resumeStartOverrideMs.also { resumeStartOverrideMs = null }
        } else null
        if (_state.value.playlistEnded) {
            _state.update { it.copy(playlistEnded = false) }
        }
        // A Bluetooth/car resume can surface a transient ENDED while the
        // AudioTrack is re-anchored. Hold the same song through the wake-up
        // instead of auto-advancing to the next track.
        val graceMediaId = runCatching {
            if (playerDelegate.isInitialized()) {
                player.currentMediaItem?.mediaId ?: _state.value.current?.mediaIdKey()
            } else {
                _state.value.current?.mediaIdKey()
            }
        }.getOrNull()
        armResumeGrace(
            graceMediaId,
            runCatching { if (playerDelegate.isInitialized()) player.currentPosition else 0L }.getOrDefault(0L)
                .takeIf { it > 0L }
                ?: _state.value.positionMs.coerceAtLeast(0L),
        )
        outputRouteMonitor.refresh()
        val currentOutput = outputRouteMonitor.activeOutput.value
        val onBluetoothOutput = currentOutput.routeKind == AudioRouteKind.BLUETOOTH
        if (fromExternalController) {
            // External Bluetooth / car head units (Tesla AVRCP, Android Auto, headsets) control
            // volume externally or wake A2DP concurrently; never block Play on phone stream volume 0.
            zeroVolumePlaybackObserver.onManualAction()
            if (onBluetoothOutput) {
                audioManager?.let { am ->
                    runCatching {
                        val isFixed = am.isVolumeFixed
                        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        if (!isFixed && curVol <= 0 && maxVol > 0) {
                            val floor = kotlin.math.ceil(maxVol * 0.15).toInt().coerceIn(1, maxVol)
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, floor, 0)
                        }
                    }
                }
            }
        } else {
            if (shouldBlockPlayForZeroVolume()) return@onMain
            zeroVolumePlaybackObserver.onManualAction()
        }
        // An explicit resume replaces any focus-induced pause we owed.
        focusPauseAwaitingRecovery = false
        unduckedVolume?.let { restoredVol ->
            unduckedVolume = null
            if (playerDelegate.isInitialized()) {
                runCatching {
                    player.volume = AudioFocusPolicy.sanitizedVolume(restoredVol, AudioFocusPolicy.sanitizedVolume(appVolume))
                }
            }
        }
        exclusiveUsbOutput.setPaused(false)
        if (isCasting) {
            castPlayback?.play()
            return@onMain
        }
        // Duplicate external Play (Tesla often re-sends Play, and the service
        // verification calls resume() again): if audio is already advancing,
        // never re-anchor, re-resolve or restart it — that made the car feel
        // unresponsive/delayed.
        if (!forceStart &&
            fromExternalController &&
            playerDelegate.isInitialized() &&
            player.playWhenReady &&
            isEffectivelyPlaying()
        ) {
            return@onMain
        }
        ensureForegroundService()
        val focusGranted = requestMediaAudioFocus()
        if (fromExternalController && !focusGranted) {
            // Another foreground app holds exclusive audio focus and refused our request:
            // stay cleanly paused in both the app and Tesla AVRCP instead of pretending to play.
            pauseInternal(focusInitiated = false)
            return@onMain
        }
        if (!forceStart && retryInterruptedPlayback()) return@onMain
        // A resolution for the selected track may already be in flight (user
        // pressed Play again while it was resolving). Restarting it cancelled
        // the network work every time, so repeated car/Bluetooth presses never
        // finished.
        val selectedKey = _state.value.current?.mediaIdKey()
        if (!forceStart &&
            selectedKey != null &&
            playRequest?.isActive == true &&
            resolvingMediaIds[selectedKey] == playRequestGeneration.get() &&
            _state.value.isPlaying
        ) {
            com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                action = "external_play",
                detail = "track=$selectedKey already_resolving=true",
                result = "kept_existing_request",
            )
            return@onMain
        }
        val pendingCurrent = _state.value.current
        val pausedMediaId = pausedResolutionMediaId
        if (pausedMediaId != null) {
            val pausedIndex = if (pendingCurrent?.mediaIdKey() == pausedMediaId) {
                (0 until player.mediaItemCount).firstOrNull { index ->
                    player.getMediaItemAt(index).mediaId == pausedMediaId
                }
            } else {
                null
            }

            pausedResolutionMediaId = null

            if (pausedIndex != null) {
                resolveAndPlayQueueItem(
                    index = pausedIndex,
                    startPositionMs = _state.value.positionMs.coerceAtLeast(0L),
                    manualNavigation = true,
                )
                return@onMain
            }
        }
        if (player.mediaItemCount == 0 && pendingCurrent != null) {
            val q = _state.value.queue.ifEmpty { listOf(pendingCurrent) }
            val idx = _state.value.currentIndex.coerceIn(q.indices)
            // After a stop, continue where the song was instead of at 0:00.
            val startAt = forcedStartPosition ?: resumeAfterStopPositionMs ?: _state.value.positionMs
            resumeAfterStopPositionMs = null
            startResolvedQueuePlayback(
                tracks = q,
                selectedIndex = idx,
                startPositionMs = startAt,
                sourceLabel = _state.value.sourceLabel,
                endlessDiscover = _state.value.isEndlessQueue,
                startShuffled = _state.value.shuffleEnabled,
                savedShuffleOrder = currentPlayOrder().takeIf { it.size == q.size }.orEmpty(),
                allowFailureSkip = false,
                sourcePlaylistId = _state.value.sourcePlaylistId,
            )
            return@onMain
        }
        // Clear any stale preferred USB DAC routing if that device is no longer attached
        // (e.g., user unplugged DAC and connected to Tesla Bluetooth).
        routedDacDeviceId?.let { id ->
            if (findOutputDevice(id) == null) {
                routedDacDeviceId = null
                audioSinks.forEach { sink -> runCatching { sink.setPreferredDevice(null) } }
            }
        }
        val currentItem = player.currentMediaItem
        val currentPrepared = currentItem
            ?.localConfiguration
            ?.customCacheKey
            ?.let(preparedStreams::get)
        val isLocalTrack = currentItem?.mediaId?.startsWith("local:") == true ||
            _state.value.current?.isLocalTrack() == true
        val hasNonPlaceholderUri = currentItem?.localConfiguration?.uri?.scheme?.let { it != "lastwave" } == true
        val isDead = currentPrepared?.isExpired() == true
        val hasError = player.playerError != null || _state.value.error != null
        val pausedElapsedMs = if (lastPausedAtElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - lastPausedAtElapsedMs).coerceAtLeast(0L)
        } else 0L
        val currentRouteKey = currentAudioRouteKey()
        val routeChangedWhilePaused =
            (lastPausedOutputRouteKey != null && lastPausedOutputRouteKey != currentRouteKey) ||
                (lastRenderedOutputRouteKey != null && lastRenderedOutputRouteKey != currentRouteKey)
        val networkChangedSincePause = networkChangedWhilePaused ||
            (lastPausedAtElapsedMs > 0L && lastNetworkRouteChangeAtMs >= lastPausedAtElapsedMs)
        val stalePausedRemoteStream = shouldRefreshRemoteStreamOnResume(
            isLocalTrack = isLocalTrack,
            hasNonPlaceholderUri = hasNonPlaceholderUri,
            hasPreparedEntry = currentPrepared != null,
            isPreparedExpired = isDead,
            pausedDurationMs = pausedElapsedMs,
            networkChangedSincePause = networkChangedSincePause,
        )
        val needsResolution = !hasNonPlaceholderUri || isDead || hasError || stalePausedRemoteStream
        val preservedPosMs = forcedStartPosition ?: (
            runCatching { player.currentPosition.coerceAtLeast(0L) }
                .getOrDefault(0L)
                .takeIf { it > 0L }
                ?: resumeAfterStopPositionMs?.takeIf { it > 0L }
                ?: _state.value.positionMs.coerceAtLeast(0L)
            )
        if (needsResolution && player.currentMediaItemIndex in 0 until player.mediaItemCount) {
            // Preserve the restored/current song position when resolving a placeholder, expired stream,
            // or network-changed stream (e.g. Cellular in car -> Home Wi-Fi) so playback resumes
            // immediately on the first tap without needing manual skips.
            resumeAfterStopPositionMs = null
            lastPausedAtElapsedMs = 0L
            lastPausedOutputRouteKey = null
            networkChangedWhilePaused = false
            if (routeChangedWhilePaused) {
                applyDacRoutingFor(currentSourceRateHz())
                audioSinks.forEach { sink ->
                    if (routedDacDeviceId == null) runCatching { sink.setPreferredDevice(null) }
                }
            }
            _state.update { it.copy(error = null) }
            // manualNavigation=true: this is the user/external Play resuming the
            // song they are looking at. A failed re-resolve must hold with a
            // retry error, never auto-skip to the next track.
            com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                action = "resume_requires_resolution",
                detail = "track=${_state.value.current?.title} pos=${preservedPosMs}ms " +
                    "placeholder=${!hasNonPlaceholderUri} expired=$isDead error=$hasError " +
                    "stale=$stalePausedRemoteStream networkChanged=$networkChangedSincePause external=$fromExternalController",
                result = "resolving_same_track",
            )
            resolveAndPlayQueueItem(
                index = player.currentMediaItemIndex,
                startPositionMs = preservedPosMs,
                forceReResolve = stalePausedRemoteStream || networkChangedSincePause || isDead || hasError,
                manualNavigation = true,
            )
            return@onMain
        }
        // Local files are already decoded from disk; a same-position seek only
        // adds an audible gap. Route changes still go through the output
        // monitor/audio sink, so keep the fast path for downloaded songs.
        // A frozen playhead gets the same treatment even without a recorded
        // pause: Play re-anchors the AudioTrack at the current position so a
        // wedged renderer wakes immediately instead of waiting for the watchdog.
        val frozenPlayhead = frozenPlayheadSinceMs != 0L &&
            SystemClock.elapsedRealtime() - frozenPlayheadSinceMs >= FROZEN_PLAYHEAD_REPORT_MS
        val shouldReanchorSink = !isLocalTrack && (
            frozenPlayhead ||
                shouldReanchorAudioTrackOnResume(
                    routeChangedWhilePaused = routeChangedWhilePaused,
                    fromExternalController = fromExternalController,
                    onBluetoothOutput = onBluetoothOutput,
                    pausedDurationMs = pausedElapsedMs,
                )
            )
        lastPausedAtElapsedMs = 0L
        lastPausedOutputRouteKey = null
        networkChangedWhilePaused = false
        if (routeChangedWhilePaused) {
            applyDacRoutingFor(currentSourceRateHz())
            audioSinks.forEach { sink ->
                if (routedDacDeviceId == null) runCatching { sink.setPreferredDevice(null) }
            }
        }
        if (player.playbackState == Player.STATE_ENDED) {
            val currentId = player.currentMediaItem?.mediaId
            val playerDur = runCatching { player.duration }.getOrDefault(0L)
            val replayAt = if (forcedStartPosition != null) null else lastPausedPositionMs.takeIf { position ->
                position > 0L &&
                    lastPausedMediaId == currentId &&
                    (playerDur <= 0L || position < playerDur - 300L)
            }
            if (replayAt != null && player.currentMediaItemIndex in 0 until player.mediaItemCount) {
                val index = player.currentMediaItemIndex
                android.util.Log.i(
                    "MusicPlayer",
                    "Resuming '$currentId' at ${replayAt}ms after an output handoff instead of restarting/advancing",
                )
                lastSeekTargetMs = replayAt
                lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
                player.seekTo(index, replayAt)
                resetPlayhead(replayAt, currentId)
            } else {
                seekTo(0)
            }
            player.prepare()
        } else if (shouldReanchorSink && player.currentMediaItemIndex in 0 until player.mediaItemCount) {
            // Re-anchor with a same-position seek so Android flushes any pre-Bluetooth AudioTrack
            // and opens a fresh audio session bound cleanly to the Tesla / Bluetooth A2DP sink.
            android.util.Log.i(
                "MusicPlayer",
                "Re-anchoring AudioTrack on resume (frozen=$frozenPlayhead, routeChanged=$routeChangedWhilePaused, bt=$onBluetoothOutput, external=$fromExternalController, pos=${preservedPosMs}ms)",
            )
            resetRenderWatchdog()
            if (preservedPosMs > 0L) {
                lastSeekTargetMs = preservedPosMs
                lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
            }
            runCatching { player.seekTo(player.currentMediaItemIndex, preservedPosMs) }
            player.prepare()
        } else if (player.playbackState == Player.STATE_IDLE) {
            player.prepare()
        }
        runCatching {
            val safeVol = AudioFocusPolicy.sanitizedVolume(appVolume)
            if (unduckedVolume == null && player.volume <= 0.01f && safeVol > 0.01f) {
                player.volume = safeVol
            }
        }
        resetRenderWatchdog()
        outgoingPlayer?.play()
        player.play()
        runCatching { autoMixCoordinator.get().setTransportPaused(false) }
    }

    fun pause() = pauseInternal(focusInitiated = false)

    /**
     * @param focusInitiated true when this pause answers an audio-focus loss.
     *   Such a pause must leave the focus request in place: the platform only
     *   delivers AUDIOFOCUS_GAIN back to the app that still owns the lost
     *   request, so abandoning it here would strand [pauseForAudioFocus]'s
     *   recovery and a brief interruption would never resume.
     */
    private fun pauseInternal(focusInitiated: Boolean, zeroVolumeInitiated: Boolean = false) {
        if (!zeroVolumeInitiated) {
            zeroVolumePlaybackObserver.onManualAction()
        }
        // A deliberate pause supersedes a focus-induced one, so a later
        // AUDIOFOCUS_GAIN must not resurrect playback the user stopped.
        if (!focusInitiated) {
            focusPauseAwaitingRecovery = false
            pausedForTransientOfflineAtMs = 0L
            lastNoisyPauseAtElapsedMs = 0L
            lastNoisyPauseDeviceKey = null
        }
        val selectedMediaId = _state.value.current?.mediaIdKey()
        pausedResolutionMediaId = selectedMediaId?.takeIf { mediaId ->
            resolvingMediaIds[mediaId] == playRequestGeneration.get()
        }
        cancelPendingPlaybackResolution()
        onMain {
            exclusiveUsbOutput.setPaused(true)
            if (isCasting) castPlayback?.pause()
            // Set for the duration of the player pause so the
            // onPlayWhenReadyChanged listener sees it no matter which thread
            // this ran on, and clear it before the state bookkeeping below.
            pausingForAudioFocus = focusInitiated
            try {
                // Pauses the incoming AutoMix deck too (it is not the active
                // player until the blend's hand-over point).
                runCatching { autoMixCoordinator.get().setTransportPaused(true) }
                outgoingPlayer?.pause()
                if (playerDelegate.isInitialized()) player.pause()
            } finally {
                pausingForAudioFocus = false
            }
            lastPausedAtElapsedMs = SystemClock.elapsedRealtime()
            lastPausedOutputRouteKey = currentAudioRouteKey()
            if (playerDelegate.isInitialized()) {
                val pausedPos = runCatching { player.currentPosition }
                    .getOrDefault(0L)
                    .coerceAtLeast(0L)
                if (pausedPos > 0L || player.playbackState != Player.STATE_ENDED) {
                    lastPausedMediaId = player.currentMediaItem?.mediaId
                    lastPausedPositionMs = pausedPos
                }
            }
            _state.update { it.copy(isPlaying = false, isBuffering = false) }
            checkpointPodcastProgress()
            val pausedSnap = _state.value
            if (pausedSnap.queue.size >= 2 && pausedSnap.currentIndex in pausedSnap.queue.indices) {
                val livePos = if (playerDelegate.isInitialized() && player.playbackState != Player.STATE_IDLE) {
                    runCatching { player.currentPosition.coerceAtLeast(0L) }.getOrDefault(pausedSnap.positionMs)
                } else {
                    pausedSnap.positionMs
                }
                val liveShuffleOrder = if (
                    pausedSnap.shuffleEnabled &&
                    playerDelegate.isInitialized() &&
                    player.shuffleModeEnabled &&
                    player.mediaItemCount == pausedSnap.queue.size
                ) {
                    currentPlayOrder()
                } else {
                    emptyList()
                }
                runCatching {
                    previewQueueRepository.get().updateActiveQueuePosition(
                        tracks = pausedSnap.queue,
                        index = pausedSnap.currentIndex,
                        positionMs = livePos,
                        shuffleEnabled = pausedSnap.shuffleEnabled,
                        shuffleOrder = liveShuffleOrder,
                    )
                }
            }
            persistPlaybackSession(immediate = true)
        }
    }

    /**
     * Asks the platform for media audio focus. Returns true when focus was granted
     * (or no focus manager applies, e.g. Cast); false when another foreground app
     * holds exclusive focus and refused our request.
     */
    private fun requestMediaAudioFocus(): Boolean {
        if (isCasting) return true
        val manager = audioManager ?: return true
        val attributes = audioFocusAttributes ?: return true
        val result = synchronized(audioFocusLock) {
            val request = audioFocusRequest
                ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener(audioFocusChangeListener)
                    .setWillPauseWhenDucked(false)
                    .build()
                    .also { audioFocusRequest = it }
            runCatching { manager.requestAudioFocus(request) }
                .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        }
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            android.util.Log.w("MusicPlayer", "Audio focus request refused ($result)")
            return false
        }
        return true
    }

    private fun abandonMediaAudioFocus() {
        val manager = audioManager ?: return
        synchronized(audioFocusLock) {
            runCatching {
                audioFocusRequest?.let { request -> manager.abandonAudioFocusRequest(request) }
            }
        }
    }

    private fun handleAudioFocusChange(focusChange: Int) {
        val action = AudioFocusPolicy.actionFor(focusChange)
        android.util.Log.i("MusicPlayer", "Audio focus change: $focusChange -> $action")
        onMain {
            when (action) {
                AudioFocusAction.Restore -> restoreAfterAudioFocus()
                AudioFocusAction.PausePermanently -> pauseForAudioFocus(autoRestore = false)
                AudioFocusAction.PauseTransiently -> pauseForAudioFocus(autoRestore = true)
                AudioFocusAction.Duck -> setDucked(true)
                AudioFocusAction.KeepPlaying -> Unit
            }
        }
    }

    /**
     * Pauses for a focus loss as a real (recoverable) pause: playWhenReady goes
     * false, the clock and the pause icon agree, and the play button works.
     * Transient losses remember the intent so AUDIOFOCUS_GAIN restores playback.
     */
    private fun pauseForAudioFocus(autoRestore: Boolean) {
        if (isCasting) return
        val playing = _state.value.isPlaying ||
            (playerDelegate.isInitialized() && player.playWhenReady)
        // A permanent loss must also clear any intent left by an earlier
        // transient one, so this assignment is unconditional.
        focusPauseAwaitingRecovery = autoRestore && playing
        if (playing) pauseInternal(focusInitiated = true)
    }

    private fun restoreAfterAudioFocus() {
        unduckedVolume?.let { level ->
            unduckedVolume = null
            val safeLevel = AudioFocusPolicy.sanitizedVolume(level, AudioFocusPolicy.sanitizedVolume(appVolume))
            if (playerDelegate.isInitialized()) runCatching { player.volume = safeLevel }
        }
        if (!focusPauseAwaitingRecovery) return
        focusPauseAwaitingRecovery = false
        // The user paused by hand during the interruption: respect it.
        if (_state.value.isPlaying) return
        if (playerDelegate.isInitialized() && player.playWhenReady) return
        android.util.Log.i("MusicPlayer", "Audio focus regained — resuming interrupted playback")
        resume()
    }

    /** Keeps playing at a reduced level while the holder asked for a duck. */
    private fun setDucked(ducked: Boolean) {
        if (isCasting || !playerDelegate.isInitialized()) return
        if (ducked) {
            if (unduckedVolume != null) return
            val current = AudioFocusPolicy.sanitizedVolume(
                runCatching { player.volume }.getOrDefault(appVolume),
                AudioFocusPolicy.sanitizedVolume(appVolume),
            )
            val duckTarget = AudioFocusPolicy.duckedVolumeFor(appVolume)
            if (current <= duckTarget) return
            unduckedVolume = current
            runCatching { player.volume = duckTarget }
        } else {
            val level = AudioFocusPolicy.sanitizedVolume(
                unduckedVolume ?: appVolume,
                AudioFocusPolicy.sanitizedVolume(appVolume),
            )
            unduckedVolume = null
            runCatching { player.volume = level }
        }
    }

    fun setAppVolume(volume: Float) = onMain {
        val clamped = AudioFocusPolicy.sanitizedVolume(volume, appVolume)
        if (isCasting) {
            // Slider / volume keys drive the receiver only; local playback
            // volume and its saved value stay untouched.
            castVolume = clamped
            _state.update { it.copy(appVolume = clamped) }
            castPlayback?.setVolume(clamped)
            return@onMain
        }
        appVolume = clamped
        _state.update { it.copy(appVolume = clamped) }
        if (playerDelegate.isInitialized() && unduckedVolume == null) {
            runCatching { player.volume = clamped }
        }
        runCatching { nativeAudioEngine.get().setOutputVolume(if (bitPerfectEnabled) 1f else clamped) }
        runCatching { autoMixCoordinator.get().setBaseVolume(clamped) }
        // Persist once the slider settles, not on every drag event (60-120/s
        // of DataStore writes). Each write also echoed back through the
        // collector below, snapping the slider/volume to an older value
        // mid-drag, which made the in-app volume feel jumpy.
        appVolumePersistJob?.cancel()
        appVolumePersistJob = applicationScope.launch {
            delay(APP_VOLUME_PERSIST_DEBOUNCE_MS)
            settingsPreferences.setAppVolume(clamped)
        }
    }

    fun togglePlayPause() = onMain {
        if (isCasting) {
            if (_state.value.isPlaying || _state.value.isBuffering) pause() else resume()
            return@onMain
        }
        if (playRequest?.isActive == true && _state.value.isBuffering) {
            pause()
            return@onMain
        }
        // A tap while the keep-alive re-resolve is backing off means "now":
        // nudge the loop instead of pausing a track that is already stopped
        // by a dead stream and visibly restoring.
        if (playbackRecoveryJob?.isActive == true && _state.value.isBuffering) {
            recoveryRetryNow = true
            resume()
            return@onMain
        }
        val holdingUsb = exclusiveUsbOutput.isActive() && !exclusiveUsbOutput.isPaused()
        // The UI/car believes it is playing, yet the engine is parked (IDLE/ENDED, or READY but not
        // rendering) with no resolve in flight: a tap here used to flip "pause" on a dead player
        // and then do nothing. It means "play now" — rebuild the session cleanly.
        val engineDead = _state.value.isPlaying &&
            !holdingUsb &&
            playRequest?.isActive != true &&
            playerDelegate.isInitialized() &&
            (player.playbackState == Player.STATE_IDLE ||
                player.playbackState == Player.STATE_ENDED ||
                (player.playbackState == Player.STATE_READY && !player.isPlaying))
        if (engineDead) {
            recoverStalledPlayback("tap-on-dead-engine", forceYouTube = false)
            return@onMain
        }
        val playing = isEffectivelyPlaying() || holdingUsb
        if (playing) pause() else resume()
    }

    @MainThread
    private fun retryInterruptedPlayback(): Boolean {
        val snapshot = _state.value
        val track = snapshot.current ?: return false
        if (snapshot.error == null || track.isLocalTrack()) return false
        errorRetryCount = 0
        // Retry the SAME song in place instead of rebuilding the whole queue
        // through startResolvedQueuePlayback (which could mark the song
        // unavailable and skip to the next one after repeated failures).
        if (playerDelegate.isInitialized() && player.mediaItemCount > 0) {
            val index = when {
                player.currentMediaItemIndex in 0 until player.mediaItemCount -> player.currentMediaItemIndex
                snapshot.currentIndex in 0 until player.mediaItemCount -> snapshot.currentIndex
                else -> C.INDEX_UNSET
            }
            if (index != C.INDEX_UNSET) {
                val startPos = runCatching { player.currentPosition }.getOrDefault(0L)
                    .takeIf { it > 0L }
                    ?: snapshot.positionMs.coerceAtLeast(0L)
                _state.update { it.copy(error = null) }
                resolveAndPlayQueueItem(
                    index = index,
                    startPositionMs = startPos,
                    forceReResolve = true,
                    manualNavigation = true,
                )
                return true
            }
        }
        val queue = snapshot.queue.ifEmpty { listOf(track) }
        startResolvedQueuePlayback(
            tracks = queue,
            selectedIndex = snapshot.currentIndex.coerceIn(queue.indices),
            startPositionMs = snapshot.positionMs,
            sourceLabel = snapshot.sourceLabel,
            endlessDiscover = snapshot.isEndlessQueue,
            startShuffled = snapshot.shuffleEnabled,
            allowFailureSkip = false,
            sourcePlaylistId = snapshot.sourcePlaylistId,
        )
        return true
    }
    /** Returns the live sub-millisecond playback position of the active audio player. */
    fun currentPositionMs(): Long {
        if (Looper.myLooper() == Looper.getMainLooper() && playerDelegate.isInitialized()) {
            return runCatching { player.currentPosition.coerceAtLeast(0L) }.getOrDefault(_state.value.positionMs)
        }
        return _state.value.positionMs
    }
    fun seekTo(positionMs: Long) = onMain {
        zeroVolumePlaybackObserver.onManualAction()
        if (isCasting) {
            castPlayback?.seek(positionMs.coerceAtLeast(0))
            return@onMain
        }
        if (autoMixCoordinator.get().isEnabled) {
            autoMixCoordinator.get().handleSeekEvent(positionMs.coerceAtLeast(0))
        } else {
            cancelCrossfade()
        }
        cancelActiveUpgrade()
        currentTrackCacheJob?.cancel()
        currentTrackCacheJob = null
        preloadJob?.cancel()
        preloadJob = null
        val target = positionMs.coerceAtLeast(0)
        val now = SystemClock.elapsedRealtime()
        lastSeekTargetMs = target
        lastSeekAtElapsedMs = now
        playheadPosMs = target
        playheadWallMs = now
        exclusiveUsbOutput.noteSeek(target * 1_000L)
        player.seekTo(target)
        _state.update { it.copy(positionMs = target, isBuffering = true) }
        checkpointPodcastProgress()
    }

    /**
     * Restarts the current song from 0:00 for an explicit voice/car command.
     * Unlike the Previous button this never walks back to an earlier queue
     * item, and it works while paused, ended, stopped, or still resolving.
     */
    fun restartCurrentTrack(): Boolean {
        if (_state.value.current == null) return false
        onMain {
            val current = _state.value.current ?: return@onMain
            resumeAfterStopPositionMs = null
            if (isCasting) {
                resetPlayhead(0L, current.mediaIdKey())
                resumeStartOverrideMs = null
                _state.update { it.copy(positionMs = 0L) }
                castPlayback?.seek(0L)
                castPlayback?.play()
                return@onMain
            }
            resumeStartOverrideMs = 0L
            seekTo(0L)
            resume(forceStart = true)
        }
        return true
    }

    internal fun resetPlayhead(startPosMs: Long = 0L, key: String? = null) {
        val now = SystemClock.elapsedRealtime()
        val target = startPosMs.coerceAtLeast(0L)
        lastSeekTargetMs = target
        lastSeekAtElapsedMs = now
        playheadPosMs = target
        playheadWallMs = now
        playheadKey = key
        playheadMoving = false
    }

    /**
     * Masks pre-seek position reads with the seek target while ExoPlayer
     * lands the seek. Self-healing: the window expires on its own and any
     * track change clears it, so a failed seek can only pin the display for
     * [SEEK_SETTLE_WINDOW_MS], never wedge it.
     */
    private fun settleSeekPosition(rawPosMs: Long): Long {
        val target = lastSeekTargetMs
        if (target < 0L) return rawPosMs
        if (SystemClock.elapsedRealtime() - lastSeekAtElapsedMs > SEEK_SETTLE_WINDOW_MS) {
            lastSeekTargetMs = -1L
            return rawPosMs
        }
        return target
    }

    private fun exclusiveAwarePositionMs(fallbackMs: Long): Long {
        if (!exclusiveUsbOutput.isActive()) return fallbackMs
        return playheadPosMs.coerceAtLeast(0L)
    }

    internal fun isCurrentMediaMatch(player: Player, expected: PlayableTrack?): Boolean {
        if (expected == null) return false
        val currentItem = runCatching { player.currentMediaItem }.getOrNull() ?: return false

        // Never treat "some item is playing" as a match: while a manual skip is
        // resolving the new queue item, ExoPlayer is still on the OLD item and
        // must not hijack the new track's position/duration.
        val currentIndex = runCatching { player.currentMediaItemIndex }.getOrNull() ?: -1
        if (currentIndex >= 0 && currentIndex == _state.value.currentIndex && currentIndex in 0 until player.mediaItemCount) {
            return true
        }

        val itemMediaId = currentItem.mediaId
        val expectedKey = expected.mediaIdKey()
        if (itemMediaId == expectedKey) return true

        val expectedVideoId = expected.videoId?.takeIf { it.isNotBlank() }
        if (expectedVideoId != null) {
            if (itemMediaId == expectedVideoId) return true
            if (itemMediaId.removePrefix("local:") == expectedVideoId) return true
        }

        val expectedPlaybackUrl = expected.playbackUrl?.takeIf { it.isNotBlank() }
        if (expectedPlaybackUrl != null) {
            if (itemMediaId == expectedPlaybackUrl || itemMediaId == "local:$expectedPlaybackUrl") return true
            if (itemMediaId.removePrefix("local:") == expectedPlaybackUrl) return true
            val uriStr = currentItem.localConfiguration?.uri?.toString()
            if (uriStr == expectedPlaybackUrl || uriStr == "file://$expectedPlaybackUrl") return true
        }

        val itemTitle = currentItem.mediaMetadata.title?.toString()?.trim()
        val itemArtist = currentItem.mediaMetadata.artist?.toString()?.trim()
        val expectedTitle = expected.title.trim()
        val expectedArtist = expected.artist.trim()
        if (!itemTitle.isNullOrBlank() && itemTitle.equals(expectedTitle, ignoreCase = true)) {
            if (itemArtist.isNullOrBlank() || expectedArtist.isBlank() ||
                itemArtist.equals(expectedArtist, ignoreCase = true) ||
                itemArtist.contains(expectedArtist, ignoreCase = true) ||
                expectedArtist.contains(itemArtist, ignoreCase = true)
            ) {
                return true
            }
        }

        val queryKey = "query:${expected.artist.lowercase()}|${expected.title.lowercase()}"
        if (itemMediaId == queryKey) return true

        return false
    }

    /**
     * Accurate audio playhead clock.
     * In standard playback, aligns with ExoPlayer's true hardware audio presentation position
     * ([Player.getCurrentPosition]) to ensure sub-millisecond sync with vocals and lyrics.
     * When scrubbing, holds at [lastSeekTargetMs] during the settle window.
     * In exclusive USB bit-perfect mode, follows the DAC stream clock without blocking ExoPlayer.
     */
    private fun advancePlayhead(playing: Boolean): Long {
        if (isCasting || isOverlapMixActive) {
            return _state.value.positionMs
        }
        val now = SystemClock.elapsedRealtime()
        val seekAge = now - lastSeekAtElapsedMs
        if (lastSeekTargetMs >= 0L && seekAge in 0..SEEK_SETTLE_WINDOW_MS) {
            return lastSeekTargetMs
        }
        val key = _state.value.current?.let { track ->
            track.videoId?.takeIf { it.isNotBlank() } ?: "${track.title}|${track.artist}"
        }
        if (lastSeekTargetMs >= 0L) {
            if (seekAge in 0..SEEK_SETTLE_WINDOW_MS) {
                playheadPosMs = lastSeekTargetMs
                playheadWallMs = now
                playheadKey = key
                playheadMoving = playing
                return playheadPosMs
            } else {
                lastSeekTargetMs = -1L
            }
        }
        if (key != playheadKey) {
            playheadKey = key
            playheadPosMs = 0L
            playheadWallMs = now
            playheadMoving = playing
        }
        if (!exclusiveUsbOutput.isActive() && playerDelegate.isInitialized()) {
            val playbackState = player.playbackState
            val currentMediaMatch = isCurrentMediaMatch(player, _state.value.current)
            if (currentMediaMatch && (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING)) {
                val exoPos = player.currentPosition.coerceAtLeast(0L)
                if (playbackState == Player.STATE_BUFFERING && playheadPosMs == 0L && exoPos > 1_500L) {
                    return 0L
                }
                playheadPosMs = exoPos
                playheadWallMs = now
                playheadMoving = playing && playbackState == Player.STATE_READY
                val dur = _state.value.durationMs
                return if (dur > 0L) exoPos.coerceAtMost(dur) else exoPos
            } else if (playbackState == Player.STATE_ENDED && currentMediaMatch) {
                val dur = if (_state.value.durationMs > 0L) _state.value.durationMs else player.duration.coerceAtLeast(0L)
                playheadPosMs = dur
                playheadWallMs = now
                playheadMoving = false
                return dur
            }
            playheadMoving = false
            playheadWallMs = now
            return playheadPosMs
        }
        if (!playing) {
            if (playheadMoving) {
                playheadPosMs += (now - playheadWallMs).coerceAtLeast(0L)
                playheadMoving = false
            }
            playheadWallMs = now
            val dur = _state.value.durationMs
            return if (dur > 0L) playheadPosMs.coerceAtMost(dur) else playheadPosMs
        }
        if (!playheadMoving) {
            playheadWallMs = now
            playheadMoving = true
        }
        val pos = playheadPosMs + (now - playheadWallMs).coerceAtLeast(0L)
        val dur = _state.value.durationMs
        return if (dur > 0L) pos.coerceAtMost(dur) else pos
    }

    private fun publishExclusiveDrift() {
        if (exclusiveUsbOutput.isPaused()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSignalPathMs < SIGNAL_PATH_TICK_MS) return
        lastSignalPathMs = now
        val rate = exclusiveUsbOutput.currentRateHz()
        if (rate > 0) {
            healthTracker.sampleExclusive(
                exclusiveUsbOutput.framesWritten(),
                rate,
                now,
                true,
            )
        }
        _signalPath.value = _signalPath.value.copy(
            driftPpm = healthTracker.driftPpm,
            glitchCount = healthTracker.glitchCount,
            isPlaying = _state.value.isPlaying,
        )
    }


    fun seekToQueueItem(index: Int) = onMain {
        if (isCasting) {
            val snapshot = _state.value
            if (index in snapshot.queue.indices) {
                val targetTrack = snapshot.queue[index]
                _state.value = snapshot.copy(current = targetTrack, currentIndex = index,
                    positionMs = 0, durationMs = targetTrack.durationMs ?: findKnownDuration(targetTrack) ?: 0L, error = null)
                castPlayback?.load(_state.value)
            }
            return@onMain
        }
        val snapshot = _state.value
        // If user taps the song currently playing, restart it from 0:00 immediately
        if (index in snapshot.queue.indices && index == snapshot.currentIndex) {
            seekTo(0)
            player.play()
            return@onMain
        }
        if (index in snapshot.queue.indices && index != snapshot.currentIndex) {
            recordHistory(snapshot.current?.mediaIdKey())
        }
        resetPlayhead(0L, snapshot.queue.getOrNull(index)?.mediaIdKey())
        if (index in 0 until player.mediaItemCount) {
            resolveAndPlayQueueItem(index, manualNavigation = true)
        } else {
            playPendingQueueItem(index, _state.value)
        }
    }
    fun previous() = onMain {
        zeroVolumePlaybackObserver.onManualAction()
        if (isCasting) {
            if (_state.value.positionMs > 5_000) seekTo(0)
            else seekToQueueItem(previousQueueIndex(_state.value))
            return@onMain
        }
        cancelCrossfade()
        val pendingState = _state.value
        val isResolvingCurrent = pendingState.currentIndex != player.currentMediaItemIndex ||
            playRequest?.isActive == true
        val pos = if (isResolvingCurrent) 0L else settleSeekPosition(player.currentPosition.coerceAtLeast(0L))
        if (pos > 5_000) {
            seekTo(0)
        } else {
            // Smart Previous (linear order only — under shuffle the history
            // walk below already returns what actually played, queued or
            // not, and "original context position" is undefined): when the
            // last-heard track was a user queue insertion, resolve the
            // conflict per the user's setting instead of silently dropping
            // back into playlist order.
            if (!pendingState.shuffleEnabled && previousNavigationMode != PreviousNavigationMode.CONTEXT) {
                val currentKey = pendingState.current?.mediaIdKey()
                val journalPrev = synchronized(playJournal) {
                    playJournal.peekPrevious(currentKey, pendingState.queue.map { it.mediaIdKey() })
                }
                if (journalPrev != null && journalPrev.wasUserQueued) {
                    val index = pendingState.queue.indexOfFirst { it.mediaIdKey() == journalPrev.key }
                    if (index >= 0) {
                        when (previousNavigationMode) {
                            PreviousNavigationMode.QUEUE -> playJournalEntry(journalPrev, index, pendingState)
                            PreviousNavigationMode.ASK -> previousChoiceEvents.tryEmit(PreviousChoice(index))
                            PreviousNavigationMode.CONTEXT -> {}
                        }
                        if (previousNavigationMode != PreviousNavigationMode.CONTEXT) return@onMain
                    }
                }
            }
            previousContext(pendingState)
        }
    }

    /** Resolve a smart-Previous ask by replaying the played queue insertion. */
    fun previousChooseQueued() = onMain {
        val pendingState = _state.value
        val currentKey = pendingState.current?.mediaIdKey()
        val entry = synchronized(playJournal) {
            playJournal.peekPrevious(currentKey, pendingState.queue.map { it.mediaIdKey() })
        } ?: return@onMain
        val index = pendingState.queue.indexOfFirst { it.mediaIdKey() == entry.key }
        if (index >= 0) playJournalEntry(entry, index, pendingState)
    }

    /** Resolve a smart-Previous ask by keeping original context order (skipping user-queued insertions). */
    fun previousChooseContext() = onMain {
        val pendingState = _state.value
        val currentKey = pendingState.current?.mediaIdKey()
        synchronized(playJournal) {
            val prev = playJournal.peekPrevious(currentKey, pendingState.queue.map { it.mediaIdKey() })
            if (prev != null && prev.wasUserQueued) {
                playJournal.consumeThrough(prev)
            }
        }
        previousContext(pendingState, skipUserQueued = true)
    }

    private fun playJournalEntry(entry: PlayJournal.Entry, index: Int, pendingState: MusicPlayerState) {
        synchronized(playJournal) { playJournal.consumeThrough(entry) }
        if (index in 0 until player.mediaItemCount) resolveAndPlayQueueItem(index)
        else playPendingQueueItem(index, pendingState)
    }

    /**
     * Classic Previous: history walk under shuffle, otherwise engine/logical
     * queue order. When [skipUserQueued] is true (or PreviousNavigationMode.CONTEXT),
     * steps past tracks spliced in via "Play next" back to the original playlist context.
     */
    private fun previousContext(
        pendingState: MusicPlayerState,
        skipUserQueued: Boolean = previousNavigationMode == PreviousNavigationMode.CONTEXT,
    ) {
        val timeline = player.currentTimeline
        val fromIndex = if (pendingState.currentIndex in 0 until player.mediaItemCount) {
            pendingState.currentIndex
        } else {
            player.currentMediaItemIndex
        }
        // Under shuffle, walk the explicit listening history first (which is also
        // seeded with all earlier tracks when replaying a saved queue). If history
        // is empty, still step backward through any earlier tracks positioned before
        // the current song in the active shuffle order (non-wrapping), only restarting
        // at 0:00 when we are truly at the start of the queue's play order.
        val historyIndex = if (pendingState.shuffleEnabled) popHistoryIndex(pendingState) else null
        if (historyIndex == null && pendingState.shuffleEnabled) {
            var shuffleOrderPrev = if (!timeline.isEmpty && fromIndex in 0 until player.mediaItemCount) {
                timeline.getPreviousWindowIndex(fromIndex, Player.REPEAT_MODE_OFF, true).takeIf { it != C.INDEX_UNSET }
            } else {
                null
            }
            var shuffleGuard = 0
            while (shuffleOrderPrev != null &&
                shuffleGuard++ < player.mediaItemCount &&
                (shuffleOrderPrev == fromIndex ||
                    shuffleOrderPrev == pendingState.currentIndex)
            ) {
                shuffleOrderPrev = timeline.getPreviousWindowIndex(shuffleOrderPrev, Player.REPEAT_MODE_OFF, true)
                    .takeIf { it != C.INDEX_UNSET }
            }
            if (shuffleOrderPrev != null && shuffleOrderPrev != fromIndex) {
                if (shuffleOrderPrev in 0 until player.mediaItemCount) resolveAndPlayQueueItem(shuffleOrderPrev)
                else playPendingQueueItem(shuffleOrderPrev, pendingState)
                return
            }
            seekTo(0)
            return
        }
        val repeatOne = player.repeatMode == Player.REPEAT_MODE_ONE ||
            pendingState.repeatMode == Player.REPEAT_MODE_ONE
        var candidatePrev = if (!timeline.isEmpty && fromIndex in 0 until player.mediaItemCount) {
            timeline.getPreviousWindowIndex(fromIndex, player.repeatMode, player.shuffleModeEnabled).takeIf { it != C.INDEX_UNSET }
        } else {
            player.previousMediaItemIndex.takeIf { it != C.INDEX_UNSET }
        }
        var guard = 0
        while (candidatePrev != null &&
            guard++ < player.mediaItemCount &&
            (candidatePrev == fromIndex ||
             candidatePrev == pendingState.currentIndex ||
             (skipUserQueued && candidatePrev in 0 until player.mediaItemCount &&
                 player.getMediaItemAt(candidatePrev).mediaId in userQueuedKeys))
        ) {
            if (repeatOne) break
            candidatePrev = timeline.getPreviousWindowIndex(candidatePrev, player.repeatMode, player.shuffleModeEnabled).takeIf { it != C.INDEX_UNSET }
        }
        val enginePrev = candidatePrev
        val index = historyIndex
            ?: if (enginePrev == null || enginePrev == fromIndex || enginePrev == pendingState.currentIndex || (repeatOne && enginePrev == player.currentMediaItemIndex)) {
                val logical = previousQueueIndex(pendingState, wrap = true)
                if (logical != C.INDEX_UNSET) logical else enginePrev
            } else {
                enginePrev
            }
        if (pendingState.queue.size <= 1) {
            seekTo(0)
            return
        }
        index.takeIf { it != C.INDEX_UNSET }?.let {
            if (it in 0 until player.mediaItemCount) resolveAndPlayQueueItem(it, manualNavigation = true)
            else playPendingQueueItem(it, pendingState)
        }
    }

    fun next() = onMain {
        zeroVolumePlaybackObserver.onManualAction()
        if (isCasting) {
            seekToQueueItem(nextQueueIndex(_state.value))
            return@onMain
        }
        val pendingState = _state.value
        recordHistory(pendingState.current?.mediaIdKey())
        val timeline = player.currentTimeline
        val fromIndex = if (pendingState.currentIndex in 0 until player.mediaItemCount) {
            pendingState.currentIndex
        } else {
            player.currentMediaItemIndex
        }
        val repeatOne = player.repeatMode == Player.REPEAT_MODE_ONE ||
            pendingState.repeatMode == Player.REPEAT_MODE_ONE
        var candidateNext = if (!timeline.isEmpty && fromIndex in 0 until player.mediaItemCount) {
            timeline.getNextWindowIndex(fromIndex, player.repeatMode, player.shuffleModeEnabled).takeIf { it != C.INDEX_UNSET }
        } else {
            player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }
        }
        var guard = 0
        while (candidateNext != null &&
            guard++ < player.mediaItemCount &&
            (candidateNext == fromIndex ||
             candidateNext == pendingState.currentIndex)
        ) {
            if (repeatOne) break
            candidateNext = timeline.getNextWindowIndex(candidateNext, player.repeatMode, player.shuffleModeEnabled).takeIf { it != C.INDEX_UNSET }
        }
        val engineNext = candidateNext
        // Under REPEAT_ONE the engine loops next/previous onto the current
        // item, so a manual next would replay the same track and look dead.
        // Fall through to the logical queue order instead; a single-track
        // loop (no logical next) still replays via the engine index.
        val index = if (engineNext == null || engineNext == fromIndex || engineNext == pendingState.currentIndex || (repeatOne && engineNext == player.currentMediaItemIndex)) {
            val logical = nextQueueIndex(pendingState)
            if (logical != C.INDEX_UNSET) logical else engineNext
        } else {
            engineNext
        }
        index.takeIf { it != C.INDEX_UNSET }?.let {
            if (it in 0 until player.mediaItemCount) resolveAndPlayQueueItem(it, manualNavigation = true)
            else playPendingQueueItem(it, pendingState)
        }
    }

    private fun recordHistory(mediaIdKey: String?) {
        if (mediaIdKey.isNullOrBlank()) return
        val matchingTrack = _state.value.current?.takeIf { it.mediaIdKey() == mediaIdKey }
            ?: _state.value.queue.firstOrNull { it.mediaIdKey() == mediaIdKey }
        synchronized(playJournal) {
            playJournal.record(mediaIdKey, mediaIdKey in userQueuedKeys)
            rememberSessionPlayedLocked(mediaIdKey, matchingTrack)
        }
    }

    private fun recordSessionPlayedTrack(track: PlayableTrack?) {
        if (track == null) return
        val key = track.mediaIdKey()
        synchronized(playJournal) {
            rememberSessionPlayedLocked(key, track)
        }
    }

    private fun rememberSessionPlayedLocked(mediaIdKey: String?, track: PlayableTrack?) {
        if (!mediaIdKey.isNullOrBlank()) {
            sessionPlayedMediaKeys.remove(mediaIdKey)
            sessionPlayedMediaKeys.add(mediaIdKey)
            while (sessionPlayedMediaKeys.size > MAX_SESSION_PLAYED_HISTORY) {
                sessionPlayedMediaKeys.iterator().let { it.next(); it.remove() }
            }
        }
        if (track != null) {
            val sig = normalizedSongSignature(track.title, track.artist)
            if (sig.isNotBlank()) {
                sessionPlayedSongSignatures.remove(sig)
                sessionPlayedSongSignatures.add(sig)
                while (sessionPlayedSongSignatures.size > MAX_SESSION_PLAYED_HISTORY) {
                    sessionPlayedSongSignatures.iterator().let { it.next(); it.remove() }
                }
            }
        }
    }

    /**
     * Queue tracks plus history entries still present in the queue, for
     * recently-played exclusion sets. History stores keys only; entries
     * that left the queue can't be resolved back to tracks and are skipped.
     */
    private fun List<PlayableTrack>.withHistoryTracks(): List<PlayableTrack> {
        if (playJournal.size == 0) return this
        val byKey = associateBy { it.mediaIdKey() }
        return this + playJournal.keys().mapNotNull { byKey[it] }
    }

    /**
     * Newest history entry that still exists in [snapshot]'s queue and isn't
     * the current track, resolved to its present queue index (or null).
     */
    private fun popHistoryIndex(snapshot: MusicPlayerState): Int? {
        val currentKey = snapshot.current?.mediaIdKey()
        val entry = synchronized(playJournal) {
            playJournal.popPrevious(currentKey) { key -> snapshot.queue.any { it.mediaIdKey() == key } }
        } ?: return null
        return snapshot.queue.indexOfFirst { it.mediaIdKey() == entry.key }
    }

    /**
     * Next queue indices in true playback order (shuffle/repeat aware) for
     * queue UI. Must be called on the main thread; falls back to logical
     * queue order when the engine isn't initialized yet.
     */
    fun peekUpcomingIndices(limit: Int = 3): List<Int> {
        val safeLimit = limit.coerceIn(1, 2_000)
        if (playerDelegate.isInitialized() && !player.currentTimeline.isEmpty) {
            val current = player.currentMediaItemIndex
            val walkRepeat = if (player.repeatMode == Player.REPEAT_MODE_ONE) {
                Player.REPEAT_MODE_OFF
            } else {
                player.repeatMode
            }
            val out = mutableListOf<Int>()
            val visited = HashSet<Int>()
            if (current >= 0) visited.add(current)
            var next = player.currentTimeline.getNextWindowIndex(
                current, walkRepeat, player.shuffleModeEnabled,
            )
            var guard = 0
            while (next != C.INDEX_UNSET && out.size < safeLimit && guard++ < player.mediaItemCount + 2) {
                if (!visited.add(next)) break
                if (next in 0 until player.mediaItemCount &&
                    player.getMediaItemAt(next).mediaId !in unavailableMediaIds
                ) {
                    out.add(next)
                }
                next = player.currentTimeline.getNextWindowIndex(next, walkRepeat, player.shuffleModeEnabled)
            }
            return out
        }
        val snapshot = _state.value
        if (snapshot.queue.isEmpty() || snapshot.currentIndex !in snapshot.queue.indices) return emptyList()
        return ((snapshot.currentIndex + 1) until minOf(snapshot.currentIndex + 1 + safeLimit, snapshot.queue.size)).toList()
    }

    private fun bumpPlayOrderVersion() {
        _state.update { it.copy(playOrderVersion = it.playOrderVersion + 1L) }
    }

    /** The live play order: shuffle order when shuffling, list order otherwise. */
    fun toggleShuffle() {
        // Read the engine state on the main thread when possible: a stale
        // state flag could otherwise make the toggle flip twice or re-shuffle
        // when the user meant to turn shuffle off.
        onMain {
            val currentlyOn = if (playerDelegate.isInitialized()) {
                player.shuffleModeEnabled || _state.value.shuffleEnabled
            } else {
                _state.value.shuffleEnabled
            }
            setShuffleEnabled(!currentlyOn)
        }
    }

    fun setShuffleEnabled(enabled: Boolean) = onMain {
        if (isCasting) {
            _state.update { it.copy(shuffleEnabled = enabled) }
            persistPlaybackSession()
            return@onMain
        }
        // Converge BOTH flags: refresh() mirrors the engine flag into state
        // on every player event, so returning early on engine-only equality
        // leaves a stale state flag behind â€” the toggle then visibly flips
        // back ("unsuffles itself") on the next event.
        if (player.shuffleModeEnabled == enabled && _state.value.shuffleEnabled == enabled) return@onMain
        cancelCrossfade()
        if (enabled && player.mediaItemCount > 1) {
            // Always deal a brand-new shuffle order when the user turns shuffle ON (reshuffles)
            // instead of restoring an old savedShuffleOrder that would replay previously heard songs.
            savedShuffleOrder = emptyList()
            val currentIdx = player.currentMediaItemIndex.takeIf { it in 0 until player.mediaItemCount } ?: 0
            val currentItem = runCatching { player.getMediaItemAt(currentIdx) }.getOrNull()
            recordHistory(currentItem?.mediaId ?: _state.value.current?.mediaIdKey())
            recordSessionPlayedTrack(_state.value.current ?: currentItem?.toPlayableTrack())
            reshuffleFrom(currentIdx)
        } else if (!enabled && player.mediaItemCount > 1) {
            savedShuffleOrder = emptyList()
        }
        player.shuffleModeEnabled = enabled
        preloadNextQueueItem(player.currentMediaItemIndex)
        _state.update { it.copy(shuffleEnabled = enabled, playOrderVersion = it.playOrderVersion + 1L) }
        // Keep the per-playlist shuffle memory in step even when shuffle is
        // toggled from the mini player, queue panel, notification or car.
        _state.value.sourcePlaylistId?.takeIf { it.isNotBlank() }?.let { pid ->
            runCatching { PlaylistShuffleMemory.setShuffled(appContext, pid, enabled) }
        }
        persistPlaybackSession()
    }

    /** A fresh shuffle order that keeps [current] at slot 0 and puts all unplayed songs first. */
    private fun reshuffleFrom(current: Int) {
        val count = player.mediaItemCount
        if (count <= 1) return
        val items = (0 until count).map { idx ->
            val item = player.getMediaItemAt(idx)
            val title = item.mediaMetadata.title?.toString().orEmpty()
            val artist = item.mediaMetadata.artist?.toString().orEmpty()
            item.mediaId to normalizedSongSignature(title, artist)
        }
        val (playedKeys, playedSigs) = synchronized(playJournal) {
            val keys = HashSet<String>(sessionPlayedMediaKeys.size + playJournal.size + 1)
            keys.addAll(sessionPlayedMediaKeys)
            keys.addAll(playJournal.keys())
            val sigs = HashSet<String>(sessionPlayedSongSignatures.size + 1)
            sigs.addAll(sessionPlayedSongSignatures)
            keys to sigs
        }
        val freshOrder = buildFreshShuffleOrder(
            totalCount = count,
            currentIndex = current.coerceIn(0, count - 1),
            mediaKeyAt = { items[it].first },
            songSignatureAt = { items[it].second },
            playedKeys = playedKeys,
            playedSignatures = playedSigs,
        )
        player.setShuffleOrder(DefaultShuffleOrder(freshOrder.toIntArray(), Random.nextLong()))
    }

    fun cycleRepeatMode() = setRepeatMode(
        when (state.value.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        },
    )

    fun setRepeatMode(mode: Int) = onMain {
        val supportedMode = when (mode) {
            Player.REPEAT_MODE_ONE, Player.REPEAT_MODE_ALL -> mode
            else -> Player.REPEAT_MODE_OFF
        }
        if (isCasting) {
            _state.update { it.copy(repeatMode = supportedMode) }
            persistPlaybackSession()
            return@onMain
        }
        cancelCrossfade()
        player.repeatMode = supportedMode
        _state.update { it.copy(repeatMode = supportedMode) }
        persistPlaybackSession()
    }
    fun cycleSpeed() = onMain {
        if (isCasting) {
            val next = when {
                _state.value.speed < 1f -> 1f
                _state.value.speed < 1.25f -> 1.25f
                _state.value.speed < 1.5f -> 1.5f
                _state.value.speed < 2f -> 2f
                else -> 0.75f
            }
            castPlayback?.setSpeed(next)
            return@onMain
        }
        cancelCrossfade()
        val next = when {
            player.playbackParameters.speed < 1f -> 1f
            player.playbackParameters.speed < 1.25f -> 1.25f
            player.playbackParameters.speed < 1.5f -> 1.5f
            player.playbackParameters.speed < 2f -> 2f
            else -> 0.75f
        }
        player.setPlaybackSpeed(next)
    }

    fun setPlaybackParameters(speed: Float, pitch: Float) = onMain {
        val clampedSpeed = speed.coerceIn(0.25f, 3.0f)
        val clampedPitch = pitch.coerceIn(0.25f, 3.0f)
        if (isCasting) {
            castPlayback?.setSpeed(clampedSpeed)
            _state.update { it.copy(speed = clampedSpeed, pitch = clampedPitch) }
            persistPlaybackSession()
            return@onMain
        }
        cancelCrossfade()
        player.playbackParameters = PlaybackParameters(clampedSpeed, clampedPitch)
        _state.update { it.copy(speed = clampedSpeed, pitch = clampedPitch) }
        persistPlaybackSession()
    }

    fun setSpeed(speed: Float) = onMain {
        val currentPitch = runCatching { player.playbackParameters.pitch }.getOrDefault(_state.value.pitch)
        setPlaybackParameters(speed, currentPitch)
    }

    fun setPitch(pitch: Float) = onMain {
        val currentSpeed = runCatching { player.playbackParameters.speed }.getOrDefault(_state.value.speed)
        setPlaybackParameters(currentSpeed, pitch)
    }

    fun resetPlaybackParameters() = onMain {
        setPlaybackParameters(1f, 1f)
    }

    /**
     * Pushes the headphone spatial settings into the audio thread's stage and
     * owns the head-tracking sensor's lifetime. With no rotation sensor,
     * head-tracked degrades to a fixed stage instead of going silent.
     */
    private fun applySpatialSettings(settings: MiscSettings) {
        val stage = com.lastwave.app.playback.spatial.SpatialAudioStage
        stage.crossfeed = settings.spatialCrossfeed
        stage.width = settings.spatialWidth
        stage.bassMono = settings.spatialBassMono
        val requested = settings.spatialAudioMode
        if (requested == com.lastwave.app.data.local.SpatialAudioMode.HEAD_TRACKED) {
            headTracker.start()
        } else {
            headTracker.stop()
        }
        stage.mode = if (requested == com.lastwave.app.data.local.SpatialAudioMode.HEAD_TRACKED &&
            !headTracker.isAvailable
        ) {
            com.lastwave.app.data.local.SpatialAudioMode.STATIC
        } else {
            requested
        }
    }

    /** Treats the listener's current facing as the centre of the stage. */
    fun recenterHeadTracking() = onMain { headTracker.recenter() }
    fun cycleSleepTimer() = onMain {
        setSleepTimerMinutes(SLEEP_TIMER_MINUTES[(sleepTimerStep + 1) % SLEEP_TIMER_MINUTES.size])
    }

    fun setSleepTimerMinutes(minutes: Int) = onMain {
        if (minutes < 0) return@onMain
        sleepTimerStep = SLEEP_TIMER_MINUTES.indexOf(minutes).coerceAtLeast(0)
        sleepTimerDeadlineMs = minutes.takeIf { it > 0 }
            ?.let { SystemClock.elapsedRealtime() + it * 60_000L }
        sleepTimerEndOfQueue = false
        _state.update {
            it.copy(
                sleepTimerRemainingMs = sleepTimerDeadlineMs?.minus(SystemClock.elapsedRealtime()),
                sleepTimerEndOfQueue = false,
            )
        }
    }

    /**
     * Sleep at the end of the current queue/playlist instead of on a clock:
     * playback stops when the last song finishes (before endless-queue
     * refills, autoplay-similar and repeat-all would continue it).
     */
    fun setSleepTimerEndOfQueue() = onMain {
        sleepTimerDeadlineMs = null
        sleepTimerStep = 0
        sleepTimerEndOfQueue = true
        _state.update { it.copy(sleepTimerRemainingMs = null, sleepTimerEndOfQueue = true) }
    }

    private fun clearSleepTimerState() {
        sleepTimerDeadlineMs = null
        sleepTimerStep = 0
        sleepTimerEndOfQueue = false
        _state.update { it.copy(sleepTimerRemainingMs = null, sleepTimerEndOfQueue = false) }
    }
    fun clearUpcoming() = onMain {
        if (isCasting) {
            _state.update { snapshot ->
                val queue = snapshot.queue.take(snapshot.currentIndex + 1)
                userQueuedKeys.retainAll(queue.mapTo(mutableSetOf()) { it.mediaIdKey() })
                snapshot.copy(queue = queue, isEndlessQueue = false)
            }
            persistPlaybackSession()
            return@onMain
        }
        cancelCrossfade()
        disableDiscoverQueue()
        disableRadioQueue()
        val current = player.currentMediaItemIndex
        if (current >= 0 && current + 1 < player.mediaItemCount) {
            player.removeMediaItems(current + 1, player.mediaItemCount)
        }
        val remainingKeys = (0 until player.mediaItemCount)
            .mapTo(mutableSetOf()) { player.getMediaItemAt(it).mediaId }
        userQueuedKeys.retainAll(remainingKeys)
        persistPlaybackSession()
    }
    /**
     * Stops playback and tears down the service.
     *
     * @param clearSession When true (the default â€” matches every existing
     *   caller's prior behavior), the persisted queue/track in
     *   SharedPreferences is wiped along with the in-memory state, so the
     *   next launch starts with no player. Pass false when the stop is
     *   incidental (e.g. the task was swiped from Recents while nothing was
     *   playing) and the last session should still be restorable the next
     *   time the app opens.
     */
    fun stopAndClear(clearSession: Boolean = true) = onMain {
        userQueuedKeys.clear()
        zeroVolumePlaybackObserver.onManualAction()
        // Captured before the player is torn down: afterwards it reports 0.
        val stoppedAtMs = runCatching {
            if (playerDelegate.isInitialized() && player.mediaItemCount > 0) player.currentPosition else null
        }.getOrNull()?.takeIf { it > 0L } ?: _state.value.positionMs
        if (isCasting) castPlayback?.disconnect()
        // stop any automix blend too
        autoMixCoordinator.get().cancelTransition(revertToPrimary = true)
        cancelCrossfade()
        resolutionRequests.values.forEach { it.second.cancel() }
        resolutionRequests.clear()
        cancelPendingPlaybackResolution()
        queueEnrichmentJob?.cancel()
        disableDiscoverQueue()
        disableRadioQueue()
        unavailableSkipJob?.cancel()
        sleepTimerDeadlineMs = null
        sleepTimerStep = 0
        sleepTimerEndOfQueue = false
        // Save the podcast resume position before the queue is torn down.
        checkpointPodcastProgress()
        // stop() keeps playWhenReady unchanged, so no listener callback would
        // ever abandon the focus we still hold — do it explicitly, or every
        // other media app keeps ducking to a stopped player.
        abandonMediaAudioFocus()
        player.stop()
        player.clearMediaItems()
        // Shuffle is engine state that survives stop()/clearMediaItems(): without
        // this reset the next fresh queue silently inherits shuffle while the
        // fresh state says off â€” until the first refresh() flips it back on.
        player.shuffleModeEnabled = false
        preparedStreams.clear()
        if (clearSession) {
            _state.update { live -> MusicPlayerState().withSubsystemStateFrom(live) }
            clearPersistedPlaybackSession()
            applicationScope.launch(Dispatchers.IO) { WidgetUpdater.clear(appContext) }
        } else {
            // Keep the song where it stopped, for resume() and for the saved
            // session that restores it after the process is gone.
            resumeAfterStopPositionMs = stoppedAtMs.coerceAtLeast(0L)
            _state.update { it.copy(isPlaying = false, isBuffering = false, positionMs = stoppedAtMs.coerceAtLeast(0L)) }
            persistPlaybackSession(immediate = true)
        }
        if (clearSession) resumeAfterStopPositionMs = null
        appContext.stopService(Intent(appContext, MusicPlaybackService::class.java))
    }
    fun removeQueueItem(index: Int) = onMain {
        if (isCasting) {
            val snapshot = _state.value
            if (index !in snapshot.queue.indices) return@onMain
            val queue = snapshot.queue.toMutableList().apply { removeAt(index) }
            if (queue.isEmpty()) {
                stopAndClear()
                return@onMain
            }
            val currentIndex = (snapshot.currentIndex - if (index < snapshot.currentIndex) 1 else 0)
                .coerceIn(queue.indices)
            _state.value = snapshot.copy(queue = queue, currentIndex = currentIndex, current = queue[currentIndex])
            if (index == snapshot.currentIndex) seekToQueueItem(currentIndex)
            persistPlaybackSession()
            return@onMain
        }
        cancelCrossfade()
        if (index in 0 until player.mediaItemCount) player.removeMediaItem(index)
    }
    fun insertQueueItem(index: Int, track: PlayableTrack) = onMain {
        val enriched = track.withYoutubeArtwork()
        // Undo of a swipe-remove: re-insertion keeps the original provenance
        // (marked again is a no-op for user-queued tracks).
        userQueuedKeys.add(enriched.mediaIdKey())
        if (isCasting) {
            val snapshot = _state.value
            val queue = snapshot.queue.toMutableList()
            val safeIndex = index.coerceIn(0, queue.size)
            queue.add(safeIndex, enriched)
            val currentIndex = (snapshot.currentIndex + if (safeIndex <= snapshot.currentIndex) 1 else 0)
                .coerceIn(queue.indices)
            _state.value = snapshot.copy(queue = queue, currentIndex = currentIndex, current = queue[currentIndex])
            persistPlaybackSession()
            return@onMain
        }
        val safeIndex = index.coerceIn(0, player.mediaItemCount)
        player.addMediaItem(safeIndex, enriched.toMediaItem())
        placeInsertedIndexInShuffleOrder(safeIndex, last = false)
        refresh(player)
        persistPlaybackSession()
    }
    fun clearQueueKeepCurrent() = onMain {
        cancelCrossfade()
        if (isCasting) {
            val snapshot = _state.value
            val currentTrack = snapshot.current ?: return@onMain
            _state.value = snapshot.copy(queue = listOf(currentTrack), currentIndex = 0, current = currentTrack)
            persistPlaybackSession()
            return@onMain
        }
        val count = player.mediaItemCount
        if (count <= 1) return@onMain
        val current = player.currentMediaItemIndex
        if (current !in 0 until count) return@onMain
        if (current + 1 < count) {
            player.removeMediaItems(current + 1, count)
        }
        if (current > 0) {
            player.removeMediaItems(0, current)
        }
        val snapshot = _state.value
        val currentTrack = snapshot.current
        if (currentTrack != null) {
            _state.value = snapshot.copy(queue = listOf(currentTrack), currentIndex = 0, current = currentTrack)
            persistPlaybackSession()
        }
    }
    fun moveQueueItem(fromIndex: Int, toIndex: Int) = onMain {
        if (fromIndex == toIndex) return@onMain
        if (isCasting) {
            val snapshot = _state.value
            if (fromIndex !in snapshot.queue.indices || toIndex !in snapshot.queue.indices) return@onMain
            val queue = snapshot.queue.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
            val currentIndex = when (snapshot.currentIndex) {
                fromIndex -> toIndex
                in minOf(fromIndex, toIndex)..maxOf(fromIndex, toIndex) ->
                    if (fromIndex < toIndex) snapshot.currentIndex - 1 else snapshot.currentIndex + 1
                else -> snapshot.currentIndex
            }.coerceIn(queue.indices)
            _state.value = snapshot.copy(queue = queue, currentIndex = currentIndex, current = queue[currentIndex])
            persistPlaybackSession()
            return@onMain
        }
        if (fromIndex in 0 until player.mediaItemCount && toIndex in 0 until player.mediaItemCount) {
            player.moveMediaItem(fromIndex, toIndex)
            bumpPlayOrderVersion()
        }
    }

    /**
     * Reorders two items by their real queue indices according to the active play order:
     * in linear mode moves the underlying media item; in shuffle mode updates ExoPlayer's
     * ShuffleOrder so dragging in the Up Next list directly controls what plays next.
     */
    fun moveInPlayOrder(fromQueueIndex: Int, toQueueIndex: Int) = onMain {
        if (fromQueueIndex == toQueueIndex) return@onMain
        if (isCasting || !playerDelegate.isInitialized() || !player.shuffleModeEnabled) {
            moveQueueItem(fromQueueIndex, toQueueIndex)
            return@onMain
        }
        if (fromQueueIndex !in 0 until player.mediaItemCount || toQueueIndex !in 0 until player.mediaItemCount) {
            return@onMain
        }
        val updatedOrder = reorderPlayOrder(currentPlayOrder(), fromQueueIndex, toQueueIndex)
        if (updatedOrder.size == player.mediaItemCount) {
            player.setShuffleOrder(DefaultShuffleOrder(updatedOrder.toIntArray(), Random.nextLong()))
            preloadNextQueueItem(player.currentMediaItemIndex)
            bumpPlayOrderVersion()
            persistPlaybackSession()
        }
    }
    fun clearError() = _state.update { it.copy(error = null) }
    fun retry() = onMain {
        val snapshot = _state.value
        val currentTrack = snapshot.current ?: return@onMain
        val queue = snapshot.queue.ifEmpty { listOf(currentTrack) }
        val activeShuffleOrder = if (snapshot.shuffleEnabled) {
            currentPlayOrder().takeIf { it.size == queue.size }.orEmpty()
        } else emptyList()
        unavailableMediaIds.clear()
        errorRetryCount = 0
        resolutionRequests.clear()
        startResolvedQueuePlayback(
            tracks = queue,
            selectedIndex = snapshot.currentIndex.coerceIn(queue.indices),
            startPositionMs = snapshot.positionMs,
            sourceLabel = snapshot.sourceLabel,
            endlessDiscover = snapshot.isEndlessQueue,
            startShuffled = snapshot.shuffleEnabled,
            savedShuffleOrder = activeShuffleOrder,
            sourcePlaylistId = snapshot.sourcePlaylistId,
        )
    }

    /**
     * Attaches a YouTube thumbnail when the video id is already known.
     * Does not search, and does not resolve streams. Scrolling a playlist
     * must not start resolver work.
     */
    internal fun enrichUpcomingQueue(currentIndex: Int) {
        queueEnrichmentJob?.cancel()
        queueEnrichmentJob = null
        if (currentIndex !in 0 until player.mediaItemCount) return
        // Podcast queues are finite lists of episodes: no artwork/related
        // enrichment from the music graph.
        val currentIsEpisode = player.getMediaItemAt(currentIndex).toPlayableTrack().mediaType ==
            MediaType.PODCAST_EPISODE
        if (currentIsEpisode) return
        val nextIndex = if (player.shuffleModeEnabled) player.nextMediaItemIndex else currentIndex + 1
        if (nextIndex == C.INDEX_UNSET || nextIndex !in 0 until player.mediaItemCount) return
        if (nextIndex == player.currentMediaItemIndex) return
        val item = player.getMediaItemAt(nextIndex)
        val track = item.toPlayableTrack()
        val videoId = track.videoId?.takeIf { it.isNotBlank() } ?: return
        if (!track.artworkUrl.isNullOrBlank()) return
        replaceMediaItemPreservingShuffle(nextIndex, track.withYoutubeArtwork().toMediaItem(
            item.localConfiguration?.customCacheKey?.let(preparedStreams::get)?.takeUnless { it.isExpired() },
        ))
        warmArtwork(track.copy(videoId = videoId))
    }

    private var thumbnailJob: Job? = null

    private fun warmArtwork(track: PlayableTrack) {
        val url = track.withYoutubeArtwork().artworkUrl?.takeIf(String::isNotBlank) ?: return
        val videoId = track.videoId
        thumbnailJob?.cancel()
        MetadataLog.delayed("thumbnail", videoId)
        thumbnailJob = applicationScope.launch {
            delay(MetadataLog.SETTLE_MS)
            MetadataLog.started("thumbnail", videoId)
            appContext.imageLoader.enqueue(ImageRequest.Builder(appContext).data(url).size(512).build())
        }
    }

    /**
     * Radio and discover growth hit the network. They wait until the current
     * song has been playing, so they do not share the startup connection
     * with the stream extract or the next-track prefetch.
     */
    internal fun scheduleDeferredRecommendations() {
        val generation = playRequestGeneration.get()
        val videoId = _state.value.current?.videoId
        recommendationJob?.cancel()
        MetadataLog.delayed("recommendations", videoId)
        recommendationJob = applicationScope.launch {
            delay(MetadataLog.SETTLE_MS)
            if (generation != playRequestGeneration.get()) {
                MetadataLog.skipped("recommendations", videoId)
                return@launch
            }
            MetadataLog.started("recommendations", videoId)
            withContext(Dispatchers.Main.immediate) {
                if (generation != playRequestGeneration.get()) return@withContext
                val index = player.currentMediaItemIndex
                if (index !in 0 until player.mediaItemCount) return@withContext
                if (discoverQueueActive && !radioQueueActive) {
                    appendMissingDiscoverTracks(discoverRepository.getCachedFeed().map(GeneratedTrack::toPlayableTrack))
                }
                extendDiscoverQueueIfNeeded(index)
                extendRadioQueueIfNeeded(index)
            }
        }
    }

    /**
     * Pre-resolves the next track into the active timeline and keeps a bounded
     * 3-track lookahead window warm in [streamResolver] so rapid skips hit cached URLs.
     */
    @MainThread
    internal fun preloadNextQueueItem(currentIndex: Int) {
        if (player.repeatMode == Player.REPEAT_MODE_ONE || _state.value.repeatMode == Player.REPEAT_MODE_ONE) return
        val nextIndex = if (player.shuffleModeEnabled) player.nextMediaItemIndex else currentIndex + 1
        if (nextIndex == C.INDEX_UNSET || nextIndex !in 0 until player.mediaItemCount || nextIndex == currentIndex) return
        val nextItem = player.getMediaItemAt(nextIndex)
        if (nextItem.localConfiguration?.uri?.scheme == "lastwave") {
            preloadNextTrack(nextIndex, nextItem.toPlayableTrack())
        }
        scheduleLookaheadPrefetchWindow(currentIndex)
    }

    @MainThread
    private fun scheduleLookaheadPrefetchWindow(currentIndex: Int) {
        val timeline = player.currentTimeline
        if (timeline.isEmpty || currentIndex !in 0 until timeline.windowCount) return
        val shuffle = player.shuffleModeEnabled
        val lookahead = ArrayList<PrefetchItem>(PrefetchResolver.DEFAULT_LOOKAHEAD)
        val unindexedTracks = ArrayList<Pair<Int, PlayableTrack>>(PrefetchResolver.DEFAULT_LOOKAHEAD)
        var idx = currentIndex
        var steps = 0
        while ((lookahead.size + unindexedTracks.size) < PrefetchResolver.DEFAULT_LOOKAHEAD && steps < PrefetchResolver.DEFAULT_LOOKAHEAD * 3) {
            steps++
            idx = timeline.getNextWindowIndex(idx, Player.REPEAT_MODE_OFF, shuffle)
            if (idx == C.INDEX_UNSET || idx == currentIndex || idx !in 0 until player.mediaItemCount) break
            val item = player.getMediaItemAt(idx)
            if (item.localConfiguration?.uri?.scheme != "lastwave") continue
            val track = item.toPlayableTrack()
            if (track.playbackUrl != null || track.isLocalTrack()) continue
            val identity = track.playbackIdentity()
            if (identity != null) {
                lookahead += PrefetchItem(identity = identity, durationMs = track.durationMs)
            } else if (track.title.isNotBlank()) {
                unindexedTracks += idx to track
            }
        }
        if (lookahead.isNotEmpty()) {
            streamResolver.prefetchWindow(lookahead)
        }
        if (unindexedTracks.isNotEmpty()) {
            val generation = playRequestGeneration.get()
            applicationScope.launch(Dispatchers.IO) {
                for ((_, track) in unindexedTracks) {
                    if (playRequestGeneration.get() != generation) break
                    val matchId = runCatching {
                        innerTube.findBestMatchOrNull(track.title, track.artist, prefetchStreams = false, expectedDurationMs = track.durationMs)?.videoId
                    }.getOrNull()?.takeIf(String::isNotBlank) ?: continue
                    // Warm the YouTube fallback stream in cache ONLY — NEVER stamp an unverified
                    // lookahead videoId onto _state.queue or PlaylistRepository before playback/verification!
                    // Previously, stamping here poisoned PersistedPlaybackSession while Lossless played
                    // the right song yesterday, causing next-day resume to play the wrong YouTube song.
                    val stream = resolvePreloadYoutube(track.copy(videoId = matchId, internalTrackId = matchId), selectedStreamingQuality(latestPlaybackSettings))
                    if (stream != null && playRequestGeneration.get() == generation) {
                        withContext(Dispatchers.Main.immediate) {
                            if (playRequestGeneration.get() == generation) {
                                registerPreparedStream(stream)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Warms the addon's server-side search cache for the few items after
     * [nextIndex] (the next item itself gets a full preload). A tap or skip
     * to any of them then skips the cold upstream lookup. Sequential, once
     * per track, after a short delay so it never competes with the real
     * next-track resolve.
     */
    @MainThread
    private fun warmUpcomingSearches(nextIndex: Int) {
        val timeline = player.currentTimeline
        if (timeline.isEmpty || nextIndex !in 0 until timeline.windowCount) return
        val shuffle = player.shuffleModeEnabled
        val upcoming = ArrayList<PlayableTrack>(SEARCH_WARM_AHEAD)
        var idx = nextIndex
        var steps = 0
        while (upcoming.size < SEARCH_WARM_AHEAD && steps < SEARCH_WARM_AHEAD * 3) {
            steps++
            idx = timeline.getNextWindowIndex(idx, Player.REPEAT_MODE_OFF, shuffle)
            if (idx == C.INDEX_UNSET || idx == player.currentMediaItemIndex) break
            val item = player.getMediaItemAt(idx)
            if (item.localConfiguration?.uri?.scheme != "lastwave") continue
            val track = item.toPlayableTrack()
            if (track.playbackUrl != null || track.title.isBlank() || track.artist.isBlank()) continue
            upcoming += track
        }
        if (upcoming.isEmpty()) return
        val generation = playRequestGeneration.get()
        searchWarmJob?.cancel()
        searchWarmJob = applicationScope.launch(Dispatchers.IO) {
            delay(SEARCH_WARM_DELAY_MS)
            if (!canWarmPlayback(generation)) return@launch
            val misc = latestPlaybackSettings
            if (!misc.preferLosslessStreaming ||
                selectedStreamingQuality(misc) == LosslessMusicApi.QUALITY_YOUTUBE
            ) return@launch
            val quality = effectiveLosslessQuality(misc)
            for (track in upcoming) {
                if (!canWarmPlayback(generation) || losslessMusicApi.isCoolingDown) return@launch
                runCatching {
                    losslessMusicApi.warmSearch(
                        track.title, track.artist, track.album, quality,
                        expectedDurationSeconds = trustedExpectedDurationSeconds(track),
                    )
                }.onFailure { if (it is CancellationException) throw it }
            }
        }
    }

    /**
     * Warms stream lookup for likely taps on an unmetered connection. The first
     * candidate with a known video ID can also reuse its opening audio bytes.
     */
    fun warmLikelyPlays(tracks: List<PlayableTrack>) {
        searchResultWarmJob?.cancel()
        val targets = tracks
            .filter { it.mediaType == MediaType.SONG && it.title.isNotBlank() && it.playbackUrl == null }
            .distinctBy(PlayableTrack::mediaIdKey)
            .take(SEARCH_RESULT_WARM_COUNT)
        if (targets.isEmpty()) return
        val generation = playRequestGeneration.get()
        searchResultWarmJob = applicationScope.launch(Dispatchers.IO) {
            // Results land every debounce while typing; only warm a set the user is looking at.
            delay(SEARCH_RESULT_WARM_DWELL_MS)
            val misc = latestPlaybackSettings
            val quality = selectedStreamingQuality(misc)
            val firstTargetKey = targets.firstOrNull()?.mediaIdKey()
            val warmSem = kotlinx.coroutines.sync.Semaphore(3)
            coroutineScope {
                for (track in targets) {
                    launch {
                        warmSem.withPermit {
                            if (!canWarmPlayback(generation)) return@withPermit
                            coroutineScope {
                                if (misc.preferLosslessStreaming && quality != LosslessMusicApi.QUALITY_YOUTUBE &&
                                    track.artist.isNotBlank() && !losslessMusicApi.isCoolingDown
                                ) launch {
                                    runCatching {
                                        losslessMusicApi.warmSearch(
                                            track.title, track.artist, track.album, effectiveLosslessQuality(misc, quality),
                                            expectedDurationSeconds = trustedExpectedDurationSeconds(track),
                                        )
                                    }.onFailure { if (it is CancellationException) throw it }
                                }
                                val identity = track.playbackIdentity()
                                if (identity == null || streamResolver.playback.requested != identity) launch youtubeWarm@{
                                    val stream = resolvePreloadYoutube(track, quality) ?: return@youtubeWarm
                                    withContext(Dispatchers.Main.immediate) {
                                        if (playRequestGeneration.get() == generation) {
                                            registerPreparedStream(stream)
                                        }
                                    }
                                    if (track.mediaIdKey() == firstTargetKey) {
                                        warmStreamPrefix(stream, generation)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private var deferredPreload: Pair<Int, PlayableTrack?>? = null

    /** Playback was asked for but no audio is advancing yet (initial start or rebuffer). */
    @MainThread
    private fun isCurrentTrackStarting(): Boolean {
        if (isCasting) return false
        val live = player
        return live.playWhenReady && !live.isPlaying &&
            live.playbackState != Player.STATE_ENDED && live.mediaItemCount > 0
    }

    @MainThread
    private fun releaseDeferredPreload() {
        val (nextIndex, requested) = deferredPreload ?: return
        if (isCurrentTrackStarting()) return
        deferredPreload = null
        // The queue may have changed while parked: only preload what is still there.
        if (nextIndex !in 0 until player.mediaItemCount || nextIndex == player.currentMediaItemIndex) return
        val live = player.getMediaItemAt(nextIndex).toPlayableTrack()
        if (requested != null && live.mediaIdKey() != requested.mediaIdKey()) return
        preloadNextTrack(nextIndex, live)
    }

    fun cancelSearchResultWarm() {
        searchResultWarmJob?.cancel()
    }

    internal fun preloadNextTrack(nextIndex: Int, nextTrack: PlayableTrack?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onMain { preloadNextTrack(nextIndex, nextTrack) }
            return
        }
        // While the current track is still starting, its first CDN segments
        // and the next track's resolve/download would split the bandwidth
        // and delay first audio. Park the newest request until it plays.
        if (isCurrentTrackStarting()) {
            deferredPreload = nextIndex to nextTrack
            return
        }
        deferredPreload = null
        if (nextTrack == null || nextTrack.playbackUrl != null || nextTrack.title.isBlank()) return
        val identity = nextTrack.playbackIdentity()
        if (identity != null && streamResolver.playback.requested == identity) return
        warmArtwork(nextTrack)
        val generation = playRequestGeneration.get()
        preloadJob?.cancel()
        preloadJob = applicationScope.launch(Dispatchers.IO) {
            val misc = latestPlaybackSettings
            val quality = selectedStreamingQuality(misc)
            // A downloaded copy always beats a network preload. Without this,
            // a downloaded track that is next in the queue was resolved over
            // YouTube/lossless and played from the network instead of disk, so
            // it started slowly despite being downloaded.
            val localDownload = runCatching {
                resolveLocalDownloadedAudioStream(nextTrack, deepScan = false)
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            if (localDownload != null) {
                withContext(Dispatchers.Main.immediate) {
                    if (playRequestGeneration.get() != generation) return@withContext
                    publishNextPreparedStream(nextIndex, nextTrack.mediaIdKey(), localDownload)
                }
                return@launch
            }
            val wantProvider = misc.preferLosslessStreaming &&
                quality != LosslessMusicApi.QUALITY_YOUTUBE &&
                quality != LosslessMusicApi.QUALITY_DATA_SAVER &&
                !networkMonitor.isLowDataNetwork() &&
                !losslessMusicApi.isCoolingDown
            val preloadScope = this
            // These are read and written only on Main. A higher-quality, ready
            // result can replace the fallback while the item is still upcoming.
            var expectedMediaId = nextTrack.mediaIdKey()
            var prefixJob: Job? = null

            suspend fun publish(stream: ResolvedStream) = withContext(Dispatchers.Main.immediate) {
                if (playRequestGeneration.get() != generation) return@withContext
                val publishedId = publishNextPreparedStream(nextIndex, expectedMediaId, stream)
                    ?: return@withContext
                if (prefixJob == null) warmUpcomingSearches(nextIndex)
                expectedMediaId = publishedId
                prefixJob?.cancel()
                val publishedUri = player.getMediaItemAt(nextIndex).localConfiguration?.uri
                prefixJob = preloadScope.launch {
                    delay(NEXT_TRACK_PREFETCH_DELAY_MS)
                    if (stream.mimeType == MimeTypes.APPLICATION_MPD) {
                        publishedUri?.let { warmDashPrefix(it, generation) }
                    } else {
                        warmStreamPrefix(stream, generation)
                    }
                }
            }

            val direct = misc.hiResStart == HiResStart.DIRECT
            val providerJob = if (wantProvider) launch {
                val candidate = withTimeoutOrNull(LOSSLESS_BACKGROUND_BUDGET_MS) {
                    runCatching {
                        resolveLosslessTrackAudioStream(
                            track = nextTrack,
                            misc = misc,
                            excludedLosslessUrls = emptySet(),
                            expectedDurationSeconds = trustedExpectedDurationSeconds(nextTrack),
                            requestedQuality = quality,
                        )
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                }
                val probeTimeoutMs = if (direct) STARTUP_PROVIDER_RESOLVE_MS else STARTUP_PROVIDER_PROBE_MS
                // A DASH manifest cannot be byte-probed; accept it during background
                // preload regardless of HiResStart so the next song starts at best
                // quality immediately instead of starting on Opus and switching mid-song.
                val manifest = candidate != null &&
                    (candidate.segmentedDrm != null || !candidate.mimeType.startsWith("audio/"))
                if (candidate != null && (manifest || isProviderReadyForStartup(candidate, probeTimeoutMs))) {
                    publish(candidate)
                }
            } else null
            launch {
                val youtube = resolvePreloadYoutube(nextTrack, quality)
                // "Best quality first": Opus published early was buffered and
                // played when the song changed before the provider answered.
                if (direct) providerJob?.join()
                youtube?.let { publish(it) }
            }
        }
    }

    private suspend fun resolvePreloadYoutube(track: PlayableTrack, quality: Int): ResolvedStream? =
        runCatching {
            resolveYoutubeTrackAudioStream(
                track, track.videoId, claimPlayback = false, requestedQuality = quality,
            )
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()

    @MainThread
    private fun publishNextPreparedStream(
        index: Int,
        expectedMediaId: String,
        stream: ResolvedStream,
    ): String? {
        val live = player
        if (index !in 0 until live.mediaItemCount || index == live.currentMediaItemIndex) return null
        val item = live.getMediaItemAt(index)
        if (item.mediaId != expectedMediaId || stream.isExpired()) return null
        val config = item.localConfiguration ?: return null
        if (config.uri.scheme != "lastwave" && config.customCacheKey == null) return null
        val misc = latestPlaybackSettings
        val quality = selectedStreamingQuality(misc)
        if (!isStreamAllowedForQuality(stream, quality, misc)) return null
        val previous = config.customCacheKey?.let(preparedStreams::get)
        if (previous != null && !previous.isExpired() && isStreamAllowedForQuality(previous, quality, misc)) {
            if (StreamingQualityPolicy.rank(streamQualityTier(previous)) >= StreamingQualityPolicy.rank(streamQualityTier(stream))) return null
            // An armed deck may already be buffered for this transition.
            if (crossfadeStandbyArmed && standbyIndex == index) return null
        }

        val track = item.toPlayableTrack()
        val resolvedId = stream.youtubeCandidate?.videoId
        val identified = if (resolvedId != null &&
            (track.videoId.isNullOrBlank() || track.videoId == stream.rematchedFromVideoId)
        ) {
            track.copy(videoId = resolvedId, internalTrackId = resolvedId)
        } else {
            track
        }
        learnQueueVideoId(index, track, resolvedId, stream.rematchedFromVideoId)
        // Record metadata for the upcoming item without changing the active
        // item's duration or the shared HTTP defaults.
        preparedStreams[stream.cacheKey] = stream
        stream.youtubeCandidate?.let { yt ->
            if (youtubeCandidateByUrl.size > MAX_REFRESHED_URL_ENTRIES * 2) youtubeCandidateByUrl.clear()
            youtubeCandidateByUrl[stream.url] = yt
        }
        rememberKnownDuration(stream.cacheKey, stream.durationMs)
        rememberTrackDuration(identified, stream.durationMs)
        stagePendingQuality(identified.mediaIdKey(), stream)
        identified.videoId?.let { stagePendingQuality(it, stream) }
        replaceMediaItemPreservingShuffle(index, identified.toMediaItem(stream))
        if (preparedStreams.size > MAX_PREPARED_STREAMS) prunePreparedStreams()
        logStreamEvent("next-prepared", stream, retry = 0)
        return identified.mediaIdKey()
    }

    private fun canWarmPlayback(generation: Long): Boolean =
        playRequestGeneration.get() == generation && !_state.value.isBuffering && networkMonitor.isUnmetered()

    private val prefixDataSourceFactory: CacheDataSource.Factory by lazy {
        val upstream = OkHttpDataSource.Factory(
            mediaHttpClient.newBuilder().callTimeout(2, java.util.concurrent.TimeUnit.SECONDS).build(),
        ).setContentTypePredicate(HttpDataSource.REJECT_PAYWALL_TYPES)
            .setUserAgent(null)
            .setDefaultRequestProperties(NEUTRAL_MEDIA_HEADERS)
        // Prefix reads share the byte cache and transport, but have their
        // own HTTP defaults so headers from the playing stream stay scoped.
        CacheDataSource.Factory()
            .setCache(mediaCache)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    private suspend fun warmStreamPrefix(stream: ResolvedStream, generation: Long) {
        if (!canWarmPlayback(generation) || stream.isExpired() || stream.segmentedDrm != null ||
            stream.mimeType == MimeTypes.APPLICATION_MPD || stream.mimeType.contains("mpegurl", ignoreCase = true)
        ) return
        val misc = latestPlaybackSettings
        if (!isStreamAllowedForQuality(stream, selectedStreamingQuality(misc), misc)) return
        if (mediaCache.isCached(stream.cacheKey, 0L, NEXT_TRACK_PREFETCH_BYTES)) return
        val uri = Uri.parse(stream.url)
        if (uri.scheme != "http" && uri.scheme != "https") return
        val headers = mediaRequestHeaders(stream)
        val request = DataSpec.Builder()
            .setUri(uri)
            .setPosition(0L)
            .setLength(NEXT_TRACK_PREFETCH_BYTES)
            .setKey(stream.cacheKey)
            .build()
            .withRequestHeaders(headers)
        val source = prefixDataSourceFactory.createDataSource()
        try {
            source.open(request)
            val buffer = ByteArray(16 * 1024)
            var remaining = NEXT_TRACK_PREFETCH_BYTES.toInt()
            while (remaining > 0 && canWarmPlayback(generation)) {
                currentCoroutineContext().ensureActive()
                val count = source.read(buffer, 0, minOf(remaining, buffer.size))
                if (count <= 0) break
                remaining -= count
            }
        } catch (_: java.io.IOException) {
            // A speculative prefix may fail while the stream remains usable.
        } finally {
            runCatching { source.close() }
        }
    }

    /** Caches the opening DASH segments under the keys the player's chunk source reads. */
    private suspend fun warmDashPrefix(manifestUri: Uri, generation: Long) {
        if (!canWarmPlayback(generation)) return
        try {
            val manifest = androidx.media3.exoplayer.upstream.ParsingLoadable.load(
                cacheDataSourceFactory.createDataSource(),
                com.lastwave.app.data.plugin.AlacDashManifestParser(),
                manifestUri,
                C.DATA_TYPE_MANIFEST,
            )
            // shortcut: first representation only, fine while manifests carry one; pick by track selection if that changes.
            val representation = manifest.getPeriod(0).adaptationSets.firstOrNull()?.representations?.firstOrNull() ?: return
            val index = representation.index ?: return
            val baseUrl = representation.baseUrls.firstOrNull()?.url ?: return
            val available = index.getSegmentCount(manifest.getPeriodDurationUs(0)).takeIf { it > 0 } ?: NEXT_TRACK_PREFETCH_SEGMENTS
            val first = index.firstSegmentNum
            val segments = listOfNotNull(representation.initializationUri) +
                (first until first + minOf(available, NEXT_TRACK_PREFETCH_SEGMENTS)).map(index::getSegmentUrl)
            for (segment in segments) {
                if (!canWarmPlayback(generation)) return
                cacheSingleChunk(androidx.media3.exoplayer.dash.DashUtil.buildDataSpec(representation, baseUrl, segment, 0))
            }
            android.util.Log.i("MusicPlayer", "[PRELOAD] warmed ${segments.size} DASH segments")
        } catch (_: java.io.IOException) {
            // A speculative prefix may fail while the stream remains usable.
        }
    }

    /**
     * Progressively caches the current stream ahead of playback under one
     * stable [ResolvedStream.cacheKey].
     *
     * Startup stays streaming-immediate: playback is prepared/started first
     * and this job begins only after [CURRENT_TRACK_CACHE_START_DELAY_MS],
     * then fills bounded [CURRENT_TRACK_CACHE_CHUNK_BYTES] windows with
     * [CURRENT_TRACK_CACHE_CHUNK_DELAY_MS] yields so it never competes as a
     * full-track predownload. Playback reads go through the same
     * CacheDataSource key (see [createPlayer]'s ResolvingDataSource), so
     * backward seeks hit ranges ExoPlayer already buffered and forward seeks
     * increasingly hit progressively cached ranges locally. YouTube fallback
     * resolution/playback is untouched; this job only adds cache.
     */
    internal fun cacheCurrentTrackStream(stream: ResolvedStream?) {
        currentTrackCacheJob?.cancel()
        if (stream == null) return
        val uri = Uri.parse(stream.url)
        if (uri.scheme !in setOf("http", "https")) return
        val cacheKey = stream.cacheKey
        val requestHeaders = mediaRequestHeaders(stream)
        currentTrackCacheJob = applicationScope.launch(Dispatchers.IO) {
            // Let ExoPlayer open the stream and buffer the opening window
            // first; background caching must never delay audibility.
            delay(CURRENT_TRACK_CACHE_START_DELAY_MS)
            if (!_state.value.isPlaying) return@launch
            currentCoroutineContext().ensureActive()
            var offset = 0L
            while (isActive) {
                currentCoroutineContext().ensureActive()
                // Read-ahead beyond the player's own buffer is a byte
                // prefetch: only on unmetered routes, and paused on a handoff.
                if (_state.value.isBuffering || !_state.value.isPlaying || !networkMonitor.isUnmetered()) {
                    delay(CURRENT_TRACK_CACHE_STANDBY_YIELD_MS)
                    continue
                }
                // An armed crossfade standby needs the pipe to reach STATE_READY.
                // Yield while it holds the upcoming queue rather than
                // cancelling, so no progress is lost and caching resumes after
                // the hand-off. Only files big enough to still be downloading
                // at the fade ever hit this, which is why Opus never showed the
                // starvation that made lossless fades fail.
                if (crossfadeStandbyPreparing) {
                    delay(CURRENT_TRACK_CACHE_STANDBY_YIELD_MS)
                    continue
                }
                // Skip windows ExoPlayer already cached while playing so we
                // extend ahead of playback instead of re-downloading it.
                var skippedWindows = 0
                while (isActive && skippedWindows < CURRENT_TRACK_CACHE_MAX_SKIP_WINDOWS &&
                    runCatching { mediaCache.isCached(cacheKey, offset, CURRENT_TRACK_CACHE_CHUNK_BYTES) }.getOrDefault(false)
                ) {
                    offset += CURRENT_TRACK_CACHE_CHUNK_BYTES
                    skippedWindows++
                    if (offset >= CURRENT_TRACK_CACHE_MAX_BYTES) return@launch
                }
                if (offset >= CURRENT_TRACK_CACHE_MAX_BYTES) return@launch
                currentCoroutineContext().ensureActive()
                val dataSpec = DataSpec.Builder()
                    .setUri(uri)
                    .setPosition(offset)
                    .setLength(CURRENT_TRACK_CACHE_CHUNK_BYTES)
                    .setKey(cacheKey)
                    .build()
                    .withRequestHeaders(requestHeaders)
                try {
                    cacheSingleChunk(dataSpec)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    // Upstream range failure (e.g. rotated signed URL) must
                    // never break playback; ExoPlayer keeps streaming and the
                    // next resolve restarts this job with the same stable key.
                    break
                }
                offset += CURRENT_TRACK_CACHE_CHUNK_BYTES
                if (offset >= CURRENT_TRACK_CACHE_MAX_BYTES) break
                delay(CURRENT_TRACK_CACHE_CHUNK_DELAY_MS)
            }
        }
    }

    /** Caches one bounded [dataSpec] window; cancellable via the parent job. */
    private suspend fun cacheSingleChunk(dataSpec: DataSpec) {
        val cacheWriter = CacheWriter(
            cacheDataSourceFactory.createDataSource(),
            dataSpec,
            null,
            null,
        )
        val cancellationHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) cacheWriter.cancel()
        }
        try {
            cacheWriter.cache()
        } finally {
            cancellationHandle?.dispose()
        }
    }

    /** Keeps a Discover-started queue supplied before its loaded tail is reached. */
    private fun extendDiscoverQueueIfNeeded(currentIndex: Int) {
        if (!discoverQueueActive || discoverQueueLoadJob?.isActive == true) return
        val expectedGeneration = playRequestGeneration.get()
        discoverQueueLoadJob = applicationScope.launch {
            try {
                val shouldLoad = withContext(Dispatchers.Main.immediate) {
                    expectedGeneration == playRequestGeneration.get() &&
                        discoverQueueActive &&
                        currentIndex >= 0 &&
                        player.mediaItemCount - currentIndex - 1 <= DISCOVER_QUEUE_REFILL_THRESHOLD
                }
                if (!shouldLoad) return@launch

                val batch = runCatching {
                    discoverRepository.nextBatch(DISCOVER_QUEUE_BATCH_SIZE)
                }.onFailure { error ->
                    android.util.Log.d("MusicPlayer", "Discover queue refill failed", error)
                }.getOrDefault(emptyList())
                appendMissingDiscoverTracks(
                    tracks = batch.map(GeneratedTrack::toPlayableTrack),
                    expectedGeneration = expectedGeneration,
                )
            } finally {
                discoverQueueLoadJob = null
            }
        }
    }

    private fun appendMissingDiscoverTracks(
        tracks: List<PlayableTrack>,
        expectedGeneration: Long? = null,
    ) {
        if (tracks.isEmpty()) return
        onMain {
            if (expectedGeneration != null && expectedGeneration != playRequestGeneration.get()) return@onMain
            if (!discoverQueueActive || !playerDelegate.isInitialized()) return@onMain
            val known = (0 until player.mediaItemCount).map {
                player.getMediaItemAt(it).toPlayableTrack().queueKey()
            }.toSet()
            val fresh = tracks.filterNot { it.queueKey() in known }
            if (fresh.isNotEmpty()) {
                val previousCount = player.mediaItemCount
                appendToQueueEnd(fresh.map(PlayableTrack::toMediaItem))
                refresh(player)
                val shouldAdvance = shouldAutoResumeAppendedQueue(
                    playbackState = player.playbackState,
                    resumePlaybackImmediately = false,
                    playRequestActive = playRequest?.isActive == true,
                    currentUriScheme = player.currentMediaItem?.localConfiguration?.uri?.scheme,
                    currentPositionMs = runCatching { player.currentPosition }.getOrDefault(0L),
                    currentDurationMs = player.duration,
                    playWhenReady = player.playWhenReady,
                )
                if (shouldAdvance) {
                    val nextToPlay = previousCount.coerceIn(0, player.mediaItemCount - 1)
                    resolveAndPlayQueueItem(nextToPlay)
                }
            }
        }
    }

    private fun disableDiscoverQueue() {
        discoverQueueActive = false
        discoverQueueLoadJob?.cancel()
        discoverQueueLoadJob = null
    }

    private fun disableRadioQueue() {
        radioQueueActive = false
        radioQueueLoadJob?.cancel()
        radioQueueLoadJob = null
        radioUsedSeeds.clear()
        currentRadioContinuationToken = null
        currentRadioAutomixPlaylistId = null
    }

    private suspend fun <T> retryRadioRequest(
        times: Int = 3,
        initialDelayMs: Long = 500L,
        block: suspend () -> T?,
    ): T? {
        var delayMs = initialDelayMs
        repeat(times) { attempt ->
            try {
                val result = block()
                if (result != null) return result
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                android.util.Log.d("MusicPlayer", "Radio request attempt ${attempt + 1} failed", e)
            }
            if (attempt < times - 1) {
                delay(delayMs)
                delayMs *= 2
            }
        }
        return null
    }

    private suspend fun reseedWithLastQueueSong(
        currentQueue: List<PlayableTrack>,
        knownVideoIds: Set<String>,
        knownKeys: Set<String>,
        knownSongKeys: Set<String>,
        recentHistoryKeys: Set<String>,
    ): List<PlayableTrack> {
        val candidateTrack = currentQueue.asReversed().firstOrNull {
            !it.videoId.isNullOrBlank() && it.videoId !in radioUsedSeeds
        } ?: run {
            // Recycle seeds so endless radio playback never terminates
            radioUsedSeeds.clear()
            currentQueue.lastOrNull { !it.videoId.isNullOrBlank() }
        }
        val seedVideoId = candidateTrack?.videoId
        if (seedVideoId == null) {
            android.util.Log.d("MusicPlayer", "No fresh seed track available for radio re-seeding; stopping extending quietly")
            return emptyList()
        }
        radioUsedSeeds.add(seedVideoId)
        if (recommendationRepository.isSpotifyActive()) {
            android.util.Log.i("MusicPlayer", "Re-seeding Spotify recommendations from queue track: $seedVideoId")
            val seeded = recommendationRepository.relatedFor(
                seedVideoId = seedVideoId,
                title = candidateTrack.title,
                artist = candidateTrack.artist,
                limit = 30,
                durationSeconds = candidateTrack.durationMs?.let { (it / 1000L).toInt() },
            )
            return PureRadioQueue.filterStrictYtmRadioBatch(
                excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                incomingTracks = seeded.map { it.toPlayableTrack() },
                existingVideoIds = knownVideoIds,
                existingKeys = knownKeys,
                existingSongKeys = knownSongKeys,
                recentVideoIds = recentHistoryKeys,
                recentKeys = recentHistoryKeys,
                seedVideoId = seedVideoId,
                seedSongKey = PureRadioQueue.normalizedSongKey(candidateTrack.title, candidateTrack.artist),
            )
        }
        android.util.Log.i("MusicPlayer", "Re-seeding YTM radio with RDAMVM of queue track: $seedVideoId")
        val reseedResult = retryRadioRequest { innerTube.fetchRadio(seedVideoId) }
        return if (reseedResult != null && reseedResult.tracks.isNotEmpty()) {
            currentRadioContinuationToken = reseedResult.continuationToken
            currentRadioAutomixPlaylistId = reseedResult.automixPlaylistId
            val filtered = PureRadioQueue.filterStrictYtmRadioBatch(
                excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                incomingTracks = reseedResult.tracks.map { it.toPlayableTrack() },
                existingVideoIds = knownVideoIds,
                existingKeys = knownKeys,
                existingSongKeys = knownSongKeys,
                recentVideoIds = recentHistoryKeys,
                recentKeys = recentHistoryKeys,
                seedVideoId = seedVideoId,
                seedSongKey = PureRadioQueue.normalizedSongKey(candidateTrack.title, candidateTrack.artist),
            )
            if (filtered.isEmpty()) {
                PureRadioQueue.filterStrictYtmRadioBatch(
                    excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                    incomingTracks = reseedResult.tracks.map { it.toPlayableTrack() },
                    existingVideoIds = knownVideoIds,
                    existingKeys = knownKeys,
                    existingSongKeys = knownSongKeys,
                    recentVideoIds = emptySet(),
                    recentKeys = emptySet(),
                    seedVideoId = seedVideoId,
                    seedSongKey = PureRadioQueue.normalizedSongKey(candidateTrack.title, candidateTrack.artist),
                )
            } else {
                filtered
            }
        } else {
            android.util.Log.d("MusicPlayer", "Re-seeding with RDAMVM returned no tracks; stopping extending quietly")
            emptyList()
        }
    }

    private fun startRadioQueue(seed: PlayableTrack, resumePlaybackImmediately: Boolean = false) {
        // Podcast episodes are not radio seeds: a podcast queue never grows
        // with related songs, it is a finite list the user picked.
        if (seed.mediaType != MediaType.SONG) return
        radioQueueLoadJob?.cancel()
        radioUsedSeeds.clear()
        currentRadioContinuationToken = null
        currentRadioAutomixPlaylistId = null
        seed.videoId?.takeIf(String::isNotBlank)?.let { radioUsedSeeds.add(it) }

        val expectedGeneration = playRequestGeneration.get()

        radioQueueLoadJob = applicationScope.launch(Dispatchers.IO) {
            radioQueueMutex.withLock {
                try {
                    if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@withLock

                    val seedVideoId = seed.videoId?.takeIf(String::isNotBlank)
                        ?: innerTube.findBestMatchOrNull(seed.title, seed.artist, prefetchStreams = false)?.videoId

                    if (seedVideoId != null) {
                        radioUsedSeeds.add(seedVideoId)
                    }

                    if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@withLock

                    val existingTracks = withContext(Dispatchers.Main.immediate) {
                        if (!playerDelegate.isInitialized()) emptyList()
                        else (0 until player.mediaItemCount).map { player.getMediaItemAt(it).toPlayableTrack() }
                    }
                    val existingVideoIds = existingTracks.mapNotNullTo(mutableSetOf()) { it.videoId }
                    val existingKeys = existingTracks.mapTo(mutableSetOf()) { it.queueKey() }
                    val existingSongKeys = existingTracks.mapTo(mutableSetOf()) { PureRadioQueue.normalizedSongKey(it.title, it.artist) }
                    val recentHistoryKeys = playJournal.keys().takeLast(50).toSet()

                    val toAdd: List<PlayableTrack> = if (seedVideoId != null && recommendationRepository.isSpotifyActive()) {
                        val seeded = recommendationRepository.relatedFor(
                            seedVideoId = seedVideoId,
                            title = seed.title,
                            artist = seed.artist,
                            limit = 30,
                            durationSeconds = seed.durationMs?.let { (it / 1000L).toInt() },
                        )
                        if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@withLock
                        PureRadioQueue.filterStrictYtmRadioBatch(
                            excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                            incomingTracks = seeded.map { it.toPlayableTrack() },
                            existingVideoIds = existingVideoIds,
                            existingKeys = existingKeys,
                            existingSongKeys = existingSongKeys,
                            recentVideoIds = recentHistoryKeys,
                            recentKeys = recentHistoryKeys,
                            seedVideoId = seedVideoId,
                            seedSongKey = PureRadioQueue.normalizedSongKey(seed.title, seed.artist),
                        )
                    } else if (seedVideoId != null) {
                        val radioResult = retryRadioRequest { innerTube.fetchRadio(seedVideoId) }
                        if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@withLock

                        if (radioResult != null && radioResult.tracks.isNotEmpty()) {
                            currentRadioContinuationToken = radioResult.continuationToken
                            currentRadioAutomixPlaylistId = radioResult.automixPlaylistId
                            PureRadioQueue.filterStrictYtmRadioBatch(
                                excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                                incomingTracks = radioResult.tracks.map { it.toPlayableTrack() },
                                existingVideoIds = existingVideoIds,
                                existingKeys = existingKeys,
                                existingSongKeys = existingSongKeys,
                                recentVideoIds = recentHistoryKeys,
                                recentKeys = recentHistoryKeys,
                                seedVideoId = seedVideoId,
                                seedSongKey = PureRadioQueue.normalizedSongKey(seed.title, seed.artist),
                            )
                        } else if (radioResult != null && !radioResult.automixPlaylistId.isNullOrBlank()) {
                            val automixId = radioResult.automixPlaylistId.orEmpty()
                            val automixResult = retryRadioRequest { innerTube.fetchRadioByPlaylistId(automixId) }
                            if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@withLock

                            if (automixResult != null && automixResult.tracks.isNotEmpty()) {
                                currentRadioContinuationToken = automixResult.continuationToken
                                currentRadioAutomixPlaylistId = automixResult.automixPlaylistId
                                PureRadioQueue.filterStrictYtmRadioBatch(
                                    excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                                    incomingTracks = automixResult.tracks.map { it.toPlayableTrack() },
                                    existingVideoIds = existingVideoIds,
                                    existingKeys = existingKeys,
                                    existingSongKeys = existingSongKeys,
                                    recentVideoIds = recentHistoryKeys,
                                    recentKeys = recentHistoryKeys,
                                    seedVideoId = seedVideoId,
                                    seedSongKey = PureRadioQueue.normalizedSongKey(seed.title, seed.artist),
                                )
                            } else {
                                emptyList()
                            }
                        } else {
                            emptyList()
                        }
                    } else if (seed.artist.isNotBlank()) {
                        val artistTracks = retryRadioRequest { innerTube.searchSongs(seed.artist, limit = 25) }
                        if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@withLock
                        PureRadioQueue.filterStrictYtmRadioBatch(
                            excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                            incomingTracks = (artistTracks ?: emptyList()).map { it.toPlayableTrack() },
                            existingVideoIds = existingVideoIds,
                            existingKeys = existingKeys,
                            existingSongKeys = existingSongKeys,
                            recentVideoIds = recentHistoryKeys,
                            recentKeys = recentHistoryKeys,
                            seedVideoId = "",
                            seedSongKey = PureRadioQueue.normalizedSongKey(seed.title, seed.artist),
                        )
                    } else {
                        emptyList()
                    }

                    if (toAdd.isEmpty() || !radioQueueActive || expectedGeneration != playRequestGeneration.get()) return@withLock

                    withContext(Dispatchers.Main.immediate) {
                        if (!radioQueueActive || !playerDelegate.isInitialized() || expectedGeneration != playRequestGeneration.get()) return@withContext
                        val current = player.currentMediaItem?.toPlayableTrack()
                        val stillCurrentSeed = resumePlaybackImmediately ||
                            (seed.videoId != null && current?.videoId == seed.videoId) ||
                            (current?.title.equals(seed.title, ignoreCase = true) && current?.artist.equals(seed.artist, ignoreCase = true))
                        if (!stillCurrentSeed) return@withContext

                        // Radio only ever appends. Songs the user queued (a
                        // playlist, an album) are never removed to make room:
                        // dropping everything after the current index is what
                        // cut an 80-song playlist down mid-playback.
                        val currentKeys = (0 until player.mediaItemCount).mapTo(mutableSetOf()) {
                            player.getMediaItemAt(it).toPlayableTrack().queueKey()
                        }
                        val validToAdd = toAdd.filter { it.queueKey() !in currentKeys }
                        if (validToAdd.isNotEmpty()) {
                            val previousCount = player.mediaItemCount
                            appendToQueueEnd(validToAdd.map(PlayableTrack::toMediaItem))
                            refresh(player)
                            _state.update { it.copy(isEndlessQueue = true) }
                            enrichUpcomingQueue(player.currentMediaItemIndex)

                            val shouldAutoResume = shouldAutoResumeAppendedQueue(
                                playbackState = player.playbackState,
                                resumePlaybackImmediately = resumePlaybackImmediately,
                                playRequestActive = playRequest?.isActive == true,
                                currentUriScheme = player.currentMediaItem?.localConfiguration?.uri?.scheme,
                                currentPositionMs = runCatching { player.currentPosition }.getOrDefault(0L),
                                currentDurationMs = player.duration,
                                playWhenReady = player.playWhenReady,
                            )
                            if (shouldAutoResume) {
                                val nextToPlay = previousCount.coerceIn(0, player.mediaItemCount - 1)
                                android.util.Log.i("MusicPlayer", "Queue expired/started: auto-resuming endless playback at index $nextToPlay")
                                resolveAndPlayQueueItem(nextToPlay)
                            } else {
                                preloadNextQueueItem(player.currentMediaItemIndex)
                            }
                        }
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (e: Exception) {
                    android.util.Log.d("MusicPlayer", "Failed to start radio queue", e)
                }
            }
        }
    }

    private fun extendRadioQueueIfNeeded(currentIndex: Int, forceIfAtEnd: Boolean = false) {
        if (!radioQueueActive || !autoplaySimilarEnabled || radioQueueLoadJob?.isActive == true) return
        val currentCount = player.mediaItemCount
        val remaining = currentCount - currentIndex - 1
        if (!forceIfAtEnd && (currentIndex < 0 || remaining > RADIO_QUEUE_REFILL_THRESHOLD)) return

        if (!radioQueueMutex.tryLock()) {
            android.util.Log.d("MusicPlayer", "Radio queue extension already in progress; skipping concurrent trigger")
            return
        }

        val expectedGeneration = playRequestGeneration.get()

        radioQueueLoadJob = applicationScope.launch(Dispatchers.IO) {
            try {
                if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@launch

                val currentQueue = withContext(Dispatchers.Main.immediate) {
                    if (!playerDelegate.isInitialized()) emptyList()
                    else (0 until player.mediaItemCount).map { player.getMediaItemAt(it).toPlayableTrack() }
                }
                if (currentQueue.isEmpty() || !radioQueueActive || expectedGeneration != playRequestGeneration.get()) return@launch

                val knownVideoIds = currentQueue.mapNotNullTo(mutableSetOf()) { it.videoId }
                val knownKeys = currentQueue.mapTo(mutableSetOf()) { it.queueKey() }
                val knownSongKeys = currentQueue.mapTo(mutableSetOf()) { PureRadioQueue.normalizedSongKey(it.title, it.artist) }
                val recentHistoryKeys = playJournal.keys().takeLast(50).toSet()

                val continuationToken = currentRadioContinuationToken
                val automixId = currentRadioAutomixPlaylistId

                val toAdd: List<PlayableTrack> = if (!continuationToken.isNullOrBlank()) {
                    val result = retryRadioRequest { innerTube.fetchRadioContinuation(continuationToken) }
                    if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@launch

                    val filtered = if (result != null && result.tracks.isNotEmpty()) {
                        currentRadioContinuationToken = result.continuationToken
                        if (result.automixPlaylistId != null) {
                            currentRadioAutomixPlaylistId = result.automixPlaylistId
                        }
                        PureRadioQueue.filterStrictYtmRadioBatch(
                            excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                            incomingTracks = result.tracks.map { it.toPlayableTrack() },
                            existingVideoIds = knownVideoIds,
                            existingKeys = knownKeys,
                            existingSongKeys = knownSongKeys,
                            recentVideoIds = recentHistoryKeys,
                            recentKeys = recentHistoryKeys,
                        )
                    } else emptyList()

                    if (filtered.isNotEmpty()) {
                        filtered
                    } else if (!automixId.isNullOrBlank()) {
                        currentRadioContinuationToken = null
                        currentRadioAutomixPlaylistId = null
                        val automixResult = retryRadioRequest { innerTube.fetchRadioByPlaylistId(automixId) }
                        if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@launch

                        val automixFiltered = if (automixResult != null && automixResult.tracks.isNotEmpty()) {
                            currentRadioContinuationToken = automixResult.continuationToken
                            currentRadioAutomixPlaylistId = automixResult.automixPlaylistId
                            PureRadioQueue.filterStrictYtmRadioBatch(
                                excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                                incomingTracks = automixResult.tracks.map { it.toPlayableTrack() },
                                existingVideoIds = knownVideoIds,
                                existingKeys = knownKeys,
                                existingSongKeys = knownSongKeys,
                                recentVideoIds = recentHistoryKeys,
                                recentKeys = recentHistoryKeys,
                            )
                        } else emptyList()

                        if (automixFiltered.isNotEmpty()) {
                            automixFiltered
                        } else {
                            reseedWithLastQueueSong(currentQueue, knownVideoIds, knownKeys, knownSongKeys, recentHistoryKeys)
                        }
                    } else {
                        currentRadioContinuationToken = null
                        reseedWithLastQueueSong(currentQueue, knownVideoIds, knownKeys, knownSongKeys, recentHistoryKeys)
                    }
                } else if (!automixId.isNullOrBlank()) {
                    currentRadioAutomixPlaylistId = null
                    val automixResult = retryRadioRequest { innerTube.fetchRadioByPlaylistId(automixId) }
                    if (expectedGeneration != playRequestGeneration.get() || !radioQueueActive) return@launch

                    val automixFiltered = if (automixResult != null && automixResult.tracks.isNotEmpty()) {
                        currentRadioContinuationToken = automixResult.continuationToken
                        currentRadioAutomixPlaylistId = automixResult.automixPlaylistId
                        PureRadioQueue.filterStrictYtmRadioBatch(
                            excludedSongKeys = discoverRepository.recommendationExclusionKeys(),
                            incomingTracks = automixResult.tracks.map { it.toPlayableTrack() },
                            existingVideoIds = knownVideoIds,
                            existingKeys = knownKeys,
                            existingSongKeys = knownSongKeys,
                            recentVideoIds = recentHistoryKeys,
                            recentKeys = recentHistoryKeys,
                        )
                    } else emptyList()

                    if (automixFiltered.isNotEmpty()) {
                        automixFiltered
                    } else {
                        reseedWithLastQueueSong(currentQueue, knownVideoIds, knownKeys, knownSongKeys, recentHistoryKeys)
                    }
                } else {
                    reseedWithLastQueueSong(currentQueue, knownVideoIds, knownKeys, knownSongKeys, recentHistoryKeys)
                }

                val finalToAdd = if (toAdd.isEmpty() && forceIfAtEnd) {
                    reseedWithLastQueueSong(currentQueue, knownVideoIds, knownKeys, knownSongKeys, emptySet())
                } else toAdd

                if (finalToAdd.isEmpty() || !radioQueueActive || expectedGeneration != playRequestGeneration.get()) return@launch

                withContext(Dispatchers.Main.immediate) {
                    if (!radioQueueActive || !playerDelegate.isInitialized() || expectedGeneration != playRequestGeneration.get()) return@withContext
                    val existingKeys = (0 until player.mediaItemCount).mapTo(mutableSetOf()) {
                        player.getMediaItemAt(it).toPlayableTrack().queueKey()
                    }
                    val validToAdd = finalToAdd.filter { it.queueKey() !in existingKeys }
                    if (validToAdd.isNotEmpty()) {
                        val previousCount = player.mediaItemCount
                        appendToQueueEnd(validToAdd.map(PlayableTrack::toMediaItem))
                        refresh(player)
                        _state.update { it.copy(isEndlessQueue = true) }
                        enrichUpcomingQueue(player.currentMediaItemIndex)

                        val shouldAutoResume = shouldAutoResumeAppendedQueue(
                            playbackState = player.playbackState,
                            resumePlaybackImmediately = false,
                            playRequestActive = playRequest?.isActive == true,
                            currentUriScheme = player.currentMediaItem?.localConfiguration?.uri?.scheme,
                            currentPositionMs = runCatching { player.currentPosition }.getOrDefault(0L),
                            currentDurationMs = player.duration,
                            playWhenReady = player.playWhenReady,
                        )
                        if (shouldAutoResume) {
                            val nextToPlay = previousCount.coerceIn(0, player.mediaItemCount - 1)
                            android.util.Log.i("MusicPlayer", "End of queue reached: auto-resuming infinite playback at index $nextToPlay")
                            resolveAndPlayQueueItem(nextToPlay)
                        } else {
                            preloadNextQueueItem(player.currentMediaItemIndex)
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                android.util.Log.d("MusicPlayer", "Failed to extend radio queue", e)
            } finally {
                radioQueueMutex.unlock()
            }
        }
    }


    /**
     * The exclusive (MMAP) output was stolen mid-song. The sink has already
     * rebuilt the normal mixer path, but ExoPlayer's audio clock can still be
     * anchored at that sink's new/zero origin. That shows up as a counter that
     * jumps back and, once the queue reaches each tail, an advance a few
     * seconds before the real end. Seeking to the last rendered media time
     * re-anchors the AudioTrack clock and keeps the remaining tail intact.
     */
    @MainThread
    internal fun reanchorAfterInternalDirectLoss(positionUs: Long) {
        if (isCasting || !playerDelegate.isInitialized()) return
        if (positionUs == androidx.media3.exoplayer.audio.AudioSink.CURRENT_POSITION_NOT_SET) return
        val targetMs = (positionUs / 1_000L).coerceAtLeast(0L)
        if (targetMs < 2_000L) return
        val index = player.currentMediaItemIndex
        if (index == C.INDEX_UNSET || index !in 0 until player.mediaItemCount) return
        if (player.getMediaItemAt(index).localConfiguration?.uri?.scheme == "lastwave") return
        val liveMs = runCatching { player.currentPosition }.getOrDefault(0L)
        if (kotlin.math.abs(liveMs - targetMs) < 1_500L) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastInternalDirectReanchorAtMs < 2_000L) return
        lastInternalDirectReanchorAtMs = now
        android.util.Log.i(
            "MusicPlayer",
            "Re-anchoring playback after exclusive output loss at ${targetMs}ms (was ${liveMs}ms)",
        )
        lastSeekTargetMs = targetMs
        lastSeekAtElapsedMs = now
        runCatching {
            player.seekTo(index, targetMs)
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            if (player.playWhenReady) player.play()
        }
        resetRenderWatchdog()
    }

    /**
     * Natural-end auto-advance safety net. Called from
     * [Player.Listener.onPlaybackStateChanged] when ExoPlayer parks in
     * STATE_ENDED, and from the progress ticker when playback stalls at the
     * track tail without advancing.
     *
     * Lossless-first is never skipped: the advance always goes through
     * [resolveAndPlayQueueItem], which tries the lossless/provider-module
     * stream first (unless that exact mediaId already proved lossless-dead
     * and sits in [losslessBypassMediaIds]) and only then falls back to
     * YouTube. No YouTube-only shortcut lives on this path.
     */
    @MainThread
    /**
     * End of queue with autoplay off: stop on the first song of the order the
     * user actually played, paused. The existing code left the player parked
     * on the last song, so reopening the app looked like a finished queue but
     * pressing Play restarted from the end (or silently reshuffled).
     */
    private fun parkQueueAtStartAfterPlaylistEnd() {
        com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
            category = com.lastwave.app.diagnostics.FlightRecorder.CAT_PLAYBACK,
            action = "auto_advance",
            expected = "queue continues",
            actual = "parked at queue start (playlist ended, autoplay off)",
            result = "queue_end",
        )
        val stateFirst = _state.value.queue.firstOrNull()
        val firstIndex = if (player.mediaItemCount > 0) 0 else if (stateFirst != null) 0 else C.INDEX_UNSET
        val firstTrack = firstIndex.takeIf { it != C.INDEX_UNSET }?.let { index ->
            if (player.mediaItemCount > 0) player.getMediaItemAt(index).toPlayableTrack() else stateFirst
        }
        runCatching { player.pause() }
        if (firstIndex != C.INDEX_UNSET && player.mediaItemCount > 0) {
            runCatching { player.seekTo(firstIndex, 0L) }
        }
        resetPlayhead(0L, firstTrack?.playheadKey() ?: _state.value.current?.playheadKey())
        _state.update {
            it.copy(
                current = firstTrack ?: it.current,
                currentIndex = firstIndex.takeIf { index -> index != C.INDEX_UNSET } ?: it.currentIndex,
                positionMs = 0L,
                isPlaying = false,
                isBuffering = false,
                playlistEnded = true,
                error = null,
            )
        }
        persistPlaybackSession(immediate = true)
    }

    private fun handleNaturalTrackEnd() {
        if (isCasting) return
        if (!playerDelegate.isInitialized()) return
        if (player.mediaItemCount == 0) return
        // An explicit user action or error-recovery path already owns the
        // next transition â€” never steal it. This keeps manual next(),
        // queue-taps and unavailable-skips authoritative.
        if (playRequest?.isActive == true) return
        if (unavailableSkipJob?.isActive == true) return
        val currentIndex = player.currentMediaItemIndex
        if (currentIndex == C.INDEX_UNSET || currentIndex !in 0 until player.mediaItemCount) return
        val currentMediaItem = player.currentMediaItem
        val currentUriScheme = currentMediaItem?.localConfiguration?.uri?.scheme
        val mediaId = currentMediaItem?.mediaId
        // If this track is actively resolving or is a lastwave placeholder, it has NOT played yet;
        // never auto-advance or skip past it.
        if (currentUriScheme == "lastwave") return
        if (mediaId != null && resolvingMediaIds.containsKey(mediaId)) return
        // Tesla/Bluetooth Play -> A2DP wake can report ENDED for a fraction of
        // a second while the sink re-opens. Never treat that as "song over":
        // hold the resumed song unless it has actually played out its remaining
        // duration (the old position-based "atRealEnd" check skipped songs that
        // were paused in their last seconds — "press play and it skips instead
        // of finishing the song").
        val graceNow = SystemClock.elapsedRealtime()
        if (mediaId != null &&
            mediaId == resumeGraceMediaId &&
            graceNow < resumeGraceUntilMs
        ) {
            val pos = runCatching { player.currentPosition }.getOrDefault(0L)
            val sinceResume = (graceNow - resumeGraceStartedAtMs).coerceAtLeast(0L)
            val remaining = resumeGraceRemainingMs
            val endedTooEarly = isTransientEndedDuringResumeGrace(
                sinceResumeMs = sinceResume,
                remainingMs = remaining,
                positionMs = pos,
            )
            if (endedTooEarly) {
                val target = resumeGracePositionMs.coerceAtLeast(pos)
                android.util.Log.i(
                    "MusicPlayer",
                    "Ignoring transient ENDED during external resume for '$mediaId' at ${pos}ms; holding ${target}ms",
                )
                com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                    action = "resume_grace_hold",
                    detail = "mediaId=$mediaId pos=${pos}ms target=${target}ms sinceResume=${sinceResume}ms remaining=${remaining}ms",
                    result = "holding_same_track",
                )
                lastSeekTargetMs = target
                lastSeekAtElapsedMs = graceNow
                runCatching {
                    player.seekTo(currentIndex, target)
                    player.prepare()
                    player.play()
                }
                resetPlayhead(target, mediaId)
                resetRenderWatchdog()
                return
            }
        }
        // Car/Bluetooth -> phone speaker is not a natural end. Android can
        // deliver STATE_ENDED while the output is disappearing; hold the song
        // until the user (or a new headphone/car route) resumes it.
        if (lastPausedAtElapsedMs > 0L &&
            SystemClock.elapsedRealtime() - lastPausedAtElapsedMs <= ROUTE_LOSS_END_HOLD_MS &&
            externalOutputJustLost()
        ) {
            android.util.Log.i(
                "MusicPlayer",
                "Holding natural end for '${_state.value.current?.title}' while external audio output is gone",
            )
            return
        }

        // REPEAT_ONE loops the same track: always replay the current item, never advance
        if (player.repeatMode == Player.REPEAT_MODE_ONE || _state.value.repeatMode == Player.REPEAT_MODE_ONE) {
            runCatching {
                player.seekTo(currentIndex, 0L)
                player.prepare()
                player.play()
            }
            resetPlayhead(0L, mediaId)
            _state.update { it.copy(positionMs = 0L, isPlaying = true) }
            return
        }

        // Use the metadata fallback, not raw player.duration: right after a
        // transition ExoPlayer often has no duration yet, and treating that as
        // "ended" advanced to the queue's next track after half a second.
        val playerDurMs = effectiveDuration(player.duration, player, _state.value.durationMs)
        val metadataDurMs = listOfNotNull(
            currentMediaItem?.toPlayableTrack()?.durationMs?.takeIf { it > 0L },
            _state.value.current?.durationMs?.takeIf { it > 0L },
            _state.value.current?.let { findKnownDuration(it) }?.takeIf { it > 0L },
        ).maxOrNull() ?: 0L
        // A truncated stream can report its own (short) container duration, so
        // the player duration alone misses a tail that was cut. Trust the
        // longer catalog/metadata duration as the expected end.
        val trueDurMs = maxOf(playerDurMs, metadataDurMs)
        val pos = runCatching { player.currentPosition }.getOrDefault(0L)

        // If the current track is near the start (just transitioned / resolving),
        // do not auto-advance past it.
        if (pos < 2_000L && (trueDurMs > 5_000L || currentUriScheme == "lastwave")) return

        val hasKnownDuration = trueDurMs > 0L
        val nearEnd = hasKnownDuration && pos >= trueDurMs - END_OF_TRACK_STALL_THRESHOLD_MS
        // ExoPlayer can report ENDED when a stream is cut short (network/range
        // truncation) or when a stolen exclusive output shifted the audio
        // clock. A known duration with the playhead short of it is a
        // premature end, not a finished song: replay the tail from a fresh
        // stream instead of jumping to the next one. A local file is skipped
        // on the retry: if the file itself is short, streaming can still
        // deliver the missing tail.
        val premature = player.playbackState == Player.STATE_ENDED &&
            hasKnownDuration &&
            pos < trueDurMs - PREMATURE_END_TOLERANCE_MS
        if (premature && mediaId != null) {
            val prematureKey = "$mediaId|$currentIndex"
            val attempts = (prematureEndRecoveries[prematureKey] ?: 0) + 1
            if (attempts <= MAX_PREMATURE_END_RECOVERIES) {
                prematureEndRecoveries[prematureKey] = attempts
                android.util.Log.w(
                    "MusicPlayer",
                    "Premature ENDED for '${_state.value.current?.title}' at ${pos}ms of " +
                        "${trueDurMs}ms (player=${playerDurMs}ms metadata=${metadataDurMs}ms, " +
                        "attempt $attempts); replaying the tail",
                )
                com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                    action = "premature_end",
                    detail = "pos=${pos}ms dur=${trueDurMs}ms player=${playerDurMs}ms metadata=${metadataDurMs}ms",
                    result = "resolving_same_track",
                )
                resetRenderWatchdog()
                resolveAndPlayQueueItem(
                    index = currentIndex,
                    startPositionMs = pos.coerceAtLeast(0L),
                    forceReResolve = true,
                    allowLocalDownloads = currentUriScheme != "file" && currentUriScheme != "content",
                )
                return
            }
        }
        val stuckAtEnd = (player.playbackState == Player.STATE_ENDED && (!hasKnownDuration || nearEnd)) ||
            (
                hasKnownDuration &&
                    nearEnd &&
                    player.playWhenReady &&
                    !player.isPlaying &&
                    player.playbackState == Player.STATE_READY &&
                    _state.value.error == null
            )
        if (!stuckAtEnd) return
        if (mediaId == null) return
        val key = "$mediaId|$currentIndex|${player.mediaItemCount}|${player.shuffleModeEnabled}|${player.repeatMode}"
        val now = SystemClock.elapsedRealtime()
        // Index-independent spacing: one natural end must never cascade into two
        // advances (e.g. God's Plan ended, NUMB was resolved, then a transient
        // ENDED on the replacement advanced again 341 ms later and skipped NUMB).
        if (lastAutoAdvanceAtMs > 0L && now - lastAutoAdvanceAtMs < AUTO_ADVANCE_MIN_SPACING_MS) {
            com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                action = "auto_advance",
                detail = "suppressed_cascade track='${_state.value.current?.title.orEmpty().take(40)}' sinceLast=${now - lastAutoAdvanceAtMs}ms",
                result = "suppressed",
            )
            return
        }
        if (key == lastAutoAdvanceKey && now - lastAutoAdvanceAtMs < AUTO_ADVANCE_DEBOUNCE_MS) return
        lastAutoAdvanceKey = key
        lastAutoAdvanceAtMs = now

        val timeline = player.currentTimeline
        if (timeline.isEmpty) return
        var nextIndex = timeline.getNextWindowIndex(currentIndex, player.repeatMode, player.shuffleModeEnabled)
        if (nextIndex == C.INDEX_UNSET) {
            // Sleep-at-end-of-queue wins over every continuation path below
            // (endless refills, repeat-all wrap, autoplay-similar radio).
            if (sleepTimerEndOfQueue) {
                clearSleepTimerState()
                player.pause()
                _state.update { it.copy(isPlaying = false, isBuffering = false) }
                persistPlaybackSession()
                return
            }
            // Queue end: endless queues refill asynchronously â€” kick them
            // and seamlessly resume once items land without pausing/stopping.
            if (discoverQueueActive) {
                extendDiscoverQueueIfNeeded(currentIndex)
                return
            }
            if (radioQueueActive) {
                extendRadioQueueIfNeeded(currentIndex, forceIfAtEnd = true)
                return
            }
            val isRepeatAll = player.repeatMode == Player.REPEAT_MODE_ALL || _state.value.repeatMode == Player.REPEAT_MODE_ALL
            val isRepeatOne = player.repeatMode == Player.REPEAT_MODE_ONE || _state.value.repeatMode == Player.REPEAT_MODE_ONE
            if (isRepeatOne) {
                runCatching {
                    player.seekTo(currentIndex, 0L)
                    player.prepare()
                    player.play()
                }
                resetPlayhead(0L, mediaId)
                _state.update { it.copy(positionMs = 0L, isPlaying = true) }
                return
            } else if (isRepeatAll && player.mediaItemCount > 0) {
                // Repeat-all replays the order the user already chose. The old
                // path reshuffled on every wrap, which looked like the playlist
                // randomly restarted in a different order.
                nextIndex = if (player.shuffleModeEnabled) {
                    timeline.getFirstWindowIndex(true).takeIf { it != C.INDEX_UNSET } ?: 0
                } else {
                    0
                }
            } else {
                val currentTrack = player.currentMediaItem?.toPlayableTrack()
                if (autoplaySimilarEnabled && currentTrack != null && !isRepeatOne && currentTrack.mediaType == MediaType.SONG) {
                    radioQueueActive = true
                    _state.update { it.copy(isEndlessQueue = true) }
                    startRadioQueue(currentTrack, resumePlaybackImmediately = true)
                    return
                }
                parkQueueAtStartAfterPlaylistEnd()
                return
            }
        }
        if (nextIndex == currentIndex || nextIndex !in 0 until player.mediaItemCount) return
        // Never land on a track already proven unavailable in this session.
        var guard = 0
        while (guard++ < player.mediaItemCount) {
            if (nextIndex == C.INDEX_UNSET || nextIndex == currentIndex) {
                nextIndex = C.INDEX_UNSET
                break
            }
            val candidateId = if (nextIndex in 0 until player.mediaItemCount) {
                player.getMediaItemAt(nextIndex).mediaId
            } else null
            if (candidateId != null && candidateId !in unavailableMediaIds) break
            nextIndex = timeline.getNextWindowIndex(nextIndex, player.repeatMode, player.shuffleModeEnabled)
        }
        if (nextIndex == C.INDEX_UNSET || nextIndex !in 0 until player.mediaItemCount) {
            _state.update { it.copy(isPlaying = false, isBuffering = false) }
            persistPlaybackSession()
            return
        }
        // Record what was expected to play next vs what actually advanced, and
        // why (natural ENDED, pinned tail, or watchdog). This is the trail that
        // explains "it skipped a song for no reason".
        val finishedTitle = _state.value.current?.title.orEmpty()
        val expectedNextTitle = runCatching { player.getMediaItemAt(nextIndex).toPlayableTrack().title }.getOrDefault("")
        com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
            category = com.lastwave.app.diagnostics.FlightRecorder.CAT_PLAYBACK,
            action = "auto_advance",
            expected = "finish '$finishedTitle' then play '$expectedNextTitle'",
            actual = "advancing ${currentIndex}->${nextIndex} (playState=${player.playbackState}, " +
                "pos=${pos}ms dur=${trueDurMs}ms playerDur=${playerDurMs}ms metadataDur=${metadataDurMs}ms " +
                "playWhenReady=${player.playWhenReady}, error=${_state.value.error ?: "none"})",
            target = expectedNextTitle.take(60),
            result = if (player.playbackState == Player.STATE_ENDED) "ended" else "stalled_tail",
        )
        resolveAndPlayQueueItem(nextIndex)
    }

    @MainThread
    internal fun resetRenderWatchdog() {
        renderStallSinceMs = 0L
        frozenPlayheadSinceMs = 0L
        lastFrozenPositionMs = -1L
        inaudibleSinceMs = 0L
        lastRenderPositionMs = -1L
        lastRenderBufferedMs = -1L
        lastAdvancingPositionMs = -1L
        lastMusicActiveCheckMs = 0L
        stalledBufferSinceMs = 0L
        lastStalledBufferPosMs = -1L
        lastStalledBufferBufMs = -1L
    }

    /**
     * Rendering watchdog: the progress bar is a wall clock and [refresh]
     * preserves the playing flag while a track resolves, so the UI can show
     * a normally-moving "playing" track while nothing audible comes out.
     * Two shapes, both fixed by the same recovery a manual seek performs
     * (renderer reset + fresh source):
     *
     * 1. Parked: ExoPlayer is not rendering at all â€” wedged placeholder
     *    load, dead-but-not-erroring source after a window swap, or a stuck
     *    IDLE/READY window, all with playWhenReady=true. Fires after
     *    [RENDER_STALL_TIMEOUT_MS] with zero movement in position AND
     *    buffer. A growing buffer means a slow network, which must never
     *    be interrupted.
     * 2. Inaudible: ExoPlayer reports rendering with an advancing position
     *    yet no music stream is active system-wide
     *    ([AudioManager.isMusicActive]) â€” output gated downstream of the
     *    player (stale device route, dead exclusive session, wedged sink).
     *    Fires after [INAUDIBLE_TIMEOUT_MS] of advancing-but-silent output.
     *    USB-exclusive playback bypasses AudioTrack by design, so it is
     *    excluded here (the parked branch still guards it).
     *
     * Never fires while a resolve/skip/crossfade owns the transition, on
     * ENDED (owned by [handleNaturalTrackEnd]), while casting, paused, or
     * with an error showing â€” healthy playback is never touched.
     */
    @MainThread
    private fun updateRenderStallWatchdog(nowMs: Long) {
        val snapshot = _state.value
        val stalledWindow = player.currentMediaItemIndex
        val mediaId = player.currentMediaItem?.mediaId
        val posNow = runCatching { player.currentPosition }.getOrDefault(0L)
        val bufNow = runCatching { player.bufferedPosition }.getOrDefault(0L)
        // Guard against a dead/IP-invalidated stream stuck forever in STATE_BUFFERING or
        // player.isLoading=true (e.g. Cellular -> Wi-Fi handoff where neither pos nor buf moves).
        val baseAlive = !isCasting &&
            playerDelegate.isInitialized() &&
            player.mediaItemCount > 0 &&
            snapshot.isPlaying &&
            snapshot.error == null &&
            player.playWhenReady &&
            playRequest?.isActive != true &&
            unavailableSkipJob?.isActive != true &&
            outgoingPlayer == null &&
            !autoMixCoordinator.get().telemetry.value.isBlendingActive &&
            stalledWindow != C.INDEX_UNSET &&
            stalledWindow in 0 until player.mediaItemCount &&
            mediaId != null &&
            isCurrentMediaMatch(player, snapshot.current) &&
            player.playbackState != Player.STATE_ENDED
        val stuckBufferingOrLoading = baseAlive &&
            !player.isPlaying &&
            (player.playbackState == Player.STATE_BUFFERING || snapshot.isBuffering || player.isLoading)
        if (stuckBufferingOrLoading && mediaId != null) {
            val moved = posNow != lastStalledBufferPosMs || bufNow != lastStalledBufferBufMs
            lastStalledBufferPosMs = posNow
            lastStalledBufferBufMs = bufNow
            if (moved) {
                stalledBufferSinceMs = nowMs
            } else if (stalledBufferSinceMs == 0L) {
                stalledBufferSinceMs = nowMs
            } else if (nowMs - stalledBufferSinceMs >= STALLED_BUFFER_TIMEOUT_MS) {
                val attempts = (silentRecoveries[mediaId] ?: 0) + 1
                stalledBufferSinceMs = 0L
                if (attempts <= MAX_SILENT_RECOVERIES) {
                    silentRecoveries[mediaId] = attempts
                    android.util.Log.w(
                        "MusicPlayer",
                        "Stalled buffering/loading on '${snapshot.current?.title}' (attempt $attempts, pos=${posNow}ms, buf=${bufNow}ms); forcing fresh stream resolve",
                    )
                    resetRenderWatchdog()
                    resolveAndPlayQueueItem(
                        index = stalledWindow,
                        startPositionMs = posNow.coerceAtLeast(0L),
                        forceReResolve = true,
                    )
                    return
                }
            }
        } else {
            stalledBufferSinceMs = 0L
            lastStalledBufferPosMs = -1L
            lastStalledBufferBufMs = -1L
        }

        val windowOk = baseAlive &&
            player.playbackState != Player.STATE_BUFFERING &&
            !snapshot.isBuffering &&
            lastSeekTargetMs < 0L &&
            (nowMs - lastSeekAtElapsedMs) >= SEEK_SETTLE_WINDOW_MS
        // Null mediaId can't smart-cast through the flag above; re-check
        // here so the recovery call below type-checks.
        if (!windowOk || mediaId == null) {
            renderStallSinceMs = 0L
            frozenPlayheadSinceMs = 0L
            lastFrozenPositionMs = -1L
            inaudibleSinceMs = 0L
            return
        }
        val progressed = posNow != lastRenderPositionMs || bufNow != lastRenderBufferedMs
        lastRenderPositionMs = posNow
        lastRenderBufferedMs = bufNow
        if (!player.isPlaying) {
            // Parked branch: only a fully frozen loader counts as stalled.
            frozenPlayheadSinceMs = 0L
            lastFrozenPositionMs = -1L
            inaudibleSinceMs = 0L
            if (progressed || player.isLoading) {
                renderStallSinceMs = 0L
                return
            }
            if (renderStallSinceMs == 0L) {
                renderStallSinceMs = nowMs
                return
            }
            if (nowMs - renderStallSinceMs < RENDER_STALL_TIMEOUT_MS) return
            renderStallSinceMs = 0L
            recoverSilentAdvance(stalledWindow, mediaId, frozenPlayhead = false)
            return
        }
        // Rendering branch: player reports STATE_READY + playWhenReady + isPlaying=true.
        renderStallSinceMs = 0L
        // Guard against a wedged AudioTrack / Bluetooth route where isPlaying is true
        // but the audio clock never advances (e.g. stuck at 0:00 while buffered).
        if (posNow == lastFrozenPositionMs) {
            if (frozenPlayheadSinceMs == 0L) {
                frozenPlayheadSinceMs = nowMs
            } else if (nowMs - frozenPlayheadSinceMs >= FROZEN_PLAYHEAD_TIMEOUT_MS) {
                frozenPlayheadSinceMs = 0L
                recoverSilentAdvance(stalledWindow, mediaId, frozenPlayhead = true)
                return
            }
        } else {
            lastFrozenPositionMs = posNow
            frozenPlayheadSinceMs = 0L
        }
        // isMusicActive is a binder call; at the 60 ms full-player cadence it
        // was most of the main thread's playback work. 1 s is plenty for a 10 s timeout.
        if (nowMs - lastMusicActiveCheckMs < MUSIC_ACTIVE_CHECK_INTERVAL_MS) return
        lastMusicActiveCheckMs = nowMs
        val directOutputBypass = exclusiveUsbOutput.isActive() || internalDirectOutput.isActive()
        val musicActive = directOutputBypass || runCatching { audioManager?.isMusicActive == true }.getOrDefault(true)
        if (posNow == lastAdvancingPositionMs || musicActive) {
            val advanced = lastAdvancingPositionMs >= 0L && posNow > lastAdvancingPositionMs
            lastAdvancingPositionMs = posNow
            // Only real playhead movement proves playback recovered.
            // isMusicActive can stay true on a wedged Bluetooth AudioTrack
            // (the sink is "active" but silent), and clearing the recovery
            // counter there made the watchdog repeat the same renderer reset
            // forever instead of escalating to PCM16 / provider fallback.
            if (advanced) {
                silentRecoveries.remove(mediaId)
                inaudibleSinceMs = 0L
            }
            return
        }
        lastAdvancingPositionMs = posNow
        if (inaudibleSinceMs == 0L) {
            inaudibleSinceMs = nowMs
            return
        }
        if (nowMs - inaudibleSinceMs < INAUDIBLE_TIMEOUT_MS) return
        inaudibleSinceMs = 0L
        recoverSilentAdvance(stalledWindow, mediaId, frozenPlayhead = false)
    }

    /**
     * Tiered recovery for a window the watchdog proved silent. Attempt 1 on
     * an already-resolved window mirrors the proven manual-seek rescue: a
     * same-position seek resets the stalled renderers and re-opens the
     * registered source without moving the playhead. If output is still
     * silent, request an audible fallback at the same playhead instead of
     * reopening the same resolved source forever. A fallback that also stays
     * silent is handed to the normal unavailable/skip path.
     */
    @MainThread
    private fun recoverSilentAdvance(index: Int, mediaId: String, frozenPlayhead: Boolean = false) {
        if (isCasting) return
        if (!playerDelegate.isInitialized() || index !in 0 until player.mediaItemCount) return
        if (!isCurrentMediaMatch(player, _state.value.current) || !_state.value.isPlaying || _state.value.error != null) return
        // While ExoPlayer is already STATE_READY and pre-buffering up to minBufferMs,
        // player.isLoading stays true; never let background pre-buffering block recovery
        // of a playhead that is frozen while isPlaying == true.
        if (player.isLoading && !frozenPlayhead) {
            renderStallSinceMs = 0L
            return
        }
        if (silentRecoveries.size > 64) silentRecoveries.clear()
        val attempt = (silentRecoveries[mediaId] ?: 0) + 1
        if (attempt > MAX_SILENT_RECOVERIES) {
            // Watchdog timers alone are not proof the track is unplayable (a
            // Bluetooth/AudioTrack handoff can stall for a while). Hold the song
            // paused with a retry message instead of silently skipping to the
            // next one; pressing Play retries this exact song in place.
            silentRecoveries.remove(mediaId)
            resetRenderWatchdog()
            runCatching { player.pause() }
            _state.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    error = "Playback interrupted. Tap play to retry.",
                )
            }
            com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                action = "silent_recovery_gave_up",
                detail = "track='${_state.value.current?.title.orEmpty().take(40)}' attempts=$attempt pos=${runCatching { player.currentPosition }.getOrDefault(0L)}ms",
                result = "held_paused",
            )
            return
        }
        silentRecoveries[mediaId] = attempt
        val item = player.getMediaItemAt(index)
        val prepared = item.localConfiguration?.customCacheKey?.let(preparedStreams::get)
            ?: preparedStreams.values.firstOrNull { it.url == item.localConfiguration?.uri?.toString() }
        val isLocal = item.mediaId.startsWith("local:") || _state.value.current?.isLocalTrack() == true
        val hasNonPlaceholderUri = item.localConfiguration?.uri?.scheme?.let { it != "lastwave" } == true
        val windowResolved = hasNonPlaceholderUri && (isLocal || (prepared == null || !prepared.isExpired()))
        val positionMs = player.currentPosition.coerceAtLeast(0L)
        android.util.Log.w(
            "MusicPlayer",
            "Silent window '${_state.value.current?.title}' (attempt $attempt, frozenPlayhead=$frozenPlayhead): " +
                "state=${player.playbackState} playWhenReady=${player.playWhenReady} " +
                "pos=${positionMs}ms buf=${player.bufferedPosition}ms " +
                "codec=${prepared?.audioCodec ?: "unknown"} " +
                "resolved=$windowResolved -> ${if (windowResolved && attempt == 1) "renderer reset" else if (frozenPlayhead && windowResolved && attempt == 2) "pcm16 sink rebuild" else "provider fallback"}",
        )
        if (windowResolved && attempt == 1) {
            resetRenderWatchdog()
            runCatching { player.seekTo(index, positionMs) }
            if (player.playbackState == Player.STATE_IDLE) runCatching { player.prepare() }
            runCatching { player.play() }
            return
        }
        if (frozenPlayhead && windowResolved && attempt == 2) {
            // AudioTrack stayed wedged after a clean seek (e.g. Bluetooth A2DP HAL
            // rejecting Float32 AudioTrack silently). Rebuild on conservative PCM16.
            resetRenderWatchdog()
            audioSinks.forEach { sink ->
                runCatching { sink.forcePcm16CompatibilityOutput("Frozen playhead at ${positionMs}ms") }
            }
            rebuildPlayerWithPlatformDecoderFallback(
                failedIndex = index,
                resumePosMs = positionMs,
                shouldPlay = true,
            )
            return
        }
        resetRenderWatchdog()
        if (isLocal) {
            // A provider switch cannot repair a local file's output route.
            // Keep its existing retry path and do not silently replace it.
            resolveAndPlayQueueItem(index)
            return
        }

        val track = item.toPlayableTrack()
        val generation = playRequestGeneration.incrementAndGet()
        playRequest?.cancel()
        cancelActiveUpgrade()
        cancelStaleResolverWork("silent-output-fallback")
        losslessBypassMediaIds += track.mediaIdKey()
        startPlaybackRecoveryLoop(
            failedIndex = index,
            failedMediaId = mediaId,
            track = track.copy(playbackUrl = null, playbackMimeType = null),
            videoId = track.videoId,
            generation = generation,
            resumePositionMs = positionMs,
            failedLosslessStream = prepared?.isLossless == true,
            rejectedUrl = prepared?.url,
        )
    }

    /**
     * Keep-alive for a track that died mid-playback. The three player-error
     * retries are the fast path; when they're gone (throttled URLs, module
     * cold start) the old code parked the player with "Unable to resolve" and
     * a tap-to-retry, which is the mid-song stop users see. This instead keeps
     * the same track buffering and re-resolves it in place — YouTube first,
     * no module walk — until audio comes back or the user moves on. Transient
     * transport failures keep the selected item in place and retry with a
     * capped backoff. Only an explicit unplayable verdict can advance the queue.
     *
     * @param resumePositionMs where the stream died, so playback resumes there
     */
    @MainThread
    internal fun startPlaybackRecoveryLoop(
        failedIndex: Int,
        failedMediaId: String,
        track: PlayableTrack,
        videoId: String?,
        generation: Long,
        resumePositionMs: Long,
        failedLosslessStream: Boolean,
        rejectedUrl: String?,
    ) {
        ensureForegroundService()
        _state.update { it.copy(isBuffering = true, error = null) }
        playbackRecoveryJob?.cancel()
        playbackRecoveryJob = applicationScope.launch(Dispatchers.IO) {
            var attempt = 0
            var lastRecoveryError: Throwable? = null
            while (currentCoroutineContext().isActive) {
                // Navigation bumped the generation, or the user paused: the
                // keep-alive owns nothing any more â€” leave without an error.
                val stillOurs = withContext(Dispatchers.Main.immediate) {
                    generation == playRequestGeneration.get() &&
                        _state.value.isBuffering &&
                        playerDelegate.isInitialized() &&
                        player.playWhenReady &&
                        failedIndex in 0 until player.mediaItemCount &&
                        player.getMediaItemAt(failedIndex).mediaId == failedMediaId
                }
                if (!stillOurs) return@launch
                // Offline: every resolve attempt times out the same way. Stop
                // the storm and wait for connectivity instead of burning the
                // battery/queue.
                if (!isDeviceOnline()) {
                    withContext(Dispatchers.Main.immediate) {
                        pausedForTransientOfflineAtMs = SystemClock.elapsedRealtime()
                        player.pause()
                        _state.update {
                            it.copy(
                                isPlaying = false,
                                isBuffering = false,
                                error = "No internet connection. Waiting to reconnect.",
                            )
                        }
                    }
                    return@launch
                }
                attempt++
                if (attempt > 1) {
                    // A tap on play during the backoff wants a retry NOW: poll
                    // in small slices instead of one long sleep so the flag lands.
                    var waited = 0L
                    val total = (RECOVERY_BACKOFF_BASE_MS shl (attempt - 2).coerceAtMost(5))
                        .coerceAtMost(RECOVERY_BACKOFF_MAX_MS)
                    while (waited < total && currentCoroutineContext().isActive) {
                        if (recoveryRetryNow) {
                            recoveryRetryNow = false
                            break
                        }
                        delay(250L)
                        waited += 250L
                    }
                }
                val stream = try {
                    boundedRecoveryResolve {
                        resolveTrackAudioStream(
                            track = track,
                            videoId = videoId,
                            allowLocalDownloads = false,
                            // First attempt re-asks the addon (a lossless stream
                            // that died mid-track usually just needs a fresh URL);
                            // later attempts take the fast YouTube path and rely
                            // on the quality upgrade below to return to lossless.
                            allowLossless = attempt == 1 && failedMediaId !in losslessBypassMediaIds,
                            excludedLosslessUrls = if (failedLosslessStream) setOfNotNull(rejectedUrl) else emptySet(),
                            losslessBudget = if (attempt == 1) LosslessBudget.Interactive else LosslessBudget.Disabled,
                        )
                    }
                } catch (cancellation: CancellationException) {
                    // boundedRecoveryResolve() only lets THIS job's own
                    // cancellation through (pause/skip/navigation).
                    throw cancellation
                } catch (error: Throwable) {
                    lastRecoveryError = error
                    logResolutionFailure(track, "playback-recovery", attempt, error)
                    null
                }
                if (stream == null) {
                    if (lastRecoveryError?.let(::isExplicitlyUnplayableFailure) == true) break
                    continue
                }
                val restored = withContext(Dispatchers.Main.immediate) {
                    // Generation move, navigation, or a user pause each own the
                    // transition: never re-install playback under them.
                    if (generation != playRequestGeneration.get() ||
                        !playerDelegate.isInitialized() ||
                        failedIndex !in 0 until player.mediaItemCount ||
                        player.getMediaItemAt(failedIndex).mediaId != failedMediaId ||
                        !_state.value.isBuffering
                    ) {
                        return@withContext false
                    }
                    if (failedIndex in 0 until player.mediaItemCount) {
                        val updated = track.copy(playbackUrl = null, playbackMimeType = null)
                        registerPreparedStream(stream)
                        publishResolvedQuality(stream, expectedMediaId = failedMediaId)
                        applyDacRoutingFor(dacRateFor(stream))
                        cacheCurrentTrackStream(stream)
                        logStreamEvent("playback-recovery", stream, retry = attempt)
                        val recoveryItem = updated.toMediaItem(stream)
                        swappingMediaId = recoveryItem.mediaId
                        lastSeekTargetMs = resumePositionMs
                        lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
                        replaceMediaItemPreservingShuffle(failedIndex, recoveryItem)
                        player.seekTo(failedIndex, resumePositionMs)
                        player.prepare()
                        player.play()
                        _state.update { it.copy(error = null, isBuffering = false) }
                        // The track is whole again: restore the fast-retry
                        // budget for the next error.
                        errorRetryCount = 0
                        preloadNextQueueItem(failedIndex)
                        if (!stream.isLossless && stream.audioCodec != "DOLBY ATMOS") {
                            scheduleQualityUpgrade(
                                track = updated,
                                expectedMediaId = failedMediaId,
                                generation = generation,
                                currentStream = stream,
                            )
                        }
                        true
                    } else {
                        false
                    }
                }
                if (restored) return@launch
            }
            // A definitive resolver verdict can still skip a track. Network
            // failures never reach this branch: they continue retrying the
            // same item with a capped delay instead of consuming the queue.
            withContext(Dispatchers.Main.immediate) {
                if (generation != playRequestGeneration.get()) return@withContext
                unavailableAttemptCounts[failedMediaId] = MIN_UNAVAILABLE_ATTEMPTS_BEFORE_SKIP
                scheduleUnavailableMediaSkip(
                    failedIndex = failedIndex,
                    failedMediaId = failedMediaId,
                    expectedGeneration = generation,
                    failure = lastRecoveryError
                        ?: java.io.IOException("Playback recovery exhausted"),
                    allowAutoSkip = true,
                )
            }
        }
    }

    @MainThread
    private fun isDeviceOnline(): Boolean = runCatching {
        val manager = appContext.getSystemService(android.net.ConnectivityManager::class.java)
        val capabilities = manager?.getNetworkCapabilities(manager.activeNetwork)
        capabilities?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    /** Runs a YouTube fallback resolve up to [MAX_PLAYBACK_RETRIES] times with growing delays. */
    /**
     * Re-resolve for a stream that died mid-track, with a deadline.
     *
     * The retry and recovery coroutines rethrow every CancellationException
     * as "we were cancelled". But a 403 makes reportPlaybackFailure() cancel
     * the shared in-flight stream requests for that video, and a hung resolve
     * never returns at all — both ended the coroutine silently, leaving the
     * player IDLE at ~1:00 with no error, skip or recovery. Only a
     * cancellation of THIS job propagates; anything else is a failure the
     * caller's retry/recovery logic handles.
     */
    private suspend fun <T : Any> boundedRecoveryResolve(resolve: suspend () -> T): T {
        val result = try {
            withTimeoutOrNull(RECOVERY_RESOLVE_TIMEOUT_MS) { resolve() }
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw java.io.IOException("Stream re-resolve was cancelled by another request", error)
        }
        if (result != null) return result
        // A hung shared request would otherwise be re-joined by the next
        // attempt (requests are deduped for 60s): drop and cancel the ones
        // still pending past the whole YouTube resolve budget.
        val cutoff = SystemClock.elapsedRealtime() - YT_RESOLVE_TOTAL_TIMEOUT_MS
        resolutionRequests.entries.removeIf { (_, request) ->
            val stale = !request.second.isCompleted && request.first <= cutoff
            if (stale) request.second.cancel()
            stale
        }
        throw java.io.IOException("Stream re-resolve timed out after ${RECOVERY_RESOLVE_TIMEOUT_MS}ms")
    }

    private suspend fun <T : Any> withFallbackAttempts(resolve: suspend () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return boundedRecoveryResolve(resolve)
            } catch (error: Exception) {
                if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                if (attempt >= MAX_PLAYBACK_RETRIES || isExplicitlyUnplayableFailure(error)) throw error
                delay(PLAYBACK_RETRY_BASE_DELAY_MS * attempt)
                attempt++
            }
        }
    }

    internal fun scheduleUnavailableMediaSkip(
        failedIndex: Int,
        failedMediaId: String?,
        expectedGeneration: Long = playRequestGeneration.get(),
        failure: Throwable,
        allowAutoSkip: Boolean = true,
        exhausted: Boolean = false,
    ) {
        if (failure is CancellationException || expectedGeneration != playRequestGeneration.get()) return
        // Offline, every track fails the same way: skipping would burn the whole queue.
        // Record transient offline pause so a brief Wi-Fi -> Cellular handoff gap auto-resumes
        // the moment mobile data comes online instead of stranding playback paused.
        if (allowAutoSkip && failedMediaId?.startsWith("local:") != true && !isDeviceOnline()) {
            pausedForTransientOfflineAtMs = SystemClock.elapsedRealtime()
            player.pause()
            _state.update { it.copy(isPlaying = false, isBuffering = false, error = "No internet connection. Waiting to reconnect…") }
            return
        }
        if (!allowAutoSkip) {
            player.pause()
            _state.update { it.copy(isPlaying = false, isBuffering = false, error = "Playback interrupted. Tap play to retry.") }
            return
        }
        if (failedIndex == C.INDEX_UNSET || failedMediaId == null) return
        // No premature 1-2s skip: first transient failure holds with
        // tap-to-retry; only proven-dead or repeatedly failing items
        // auto-advance. Player-error retries already exhausted
        // MAX_PLAYBACK_RETRIES before reaching here, so they skip at once.
        val provenDead = isExplicitlyUnplayableFailure(failure) || isUnsupportedMediaFailure(failure)
        val attempts = (unavailableAttemptCounts[failedMediaId] ?: 0) + 1
        unavailableAttemptCounts[failedMediaId] = attempts
        val alreadyRetriedExhaustively = errorRetryCount >= MAX_PLAYBACK_RETRIES
        if (!exhausted && !provenDead && !alreadyRetriedExhaustively && attempts < MIN_UNAVAILABLE_ATTEMPTS_BEFORE_SKIP) {
            player.pause()
            _state.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    error = failure.message?.takeIf(String::isNotBlank)
                        ?: "Couldn't load this track. Tap play to retry.",
                )
            }
            return
        }
        player.pause()
        unavailableSkipJob?.cancel()
        unavailableSkipJob = applicationScope.launch(Dispatchers.Main.immediate) {
            yield()
            val snapshot = _state.value
            val hasTimeline = !player.currentTimeline.isEmpty
            val failedItemStillQueued = if (hasTimeline) {
                failedIndex in 0 until player.mediaItemCount && player.getMediaItemAt(failedIndex).mediaId == failedMediaId
            } else {
                snapshot.queue.getOrNull(failedIndex)?.mediaIdKey() == failedMediaId
            }
            if (expectedGeneration != playRequestGeneration.get() ||
                !failedItemStillQueued || _state.value.currentIndex != failedIndex
            ) {
                unavailableSkipJob = null
                return@launch
            }

            // A resolver or Media3 load has completed with a failure; advance
            // only while the same failed item is still selected.
            unavailableMediaIds += failedMediaId
            if (!hasTimeline) {
                unavailableSkipJob = null
                val nextIndex = nextQueueIndex(snapshot, wrap = snapshot.repeatMode == Player.REPEAT_MODE_ALL)
                if (nextIndex == C.INDEX_UNSET) {
                    player.pause()
                    player.stop()
                    _state.update { it.copy(isPlaying = false, isBuffering = false, error = "Track unavailable") }
                } else {
                    playPendingQueueItem(nextIndex, snapshot)
                }
                return@launch
            }
            val timeline = player.currentTimeline
            val repeatMode = if (player.repeatMode == Player.REPEAT_MODE_ALL) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
            var nextIndex = timeline.getNextWindowIndex(failedIndex, repeatMode, player.shuffleModeEnabled)
            var visited = 0
            while (nextIndex != C.INDEX_UNSET && visited < player.mediaItemCount) {
                if (nextIndex == failedIndex) {
                    nextIndex = C.INDEX_UNSET
                    break
                }
                if (player.getMediaItemAt(nextIndex).mediaId !in unavailableMediaIds) break
                nextIndex = timeline.getNextWindowIndex(nextIndex, repeatMode, player.shuffleModeEnabled)
                visited++
            }
            if (visited >= player.mediaItemCount) nextIndex = C.INDEX_UNSET
            // Wrap past the end only on repeat-all: a failed last song used to
            // restart the playlist from the top even with repeat off.
            if (nextIndex == C.INDEX_UNSET && player.mediaItemCount > 1 && repeatMode == Player.REPEAT_MODE_ALL) {
                val candidateIndices = if (player.shuffleModeEnabled) {
                    shuffledUnplayedFirst((0 until player.mediaItemCount).toList()) { player.getMediaItemAt(it).mediaId }
                } else {
                    ((failedIndex + 1 until player.mediaItemCount) + (0 until failedIndex)).toList()
                }
                nextIndex = candidateIndices.firstOrNull { index ->
                    index != failedIndex && player.getMediaItemAt(index).mediaId !in unavailableMediaIds
                } ?: C.INDEX_UNSET
            }
            unavailableSkipJob = null
            if (nextIndex == C.INDEX_UNSET) {
                player.pause()
                player.stop()
                _state.update {
                    it.copy(isPlaying = false, isBuffering = false, error = "Track unavailable")
                }
                return@launch
            }
            ensureForegroundService()
            _state.update { it.copy(error = null, isBuffering = true) }
            resolveAndPlayQueueItem(nextIndex)
        }
    }

    internal fun onMain(action: () -> Unit) {
        applicationScope.launch(Dispatchers.Main.immediate) { action() }
    }

    data class ResolvedStream(
        val url: String,
        val mimeType: String,
        val bitrateKbps: Int?,
        val audioCodec: String?,
        val cacheKey: String,
        /** Provider tier used to create this stream, or YouTube's standard tier. */
        val qualityTier: Int? = null,
        val requestHeaders: Map<String, String> = emptyMap(),
        val isLossless: Boolean = false,
        val bitDepth: Int? = null,
        val samplingRateKHz: Double? = null,
        val youtubeCandidate: YouTubeAudioStream? = null,
        val durationMs: Long? = null,
        /** Provider chunk descriptor; when set, playback is DASH+Widevine. */
        val segmentedDrm: com.lastwave.app.data.plugin.SegmentedStreamDescriptor? = null,
        /** Wall-clock ms when the minted URL dies (addon `exp`, YouTube
         *  `expire`); null = unknown or never expires. Stale prefetches are
         *  re-resolved instead of handed dead to ExoPlayer. */
        val expiresAtEpochMs: Long? = null,
        /** The stored videoId this stream replaced after it turned out
         *  unplayable. Set only by the title/artist rematch fallback; used
         *  to heal stored rows that pinned the dead id. */
        val rematchedFromVideoId: String? = null,
        val userAgent: String? = null,
    )

    private fun isNetworkException(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is java.net.UnknownHostException ||
                cause is java.net.ConnectException ||
                cause is java.net.SocketTimeoutException ||
                cause is java.net.NoRouteToHostException ||
                (cause is java.io.IOException && cause.message?.contains("Unable to resolve host", ignoreCase = true) == true)
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    private fun cleanTrackTitle(raw: String): String =
        raw.replace(Regex("""(?i)\s*[\(\[](feat\.|ft\.|official\s*(music)?\s*video|audio|lyrics|remastered?|hd|4k|visualizer)[^\)\]]*[\)\]]"""), "")
            .replace(Regex("""(?i)\s*-\s*(official\s*(music)?\s*video|audio|lyrics|remastered?).*"""), "")
            .trim()

    private fun cleanTrackArtist(raw: String): String =
        raw.split(Regex("""(?i)\s*(,|&|feat\.|ft\.|/|with)\s*""")).firstOrNull()?.trim() ?: raw.trim()

    /**
     * Resolves the effective override for [track] in the context of [playlistId]
     * (defaults to the playlist currently playing). Song overrides, playlist
     * overrides and playlist-only row overrides are merged using the user's
     * priority setting.
     */
    internal fun effectiveOverrideFor(
        track: com.lastwave.app.playback.PlayableTrack,
        playlistId: String? = _state.value.sourcePlaylistId,
    ): com.lastwave.app.data.local.EffectiveTrackOverride {
        val key = com.lastwave.app.data.local.trackOverrideKey(track.title, track.artist, track.videoId)
        val requestedPid = playlistId?.takeIf { it.isNotBlank() }
        // Some entry points (widget, cards in the playlist list, older callers)
        // only pass the playlist title as sourceLabel. Fall back to the override
        // whose title matches that label so playlist settings still apply.
        val playlist = requestedPid?.let { playlistOverrides[it] } ?: if (requestedPid == null) {
            val label = _state.value.sourceLabel
            playlistOverrides.values.firstOrNull {
                it.title.isNotBlank() && it.title.equals(label, ignoreCase = true)
            }
        } else null
        val pid = requestedPid ?: playlist?.id
        val rowOverride = pid?.let {
            playlistTrackOverrides[com.lastwave.app.data.local.playlistTrackOverrideId(it, key)]?.track
        }
        return com.lastwave.app.data.local.resolveEffectiveOverride(
            track = trackOverrides[key],
            playlist = playlist,
            playlistTrack = rowOverride,
            priority = overridePriority,
        )
    }

    /**
     * Applies the global / playlist / per-song explicit preference. Returns null
     * only for "clean only" when no clean upload has been configured for the song.
     */
    internal fun explicitHandlingFor(
        track: com.lastwave.app.playback.PlayableTrack,
        playlistId: String? = _state.value.sourcePlaylistId,
    ): com.lastwave.app.data.local.ExplicitHandling =
        effectiveOverrideFor(track, playlistId).explicitPreference ?: latestPlaybackSettings.explicitHandling

    internal fun pinnedCleanVideoIdFor(
        track: com.lastwave.app.playback.PlayableTrack,
        playlistId: String? = _state.value.sourcePlaylistId,
    ): String? = effectiveOverrideFor(track, playlistId).cleanVideoId?.takeIf { it.isNotBlank() }

    /**
     * Remembers the clean upload chosen for a song so later plays (and
     * CLEAN_ONLY mode) do not repeat the network search every time.
     */
    internal fun pinCleanVideoId(
        track: com.lastwave.app.playback.PlayableTrack,
        cleanVideoId: String,
    ) {
        if (cleanVideoId.isBlank()) return
        val key = com.lastwave.app.data.local.trackOverrideKey(track.title, track.artist, track.videoId)
        val existing = trackOverrides[key]
        val updated = (existing ?: com.lastwave.app.data.local.TrackOverride(
            id = key,
            title = track.title,
            artist = track.artist,
        )).copy(cleanVideoId = cleanVideoId)
        trackOverrides[key] = updated
        applicationScope.launch(Dispatchers.IO) {
            runCatching { trackOverridesRepository.setOverride(updated) }
        }
    }

    /**
     * Single funnel for the explicit/clean preference used by EVERY playback
     * path (first track of a queue, row taps, auto-advance and preloads):
     *  - explicit song + clean preference -> pinned clean id, else findCleanMatch()
     *  - returns the clean-equivalent track, the original track, or null when
     *    CLEAN_ONLY has no clean version.
     * A manual audio-source override always wins over clean auto-detection.
     * This used to exist only in the row-tap path, so queue starts and
     * auto-advance silently played the explicit version even with "Prefer clean"
     * selected.
     */
    internal suspend fun resolveExplicitVersion(
        track: com.lastwave.app.playback.PlayableTrack,
        playlistId: String? = _state.value.sourcePlaylistId,
        allowCleanSearch: Boolean = true,
    ): com.lastwave.app.playback.PlayableTrack? {
        if (!track.isExplicit) return track
        val effective = effectiveOverrideFor(track, playlistId)
        if (effective.hasManualAudioSource) return track
        val handling = effective.explicitPreference ?: latestPlaybackSettings.explicitHandling
        if (handling == com.lastwave.app.data.local.ExplicitHandling.PLAY_EXPLICIT) return track
        var cleanId = effective.cleanVideoId?.takeIf { it.isNotBlank() }
        if (cleanId == null && allowCleanSearch && !track.isLocalTrack()) {
            cleanId = try {
                innerTube.findCleanMatch(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs,
                    excludedVideoId = track.videoId,
                )?.videoId?.takeIf { it.isNotBlank() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                null
            }
            if (cleanId != null) pinCleanVideoId(track, cleanId)
        }
        if (cleanId != null) {
            return track.copy(
                videoId = cleanId,
                internalTrackId = cleanId,
                isExplicit = false,
                // Never let a direct/preview URL for the explicit upload leak into the clean play.
                playbackUrl = null,
            )
        }
        return if (handling == com.lastwave.app.data.local.ExplicitHandling.CLEAN_ONLY) null else track
    }

    internal fun applyExplicitPreference(
        track: com.lastwave.app.playback.PlayableTrack,
    ): com.lastwave.app.playback.PlayableTrack? {
        if (!track.isExplicit) return track
        val handling = explicitHandlingFor(track)
        if (handling == com.lastwave.app.data.local.ExplicitHandling.PLAY_EXPLICIT) return track
        val cleanId = pinnedCleanVideoIdFor(track)
        if (cleanId != null) {
            return track.copy(
                videoId = cleanId,
                internalTrackId = cleanId,
                isExplicit = false,
                playbackUrl = null,
            )
        }
        return if (handling == com.lastwave.app.data.local.ExplicitHandling.CLEAN_ONLY) null else track
    }

    /**
     * Punctuation-insensitive comparison for download rows. Curly quotes and
     * featured-artist suffixes are common between a library row and the row
     * written by the downloader; they must not hide a local file.
     */
    private fun normalizeMatchText(raw: String): String =
        raw.lowercase()
            .replace('’', '\'')
            .replace('‘', '\'')
            .replace('“', '"')
            .replace('”', '"')
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

    private fun sanitizeFilename(title: String): String =
        title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "track" }

    private suspend fun checkAndBuildLocalStream(
        targetUrl: String,
        displayTitle: String,
        displayArtist: String,
        badge: String? = null,
        isLosslessTrack: Boolean? = null,
        knownBitrate: Int? = null,
        fallbackMime: String? = null,
        knownDurationMs: Long? = null,
    ): ResolvedStream? {
        val uri = if (targetUrl.startsWith("/") && !targetUrl.startsWith("file://")) {
            Uri.fromFile(File(targetUrl))
        } else {
            Uri.parse(targetUrl)
        }

        val isAccessible = when {
            targetUrl.startsWith("content://") -> runCatching {
                appContext.contentResolver.openInputStream(uri)?.use { it.read() != -1 } == true
            }.getOrDefault(false)
            else -> runCatching {
                val file = if (targetUrl.startsWith("file://")) {
                    File(uri.path.orEmpty())
                } else {
                    File(targetUrl)
                }
                file.inputStream().use { it.read() != -1 }
            }.getOrDefault(false)
        }

        if (!isAccessible) return null

        // Module offline download: same bytes as streaming, keys in the
        // sidecar. Unusable here (no keys / unrenewable expiry) -> null so
        // playback falls through to streaming instead of failing on ciphertext.
        offlineModuleStream(
            targetUrl = targetUrl,
            uri = uri,
            displayTitle = displayTitle,
            displayArtist = displayArtist,
        )?.let { return it }

        val pathLower = (uri.path ?: targetUrl).lowercase()
        val hasFastMetadata = knownDurationMs != null && knownDurationMs > 0L &&
            (!badge.isNullOrBlank() || !fallbackMime.isNullOrBlank())
        val fastMime = fallbackMime?.takeIf(String::isNotBlank)
            ?: com.lastwave.app.data.generate.LocalAudioFormats.mimeFor(pathLower)
        val initialInspection = if (hasFastMetadata) {
            null
        } else {
            AudioHeaderInspector.inspectLocalTrackQuality(
                context = appContext,
                targetUrl = targetUrl,
                fallbackMime = fastMime,
                knownBitrate = knownBitrate,
                knownDurationMs = knownDurationMs,
            )
        }

        // Heal unindexed fragmented MP4s off the startup hot path so local
        // playback begins immediately without blocking on a full file rewrite.
        val healedDurationMs: Long? = initialInspection?.durationMs ?: knownDurationMs
        if (pathLower.endsWith(".m4a") || pathLower.endsWith(".mp4")) {
            val candidatePath = uri.path ?: targetUrl.removePrefix("file://")
            val finalDurationHint = healedDurationMs ?: knownDurationMs ?: 0L
            applicationScope.launch(Dispatchers.IO) {
                runCatching {
                    val localFile = File(candidatePath)
                    if (localFile.isFile && localFile.canWrite()) {
                        Fmp4IndexBuilder.finalizeFmp4(localFile, finalDurationHint)
                    }
                }
            }
        }

        val resolvedBadge = badge ?: initialInspection?.badge
        val isLossless = isLosslessTrack ?: initialInspection?.isLossless ?: pathLower.endsWith(".flac")
        val trackKey = "${displayArtist.lowercase()}_${displayTitle.lowercase()}"
        val effectiveDurationMs = healedDurationMs ?: knownDurationMs?.takeIf { it > 0 }

        return ResolvedStream(
            url = uri.toString(),
            mimeType = initialInspection?.mimeType ?: fastMime ?: "audio/mpeg",
            bitrateKbps = initialInspection?.bitrateKbps ?: knownBitrate,
            audioCodec = resolvedBadge,
            cacheKey = "local:$trackKey",
            isLossless = isLossless,
            bitDepth = if (isLossless) initialInspection?.bitDepth?.takeIf { it > 0 } else null,
            samplingRateKHz = initialInspection?.samplingRateKHz?.takeIf { it > 0.0 },
            durationMs = effectiveDurationMs,
        )
    }

    /**
     * Offline playback for module downloads: local MPD over the downloaded
     * bytes + persisted CDM keys. Returns null unless this exact file has
     * usable keys (fresh or renewed), letting remote streaming take over.
     */
    private suspend fun offlineModuleStream(
        targetUrl: String,
        uri: Uri,
        displayTitle: String,
        displayArtist: String,
    ): ResolvedStream? {
        val sidecar = moduleManager.readOfflineSidecar(displayTitle, displayArtist) ?: return null
        if (sidecar.keySetIdB64.isBlank()) return null
        val filePath = when {
            targetUrl.startsWith("content://") -> null
            targetUrl.startsWith("file://") -> uri.path
            else -> targetUrl
        }
        val matches = (filePath != null && sidecar.audioFilePath == filePath) ||
            (sidecar.mediaStoreUri.isNotBlank() && sidecar.mediaStoreUri == targetUrl) ||
            (sidecar.bytes > 0 && filePath != null &&
                runCatching { File(filePath).length() == sidecar.bytes }.getOrDefault(false))
        if (!matches) return null
        val initialDesc = runCatching {
            persistenceJson.decodeFromString<com.lastwave.app.data.plugin.SegmentedStreamDescriptor>(
                sidecar.descriptorJson,
            )
        }.getOrNull()
        val drm = initialDesc?.drm ?: return null
        val readyDesc = initialDesc.copy(drm = drm.copy(keySetIdB64 = sidecar.keySetIdB64, licenseUrl = sidecar.licenseUrl))
        val finalDesc = if (System.currentTimeMillis() > sidecar.licenseExpiresAtMs) {
            val renewed = withTimeoutOrNull(OFFLINE_LICENSE_RENEW_TIMEOUT_MS) {
                offlineLicense.renew(readyDesc, sidecar.keySetIdB64)
            } ?: return null
            val updated = readyDesc.copy(
                drm = readyDesc.drm?.copy(keySetIdB64 = renewed.keySetIdB64),
            )
            moduleManager.writeOfflineSidecar(
                displayTitle, displayArtist,
                sidecar.copy(
                    keySetIdB64 = renewed.keySetIdB64,
                    licenseExpiresAtMs = renewed.licenseExpiresAtMs,
                    descriptorJson = moduleManager.encodeDescriptor(updated),
                ),
            )
            updated
        } else {
            readyDesc
        }
        var descriptor = finalDesc
        val s = descriptor.stream
        return ResolvedStream(
            url = segBridge.mpdUriForBase(descriptor, targetUrl).toString(),
            mimeType = MimeTypes.APPLICATION_MPD,
            bitrateKbps = s.bandwidth.takeIf { it > 0 }?.div(1000),
            audioCodec = segBridge.audioBadge(descriptor),
            cacheKey = "offline:${displayArtist.lowercase()}_${displayTitle.lowercase()}",
            isLossless = !s.codec.equals("opus", ignoreCase = true),
            bitDepth = s.bitDepth?.takeIf { it > 0 },
            samplingRateKHz = s.sampleRate.takeIf { it > 0 }?.div(1000.0),
            // Seed the slider denominator: the MPD timeline alone may take a
            // while to parse, and without this the bar sat dead until then.
            durationMs = descriptor.durationSec.takeIf { it > 0 }?.times(1_000L),
            segmentedDrm = descriptor,
        )
    }

    private fun localCandidateSizeBytes(targetUrl: String): Long? = runCatching {
        when {
            targetUrl.startsWith("content://") ->
                appContext.contentResolver.openFileDescriptor(Uri.parse(targetUrl), "r")
                    ?.use { it.statSize }
                    ?.takeIf { it >= 0L }
            targetUrl.startsWith("file://") ->
                File(Uri.parse(targetUrl).path.orEmpty()).takeIf { it.isFile }?.length()
            targetUrl.startsWith("/") ->
                File(targetUrl).takeIf { it.isFile }?.length()
            else -> null
        }
    }.getOrNull()

    /** Container duration of a local audio file, or 0 when unreadable. */
    private fun localAudioDurationMs(targetUrl: String): Long = runCatching {
        val retriever = android.media.MediaMetadataRetriever()
        try {
            when {
                targetUrl.startsWith("content://") ->
                    retriever.setDataSource(appContext, Uri.parse(targetUrl))
                targetUrl.startsWith("file://") ->
                    retriever.setDataSource(Uri.parse(targetUrl).path.orEmpty())
                else -> retriever.setDataSource(targetUrl)
            }
            retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrDefault(0L)

    /**
     * A downloaded file whose duration differs substantially from the
     * authoritative Spotify/Deezer runtime is a different recording/version
     * (e.g. a 134s "HONEYPIE FUNK" re-upload stored for the 123s HONEY PIE FUNK).
     * Reject it for catalog tracks so streaming/direct ID playback is used
     * instead of silently playing the wrong song from disk.
     */
    private fun localDownloadDurationMismatch(
        track: PlayableTrack,
        measuredMs: Long,
        recordedMs: Long?,
    ): Boolean {
        if (!isNamedTrackForVerification(track)) return false
        val hasCatalogOrigin = !track.spotifyId.isNullOrBlank() ||
            !track.isrc.isNullOrBlank() ||
            !track.previewUrl.isNullOrBlank()
        if (!hasCatalogOrigin) return false
        val expectedMs = track.durationMs?.takeIf { it > 5_000L }
            ?: findKnownDuration(track)?.takeIf { it > 5_000L }
            ?: return false
        val actualMs = measuredMs.takeIf { it > 0L }
            ?: recordedMs?.takeIf { it > 0L }
            ?: return false
        val toleranceMs = maxOf(4_000L, (expectedMs * 0.05).toLong())
        val mismatch = kotlin.math.abs(actualMs - expectedMs) > toleranceMs
        if (mismatch) healMismatchedLocalDownload(track)
        return mismatch
    }

    /**
     * A wrong downloaded file (e.g. the old 134s "HONEYPIE FUNK" stored for
     * HONEY PIE FUNK) should not stay in Downloads forever. Remove it as soon
     * as playback proves the mismatch, and automatically re-download the
     * correct version using the track's exact video identity (unless the
     * system Data Saver is active).
     */
    private fun healMismatchedLocalDownload(track: PlayableTrack) {
        val key = "${track.title.trim().lowercase()}|${track.artist.trim().lowercase()}"
        if (!downloadRepairsInFlight.add(key)) return
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                val manager = downloadManager.get()
                val removed = manager.removeDownloadedTrack(track.title, track.artist)
                val redownload = networkMonitor.isCurrentlyConnected() &&
                    !networkMonitor.isSystemDataSaverEnabled()
                com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                    category = "PLAYBACK",
                    action = "download_repair",
                    expected = "local download matches '${track.title}' by '${track.artist}'",
                    actual = "removed=$removed redownload=$redownload",
                    target = "$track.title - $track.artist",
                    result = "repaired",
                )
                if (redownload) {
                    manager.downloadTrack(
                        title = track.title,
                        artist = track.artist,
                        album = track.album,
                        artworkUrl = track.artworkUrl,
                        videoId = track.videoId?.takeIf { it.isNotBlank() },
                        durationMs = track.durationMs?.takeIf { it > 5_000L },
                    )
                }
            }.onFailure { error ->
                android.util.Log.w("MusicPlayer", "Failed to repair mismatched download for '${track.title}'", error)
            }
        }
    }

    private suspend fun resolveLocalDownloadedAudioStream(
        track: PlayableTrack,
        deepScan: Boolean = true,
    ): ResolvedStream? {
        val title = track.title.trim()
        val artist = track.artist.trim()

        // 1. If track already carries a playbackUrl (e.g. from Downloads screen), check it first
        track.playbackUrl?.takeIf(String::isNotBlank)?.let { preUrl ->
            val resolved = checkAndBuildLocalStream(
                targetUrl = preUrl,
                displayTitle = title,
                displayArtist = artist,
                fallbackMime = track.playbackMimeType,
                knownDurationMs = track.durationMs ?: findKnownDuration(track),
            )
            if (resolved != null) return resolved
        }

        if (title.isBlank()) return null

        val cleanTitle = cleanTrackTitle(title)
        val cleanArtist = cleanTrackArtist(artist)
        val downloadFolder = runCatching {
            com.lastwave.app.data.local.sanitizeDownloadFolderName(settingsPreferences.settings.first().downloadFolder)
        }.getOrDefault(com.lastwave.app.data.local.DEFAULT_DOWNLOAD_FOLDER)
        val downloadDirs = listOf(
            downloadFolder,
            com.lastwave.app.data.local.DEFAULT_DOWNLOAD_FOLDER,
            com.lastwave.app.data.local.LEGACY_DOWNLOAD_FOLDER,
        )
            .distinct()
            .map { File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), it) }
        val appMusicDir = appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)

        // 1b. Fast direct lookup in the known organized folders. This is much
        // cheaper than walking the whole Music tree and catches files whose
        // Room path is a stale content:// URI or has not been indexed yet.
        val directExtensions = listOf("opus", "m4a", "flac", "mp3", "ogg", "webm", "wav")
        val directBases = listOf(
            "$artist - $title",
            "$cleanArtist - $cleanTitle",
            "$artist - $cleanTitle",
            title,
            cleanTitle,
        ).map(::sanitizeFilename).distinct()
        val expectedDurationMs = track.durationMs ?: 0L
        for (dir in downloadDirs) {
            for (base in directBases) {
                for (extension in directExtensions) {
                    val name = "$base.$extension"
                    for (file in listOf(File(File(dir, "track"), name), File(dir, name))) {
                        if (!file.isFile) continue
                        val measuredMs = localAudioDurationMs(file.absolutePath)
                        if (expectedDurationMs > 5_000L && measuredMs > 0L &&
                            expectedDurationMs - measuredMs > 2_500L
                        ) {
                            android.util.Log.w(
                                "MusicPlayer",
                                "Skipping short direct download '${file.name}': " +
                                    "$measuredMs of $expectedDurationMs ms",
                            )
                            continue
                        }
                        if (localDownloadDurationMismatch(track, measuredMs, null)) {
                            android.util.Log.w(
                                "MusicPlayer",
                                "Skipping mismatched direct download '${file.name}': " +
                                    "$measuredMs ms vs catalog ${track.durationMs} ms",
                            )
                            continue
                        }
                        val resolved = checkAndBuildLocalStream(
                            targetUrl = file.absolutePath,
                            displayTitle = title,
                            displayArtist = artist,
                            fallbackMime = track.playbackMimeType,
                            knownDurationMs = measuredMs.takeIf { it > 0L } ?: expectedDurationMs,
                        )
                        if (resolved != null) {
                            android.util.Log.i(
                                "MusicPlayer",
                                "[LOCAL DOWNLOAD] using ${file.absolutePath}",
                            )
                            return resolved
                        }
                    }
                }
            }
        }

        // 2. Query Room database with multiple fallbacks
        val dao = runCatching { downloadedTrackDao.get() }.getOrNull()
        var downloaded: DownloadedTrackEntity? = null
        if (dao != null) {
            val key = "${artist.lowercase()}_${title.lowercase()}"
            val cleanKey = "${cleanArtist.lowercase()}_${cleanTitle.lowercase()}"
            downloaded = runCatching {
                dao.findByTrackKey(key)
                    ?: dao.findByTitleAndArtist(title, artist)
                    ?: (if (cleanKey != key) dao.findByTrackKey(cleanKey) else null)
                    ?: (if (cleanTitle != title || cleanArtist != artist) dao.findByTitleAndArtist(cleanTitle, cleanArtist) else null)
                    // A metadata mismatch must not turn a downloaded song into
                    // a stream. The Room list only contains download rows, so
                    // always try the fuzzy scan off-main; only the filesystem
                    // walk below stays gated by deepScan.
                    ?: dao.getAllList().firstOrNull { entity ->
                        val eTitle = entity.title.trim()
                        val eArtist = entity.artist.trim()
                        val titleMatches = eTitle.equals(title, ignoreCase = true) ||
                            normalizeMatchText(cleanTrackTitle(eTitle)) == normalizeMatchText(cleanTitle) ||
                            normalizeMatchText(eTitle) == normalizeMatchText(title)
                        val artistMatches = eArtist.equals(artist, ignoreCase = true) ||
                            normalizeMatchText(cleanTrackArtist(eArtist)) ==
                            normalizeMatchText(cleanArtist) ||
                            eArtist.contains(cleanArtist, ignoreCase = true) ||
                            cleanArtist.contains(eArtist, ignoreCase = true)
                        titleMatches && artistMatches
                    }
            }.getOrNull()
        }

        // 3. If entity found in DB, check its mediaStoreUri and filePath
        if (downloaded != null) {
            val candidates = mutableListOf<String>()
            downloaded.mediaStoreUri?.takeIf(String::isNotBlank)?.let { candidates.add(it) }
            downloaded.filePath.takeIf(String::isNotBlank)?.let { if (!candidates.contains(it)) candidates.add(it) }

            for (candidate in candidates) {
                // A file shorter than the row we wrote is a truncated download
                // (interrupted copy, storage repair, external edit). Never let
                // it play: it would stop the song seconds early and then the
                // queue would advance. Skip to the next candidate or stream it.
                if (downloaded.fileSizeBytes > 0L) {
                    val actualBytes = localCandidateSizeBytes(candidate)
                    if (actualBytes != null && actualBytes > 0L &&
                        actualBytes < downloaded.fileSizeBytes - 64L * 1024L
                    ) {
                        android.util.Log.w(
                            "MusicPlayer",
                            "Skipping truncated download for '${downloaded.title}': " +
                                "$actualBytes of ${downloaded.fileSizeBytes} bytes",
                        )
                        continue
                    }
                }
                // A payload can be byte-complete and still carry a short
                // container. Compare the real encoded duration with the row
                // before trusting it for offline playback.
                val hasCatalogOrigin = !track.spotifyId.isNullOrBlank() ||
                    !track.isrc.isNullOrBlank() ||
                    !track.previewUrl.isNullOrBlank()
                val shouldMeasure = downloaded.durationMs > 5_000L ||
                    (hasCatalogOrigin && (track.durationMs ?: 0L) > 5_000L)
                val measuredMs = if (shouldMeasure) localAudioDurationMs(candidate) else 0L
                if (downloaded.durationMs > 5_000L && measuredMs > 0L && downloaded.durationMs - measuredMs > 2_500L) {
                    android.util.Log.w(
                        "MusicPlayer",
                        "Skipping short download for '${downloaded.title}': " +
                            "$measuredMs of ${downloaded.durationMs} ms",
                    )
                    continue
                }
                if (localDownloadDurationMismatch(track, measuredMs, downloaded.durationMs)) {
                    android.util.Log.w(
                        "MusicPlayer",
                        "Skipping mismatched download for '${downloaded.title}': " +
                            "$measuredMs ms (recorded ${downloaded.durationMs} ms) vs catalog ${track.durationMs} ms",
                    )
                    continue
                }
                val resolved = checkAndBuildLocalStream(
                    targetUrl = candidate,
                    displayTitle = downloaded.title,
                    displayArtist = downloaded.artist,
                    badge = downloaded.formatBadge,
                    isLosslessTrack = downloaded.isLossless,
                    knownBitrate = downloaded.bitrateKbps,
                    knownDurationMs = downloaded.durationMs.takeIf { it > 0L },
                )
                if (resolved != null) {
                    if (candidate != downloaded.filePath && candidate.startsWith("/")) {
                        runCatching { dao?.insert(downloaded.copy(filePath = candidate)) }
                    }
                    return resolved
                }
            }
            if (deepScan) {
                val file = findDownloadFileByName(downloadDirs, File(downloaded.filePath).name)
                val moved = file?.absolutePath?.takeUnless(candidates::contains)?.let { path ->
                    if (localDownloadDurationMismatch(track, localAudioDurationMs(path), downloaded.durationMs)) {
                        android.util.Log.w(
                            "MusicPlayer",
                            "Skipping mismatched moved download for '${downloaded.title}': " +
                                "${localAudioDurationMs(path)} ms vs catalog ${track.durationMs} ms",
                        )
                        null
                    } else {
                        checkAndBuildLocalStream(
                            targetUrl = path,
                            displayTitle = downloaded.title,
                            displayArtist = downloaded.artist,
                            badge = downloaded.formatBadge,
                            isLosslessTrack = downloaded.isLossless,
                            knownBitrate = downloaded.bitrateKbps,
                            knownDurationMs = downloaded.durationMs.takeIf { it > 0L },
                        )
                    }
                }
                if (moved != null && file != null) {
                    runCatching { dao?.insert(downloaded.copy(filePath = file.absolutePath)) }
                    return moved
                }
            }
        }

        // Startup skips the directory walk. A Music/ tree of thousands of
        // files was blocking playback even when the YouTube URL was cached.
        if (!deepScan) return null

        // 4. Fallback: Search physical download directories (Music/<folder> + legacy Music/LastWave)
        val candidateExtensions = listOf("flac", "m4a", "mp3", "opus", "ogg", "webm", "wav")
        val candidateBases = listOf(
            "$artist - $title",
            "$cleanArtist - $cleanTitle",
            "$artist - $cleanTitle",
            title,
            cleanTitle,
        ).map { sanitizeFilename(it) }.distinct()

        val searchDirs = (downloadDirs.filter { it.exists() } + listOfNotNull(appMusicDir?.takeIf { it.exists() })).distinctBy { it.absolutePath }
        // Index each dir once (organized subfolders can hold many files).
        val indexedByName = mutableMapOf<String, File>()
        val scanContext = currentCoroutineContext()
        for (dir in searchDirs) {
            dir.walkTopDown().maxDepth(6).forEach { f ->
                scanContext.ensureActive()
                if (f.isFile && f.length() > 0) indexedByName.getOrPut(f.name) { f }
            }
        }
        for (base in candidateBases) {
            for (ext in candidateExtensions) {
                val candidateFile = indexedByName["$base.$ext"] ?: continue
                if (localDownloadDurationMismatch(track, localAudioDurationMs(candidateFile.absolutePath), null)) {
                    android.util.Log.w(
                        "MusicPlayer",
                        "Skipping mismatched disk download '${candidateFile.name}' for '${track.title}'",
                    )
                    continue
                }
                val resolved = checkAndBuildLocalStream(
                    targetUrl = candidateFile.absolutePath,
                    displayTitle = title,
                    displayArtist = artist,
                    knownDurationMs = track.durationMs ?: findKnownDuration(track),
                )
                if (resolved != null) {
                    runCatching {
                        dao?.insert(
                            DownloadedTrackEntity(
                                trackKey = "${cleanArtist.lowercase()}_${cleanTitle.lowercase()}",
                                title = title,
                                artist = artist,
                                album = track.album.orEmpty(),
                                artworkUrl = track.artworkUrl,
                                filePath = candidateFile.absolutePath,
                                fileSizeBytes = candidateFile.length(),
                                formatBadge = ext.uppercase(),
                                isLossless = ext.equals("flac", ignoreCase = true),
                                downloadedAtMillis = candidateFile.lastModified(),
                            )
                        )
                    }
                    return resolved
                }
            }
        }

        return null
    }

    /** Finds a file by name under the given roots (top level first, then
     *  organized subfolders). Null when missing or empty. */
    private suspend fun findDownloadFileByName(dirs: List<File>, fileName: String): File? {
        if (fileName.isBlank()) return null
        for (dir in dirs) {
            if (!dir.exists()) continue
            val direct = File(dir, fileName)
            if (direct.exists() && direct.length() > 0) return direct
            val nested = runCatching {
                dir.walkTopDown().maxDepth(6)
                    .firstOrNull { it.isFile && it.name == fileName && it.length() > 0 }
            }.getOrNull()
            if (nested != null) return nested
        }
        return null
    }

    /**
     * How long the lossless / provider-module branch may run before playback
     * falls back to YouTube.
     */
    internal enum class LosslessBudget {
        /**
         * Interactive playback: give up quickly so the user hears *something*.
         * The module chain is several round trips (up to four searches plus a
         * stream fetch per quality tier), so this regularly expires on slow
         * links â€” which is the right trade when a track is already playing.
         */
        Interactive,
        Disabled,
    }

    private suspend fun resolveTrackAudioStream(
        track: PlayableTrack,
        videoId: String?,
        allowLossless: Boolean = true,
        excludedLosslessUrls: Set<String> = emptySet(),
        allowLocalDownloads: Boolean = true,
        losslessBudget: LosslessBudget = LosslessBudget.Interactive,
        claimPlayback: Boolean = true,
        playlistId: String? = null,
    ): ResolvedStream = withContext(Dispatchers.IO) {
        // Use the live cached playback settings snapshot directly instead of suspending on
        // DataStore .first() on every single track resolution.
        val miscSnapshot = latestPlaybackSettings
        val requestedQuality = selectedStreamingQuality(miscSnapshot)
        val effectivePlaylistId = playlistId ?: _state.value.sourcePlaylistId
        // The override layer (manual source / explicit preference / clean id)
        // is part of the request identity: two playlists can resolve the same
        // song differently (one clean-only, one explicit).
        val overrideSignature = run {
            val o = effectiveOverrideFor(track, effectivePlaylistId)
            listOf(
                o.explicitPreference?.id, o.cleanVideoId, o.preferredAudioVideoId,
                o.preferredAudioUrl, o.preferredAudioMime,
            )
        }
        val identityKey = track.playbackIdentity()?.cacheKey
            ?: track.internalTrackId?.takeIf { it.isNotBlank() }
            ?: videoId?.takeIf { it.isNotBlank() }
            ?: track.mediaIdKey()
        val key = listOf(
            identityKey,
            videoId,
            track.title.trim().lowercase(),
            track.artist.trim().lowercase(),
            allowLossless,
            excludedLosslessUrls,
            allowLocalDownloads,
            losslessBudget,
            claimPlayback,
            requestedQuality,
            effectivePlaylistId.orEmpty(),
            overrideSignature,
        )
        val now = SystemClock.elapsedRealtime()
        resolutionRequests.entries.removeIf { now - it.value.first > 60_000L }
        if (resolutionRequests.size >= 64) {
            resolutionRequests.entries.removeIf { it.value.second.isCompleted }
        }
        val request = resolutionRequests.computeIfAbsent(key) {
            now to applicationScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                resolveRemoteTrackAudioStream(
                    rawTrack = track,
                    videoId = videoId,
                    allowLocalDownloads = allowLocalDownloads,
                    allowLossless = allowLossless,
                    excludedLosslessUrls = excludedLosslessUrls,
                    losslessBudget = losslessBudget,
                    claimPlayback = claimPlayback,
                    miscSnapshot = miscSnapshot,
                    requestedQuality = requestedQuality,
                    playlistId = effectivePlaylistId,
                )
            }
        }
        try {
            request.second.await().also { stream ->
                if (stream.isExpired()) throw java.io.IOException("Prepared stream expired")
                // "If I can play it, I can download it": remember the exact
                // source that just worked so a download can reuse the video id
                // or direct provider URL instead of re-searching from scratch.
                val current = _state.value.current
                val forCurrentPlayback = claimPlayback || (current != null &&
                    current.title.equals(track.title, ignoreCase = true) &&
                    current.artist.equals(track.artist, ignoreCase = true))
                // Segmented DASH/DRM manifests are not plain downloadable files.
                val downloadableDirect = stream.segmentedDrm == null &&
                    !stream.url.substringBefore('?').endsWith(".mpd", ignoreCase = true) &&
                    !stream.mimeType.contains("dash", ignoreCase = true) &&
                    !stream.cacheKey.contains("_mpd")
                if (forCurrentPlayback && !stream.cacheKey.startsWith("local:") &&
                    !stream.cacheKey.startsWith("offline:") &&
                    (stream.youtubeCandidate != null || downloadableDirect)
                ) {
                    runCatching {
                        com.lastwave.app.data.download.PlaybackSourceMemory.record(
                            title = track.title,
                            artist = track.artist,
                            url = stream.url,
                            mimeType = stream.mimeType,
                            bitrateKbps = stream.bitrateKbps,
                            audioCodec = stream.audioCodec,
                            youtubeVideoId = stream.youtubeCandidate?.videoId,
                            losslessFormatId = stream.qualityTier,
                            isHls = stream.mimeType.contains("mpegurl", ignoreCase = true) ||
                                stream.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true),
                            requestHeaders = buildMap {
                                putAll(stream.requestHeaders)
                                stream.userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
                            },
                            expiresAtEpochMs = stream.expiresAtEpochMs,
                        )
                    }
                }
            }
        } catch (error: Exception) {
            if (error !is CancellationException || request.second.isCancelled) {
                resolutionRequests.remove(key, request)
            }
            throw error
        }
    }

    /**
     * Opens a progressive provider URL the way playback will before it may win
     * a cold start, so an HTTP 5xx or an HTML error page loses to the fallback
     * instead of failing inside ExoPlayer. The ranged read is drained so the
     * pooled connection can be reused by the player's own open.
     */
    private suspend fun isProviderReadyForStartup(
        stream: ResolvedStream,
        timeoutMs: Long = STARTUP_PROVIDER_PROBE_MS,
    ): Boolean {
        if (stream.segmentedDrm != null || !stream.mimeType.startsWith("audio/")) return false
        if (stream.isExpired()) return false
        if (mediaCache.isCached(stream.cacheKey, 0L, STARTUP_PROBE_BYTES)) return true
        val uri = Uri.parse(stream.url)
        if (uri.scheme != "http" && uri.scheme != "https") return false
        val request = runCatching {
            okhttp3.Request.Builder().url(stream.url)
                .apply { mediaRequestHeaders(stream).forEach { (name, value) -> header(name, value) } }
                .header("Range", "bytes=0-${STARTUP_PROBE_BYTES - 1}")
                .build()
        }.getOrNull() ?: return false
        val startedAt = SystemClock.elapsedRealtime()
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val call = mediaHttpClient.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        android.util.Log.i("MusicPlayer", "[STARTUP SOURCE] provider probe failed: ${e.javaClass.simpleName}")
                        continuation.resume(false)
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        val readable = response.use {
                            val type = it.body?.contentType()
                            it.isSuccessful && type?.type != "text" && type?.subtype != "json" &&
                                runCatching {
                                    val source = it.body?.source() ?: return@runCatching false
                                    source.request(1L).also { ok ->
                                        if (ok) source.request(STARTUP_PROBE_BYTES)
                                    }
                                }.getOrDefault(false)
                        }
                        android.util.Log.i(
                            "MusicPlayer",
                            "[STARTUP SOURCE] provider probe http=${response.code} readable=$readable " +
                                "ms=${SystemClock.elapsedRealtime() - startedAt}",
                        )
                        continuation.resume(readable)
                    }
                })
            }
        } ?: false.also {
            android.util.Log.i("MusicPlayer", "[STARTUP SOURCE] provider probe timed out after ${timeoutMs}ms")
        }
    }

    private suspend fun resolveRemoteTrackAudioStream(
        rawTrack: PlayableTrack,
        videoId: String?,
        allowLocalDownloads: Boolean,
        allowLossless: Boolean,
        excludedLosslessUrls: Set<String>,
        losslessBudget: LosslessBudget,
        claimPlayback: Boolean,
        miscSnapshot: MiscSettings,
        requestedQuality: Int,
        playlistId: String? = null,
    ): ResolvedStream = coroutineScope {
        val effectivePlaylistId = playlistId ?: _state.value.sourcePlaylistId
        val effectiveOverride = effectiveOverrideFor(rawTrack, effectivePlaylistId)
        // 0. A manually chosen audio source is the user's explicit pick and
        // beats downloads, lossless providers and clean auto-detection.
        effectiveOverride.preferredAudioUrl
            ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?.let { directUrl ->
                val mime = effectiveOverride.preferredAudioMime
                    ?.takeIf { it.startsWith("audio/", true) || it.equals("application/x-mpegURL", true) || it.equals("application/vnd.apple.mpegurl", true) }
                    ?: guessAudioMimeType(directUrl)
                return@coroutineScope ResolvedStream(
                    url = directUrl,
                    mimeType = mime,
                    bitrateKbps = if (mime.contains("mpeg", true) && !mime.contains("mpegurl", true)) 320 else null,
                    audioCodec = when {
                        mime.contains("mpegurl", true) -> "HLS"
                        mime.contains("mpeg", true) -> "MP3"
                        mime.contains("mp4", true) || mime.contains("aac", true) -> "AAC"
                        else -> null
                    },
                    cacheKey = "manual:" + Integer.toHexString(directUrl.hashCode()),
                    isLossless = false,
                    samplingRateKHz = 44.1,
                    durationMs = rawTrack.durationMs,
                    expiresAtEpochMs = Long.MAX_VALUE,
                )
            }
        val manualVideoId = effectiveOverride.preferredAudioVideoId?.takeIf { it.isNotBlank() }
        // 0b. Explicit/clean preference applies to EVERY resolution path (queue
        // start, auto-advance, loader, row taps), not just manual row taps.
        // A manual video pick wins over clean auto-detection.
        val track = if (manualVideoId != null) rawTrack else {
            // allowCleanSearch is always on here: ExoPlayer's auto-advance loader
            // and preloads resolve with claimPlayback=false, and they must honour
            // "Prefer clean" too. A found clean id is pinned immediately so the
            // search runs once per song.
            resolveExplicitVersion(rawTrack, effectivePlaylistId, allowCleanSearch = true)
                ?: throw java.io.IOException("No clean version found for \"${rawTrack.title}\"")
        }
        val effectiveVideoId = when {
            manualVideoId != null -> manualVideoId
            track !== rawTrack -> track.videoId
            else -> videoId
        }
        val trustedVideoId = manualVideoId
        // A downloaded copy always wins, even when the track also carries a
        // remote playbackUrl (provider/module tracks). Checking the URL first
        // used to hand a stale remote stream to ExoPlayer before the download
        // was consulted, so a downloaded song could still start over the
        // network and stall when Wi-Fi dropped.
        // Exception: when this play resolved to a DIFFERENT (clean) upload than
        // the row's explicit videoId, download rows match by title/artist and
        // would hand back the explicit local file — skip them so "Prefer clean"
        // is honoured even when the explicit copy was downloaded.
        val cleanReplacedExplicit = rawTrack.isExplicit &&
            !track.videoId.isNullOrBlank() && track.videoId != rawTrack.videoId
        if (allowLocalDownloads && !cleanReplacedExplicit) {
            resolveLocalDownloadedAudioStream(track, deepScan = false)?.let { local ->
                if (claimPlayback) {
                    PlaybackStartupLog.sourceSelected(
                        "local-download",
                        "key=${local.cacheKey.substringBefore(':')}",
                    )
                }
                return@coroutineScope local
            }
        }
        // Audius and similar providers hand the player a complete remote
        // audio file. Play it directly instead of trying to rematch it to
        // YouTube (which has no identity for this track).
        track.playbackUrl?.takeIf {
            (it.startsWith("http://") || it.startsWith("https://")) &&
                requestedQuality != LosslessMusicApi.QUALITY_DATA_SAVER
        }?.let { directUrl ->
            val mime = track.playbackMimeType
                ?.takeIf { it.startsWith("audio/", ignoreCase = true) }
                ?: "audio/mpeg"
            return@coroutineScope ResolvedStream(
                url = directUrl,
                mimeType = mime,
                bitrateKbps = if (mime.contains("mpeg", ignoreCase = true)) 320 else null,
                audioCodec = if (mime.contains("mpeg", ignoreCase = true)) "MP3" else null,
                cacheKey = "remote:$directUrl",
                isLossless = false,
                samplingRateKHz = 44.1,
                durationMs = track.durationMs,
                expiresAtEpochMs = System.currentTimeMillis() + 2 * 60 * 60 * 1000L,
            )
        }
        val wantProvider = allowLossless && miscSnapshot.preferLosslessStreaming &&
            requestedQuality != LosslessMusicApi.QUALITY_YOUTUBE &&
            losslessBudget != LosslessBudget.Disabled
        PlaybackStartupLog.cacheLookupStart()
        val prepared = findPreparedStreamFor(track, effectiveVideoId, bypassLossless = !wantProvider, requestedQuality)
            ?.takeIf { it.url !in excludedLosslessUrls }
            ?.takeIf {
                val isLocal = it.cacheKey.startsWith("local:") || it.cacheKey.startsWith("offline:")
                allowLocalDownloads || !isLocal
            }
        PlaybackStartupLog.cacheLookupEnd(hit = prepared != null)
        if (prepared != null && !prepared.isExpired() && (
                (prepared.youtubeCandidate == null && !prepared.cacheKey.startsWith("lossless:")) ||
                (!wantProvider && prepared.youtubeCandidate != null)
            )
        ) {
            if (claimPlayback) PlaybackStartupLog.sourceSelected("prepared", "key=${prepared.cacheKey.substringBefore(':')}")
            return@coroutineScope prepared
        }

        val generation = playRequestGeneration.get()
        // The selected track can keep resolving its preferred tier after first audio.
        // A loader resolving a future queue item must never replace the active track's upgrade.
        val currentForPromote = _state.value.current
        val canPromote = claimPlayback && currentForPromote != null && (
            currentForPromote.mediaIdKey() == track.mediaIdKey() ||
                (currentForPromote.title == track.title && currentForPromote.artist == track.artist)
            )
        val preparedProvider = prepared?.takeIf { it.youtubeCandidate == null }
        if (preparedProvider != null && !preparedProvider.isExpired() &&
            isStreamAllowedForQuality(preparedProvider, requestedQuality, miscSnapshot)
        ) {
            if (claimPlayback) {
                PlaybackStartupLog.sourceSelected(
                    "prepared-provider",
                    "tier=${streamQualityTier(preparedProvider)} codec=${preparedProvider.audioCodec} kbps=${preparedProvider.bitrateKbps} requested=$requestedQuality",
                )
            }
            return@coroutineScope preparedProvider
        }
        val addonMatched = AddonTrackMatched()
        val provider = if (wantProvider && !losslessMusicApi.isCoolingDown) {
            val resolveScope = if (canPromote) applicationScope else this
            resolveScope.async(Dispatchers.IO + addonMatched, start = CoroutineStart.LAZY) {
                try {
                    resolveLosslessTrackAudioStream(
                        track = track,
                        misc = miscSnapshot,
                        excludedLosslessUrls = excludedLosslessUrls,
                        expectedDurationSeconds = trustedExpectedDurationSeconds(track),
                        requestedQuality = requestedQuality,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            }.also {
                if (canPromote && generation == playRequestGeneration.get()) activeUpgradeDeferred = it
                it.start()
            }
        } else null

        // Give best-quality provider a crisp 250ms head-start in Fast Start mode
        // (up to 450-900ms in Best Quality First). If best quality answers within
        // that window, play it immediately at 0:00; otherwise start the fastest
        // playable stream right now and let activeUpgradeDeferred smoothly promote
        // upward ONCE when best quality finishes resolving.
        val startDirect = miscSnapshot.hiResStart == HiResStart.DIRECT
        val startedAtMs = SystemClock.elapsedRealtime()
        suspend fun awaitProviderUntil(deadlineMs: Long): ResolvedStream? =
            withTimeoutOrNull((deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)) { provider?.await() }
        fun probeTimeoutMs(): Long = if (startDirect) {
            (startedAtMs + BEST_QUALITY_RESOLVING_WAIT_MS - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        } else {
            STARTUP_PROVIDER_PROBE_MS
        }
        suspend fun awaitProvider(headStartOnly: Boolean = false): ResolvedStream? = try {
            when {
                headStartOnly -> awaitProviderUntil(startedAtMs + BEST_QUALITY_HEADSTART_MS)
                !startDirect -> awaitProviderUntil(startedAtMs + STARTUP_PROVIDER_RESOLVE_MS)
                else -> awaitProviderUntil(startedAtMs + BEST_QUALITY_WAIT_MS)
                    ?: if (addonMatched.matched) awaitProviderUntil(startedAtMs + BEST_QUALITY_RESOLVING_WAIT_MS) else null
            }
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }

        // The selected track's fallback outlives a provider win for a short
        // while: if the provider URL dies on open, the retry finds YouTube in
        // the resolver caches instead of starting a cold lookup.
        val fallbackScope = if (canPromote) applicationScope else this
        val fallback = fallbackScope.async(Dispatchers.IO) {
            try {
                val cached = prepared?.takeIf { it.youtubeCandidate != null }
                val stream = if (cached != null && vpnYoutubeLoginRequiredExceptionOrNull() == null) {
                    cached
                } else {
                    kotlinx.coroutines.withTimeout(STARTUP_FALLBACK_KEEPALIVE_MS) {
                        resolveYoutubeTrackAudioStream(
                            track,
                            effectiveVideoId,
                            claimPlayback,
                            requestedQuality,
                            trustedVideoId = trustedVideoId,
                        )
                    }
                }
                Result.success(stream)
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                Result.failure(java.io.IOException("Timed out resolving fallback audio", error))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // A manually pinned YouTube video that fails must surface the
                // failure instead of silently playing some other source.
                if (trustedVideoId != null) return@async Result.failure(error)
                // Backup sources for songs YouTube can't identify or refuses:
                // Audius (complete progressive MP3) and SoundCloud (clean-marked
                // uploads / underground edits) need no videoId at all.
                val audius = try {
                    withTimeoutOrNull(4_000L) {
                        audiusApi.findBest(track.title, track.artist, track.durationMs)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
                if (audius != null && audius.streamUrl.isNotBlank()) {
                    return@async Result.success(
                        ResolvedStream(
                            url = audius.streamUrl,
                            mimeType = "audio/mpeg",
                            bitrateKbps = 320,
                            audioCodec = "MP3",
                            cacheKey = "remote:${audius.streamUrl}",
                            isLossless = false,
                            samplingRateKHz = 44.1,
                            durationMs = audius.durationMs ?: track.durationMs,
                            expiresAtEpochMs = System.currentTimeMillis() + 2 * 60 * 60 * 1000L,
                        ),
                    )
                }
                val soundCloud = try {
                    withTimeoutOrNull(5_000L) {
                        soundCloudApi.findBest(track.title, track.artist, track.durationMs)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
                if (soundCloud != null && soundCloud.streamUrl.isNotBlank()) {
                    val scMime = if (soundCloud.isHls) "application/x-mpegURL" else soundCloud.mimeType.ifBlank { "audio/mpeg" }
                    return@async Result.success(
                        ResolvedStream(
                            url = soundCloud.streamUrl,
                            mimeType = scMime,
                            bitrateKbps = soundCloud.bitrateKbps.takeIf { it > 0 },
                            audioCodec = when {
                                scMime.contains("mpegurl", true) -> "HLS"
                                scMime.contains("mp4", true) || scMime.contains("aac", true) -> "AAC"
                                else -> "MP3"
                            },
                            cacheKey = "soundcloud:${soundCloud.id}",
                            requestHeaders = mapOf("Referer" to "https://soundcloud.com/"),
                            isLossless = false,
                            samplingRateKHz = 44.1,
                            durationMs = soundCloud.durationMs.takeIf { it > 0L } ?: track.durationMs,
                            expiresAtEpochMs = System.currentTimeMillis() + 2 * 60 * 60 * 1000L,
                        ),
                    )
                }
                val preferLossless = requestedQuality == LosslessMusicApi.QUALITY_MAX_HI_RES ||
                    requestedQuality == LosslessMusicApi.QUALITY_HI_RES_96 ||
                    requestedQuality == LosslessMusicApi.QUALITY_CD_LOSSLESS
                // Open catalogs: Jamendo (full MP3/OGG + often true FLAC) and the
                // Internet Archive (live/classical/public-domain, often FLAC).
                val jamendo = try {
                    withTimeoutOrNull(5_000L) {
                        jamendoApi.findBest(track.title, track.artist, track.durationMs, preferLossless)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
                if (jamendo != null && jamendo.url.isNotBlank()) {
                    return@async Result.success(
                        ResolvedStream(
                            url = jamendo.url,
                            mimeType = jamendo.mimeType,
                            bitrateKbps = jamendo.bitrateKbps,
                            audioCodec = jamendo.codec,
                            cacheKey = "jamendo:${jamendo.id}",
                            qualityTier = if (jamendo.isLossless) LosslessMusicApi.QUALITY_CD_LOSSLESS else null,
                            isLossless = jamendo.isLossless,
                            bitDepth = if (jamendo.isLossless) 16 else null,
                            samplingRateKHz = 44.1,
                            durationMs = jamendo.durationMs.takeIf { it > 0L } ?: track.durationMs,
                            expiresAtEpochMs = System.currentTimeMillis() + 6 * 60 * 60 * 1000L,
                        ),
                    )
                }
                val archive = try {
                    withTimeoutOrNull(6_000L) {
                        internetArchiveApi.findBest(track.title, track.artist, track.durationMs, preferLossless)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
                if (archive != null && archive.url.isNotBlank()) {
                    return@async Result.success(
                        ResolvedStream(
                            url = archive.url,
                            mimeType = archive.mimeType,
                            bitrateKbps = archive.bitrateKbps,
                            audioCodec = archive.codec,
                            cacheKey = "archive:${archive.identifier}:${archive.fileName}",
                            qualityTier = if (archive.isLossless) LosslessMusicApi.QUALITY_CD_LOSSLESS else null,
                            isLossless = archive.isLossless,
                            bitDepth = if (archive.isLossless) 16 else null,
                            samplingRateKHz = 44.1,
                            durationMs = archive.durationMs?.takeIf { it > 0L } ?: track.durationMs,
                            expiresAtEpochMs = System.currentTimeMillis() + 6 * 60 * 60 * 1000L,
                        ),
                    )
                }
                Result.failure(error)
            }
        }
        if (canPromote) {
            startupFallbackJob?.cancel()
            startupFallbackJob = fallback
        }
        // DASH/DRM cannot be byte-probed; it needs a full player prepare.
        fun isManifest(stream: ResolvedStream) = !stream.mimeType.startsWith("audio/") || stream.segmentedDrm != null
        suspend fun playableProvider(acceptManifest: Boolean, headStartOnly: Boolean = false): ResolvedStream? =
            awaitProvider(headStartOnly = headStartOnly)?.takeIf {
                isStreamAllowedForQuality(it, requestedQuality, miscSnapshot) &&
                    (if (isManifest(it)) acceptManifest else isProviderReadyForStartup(it, probeTimeoutMs()))
            }
        // NOTE: Local downloads were already checked via O(1) Room index at line 6867
        // (deepScan = false). NEVER run a FUSE directory walk (deepScan = true) on the
        // playback startup path — walking Music/ stalled every play for 10-30+ seconds!
        //
        // 1) Try best-quality provider within the crisp head-start window (250ms in
        //    Fast Start; 450-900ms in Best Quality First).
        // 2) If not ready by then, immediately race YouTube fallback vs provider so
        //    audio starts instantaneously (even on minimal data), and upgrades ONCE
        //    smoothly within 5-10s if the user's quality setting desires higher quality.
        try {
            (
                (if (provider != null) playableProvider(acceptManifest = true, headStartOnly = !startDirect) else null)
                    ?: racePlaybackCandidates(
                        first = { fallback.await().getOrNull() },
                        second = { if (provider != null) playableProvider(acceptManifest = false, headStartOnly = false) else null },
                    )
                    ?: (if (provider != null) playableProvider(acceptManifest = true, headStartOnly = false) else null)
                    ?: fallback.await().getOrThrow()
            ).also { winner ->
                if (claimPlayback) {
                    val name = when {
                        winner.cacheKey.startsWith("local:") || winner.cacheKey.startsWith("offline:") -> "local"
                        winner.youtubeCandidate != null -> "youtube"
                        else -> "provider"
                    }
                    PlaybackStartupLog.sourceSelected(
                        name,
                        "tier=${streamQualityTier(winner)} codec=${winner.audioCodec} kbps=${winner.bitrateKbps} requested=$requestedQuality",
                    )
                }
            }
        } finally {
            val abandoned = !currentCoroutineContext().isActive
            if (!canPromote || abandoned) {
                fallback.cancel()
                provider?.cancel()
            }
        }
    }

    private fun streamingProfile(misc: MiscSettings, route: NetworkMonitor.ActiveRoute): Int {
        if (misc.autoSourcePriority == com.lastwave.app.data.local.AutoSourcePriority.LOCAL_YT) {
            return LosslessMusicApi.QUALITY_YOUTUBE
        }
        // Honor explicit user quality picks — ONLY derive Wi-Fi tier from output route
        // when the user selected Auto, so Auto-Best Output never downgrades or bounces
        // an explicit Hi-Res / CD Lossless choice down to 320 kbps on phone speakers.
        val baseWifi = if (misc.wifiStreamingQuality == com.lastwave.app.data.local.CELLULAR_QUALITY_AUTO) {
            outputRouteMonitor.activeOutput.value.recommendedQualityTier
        } else {
            misc.wifiStreamingQuality
        }
        val baseCellular = misc.cellularStreamingQuality
        return effectiveLosslessQuality(
            misc,
            StreamingQualityPolicy.profileFor(baseWifi, baseCellular, route.isCellular),
        )
    }

    /** Adaptive streaming is the "Auto" choice on either cellular or Wi-Fi, or automatically on low-data/Data Saver links. */
    private fun isAdaptive(misc: MiscSettings, route: NetworkMonitor.ActiveRoute): Boolean =
        StreamingQualityPolicy.isAdaptive(misc.cellularStreamingQuality, route.isCellular) ||
            (!route.isCellular && misc.wifiStreamingQuality == com.lastwave.app.data.local.CELLULAR_QUALITY_AUTO) ||
            networkMonitor.isLowDataNetwork()

    internal fun selectedStreamingQuality(misc: MiscSettings): Int {
        if (networkMonitor.isSystemDataSaverEnabled()) return LosslessMusicApi.QUALITY_DATA_SAVER
        val route = networkMonitor.activeRoute.value
        val profile = streamingProfile(misc, route)
        if (!isAdaptive(misc, route)) return profile
        return adaptiveTargetFor(route, profile)
            ?: StreamingQualityPolicy.forBandwidth(profile, adaptiveBandwidthKbps(route), currentQuality = null)
    }

    private fun adaptiveTargetFor(route: NetworkMonitor.ActiveRoute, profile: Int): Int? =
        adaptiveTargetQuality?.takeIf { it.network == route.network && it.profile == profile }?.quality

    @MainThread
    private fun resetAdaptiveQuality(clearTrackLocks: Boolean = false) {
        adaptiveTargetQuality = null
        adaptiveController.reset()
        if (clearTrackLocks) {
            qualityDownshiftedMediaIds.clear()
            qualityUpgradedMediaIds.clear()
            failedQualitySwitches.clear()
        }
    }

    @MainThread
    private fun considerAdaptiveNetworkQuality(route: NetworkMonitor.ActiveRoute, routeChanged: Boolean) {
        if (routeChanged) enforceProfileOnUpcoming()
        val network = route.network ?: return
        val settings = latestPlaybackSettings
        if (isAdaptive(settings, route)) {
            val profile = streamingProfile(settings, route)
            // The link estimate only picks a route's starting tier. Lowering the
            // target on every settled estimate pulled a full buffer down a tier
            // with no cooldown; after the start the buffer controller moves it.
            if (adaptiveTargetFor(route, profile) == null) {
                val target = StreamingQualityPolicy.forBandwidth(profile, adaptiveBandwidthKbps(route), currentQuality = null)
                adaptiveTargetQuality = AdaptiveQualityTarget(network, profile, target)
            }
        }
        if (playerDelegate.isInitialized()) {
            val live = player
            maybeAdaptQualityForBuffer(live, live.currentPosition, live.bufferedPosition)
        }
    }

    @MainThread
    private fun maybeAdaptQualityForBuffer(
        live: ExoPlayer,
        positionMs: Long,
        bufferedPositionMs: Long,
    ) {
        if (!live.playWhenReady || isCasting || bitPerfectEnabled || exclusiveUsbOutput.isActive()) return
        // Never trigger adaptive downshifts or new switches while an upgrade or hot-swap is already in flight.
        if (activeUpgradeJob?.isActive == true || hotSwapActive) return
        val route = networkMonitor.activeRoute.value
        val network = route.network ?: return
        val item = live.currentMediaItem ?: return
        val track = item.toPlayableTrack()
        if (track.mediaType != MediaType.SONG || track.isLocalTrack()) return
        val currentStream = item.localConfiguration?.customCacheKey?.let(preparedStreams::get)
            ?: preparedStreams.values.firstOrNull { it.url == item.localConfiguration?.uri?.toString() }
            ?: return
        if (currentStream.cacheKey.startsWith("local:") || currentStream.cacheKey.startsWith("offline:")) return

        val settings = latestPlaybackSettings
        val profile = streamingProfile(settings, route)
        val requestedQuality = selectedStreamingQuality(settings)
        val now = SystemClock.elapsedRealtime()
        fun switchLockKey(quality: Int) = "${item.mediaId}:$quality"
        fun requestQuality(quality: Int) {
            val scheduled = scheduleQualityUpgrade(
                track = track,
                expectedMediaId = item.mediaId,
                generation = playRequestGeneration.get(),
                currentStream = currentStream,
                requestedQualityOverride = quality,
            )
            if (scheduled) {
                adaptiveController.onSwitch(now)
            } else if (now - lastQualityDeferLogMs >= 10_000L) {
                lastQualityDeferLogMs = now
                android.util.Log.i(
                    "MusicPlayer",
                    "[STREAM UPGRADE] switch to $quality deferred: swapLocked=${isStreamSwapLocked(allowLateSwap = true)} " +
                        "transition=${isTransitionRunning()} hotSwap=$hotSwapActive",
                )
            }
        }

        // Over the active ceiling (cellular handoff or a tighter profile):
        // move down ONCE; if that switch already failed for this track+target,
        // stop retrying so we NEVER spin in a 60ms loop.
        if (!isStreamAllowedForQuality(currentStream, requestedQuality, settings)) {
            val lockKey = switchLockKey(requestedQuality)
            if (lockKey in failedQualitySwitches) return
            currentTrackCacheJob?.cancel()
            if (activeUpgradeTargetQuality != requestedQuality || activeUpgradeJob?.isActive != true) {
                enforceProfileOnUpcoming()
                requestQuality(requestedQuality)
            }
            return
        }
        val currentTier = streamQualityTier(currentStream)
        // One promotion per track and target: a track with no better source
        // must not re-run the provider search on every tick or cooldown.
        fun attempted(quality: Int) = activeUpgradeMediaId == item.mediaId && activeUpgradeTargetQuality == quality
        // Only promote mid-song when the user's requested tier is Lossless / Hi-Res / Atmos.
        // If settings are YouTube / Data Saver / 320k and the playing stream is already allowed,
        // stay settled with zero unnecessary codec switching.
        if (!attempted(requestedQuality) && !currentStream.isLossless &&
            requestedQuality >= LosslessMusicApi.QUALITY_CD_LOSSLESS &&
            switchLockKey(requestedQuality) !in failedQualitySwitches &&
            item.mediaId !in qualityUpgradedMediaIds &&
            item.mediaId !in qualityDownshiftedMediaIds &&
            track.mediaIdKey() !in losslessBypassMediaIds &&
            !isSpatialAudioCodec(currentStream.audioCodec) &&
            StreamingQualityPolicy.rank(currentTier) < StreamingQualityPolicy.rank(requestedQuality)
        ) {
            qualityUpgradedMediaIds += item.mediaId
            requestQuality(requestedQuality)
            return
        }
        if (!isAdaptive(settings, route)) return

        val decision = adaptiveController.sample(
            AdaptiveQualityController.Sample(
                nowMs = now,
                positionMs = positionMs,
                bufferedAheadMs = (bufferedPositionMs - positionMs).coerceAtLeast(0L),
                remainingMs = if (live.duration > 0L) live.duration - positionMs else Long.MAX_VALUE,
                isRebuffering = live.playbackState == Player.STATE_BUFFERING,
                isPlaying = live.isPlaying,
                isLoading = live.isLoading,
                currentTier = currentTier,
                profile = profile,
                bandwidthKbps = adaptiveBandwidthKbps(route),
            ),
        )
        if (decision !is AdaptiveQualityController.Decision.Switch) return
        // Prevent ping-ponging up and down on the same track: once a track has
        // stepped down to stop a stall, keep it smooth until the next song.
        if (!decision.downshift && (
                item.mediaId in qualityDownshiftedMediaIds ||
                item.mediaId in qualityUpgradedMediaIds ||
                activeUpgradeJob?.isActive == true ||
                attempted(decision.quality)
            )
        ) return
        if (decision.downshift) {
            qualityDownshiftedMediaIds += item.mediaId
        } else {
            qualityUpgradedMediaIds += item.mediaId
        }
        adaptiveTargetQuality = AdaptiveQualityTarget(network, profile, decision.quality)
        if (decision.downshift) enforceProfileOnUpcoming()
        requestQuality(decision.quality)
    }

    private fun effectiveLosslessQuality(misc: MiscSettings, requestedQuality: Int? = null): Int =
        StreamingQualityPolicy.effective(
            selected = requestedQuality ?: selectedStreamingQuality(misc),
            atmosSupported = isSpatialAudioSupportedOnDevice(),
        )

    private suspend fun resolveLosslessTrackAudioStream(
        track: PlayableTrack,
        misc: MiscSettings,
        excludedLosslessUrls: Set<String> = emptySet(),
        expectedDurationSeconds: Int? = null,
        requestedQuality: Int? = null,
    ): ResolvedStream? {
        val atmosSupported = isSpatialAudioSupportedOnDevice()
        val effectiveQuality = effectiveLosslessQuality(misc, requestedQuality)
        val stream = losslessMusicApi.resolveStream(
            title = track.title,
            artist = track.artist,
            expectedDurationSeconds = expectedDurationSeconds,
            expectedAlbum = track.album,
            preferredQuality = effectiveQuality,
            excludedUrls = excludedLosslessUrls,
        ) ?: if (effectiveQuality == LosslessMusicApi.QUALITY_DOLBY_ATMOS) {
            android.util.Log.i(
                "MusicPlayer",
                "[LOSSLESS] Atmos resolve returned null for '${track.title}'; trying stereo hi-res fallback",
            )
            losslessMusicApi.resolveStream(
                title = track.title,
                artist = track.artist,
                expectedDurationSeconds = expectedDurationSeconds,
                expectedAlbum = track.album,
                preferredQuality = LosslessMusicApi.QUALITY_MAX_HI_RES,
                excludedUrls = excludedLosslessUrls,
            )
        } else {
            null
        } ?: return null

        if (stream.url.isBlank() || stream.url in excludedLosslessUrls) return null
        val losslessCacheKey = "${losslessTrackCachePrefix(track)}${stream.formatId}:${stream.trackId}"
        val beatTrackKey = com.lastwave.app.playback.resolve.BeatMatchVerifier.trackKey(track.title, track.artist)
        val beatRejected = com.lastwave.app.playback.resolve.BeatMatchVerifier.rejectedVideoIdsFor(
            track.previewUrl,
            beatTrackKey,
        )
        if (losslessCacheKey in beatRejected || "lossless:${stream.trackId}" in beatRejected) {
            android.util.Log.i(
                "MusicPlayer",
                "[LOSSLESS] skipping beat-rejected lossless stream '$losslessCacheKey' for '${track.title}'",
            )
            return null
        }
        // 320 kbps and Data Saver are caps, not minimums. Some addons answer a
        // lower-tier request with a higher rendition; reject it so Wi-Fi and
        // cellular profiles never silently exceed the selected quality limit.
        if (effectiveQuality in setOf(LosslessMusicApi.QUALITY_MP3_320, LosslessMusicApi.QUALITY_DATA_SAVER) &&
            stream.formatId != effectiveQuality
        ) {
            android.util.Log.i(
                "MusicPlayer",
                "[LOSSLESS] requested tier $effectiveQuality but addon returned ${stream.formatId}; keeping playback within the selected quality cap",
            )
            return null
        }

        val manifestCodec = LosslessMusicApi.manifestCodecOf(stream.url)?.lowercase()
        val manifestIsLossy = manifestCodec?.let {
            it.contains("opus") || it.contains("mp4a") || it.contains("aac") || it.contains("mp3")
        } == true
        val manifestIsSpatial = manifestCodec?.let {
            it.contains("ec-3") || it.contains("eac3") || it.contains("ac-3") ||
                it.contains("mha1") || it.contains("mhm1")
        } == true
        // Immersive mixes are premium but never bit-exact: exclude them
        // from the lossless flag even though their carrier is not lossy.
        val isLossless = !manifestIsLossy && !manifestIsSpatial &&
            stream.formatId != LosslessMusicApi.QUALITY_DOLBY_ATMOS &&
            stream.formatId != LosslessMusicApi.QUALITY_MP3_320 &&
            stream.formatId != LosslessMusicApi.QUALITY_DATA_SAVER &&
            !stream.mimeType.contains("mp3", ignoreCase = true) &&
            !stream.mimeType.contains("aac", ignoreCase = true)

        val manifestCodecBadge = when {
            manifestCodec?.contains("ec-3") == true || manifestCodec?.contains("eac3") == true ||
                manifestCodec?.contains("ac-3") == true -> "DOLBY ATMOS"
            manifestCodec?.contains("mha1") == true || manifestCodec?.contains("mhm1") == true -> "SPATIAL AUDIO"
            manifestCodec?.contains("flac") == true ->
                if (stream.bitDepth > 16 || stream.samplingRate > 48.0) "HI-RES FLAC" else "FLAC"
            manifestCodec?.contains("opus") == true -> "OPUS"
            manifestCodec?.contains("mp4a") == true || manifestCodec?.contains("aac") == true -> "AAC"
            manifestCodec?.contains("mp3") == true -> "MP3"
            else -> null
        }
        val effectiveRate = if (stream.samplingRate > 1000.0) stream.samplingRate / 1000.0 else stream.samplingRate
        // Unknown depth stays unknown at â‰¤48kHz (renders rate-only, honest).
        // Only a hi-res rate implies 24-bit; never invent 16.
        val streamBitDepth = if (isLossless) (stream.bitDepth.takeIf { it > 0 }
            ?: if (effectiveRate > 48.0) 24 else null) else null
        val resolvedBitDepth: Int? = if (isLossless) (resolveDepthForDisplay(streamBitDepth, effectiveRate)
            ?: parseQualityFromCodec(stream.audioCodecOverride)?.substringBefore('/')?.toIntOrNull()
            ?: streamBitDepth) else null
        val badge = when {
            stream.audioCodecOverride != null -> stream.audioCodecOverride
            // Spatial badges only from manifest evidence: the request's
            // preferred format must never dress a stereo fallback as Atmos.
            manifestCodecBadge == "DOLBY ATMOS" || manifestCodecBadge == "SPATIAL AUDIO" ->
                manifestCodecBadge
            stream.formatId == LosslessMusicApi.QUALITY_MP3_320 -> "320 kbps"
            stream.formatId == LosslessMusicApi.QUALITY_DATA_SAVER -> "96 kbps"
            isLossless && (resolvedBitDepth ?: 0) > 0 && effectiveRate > 0.0 ->
                "$resolvedBitDepth/${formatSampleRateKHz(effectiveRate)}kHz"
            manifestCodecBadge != null -> manifestCodecBadge
            isLossless && ((resolvedBitDepth ?: 0) > 16 || effectiveRate > 48.0) -> "HI-RES FLAC"
            isLossless -> if ((resolvedBitDepth ?: 0) > 0 && effectiveRate > 0.0) "$resolvedBitDepth/${formatSampleRateKHz(effectiveRate)}kHz" else "LOSSLESS"
            else -> "AUDIO"
        }
        // Device-capability veto: a spatial manifest that slips through on a
        // device that cannot render Atmos (no spatializer, no JOC decoder)
        // is unplayable by construction. Re-request from the addon with a
        // stereo quality tier so the waterfall tries hi-res â†’ CD â†’ lossless
        // before we give up and fall to YouTube.
        val spatialResult = manifestCodecBadge == "DOLBY ATMOS" ||
            manifestCodecBadge == "SPATIAL AUDIO" ||
            stream.audioCodecOverride == "DOLBY ATMOS"
        if (spatialResult && !atmosSupported) {
            android.util.Log.w(
                "MusicPlayer",
                "[LOSSLESS] veto: spatial manifest for '${track.title}' on incapable device; re-requesting stereo tier",
            )
            // Re-request with hi-res stereo quality so the addon waterfall
            // tries hi_res â†’ lossless â†’ high instead of skipping to YouTube.
            val stereoQuality = if (effectiveQuality == LosslessMusicApi.QUALITY_DOLBY_ATMOS) {
                LosslessMusicApi.QUALITY_MAX_HI_RES
            } else {
                effectiveQuality
            }
            val stereoStream = losslessMusicApi.resolveStream(
                title = track.title,
                artist = track.artist,
                expectedDurationSeconds = expectedDurationSeconds,
                expectedAlbum = track.album,
                preferredQuality = stereoQuality,
                excludedUrls = excludedLosslessUrls,
            )
            if (stereoStream == null) {
                android.util.Log.w("MusicPlayer", "[LOSSLESS] stereo fallback also returned null for '${track.title}'")
                return null
            }
            // Verify the stereo fallback isn't spatial too
            val stereoManifestCodec = LosslessMusicApi.manifestCodecOf(stereoStream.url)?.lowercase()
            val stereoIsSpatial = stereoManifestCodec?.let {
                it.contains("ec-3") || it.contains("eac3") || it.contains("ac-3") ||
                    it.contains("mha1") || it.contains("mhm1")
            } == true || stereoStream.audioCodecOverride == "DOLBY ATMOS"
            if (stereoIsSpatial) {
                android.util.Log.w("MusicPlayer", "[LOSSLESS] stereo fallback still spatial for '${track.title}'; giving up")
                return null
            }
            // Use the stereo stream instead â€” re-derive badge and metadata
            // from the new stream by recursing with the stereo quality.
            // (We can't just drop through because badge/playUrl were computed
            // from the original spatial stream.)
            android.util.Log.i("MusicPlayer", "[LOSSLESS] stereo fallback succeeded for '${track.title}'")
            return resolveLosslessTrackAudioStream(
                track = track,
                misc = misc,
                excludedLosslessUrls = excludedLosslessUrls,
                expectedDurationSeconds = expectedDurationSeconds,
                requestedQuality = stereoQuality,
            )
        }

        val playUrl: String
        val mimeType: String
        val isDashDataUrl = stream.url.startsWith("data:application/dash+xml")
        val isRawXml = stream.url.trimStart().startsWith("<")
        if (isDashDataUrl || isRawXml) {
            val rawXml = when {
                stream.url.startsWith("data:application/dash+xml;base64,") -> {
                    String(
                        android.util.Base64.decode(stream.url.substringAfter("base64,"), android.util.Base64.DEFAULT),
                        Charsets.UTF_8,
                    )
                }
                stream.url.startsWith("data:application/dash+xml,") -> {
                    java.net.URLDecoder.decode(stream.url.substringAfter(","), "UTF-8")
                }
                isRawXml -> stream.url.trimStart()
                else -> {
                    val payload = stream.url.substringAfter(",")
                    runCatching {
                        String(android.util.Base64.decode(payload, android.util.Base64.DEFAULT), Charsets.UTF_8)
                    }.getOrElse { payload }
                }
            }
            val xml = SegmentedMpdBuilder.sanitizeMpdXml(rawXml)
            // Content-addressed manifest: a re-resolve (expiry refresh, error
            // retry) must never overwrite the file a playing item is still
            // opening/reading. A torn or swapped manifest corrupts the DASH
            // timeline â€” frozen/creeping position that later jumps while audio
            // plays from the wrong point. Same scheme as the segdrm bridge.
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(xml.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(16)
            val dir = File(appContext.cacheDir, "tidal_mpd").apply { mkdirs() }
            val prefix = "tidal_${stream.trackId}_${stream.formatId}_"
            val file = File(dir, "$prefix$digest.mpd")
            if (!file.exists()) {
                runCatching {
                    val tmp = File(dir, "${file.name}.tmp")
                    tmp.writeText(xml, Charsets.UTF_8)
                    if (!tmp.renameTo(file)) file.writeText(xml, Charsets.UTF_8)
                }.getOrElse {
                    file.writeText(xml, Charsets.UTF_8)
                }
                // Best-effort: drop superseded manifests for the same track so
                // rotated manifests can't accumulate without bound.
                runCatching {
                    dir.listFiles { f -> f.name.startsWith(prefix) && f.name != file.name }
                        ?.forEach { runCatching { it.delete() } }
                }
            }
            playUrl = Uri.fromFile(file).toString()
            mimeType = MimeTypes.APPLICATION_MPD
        } else {
            playUrl = stream.url
            val lower = playUrl.substringBefore('?').lowercase()
            val isExplicitDash = lower.endsWith(".mpd") || lower.contains(".mpd") || lower.contains("/mpd")
            mimeType = when {
                stream.mimeType.isNotBlank() && stream.mimeType != MimeTypes.APPLICATION_MPD -> stream.mimeType
                // The resolver already identified a manifest: never hand it to
                // the progressive source ("Invalid content type: application/dash+xml").
                isExplicitDash || stream.mimeType == MimeTypes.APPLICATION_MPD -> MimeTypes.APPLICATION_MPD
                lower.endsWith(".m3u8") || lower.contains(".m3u8") -> "application/x-mpegURL"
                lower.endsWith(".mp3") || stream.formatId == LosslessMusicApi.QUALITY_MP3_320 -> "audio/mpeg"
                lower.endsWith(".aac") -> "audio/aac"
                lower.endsWith(".mp4") || lower.endsWith(".m4a") ||
                    stream.formatId == LosslessMusicApi.QUALITY_DATA_SAVER ||
                    stream.formatId == LosslessMusicApi.QUALITY_DOLBY_ATMOS -> "audio/mp4"
                lower.endsWith(".flac") ||
                    stream.formatId == LosslessMusicApi.QUALITY_CD_LOSSLESS ||
                    stream.formatId == LosslessMusicApi.QUALITY_HI_RES_96 ||
                    stream.formatId == LosslessMusicApi.QUALITY_MAX_HI_RES -> "audio/flac"
                lower.endsWith(".ogg") || lower.endsWith(".opus") -> "audio/ogg"
                else -> stream.mimeType.ifBlank { "audio/flac" }
            }
        }

        return ResolvedStream(
            url = playUrl,
            mimeType = mimeType,
            bitrateKbps = stream.bitrateKbps,
            audioCodec = badge,
            cacheKey = "${losslessTrackCachePrefix(track)}${stream.formatId}:${stream.trackId}",
            qualityTier = stream.formatId,
            isLossless = isLossless,
            bitDepth = resolvedBitDepth?.takeIf { it > 0 } ?: streamBitDepth,
            samplingRateKHz = effectiveRate.takeIf { it > 0.0 },
            durationMs = stream.durationSeconds.takeIf { it > 0 }?.times(1_000L)
                ?: track.durationMs
                ?: findKnownDuration(track),
            expiresAtEpochMs = addonUrlExpiryMs(stream.url)
                ?: addonUrlExpiryMs(playUrl)
                ?: (System.currentTimeMillis() + 2 * 60 * 60 * 1000L),
        )
    }

    internal suspend fun resolveYoutubeTrackAudioStream(
        track: PlayableTrack,
        videoId: String?,
        claimPlayback: Boolean = true,
        requestedQuality: Int = selectedStreamingQuality(latestPlaybackSettings),
        /** A video the user picked by hand: never second-guess or rematch it. */
        trustedVideoId: String? = null,
    ): ResolvedStream {
        vpnYoutubeLoginRequiredExceptionOrNull()?.let { throw it }
        val previewUrl = track.previewUrl?.takeIf { it.isNotBlank() }
        val beatTrackKey = com.lastwave.app.playback.resolve.BeatMatchVerifier.trackKey(track.title, track.artist)
        val rejectedIds = com.lastwave.app.playback.resolve.BeatMatchVerifier.rejectedVideoIdsFor(previewUrl, beatTrackKey)
        val confirmedId = com.lastwave.app.playback.resolve.BeatMatchVerifier.confirmedVideoIdFor(previewUrl, beatTrackKey)
            ?.takeUnless { it.startsWith("lossless:") }
        val rawDirectId = confirmedId ?: videoId?.takeIf { it.isNotBlank() } ?: track.videoId?.takeIf { it.isNotBlank() }
        val isTrusted = trustedVideoId != null && rawDirectId == trustedVideoId
        val directId = rawDirectId?.takeUnless { !isTrusted && it in rejectedIds }
        if (directId != null && !isTrusted && confirmedId == null && track.title.isNotBlank() &&
            !storedVideoIdStillDescribesTrack(directId, track, previewUrl, beatTrackKey)
        ) {
            // Poisoned stored id: discard it and rematch through the strict search
            // path. The rematch reports the old id as rematchedFromVideoId so
            // learnQueueVideoId repairs the queue item (and pinned playlists) in
            // place — the queue itself is never cleared or rebuilt.
            return resolveRematchedYoutubeStream(track, directId, claimPlayback, requestedQuality)
        }
        if (directId != null) {
            val identity = TrackIdentity(
                trackId = track.internalTrackId?.takeIf { it.isNotBlank() } ?: directId,
                youtubeVideoId = directId,
            )
            var entry = try {
                resolveYoutubeEntry(identity, track.durationMs, claimPlayback, requestedQuality)
            } catch (failure: Throwable) {
                if (failure is CancellationException || !isDeadVideoIdFailure(failure) || track.title.isBlank() || isTrusted) {
                    throw failure
                }
                return resolveRematchedYoutubeStream(track, directId, claimPlayback, requestedQuality)
            }
            // If an older streams.json entry on disk lacks resolvedTitle/resolvedArtist and this
            // directId has not been proven for this exact track yet, re-extract once so the player
            // response's videoDetails (title, author, length) are verified synchronously before 0:00.
            if (confirmedId == null &&
                entry.resolvedTitle.isNullOrBlank() &&
                isNamedTrackForVerification(track) &&
                com.lastwave.app.playback.resolve.BeatMatchVerifier.storedIdIdentity(directId, beatTrackKey) != true
            ) {
                streamResolver.cache.invalidate(identity)
                val refreshed = try {
                    resolveYoutubeEntry(identity, track.durationMs, claimPlayback, requestedQuality)
                } catch (failure: Throwable) {
                    if (failure is CancellationException) throw failure
                    null
                }
                if (refreshed != null) entry = refreshed
            }
            // Synchronous /player videoDetails verification: even if fetchSongDetails timed out or
            // track.durationMs was poisoned at import time, reject any stream whose actual YouTube
            // title/author/take does not describe this track!
            if (confirmedId == null && !isTrusted &&
                !doesYoutubeStreamDescribeTrack(
                    track = track,
                    videoId = directId,
                    rawTitle = entry.resolvedTitle,
                    rawArtist = entry.resolvedArtist,
                    streamDurationMs = entry.durationMs,
                )
            ) {
                android.util.Log.w(
                    "MusicPlayer",
                    "Rejected poisoned/mismatched stream videoId='$directId' ('${entry.resolvedTitle}' by '${entry.resolvedArtist}') " +
                        "for '${track.title}' by '${track.artist}' — rematching cleanly",
                )
                com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberRejectedVideoId(previewUrl, directId, beatTrackKey)
                com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberStoredIdIdentity(directId, false, beatTrackKey)
                innerTube.invalidateCache(directId)
                streamResolver.cache.invalidate(identity)
                preparedStreams.entries.removeIf { (_, s) -> s.youtubeCandidate?.videoId == directId }
                return resolveRematchedYoutubeStream(track, directId, claimPlayback, requestedQuality)
            }
            // Guard against poisoned videoIds persisted before audio verification:
            // if the track has an authoritative catalog runtime and this unconfirmed YouTube stream
            // is >12s shorter (snippet/sped-up/wrong song) or severely longer, discard and rematch cleanly.
            val expectedDurMs = track.durationMs?.takeIf { it > 0L && it != 210_000L }
                ?: iTunesSearchClient.peekCachedMatch(track.title, track.artist)?.trackTimeMillis?.takeIf { it > 0L }
            val streamDurMs = entry.durationMs?.takeIf { it > 0L }
            if (confirmedId == null && !isTrusted && track.title.isNotBlank() && expectedDurMs != null && streamDurMs != null) {
                val hasExternalOrigin = !track.spotifyId.isNullOrBlank() ||
                    !track.isrc.isNullOrBlank() ||
                    !track.previewUrl.isNullOrBlank()
                val diffMs = streamDurMs - expectedDurMs
                val maxPositiveDriftMs = if (hasExternalOrigin) 35_000L else 60_000L
                if (diffMs < -12_000L || diffMs > maxPositiveDriftMs) {
                    android.util.Log.w(
                        "MusicPlayer",
                        "Poisoned/mismatched stored videoId '$directId' (stream=${streamDurMs}ms vs catalog=${expectedDurMs}ms) for '${track.title}' — rematching",
                    )
                    com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberRejectedVideoId(previewUrl, directId, beatTrackKey)
                    innerTube.invalidateCache(directId)
                    streamResolver.cache.invalidate(identity)
                    val rematchResult = runCatching {
                        resolveRematchedYoutubeStream(track, directId, claimPlayback, requestedQuality)
                    }.getOrNull()
                    if (rematchResult != null) return rematchResult
                }
            }
            return acceptResolvedIdentity(
                track = track,
                identity = identity,
                entry = entry,
                requestedIdOverride = if (confirmedId != null) confirmedId else null,
                claimPlayback = claimPlayback,
            )
        }
        if (track.title.isBlank()) throw java.io.IOException("No video ID or search query available for track")
        val matchId = findPlaybackVideoId(track, claimPlayback, excludedVideoIds = rejectedIds)
            ?: throw java.io.IOException("No playable match found")
        val identity = TrackIdentity(matchId, matchId)
        val entry = resolveYoutubeEntry(identity, track.durationMs, claimPlayback, requestedQuality)
        return acceptResolvedIdentity(
            track = track,
            identity = identity,
            entry = entry,
            requestedIdOverride = matchId,
            claimPlayback = claimPlayback,
        )
    }

    /**
     * Re-proves a stored videoId still describes this recording before it may win.
     *
     * Queues and playlists persisted before audio verification trusted whatever
     * videoId they carried, so a same-runtime remix or a completely different
     * song replayed forever from those stored queues while fresh library plays
     * (no stored id, or a fresh search) resolved correctly. Catalog metadata
     * (title/artist/runtime, judged by the SAME gate fresh search uses) is
     * fetched once per id and the verdict lives in
     * [com.lastwave.app.playback.resolve.BeatMatchVerifier], surviving restarts.
     * Fail-open when metadata cannot be fetched — background beat verification
     * remains the audio-level backstop.
     *
     * Returns false only on a proven mismatch; the caller discards the id and
     * rematches, which heals the queue item in place via learnQueueVideoId.
     */
    private suspend fun storedVideoIdStillDescribesTrack(
        videoId: String,
        track: PlayableTrack,
        previewUrl: String?,
        beatTrackKey: String,
    ): Boolean {
        if (!isNamedTrackForVerification(track)) return true
        val verifier = com.lastwave.app.playback.resolve.BeatMatchVerifier
        verifier.storedIdIdentity(videoId, beatTrackKey)?.let { return it }
        val candidate = try {
            withTimeoutOrNull(STORED_VIDEO_ID_METADATA_TIMEOUT_MS) {
                innerTube.fetchSongDetails(videoId)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        } ?: return true
        val expectedDurationMs = track.durationMs?.takeIf { it > 0L && it != 210_000L }
            ?: findKnownDuration(track)?.takeIf { it > 0L && it != 210_000L }
            ?: iTunesSearchClient.peekCachedMatch(track.title, track.artist)?.trackTimeMillis?.takeIf { it > 0L }
        val matches = com.lastwave.app.data.music.TextMatch.isCatalogCandidate(
            candidate = candidate,
            title = track.title,
            artist = track.artist,
            expectedDurationMs = expectedDurationMs,
        )
        if (!matches) {
            android.util.Log.w(
                "MusicPlayer",
                "Stored videoId '$videoId' metadata mismatch for '${track.title}' by '${track.artist}' " +
                    "(video is '${candidate.title}' by '${candidate.artist}') — discarding poisoned id",
            )
            verifier.rememberRejectedVideoId(previewUrl, videoId, beatTrackKey)
            innerTube.invalidateCache(videoId)
            streamResolver.cache.invalidate(TrackIdentity(videoId, videoId))
            preparedStreams.entries.removeIf { (_, stream) -> stream.youtubeCandidate?.videoId == videoId }
        }
        verifier.rememberStoredIdIdentity(videoId, matches, beatTrackKey)
        return matches
    }

    private suspend fun resolveYoutubeEntry(
        identity: TrackIdentity,
        durationMs: Long?,
        claimPlayback: Boolean,
        requestedQuality: Int,
    ): StreamCache {
        if (requestedQuality != LosslessMusicApi.QUALITY_DATA_SAVER) {
            val entry = if (claimPlayback) streamResolver.resolvePlayback(identity, durationMs)
                else streamResolver.resolveTrackStream(identity, durationMs)
            if (requestedQuality != LosslessMusicApi.QUALITY_MP3_320 ||
                entry.toYouTubeAudioStream().meetsBitrateLimit(StreamingQualityPolicy.MP3_320_MAX_BPS)
            ) return entry
        }
        // The ordinary YouTube cache is keyed by track, not bitrate. Keep
        // constrained candidates in the extractor's bitrate-aware cache.
        val maxBitrateBps = if (requestedQuality == LosslessMusicApi.QUALITY_DATA_SAVER) {
            StreamingQualityPolicy.DATA_SAVER_MAX_BPS
        } else {
            StreamingQualityPolicy.MP3_320_MAX_BPS
        }
        val token = if (claimPlayback) streamResolver.playback.claim(identity) else null
        if (claimPlayback) PlaybackStartupLog.extractStart()
        val candidate = try {
            innerTube.resolveAudioStream(identity.youtubeVideoId, maxBitrateBps)
        } finally {
            if (claimPlayback) PlaybackStartupLog.extractEnd()
        }
        if (token != null && !streamResolver.playback.isCurrent(token, identity)) {
            throw com.lastwave.app.playback.resolve.StaleResolveException(identity)
        }
        return candidate.toStreamCache(identity)
    }

    private suspend fun findPlaybackVideoId(
        track: PlayableTrack,
        logStartup: Boolean,
        excludedVideoIds: Set<String> = emptySet(),
    ): String? {
        val previewUrl = track.previewUrl?.takeIf { it.isNotBlank() }
        val beatTrackKey = com.lastwave.app.playback.resolve.BeatMatchVerifier.trackKey(track.title, track.artist)
        val confirmed = com.lastwave.app.playback.resolve.BeatMatchVerifier.confirmedVideoIdFor(previewUrl, beatTrackKey)
            ?.takeUnless { it.startsWith("lossless:") }
        if (!confirmed.isNullOrBlank() && confirmed !in excludedVideoIds) return confirmed
        val allExcluded = excludedVideoIds +
            com.lastwave.app.playback.resolve.BeatMatchVerifier.rejectedVideoIdsFor(previewUrl, beatTrackKey)
        val expectedDurationMs = track.durationMs?.takeIf { it > 0L && it != 210_000L }
            ?: findKnownDuration(track)?.takeIf { it > 0L && it != 210_000L }
            ?: iTunesSearchClient.peekCachedMatch(track.title, track.artist)?.trackTimeMillis?.takeIf { it > 0L }
        if (logStartup) PlaybackStartupLog.videoIdLookupStart()
        try {
            val catalogMatch = try {
                innerTube.findBestMatch(
                    title = track.title,
                    artist = track.artist,
                    prefetchStreams = false,
                    excludedVideoIds = allExcluded,
                    expectedDurationMs = expectedDurationMs,
                ).videoId.takeIf { it.isNotBlank() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                null
            }
            if (catalogMatch != null) {
                // Fresh search already ran the full catalog gate — remember it scoped to this track
                // so this id never pays an extra metadata round trip later, without trusting it for other songs.
                com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberStoredIdIdentity(catalogMatch, true, beatTrackKey)
                return catalogMatch
            }
            // Some Liked Songs rows (Spotify imports, soundtracks, user uploads)
            // exist on YouTube but not in the YTM Songs filter. Fall back to
            // YouTube video search with the same strict take/artist/runtime gate
            // so blank-videoId rows still play instead of failing and skipping.
            val tm = com.lastwave.app.data.music.TextMatch
            val expectedSec = expectedDurationMs?.takeIf { it > 0L }?.let { ((it + 500L) / 1_000L) }
            val fallback = runCatching {
                innerTube.searchVideos("${track.title} ${track.artist}".trim(), limit = 12)
            }.getOrDefault(emptyList())
                .asSequence()
                .filter { it.videoId.isNotBlank() && it.videoId !in allExcluded }
                .filter { candidate ->
                    if (tm.isCatalogCandidate(
                            candidate = candidate,
                            title = track.title,
                            artist = track.artist,
                            expectedDurationMs = expectedDurationMs,
                            allowLabelRuntimeOverride = true,
                        )
                    ) return@filter true
                    val titleOk = tm.isSameTake(candidate.title, track.title, track.artist) &&
                        tm.isSafeTitleMatch(candidate.title, track.title, track.artist)
                    val artistOk = !tm.isCoverOrDerivativeArtist(candidate.artist, track.artist) &&
                        tm.isVerifiedArtistMatch(candidate.artist, track.artist, candidate.title)
                    val candSec = candidate.durationSeconds?.takeIf { it > 0 }
                    val runtimeOk = expectedSec == null || candSec == null ||
                        kotlin.math.abs(candSec - expectedSec) <= 4 ||
                        (artistOk && candSec >= expectedSec && candSec - expectedSec <= 75)
                    titleOk && artistOk && runtimeOk
                }
                .maxByOrNull { tm.matchScore(it, track.title, track.artist, expectedDurationMs) }
            val fallbackId = fallback?.videoId?.takeIf { it.isNotBlank() }
            if (fallbackId != null) {
                com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberStoredIdIdentity(fallbackId, true, beatTrackKey)
            }
            return fallbackId
        } finally {
            if (logStartup) PlaybackStartupLog.videoIdLookupEnd()
        }
    }

    /** Rematch an unplayable or poisoned stored ID once so callers can persist its replacement. */
    private suspend fun resolveRematchedYoutubeStream(
        track: PlayableTrack,
        deadVideoId: String,
        claimPlayback: Boolean,
        requestedQuality: Int,
    ): ResolvedStream {
        val deadIdentity = TrackIdentity(
            trackId = track.internalTrackId?.takeIf { it.isNotBlank() } ?: deadVideoId,
            youtubeVideoId = deadVideoId,
        )
        val matchId = try {
            findPlaybackVideoId(track, claimPlayback, excludedVideoIds = setOf(deadVideoId))
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        }?.takeUnless { it == deadVideoId }
            ?: throw java.io.IOException("Unable to resolve a playable audio stream for $deadVideoId")
        val identity = TrackIdentity(matchId, matchId)
        if (claimPlayback) streamResolver.playback.replaceClaim(deadIdentity, identity)
        val entry = try {
            resolveYoutubeEntry(identity, track.durationMs, claimPlayback, requestedQuality)
        } catch (failure: Throwable) {
            if (claimPlayback && streamResolver.playback.requested == identity) {
                runCatching { streamResolver.playback.replaceClaim(identity, deadIdentity) }
            }
            throw failure
        }
        return acceptResolvedIdentity(
            track = track,
            identity = identity,
            entry = entry,
            requestedIdOverride = matchId,
            claimPlayback = claimPlayback,
        ).copy(rematchedFromVideoId = deadVideoId)
    }

    private suspend fun vpnYoutubeLoginRequiredExceptionOrNull(): VpnYoutubeLoginRequiredException? {
        if (!networkMonitor.isOnVpn()) return null
        if (ytMusicAuthManager.awaitLoadedConnection().isConnected) return null
        return VpnYoutubeLoginRequiredException(
            appContext.getString(R.string.playback_vpn_youtube_login_required),
        )
    }

    private fun acceptResolvedIdentity(
        track: PlayableTrack,
        identity: TrackIdentity,
        entry: StreamCache,
        requestedIdOverride: String? = null,
        claimPlayback: Boolean = true,
    ): ResolvedStream {
        if (!entry.matches(identity)) {
            streamResolver.cache.invalidate(identity)
            throw java.io.IOException(
                "Rejected mismatched stream requested=${identity.youtubeVideoId} resolved=${entry.youtubeVideoId}",
            )
        }
        if (claimPlayback) {
            val active = streamResolver.playback.requested
            if (active != null && active != identity) {
                throw com.lastwave.app.playback.resolve.StaleResolveException(identity)
            }
        }
        return entry.toPlayerStream().also { resolved ->
            val playbackVideoId = resolved.youtubeCandidate?.videoId ?: entry.youtubeVideoId
            if (track.title.isNotBlank() && playbackVideoId.isNotBlank()) {
                // Remember the exact upload that just played so downloading the
                // same row can reuse it instead of re-running a stricter search.
                innerTube.rememberPlaybackIdentity(track.title, track.artist, playbackVideoId)
            }
            val resolvedId = resolved.youtubeCandidate?.videoId
            val requestedId = requestedIdOverride
                ?: track.videoId?.takeIf { it.isNotBlank() }
                ?: identity.youtubeVideoId
            if (resolvedId != null && resolvedId != requestedId) {
                streamResolver.cache.invalidate(identity)
                preparedStreams.remove(resolved.cacheKey)
                innerTube.invalidateCache(resolvedId)
                throw java.io.IOException(
                    "Rejected mismatched stream requested=$requestedId resolved=$resolvedId",
                )
            }
            val beatTrackKey = com.lastwave.app.playback.resolve.BeatMatchVerifier.trackKey(track.title, track.artist)
            val confirmedId = com.lastwave.app.playback.resolve.BeatMatchVerifier.confirmedVideoIdFor(track.previewUrl, beatTrackKey)
                ?.takeUnless { it.startsWith("lossless:") }
            if (resolvedId != null && resolvedId != confirmedId &&
                !doesYoutubeStreamDescribeTrack(
                    track = track,
                    videoId = resolvedId,
                    rawTitle = entry.resolvedTitle,
                    rawArtist = entry.resolvedArtist,
                    streamDurationMs = entry.durationMs,
                )
            ) {
                com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberRejectedVideoId(track.previewUrl, resolvedId, beatTrackKey)
                com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberStoredIdIdentity(resolvedId, false, beatTrackKey)
                streamResolver.cache.invalidate(identity)
                preparedStreams.remove(resolved.cacheKey)
                innerTube.invalidateCache(resolvedId)
                throw java.io.IOException(
                    "Rejected wrong-song stream '$resolvedId' ('${entry.resolvedTitle}' by '${entry.resolvedArtist}') for '${track.title}' by '${track.artist}'",
                )
            }
        }
    }

    private fun extractDirectDashAudioUrl(rawUrl: String): String? {
        val xml = when {
            rawUrl.startsWith("data:application/dash+xml") -> {
                val b64 = rawUrl.substringAfter("base64,", "").trim()
                if (b64.isNotEmpty()) {
                    runCatching {
                        String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
                    }.getOrNull()
                } else {
                    runCatching { java.net.URLDecoder.decode(rawUrl.substringAfter(","), "UTF-8") }.getOrNull()
                }
            }
            rawUrl.startsWith("file://") && rawUrl.endsWith(".mpd", ignoreCase = true) -> {
                val path = Uri.parse(rawUrl).path
                if (!path.isNullOrBlank()) runCatching { File(path).takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull() else null
            }
            rawUrl.startsWith("/") && rawUrl.endsWith(".mpd", ignoreCase = true) -> {
                runCatching { File(rawUrl).takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()
            }
            else -> null
        } ?: return null
        if (xml.contains("<SegmentTemplate", ignoreCase = true)) return null
        val baseUrl = Regex("<BaseURL>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
            .find(xml)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.replace("&amp;", "&")
        return baseUrl?.takeIf { it.startsWith("http", ignoreCase = true) }
    }

    /**
     * Verifies a newly resolved stream against an official 30s reference preview (track previewUrl,
     * Apple iTunes preview, or Deezer public preview — covering Spotify, Apple Music, YT Music,
     * Last.fm, Stats -> List, CSV, and Lossless addons) using pause-tolerant multi-band spectral +
     * onset correlation. Runs asynchronously with 0ms playback startup latency; if a wrong song,
     * remix, piano/lofi cover, or poisoned videoId slips through, it rejects that stream, clears
     * caches, and hot-swaps to an audio-verified master cleanly.
     */
    internal fun scheduleBeatVerification(
        track: PlayableTrack,
        resolved: ResolvedStream,
        activeVideoId: String,
        generation: Long,
    ) {
        if (track.title.isBlank() ||
            track.mediaType != com.lastwave.app.playback.MediaType.SONG ||
            !track.showId.isNullOrBlank() ||
            track.isLocalTrack()
        ) return
        if (resolved.cacheKey.startsWith("local:") || resolved.cacheKey.startsWith("offline:")) return
        if (resolved.segmentedDrm != null ||
            resolved.mimeType.contains("mpegurl", ignoreCase = true)
        ) return
        val verifiableUrl = if (resolved.mimeType == MimeTypes.APPLICATION_MPD) {
            extractDirectDashAudioUrl(resolved.url) ?: return
        } else {
            resolved.url
        }
        val streamId = if (resolved.isLossless || resolved.cacheKey.startsWith("lossless:")) {
            resolved.cacheKey
        } else {
            activeVideoId.takeIf { it.isNotBlank() } ?: resolved.cacheKey
        }
        if (streamId.isBlank()) return
        val beatTrackKey = com.lastwave.app.playback.resolve.BeatMatchVerifier.trackKey(track.title, track.artist)
        val initialPreview = track.previewUrl?.takeIf { it.isNotBlank() }
            ?: com.lastwave.app.playback.resolve.BeatMatchVerifier.cachedPreviewUrlFor(beatTrackKey)
        if (com.lastwave.app.playback.resolve.BeatMatchVerifier.confirmedVideoIdFor(initialPreview, beatTrackKey) == streamId) {
            return
        }
        val signature = "$generation|$streamId|${resolved.cacheKey}"
        if (lastBeatVerifySignature == signature && beatVerifyJob?.isActive == true) return
        lastBeatVerifySignature = signature

        beatVerifyJob?.cancel()
        beatVerifyJob = applicationScope.launch(Dispatchers.IO) {
            try {
                var previewUrl = initialPreview
                var referenceDurationMs: Long? = track.durationMs?.takeIf { it > 0L && it != 210_000L }
                if (previewUrl.isNullOrBlank()) {
                    val durationSec = referenceDurationMs?.div(1_000L)?.toInt()?.takeIf { it > 0 }
                    val itunesSong = runCatching {
                        iTunesSearchClient.searchBestMatch(
                            title = track.title,
                            artist = track.artist,
                            durationSeconds = durationSec,
                        )
                    }.getOrNull()
                    val foundPreview = itunesSong?.previewUrl?.takeIf { it.isNotBlank() }
                    if (foundPreview != null) {
                        previewUrl = foundPreview
                        com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberPreviewUrl(beatTrackKey, foundPreview)
                    }
                    val itunesDur = itunesSong?.trackTimeMillis?.takeIf { it > 0L }
                    if (itunesDur != null) {
                        if (referenceDurationMs == null) referenceDurationMs = itunesDur
                        if (track.durationMs == null || track.durationMs == 210_000L) {
                            rememberTrackDuration(track, itunesDur)
                        }
                    }
                    // Fallback to Deezer public 30s preview when Apple iTunes lacks a preview clip
                    if (previewUrl.isNullOrBlank()) {
                        val deezerHit = com.lastwave.app.playback.resolve.BeatMatchVerifier.fetchDeezerPreview(
                            http = http,
                            title = track.title,
                            artist = track.artist,
                            expectedDurationSeconds = referenceDurationMs?.div(1_000L)?.toInt()?.takeIf { it > 0 },
                        )
                        if (deezerHit != null) {
                            previewUrl = deezerHit.previewUrl
                            com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberPreviewUrl(beatTrackKey, deezerHit.previewUrl)
                            if (referenceDurationMs == null && deezerHit.durationMs != null && deezerHit.durationMs > 0L) {
                                referenceDurationMs = deezerHit.durationMs
                                if (track.durationMs == null || track.durationMs == 210_000L) {
                                    rememberTrackDuration(track, deezerHit.durationMs)
                                }
                            }
                        }
                    }
                }
                val resolvedPreview = previewUrl?.takeIf { it.isNotBlank() } ?: return@launch
                if (generation != playRequestGeneration.get()) return@launch
                if (com.lastwave.app.playback.resolve.BeatMatchVerifier.confirmedVideoIdFor(resolvedPreview, beatTrackKey) == streamId) {
                    return@launch
                }

                val isLosslessStream = resolved.isLossless || resolved.cacheKey.startsWith("lossless:")
                val estimatedBitrateBps = com.lastwave.app.playback.resolve.BeatMatchVerifier.estimateCandidateBitrateBps(
                    reportedBitrateKbps = resolved.bitrateKbps,
                    isLossless = isLosslessStream,
                    bitDepth = resolved.bitDepth,
                    samplingRateKHz = resolved.samplingRateKHz,
                )
                val cacheDir = File(appContext.cacheDir, "beat_match").apply { mkdirs() }
                val result = com.lastwave.app.playback.resolve.BeatMatchVerifier.verifyStreamAgainstPreview(
                    http = http,
                    cacheDir = cacheDir,
                    previewUrl = resolvedPreview,
                    candidateUrl = verifiableUrl,
                    candidateHeaders = resolved.requestHeaders,
                    candidateBitrateBps = estimatedBitrateBps,
                    candidateCacheKey = streamId,
                    expectedCandidateDurationMs = referenceDurationMs ?: resolved.durationMs,
                    isLosslessCandidate = isLosslessStream,
                    isUnmeteredNetwork = networkMonitor.isUnmetered(),
                ) ?: return@launch

                val activeDurMs = resolved.durationMs?.takeIf { it > 0L }
                val severeDurationMismatch = referenceDurationMs != null &&
                    activeDurMs != null &&
                    kotlin.math.abs(activeDurMs - referenceDurationMs) > 35_000L
                val isWrongSong = result.isRejectedDifferentBeat ||
                    (severeDurationMismatch && !result.isConfirmedSameRecording && result.correlation < 0.36f)

                val effectiveResult = if (isWrongSong && !result.isRejectedDifferentBeat) {
                    result.copy(isRejectedDifferentBeat = true)
                } else {
                    result
                }
                com.lastwave.app.playback.resolve.BeatMatchVerifier.recordVerification(
                    previewUrl = resolvedPreview,
                    videoId = streamId,
                    result = effectiveResult,
                    trackKey = beatTrackKey,
                )
                if (!isWrongSong) {
                    android.util.Log.d(
                        "MusicPlayer",
                        "BeatMatch accepted '$streamId' for '${track.title}' by '${track.artist}' (corr=${"%.2f".format(result.correlation)}, spec=${"%.2f".format(result.spectralCorrelation)}, offset=${result.bestOffsetMs}ms)",
                    )
                    // Persist videoId to saved playlists ONLY once audio-confirmed!
                    if (result.isConfirmedSameRecording && !isLosslessStream && activeVideoId.isNotBlank()) {
                        runCatching {
                            playlistRepository.pinVideoIdForSong(
                                GeneratedTrack(name = track.title, artist = track.artist),
                                activeVideoId,
                                replaceVideoId = track.videoId?.takeIf { it.isNotBlank() && it != activeVideoId },
                            )
                        }
                    }
                    return@launch
                }

                android.util.Log.w(
                    "MusicPlayer",
                    "BeatMatch REJECTED '$streamId' for '${track.title}' by '${track.artist}' (corr=${"%.2f".format(result.correlation)}, spec=${"%.2f".format(result.spectralCorrelation)}, durMismatch=$severeDurationMismatch) — finding audio-verified original",
                )
                // Cancel any concurrent quality-upgrade job that was comparing against the wrong playing stream.
                activeUpgradeJob?.cancel()

                if (isLosslessStream) {
                    losslessBypassMediaIds += track.mediaIdKey()
                    com.lastwave.app.playback.resolve.BeatMatchVerifier.recordVerification(
                        previewUrl = resolvedPreview,
                        videoId = resolved.cacheKey,
                        result = effectiveResult,
                        trackKey = beatTrackKey,
                    )
                } else if (activeVideoId.isNotBlank()) {
                    innerTube.invalidateCache(activeVideoId)
                    streamResolver.cache.invalidate(TrackIdentity(activeVideoId, activeVideoId))
                }
                preparedStreams.remove(resolved.cacheKey)
                preparedStreams.entries.removeIf { (_, s) ->
                    s.cacheKey == resolved.cacheKey ||
                        (!isLosslessStream && activeVideoId.isNotBlank() && s.youtubeCandidate?.videoId == activeVideoId)
                }
                resolutionRequests.entries.removeIf { (k, _) ->
                    k.contains(track.mediaIdKey()) || (!isLosslessStream && activeVideoId.isNotBlank() && k.contains(activeVideoId))
                }

                val requestedQuality = selectedStreamingQuality(latestPlaybackSettings)
                var chosenId: String? = null
                var chosenStream: ResolvedStream? = null
                var chosenCorr = -1f

                // If a wrong YouTube fallback was playing and the user's tier allows Lossless,
                // try resolving and verifying the true Lossless catalog recording first!
                if (!isLosslessStream &&
                    requestedQuality >= LosslessMusicApi.QUALITY_CD_LOSSLESS &&
                    track.mediaIdKey() !in losslessBypassMediaIds
                ) {
                    val expectedSec = (referenceDurationMs ?: track.durationMs)
                        ?.takeIf { it > 0L && it != 210_000L }
                        ?.let { ((it + 500L) / 1_000L).toInt() }
                    val losslessCandidate = runCatching {
                        resolveLosslessTrackAudioStream(
                            track = track,
                            misc = latestPlaybackSettings,
                            excludedLosslessUrls = emptySet(),
                            expectedDurationSeconds = expectedSec,
                            requestedQuality = requestedQuality,
                        )
                    }.getOrNull()
                    if (losslessCandidate != null && generation == playRequestGeneration.get()) {
                        val losslessUrl = if (losslessCandidate.mimeType == MimeTypes.APPLICATION_MPD) {
                            extractDirectDashAudioUrl(losslessCandidate.url)
                        } else {
                            losslessCandidate.url
                        }
                        val losslessVerify = if (losslessUrl != null) {
                            com.lastwave.app.playback.resolve.BeatMatchVerifier.verifyStreamAgainstPreview(
                                http = http,
                                cacheDir = cacheDir,
                                previewUrl = resolvedPreview,
                                candidateUrl = losslessUrl,
                                candidateHeaders = losslessCandidate.requestHeaders,
                                candidateBitrateBps = com.lastwave.app.playback.resolve.BeatMatchVerifier.estimateCandidateBitrateBps(
                                    reportedBitrateKbps = losslessCandidate.bitrateKbps,
                                    isLossless = true,
                                    bitDepth = losslessCandidate.bitDepth,
                                    samplingRateKHz = losslessCandidate.samplingRateKHz,
                                ),
                                candidateCacheKey = losslessCandidate.cacheKey,
                                expectedCandidateDurationMs = referenceDurationMs ?: losslessCandidate.durationMs,
                                isLosslessCandidate = true,
                                isUnmeteredNetwork = networkMonitor.isUnmetered(),
                            )
                        } else null
                        if (losslessVerify == null || !losslessVerify.isRejectedDifferentBeat) {
                            if (losslessVerify != null) {
                                com.lastwave.app.playback.resolve.BeatMatchVerifier.recordVerification(
                                    previewUrl = resolvedPreview,
                                    videoId = losslessCandidate.cacheKey,
                                    result = losslessVerify,
                                    trackKey = beatTrackKey,
                                )
                            }
                            chosenStream = losslessCandidate
                        }
                    }
                }

                var unverifiedFallbackId: String? = null
                var unverifiedFallbackStream: ResolvedStream? = null
                if (chosenStream == null) {
                    val excluded = com.lastwave.app.playback.resolve.BeatMatchVerifier.rejectedVideoIdsFor(resolvedPreview, beatTrackKey) +
                        listOfNotNull(activeVideoId.takeIf { !isLosslessStream && it.isNotBlank() })
                    val candidates = runCatching {
                        innerTube.findDownloadCandidates(
                            title = track.title,
                            artist = track.artist,
                            excludedVideoIds = excluded,
                            limit = 6,
                            expectedDurationMs = referenceDurationMs ?: track.durationMs,
                        )
                    }.getOrDefault(emptyList())

                    for (cand in candidates.take(5)) {
                        if (generation != playRequestGeneration.get()) return@launch
                        val candId = cand.videoId.takeIf { it.isNotBlank() && it !in excluded } ?: continue
                        val candEntry = runCatching {
                            resolveYoutubeEntry(
                                TrackIdentity(candId, candId),
                                referenceDurationMs ?: track.durationMs,
                                claimPlayback = false,
                                requestedQuality = requestedQuality,
                            )
                        }.getOrNull() ?: continue
                        val candStream = candEntry.toPlayerStream()
                        val candVerify = com.lastwave.app.playback.resolve.BeatMatchVerifier.verifyStreamAgainstPreview(
                            http = http,
                            cacheDir = cacheDir,
                            previewUrl = resolvedPreview,
                            candidateUrl = candStream.url,
                            candidateHeaders = candStream.requestHeaders,
                            candidateBitrateBps = com.lastwave.app.playback.resolve.BeatMatchVerifier.estimateCandidateBitrateBps(
                                reportedBitrateKbps = candStream.bitrateKbps,
                                isLossless = false,
                                bitDepth = candStream.bitDepth,
                                samplingRateKHz = candStream.samplingRateKHz,
                            ),
                            candidateCacheKey = candId,
                            expectedCandidateDurationMs = referenceDurationMs ?: candStream.durationMs,
                            isLosslessCandidate = false,
                            isUnmeteredNetwork = networkMonitor.isUnmetered(),
                        )
                        if (candVerify != null) {
                            com.lastwave.app.playback.resolve.BeatMatchVerifier.recordVerification(
                                previewUrl = resolvedPreview,
                                videoId = candId,
                                result = candVerify,
                                trackKey = beatTrackKey,
                            )
                            if (candVerify.isConfirmedSameRecording) {
                                chosenId = candId
                                chosenStream = candStream
                                break
                            }
                            if (!candVerify.isRejectedDifferentBeat && candVerify.correlation > chosenCorr) {
                                chosenCorr = candVerify.correlation
                                chosenId = candId
                                chosenStream = candStream
                            }
                        } else if (unverifiedFallbackStream == null) {
                            val candDurMs = candStream.durationMs
                                ?: cand.durationSeconds?.takeIf { it > 0 }?.times(1_000L)
                            val durationPlausible = referenceDurationMs == null ||
                                candDurMs == null ||
                                kotlin.math.abs(candDurMs - referenceDurationMs) <= 10_000L
                            if (durationPlausible) {
                                unverifiedFallbackId = candId
                                unverifiedFallbackStream = candStream
                            }
                        }
                    }
                }

                val winnerStream = chosenStream ?: unverifiedFallbackStream ?: return@launch
                val winnerId = chosenId ?: unverifiedFallbackId
                // Wait briefly if a standby crossfade/hot-swap is mid-flight so ExoPlayer items never collide.
                var waitTicks = 0
                while (hotSwapActive && waitTicks < 15 && generation == playRequestGeneration.get()) {
                    delay(100L)
                    waitTicks++
                }
                withContext(Dispatchers.Main.immediate) {
                    if (generation != playRequestGeneration.get() || !playerDelegate.isInitialized()) return@withContext
                    val currentIdx = player.currentMediaItemIndex
                    if (currentIdx !in 0 until player.mediaItemCount) return@withContext
                    val currentItem = player.getMediaItemAt(currentIdx)
                    val curTrack = currentItem.toPlayableTrack()
                    val sameSong = curTrack.title.equals(track.title, ignoreCase = true) &&
                        (curTrack.artist.equals(track.artist, ignoreCase = true) ||
                            curTrack.mediaIdKey() == track.mediaIdKey())
                    if (!sameSong) return@withContext
                    val curPosMs = player.currentPosition.coerceAtLeast(0L)
                    val verifiedDurMs = winnerStream.durationMs?.takeIf { it > 0L }
                        ?: referenceDurationMs
                        ?: curTrack.durationMs
                    // If we caught the wrong track near the start (or past the real song's length),
                    // restart cleanly at 0:00 so the listener hears the real song cleanly.
                    val targetPosMs = if (curPosMs < 15_000L || (verifiedDurMs != null && curPosMs >= verifiedDurMs - 3_000L)) {
                        0L
                    } else {
                        curPosMs
                    }
                    val wasPlaying = player.playWhenReady || player.isPlaying
                    val updatedTrack = if (winnerId != null) {
                        curTrack.copy(
                            videoId = winnerId,
                            internalTrackId = winnerId,
                            durationMs = verifiedDurMs ?: curTrack.durationMs,
                        )
                    } else {
                        // Swapped from a poisoned YouTube fallback to a verified Lossless stream:
                        // clear the rejected YouTube videoId so lyrics, canvas, and session persistence stay clean!
                        val clearPoisonedYt = !isLosslessStream && activeVideoId.isNotBlank() && curTrack.videoId == activeVideoId
                        if (clearPoisonedYt) {
                            curTrack.copy(videoId = null, internalTrackId = null, durationMs = verifiedDurMs ?: curTrack.durationMs)
                        } else {
                            curTrack.copy(durationMs = verifiedDurMs ?: curTrack.durationMs)
                        }
                    }
                    val updatedMediaItem = updatedTrack.toMediaItem(winnerStream)
                    if (isLosslessStream) {
                        losslessBypassMediaIds += updatedTrack.mediaIdKey()
                        losslessBypassMediaIds += updatedMediaItem.mediaId
                    }
                    registerPreparedStream(winnerStream)
                    stagePendingQuality(updatedMediaItem.mediaId, winnerStream)
                    stagePendingQuality(updatedTrack.mediaIdKey(), winnerStream)
                    winnerId?.let { stagePendingQuality(it, winnerStream) }
                    publishResolvedQuality(winnerStream, expectedMediaId = updatedTrack.mediaIdKey())
                    cacheCurrentTrackStream(winnerStream)
                    if (winnerId != null) {
                        learnQueueVideoId(
                            index = currentIdx,
                            track = curTrack,
                            learnedVideoId = winnerId,
                            rematchedFromVideoId = activeVideoId.takeIf { it.isNotBlank() },
                            persistToPlaylists = chosenId != null,
                        )
                    }
                    resetPlayhead(targetPosMs, updatedTrack.playheadKey())
                    swappingMediaId = updatedMediaItem.mediaId
                    lastSeekTargetMs = targetPosMs
                    lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
                    replaceMediaItemPreservingShuffle(currentIdx, updatedMediaItem)
                    player.seekTo(currentIdx, targetPosMs)
                    player.prepare()
                    if (wasPlaying) player.play()
                    _state.update { live ->
                        if (live.currentIndex == currentIdx) {
                            live.copy(
                                current = updatedTrack,
                                durationMs = verifiedDurMs?.takeIf { it > 0L } ?: live.durationMs,
                                positionMs = targetPosMs,
                            )
                        } else live
                    }
                    android.util.Log.i(
                        "MusicPlayer",
                        "BeatMatch hot-replaced '$streamId' -> '${winnerId ?: winnerStream.cacheKey}' for '${track.title}' by '${track.artist}' at ${targetPosMs}ms",
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                android.util.Log.d("MusicPlayer", "BeatMatch verification skipped: ${e.message}")
            }
        }
    }

    internal fun publishResolvedQuality(resolved: ResolvedStream, expectedMediaId: String? = null) {
        if (expectedMediaId != null) {
            val current = _state.value.current
            val currentMediaId = current?.mediaIdKey()
            val matches = currentMediaId == expectedMediaId ||
                current?.videoId == expectedMediaId ||
                (playerDelegate.isInitialized() && player.currentMediaItem?.mediaId == expectedMediaId)
            if (current != null && !matches) {
                android.util.Log.d(
                    "MusicPlayer",
                    "Quality Pill: ignoring publishResolvedQuality for non-current track (expected=$expectedMediaId, current=$currentMediaId)",
                )
                return
            }
        }
        android.util.Log.i(
            "MusicPlayer",
            "Quality Pill: publishResolvedQuality(codec=${resolved.audioCodec}, depth=${resolved.bitDepth}, rate=${resolved.samplingRateKHz}kHz, kbps=${resolved.bitrateKbps}, isLossless=${resolved.isLossless})",
        )
        val seedMs = resolved.durationMs ?: resolved.youtubeCandidate?.durationMs
            ?: _state.value.current?.durationMs ?: findKnownDuration(_state.value.current)
        _state.update {
            // Never let a generic-unknown stream ("AUDIO"/"LOCAL AUDIO" with
            // only a measured bitrate, no depth/rate) clobber an explicit
            // quality the same track already published (lossless depth/rate
            // or an explicit YouTube OPUS/AAC). Late duplicate publishes
            // (retry, transition republish, local retriever fallback) used to
            // flip "24-bit / 192 kHz" to "AUDIO 1343 kbps". Honest explicit
            // downgrades (e.g. retry falling back to YouTube OPUS) still apply.
            val incomingExplicit = isExplicitQuality(
                resolved.audioCodec, resolved.bitDepth, resolved.samplingRateKHz,
            )
            val currentExplicit = isExplicitQuality(
                it.audioCodec, it.bitDepth, it.samplingRateKHz,
            )
            if (currentExplicit && !incomingExplicit) {
                it.copy(
                    durationMs = if (it.durationMs <= 0L) seedMs?.takeIf { ms -> ms > 0 } ?: it.durationMs else it.durationMs,
                )
            } else {
                it.copy(
                    bitrateKbps = resolved.bitrateKbps,
                    audioCodec = resolved.audioCodec,
                    isLossless = resolved.isLossless,
                    bitDepth = resolved.bitDepth,
                    samplingRateKHz = if (isSpatialAudioCodec(resolved.audioCodec)) {
                        48.0
                    } else {
                        // The freshly resolved stream's explicit sample rate MUST take priority over
                        // any residual or standby decodedSampleRateHz from previous tracks/decoders.
                        resolved.samplingRateKHz
                            ?: (if (decodedSampleRateHz > 0) decodedSampleRateHz / 1000.0 else it.samplingRateKHz)
                    },
                    // Seed the progress denominator the moment the stream
                    // resolves instead of waiting for ExoPlayer to parse the
                    // container (which can lag 30-40s on throttled URLs and left
                    // the bar frozen at 0:00 with seeking disabled). The ticker
                    // swaps in the exact player duration once known.
                    durationMs = if (it.durationMs <= 0L) seedMs?.takeIf { ms -> ms > 0 } ?: it.durationMs else it.durationMs,
                )
            }
        }
        rememberKnownDuration(_state.value.current?.mediaIdKey(), seedMs)
        rememberTrackDuration(_state.value.current, seedMs)
        updateBitPerfectState()
        if (isSpatialAudioCodec(resolved.audioCodec)) {
            onMain { applyDacRoutingFor(currentSourceRateHz()) }
        }
    }

    private fun isWorthSwapping(current: ResolvedStream, candidate: ResolvedStream): Boolean {
        // Dolby Atmos candidate beats a lossy non-Atmos stream (Dolby
        // selected => play Dolby), but NEVER a lossless / hi-res stream: a
        // spatial remix must not replace stereo lossless via background
        // upgrade. Dolby plays only when chosen up front.
        if (candidate.audioCodec == "DOLBY ATMOS") {
            return current.audioCodec != "DOLBY ATMOS" && !current.isLossless
        }
        // Lossless candidate beats lossy stream
        if (candidate.isLossless && !current.isLossless) {
            return true
        }
        // Hi-Res candidate beats CD lossless
        if (candidate.isLossless && current.isLossless) {
            val candDepth = candidate.bitDepth ?: 16
            val currDepth = current.bitDepth ?: 16
            val candRate = candidate.samplingRateKHz ?: 44.1
            val currRate = current.samplingRateKHz ?: 44.1
            if (candDepth > currDepth || candRate > currRate) return true
        }
        // Do NOT hop between two lossy streams mid-song (e.g. YouTube 160k Opus -> 320k MP3);
        // mid-song promotions are reserved for genuine Lossless / Hi-Res / Dolby Atmos upgrades.
        return false
    }

    private fun ResolvedStream.qualityInfo(): StreamQualityInfo {
        val youtube = youtubeCandidate
        return StreamQualityInfo(
            isLocal = cacheKey.startsWith("local:") || cacheKey.startsWith("offline:"),
            isYouTube = youtube != null,
            youtubeWithinDataSaver = youtube?.meetsBitrateLimit(StreamingQualityPolicy.DATA_SAVER_MAX_BPS) == true,
            youtubeWithin320 = youtube?.meetsBitrateLimit(StreamingQualityPolicy.MP3_320_MAX_BPS) == true,
            isSpatial = isSpatialAudioCodec(audioCodec),
            providerTier = qualityTier?.takeIf { youtube == null },
            isLossless = isLossless,
            bitDepth = bitDepth,
            samplingRateKHz = samplingRateKHz,
            bitrateKbps = bitrateKbps,
        )
    }

    private fun streamQualityTier(stream: ResolvedStream): Int = StreamingQualityPolicy.tierOf(stream.qualityInfo())

    internal fun isStreamAllowedForQuality(
        stream: ResolvedStream,
        requestedQuality: Int,
        misc: MiscSettings,
    ): Boolean = StreamingQualityPolicy.isAllowed(
        stream = stream.qualityInfo(),
        requested = requestedQuality,
        effective = effectiveLosslessQuality(misc, requestedQuality),
    )

    private fun shouldAdaptStreamQuality(
        current: ResolvedStream,
        candidate: ResolvedStream,
        requestedQuality: Int,
        misc: MiscSettings,
    ): Boolean {
        if (current.cacheKey == candidate.cacheKey || !isStreamAllowedForQuality(candidate, requestedQuality, misc)) return false
        if (!isStreamAllowedForQuality(current, requestedQuality, misc)) return true
        if (requestedQuality == LosslessMusicApi.QUALITY_DATA_SAVER) return false
        return StreamingQualityPolicy.rank(streamQualityTier(candidate)) > StreamingQualityPolicy.rank(streamQualityTier(current)) ||
            isWorthSwapping(current, candidate)
    }

    /**
     * Locked only while a transition is actually running (fade, AutoMix arm or
     * blend, another hot-swap) or near the end of the track. A standby that is
     * merely pre-buffering the next song is released by the swap instead:
     * it is armed for most of every track, so treating it as a lock blocked
     * every promotion and every profile downgrade.
     */
    @MainThread
    private fun isStreamSwapLocked(allowLateSwap: Boolean = false): Boolean {
        if (!playerDelegate.isInitialized() || hotSwapActive) return true
        val p = player
        val dur = p.duration
        val pos = p.currentPosition
        if (!allowLateSwap && dur > 0L && pos > dur - 30_000L) return true
        return isTransitionRunning()
    }

    /**
     * AutoMix reports ARMED from 25% of the track onward, which is a plan, not
     * a transition. Only a blend, or the approach to its splice point, counts.
     */
    @MainThread
    private fun isTransitionRunning(): Boolean {
        if (outgoingPlayer != null || _state.value.isCrossfading) return true
        val mix = autoMixCoordinator.get().telemetry.value
        if (mix.isBlendingActive) return true
        if (!mix.isArmedOrBlending || !playerDelegate.isInitialized()) return false
        val spliceAt = mix.spliceStartPositionMs
        return spliceAt > 0L && spliceAt - player.currentPosition < AUTOMIX_SWAP_GUARD_MS
    }

    /** Drops an idle pre-buffered standby; the progress tick re-arms it later. */
    @MainThread
    private fun releaseIdleStandby(reason: String): Boolean {
        if (!crossfadeStandbyArmed && !crossfadeStandbyPreparing) return true
        if (isTransitionRunning() || hotSwapActive) return false
        crossfadeStandbyArmed = false
        crossfadeStandbyPreparing = false
        currentStandby()?.let { standby ->
            standby.stop()
            standby.clearMediaItems()
        }
        standbyQueue = emptyList()
        standbyIndex = C.INDEX_UNSET
        android.util.Log.i("MusicPlayer", "[STREAM UPGRADE] released idle standby: $reason")
        return true
    }

    /**
     * Evicts IP-bound stream URLs and stale sockets when the device moves between
     * networks (e.g. leaving home Wi-Fi onto Cellular Data).
     */
    @MainThread
    private fun onNetworkRouteChanged() {
        lastNetworkRouteChangeAtMs = SystemClock.elapsedRealtime()
        runCatching { http.connectionPool.evictAll() }
        runCatching { mediaHttpClient.connectionPool.evictAll() }
        innerTube.onNetworkRouteChanged()
        streamResolver.cache.clear()
        refreshedYouTubeUrls.clear()
        losslessBypassMediaIds.clear()
        unavailableMediaIds.clear()
        unavailableAttemptCounts.clear()
        errorRetryCount = 0

        if (!playerDelegate.isInitialized() || isCasting) return
        val live = player
        if (!live.playWhenReady) {
            networkChangedWhilePaused = true
        }
        val currentIdx = live.currentMediaItemIndex
        val currentCacheKey = live.currentMediaItem?.localConfiguration?.customCacheKey
        val activeStream = currentCacheKey?.let(preparedStreams::get)
            ?: preparedStreams.values.firstOrNull { it.url == live.currentMediaItem?.localConfiguration?.uri?.toString() }

        // If playback is paused on a remote stream when the network switches (e.g. Cellular in Tesla
        // -> Home Wi-Fi), drop the old IP-bound URL immediately so the next resume() re-resolves
        // cleanly on the new network without hanging on a dead socket.
        if (!live.playWhenReady && currentCacheKey != null &&
            !currentCacheKey.startsWith("local:") && !currentCacheKey.startsWith("offline:")
        ) {
            preparedStreams.remove(currentCacheKey)
        }

        // Proactively mint a fresh same-itag YouTube stream URL on the NEW network IP while
        // buffered audio keeps playing, so the next 512 KB chunk in ChunkedRangeDataSource swaps
        // seamlessly in 0ms without hitting a 403 stall!
        val activeYt = activeStream?.youtubeCandidate
        val activeUrl = activeStream?.url
        if (activeYt != null && !activeUrl.isNullOrBlank() && activeYt.itag != null && (activeYt.contentLength ?: 0L) > 0L) {
            youtubeCandidateByUrl[activeUrl] = activeYt
            applicationScope.launch(Dispatchers.IO) {
                val fresh = withTimeoutOrNull(SEAMLESS_URL_REFRESH_TIMEOUT_MS) {
                    runCatching { innerTube.resolveAudioStream(activeYt.videoId) }.getOrNull()
                }
                if (fresh != null &&
                    fresh.itag == activeYt.itag &&
                    fresh.contentLength == activeYt.contentLength &&
                    fresh.url != activeUrl
                ) {
                    val replacement = ChunkedRangeDataSource.Replacement(
                        uri = Uri.parse(fresh.url),
                        requestHeaders = fresh.requestHeaders + ("User-Agent" to fresh.userAgent),
                    )
                    refreshedYouTubeUrls[activeUrl] = replacement
                    youtubeCandidateByUrl[fresh.url] = fresh
                    android.util.Log.i("MusicPlayer", "[SEAMLESS] Pre-warmed new-IP YouTube URL for ${activeYt.videoId} on route handoff")
                }
            }
        }
        // Drop pre-resolved URLs for non-current items so they re-resolve on the new IP
        preparedStreams.entries.removeIf { (key, stream) ->
            key != currentCacheKey && !key.startsWith("local:") && !key.startsWith("offline:") && stream.youtubeCandidate != null
        }
        if (!isTransitionRunning() && !hotSwapActive) {
            releaseIdleStandby("network route changed")
            for (i in 0 until live.mediaItemCount) {
                if (i == currentIdx) continue
                val item = live.getMediaItemAt(i)
                val uri = item.localConfiguration?.uri ?: continue
                val cacheKey = item.localConfiguration?.customCacheKey
                val isLocalOrOffline = cacheKey?.startsWith("local:") == true ||
                    cacheKey?.startsWith("offline:") == true ||
                    uri.scheme == "file" || uri.scheme == "content" ||
                    item.mediaId.startsWith("local:")
                // Network changes must never invalidate a local file or an
                // offline module stream. Replacing those with placeholders was
                // causing the next downloaded track to re-resolve (and
                // potentially re-stream) right when Wi-Fi was turned off.
                if (!isLocalOrOffline && uri.scheme != "lastwave") {
                    val trk = item.toPlayableTrack()
                    consumePendingQuality(item.mediaId)
                    trk.videoId?.let(::consumePendingQuality)
                    replaceMediaItemPreservingShuffle(i, trk.toMediaItem())
                }
            }
            if (currentIdx in 0 until live.mediaItemCount) {
                preloadNextQueueItem(currentIdx)
            }
        }
    }

    /**
     * After a profile change or handoff, the next item (and an armed standby
     * holding it) may carry a stream above the new ceiling. Put it back to a
     * placeholder so it resolves under the active profile.
     */
    @MainThread
    private fun enforceProfileOnUpcoming() {
        if (!playerDelegate.isInitialized() || isTransitionRunning() || hotSwapActive) return
        val live = player
        val index = live.nextMediaItemIndex
        if (index == C.INDEX_UNSET || index !in 0 until live.mediaItemCount) return
        val item = live.getMediaItemAt(index)
        val stream = item.localConfiguration?.customCacheKey?.let(preparedStreams::get) ?: return
        val misc = latestPlaybackSettings
        val quality = selectedStreamingQuality(misc)
        if (isStreamAllowedForQuality(stream, quality, misc)) return
        if (standbyIndex == index || crossfadeStandbyArmed || crossfadeStandbyPreparing) {
            if (!releaseIdleStandby("upcoming stream above profile $quality")) return
        }
        val track = item.toPlayableTrack()
        consumePendingQuality(item.mediaId)
        track.videoId?.let(::consumePendingQuality)
        replaceMediaItemPreservingShuffle(index, track.toMediaItem())
        android.util.Log.i(
            "MusicPlayer",
            "[STREAM UPGRADE] upcoming '${track.title}' tier=${streamQualityTier(stream)} exceeds profile $quality; re-resolving",
        )
        preloadNextTrack(index, track)
    }

    /**
     * Stable identity of the two masters, not of their signed URLs. The cache
     * key already names the provider track/format; the codec/depth/rate guard
     * against reusing an offset across a different rendition of the same row.
     */
    private fun swapOffsetKey(
        track: PlayableTrack,
        current: ResolvedStream,
        candidate: ResolvedStream,
        durationMs: Long?,
    ): SwapOffsetKey = SwapOffsetKey(
        trackKey = listOfNotNull(
            track.mediaIdKey(),
            track.videoId?.takeIf { it.isNotBlank() },
            track.internalTrackId?.takeIf { it.isNotBlank() },
        ).joinToString("|"),
        currentSource = swapSourceKey(current),
        candidateSource = swapSourceKey(candidate),
        durationBucketSec = durationMs?.takeIf { it > 0L }?.div(5_000L)?.toInt(),
    )

    private fun swapSourceKey(stream: ResolvedStream): String {
        // YouTube's mediaCacheKey carries the signed URL's expiry, so it
        // changes on every refresh even though the master is identical. Use
        // the video/format identity instead; provider and local keys are
        // already stable.
        val identity = stream.youtubeCandidate?.let {
            "youtube:${it.videoId}:${it.itag ?: -1}:${it.isDrc}"
        } ?: stream.cacheKey
        return listOf(
            identity,
            stream.qualityTier ?: -1,
            stream.audioCodec.orEmpty(),
            stream.bitDepth ?: -1,
            stream.samplingRateKHz ?: -1.0,
        ).joinToString("|")
    }

    internal fun scheduleQualityUpgrade(
        track: PlayableTrack,
        expectedMediaId: String,
        generation: Long,
        currentStream: ResolvedStream,
        requestedQualityOverride: Int? = null,
    ): Boolean {
        val misc = latestPlaybackSettings
        val requestedQuality = requestedQualityOverride ?: selectedStreamingQuality(misc)
        val explicitlyChanging = requestedQualityOverride != null
        // Only "Fast start" upgrades to lossless mid-song: "Best quality first"
        // already gave lossless its chance at 0:00, "Never upgrade" never does.
        // Both still let a 96k stream recover to 320k, and a downgrade through.
        if (misc.hiResStart != HiResStart.FAST &&
            requestedQuality >= LosslessMusicApi.QUALITY_CD_LOSSLESS &&
            streamQualityTier(currentStream) < requestedQuality
        ) return false
        val aboveLimit = !isStreamAllowedForQuality(currentStream, requestedQuality, misc)
        val wantLossless = misc.preferLosslessStreaming && requestedQuality != LosslessMusicApi.QUALITY_YOUTUBE
        if (expectedMediaId == activeUpgradeMediaId && requestedQuality == activeUpgradeTargetQuality &&
            activeUpgradeJob?.isActive == true
        ) return false
        if (isStreamSwapLocked(allowLateSwap = aboveLimit)) return false
        // Data Saver is the floor: an allowed stream has nothing to promote to.
        if (!explicitlyChanging && requestedQuality == LosslessMusicApi.QUALITY_DATA_SAVER) return false
        if (!explicitlyChanging && (!wantLossless || currentStream.isLossless ||
                isSpatialAudioCodec(currentStream.audioCodec) || currentStream.cacheKey.startsWith("lossless:") ||
                currentStream.cacheKey.startsWith("local:") || currentStream.cacheKey.startsWith("offline:"))
        ) return false

        // Only attempt a single bounded search within 5-10s max so we fade once
        // to best quality or stay cleanly settled on the playing track.
        if (!aboveLimit && "${expectedMediaId}:$requestedQuality" in failedQualitySwitches) return false
        val inFlightLossless = activeUpgradeDeferred
        if (explicitlyChanging) inFlightLossless?.cancel()
        activeUpgradeDeferred = null

        activeUpgradeJob?.cancel()
        activeUpgradeMediaId = expectedMediaId
        activeUpgradeTargetQuality = requestedQuality
        val trace = QualitySwitchTrace(track.title, requestedQuality)
        var switchOutcome = "canceled"
        activeUpgradeJob = applicationScope.launch(Dispatchers.IO) {
            android.util.Log.i(
                "MusicPlayer",
                "[STREAM UPGRADE] starting for '${track.title}' quality=$requestedQuality",
            )
            var announced: QualitySwitch? = null
            try {
                // A promotion can wait until the active audio starts. A
                // downgrade may be needed to recover a stalled track.
                if (!aboveLimit) {
                    val started = withTimeoutOrNull(8_000L) {
                        withContext(Dispatchers.Main.immediate) {
                            while (generation == playRequestGeneration.get() &&
                                player.currentMediaItem?.mediaId == expectedMediaId
                            ) {
                                if (player.isPlaying && player.currentPosition > 0L) return@withContext true
                                delay(100L)
                            }
                            false
                        }
                    }
                    if (started != true) {
                        switchOutcome = "not-playing"
                        return@launch
                    }
                }
                trace.markResolveStart()
                fun candidateAllowed(candidate: ResolvedStream): Boolean {
                    val liveSettings = latestPlaybackSettings
                    return !candidate.isExpired() &&
                        isStreamAllowedForQuality(candidate, requestedQuality, misc) &&
                        isStreamAllowedForQuality(candidate, selectedStreamingQuality(liveSettings), liveSettings)
                }
                suspend fun resolveYoutubeCandidate(): ResolvedStream? = try {
                    resolveYoutubeTrackAudioStream(
                        track, track.videoId, claimPlayback = false, requestedQuality = requestedQuality,
                    )
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
                val expectedSec = (track.durationMs?.takeIf { it > 0L && it != 210_000L }
                    ?: currentStream.durationMs?.takeIf { it > 0L && it != 210_000L })
                    ?.div(1_000)
                    ?.toInt()
                val searchDeadlineMs = SystemClock.elapsedRealtime() + LOSSLESS_BACKGROUND_BUDGET_MS
                fun searchRemainingMs() = searchDeadlineMs - SystemClock.elapsedRealtime()
                var seed = inFlightLossless?.takeUnless { explicitlyChanging }?.let { pending ->
                    withTimeoutOrNull(searchRemainingMs().coerceAtLeast(1L)) {
                        runCatching { pending.await() }.getOrNull()
                    }
                }?.takeIf {
                    it.cacheKey.startsWith(losslessTrackCachePrefix(track)) && candidateAllowed(it) &&
                        isWorthSwapping(currentStream, it)
                }
                val youtubeFirst = !wantLossless || aboveLimit
                // A duration miss must not end the search. The addon drops
                // candidates outside its own ceiling when expected duration
                // is set, and a stream that still fails the 35s check is
                // excluded so the next candidate can be resolved.
                var upgraded: ResolvedStream? = null
                val maxAttempts = 1
                for (attempt in 1..maxAttempts) {
                    currentCoroutineContext().ensureActive()
                    if (generation != playRequestGeneration.get()) return@launch
                    while (!youtubeFirst && losslessMusicApi.isCoolingDown && searchRemainingMs() > 0L) delay(500L)
                    if (searchRemainingMs() <= 0L) break

                    upgraded = withTimeoutOrNull(searchRemainingMs()) {
                        selectDurationCompatibleUpgrade<ResolvedStream>(
                            expectedSec = expectedSec,
                            // Use UPGRADE_DURATION_TOLERANCE_SEC (35s) tolerance to account for intro/outro silence
                            toleranceSec = UPGRADE_DURATION_TOLERANCE_SEC,
                            urlOf = { it.url },
                            durationSecOf = { it.durationMs?.div(1_000)?.toInt() },
                            onRejected = { rejected ->
                                val candidateSec = rejected.durationMs?.div(1_000)?.toInt()
                                android.util.Log.w(
                                    "MusicPlayer",
                                    "[STREAM UPGRADE] Severe duration mismatch for '${track.title}': " +
                                        "expected ${expectedSec}s vs candidate ${candidateSec}s",
                                )
                            },
                        ) { excluded ->
                            currentCoroutineContext().ensureActive()
                            if (generation != playRequestGeneration.get()) return@selectDurationCompatibleUpgrade null
                            val pending = seed?.takeIf { it.url !in excluded }
                            seed = null
                            val youtube = if (youtubeFirst && excluded.isEmpty()) {
                                withTimeoutOrNull(8_000L) { resolveYoutubeCandidate() }?.takeIf(::candidateAllowed)
                            } else null
                            val lossless = if (pending == null && youtube == null && wantLossless) runCatching {
                                resolveLosslessTrackAudioStream(
                                    track = track,
                                    misc = misc,
                                    excludedLosslessUrls = excluded,
                                    expectedDurationSeconds = expectedSec,
                                    requestedQuality = requestedQuality,
                                )
                            }.getOrNull() else null
                            // No lossless for this track: a raised setting must
                            // still lift it off a bitrate-capped stream.
                            val uncapped = if (pending == null && youtube == null && lossless == null &&
                                explicitlyChanging && !youtubeFirst && excluded.isEmpty()
                            ) {
                                withTimeoutOrNull(8_000L) { resolveYoutubeCandidate() }
                            } else null
                            (pending ?: youtube ?: lossless ?: uncapped)?.takeIf(::candidateAllowed)
                        }
                    }

                    if (upgraded != null || attempt == maxAttempts || searchRemainingMs() <= 3_000L) break
                    android.util.Log.d("MusicPlayer", "[STREAM UPGRADE] Attempt $attempt did not resolve upgrade for '${track.title}', retrying in 3s while active track plays...")
                    delay(3_000L)
                }

                if (upgraded == null) {
                    switchOutcome = "no-candidate"
                    android.util.Log.i("MusicPlayer", "[STREAM UPGRADE] No upgrade stream found for '${track.title}' after retries")
                    return@launch
                }

                // Verify the upgraded stream is genuinely better than what is currently playing
                val candidateAccepted = candidateAllowed(upgraded) &&
                    if (explicitlyChanging) shouldAdaptStreamQuality(currentStream, upgraded, requestedQuality, misc)
                    else isWorthSwapping(currentStream, upgraded)
                if (!candidateAccepted) {
                    switchOutcome = "not-worth-swapping"
                    android.util.Log.i("MusicPlayer", "[STREAM UPGRADE] Stream for '${track.title}' not worth swapping (codec=${upgraded.audioCodec})")
                    return@launch
                }
                trace.markResolveEnd()

                currentCoroutineContext().ensureActive()
                if (generation != playRequestGeneration.get()) return@launch
                // YouTube's standard stream (-1) sits between Data Saver and the provider tiers.
                fun rank(stream: ResolvedStream) = streamQualityTier(stream).let {
                    if (it == LosslessMusicApi.QUALITY_YOUTUBE) LosslessMusicApi.QUALITY_DATA_SAVER * 2 + 1 else it * 2
                }
                val pendingSwitchBanner = QualitySwitch(
                    upgrade = rank(upgraded) > rank(currentStream),
                    title = qualityTitle(upgraded.audioCodec, upgraded.isLossless, upgraded.samplingRateKHz, upgraded.bitDepth),
                )

                val knownDur = upgraded.durationMs
                    ?: track.durationMs
                    ?: findKnownDuration(track)
                knownDur?.let { d ->
                    rememberKnownDuration(upgraded.cacheKey, d)
                    rememberKnownDuration(track.mediaIdKey(), d)
                    rememberTrackDuration(track, d)
                }
                registerPreparedStream(upgraded)
                logStreamEvent("stream-upgrade-cached", upgraded, retry = 0)

                // Check whether the active track is still playing and eligible for swap
                val currentPos = withContext(Dispatchers.Main.immediate) {
                    if (!playerDelegate.isInitialized()) return@withContext -1L
                    if (generation != playRequestGeneration.get()) return@withContext -1L
                    val currentIndex = player.currentMediaItemIndex
                    if (currentIndex !in 0 until player.mediaItemCount) return@withContext -1L
                    val currentItem = player.getMediaItemAt(currentIndex)
                    if (currentItem.mediaId != expectedMediaId && currentItem.mediaId != track.mediaIdKey()) return@withContext -1L

                    val pos = player.currentPosition
                    if (isStreamSwapLocked(allowLateSwap = aboveLimit)) {
                        android.util.Log.d("MusicPlayer", "[STREAM UPGRADE] Stream swap locked within 35s of track end or during pre-decoding/transition, omitting swap")
                        return@withContext -1L
                    }
                    pos
                }
                if (currentPos < 0L) {
                    switchOutcome = "swap-locked"
                    return@launch
                }

                // Same recording means same length as what is actually playing.
                // The search allows far more slack against catalogue metadata,
                // which let an edit, an extended cut or a dub of equal title in.
                // Not for a stream above the quality limit: leaving it is policy.
                val playingDurationMs = withContext(Dispatchers.Main.immediate) {
                    if (playerDelegate.isInitialized()) player.duration.takeIf { it > 0L } else null
                }
                val upgradedDurationMs = upgraded.durationMs?.takeIf { it > 0L }

                // If the currently playing stream was an unverified YouTube fallback that resolved
                // to the WRONG song (e.g. cold resume using a poisoned videoId, or MV intro/outro mismatch),
                // NEVER let SwapAlignment or playingDurationMs reject the genuine Lossless studio master!
                val beatTrackKey = com.lastwave.app.playback.resolve.BeatMatchVerifier.trackKey(track.title, track.artist)
                val cachedPreview = track.previewUrl?.takeIf { it.isNotBlank() }
                    ?: com.lastwave.app.playback.resolve.BeatMatchVerifier.cachedPreviewUrlFor(beatTrackKey)
                val currentYtId = currentStream.youtubeCandidate?.videoId.orEmpty()
                val isPlayingConfirmed = currentYtId.isNotBlank() &&
                    com.lastwave.app.playback.resolve.BeatMatchVerifier.confirmedVideoIdFor(cachedPreview, beatTrackKey) == currentYtId
                val catalogDurationMs = track.durationMs?.takeIf { it > 0L && it != 210_000L }
                    ?: iTunesSearchClient.peekCachedMatch(track.title, track.artist)?.trackTimeMillis?.takeIf { it > 0L }

                suspend fun canOverrideUnverifiedYoutubeFallback(candidate: ResolvedStream): Boolean {
                    if (currentStream.youtubeCandidate == null || !candidate.isLossless || isPlayingConfirmed) return false
                    if (currentYtId.isNotBlank() &&
                        currentYtId in com.lastwave.app.playback.resolve.BeatMatchVerifier.rejectedVideoIdsFor(cachedPreview, beatTrackKey)
                    ) return true
                    val candDur = candidate.durationMs?.takeIf { it > 0L }
                    val catalogMatchesCandidate = catalogDurationMs != null && candDur != null &&
                        kotlin.math.abs(candDur - catalogDurationMs) <= 4_000L &&
                        playingDurationMs != null &&
                        kotlin.math.abs(playingDurationMs - catalogDurationMs) > 6_000L
                    val previewToCheck = cachedPreview ?: run {
                        val sec = catalogDurationMs?.div(1_000L)?.toInt()?.takeIf { it > 0 }
                        iTunesSearchClient.searchBestMatch(track.title, track.artist, sec)?.previewUrl?.takeIf { it.isNotBlank() }
                            ?.also { com.lastwave.app.playback.resolve.BeatMatchVerifier.rememberPreviewUrl(beatTrackKey, it) }
                    }
                    if (!previewToCheck.isNullOrBlank()) {
                        val candUrl = if (candidate.mimeType == MimeTypes.APPLICATION_MPD) {
                            extractDirectDashAudioUrl(candidate.url)
                        } else candidate.url
                        if (candUrl != null) {
                            val verify = com.lastwave.app.playback.resolve.BeatMatchVerifier.verifyStreamAgainstPreview(
                                http = http,
                                cacheDir = File(appContext.cacheDir, "beat_match").apply { mkdirs() },
                                previewUrl = previewToCheck,
                                candidateUrl = candUrl,
                                candidateHeaders = candidate.requestHeaders,
                                candidateBitrateBps = com.lastwave.app.playback.resolve.BeatMatchVerifier.estimateCandidateBitrateBps(
                                    reportedBitrateKbps = candidate.bitrateKbps,
                                    isLossless = true,
                                    bitDepth = candidate.bitDepth,
                                    samplingRateKHz = candidate.samplingRateKHz,
                                ),
                                candidateCacheKey = candidate.cacheKey,
                                expectedCandidateDurationMs = catalogDurationMs ?: candDur,
                                isLosslessCandidate = true,
                                isUnmeteredNetwork = networkMonitor.isUnmetered(),
                            )
                            if (verify?.isRejectedDifferentBeat == true) return false
                            if (verify?.isConfirmedSameRecording == true) return true
                        }
                    }
                    return catalogMatchesCandidate
                }

                var overrideMismatchedYoutube = false
                if (!aboveLimit && playingDurationMs != null && upgradedDurationMs != null &&
                    kotlin.math.abs(playingDurationMs - upgradedDurationMs) > HOT_SWAP_MAX_LENGTH_DRIFT_MS
                ) {
                    if (canOverrideUnverifiedYoutubeFallback(upgraded)) {
                        overrideMismatchedYoutube = true
                        android.util.Log.i(
                            "MusicPlayer",
                            "[STREAM UPGRADE] '${track.title}': playing YouTube fallback (${playingDurationMs}ms) differs from verified lossless master (${upgradedDurationMs}ms); overriding onto lossless master",
                        )
                    } else {
                        switchOutcome = "length-mismatch"
                        android.util.Log.w(
                            "MusicPlayer",
                            "[STREAM UPGRADE] '${track.title}': candidate runs ${upgradedDurationMs}ms against " +
                                "${playingDurationMs}ms playing; not the same recording, keeping the playing stream",
                        )
                        runCatching { preparedStreams.remove(upgraded.cacheKey) }
                        return@launch
                    }
                }

                // Skip the expensive 2x 4x-speed PCM alignment probe on cellular or
                // when buffer runway is below 15s (or when overriding a mismatched YouTube stream)
                // so background decoding never starves live playback or vetoes a verified recovery.
                val runwayMs = withContext(Dispatchers.Main.immediate) {
                    if (playerDelegate.isInitialized()) player.bufferedPosition - player.currentPosition else 0L
                }
                val isCellularRoute = networkMonitor.activeRoute.value.isCellular
                val probeWanted = !isCellularRoute &&
                    runwayMs >= HOT_SWAP_PROBE_MIN_RUNWAY_MS &&
                    !aboveLimit &&
                    !overrideMismatchedYoutube

                // Validation (12 s buffered past the live edge) and the source
                // offset probe are independent. On a normal-memory device they
                // run together; on a low-RAM device they stay sequential so the
                // extra decoders cannot starve the live player.
                fun logDifferentAudio(candidate: ResolvedStream) = android.util.Log.w(
                    "MusicPlayer",
                    "[STREAM UPGRADE] '${track.title}': ${candidate.audioCodec} candidate is different audio " +
                        "(language, version or master); keeping the playing stream",
                )
                suspend fun validateAndMeasure(
                    candidate: ResolvedStream,
                    candidateDurationMs: Long?,
                ): Pair<Boolean, SwapLagChoice?> {
                    val key = swapOffsetKey(track, currentStream, candidate, candidateDurationMs)
                    val cached = swapOffsetCache.get(key)
                    if (cached != null || !probeWanted) {
                        trace.markValidationStart()
                        val ok = auditionStream(
                            track = track,
                            upgraded = candidate,
                            targetPositionMs = currentPos,
                            expectedDurationMs = candidateDurationMs,
                            generation = generation,
                        )
                        trace.markValidationEnd()
                        if (cached != null) {
                            trace.markProbeStart()
                            trace.markProbeEnd(cached, null, cacheHit = true)
                            android.util.Log.i(
                                "MusicPlayer",
                                "[STREAM UPGRADE] offset cache hit for '${track.title}': ${cached}ms",
                            )
                            return ok to SwapLagChoice(cached, null, cacheHit = true)
                        }
                        return ok to null
                    }
                    if (!swapProbesConcurrent || aboveLimit) {
                        trace.markValidationStart()
                        val ok = auditionStream(
                            track = track,
                            upgraded = candidate,
                            targetPositionMs = currentPos,
                            expectedDurationMs = candidateDurationMs,
                            generation = generation,
                        )
                        trace.markValidationEnd()
                        if (!ok) return false to null
                        if (aboveLimit) {
                            // A downgrade can be rescuing a track whose buffer is
                            // nearly gone; re-check after the audition because
                            // the probe now costs the remaining runway.
                            val runwayNow = withContext(Dispatchers.Main.immediate) {
                                if (playerDelegate.isInitialized()) {
                                    player.bufferedPosition - player.currentPosition
                                } else {
                                    0L
                                }
                            }
                            if (runwayNow < HOT_SWAP_PROBE_MIN_RUNWAY_MS) return true to null
                        }
                        trace.markProbeStart()
                        val verdict = measureSwapLagMs(track, currentStream, candidate, currentPos, generation)
                        val measured = (verdict as? SwapAlignmentVerdict.Same)?.match
                        trace.markProbeEnd(measured?.lagMs, measured?.confidence, cacheHit = false)
                        if (!aboveLimit && verdict is SwapAlignmentVerdict.Different) {
                            if (canOverrideUnverifiedYoutubeFallback(candidate)) {
                                android.util.Log.i(
                                    "MusicPlayer",
                                    "[STREAM UPGRADE] '${track.title}': overriding mismatched YouTube fallback with verified lossless master",
                                )
                                return true to null
                            }
                            logDifferentAudio(candidate)
                            return false to null
                        }
                        measured?.let {
                            swapOffsetCache.put(key, it.lagMs, it.confidence)
                        }
                        return true to measured?.let { SwapLagChoice(it.lagMs, it.confidence, cacheHit = false) }
                    }
                    return coroutineScope {
                        trace.markValidationStart()
                        trace.markProbeStart()
                        val audition = async {
                            auditionStream(
                                track = track,
                                upgraded = candidate,
                                targetPositionMs = currentPos,
                                expectedDurationMs = candidateDurationMs,
                                generation = generation,
                            )
                        }
                        val probe = async {
                            measureSwapLagMs(track, currentStream, candidate, currentPos, generation)
                        }
                        val ok = audition.await()
                        trace.markValidationEnd()
                        val verdict = if (ok) {
                            probe.await()
                        } else {
                            probe.cancel()
                            SwapAlignmentVerdict.Unknown
                        }
                        val measured = (verdict as? SwapAlignmentVerdict.Same)?.match
                        trace.markProbeEnd(measured?.lagMs, measured?.confidence, cacheHit = false)
                        if (!aboveLimit && verdict is SwapAlignmentVerdict.Different) {
                            if (canOverrideUnverifiedYoutubeFallback(candidate)) {
                                android.util.Log.i(
                                    "MusicPlayer",
                                    "[STREAM UPGRADE] '${track.title}': overriding mismatched YouTube fallback with verified lossless master",
                                )
                                return@coroutineScope ok to null
                            }
                            logDifferentAudio(candidate)
                            return@coroutineScope false to null
                        }
                        measured?.let {
                            swapOffsetCache.put(key, it.lagMs, it.confidence)
                        }
                        ok to measured?.let { SwapLagChoice(it.lagMs, it.confidence, cacheHit = false) }
                    }
                }

                // Pre-audition on silent background player before touching active playback
                var swapCandidate = upgraded
                val firstAttempt = validateAndMeasure(swapCandidate, knownDur)
                var auditionSuccess = firstAttempt.first
                var lagChoice = firstAttempt.second
                if (!auditionSuccess && upgraded.audioCodec == "DOLBY ATMOS") {
                    // Immersive mix proved unplayable here: fall back to
                    // stereo lossless via the same hot-swap path so the track
                    // still promotes off lossy instead of sticking on it.
                    android.util.Log.w("MusicPlayer", "[STREAM UPGRADE] Immersive audition failed for '${track.title}'; trying stereo fallback via hot-swap")
                    val stereoCandidate = runCatching {
                        resolveLosslessTrackAudioStream(
                            track,
                            misc,
                            excludedLosslessUrls = emptySet(),
                            expectedDurationSeconds = expectedSec,
                            requestedQuality = if (requestedQuality == LosslessMusicApi.QUALITY_DOLBY_ATMOS) {
                                LosslessMusicApi.QUALITY_MAX_HI_RES
                            } else {
                                requestedQuality
                            },
                        )
                    }.getOrNull()
                    if (stereoCandidate != null && candidateAllowed(stereoCandidate) &&
                        (aboveLimit || isWorthSwapping(currentStream, stereoCandidate))
                    ) {
                        val stereoKnownDur = stereoCandidate.durationMs ?: knownDur
                        registerPreparedStream(stereoCandidate)
                        val stereoAttempt = validateAndMeasure(stereoCandidate, stereoKnownDur)
                        if (stereoAttempt.first) {
                            swapCandidate = stereoCandidate
                            auditionSuccess = true
                            lagChoice = stereoAttempt.second
                        }
                    }
                }
                if (!auditionSuccess) {
                    switchOutcome = "validation-failed"
                    android.util.Log.w("MusicPlayer", "[STREAM UPGRADE] Audition failed for '${track.title}'; retaining active stream without interruption")
                    // Never cut audio for a failed probe: drop the bad
                    // rendition so a later retry doesn't reuse it.
                    runCatching { preparedStreams.remove(swapCandidate.cacheKey) }
                    runCatching { mediaCache.removeResource(swapCandidate.cacheKey) }
                    return@launch
                }

                currentCoroutineContext().ensureActive()
                if (generation != playRequestGeneration.get()) return@launch

                val alignedLagMs = lagChoice?.lagMs ?: 0L
                android.util.Log.i(
                    "MusicPlayer",
                    "[STREAM UPGRADE] source offset ${alignedLagMs}ms" +
                        (lagChoice?.confidence?.let { " confidence=${"%.2f".format(it)}" } ?: "") +
                        (if (lagChoice?.cacheHit == true) " (cached)" else ""),
                )

                trace.markAlignmentStart()
                // Only show the quality-switch pill once the new stream is validated
                // and ready to commit, never while searching or probing.
                announced = QualitySwitch(
                    upgrade = pendingSwitchBanner.upgrade,
                    title = qualityTitle(swapCandidate.audioCodec, swapCandidate.isLossless, swapCandidate.samplingRateKHz, swapCandidate.bitDepth),
                )
                _state.update { it.copy(qualitySwitch = announced) }
                // Perform seamless swap on Main thread with cached bytes ready
                withContext(Dispatchers.Main.immediate) {
                    if (generation != playRequestGeneration.get()) {
                        switchOutcome = "aborted"
                        return@withContext
                    }
                    if (!candidateAllowed(swapCandidate)) {
                        switchOutcome = "candidate-changed"
                        return@withContext
                    }
                    if (!playerDelegate.isInitialized()) {
                        switchOutcome = "player-released"
                        return@withContext
                    }
                    val currentIndex = player.currentMediaItemIndex
                    if (currentIndex !in 0 until player.mediaItemCount) {
                        switchOutcome = "queue-changed"
                        return@withContext
                    }
                    val currentItem = player.getMediaItemAt(currentIndex)
                    if (currentItem.mediaId != expectedMediaId && currentItem.mediaId != track.mediaIdKey()) {
                        switchOutcome = "track-changed"
                        return@withContext
                    }

                    if (isStreamSwapLocked(allowLateSwap = aboveLimit) ||
                        !releaseIdleStandby("swap to ${swapCandidate.audioCodec}")
                    ) {
                        switchOutcome = "swap-locked"
                        android.util.Log.d("MusicPlayer", "[STREAM UPGRADE] Stream swap locked near track end or during a transition, omitting swap")
                        return@withContext
                    }

                    val outcome = overlapSwapToStandby(track, swapCandidate, currentIndex, generation, alignedLagMs) {
                        candidateAllowed(swapCandidate)
                    }
                    if (outcome is OverlapSwap.Swapped) {
                        trace.markAlignmentEnd(outcome.rounds, outcome.driftMs)
                        trace.markFadeStart()
                        switchOutcome = "swapped"
                        if (!aboveLimit) {
                            qualityUpgradedMediaIds += expectedMediaId
                            qualityUpgradedMediaIds += track.mediaIdKey()
                        }
                        cacheCurrentTrackStream(swapCandidate)
                        return@withContext
                    }
                    // Replacing the item under a playing track is an audible gap.
                    // It is only for a player that is silent anyway (paused,
                    // stalled) or an output that cannot run two decks.
                    if (outcome is OverlapSwap.Failed && player.isPlaying) {
                        switchOutcome = "alignment-failed:${outcome.reason}"
                        android.util.Log.w(
                            "MusicPlayer",
                            "[STREAM UPGRADE] Overlap swap could not line up for '${track.title}' " +
                                "(${outcome.reason}); keeping the playing stream",
                        )
                        return@withContext
                    }
                    trace.markAlignmentEnd(0, 0L)
                    trace.markFadeStart()
                    if (generation != playRequestGeneration.get()) return@withContext
                    if (player.currentMediaItemIndex != currentIndex || !candidateAllowed(swapCandidate) ||
                        isStreamSwapLocked(allowLateSwap = aboveLimit)
                    ) return@withContext

                    val playWhenReady = player.playWhenReady
                    val updatedMediaItem = track.toMediaItem(swapCandidate)
                    // Exact, not nearest sync point: the swap must land on the same audio.
                    val swapTargetMs = (player.currentPosition + alignedLagMs).coerceAtLeast(0L)
                    val swappedPlayer = player
                    swappedPlayer.setSeekParameters(SeekParameters.EXACT)

                    // Same song, same position, better source: mark so the
                    // transition callback doesn't treat it as a new track.
                    swappingMediaId = updatedMediaItem.mediaId
                    registerPreparedStream(swapCandidate)
                    stagePendingQuality(updatedMediaItem.mediaId, swapCandidate)
                    stagePendingQuality(track.mediaIdKey(), swapCandidate)
                    track.videoId?.let { stagePendingQuality(it, swapCandidate) }
                    val prevVolume = AudioFocusPolicy.sanitizedVolume(
                        runCatching { player.volume }.getOrDefault(appVolume),
                        AudioFocusPolicy.sanitizedVolume(appVolume),
                    )
                    // The output reopens for the new stream; a ramp makes that a dip, not a click.
                    for (i in HOT_SWAP_INPLACE_FADE_STEPS - 1 downTo 0) {
                        player.volume = prevVolume * i / HOT_SWAP_INPLACE_FADE_STEPS
                        delay(HOT_SWAP_INPLACE_FADE_STEP_MS)
                    }
                    if (generation != playRequestGeneration.get() || player.currentMediaItemIndex != currentIndex) {
                        player.volume = prevVolume
                        switchOutcome = "aborted"
                        return@withContext
                    }
                    lastSeekTargetMs = swapTargetMs
                    lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
                    replaceMediaItemPreservingShuffle(currentIndex, updatedMediaItem)
                    player.seekTo(currentIndex, swapTargetMs)
                    player.prepare()
                    if (playWhenReady) {
                        player.play()
                    }
                    applicationScope.launch(Dispatchers.Main.immediate) {
                        withTimeoutOrNull(HOT_SWAP_READY_TIMEOUT_MS) {
                            while (swappedPlayer.playbackState == Player.STATE_BUFFERING) delay(20L)
                        }
                        runCatching { swappedPlayer.setSeekParameters(SeekParameters.EXACT) }
                        delay(30L)
                        for (i in 1..HOT_SWAP_INPLACE_FADE_STEPS) {
                            if (generation != playRequestGeneration.get()) break
                            runCatching { player.volume = prevVolume * i / HOT_SWAP_INPLACE_FADE_STEPS }
                            delay(HOT_SWAP_INPLACE_FADE_STEP_MS)
                        }
                        if (generation == playRequestGeneration.get()) {
                            runCatching { player.volume = prevVolume }
                        }
                    }

                    // Update quality pill and signal path quality teller immediately
                    if (!aboveLimit) {
                        qualityUpgradedMediaIds += updatedMediaItem.mediaId
                        qualityUpgradedMediaIds += track.mediaIdKey()
                    }
                    publishResolvedQuality(swapCandidate, expectedMediaId = track.mediaIdKey())
                    cacheCurrentTrackStream(swapCandidate)
                    applyDacRoutingFor(dacRateFor(swapCandidate), swapCandidate.audioCodec)
                    updateBitPerfectState()

                    logStreamEvent("stream-upgrade-swapped", swapCandidate, retry = 0)
                    android.util.Log.i(
                        "MusicPlayer",
                        "[STREAM UPGRADE] Seamlessly hot-swapped '${track.title}' to ${swapCandidate.audioCodec} (${swapCandidate.bitrateKbps}kbps, ${swapCandidate.samplingRateKHz}kHz) at ${swapTargetMs}ms",
                    )
                    switchOutcome = "in-place"
                }
            } catch (cancellation: CancellationException) {
                switchOutcome = "canceled"
                currentCoroutineContext().ensureActive()
            } catch (e: Throwable) {
                switchOutcome = "error:${e.javaClass.simpleName}"
                android.util.Log.w("MusicPlayer", "[STREAM UPGRADE] Exception upgrading '${track.title}': ${e.message}")
            } finally {
                if (switchOutcome != "swapped" &&
                    switchOutcome != "in-place" &&
                    switchOutcome != "canceled" &&
                    switchOutcome != "aborted" &&
                    switchOutcome != "track-changed" &&
                    switchOutcome != "queue-changed" &&
                    switchOutcome != "not-playing"
                ) {
                    failedQualitySwitches += "${expectedMediaId}:$requestedQuality"
                    failedQualitySwitches += "${track.mediaIdKey()}:$requestedQuality"
                }
                trace.finish(switchOutcome)?.let { report ->
                    val line = report.logLine()
                    android.util.Log.i("LastWaveSwitch", line)
                    PlaybackDiagnostics.event("QualitySwitch", line)
                }
                // Only its own: a newer switch may already be showing.
                _state.update { if (it.qualitySwitch === announced) it.copy(qualitySwitch = null) else it }
            }
        }
        return true
    }

    /** A muted player with the real decode path, for testing a stream off-air. */
    private fun buildSilentPlayer(probe: SwapPcmProbe? = null): ExoPlayer {
        val resolvingFactory = ResolvingDataSource.Factory(playbackDataSourceFactory) { dataSpec ->
            val stream = dataSpec.key?.let(preparedStreams::get)
                ?: preparedStreams.values.firstOrNull { it.url == dataSpec.uri.toString() }
            if (stream != null) {
                dataSpec.buildUpon()
                    .setKey(stream.cacheKey)
                    .build()
                    .withRequestHeaders(mediaRequestHeaders(stream))
            } else {
                dataSpec
            }
        }
        // Same decode path as the active player: platform immersive
        // renderer ahead of software fallback so a spatial mix auditions
        // exactly as it would play. A bare factory without it fails
        // spatial manifests here while the main pipeline could play them.
        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink? {
                val sink = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)
                return if (sink != null && probe != null) TappingAudioSink(sink, probe) else sink
            }

            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>,
            ) {
                val immersiveRenderer = object : MediaCodecAudioRenderer(
                    context,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    audioSink,
                ) {
                    override fun supportsFormat(
                        mediaCodecSelector: MediaCodecSelector,
                        format: androidx.media3.common.Format,
                    ): Int {
                        val mime = format.sampleMimeType?.lowercase().orEmpty()
                        val isImmersive = mime.contains("eac3") || mime.contains("ec-3") ||
                            mime.contains("ac-3") || mime.contains("ac3") || mime.contains("ac4") ||
                            mime.contains("mha1") || mime.contains("mhm1")
                        if (!isImmersive) {
                            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
                        }
                        return super.supportsFormat(mediaCodecSelector, format)
                    }
                }
                out.add(immersiveRenderer)
                super.buildAudioRenderers(
                    context,
                    extensionRendererMode,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    audioSink,
                    eventHandler,
                    eventListener,
                    out,
                )
            }
        }.apply {
            setExtensionRendererMode(
                if (FfmpegCompat.isUsable && !forcePlatformDecoderFallback) {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                } else {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                },
            )
            setEnableDecoderFallback(true)
            setMediaCodecSelector(accurateAudioMediaCodecSelector)
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 15_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 1_500,
            )
            .build()

        return ExoPlayer.Builder(appContext, renderersFactory)
            .setMediaSourceFactory(createAudioMediaSourceFactory(resolvingFactory))
            .setLoadControl(loadControl)
            .setSeekParameters(SeekParameters.EXACT)
            .build().apply {
                playWhenReady = false
                volume = 0f
            }
    }

    private data class SwapLagChoice(val lagMs: Long, val confidence: Double?, val cacheHit: Boolean)

    /**
     * Measures how far apart the two masters are by decoding the same stretch of
     * both on silent players at high speed. [SwapAlignmentVerdict.Different] when
     * both had sound and it does not line up (another language, version or
     * master); Unknown when it can't be measured (undecodable passthrough,
     * silence, a slow network).
     */
    private suspend fun measureSwapLagMs(
        track: PlayableTrack,
        current: ResolvedStream,
        candidate: ResolvedStream,
        positionMs: Long,
        generation: Long,
    ): SwapAlignmentVerdict {
        if (outputIsSingleClient() || current.isExpired()) return SwapAlignmentVerdict.Unknown
        val captures = withContext(Dispatchers.Main) {
            preparedStreams[current.cacheKey] = current
            val currentProbe = SwapPcmProbe()
            val candidateProbe = SwapPcmProbe()
            val players = listOf(
                buildSilentPlayer(currentProbe) to track.toMediaItem(current),
                buildSilentPlayer(candidateProbe) to track.toMediaItem(candidate),
            )
            try {
                players.forEach { (probePlayer, item) ->
                    probePlayer.setMediaItem(item, positionMs)
                    probePlayer.setPlaybackSpeed(HOT_SWAP_PROBE_SPEED)
                    probePlayer.prepare()
                    probePlayer.playWhenReady = true
                }
                val finished = withTimeoutOrNull(HOT_SWAP_PROBE_TIMEOUT_MS) {
                    while (!(currentProbe.isComplete && candidateProbe.isComplete)) {
                        val failed = generation != playRequestGeneration.get() ||
                            currentProbe.unsupported || candidateProbe.unsupported ||
                            players.any { (probePlayer, _) -> probePlayer.playerError != null }
                        if (failed) return@withTimeoutOrNull false
                        delay(50L)
                    }
                    true
                } == true
                if (!finished) return@withContext null
                val reference = currentProbe.snapshot() ?: return@withContext null
                val target = candidateProbe.snapshot() ?: return@withContext null
                reference to target
            } finally {
                players.forEach { (probePlayer, _) -> runCatching { probePlayer.release() } }
            }
        } ?: return SwapAlignmentVerdict.Unknown
        return withContext(Dispatchers.Default) {
            SwapAlignment.compare(captures.first, captures.second)
        }
    }

    /**
     * A provider stream can stop serving mid-song: community addons expire or
     * drop a stream without saying when. The refused chunk is known while the
     * buffered audio is still playing, so the track crosses to YouTube now
     * instead of cutting when the buffer runs dry. The track then stays off the
     * provider until it is played again, or it would be promoted straight back.
     */
    @MainThread
    private fun rescueFailingProviderStream(live: ExoPlayer, error: java.io.IOException) {
        val item = live.currentMediaItem ?: return
        val stream = item.localConfiguration?.customCacheKey?.let(preparedStreams::get) ?: return
        if (stream.youtubeCandidate != null || stream.cacheKey.startsWith("local:") || stream.cacheKey.startsWith("offline:")) return
        val track = item.toPlayableTrack()
        if (!live.isPlaying || track.mediaIdKey() in losslessBypassMediaIds) return
        // Only a server's refusal: with the network down YouTube fails too.
        val refused = generateSequence<Throwable>(error) { it.cause }.take(8).any {
            it is HttpDataSource.InvalidResponseCodeException || it is java.io.FileNotFoundException
        }
        if (!refused) return
        val scheduled = scheduleQualityUpgrade(
            track = track,
            expectedMediaId = item.mediaId,
            generation = playRequestGeneration.get(),
            currentStream = stream,
            requestedQualityOverride = LosslessMusicApi.QUALITY_YOUTUBE,
        )
        if (!scheduled) return
        losslessBypassMediaIds += track.mediaIdKey()
        losslessBypassMediaIds += item.mediaId
        android.util.Log.w(
            "MusicPlayer",
            "[STREAM UPGRADE] provider stream refused a chunk for '${track.title}' with " +
                "${(live.bufferedPosition - live.currentPosition).coerceAtLeast(0L)}ms buffered; crossing to YouTube",
        )
    }

    /**
     * USB exclusive, the internal direct endpoint and a granted BIT_PERFECT
     * mixer each serve one client, so no second deck can play beside them.
     * Bit-Perfect over a shared mixer (Bluetooth, a refused direct open) can.
     */
    private fun outputIsSingleClient(): Boolean =
        exclusiveUsbOutput.isActive() || internalDirectOutput.isActive() ||
            audioSinks.any { runCatching { it.isPlatformBitPerfectConfigured() }.getOrDefault(false) }

    private sealed interface OverlapSwap {
        data class Swapped(val rounds: Int, val driftMs: Long) : OverlapSwap
        data object Unavailable : OverlapSwap
        data class Failed(val reason: String) : OverlapSwap
    }

    /**
     * Starts the upgraded stream muted on the standby, lines it up with the live
     * player, then fades across while both play the same audio. Audio never stops.
     * The live player is untouched unless the result is [OverlapSwap.Swapped].
     */
    @MainThread
    private suspend fun overlapSwapToStandby(
        track: PlayableTrack,
        candidate: ResolvedStream,
        index: Int,
        generation: Long,
        lagMs: Long,
        canCommit: () -> Boolean,
    ): OverlapSwap {
        val live = player
        // AutoMix only needs the standby inside its blend window, which
        // isStreamSwapLocked already keeps swaps out of. Excluding it here sent
        // every swap with AutoMix on down the in-place path, an audible cut.
        if (isCasting || outputIsSingleClient() || isOverlapMixActive || !live.isPlaying) {
            return OverlapSwap.Unavailable
        }
        val liveMediaId = live.currentMediaItem?.mediaId ?: return OverlapSwap.Unavailable
        val candidateItem = track.toMediaItem(candidate)
        val queue = (0 until live.mediaItemCount).map { i ->
            if (i == index) candidateItem else live.getMediaItemAt(i)
        }
        hotSwapActive = true
        registerPreparedStream(candidate)
        val standby = standbyOrCreate()
        var committed = false
        val alignStartedAtMs = SystemClock.elapsedRealtime()
        val rounds = StringBuilder()
        try {
            standby.volume = 0f
            standby.setAudioAttributes(live.audioAttributes, false)
            standby.playbackParameters = live.playbackParameters
            standby.setSeekParameters(SeekParameters.EXACT)
            standby.pause()
            // The sink still holds the rate routed for the playing stream, and
            // opened a 24/96 upgrade at 48 kHz. Null opens at the stream's own rate.
            val standbySink = playerToSink[standby]
            standbySink?.setOutputSampleRateOverride(null)
            // Media3 sizes the AudioTrack for 8x speed (2.7 s here, 6 s over
            // Bluetooth), and a skip only shows once that much has played out:
            // two skips were 6.5 s of an 8.5 s line-up. Sized for the speed in
            // use, the muted deck starts sooner and a skip lands in well under
            // a second. The deck keeps this track's buffer after it goes live.
            standbySink?.outputBufferSizing?.speedHeadroom = live.playbackParameters.speed.coerceAtLeast(1f).toDouble()
            standby.setMediaItems(queue, index, (live.currentPosition + lagMs + HOT_SWAP_SEEK_LEAD_MS).coerceAtLeast(0L))
            standby.prepare()

            fun stillValid() = generation == playRequestGeneration.get() && player === live && live.isPlaying &&
                live.currentMediaItem?.mediaId == liveMediaId && standby.playerError == null &&
                standby.playbackState != Player.STATE_IDLE && canCommit()

            suspend fun awaitStandby(playing: Boolean): Boolean = withTimeoutOrNull(HOT_SWAP_READY_TIMEOUT_MS) {
                while (if (playing) !standby.isPlaying else standby.playbackState != Player.STATE_READY) {
                    if (!stillValid()) return@withTimeoutOrNull false
                    delay(10L)
                }
                true
            } == true

            if (!awaitStandby(playing = false)) return OverlapSwap.Failed("standby-not-ready")
            rounds.append("ready@").append(SystemClock.elapsedRealtime() - alignStartedAtMs).append(", ")
            standby.play()

            // A seek lands anywhere within about 100 ms, an audible double hit
            // in the fade. So a seek only has to land the muted deck behind,
            // and the deck then drops exactly the audio it is short of. Its
            // position is a blend for up to about 1.5 s after its output starts
            // (read at 1 s it was 10-25 ms off), and one read is only as fine
            // as each player's 10 ms work tick. The settle therefore never ends
            // before HOT_SWAP_SETTLE_MIN_MS, then ends as soon as two averaged
            // drift windows agree; the full HOT_SWAP_SETTLE_MS remains the
            // ceiling for outputs (Bluetooth) where the clock keeps moving.
            suspend fun readDriftMs(reads: Int = HOT_SWAP_DRIFT_READS): Long? {
                var sum = 0L
                repeat(reads) { index ->
                    if (!stillValid()) return null
                    sum += live.currentPosition + lagMs - standby.currentPosition
                    if (index < reads - 1) delay(HOT_SWAP_DRIFT_READ_GAP_MS)
                }
                return sum / reads
            }

            suspend fun awaitSettled(maxMs: Long): Boolean {
                if (maxMs <= 0L) return true
                val detector = SwapSettleDetector(
                    toleranceMs = HOT_SWAP_SETTLE_STABLE_MS,
                    stableReads = HOT_SWAP_SETTLE_STABLE_READS,
                )
                val startedAtMs = SystemClock.elapsedRealtime()
                while (true) {
                    delay(HOT_SWAP_SETTLE_POLL_MS)
                    val sample = readDriftMs(HOT_SWAP_SETTLE_READS) ?: return false
                    val stable = detector.observe(sample)
                    val elapsedMs = SystemClock.elapsedRealtime() - startedAtMs
                    if (elapsedMs >= maxMs) return true
                    if (elapsedMs >= HOT_SWAP_SETTLE_MIN_MS && stable) {
                        android.util.Log.i(
                            "MusicPlayer",
                            "[STREAM UPGRADE] standby settled after ${elapsedMs}ms",
                        )
                        return true
                    }
                }
            }

            var seekLeadMs = HOT_SWAP_SEEK_LEAD_MS
            var settleMaxMs = HOT_SWAP_SETTLE_MS
            var driftMs = Long.MAX_VALUE
            var roundsUsed = 0
            for (round in 1..HOT_SWAP_ALIGN_ROUNDS) {
                roundsUsed = round
                if (!awaitStandby(playing = true)) return OverlapSwap.Failed("standby-not-playing")
                if (!awaitSettled(settleMaxMs)) return OverlapSwap.Failed("standby-settle")
                driftMs = readDriftMs() ?: return OverlapSwap.Failed("standby-position-lost")
                // Drift and when it was read: says which round the time went to.
                rounds.append(driftMs).append('@').append(SystemClock.elapsedRealtime() - alignStartedAtMs)
                if (kotlin.math.abs(driftMs) <= HOT_SWAP_ALIGNED_MS || round == HOT_SWAP_ALIGN_ROUNDS) break
                if (driftMs in 1..HOT_SWAP_SKIP_MAX_MS && standbySink != null) {
                    rounds.append(" skip, ")
                    standbySink.skipAhead(driftMs * 1_000L)
                    // The skip is heard, and the position steps, only once the
                    // audio already written has played out: 0.75 s on one
                    // output, 6 s over Bluetooth. A fixed 3 s wait read the old
                    // drift there, skipped again, and the second skip landed
                    // on the deck after it had gone live.
                    val unskippedMs = driftMs
                    val landed = withTimeoutOrNull(HOT_SWAP_SKIP_LAND_TIMEOUT_MS) {
                        var nowMs = unskippedMs
                        while (nowMs > unskippedMs / 2) nowMs = readDriftMs() ?: return@withTimeoutOrNull false
                        true
                    }
                    if (landed != true) return OverlapSwap.Failed("skip-not-landed")
                    settleMaxMs = 0L
                } else {
                    // Seeks take 0.3 s on one stream and 1 s on another; only a
                    // seek's own miss says which. Aim behind: a deck can skip
                    // forward but not back.
                    seekLeadMs = (seekLeadMs + driftMs - HOT_SWAP_LAND_BEHIND_MS).coerceIn(0L, HOT_SWAP_SEEK_LEAD_MAX_MS)
                    rounds.append(" seek +$seekLeadMs, ")
                    standby.seekTo(live.currentPosition + lagMs + seekLeadMs)
                    settleMaxMs = HOT_SWAP_SETTLE_MS
                }
            }
            android.util.Log.i("MusicPlayer", "[STREAM UPGRADE] align drift per round (ms): $rounds")
            if (kotlin.math.abs(driftMs) > HOT_SWAP_MAX_DRIFT_MS) {
                android.util.Log.w("MusicPlayer", "[STREAM UPGRADE] Could not align standby (drift ${driftMs}ms)")
                return OverlapSwap.Failed("drift-${driftMs}ms")
            }
            val sameQueue = standby.mediaItemCount == live.mediaItemCount &&
                (0 until live.mediaItemCount).all { i ->
                    i == index || standby.getMediaItemAt(i).mediaId == live.getMediaItemAt(i).mediaId
                }
            if (!sameQueue) return OverlapSwap.Failed("queue-changed")
            if (!stillValid()) return OverlapSwap.Failed("live-changed")

            val timeline = live.currentTimeline
            val order = mutableListOf<Int>()
            var cursor = timeline.getFirstWindowIndex(live.shuffleModeEnabled)
            while (cursor != C.INDEX_UNSET && order.size < live.mediaItemCount) {
                order.add(cursor)
                cursor = timeline.getNextWindowIndex(cursor, Player.REPEAT_MODE_OFF, live.shuffleModeEnabled)
            }
            if (order.size == standby.mediaItemCount) {
                runCatching { standby.setShuffleOrder(DefaultShuffleOrder(order.toIntArray(), Random.nextLong())) }
            }
            standby.shuffleModeEnabled = live.shuffleModeEnabled
            standby.repeatMode = live.repeatMode

            live.removeListener(listener)
            activePlayer = standby
            musicHapticsController.bindToPlayer(standby)
            musicHapticsController.onAudioSessionIdChanged(standby.audioSessionId)
            standby.addListener(listener)
            committed = true
            standbyQueue = emptyList()
            standbyIndex = C.INDEX_UNSET
            resetRenderWatchdog()
            publishResolvedQuality(candidate, expectedMediaId = track.mediaIdKey())
            applyDacRoutingFor(dacRateFor(candidate), candidate.audioCodec)
            updateBitPerfectState()
            refresh(standby)
            logStreamEvent("stream-upgrade-swapped", candidate, retry = 0)
            android.util.Log.i(
                "MusicPlayer",
                "[STREAM UPGRADE] Overlap hot-swapped '${track.title}' to ${candidate.audioCodec} (offset ${lagMs}ms, drift ${driftMs}ms)",
            )

            applicationScope.launch(Dispatchers.Main.immediate) {
                val targetVolume = appVolume
                val fadeStartedAtMs = SystemClock.elapsedRealtime()
                try {
                    // Linear gains: both sides carry the same audio, so they sum to constant level.
                    for (step in 1..HOT_SWAP_FADE_STEPS) {
                        val progress = step.toFloat() / HOT_SWAP_FADE_STEPS
                        standby.volume = targetVolume * progress
                        live.volume = targetVolume * (1f - progress)
                        delay(HOT_SWAP_FADE_STEP_MS)
                    }
                } finally {
                    if (player === standby) standby.volume = appVolume
                    standby.setSeekParameters(SeekParameters.EXACT)
                    live.stop()
                    live.clearMediaItems()
                    hotSwapActive = false
                    android.util.Log.i(
                        "LastWaveSwitch",
                        "fadeMs=${SystemClock.elapsedRealtime() - fadeStartedAtMs} track='${track.title.take(48)}'",
                    )
                }
            }
            return OverlapSwap.Swapped(roundsUsed, driftMs)
        } finally {
            // Only this swap's AudioTrack: the deck's next track sizes as usual.
            playerToSink[standby]?.outputBufferSizing?.speedHeadroom = null
            if (!committed) {
                runCatching {
                    standby.stop()
                    standby.clearMediaItems()
                    standby.setSeekParameters(SeekParameters.EXACT)
                    playerToSink[standby]?.skipAhead(0L)
                }
                hotSwapActive = false
            }
        }
    }

    private suspend fun auditionStream(
        track: PlayableTrack,
        upgraded: ResolvedStream,
        targetPositionMs: Long,
        expectedDurationMs: Long?,
        generation: Long = playRequestGeneration.get(),
    ): Boolean = withContext(Dispatchers.Main) {
        var auditionPlayer: ExoPlayer? = null
        try {
            auditionPlayer = buildSilentPlayer()

            val testItem = track.toMediaItem(upgraded)
            auditionPlayer.setMediaItem(testItem)
            if (targetPositionMs > 0L) {
                auditionPlayer.seekTo(targetPositionMs)
            }
            auditionPlayer.prepare()

            // Condition-based wait, no fixed timeout: the silent check ends
            // when the candidate proves playable (ready + buffered past the
            // live edge), proves unplayable (error/ended/duration mismatch),
            // or becomes irrelevant (new generation / track changed).
            val deadlineMs = SystemClock.elapsedRealtime() + AUDITION_TIMEOUT_MS
            while (currentCoroutineContext().isActive && SystemClock.elapsedRealtime() < deadlineMs) {
                if (generation != playRequestGeneration.get()) return@withContext false
                if (auditionPlayer.playerError != null) {
                    android.util.Log.w(
                        "MusicPlayer",
                        "[STREAM AUDITION] Stream failed: ${auditionPlayer.playerError?.errorCodeName}",
                    )
                    return@withContext false
                }
                if (auditionPlayer.playbackState == Player.STATE_ENDED) {
                    android.util.Log.w(
                        "MusicPlayer",
                        "[STREAM AUDITION] Stream ended prematurely",
                    )
                    return@withContext false
                }
                if (auditionPlayer.playbackState == Player.STATE_READY) {
                    val candidateDur = auditionPlayer.duration
                    if (expectedDurationMs != null && expectedDurationMs > 0L && candidateDur > 0L) {
                        val durationDiffMs = kotlin.math.abs(candidateDur - expectedDurationMs)
                        if (durationDiffMs > UPGRADE_DURATION_TOLERANCE_SEC * 1_000L) {
                            android.util.Log.w(
                                "MusicPlayer",
                                "[STREAM AUDITION] Duration mismatch: expected ${expectedDurationMs}ms vs candidate ${candidateDur}ms (diff=${durationDiffMs}ms)",
                            )
                            return@withContext false
                        }
                    }
                    // Codec truth: a lossless claim arriving as lossy bytes, or
                    // a spatial claim arriving as plain stereo bytes, is a
                    // transcode/mislabeled rendition â€” reject before the swap.
                    val decodedMime = runCatching { auditionPlayer.audioFormat?.sampleMimeType?.lowercase().orEmpty() }.getOrDefault("")
                    if (decodedMime.isNotBlank()) {
                        val claimsSpatial = upgraded.audioCodec == "DOLBY ATMOS" || upgraded.audioCodec == "SPATIAL AUDIO"
                        val isSpatialMime = decodedMime.contains("eac3") || decodedMime.contains("ec-3") ||
                            decodedMime.contains("ac-3") || decodedMime.contains("ac3") ||
                            decodedMime.contains("mha1") || decodedMime.contains("mhm1")
                        if (claimsSpatial && !isSpatialMime) {
                            android.util.Log.w(
                                "MusicPlayer",
                                "[STREAM AUDITION] Codec mismatch: claimed ${upgraded.audioCodec} but decoded $decodedMime",
                            )
                            return@withContext false
                        }
                        if (upgraded.isLossless) {
                            val isLossyMime = decodedMime.contains("opus") || decodedMime.contains("mp4a") ||
                                decodedMime.contains("aac") || decodedMime.contains("mp3") || decodedMime.contains("mpeg")
                            if (isLossyMime) {
                                android.util.Log.w(
                                    "MusicPlayer",
                                    "[STREAM AUDITION] Codec mismatch: claimed lossless but decoded $decodedMime",
                                )
                                return@withContext false
                            }
                        }
                    }
                    if (generation != playRequestGeneration.get()) return@withContext false
                    // Past one segment: some provider streams serve their first
                    // 10 s and refuse the next request, which passed a 1.5 s check
                    // and then cut the song right after the swap.
                    val minBufferedMs = targetPositionMs + AUDITION_MIN_BUFFER_MS
                    if (auditionPlayer.bufferedPosition >= minBufferedMs ||
                        auditionPlayer.bufferedPercentage >= 100 ||
                        (candidateDur > 0L && auditionPlayer.bufferedPosition >= candidateDur - 500L)
                    ) {
                        android.util.Log.i(
                            "MusicPlayer",
                            "[STREAM AUDITION] Stream audition successful! Buffered through ${auditionPlayer.bufferedPosition}ms",
                        )
                        return@withContext true
                    }
                }
                delay(150L)
            }
            android.util.Log.w("MusicPlayer", "[STREAM AUDITION] Audition timed out or canceled for '${track.title}'")
            false
        } catch (e: Throwable) {
            android.util.Log.w("MusicPlayer", "[STREAM AUDITION] Exception during audition: ${e.message}")
            false
        } finally {
            auditionPlayer?.let { p ->
                runCatching { p.release() }
            }
            // Grace period for Media3 cache locks to release before main player accesses the cache
            delay(150L)
        }
    }

    /**
     * Explicit (honest) quality: a named format, or depth + rate that render
     * the resolution branch. Generic "AUDIO"/"LOCAL AUDIO"/blank with only a
     * measured bitrate is not explicit.
     */
    private fun isExplicitQuality(codec: String?, bitDepth: Int?, samplingRateKHz: Double?): Boolean {
        if (bitDepth != null && samplingRateKHz != null) return true
        val label = codec?.uppercase().orEmpty()
        return label.isNotBlank() && label != "AUDIO" && label != "LOCAL AUDIO"
    }

    internal suspend fun resolveTrackAudioStreamWithRetry(
        track: PlayableTrack,
        videoId: String?,
        allowLossless: Boolean,
        losslessBudget: LosslessBudget = LosslessBudget.Interactive,
        claimPlayback: Boolean = true,
        allowLocalDownloads: Boolean = true,
        playlistId: String? = null,
    ): ResolvedStream {
        runCatching { streamResolutionWakeLock?.acquire(60_000L) }
        try {
            var lastFailure: Throwable? = null
            repeat(2) { attempt ->
                try {
                    return resolveTrackAudioStream(
                        track = track,
                        videoId = videoId,
                        allowLossless = allowLossless,
                        losslessBudget = losslessBudget,
                        claimPlayback = claimPlayback,
                        allowLocalDownloads = allowLocalDownloads,
                        playlistId = playlistId,
                    )
                } catch (error: Throwable) {
                    if (error is CancellationException &&
                        error !is kotlinx.coroutines.TimeoutCancellationException
                    ) {
                        throw error
                    }
                    if (error is VpnYoutubeLoginRequiredException) throw error
                    val isTimeout = error is kotlinx.coroutines.TimeoutCancellationException ||
                        error.message?.contains("Timed out", ignoreCase = true) == true
                    val failure = if (error is kotlinx.coroutines.TimeoutCancellationException) {
                        java.io.IOException("Timed out resolving audio", error)
                    } else {
                        error
                    }
                    lastFailure = failure
                    // Do not blindly retry a timeout — doubling a 12-15s timeout stalls
                    // playback startup for 30+ seconds.
                    if (attempt == 0 && !isTimeout && failure is java.io.IOException) {
                        delay(PLAYBACK_RETRY_BASE_DELAY_MS + Random.nextLong(PLAYBACK_RETRY_JITTER_MS + 1L))
                    } else {
                        throw failure
                    }
                }
            }
            throw lastFailure ?: java.io.IOException("Unable to resolve audio")
        } finally {
            runCatching {
                if (streamResolutionWakeLock?.isHeld == true) streamResolutionWakeLock?.release()
            }
        }
    }

    private fun rememberKnownDuration(key: String?, durationMs: Long?) {
        if (key.isNullOrBlank()) return
        val ms = durationMs?.takeIf { it > 0 } ?: return
        knownDurations[key] = ms
        if (knownDurations.size > MAX_KNOWN_DURATIONS) {
            val activeKeys = if (playerDelegate.isInitialized()) {
                runCatching {
                    (0 until player.mediaItemCount).flatMapTo(mutableSetOf()) {
                        val item = player.getMediaItemAt(it)
                        setOfNotNull(item.mediaId, item.localConfiguration?.customCacheKey)
                    }
                }.getOrDefault(emptySet())
            } else {
                emptySet()
            }
            knownDurations.keys.filterNot(activeKeys::contains)
                .take(knownDurations.size - MAX_KNOWN_DURATIONS)
                .forEach(knownDurations::remove)
        }
    }

    private fun rememberTrackDuration(track: PlayableTrack?, durationMs: Long?) {
        if (track == null) return
        val ms = durationMs?.takeIf { it > 0L } ?: track.durationMs?.takeIf { it > 0L } ?: return
        rememberKnownDuration(track.mediaIdKey(), ms)
        rememberKnownDuration(track.videoId, ms)
        rememberKnownDuration("${track.artist}|${track.title}".lowercase(), ms)
        rememberKnownDuration("${track.title}|${track.artist}".lowercase(), ms)
        rememberKnownDuration("query:${track.artist.lowercase()}|${track.title.lowercase()}", ms)
    }

    internal fun findKnownDuration(track: PlayableTrack?): Long? {
        if (track == null) return null
        if (track.durationMs != null && track.durationMs > 0L) return track.durationMs
        return track.mediaIdKey().let(knownDurations::get)
            ?: track.videoId?.let(knownDurations::get)
            ?: "${track.artist}|${track.title}".lowercase().let(knownDurations::get)
            ?: "${track.title}|${track.artist}".lowercase().let(knownDurations::get)
            ?: "query:${track.artist.lowercase()}|${track.title.lowercase()}".let(knownDurations::get)
    }

    /**
     * Best-known duration for the item the player currently holds, applied
     * through [selectDuration] so a previous track's length can never be reused
     * as this one's denominator or crossfade timer.
     *
     * Returns 0 while nothing trustworthy is known, which is the honest answer:
     * a stream whose container has not parsed yet has no length, and the caller
     * shows no denominator rather than the outgoing track's. Reuse across
     * re-reads of the *same* item is still allowed, so a mid-track rebuffer
     * cannot freeze the progress bar at 0:00.
     */
    private fun effectiveDuration(
        playerDurationMs: Long,
        player: Player?,
        previousMs: Long,
    ): Long {
        val current = try {
            player?.currentMediaItem
        } catch (_: Exception) {
            null
        }
        val currentTrack = current?.toPlayableTrack() ?: _state.value.current
        if (playerDurationMs > 0) {
            rememberKnownDuration(current?.localConfiguration?.customCacheKey, playerDurationMs)
            rememberKnownDuration(current?.mediaId, playerDurationMs)
            rememberTrackDuration(currentTrack, playerDurationMs)
            durationOwnerMediaId = current?.mediaId
            return playerDurationMs
        }
        // Everything below is keyed to the item in hand, so it is trustworthy
        // even across a transition. `previousMs` deliberately is not: that is
        // whatever was published last, which after a track change describes a
        // different song entirely.
        val knownForCurrentItem = current?.localConfiguration?.customCacheKey?.let(knownDurations::get)
            ?: current?.mediaId?.let(knownDurations::get)
            ?: findKnownDuration(currentTrack)
            ?: current?.mediaMetadata?.extras?.getLong("durationMs")?.takeIf { it > 0L }
            ?: currentTrack?.durationMs?.takeIf { it > 0L }
            ?: current?.localConfiguration?.customCacheKey?.let(preparedStreams::get)?.durationMs
        return selectDuration(
            DurationRequest(
                playerMs = playerDurationMs,
                knownForCurrentItemMs = knownForCurrentItem?.coerceAtLeast(0L) ?: 0L,
                publishedMs = previousMs,
                publishedBelongsToCurrentItem = current?.mediaId != null &&
                    durationOwnerMediaId == current.mediaId,
            ),
        )
    }

    /**
     * A queue item resolved to a concrete YouTube videoId this session. The
     * id is stamped onto the in-memory queue and current track so the rest
     * of the session works with a direct identity, and persisted onto stored
     * playlists that hold the same song â€” blank-id rows get the id so the
     * next play resolves directly, and rows that pinned a now-dead id get
     * the replacement (only when [rematchedFromVideoId] names exactly the id
     * that failed). No-op when the learned id already matches.
     */
    internal fun learnQueueVideoId(
        index: Int,
        track: PlayableTrack,
        learnedVideoId: String?,
        rematchedFromVideoId: String? = null,
        persistToPlaylists: Boolean = false,
    ) {
        val videoId = learnedVideoId?.takeIf { it.isNotBlank() } ?: return
        val previousVideoId = track.videoId?.takeIf { it.isNotBlank() }
        if (previousVideoId == videoId) return
        if (previousVideoId != null && previousVideoId != rematchedFromVideoId) return
        val learned = track.copy(videoId = videoId, internalTrackId = videoId)
        _state.update { state ->
            val queue = state.queue.toMutableList()
            val queueIndex = if (index in queue.indices && queue[index].mediaIdKey() == track.mediaIdKey()) {
                index
            } else {
                queue.indexOfFirst { it.mediaIdKey() == track.mediaIdKey() }
            }
            if (queueIndex >= 0) queue[queueIndex] = learned
            state.copy(
                queue = queue,
                current = if (state.current?.mediaIdKey() == track.mediaIdKey()) learned else state.current,
            )
        }
        // Pin onto stored playlists once audio-verified, when healing a dead
        // stored ID, or when the row had no videoId at all (Liked Songs imports):
        // without persisting blank-id resolutions the same track had to be
        // searched again on every play and could fail/skip next time.
        if (persistToPlaylists || rematchedFromVideoId != null || previousVideoId == null) {
            applicationScope.launch(Dispatchers.IO) {
                runCatching {
                    playlistRepository.pinVideoIdForSong(
                        GeneratedTrack(name = track.title, artist = track.artist),
                        videoId,
                        replaceVideoId = previousVideoId,
                    )
                }
            }
        }
    }

    internal fun trustedExpectedDurationSeconds(track: PlayableTrack): Int? {
        val durMs = track.durationMs?.takeIf { it > 0L && it != 210_000L }
            ?: findKnownDuration(track)?.takeIf { it > 0L && it != 210_000L }
            ?: iTunesSearchClient.peekCachedMatch(track.title, track.artist)?.trackTimeMillis?.takeIf { it > 0L }
        return durMs?.let { ((it + 500L) / 1_000L).toInt() }?.takeIf { it > 0 }
    }

    internal fun losslessTrackCachePrefix(track: PlayableTrack): String {
        val normTitle = com.lastwave.app.data.music.TextMatch.normalize(track.title).replace(' ', '_')
        val normArtist = com.lastwave.app.data.music.TextMatch.normalize(track.artist).replace(' ', '_')
        return "lossless:${track.mediaIdKey()}:$normTitle|$normArtist:"
    }

    private fun isNamedTrackForVerification(track: PlayableTrack): Boolean {
        val t = track.title.trim()
        return t.isNotBlank() &&
            !t.equals("YouTube Stream", ignoreCase = true) &&
            !t.equals("Unknown track", ignoreCase = true) &&
            track.mediaType == MediaType.SONG &&
            track.showId.isNullOrBlank()
    }

    internal fun doesYoutubeStreamDescribeTrack(
        track: PlayableTrack,
        videoId: String,
        rawTitle: String?,
        rawArtist: String?,
        streamDurationMs: Long?,
    ): Boolean {
        if (!isNamedTrackForVerification(track)) return true
        val titleText = rawTitle?.trim()?.takeIf { it.isNotBlank() } ?: return true
        var cleanTitle = titleText
        val rawArtistText = rawArtist?.trim().orEmpty()
        var cleanArtist = rawArtistText.replace(Regex("(?i)\\s*-\\s*topic$"), "").trim()
        val artistUnverifiable = rawArtistText.isBlank() ||
            com.lastwave.app.data.music.TextMatch.isUninformativeArtistName(rawArtistText)
        var titleArtistPrefix: String? = null
        if (cleanTitle.contains(" - ")) {
            val split = cleanTitle.split(" - ", limit = 2)
            val prefix = split[0].trim()
            val suffix = split[1].trim()
            val uploaderMatchesPrefix = artistUnverifiable || cleanArtist.isBlank() ||
                com.lastwave.app.data.music.TextMatch.isGenericOrLabelArtist(cleanArtist) ||
                com.lastwave.app.data.music.TextMatch.normalize(cleanArtist) ==
                com.lastwave.app.data.music.TextMatch.normalize(prefix)
            if (suffix.isNotBlank() && uploaderMatchesPrefix &&
                com.lastwave.app.data.music.TextMatch.takes(suffix).isEmpty()
            ) {
                cleanArtist = prefix
                titleArtistPrefix = prefix
                cleanTitle = suffix
            }
        }
        val expectedDurationMs = track.durationMs?.takeIf { it > 0L && it != 210_000L }
            ?: findKnownDuration(track)?.takeIf { it > 0L && it != 210_000L }
            ?: iTunesSearchClient.peekCachedMatch(track.title, track.artist)?.trackTimeMillis?.takeIf { it > 0L }
        val candidate = YouTubeMusicTrack(
            videoId = videoId,
            title = cleanTitle,
            // Auto-generated Topic uploads occasionally expose only a generic
            // distributor name ("Release"/"Release - Topic"). When the artist is
            // unverifiable, still enforce exact title/take/duration without
            // falsely rejecting the official upload of this exact track.
            // Keep an explicit "Artist - Song" prefix as the claimed artist so a
            // mismatched uploader still fails verification; only fall back to the
            // wanted artist for plain-title Topic uploads with no real author.
            artist = if (artistUnverifiable && titleArtistPrefix == null) track.artist else cleanArtist,
            durationSeconds = streamDurationMs?.takeIf { it > 0L }?.let { ((it + 500L) / 1_000L).toInt() },
        )
        return com.lastwave.app.data.music.TextMatch.isCatalogCandidate(
            candidate = candidate,
            title = track.title,
            artist = track.artist,
            expectedDurationMs = expectedDurationMs,
        )
    }

    internal fun doesPreparedStreamDescribeTrack(track: PlayableTrack, stream: ResolvedStream): Boolean {
        if (!isNamedTrackForVerification(track)) return true
        val beatTrackKey = com.lastwave.app.playback.resolve.BeatMatchVerifier.trackKey(track.title, track.artist)
        val rejected = com.lastwave.app.playback.resolve.BeatMatchVerifier.rejectedVideoIdsFor(track.previewUrl, beatTrackKey)
        if (stream.cacheKey in rejected) return false
        val yt = stream.youtubeCandidate ?: return true
        if (yt.videoId in rejected) return false
        val confirmedId = com.lastwave.app.playback.resolve.BeatMatchVerifier.confirmedVideoIdFor(track.previewUrl, beatTrackKey)
            ?.takeUnless { it.startsWith("lossless:") }
        if (yt.videoId == confirmedId) return true
        // Never bypass resolveYoutubeTrackAudioStream for an unconfirmed legacy stream lacking title metadata!
        if (yt.resolvedTitle.isNullOrBlank() &&
            com.lastwave.app.playback.resolve.BeatMatchVerifier.storedIdIdentity(yt.videoId, beatTrackKey) != true
        ) {
            return false
        }
        return doesYoutubeStreamDescribeTrack(
            track = track,
            videoId = yt.videoId,
            rawTitle = yt.resolvedTitle,
            rawArtist = yt.resolvedArtist,
            streamDurationMs = yt.durationMs ?: stream.durationMs,
        )
    }

    /**
     * When Lossless wins startup on a playlist row that carried a poisoned YouTube videoId,
     * audio is already right, so heal the stored videoId in the background so the player's
     * heart state, synced lyrics, canvas, and saved playlists repair cleanly in place.
     */
    internal fun healPoisonedTrackVideoIdInBackground(
        queueIndex: Int,
        track: PlayableTrack,
        generation: Long,
    ) {
        val oldId = track.videoId?.takeIf { it.isNotBlank() } ?: return
        if (!isNamedTrackForVerification(track)) return
        val previewUrl = track.previewUrl?.takeIf { it.isNotBlank() }
        val beatTrackKey = com.lastwave.app.playback.resolve.BeatMatchVerifier.trackKey(track.title, track.artist)
        if (com.lastwave.app.playback.resolve.BeatMatchVerifier.confirmedVideoIdFor(previewUrl, beatTrackKey) == oldId) return
        if (com.lastwave.app.playback.resolve.BeatMatchVerifier.storedIdIdentity(oldId, beatTrackKey) == true) return
        applicationScope.launch(Dispatchers.IO) {
            val stillValid = oldId !in com.lastwave.app.playback.resolve.BeatMatchVerifier.rejectedVideoIdsFor(previewUrl, beatTrackKey) &&
                storedVideoIdStillDescribesTrack(oldId, track, previewUrl, beatTrackKey)
            if (stillValid || generation != playRequestGeneration.get()) return@launch
            val replacementId = runCatching {
                findPlaybackVideoId(track, logStartup = false, excludedVideoIds = setOf(oldId))
            }.getOrNull()?.takeIf { it.isNotBlank() && it != oldId } ?: return@launch
            withContext(Dispatchers.Main.immediate) {
                if (generation != playRequestGeneration.get()) return@withContext
                learnQueueVideoId(
                    index = queueIndex,
                    track = track,
                    learnedVideoId = replacementId,
                    rematchedFromVideoId = oldId,
                    persistToPlaylists = true,
                )
            }
        }
    }

    internal fun findPreparedStreamFor(
        track: PlayableTrack,
        videoId: String?,
        bypassLossless: Boolean,
        requestedQuality: Int = selectedStreamingQuality(latestPlaybackSettings),
    ): ResolvedStream? {
        val matchVideoId = videoId ?: track.videoId
        val localKey = "${track.artist.trim().lowercase()}_${track.title.trim().lowercase()}"
        val losslessPrefix = losslessTrackCachePrefix(track)

        // 1. Prefer prepared lossless stream if lossless is allowed
        if (!bypassLossless) {
            val losslessHit = preparedStreams.values.firstOrNull { stream ->
                !stream.isExpired() && stream.cacheKey.startsWith(losslessPrefix) &&
                    isStreamAllowedForQuality(stream, requestedQuality, latestPlaybackSettings) &&
                    doesPreparedStreamDescribeTrack(track, stream)
            }
            if (losslessHit != null) return losslessHit
        }

        // 2. Local / offline download
        val localHit = preparedStreams.values.firstOrNull { stream ->
            !stream.isExpired() && (stream.cacheKey.startsWith("local:") || stream.cacheKey.startsWith("offline:")) &&
                stream.cacheKey.substringAfter(':') == localKey
        }
        if (localHit != null) return localHit

        // 3. Fallback to matched YouTube candidate
        return preparedStreams.values.firstOrNull { stream ->
            !stream.isExpired() && matchVideoId != null && stream.youtubeCandidate?.videoId == matchVideoId &&
                isStreamAllowedForQuality(stream, requestedQuality, latestPlaybackSettings) &&
                doesPreparedStreamDescribeTrack(track, stream)
        }
    }

    internal fun registerPreparedStream(stream: ResolvedStream) {
        preparedStreams.entries.removeIf { it.value.isExpired() }
        preparedStreams[stream.cacheKey] = stream
        stream.youtubeCandidate?.let { yt ->
            if (youtubeCandidateByUrl.size > MAX_REFRESHED_URL_ENTRIES * 2) youtubeCandidateByUrl.clear()
            youtubeCandidateByUrl[stream.url] = yt
        }
        val seedMs = stream.durationMs ?: stream.youtubeCandidate?.durationMs
            ?: _state.value.current?.durationMs ?: findKnownDuration(_state.value.current)
        rememberKnownDuration(stream.cacheKey, seedMs)
        rememberKnownDuration(stream.youtubeCandidate?.videoId, seedMs)
        rememberTrackDuration(_state.value.current, seedMs)
        if (preparedStreams.size <= MAX_PREPARED_STREAMS) return
        // ExoPlayer is main-thread only. Resolve coroutines on Dispatchers.IO
        // (startup lossless, hot-swap upgrade, stereo fallback) call this too;
        // touching `player` here from a worker crashed the app with
        // "Player is accessed on the wrong thread". Prune on main instead.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            applicationScope.launch(Dispatchers.Main.immediate) { prunePreparedStreams() }
            return
        }
        prunePreparedStreams()
    }

    @MainThread
    private fun prunePreparedStreams() {
        if (preparedStreams.size <= MAX_PREPARED_STREAMS) return
        val activeKeys = if (playerDelegate.isInitialized()) {
            (0 until player.mediaItemCount).mapNotNullTo(mutableSetOf()) {
                player.getMediaItemAt(it).localConfiguration?.customCacheKey
            }
        } else {
            emptySet()
        }
        preparedStreams.keys
            .asSequence()
            .filterNot(activeKeys::contains)
            .take(preparedStreams.size - MAX_PREPARED_STREAMS)
            .toList()
            .forEach(preparedStreams::remove)
    }

    internal fun logStreamEvent(
        stage: String,
        stream: ResolvedStream,
        retry: Int,
        httpStatus: Int? = null,
        error: Throwable? = null,
    ) {
        val candidate = stream.youtubeCandidate
        val expiryMs = stream.expiresAtEpochMs ?: candidate?.expiresAtEpochMs
        val expiry = when {
            expiryMs == null -> "unknown"
            expiryMs <= System.currentTimeMillis() -> "expired"
            else -> "fresh"
        }
        PlaybackDiagnostics.event(
            "Stream",
            "stage=$stage videoId=${candidate?.videoId.orEmpty()} " +
                "client=${candidate?.clientProfile ?: if (stream.isLossless) "LOSSLESS" else "unknown"} " +
                "itag=${candidate?.itag ?: -1} mime=${stream.mimeType} expiry=$expiry " +
                "retry=$retry http=${httpStatus ?: 0} error=${error?.javaClass?.simpleName.orEmpty()}",
        )
    }

    internal fun logResolutionFailure(
        track: PlayableTrack,
        stage: String,
        retry: Int,
        error: Throwable,
    ) {
        // Include a short, single-line failure reason so an empty-videoId search
        // failure ("No playable match found", "Timed out resolving audio", an
        // HTTP status, ...) is distinguishable in flight logs without a stack.
        val reason = error.message.orEmpty()
            .replace(Regex("\\s+"), " ")
            .replace(Regex("(?i)(token|key|sig|signature)=[^&\\s]+"), "\$1=***")
            .take(120)
            .ifBlank { "none" }
        PlaybackDiagnostics.event(
            "Stream",
            "stage=$stage videoId=${track.videoId.orEmpty()} client=unresolved itag=-1 " +
                "mime=unknown expiry=unknown retry=$retry http=${error.httpStatusCodeOrNull() ?: 0} " +
                "error=${error.javaClass.simpleName} reason=$reason",
        )
        android.util.Log.e(
            "MusicPlayer",
            "Playback stream failure at $stage (${error.javaClass.simpleName}): $reason",
        )
    }

    internal fun ResolvedStream.isExpired(now: Long = System.currentTimeMillis()): Boolean =
        expiresAtEpochMs?.let { it - now <= RESOLVED_URL_EXPIRY_MARGIN_MS }
            ?: (youtubeCandidate?.expiresAtEpochMs?.let { it - now <= RESOLVED_URL_EXPIRY_MARGIN_MS } == true)

    /** Addon media URLs carry `exp` (ms epoch; far-future = never expires).
     *  Tolerates s-epoch in case a proxy ever rewrites the param. */
    private fun addonUrlExpiryMs(url: String): Long? {
        val raw = runCatching { Uri.parse(url).getQueryParameter("exp") }.getOrNull() ?: return null
        val num = raw.toLongOrNull()?.takeIf { it > 0L } ?: return null
        return if (num > 1_000_000_000_000L) num else num * 1_000L
    }

    private fun Throwable.httpStatusCodeOrNull(): Int? = causeChain()
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()
        ?.responseCode

    /**
     * Rendition depth for the bytes actually playing. Handles every URL shape
     * this pipeline stores: base64 data URLs (pre-resolve), the MPD file we
     * wrote from them (file:// post-resolve), and raw XML. Network URLs
     * return null â€” never fetch here; the resolve path already measured them.
     */
    private fun renditionDepthFromStreamUrl(url: String): Int? {
        if (url.startsWith("data:application/dash+xml")) {
            return runCatching { LosslessMusicApi.manifestBitDepthOf(url) }.getOrNull()
        }
        if (url.trimStart().startsWith("<")) {
            return runCatching { LosslessMusicApi.manifestBitDepthOf(url) }.getOrNull()
        }
        val path = when {
            url.startsWith("file://") -> runCatching { Uri.parse(url).path }.getOrNull()
            url.startsWith("/") -> url
            else -> null
        } ?: return null
        return runCatching {
            val f = java.io.File(path)
            if (!f.exists() || f.length() <= 0L || f.length() > 256 * 1024L) return@runCatching null
            val head = ByteArray(32 * 1024)
            java.io.FileInputStream(f).use { ins ->
                val n = ins.read(head)
                if (n <= 0) return@runCatching null
                LosslessMusicApi.manifestBitDepthOf(String(head, 0, n, Charsets.UTF_8))
            }
        }.getOrNull()
    }

    private fun playbackRetryDelayMs(error: PlaybackException, retry: Int): Long {
        val status = error.httpStatusCodeOrNull()
        // 403 (expired/throttled googlevideo URL) benefits from a short
        // backoff so the fresh resolve + open isn't re-throttled instantly.
        val transientHttp = status == 403 || status == 408 || status == 429 || (status != null && status in 500..599)
        val transientNetwork = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        if (!transientHttp && !transientNetwork) return 0L
        val exponential = PLAYBACK_RETRY_BASE_DELAY_MS * (1L shl (retry - 1).coerceAtMost(3))
        return exponential + Random.nextLong(PLAYBACK_RETRY_JITTER_MS + 1L)
    }

    private fun isDecoderOrAudioSinkFailure(error: PlaybackException): Boolean {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> true
            else -> false
        }
    }

    @MainThread
    private fun rebuildPlayerWithPlatformDecoderFallback(
        failedIndex: Int,
        resumePosMs: Long,
        shouldPlay: Boolean,
    ) {
        val oldPlayer = player
        val items = (0 until oldPlayer.mediaItemCount).map { oldPlayer.getMediaItemAt(it) }
        val shuffleEnabled = oldPlayer.shuffleModeEnabled
        val repeatMode = oldPlayer.repeatMode
        val params = oldPlayer.playbackParameters
        val shuffleOrder = currentPlayOrder(oldPlayer)

        forcePlatformDecoderFallback = true

        cancelCrossfade()
        oldPlayer.removeListener(listener)
        if (activePlayer === oldPlayer) {
            activePlayer = null
        }
        runCatching { oldPlayer.release() }
        playerDelegate.reset()

        val rebuilt = playerDelegate.value
        rebuilt.repeatMode = repeatMode
        rebuilt.shuffleModeEnabled = shuffleEnabled
        rebuilt.playbackParameters = params
        if (items.isNotEmpty()) {
            val safeIndex = failedIndex.coerceIn(0, items.lastIndex)
            rebuilt.setMediaItems(items, safeIndex, resumePosMs.coerceAtLeast(0L))
            if (shuffleOrder.size == items.size) {
                runCatching {
                    rebuilt.setShuffleOrder(DefaultShuffleOrder(shuffleOrder.toIntArray(), Random.nextLong()))
                }
            }
            lastSeekTargetMs = resumePosMs.coerceAtLeast(0L)
            lastSeekAtElapsedMs = SystemClock.elapsedRealtime()
            rebuilt.prepare()
            if (shouldPlay) rebuilt.play()
        }
    }

    private fun hasEofCause(error: Throwable?): Boolean {
        var cursor = error
        var depth = 0
        while (cursor != null && depth++ < 8) {
            if (cursor is EOFException) return true
            cursor = cursor.cause
        }
        return false
    }

    /** Network/HTTP failure of the transport, as opposed to the bytes being undecodable. */
    private fun isTransportFailure(error: PlaybackException): Boolean {
        if (isUnsupportedMediaFailure(error)) return false
        val status = error.httpStatusCodeOrNull()
        if (status == 401 || status == 403 || status == 408 || status == 410 ||
            status == 416 || status == 429 || (status != null && status in 500..599)
        ) return true
        if (hasEofCause(error) || isNetworkException(error)) return true
        return error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
            error.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK ||
            error.errorCode == PlaybackException.ERROR_CODE_UNSPECIFIED
    }

    private fun isRetryablePlaybackFailure(error: PlaybackException): Boolean {
        if (isUnsupportedMediaFailure(error)) return true
        val status = error.httpStatusCodeOrNull()
        if (status == 401 || status == 403 || status == 404 || status == 410 ||
            status == 408 || status == 416 || status == 429 || (status != null && status in 500..599)
        ) return true
        if (hasEofCause(error) || isNetworkException(error)) return true
        return error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
            error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK ||
            error.errorCode == PlaybackException.ERROR_CODE_UNSPECIFIED
    }

    /**
     * Auto-skip gate for playback errors. Mid-queue tracks that fail at
     * position 0 with a transient HTTP status (401/403 throttled or expired
     * signed URL, 408/429, 5xx) or a network/timeout blip must HOLD with
     * tap-to-retry instead of auto-advancing: otherwise one bad stretch
     * eats the queue 2-3s at a time ("buffers then skips"). Only
     * confirmed-unplayable, permanent decode/format errors, or 404/410
     * (gone) auto-skip — same as a track that already played audibly never
     * skipping.
     */
    private fun shouldAutoSkipForPlaybackError(
        error: PlaybackException,
        playedAudibly: Boolean,
        confirmedUnplayable: Boolean,
    ): Boolean {
        if (playedAudibly) return false
        if (confirmedUnplayable || isUnsupportedMediaFailure(error)) return true
        when (error.httpStatusCodeOrNull()) {
            404, 410 -> return true
            401, 403, 408, 429 -> return false
            in 500..599 -> return false
        }
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            PlaybackException.ERROR_CODE_UNSPECIFIED -> false
            else -> !isRetryablePlaybackFailure(error)
        }
    }

    private fun publishLocalTrackQuality(track: PlayableTrack) {
        val url = track.playbackUrl ?: return
        val inspected = AudioHeaderInspector.inspectLocalTrackQuality(
            context = appContext,
            targetUrl = url,
            fallbackMime = track.playbackMimeType,
            knownDurationMs = track.durationMs,
        )
        _state.update {
            it.copy(
                audioCodec = inspected.badge,
                bitrateKbps = inspected.bitrateKbps,
                bitDepth = inspected.bitDepth,
                samplingRateKHz = inspected.samplingRateKHz,
                isLossless = inspected.isLossless,
            )
        }
        onMain {
            applyDacRoutingFor(currentSourceRateHz())
        }
        updateBitPerfectState()
    }

    internal fun ensureForegroundService() {
        val intent = Intent(appContext, MusicPlaybackService::class.java)
        // Background-start restrictions (Android 12+) can reject this when
        // playback is triggered from widget/tile paths â€” that must never take
        // the app down; playback simply continues without foreground priority.
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appContext.startForegroundService(intent)
            else appContext.startService(intent)
        }.onFailure {
            android.util.Log.w("MusicPlayer", "Foreground service start rejected", it)
        }
    }

    fun restoreSessionIfNeeded(): Boolean {
        if (_state.value.current != null) return false
        return restorePlaybackSession()
    }


    private fun isMemoryTight(): Boolean {
        val runtime = Runtime.getRuntime()
        val max = runtime.maxMemory().coerceAtLeast(1L)
        val used = runtime.totalMemory() - runtime.freeMemory()
        return used * 100L / max >= 78L
    }

    private fun trimNonEssentialMemory() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastMemoryTrimAtMs < 5_000L) return
        lastMemoryTrimAtMs = now
        runCatching { appContext.imageLoader.memoryCache?.clear() }
        runCatching { innerTube.trimMemoryCache() }
    }

    @MainThread
    internal fun refresh(player: Player) {
        if (isCasting) return
        val previous = _state.value
        val selectedMediaId = previous.current?.mediaIdKey()
        val selectionIsResolving = selectedMediaId != null &&
            resolvingMediaIds[selectedMediaId] == playRequestGeneration.get()
        val selectionIsPausedResolution = selectedMediaId != null &&
            selectedMediaId == pausedResolutionMediaId
        if ((selectionIsResolving ||
                selectionIsPausedResolution ||
                unavailableSkipJob?.isActive == true) &&
            (player.currentMediaItemIndex != previous.currentIndex ||
                !isCurrentMediaMatch(player, previous.current))
        ) return
        val memoryTight = isMemoryTight()
        if (memoryTight) trimNonEssentialMemory()
        // Rebuilding every row on every player event allocates a fresh list
        // while the old state is still being collected. At high heap pressure
        // the previous snapshot is safe to reuse when the timeline length has
        // not changed, and avoids the final allocation that tipped OOM.
        val queue = if (memoryTight && previous.queue.size == player.mediaItemCount) {
            previous.queue
        } else {
            (0 until player.mediaItemCount).map { player.getMediaItemAt(it).toPlayableTrack() }
        }
        val current = player.currentMediaItem?.toPlayableTrack()
        if (queue.isEmpty() && current == null && previous.current != null) {
            // ExoPlayer briefly reports an empty timeline while a selected
            // track is being resolved. Keep the logical queue available for
            // transport controls until the new timeline is installed.
            return
        }
        if (exclusiveUsbOutput.isActive()) {
            exclusiveUsbOutput.setPaused(!player.playWhenReady)
        }
        val sameTrack = current?.let { it.title == previous.current?.title && it.artist == previous.current?.artist } == true ||
            (current?.videoId != null && current.videoId == previous.current?.videoId)
        val rawBuffering = player.playWhenReady && (
            player.playbackState == Player.STATE_BUFFERING ||
                (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0)
            )
        // Screen-off continuity: while the selected track is under explicit
        // lossless-first resolution, ExoPlayer reports not-playing (loader
        // blocked in runBlocking) and refresh() would downgrade the state â€”
        // releasing the service wake/wifi locks mid-resolve so a locked
        // screen stalls until unlock. Preserve the intended playing state.
        val rawPlaying = player.isPlaying
        val isBuffering = player.playWhenReady && (rawBuffering || (selectionIsResolving && (!rawPlaying || previous.isBuffering)))
        val isPlayingState = rawPlaying || (player.playWhenReady && selectionIsResolving && previous.isPlaying)
        // Never zero out a known duration when ExoPlayer briefly reports
        // TIME_UNSET (buffering / container not parsed yet): that reset froze
        // the bar at 0:00 and disabled seeking until the next event.
        val dur = effectiveDuration(player.duration, player, previous.durationMs)
        val currentMediaMatch = isCurrentMediaMatch(player, previous.current)
        val pos = if (!exclusiveUsbOutput.isActive() && player.playbackState != Player.STATE_IDLE && currentMediaMatch) {
            settleSeekPosition(player.currentPosition.coerceAtLeast(0L)).let { raw ->
                if (previous.positionMs == 0L && player.playbackState == Player.STATE_BUFFERING && raw > 1_500L) 0L else raw
            }
        } else {
            previous.positionMs
        }
        val hasExplicitPrevious = sameTrack && isExplicitQuality(previous.audioCodec, previous.bitDepth, previous.samplingRateKHz)
        val streamForCurrent = if (!hasExplicitPrevious) {
            player.currentMediaItem?.localConfiguration?.customCacheKey?.let(preparedStreams::get)
                ?: preparedStreams.values.firstOrNull { it.url == player.currentMediaItem?.localConfiguration?.uri?.toString() }
                ?: current?.let { findPreparedStreamFor(it, it.videoId, it.mediaIdKey() in losslessBypassMediaIds) }
        } else null

        val next = MusicPlayerState(
            current = current,
            queue = queue,
            currentIndex = player.currentMediaItemIndex.takeIf { player.mediaItemCount > 0 } ?: -1,
            sourceLabel = previous.sourceLabel,
            sourcePlaylistId = previous.sourcePlaylistId,
            isEndlessQueue = discoverQueueActive || radioQueueActive,
            isPlaying = isPlayingState,
            isBuffering = isBuffering,
            positionMs = pos,
            bufferedPositionMs = player.bufferedPosition.coerceAtLeast(0),
            durationMs = dur,
            shuffleEnabled = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
            speed = player.playbackParameters.speed,
            pitch = player.playbackParameters.pitch,
            bitrateKbps = previous.bitrateKbps.takeIf { hasExplicitPrevious } ?: streamForCurrent?.bitrateKbps,
            audioCodec = previous.audioCodec.takeIf { hasExplicitPrevious } ?: streamForCurrent?.audioCodec,
            isLossless = (previous.isLossless && sameTrack) || (streamForCurrent?.isLossless == true),
            bitDepth = previous.bitDepth.takeIf { hasExplicitPrevious } ?: streamForCurrent?.bitDepth,
            samplingRateKHz = previous.samplingRateKHz.takeIf { hasExplicitPrevious } ?: streamForCurrent?.samplingRateKHz,
            sleepTimerRemainingMs = sleepTimerDeadlineMs?.minus(SystemClock.elapsedRealtime())?.coerceAtLeast(0),
            error = if (isPlayingState) null else previous.error,
            playlistEnded = previous.playlistEnded,
        )
        // automix telemetry is written from another thread, take it from the
        // current value instead of `previous` so we don't write back a stale one
        _state.update { live -> next.withSubsystemStateFrom(live) }
        persistPlaybackSession()
        updateSignalPath()
    }

    companion object {
        /**
         * Fallback target when the DAC descriptor lacks the source rate.
         * Resamples to a clock rate supported by the DAC (including 48kHz, 96kHz, etc.)
         * so playback continues flawlessly without the DAC going silent on clock mismatch.
         * Priority:
         * 1. Same-family integer divisor (e.g. 88.2 -> 44.1, 192 -> 96).
         * 2. Same-family integer multiple (e.g. 44.1 -> 88.2, 48 -> 96).
         * 3. Same clock family (44.1k or 48k family), closest to source rate.
         * 4. Closest supported rate overall (e.g. 44.1k -> 48kHz).
         * Returns null only if the source rate is already supported natively,
         * or if supportedHz is empty / sourceHz invalid.
         */
        fun selectExclusiveRateFallback(sourceHz: Int?, supportedHz: List<Int>): Int? {
            val src = sourceHz?.takeIf { it > 0 } ?: return null
            val supported = supportedHz.filter { it > 0 }.toSet()
            if (supported.isEmpty() || src in supported) return null

            // When a DAC lacks a high-rate 44.1 kHz crystal (88.2 / 176.4 / 352.8 / 705.6 kHz),
            // prefer its native 48 kHz-family hardware crystal (96 / 192 / 384 / 48 kHz) where
            // USB High-Speed 125us microframes have exact integer frame counts (12 / 24 / 48 / 6).
            if (src > 44100 && src % 44100 == 0) {
                val family48 = supported.filter { it % 48000 == 0 }
                if (family48.isNotEmpty()) {
                    val hiRes48 = family48.filter { it >= src }.minOrNull()
                        ?: family48.maxOrNull()
                    if (hiRes48 != null) return hiRes48
                }
            }

            // 1. Same-family integer divisor (e.g. 192 -> 96 or 48)
            val divisors = supported.filter { it < src && src % it == 0 }
            divisors.maxOrNull()?.let { return it }

            // 2. Same-family integer multiple (e.g. 44.1 -> 88.2, 48 -> 96)
            val multiples = supported.filter { it > src && it % src == 0 }
            multiples.minOrNull()?.let { return it }

            // 3. Same clock family (44.1k family vs 48k family), closest to source
            val is441Family = (src % 44100 == 0)
            val is48Family = (src % 48000 == 0)
            val sameFamily = supported.filter {
                (is441Family && it % 44100 == 0) || (is48Family && it % 48000 == 0)
            }
            sameFamily.minByOrNull { kotlin.math.abs(it - src) }?.let { return it }

            // 4. Closest supported rate overall (e.g. 44.1k -> 48kHz)
            return supported.minByOrNull { kotlin.math.abs(it - src) }
        }

        const val YOUTUBE_PROMOTE_BUDGET_MS = 8_000L
        const val MISSING_ARTIST_METADATA_TIMEOUT_MS = 1_200L
        /** Total cap for one YouTube fallback chain from fork, covering the
         *  promote wait plus every stacked re-resolve. Normal resolves take
         *  seconds; past this the track fails fast instead of spinning. */
        const val YT_RESOLVE_TOTAL_TIMEOUT_MS = 12_000L
        /** Cap for one mid-track re-resolve (the YT budget above plus margin). */
        const val RECOVERY_RESOLVE_TIMEOUT_MS = 15_000L
        /** Budget for a seamless same-file URL swap; the read-ahead buffer covers it. */
        const val SEAMLESS_URL_REFRESH_TIMEOUT_MS = 5_000L
        const val MAX_REFRESHED_URL_ENTRIES = 64
        const val DISCOVER_QUEUE_BATCH_SIZE = 16
        const val DISCOVER_QUEUE_REFILL_THRESHOLD = 8
        const val RADIO_QUEUE_BATCH_SIZE = 35
        const val RADIO_QUEUE_REFILL_THRESHOLD = 14
        const val PLAYBACK_PREFERENCES_NAME = "lastwave_playback_session"
        /** Persisted BeatMatch trust memory (audio verdicts + stored-id metadata verdicts). */
        const val BEAT_MATCH_MEMORY_KEY = "beat_match_trust_memory"
        /** Budget for fetching a stored videoId's catalog metadata before trusting it. */
        const val STORED_VIDEO_ID_METADATA_TIMEOUT_MS = 3_500L
        /** Ticker-driven session persistence cadence (explicit state changes persist immediately). */
        const val TICKER_PERSIST_INTERVAL_MS = 2_000L
        /** Collapsed-player cadence: the mini bar updates at 4 fps. */
        const val VISIBLE_TICKER_CADENCE_MS = 250L
        /** Steady-state progress ticker cadence while no LastWave screen is visible. */
        const val BACKGROUND_TICKER_CADENCE_MS = 1_000L
        /** In-app volume is saved this long after the slider stops moving. */
        const val APP_VOLUME_PERSIST_DEBOUNCE_MS = 400L
        /** Podcast resume-position checkpoint cadence. */
        const val PODCAST_PROGRESS_INTERVAL_MS = 10_000L
        /** Played ratio at (or past) which an episode counts as finished. */
        const val PODCAST_FINISHED_RATIO = 0.95
        /** Masks pre-seek position reads with the seek target while ExoPlayer lands. */
        const val SEEK_SETTLE_WINDOW_MS = 400L
        /** Signal-path report + stream-health sampling cadence while playing. */
        const val SIGNAL_PATH_TICK_MS = 1_000L
        const val MAX_PLAYBACK_RETRIES = 3
        /** Fast Start head-start for best-quality lossless before racing instant fallback (0.25s). */
        const val BEST_QUALITY_HEADSTART_MS = 250L
        const val STARTUP_PROVIDER_RESOLVE_MS = 1_500L
        const val STARTUP_PROVIDER_PROBE_MS = 350L
        /** "Best quality first": crisp bounded wait before fast fallback plays immediately. */
        const val BEST_QUALITY_WAIT_MS = 450L
        /** ...stretched to this, probe included, if the addon has found the song by then. */
        const val BEST_QUALITY_RESOLVING_WAIT_MS = 900L
        const val STARTUP_PROBE_BYTES = 4 * 1024L
        /** Fallback resolve kept alive after a provider wins, for instant failover. */
        const val STARTUP_FALLBACK_KEEPALIVE_MS = 14_000L
        const val MIN_BANDWIDTH_SAMPLE_BYTES = 256L * 1024
        const val MEASURED_BANDWIDTH_MAX_AGE_MS = 5 * 60_000L
        /** No quality swap this close to a planned AutoMix splice. */
        const val AUTOMIX_SWAP_GUARD_MS = 15_000L
        val NEUTRAL_MEDIA_HEADERS = mapOf(
            "Accept" to "audio/*,*/*;q=0.8",
            "Accept-Encoding" to "identity",
        )
        const val LOSSLESS_BACKGROUND_BUDGET_MS = 9_000L
        /** Largest runtime gap between the playing stream and a mid-song swap candidate. */
        const val HOT_SWAP_MAX_LENGTH_DRIFT_MS = 3_000L
        const val HOT_SWAP_PROBE_SPEED = 4f
        const val HOT_SWAP_PROBE_TIMEOUT_MS = 4_000L
        const val HOT_SWAP_READY_TIMEOUT_MS = 4_500L
        /**
         * A player's reported position is a blend for about a second after its
         * output starts, so the settle never ends before this. After it, two
         * agreeing drift windows are enough; the full [HOT_SWAP_SETTLE_MS] is
         * still the ceiling on outputs (Bluetooth) where the position keeps
         * moving.
         */
        const val HOT_SWAP_SETTLE_MIN_MS = 1_000L
        const val HOT_SWAP_INPLACE_FADE_STEPS = 6
        const val HOT_SWAP_INPLACE_FADE_STEP_MS = 25L
        const val HOT_SWAP_SETTLE_POLL_MS = 100L
        /** Short averaging window used only to decide that the drift is stable. */
        const val HOT_SWAP_SETTLE_READS = 12
        const val HOT_SWAP_SETTLE_STABLE_MS = 3L
        const val HOT_SWAP_SETTLE_STABLE_READS = 2
        /** Queue items past the next one whose addon search is pre-warmed. */
        const val SEARCH_WARM_AHEAD = 4
        const val SEARCH_WARM_DELAY_MS = 1_000L
        /** Top search/playlist results warmed per settled result set. */
        const val SEARCH_RESULT_WARM_COUNT = 2
        const val SEARCH_RESULT_WARM_DWELL_MS = 650L
        /** A first guess at what a seek on the standby takes, so it lands just behind the live position. */
        const val HOT_SWAP_SEEK_LEAD_MS = 200L
        const val HOT_SWAP_SEEK_LEAD_MAX_MS = 3_000L
        const val HOT_SWAP_LAND_BEHIND_MS = 100L
        const val HOT_SWAP_SKIP_MAX_MS = 2_000L
        /** Longer than the audio any output holds (6.6 s over Bluetooth). */
        const val HOT_SWAP_SKIP_LAND_TIMEOUT_MS = 10_000L
        const val HOT_SWAP_SETTLE_MS = 1_500L
        const val HOT_SWAP_PROBE_MIN_RUNWAY_MS = 15_000L
        const val AUDITION_MIN_BUFFER_MS = 3_000L
        const val AUDITION_TIMEOUT_MS = 5_000L
        const val HOT_SWAP_ALIGN_ROUNDS = 6
        const val HOT_SWAP_DRIFT_READS = 40
        const val HOT_SWAP_DRIFT_READ_GAP_MS = 7L
        const val HOT_SWAP_ALIGNED_MS = 4L
        /** Beyond this the two decks are heard as a double hit during the fade. */
        const val HOT_SWAP_MAX_DRIFT_MS = 8L
        const val HOT_SWAP_FADE_STEPS = 20
        const val HOT_SWAP_FADE_STEP_MS = 12L
        /** First keep-alive backoff after a transient stream failure. */
        const val RECOVERY_BACKOFF_BASE_MS = 1_000L
        /** Keep-alive backoff ceiling for repeated transient failures. */
        const val RECOVERY_BACKOFF_MAX_MS = 30_000L
        /** Consecutive failures for the same mediaId before auto-advance is
         *  allowed. First transient failure holds with tap-to-retry so a
         *  slow first OPUS resolve never looks like a 1-2s play-then-skip.
         *  Proven-dead (confirmed-unplayable / unsupported) still skips at once. */
        const val MIN_UNAVAILABLE_ATTEMPTS_BEFORE_SKIP = 2
        /** A failure at/after this position means the track audibly played,
         *  so it must hold with tap-to-retry instead of auto-skipping. */
        const val MIN_AUDIBLE_PLAYBACK_MS = 1_000L
        /** Tail window where a pinned READY+playWhenReady state counts as a
         *  missed natural advance and triggers the lossless-first watchdog. */
        const val END_OF_TRACK_STALL_THRESHOLD_MS = 750L
        /** A car/headset disconnect is not a natural track end for this long. */
        const val ROUTE_LOSS_END_HOLD_MS = 60_000L
    /** A tail this far short of the expected duration is a premature end. */
    const val PREMATURE_END_TOLERANCE_MS = 1_500L
    /** Replays of the same tail before the track is accepted as finished. */
    const val MAX_PREMATURE_END_RECOVERIES = 2
        /** Grace before a tail-parked window (pos pinned at the duration
         *  with playWhenReady, no ENDED) is force-advanced. Well above
         *  gapless handoffs (ms) and resolve hiccups, far below "stuck
         *  at -0:00 forever". */
        const val TAIL_PIN_TIMEOUT_MS = 5_000L
        /** Debounce so STATE_ENDED + ticker watchdog can't churn generations. */
        const val AUTO_ADVANCE_DEBOUNCE_MS = 3_000L
        /** Minimum spacing between ANY two natural auto-advances (stops double-skips). */
        const val AUTO_ADVANCE_MIN_SPACING_MS = 1_200L
        /** Poll cadence used while the downloader yields to an armed standby. */
        const val CURRENT_TRACK_CACHE_STANDBY_YIELD_MS = 500L
        /** UI-playing but ExoPlayer frozen (pos + buffer) this long means a
         *  silent window, not slow loading â€” legit rebuffers advance the
         *  buffer and reset the clock. Well above normal hitches, far below
         *  a full silent track. */
        const val RENDER_STALL_TIMEOUT_MS = 8_000L
        /** Playhead frozen while STATE_READY + isPlaying=true (e.g. wedged AudioTrack
         *  after a Bluetooth/headphone route transition) triggers fast self-recovery. */
        const val FROZEN_PLAYHEAD_TIMEOUT_MS = 2_500L
        /** Frozen this long counts as "not actually playing" for MediaSession/AVRCP truth. */
        const val FROZEN_PLAYHEAD_REPORT_MS = 1_800L
        /** How long an external Play holds a transient ENDED before auto-advancing. */
        const val RESUME_GRACE_WINDOW_MS = 8_000L

        /**
         * Decides whether a STATE_ENDED that arrived [sinceResumeMs] after an
         * external Play is a too-early wake-up hiccup rather than the song
         * genuinely finishing. Uses elapsed time vs the song's remaining
         * duration at resume, NOT the current position: a song paused in its
         * final seconds must still be held (and finished), while a genuine end
         * after playing out the remaining time advances normally.
         */
        internal fun isTransientEndedDuringResumeGrace(
            sinceResumeMs: Long,
            remainingMs: Long,
            positionMs: Long,
        ): Boolean = if (remainingMs > 0L) {
            // Shorter tracks/tails need a proportional tolerance: a 0.8s tail
            // with a 1s fixed margin could never be held, so a transient ENDED
            // right after reconnect skipped the song.
            val tolerance = minOf(1_000L, (remainingMs / 2).coerceAtLeast(250L))
            sinceResumeMs + tolerance < remainingMs
        } else {
            // Unknown duration: only hold an ENDED that arrives right at the start.
            positionMs < 2_000L
        }
        /** Rendering with an advancing position yet no active music stream
         *  this long means gated output, not a startup gap (those last a
         *  second or two). User-muted-to-zero still counts as active, so
         *  this never fires on a deliberately silent phone. */
        const val INAUDIBLE_TIMEOUT_MS = 10_000L
        const val MUSIC_ACTIVE_CHECK_INTERVAL_MS = 1_000L
        /** Renderer-reset, then PCM16 sink rebuild (if playhead frozen), then re-resolve.
         *  Beyond that the error/unavailable machinery owns the window — never loop forever. */
        const val MAX_SILENT_RECOVERIES = 3
        const val PLAYBACK_RETRY_BASE_DELAY_MS = 350L
        const val PLAYBACK_RETRY_JITTER_MS = 250L
        const val NEXT_TRACK_PREFETCH_BYTES = 128L * 1024
        const val NEXT_TRACK_PREFETCH_SEGMENTS = 3L
        const val NEXT_TRACK_PREFETCH_DELAY_MS = 500L
        /** Delayed start keeps current-track caching off the startup path. */
        const val CURRENT_TRACK_CACHE_START_DELAY_MS = 6_000L
        /** Bounded windows: progressive ahead-cache, never a full predownload. */
        const val CURRENT_TRACK_CACHE_CHUNK_BYTES = 2L * 1024 * 1024
        const val CURRENT_TRACK_CACHE_CHUNK_DELAY_MS = 500L
        /** Safety cap so one hi-res FLAC cannot fill the whole stream cache. */
        const val CURRENT_TRACK_CACHE_MAX_BYTES = 48L * 1024 * 1024
        const val CURRENT_TRACK_CACHE_MAX_SKIP_WINDOWS = 64
        const val MAX_PREPARED_STREAMS = 256
        const val MAX_KNOWN_DURATIONS = 512
        const val RESOLVED_URL_EXPIRY_MARGIN_MS = 2 * 60 * 1000L
        /** Paused remote stream without a live preparedStreams record is re-resolved after this long. */
        const val STALE_PAUSED_STREAM_MS = 10 * 60 * 1000L
        /** Even cached remote URLs are refreshed after sitting paused this long (dead sockets/tokens). */
        const val MAX_IDLE_REMOTE_STREAM_MS = 45 * 60 * 1000L
        /** Frozen STATE_BUFFERING/isLoading stall timeout before forcing fresh stream resolution. */
        const val STALLED_BUFFER_TIMEOUT_MS = 7_500L

        internal fun shouldRefreshRemoteStreamOnResume(
            isLocalTrack: Boolean,
            hasNonPlaceholderUri: Boolean,
            hasPreparedEntry: Boolean,
            isPreparedExpired: Boolean,
            pausedDurationMs: Long,
            networkChangedSincePause: Boolean = false,
        ): Boolean {
            if (isLocalTrack) return false
            if (!hasNonPlaceholderUri || isPreparedExpired || networkChangedSincePause) return true
            if (!hasPreparedEntry && pausedDurationMs >= STALE_PAUSED_STREAM_MS) return true
            return pausedDurationMs >= MAX_IDLE_REMOTE_STREAM_MS
        }

        internal fun shouldReanchorAudioTrackOnResume(
            routeChangedWhilePaused: Boolean,
            fromExternalController: Boolean,
            onBluetoothOutput: Boolean,
            pausedDurationMs: Long,
        ): Boolean = routeChangedWhilePaused || (fromExternalController && onBluetoothOutput && pausedDurationMs >= 2_500L)

        /**
         * Returns the ordered queue indices that precede [selectedIndex] in a replayed or
         * restored queue so [playJournal] lets the Back/Previous button step cleanly back
         * through every earlier track in that queue (both linear and shuffled).
         */
        const val MAX_SESSION_PLAYED_HISTORY = 500

        internal fun normalizedSongSignature(title: String, artist: String): String {
            val t = title.trim().lowercase().replace(Regex("""\s+"""), " ")
            if (t.isBlank()) return ""
            val a = artist.trim().lowercase().replace(Regex("""\s+"""), " ")
            return "$t|$a"
        }

        /**
         * Chooses the starting track when reshuffling a queue so neither the currently playing
         * song nor any already-played song is immediately replayed while unplayed tracks exist.
         */
        internal fun pickFreshShuffleStartIndex(
            totalCount: Int,
            requestedIndex: Int,
            currentKey: String?,
            currentSignature: String?,
            mediaKeyAt: (Int) -> String?,
            songSignatureAt: (Int) -> String,
            playedKeys: Set<String>,
            playedSignatures: Set<String>,
            random: Random = Random.Default,
        ): Int {
            if (totalCount <= 1) return 0
            val safeReq = requestedIndex.coerceIn(0, totalCount - 1)
            fun isCurrent(idx: Int): Boolean {
                val key = mediaKeyAt(idx)
                val sig = songSignatureAt(idx)
                return (!currentKey.isNullOrBlank() && key == currentKey) ||
                    (!currentSignature.isNullOrBlank() && sig == currentSignature)
            }
            fun isPlayed(idx: Int): Boolean {
                val key = mediaKeyAt(idx)
                val sig = songSignatureAt(idx)
                return isCurrent(idx) ||
                    (!key.isNullOrBlank() && key in playedKeys) ||
                    (sig.isNotBlank() && sig in playedSignatures)
            }
            if (!isPlayed(safeReq)) return safeReq
            val unplayed = (0 until totalCount).filterNot(::isPlayed)
            if (unplayed.isNotEmpty()) return unplayed[random.nextInt(unplayed.size)]
            val notCurrent = (0 until totalCount).filterNot(::isCurrent)
            if (notCurrent.isNotEmpty()) return notCurrent[random.nextInt(notCurrent.size)]
            return safeReq
        }

        /**
         * Builds a genuinely fresh shuffle cycle:
         *  - Slot 0 is ALWAYS [currentIndex] (already playing; never scheduled again later in the cycle).
         *  - Next come ALL unplayed tracks (not matching [currentIndex] and not in [playedKeys]/[playedSignatures])
         *    in fresh random order.
         *  - Previously played tracks (and any duplicate copies of [currentIndex]) come ONLY at the tail.
         */
        internal fun buildFreshShuffleOrder(
            totalCount: Int,
            currentIndex: Int,
            mediaKeyAt: (Int) -> String?,
            songSignatureAt: (Int) -> String,
            playedKeys: Set<String>,
            playedSignatures: Set<String>,
            random: Random = Random.Default,
        ): List<Int> {
            if (totalCount <= 0) return emptyList()
            val safeCurrent = currentIndex.coerceIn(0, totalCount - 1)
            if (totalCount == 1) return listOf(0)
            val currentKey = mediaKeyAt(safeCurrent)
            val currentSig = songSignatureAt(safeCurrent)
            val unplayed = mutableListOf<Int>()
            val played = mutableListOf<Int>()
            for (idx in 0 until totalCount) {
                if (idx == safeCurrent) continue
                val key = mediaKeyAt(idx)
                val sig = songSignatureAt(idx)
                val matchesCurrent = (!currentKey.isNullOrBlank() && key == currentKey) ||
                    (currentSig.isNotBlank() && sig == currentSig)
                val wasPlayed = matchesCurrent ||
                    (!key.isNullOrBlank() && key in playedKeys) ||
                    (sig.isNotBlank() && sig in playedSignatures)
                if (wasPlayed) played += idx else unplayed += idx
            }
            unplayed.shuffle(random)
            played.shuffle(random)
            return buildList(totalCount) {
                add(safeCurrent)
                addAll(unplayed)
                addAll(played)
            }
        }

        /**
         * Decides whether an asynchronously appended radio/discover batch may auto-advance
         * playback onto the first newly appended track. Never steals playback from a song
         * the user just clicked that is still resolving or freshly queued at 0 ms!
         */
        internal fun shouldAutoResumeAppendedQueue(
            playbackState: Int,
            resumePlaybackImmediately: Boolean,
            playRequestActive: Boolean,
            currentUriScheme: String?,
            currentPositionMs: Long,
            currentDurationMs: Long,
            playWhenReady: Boolean = true,
        ): Boolean {
            if (playRequestActive || currentUriScheme == "lastwave") return false
            if (resumePlaybackImmediately) return true
            // A user/system pause at the tail of the last track (Bluetooth
            // noisy pause, lock-screen pause, focus loss) must never be
            // overridden by a radio/discover refill arriving seconds later.
            if (!playWhenReady) return false
            if (playbackState != Player.STATE_ENDED) return false
            if (currentPositionMs < 2_000L && currentDurationMs > 5_000L) return false
            return true
        }

        internal fun reorderPlayOrder(
            order: List<Int>,
            fromQueueIndex: Int,
            toQueueIndex: Int,
        ): List<Int> {
            val fromSlot = order.indexOf(fromQueueIndex)
            val toSlot = order.indexOf(toQueueIndex)
            if (fromSlot < 0 || toSlot < 0 || fromSlot == toSlot) return order
            return order.toMutableList().apply {
                val moved = removeAt(fromSlot)
                add(toSlot, moved)
            }
        }

        internal fun priorQueueIndicesForJournal(
            trackCount: Int,
            selectedIndex: Int,
            shuffleEnabled: Boolean,
            savedShuffleOrder: List<Int>,
        ): List<Int> {
            if (trackCount <= 1 || selectedIndex !in 0 until trackCount) return emptyList()
            if (shuffleEnabled && savedShuffleOrder.size == trackCount) {
                val pos = savedShuffleOrder.indexOf(selectedIndex)
                return if (pos > 0) savedShuffleOrder.subList(0, pos).toList() else emptyList()
            }
            return if (selectedIndex > 0) (0 until selectedIndex).toList() else emptyList()
        }
        /** Offline license renewal attempt before giving up to streaming. */
        const val OFFLINE_LICENSE_RENEW_TIMEOUT_MS = 8_000L
        val PERMANENT_PLAYBACK_ERROR_CODES = setOf(
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        )
        val SLEEP_TIMER_MINUTES = intArrayOf(0, 15, 30, 60)
    }
}

internal fun PlayableTrack.withYoutubeArtwork(): PlayableTrack =
    if (artworkUrl.isNullOrBlank() && !videoId.isNullOrBlank()) {
        copy(artworkUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg")
    } else this

internal fun PlayableTrack.toMediaItem(resolved: MusicPlayer.ResolvedStream? = null): MediaItem {
    val playbackUri = if (resolved != null) {
        Uri.parse(resolved.url)
    } else if (playbackUrl?.isNotBlank() == true) {
        if (playbackUrl.startsWith("/")) {
            Uri.fromFile(java.io.File(playbackUrl))
        } else {
            Uri.parse(playbackUrl)
        }
    } else if (!videoId.isNullOrBlank()) {
        Uri.Builder().scheme("lastwave").authority("youtube").appendPath(videoId)
            .appendQueryParameter("title", title)
            .appendQueryParameter("artist", artist)
            .build()
    } else {
        Uri.Builder().scheme("lastwave").authority("search")
            .appendQueryParameter("title", title)
            .appendQueryParameter("artist", artist)
            .build()
    }
    val mediaIdKey = mediaIdKey()
    return MediaItem.Builder()
        .setMediaId(mediaIdKey)
        .setUri(playbackUri)
        .apply {
            (resolved?.mimeType ?: playbackMimeType)?.takeIf(String::isNotBlank)?.let(::setMimeType)
            resolved?.let {
                setCustomCacheKey(it.cacheKey)
                // Segmented provider module: MPD uri + Widevine config so the
                // stock DASH source decrypts chunk-by-chunk via MediaCrypto.
                it.segmentedDrm?.let { descriptor ->
                    SegmentedDashBridge.drmConfigurationFor(descriptor)?.let(::setDrmConfiguration)
                }
            }
        }
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
                .setAlbumTitle(album)
                .setArtworkUri((artworkUrl?.takeIf(String::isNotBlank)
                    ?: (videoId ?: resolved?.youtubeCandidate?.videoId)?.let {
                        "https://i.ytimg.com/vi/$it/hqdefault.jpg"
                    })?.let(Uri::parse))
                .setIsPlayable(true)
                .setExtras(
                    android.os.Bundle().apply {
                        val d = durationMs ?: resolved?.durationMs
                        if (d != null && d > 0L) putLong("durationMs", d)
                        internalTrackId?.takeIf { it.isNotBlank() }?.let { putString("internalTrackId", it) }
                        putString("mediaType", mediaType.name)
                        showId?.takeIf { it.isNotBlank() }?.let { putString("showId", it) }
                        isrc?.takeIf { it.isNotBlank() }?.let { putString("isrc", it) }
                        spotifyId?.takeIf { it.isNotBlank() }?.let { putString("spotifyId", it) }
                        previewUrl?.takeIf { it.isNotBlank() }?.let { putString("previewUrl", it) }
                        putBoolean("isExplicit", isExplicit)
                    }
                )
                .build(),
        )
        .build()
}

internal fun com.lastwave.app.playback.resolve.StreamCache.toPlayerStream(): MusicPlayer.ResolvedStream {
    val ytStream = toYouTubeAudioStream()
    val trueBitrate = ytStream.bitrate.takeIf { it > 0 }?.let { (it + 500) / 1_000 }
    val rawCodec = ytStream.codec?.substringBefore(',')?.trim()?.uppercase()?.ifBlank {
        ytStream.mimeType?.substringAfter("audio/")?.substringBefore(';')?.uppercase()?.ifBlank { "WEBM" } ?: "WEBM"
    } ?: "WEBM"
    val codec = when {
        rawCodec.contains("OPUS") || rawCodec == "WEBM" -> "OPUS"
        rawCodec.contains("M4A") || rawCodec.contains("MP4") || rawCodec.contains("MP4A") || rawCodec.contains("AAC") -> "AAC"
        else -> rawCodec
    }
    val cleanMime = ytStream.mimeType?.substringBefore(';')?.trim().orEmpty()
    val headers = buildMap {
        putAll(ytStream.requestHeaders)
        if (!ytStream.userAgent.isNullOrBlank()) {
            put("User-Agent", ytStream.userAgent)
        }
        put("Origin", "https://music.youtube.com")
        put("Referer", "https://music.youtube.com/")
    }
    return MusicPlayer.ResolvedStream(
        url = ytStream.url,
        mimeType = cleanMime,
        bitrateKbps = trueBitrate,
        audioCodec = codec,
        cacheKey = ytStream.mediaCacheKey,
        qualityTier = LosslessMusicApi.QUALITY_YOUTUBE,
        requestHeaders = headers,
        isLossless = false,
        samplingRateKHz = ytStream.sampleRateHz?.let { it / 1_000.0 },
        youtubeCandidate = ytStream,
        durationMs = ytStream.durationMs?.takeIf { it > 0 },
        expiresAtEpochMs = ytStream.expiresAtEpochMs,
        userAgent = ytStream.userAgent,
    )
}

/** Best-effort container/MIME guess for a manually entered audio URL. */
internal fun guessAudioMimeType(url: String): String {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return when {
        path.endsWith(".m3u8") || path.contains("m3u8") -> "application/x-mpegURL"
        path.endsWith(".mp3") -> "audio/mpeg"
        path.endsWith(".m4a") || path.endsWith(".mp4") || path.endsWith(".aac") -> "audio/mp4"
        path.endsWith(".flac") -> "audio/flac"
        path.endsWith(".ogg") || path.endsWith(".opus") -> "audio/ogg"
        path.endsWith(".wav") -> "audio/wav"
        path.endsWith(".webm") -> "audio/webm"
        else -> "audio/mpeg"
    }
}

internal fun PlayableTrack.mediaIdKey(): String = when {
    !playbackUrl.isNullOrBlank() -> {
        val url = playbackUrl
        if (url.startsWith("http://") || url.startsWith("https://")) "remote:$url" else "local:$url"
    }
    !videoId.isNullOrBlank() -> videoId
    else -> "query:${artist.lowercase()}|${title.lowercase()}"
}

fun PlayableTrack.isLocalTrack(): Boolean =
    playbackUrl?.let { url ->
        (url.startsWith("/") || url.startsWith("content://") || url.startsWith("file://")) &&
            !url.contains("tidal_mpd") && !url.contains("segdrm_mpd")
    } == true || (mediaIdKey().startsWith("local:") && !mediaIdKey().contains("tidal_mpd") && !mediaIdKey().contains("segdrm_mpd"))

internal fun MediaItem.toPlayableTrack(): PlayableTrack {
    val uriStr = localConfiguration?.uri?.toString()
    val isCachedManifest = uriStr?.contains("tidal_mpd") == true ||
        uriStr?.contains("segdrm_mpd") == true ||
        uriStr?.endsWith(".mpd") == true
    val localUri = when {
        mediaId.startsWith("local:") -> {
            when {
                uriStr?.startsWith("content://") == true || uriStr?.startsWith("file://") == true || uriStr?.startsWith("/") == true -> uriStr
                else -> mediaId.removePrefix("local:")
            }
        }
        uriStr?.startsWith("content://") == true -> uriStr
        uriStr?.startsWith("file://") == true && !isCachedManifest -> uriStr
        else -> null
    }
    val dur = mediaMetadata.extras?.getLong("durationMs")?.takeIf { it > 0L }
    val mediaType = mediaMetadata.extras?.getString("mediaType")
        ?.let { name -> runCatching { MediaType.valueOf(name) }.getOrNull() }
        ?: MediaType.SONG
    return PlayableTrack(
        title = mediaMetadata.title?.toString().orEmpty().ifBlank { "Unknown track" },
        artist = mediaMetadata.artist?.toString().orEmpty().ifBlank { "Unknown artist" },
        album = mediaMetadata.albumTitle?.toString(),
        artworkUrl = mediaMetadata.artworkUri?.toString(),
        videoId = mediaId.takeUnless { it.startsWith("query:") || it.startsWith("local:") },
        internalTrackId = mediaMetadata.extras?.getString("internalTrackId"),
        playbackUrl = localUri,
        playbackMimeType = localConfiguration?.mimeType,
        durationMs = dur,
        mediaType = mediaType,
        showId = mediaMetadata.extras?.getString("showId"),
        trackNumber = mediaMetadata.trackNumber ?: mediaMetadata.extras?.getInt("trackNumber")?.takeIf { it > 0 },
        isrc = mediaMetadata.extras?.getString("isrc"),
        spotifyId = mediaMetadata.extras?.getString("spotifyId"),
        previewUrl = mediaMetadata.extras?.getString("previewUrl"),
        isExplicit = mediaMetadata.extras?.getBoolean("isExplicit") == true,
    )
}

fun GeneratedTrack.toPlayableTrack(): PlayableTrack {
    // Decode percent-encoded local paths left in older playlists (Uri.fromFile().path
    // stored `/Music/Onyx%20Music/...`, which ExoPlayer could never open).
    val localUrl = com.lastwave.app.data.generate.LocalAudioFormats.normalizeLocalAudioUrl(url)
    if (localUrl != null) {
        // Local songs / downloaded copies: played straight from storage.
        return PlayableTrack(
            title = name,
            artist = artist,
            album = album,
            artworkUrl = artworkUrl,
            playbackUrl = localUrl,
            playbackMimeType = com.lastwave.app.data.generate.LocalAudioFormats.mimeFor(localUrl),
            durationMs = durationMs,
            trackNumber = trackNumber,
            isrc = isrc,
            spotifyId = spotifyId,
            previewUrl = previewUrl,
            isExplicit = isExplicit,
        )
    }
    val videoId = youtubeVideoIdOrNull()
    return PlayableTrack(
        title = name,
        artist = artist,
        album = album,
        artworkUrl = artworkUrl ?: videoId?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" },
        videoId = videoId,
        durationMs = durationMs,
        trackNumber = trackNumber,
        isrc = isrc,
        spotifyId = spotifyId,
        previewUrl = previewUrl,
        isExplicit = isExplicit,
    )
}

fun YouTubeMusicTrack.toPlayableTrack(): PlayableTrack =
    PlayableTrack(
        title = title.trim(),
        artist = artist.trim(),
        album = album?.trim(),
        artworkUrl = artworkUrl,
        videoId = videoId.takeIf(String::isNotBlank),
        durationMs = durationSeconds?.takeIf { it > 0 }?.times(1_000L),
        isExplicit = isExplicit,
    )

internal fun PlayableTrack.queueKey(): String =
    PureRadioQueue.queueKey(this)

/**
 * Samsung One UI ships vendor FLAC decoders (c2.sec.flac.decoder,
 * OMX.SEC.FLAC.Decoder, OMX.Exynos.FLAC.Decoder) that decode 24-bit hi-res
 * FLAC to packed 24-bit PCM while failing to advertise
 * KEY_PCM_ENCODING = ENCODING_PCM_24BIT_PACKED in the output MediaFormat.
 * The 3-byte samples are then consumed as 2-byte: buffers drain exactly
 * 3/2 faster â€” chipmunk pitch at ~1.5x speed â€” and broken Left/Right byte
 * boundaries surface as harsh digital noise. Only FLAC is affected;
 * Opus/AAC/MP3 play normally, which is why the fault isolated to Samsung
 * hardware playing lossless files.
 *
 * Demotes Samsung vendor decoders to the end of the FLAC codec list so the
 * reliable reference AOSP software decoder (c2.android.flac.decoder) wins.
 * Every other mime type keeps Android's default codec order untouched.
 */
@OptIn(UnstableApi::class)
internal val accurateAudioMediaCodecSelector =
    MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
        val decoderInfos = runCatching {
            MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType,
                requiresSecureDecoder,
                requiresTunnelingDecoder,
            )
        }.getOrDefault(emptyList())
        if (decoderInfos.isEmpty()) {
            emptyList()
        } else {
            // Deprioritize buggy vendor decoders (Samsung One UI / Exynos hardware decoders)
            // across audio MIME types to avoid misreported sample rates, 1.5x fast pitch shifts,
            // or digital boundary distortion. Standard AOSP/Google reference decoders take priority.
            decoderInfos.sortedBy { info -> audioDecoderPriority(info.name) }
        }
    }

/** 0 = trusted reference decoder, 1 = proprietary vendor decoder (demoted to avoid clock skew). */
internal fun audioDecoderPriority(name: String): Int {
    val lower = name.lowercase()
    return if (lower.contains("sec.") || lower.contains("exynos") ||
        lower.contains("mtk") || lower.contains("mediatek") || lower.contains("omx.mtk.") ||
        lower.contains("c2.mtk.") || lower.contains("coloros")) 1 else 0
}

internal fun PlayableTrack.searchQueueTitleKey(): String = title
    .lowercase()
    .replace(SEARCH_TITLE_VARIANT, " ")
    .replace(SEARCH_TITLE_NON_CHARACTER, "")

internal val SEARCH_TITLE_VARIANT = Regex(
    """\s*[\[(][^)\]]*\b(?:official|video|audio|lyrics?|cover|karaoke|remaster(?:ed)?|live|version|edit|mix|slowed|reverb)[^)\]]*[])]""",
    RegexOption.IGNORE_CASE,
)
internal val SEARCH_TITLE_NON_CHARACTER = Regex("[^\\p{L}\\p{N}]+")
