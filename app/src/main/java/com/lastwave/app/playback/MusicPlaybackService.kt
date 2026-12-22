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


internal const val WAKELOCK_RELEASE_GRACE_MS = 10_000L
internal const val EXPANDED_HEIGHT_DP = 152
internal const val CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
internal const val CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
internal const val CONTENT_STYLE_LIST = 1
internal const val MAX_CAR_QUEUE_ITEMS = 100
internal const val MAX_CAR_QUEUE_BEFORE_CURRENT = 50
internal const val MAX_WAVE_USER_PLAYLISTS = 5
internal const val WAVE_SEEK_DISCONTINUITY_MS = 1_500L
internal const val CHANNEL_ID = "lastwave_playback_v3"
internal const val LEGACY_CHANNEL_ID = "lastwave_playback_v2"
internal const val LEGACY_CHANNEL_ID_V1 = "lastwave_playback"
internal const val NOTIFICATION_ID = 4102
internal const val ACTION_PREVIOUS = "com.lastwave.app.playback.PREVIOUS"
internal const val ACTION_TOGGLE = "com.lastwave.app.playback.TOGGLE"
internal const val ACTION_NEXT = "com.lastwave.app.playback.NEXT"
internal const val ACTION_LIKE = "com.lastwave.app.playback.LIKE"
internal const val ACTION_SHUFFLE = "com.lastwave.app.playback.SHUFFLE"
internal const val ACTION_REPEAT = "com.lastwave.app.playback.REPEAT"
internal const val ACTION_TOGGLE_REPEAT = "com.lastwave.app.playback.TOGGLE_REPEAT"
internal const val ACTION_STOP = "com.lastwave.app.playback.STOP"

internal val TOPIC_SUFFIX_REGEX = Regex("""(?i)\s*-\s*topic$""")
internal val VEVO_SUFFIX_REGEX = Regex("""(?i)\s*vevo$""")
internal val TITLE_SUFFIX_REGEX = Regex(
    """(?i)\s*[\(\[](official\s*(music\s*)?video|official\s*audio|visualizer|audio|lyric\s*video|lyrics|hd|4k|remastered|hq)[\)\]]""",
)

internal data class CleanTrackMetadata(val title: String, val artist: String)

internal fun sameServiceState(previous: MusicPlayerState, current: MusicPlayerState): Boolean =
    previous.current == current.current &&
        previous.queue == current.queue &&
        previous.currentIndex == current.currentIndex &&
        previous.isPlaying == current.isPlaying &&
        previous.isBuffering == current.isBuffering &&
        previous.durationMs == current.durationMs &&
        previous.speed == current.speed &&
        previous.shuffleEnabled == current.shuffleEnabled &&
        previous.repeatMode == current.repeatMode &&
        previous.isCasting == current.isCasting &&
        previous.appVolume == current.appVolume &&
        previous.error == current.error &&
        (previous.isPlaying || current.isPlaying || previous.positionMs == current.positionMs)

/**
 * Foreground playback host and standard Android MediaSession bridge. It
 * gives the singleton player lock-screen, notification, headset, Bluetooth
 * and external hardware controls without requiring notification-listener
 * access.
 */
@AndroidEntryPoint
class MusicPlaybackService : MediaBrowserServiceCompat() {
    @Inject lateinit var musicPlayer: MusicPlayer
    @Inject lateinit var scrobbleRepository: ScrobbleRepository
    @Inject lateinit var scrobblerPreferences: ScrobblerPreferences

    @Inject lateinit var themeRepository: ThemeRepository
    @Inject lateinit var artworkRepository: com.lastwave.app.data.artwork.ArtworkRepository
    @Inject lateinit var androidAutoLibrary: AndroidAutoMediaLibrary
    @Inject lateinit var lyricsRepository: com.lastwave.app.data.lyrics.LyricsRepository
    @Inject lateinit var trackLikeController: TrackLikeController
    @Inject lateinit var playlistRepository: PlaylistRepository
    @Inject lateinit var jamPlaybackSync: com.lastwave.app.playback.jam.JamPlaybackSync
    @Inject lateinit var spotifySilentMirrorManager: com.lastwave.app.data.spotify.mirror.SpotifySilentMirrorManager

    // SupervisorJob stops sibling failure propagation; the handler below
    // additionally stops an unexpected exception in any fire-and-forget
    // launch (scrobble, artwork, notification publish) from reaching the
    // default handler and killing the whole process mid-playback. These are
    // swallowed on purpose — but they still reach the on-disk log, so a
    // repeatedly failing subsystem is visible instead of invisible.
    internal val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, error ->
                com.lastwave.app.diagnostics.AppLog.e(
                    "MusicPlaybackService",
                    "Suppressed playback service coroutine failure",
                    error,
                )
            },
    )
    // A handful of ROMs ship broken or deliberately crippled media-session
    // stacks where constructing a MediaSession or MediaController throws, or
    // the binder calls fail at runtime. Audio playback itself never depends
    // on either handle, so they stay nullable and every use degrades to
    // notification-only transport controls instead of crashing the service.
    internal var mediaSession: MediaSessionCompat? = null
    internal var platformSessionToken: MediaSession.Token? = null
    internal var ownController: MediaController? = null
    internal var settings = ScrobblerSettings()
    internal var detectorJob: Job? = null
    internal var detectedKey = ""
    internal var nowPlayingAnnouncedKey = ""
    @Volatile internal var nowPlayingInFlight = false
    internal var accumulatedMs = 0L
    internal var lastPositionMs = 0L
    internal var nearStartConfirmTicks = 0
    internal var startedAtEpochSec = 0L
    internal var submissionAttempted = false
    internal var retryCount = 0
    internal var pendingPreviousTrack: PlayableTrack? = null
    internal var pendingPreviousStartedAt: Long = 0L
    internal var cleanedSourceTitle = ""
    internal var cleanedSourceArtist = ""
    internal var cleanedMetadata = CleanTrackMetadata("", "")
    internal var artworkJob: Job? = null
    /** Feeds synced lyrics to the OriginOS music card / Origin Island (vivo only). */
    internal var originLyricsJob: Job? = null
    internal var originLyricsMediaId: String? = null
    internal var artworkUrl: String? = null
    internal var artworkBitmap: Bitmap? = null
    internal var artworkContentUri: android.net.Uri? = null
    internal var activeAppIcon: com.lastwave.app.data.local.AppIcon = com.lastwave.app.data.local.AppIcon.DEFAULT
    /**
     * Capped at 320px (<= 400KB ARGB_8888) so MediaMetadataCompat IPC into
     * system_server and Bluetooth AVRCP (e.g. Tesla) never triggers
     * TransactionTooLargeException when multiple bitmap keys are populated.
     */
    internal val sessionArtworkLimitPx: Int by lazy {
        val platformLimit = runCatching {
            val id = resources.getIdentifier("config_mediaMetadataBitmapMaxSize", "dimen", "android")
            if (id != 0) resources.getDimensionPixelSize(id) else 0
        }.getOrDefault(0).takeIf { it > 0 }
            ?: (320 * resources.displayMetrics.density).toInt()
        minOf(platformLimit, 320)
    }
    internal var notificationSignature = ""
    internal var widgetSignature = ""
    internal var waveWidgetSignature = ""
    internal var systemStateSignature = ""
    internal var legacyBroadcastSignature = ""
    internal var sessionQueueSignature = ""
    internal var carBrowseQueueSignature = ""
    @Volatile internal var isPlaybackForeground = false
    /** startForeground() was called once, even if the rich notification is not built yet. */
    @Volatile private var foregroundClaimed = false
    internal var artworkRequestKey = ""
    internal var notificationPalette = NotificationPalette.default()
    internal var wavePlaylistShortcuts: List<WavePlaylistShortcut> = emptyList()
    internal var lastWaveObservedState: MusicPlayerState? = null
    internal var lastWaveObservedAtMs = 0L
    internal var castVolumeProvider: VolumeProviderCompat? = null
    internal var playbackWakeLock: PowerManager.WakeLock? = null
    internal var playbackWifiLock: WifiManager.WifiLock? = null
    internal var wakeLockReleaseJob: Job? = null
    internal var lastSessionPlaybackState: Int = PlaybackStateCompat.STATE_NONE
    internal var lastSessionPositionMs: Long = 0L
    internal var lastSessionElapsedMs: Long = 0L
    internal var lastSessionSpeed: Float = 0f
    internal var bufferingSinceElapsedMs: Long = 0L
    private var avrcpVerifyJob: Job? = null
    private var avrcpSyncJob: Job? = null
    private var headsetHookClickJob: Job? = null
    private var headsetHookClickCount: Int = 0
    @Volatile internal var lastExternalSkipAtMs = 0L
    private var lastExternalSkipDirection: String = ""
    /** AVRCP/car units sometimes deliver the same Play/Pause key twice for one press. */
    private var lastPlayPauseKeyAtMs = 0L
    private var externalPauseJob: Job? = null
    internal var carSearchJob: Job? = null

    private fun cancelDeferredExternalPause() {
        externalPauseJob?.cancel()
        externalPauseJob = null
    }

    private fun logExternalControl(action: String, detail: String, result: String = "requested") {
        com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
            action = action,
            detail = detail,
            result = result,
        )
    }

    private fun pauseNowFromExternal(source: String) {
        cancelDeferredExternalPause()
        avrcpVerifyJob?.cancel()
        musicPlayer.pause()
        publishSystemState(musicPlayer.state.value, force = true)
        val st = musicPlayer.state.value
        logExternalControl(
            "external_pause",
            "source=$source track='${st.current?.title.orEmpty().take(40)}' pos=${st.positionMs}ms",
            "paused",
        )
    }

    private fun handleExternalPause(source: String) {
        val st = musicPlayer.state.value
        val defer = shouldDeferExternalPause(
            hasPendingPlayRequest = musicPlayer.hasPendingPlayRequest(),
            isBuffering = st.isBuffering,
        )
        if (!defer) {
            pauseNowFromExternal(source)
            return
        }
        if (externalPauseJob?.isActive == true) {
            logExternalControl("external_pause", "source=$source", "duplicate_deferred")
            return
        }
        logExternalControl(
            "external_pause",
            "source=$source track='${st.current?.title.orEmpty().take(40)}' resolving=true",
            "deferred_for_burst",
        )
        externalPauseJob = scope.launch {
            delay(EXTERNAL_PAUSE_BURST_GRACE_MS)
            externalPauseJob = null
            pauseNowFromExternal("deferred:$source")
        }
    }

    private fun handleExternalSkip(direction: String, move: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (isDuplicateExternalSkip(lastExternalSkipAtMs, lastExternalSkipDirection, now, direction)) {
            logExternalControl("external_skip", "dir=$direction", "duplicate_ignored")
            return
        }
        lastExternalSkipAtMs = now
        lastExternalSkipDirection = direction
        cancelDeferredExternalPause()
        avrcpVerifyJob?.cancel()
        val st = musicPlayer.state.value
        logExternalControl(
            "external_skip",
            "dir=$direction track='${st.current?.title.orEmpty().take(40)}' pos=${st.positionMs}ms",
            "requested",
        )
        promoteForPlayback()
        move()
        publishSystemState(musicPlayer.state.value, force = true)
    }

    override fun onCreate() {
        super.onCreate()
        WaveWidgetUpdater.setPlaybackServiceActive(true)
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        playbackWakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "LastWave:PlaybackWakeLock",
        )?.apply { setReferenceCounted(false) }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        playbackWifiLock = wifiManager?.createWifiLock(
            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "LastWave:PlaybackWifiLock",
        )?.apply { setReferenceCounted(false) }

        createNotificationChannel()
        // Android gives a startForegroundService() caller only ~5 s. Media
        // session, artwork and Hilt setup can exceed that on a cold or
        // memory-pressured start (observed as
        // ForegroundServiceDidNotStartInTimeException when pressing Play).
        // Claim the foreground slot with a minimal notification before the
        // expensive setup; promoteForPlayback() upgrades it afterwards.
        val startupTrack = runCatching { musicPlayer.state.value.current }.getOrNull()
        if (startupTrack != null) {
            val claimed = runCatching {
                val notification = minimalPlaybackNotification(
                    title = startupTrack.title,
                    text = startupTrack.artist,
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }.isSuccess
            if (claimed) foregroundClaimed = true
        }
        runCatching {
            val mbrComponent = android.content.ComponentName(
                this,
                androidx.media.session.MediaButtonReceiver::class.java,
            )
            val mbrIntent = Intent(Intent.ACTION_MEDIA_BUTTON).setComponent(mbrComponent)
            val mbrFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val mbrPendingIntent = PendingIntent.getBroadcast(this, 0, mbrIntent, mbrFlags)
            val session = MediaSessionCompat(this, "OnyxMusicPlayer", mbrComponent, mbrPendingIntent).apply {
                setFlags(
                    MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                        MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS,
                )
                setMediaButtonReceiver(mbrPendingIntent)
                setPlaybackToLocal(android.media.AudioManager.STREAM_MUSIC)
                setCallback(object : MediaSessionCompat.Callback() {
                    override fun onPlay() {
                        // A newer Play cancels any deferred Pause from a fast Play/Pause burst
                        // while a resolve was still in flight.
                        cancelDeferredExternalPause()
                        // Promote to foreground immediately on external Play (Tesla / Bluetooth AVRCP)
                        // so Android 12-17 background limits never throttle network resolution or audio.
                        promoteForPlayback()
                        if (musicPlayer.state.value.current == null) {
                            runCatching { musicPlayer.restoreSessionIfNeeded() }
                        }
                        runCatching { this@apply.isActive = true }
                        val before = musicPlayer.state.value
                        com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                            action = "external_play",
                            detail = "track='${before.current?.title.orEmpty().take(40)}' pos=${before.positionMs}ms " +
                                "statePlaying=${before.isPlaying} buffering=${before.isBuffering} " +
                                "error=${before.error != null} pendingRequest=${musicPlayer.hasPendingPlayRequest()}",
                            result = "requested",
                        )
                        musicPlayer.resume(fromExternalController = true)
                        // Immediately reflect truthful state (BUFFERING/PLAYING/PAUSED) and verify
                        // shortly after so Tesla never runs an optimistic fake progress bar.
                        publishSystemState(musicPlayer.state.value, force = true)
                        scheduleExternalPlayVerification()
                    }
                    override fun onPause() {
                        handleExternalPause("session_pause")
                    }
                    override fun onSkipToNext() {
                        handleExternalSkip("next") { musicPlayer.next() }
                    }
                    override fun onSkipToPrevious() {
                        handleExternalSkip("previous") { musicPlayer.previous() }
                    }
                    override fun onSeekTo(pos: Long) {
                        logExternalControl("external_seek", "pos=${pos}ms", "requested")
                        musicPlayer.seekTo(pos)
                    }
                    override fun onFastForward() {
                        val st = musicPlayer.state.value
                        val dur = st.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
                        musicPlayer.seekTo((st.positionMs + 10_000L).coerceAtMost(dur))
                    }
                    override fun onRewind() {
                        val st = musicPlayer.state.value
                        musicPlayer.seekTo((st.positionMs - 10_000L).coerceAtLeast(0L))
                    }
                    override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
                        val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            mediaButtonEvent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            mediaButtonEvent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                        }
                        if (keyEvent != null) {
                            val isHandledKey = when (keyEvent.keyCode) {
                                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                                KeyEvent.KEYCODE_HEADSETHOOK,
                                KeyEvent.KEYCODE_MEDIA_PLAY,
                                KeyEvent.KEYCODE_MEDIA_PAUSE,
                                KeyEvent.KEYCODE_MEDIA_NEXT,
                                KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                                KeyEvent.KEYCODE_MEDIA_REWIND,
                                KeyEvent.KEYCODE_MEDIA_STOP -> true
                                else -> false
                            }
                            if (isHandledKey) {
                                if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                                    when (keyEvent.keyCode) {
                                        KeyEvent.KEYCODE_HEADSETHOOK -> {
                                            // Support standard 1-tap Play/Pause, 2-tap Skip Next, 3-tap Skip Previous
                                            // on Bluetooth earbuds, wired inline remotes, and steering-wheel buttons.
                                            headsetHookClickCount = (headsetHookClickCount + 1).coerceAtMost(3)
                                            headsetHookClickJob?.cancel()
                                            if (headsetHookClickCount >= 3) {
                                                headsetHookClickCount = 0
                                                onSkipToPrevious()
                                            } else {
                                                headsetHookClickJob = scope.launch {
                                                    delay(280L)
                                                    val clicks = headsetHookClickCount
                                                    headsetHookClickCount = 0
                                                    when (clicks) {
                                                        1 -> {
                                                            if (musicPlayer.isEffectivelyPlaying()) onPause() else onPlay()
                                                        }
                                                        2 -> onSkipToNext()
                                                        else -> if (clicks >= 3) onSkipToPrevious()
                                                    }
                                                }
                                            }
                                        }
                                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                            // One physical/AVRCP press can arrive twice; toggling
                                            // twice looked like the button did nothing. Also decide
                                            // using the engine's actual state: a stale
                                            // state.isPlaying=true turned "Play" into "Pause".
                                            val now = SystemClock.elapsedRealtime()
                                            if (now - lastPlayPauseKeyAtMs < 180L) return true
                                            lastPlayPauseKeyAtMs = now
                                            val st = musicPlayer.state.value
                                            val treatAsPlaying = musicPlayer.isEffectivelyPlaying()
                                            com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                                                action = "external_toggle",
                                                detail = "enginePlaying=$treatAsPlaying statePlaying=${st.isPlaying} " +
                                                    "buffering=${st.isBuffering} error=${st.error != null}",
                                                result = if (treatAsPlaying) "pause" else "play",
                                            )
                                            if (treatAsPlaying) onPause() else onPlay()
                                        }
                                        KeyEvent.KEYCODE_MEDIA_PLAY -> onPlay()
                                        KeyEvent.KEYCODE_MEDIA_PAUSE -> onPause()
                                        KeyEvent.KEYCODE_MEDIA_NEXT -> onSkipToNext()
                                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> onSkipToPrevious()
                                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> onFastForward()
                                        KeyEvent.KEYCODE_MEDIA_REWIND -> onRewind()
                                        KeyEvent.KEYCODE_MEDIA_STOP -> onStop()
                                    }
                                }
                                // Consume BOTH ACTION_DOWN and ACTION_UP so super never double-fires on Bluetooth AVRCP.
                                return true
                            }
                        }
                        return super.onMediaButtonEvent(mediaButtonEvent)
                    }
                    // A stop from an external controller (Bluetooth/car unit,
                    // OEM media card, system UI) ends playback but must not
                    // destroy the session. Wiping the queue, the persisted
                    // session and the notification here turned a routine focus
                    // hand-off — another app taking over the media card, which
                    // some OEM skins report as a stop — into "the song
                    // disappears and I have to reopen the app". The
                    // notification's own Stop action and ACTION_STOP still do
                    // the destructive stop.
                    override fun onStop() {
                        pauseNowFromExternal("session_stop")
                    }
                    override fun onSkipToQueueItem(id: Long) = musicPlayer.seekToQueueItem(id.toInt())
                    override fun onSetShuffleMode(shuffleMode: Int) {
                        musicPlayer.setShuffleEnabled(shuffleMode != PlaybackStateCompat.SHUFFLE_MODE_NONE)
                    }
                    override fun onSetRepeatMode(repeatMode: Int) {
                        musicPlayer.setRepeatMode(
                            when (repeatMode) {
                                PlaybackStateCompat.REPEAT_MODE_ONE -> androidx.media3.common.Player.REPEAT_MODE_ONE
                                PlaybackStateCompat.REPEAT_MODE_ALL,
                                PlaybackStateCompat.REPEAT_MODE_GROUP -> androidx.media3.common.Player.REPEAT_MODE_ALL
                                else -> androidx.media3.common.Player.REPEAT_MODE_OFF
                            },
                        )
                    }
                    override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
                        if (mediaId == OriginOsMusicCard.EMPTY_LIST_MEDIA_ID) return
                        cancelDeferredExternalPause()
                        if (mediaId != null && OriginOsMusicCard.isQueueMediaId(mediaId)) {
                            // Resolve queue ids (including the vivo card's
                            // index+identity ids) against the LIVE queue, so a
                            // stale car/card list can never jump to whatever
                            // song shifted into that slot.
                            val index = OriginOsMusicCard.resolveQueueMediaIndex(mediaId, musicPlayer.state.value.queue)
                            if (index == null || index < 0) {
                                logExternalControl(
                                    "external_play_media_id",
                                    "mediaId=${mediaId.take(60)}",
                                    "stale_ignored",
                                )
                                return
                            }
                            logExternalControl("external_play_media_id", "mediaId=queue:$index")
                            playCarMediaId("queue:$index")
                            return
                        }
                        logExternalControl("external_play_media_id", "mediaId=${mediaId.orEmpty().take(60)}")
                        mediaId?.let { playCarMediaId(OriginOsMusicCard.queueMediaIdOf(it)) }
                    }
                    override fun onSetRating(rating: RatingCompat?) {
                        if (rating?.ratingStyle == RatingCompat.RATING_HEART) setCurrentTrackLiked(rating.hasHeart())
                    }
                    override fun onCustomAction(action: String?, extras: Bundle?) {
                        when (action) {
                            ACTION_LIKE -> toggleNotificationLike()
                            ACTION_REPEAT, ACTION_TOGGLE_REPEAT -> musicPlayer.cycleRepeatMode()
                            ACTION_SHUFFLE -> musicPlayer.toggleShuffle()
                            OriginOsMusicCard.ACTION_PLAY_MODE ->
                                setOriginOsLoopMode(extras?.getInt(OriginOsMusicCard.KEY_LOOP_MODE) ?: 0)
                        }
                    }
                    override fun onPlayFromSearch(query: String?, extras: Bundle?) {
                        cancelDeferredExternalPause()
                        val resolvedQuery = resolveCarSearchQuery(query, extras)
                        logExternalControl("voice_search", "query='${resolvedQuery.take(80)}'", "requested")
                        promoteForPlayback()
                        playCarSearch(resolvedQuery)
                    }
                })
                setSessionActivity(openAppPendingIntent())
                // The heart of external controllers, such as the OriginOS music card.
                setRatingType(RatingCompat.RATING_HEART)
                // KWGT / Bluetooth / headset discovery happens while idle too:
                // publish an initial state so media buttons (and widget play
                // buttons) can wake the player before any track is queued.
                setPlaybackState(
                    PlaybackStateCompat.Builder()
                        .setActions(
                            PlaybackStateCompat.ACTION_PLAY or
                                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                                PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or
                                PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH,
                        )
                        .setState(PlaybackStateCompat.STATE_NONE, 0, 0f)
                        .build(),
                )
                isActive = true
            }
            mediaSession = session
            sessionToken = session.sessionToken
            platformSessionToken = session.sessionToken.token as? MediaSession.Token
            ownController = platformSessionToken?.let { token -> MediaController(this, token) }
            ActiveMediaSessionHolder.ownToken = platformSessionToken
        }.onFailure { error ->
            android.util.Log.e("MusicPlaybackService", "System media integration unavailable; continuing audio-only", error)
            runCatching { mediaSession?.release() }
            mediaSession = null
            platformSessionToken = null
            ownController = null
            ActiveMediaSessionHolder.ownToken = null
        }
        notificationPalette = NotificationPalette.from(themeRepository.uiState.value.colorScheme)
        activeAppIcon = themeRepository.uiState.value.appIcon
        scope.launch {
            wavePlaylistShortcuts = loadWavePlaylistShortcuts()
            publishWaveWidget(musicPlayer.state.value, force = true)
        }
        scope.launch { scrobblerPreferences.settings.collect { settings = it } }
        scope.launch {
            themeRepository.uiState.collectLatest { theme ->
                val newPalette = NotificationPalette.from(theme.colorScheme)
                val iconChanged = theme.appIcon != activeAppIcon
                // Only force a notification rebuild when the palette or chosen app
                // logo actually changed — unrelated DataStore settings also flow
                // through this state and used to trigger pointless rebuilds.
                if (newPalette != notificationPalette || iconChanged) {
                    notificationPalette = newPalette
                    activeAppIcon = theme.appIcon
                    notificationSignature = ""
                    publishNotification(musicPlayer.state.value, force = true)
                }
            }
        }
        scope.launch {
            musicPlayer.state
                .onEach(::detectWaveSeek)
                // Position/buffer ticks arrive about 16 times per second for
                // the seek bar. Notification, widget and MediaSession chrome
                // do not need that cadence; Android extrapolates a playing
                // position from the published speed. Filter those ticks before
                // doing string work, artwork lookup and binder-state checks.
                .distinctUntilChanged(::sameServiceState)
                .collect { state ->
                    com.lastwave.app.diagnostics.SessionMarker.noteActivity(
                        this@MusicPlaybackService,
                        playing = state.isPlaying,
                        trackLoaded = state.current != null,
                    )
                    updateWakeLocks(state)
                    requestArtwork(state.current)
                    PlaybackBeacon.update(state)
                    publishSystemState(state)
                    publishNotification(state)
                    publishWidget(state)
                    publishOriginOsLyrics(state)
                    publishWaveWidget(state)
                    publishCarBrowseState(state)
                    detectTransition(state)
                    themeRepository.updateNowPlayingArtwork(state.current?.title, state.current?.artist, state.current?.artworkUrl)
                }
        }
        // Keep the cross-device beacon fresh even when no notification-level
        // state change is emitted: the distinct filter deliberately ignores
        // position ticks, but the beacon needs the live playhead every second.
        scope.launch {
            while (isActive) {
                delay(1_000L)
                val state = musicPlayer.state.value
                // Paused/stopped playback does not need a per-second beacon
                // refresh; state changes already reach PlaybackBeacon.update
                // through the collector above. Skipping the wakeup here is a
                // direct background battery win for a service that stays alive.
                if (state.current != null && (state.isPlaying || state.isBuffering)) {
                    PlaybackBeacon.update(
                        state.copy(positionMs = musicPlayer.progressState.value.positionMs),
                    )
                }
            }
        }
        scope.launch {
            artworkRepository.resolved.collect { map ->
                val current = musicPlayer.state.value.current ?: return@collect
                val key = com.lastwave.app.data.artwork.ArtworkNormalizer.cacheKey(current.title, current.artist)
                val resolvedUrl = map[key]
                if (!resolvedUrl.isNullOrBlank() && resolvedUrl != artworkUrl) {
                    fetchArtwork(resolvedUrl)
                    if (musicPlayer.state.value.isPlaying) {
                    }
                }
            }
        }
        scope.launch {
            androidAutoLibrary.playlistChanges.collect {
                notifyCarLibraryChanged(AndroidAutoMediaLibrary.PLAYLISTS_ID)
                notifyChildrenChangedSafely(OriginOsMusicCard.LIST_FAVORITE)
                wavePlaylistShortcuts = loadWavePlaylistShortcuts()
                publishWaveWidget(musicPlayer.state.value, force = true)
            }
        }
        scope.launch {
            androidAutoLibrary.downloadChanges.distinctUntilChanged().collect {
                notifyCarLibraryChanged(AndroidAutoMediaLibrary.DOWNLOADS_ID)
                notifyChildrenChangedSafely(OriginOsMusicCard.LIST_LOCAL)
            }
        }
        scope.launch {
            // The heart of the metadata follows a like made anywhere in the app.
            trackLikeController.likedTrackKeys.drop(1).collect {
                publishSystemState(musicPlayer.state.value)
                publishNotification(musicPlayer.state.value, force = true)
                publishWaveWidget(musicPlayer.state.value, force = true)
            }
        }
        startDetector()
        startAvrcpDriftWatcher()
        spotifySilentMirrorManager.attach(this, scope)
    }

    /**
     * After a Bluetooth / Tesla AVRCP Play command, re-publishes authoritative MediaSession
     * state at 600ms and 1800ms so if playback is still buffering, stalled, or paused, the
     * car head unit immediately corrects its optimistic progress bar instead of counting up
     * silently while the phone isn't playing.
     */
    private fun scheduleExternalPlayVerification() {
        avrcpVerifyJob?.cancel()
        avrcpVerifyJob = scope.launch {
            repeat(2) { attempt ->
                // Allow A2DP / LE Audio sinks waking from sniff mode to finish their
                // handshake before deciding a Play did not take. 1.1s was shorter than
                // many car head-unit wake-ups, so the "retry" interrupted good starts.
                delay(if (attempt == 0) 1_800L else 2_500L)
                val st = musicPlayer.state.value
                val actuallyPlaying = musicPlayer.isAudioActuallyPlayingForSession(st)
                if (attempt == 0 &&
                    !st.isBuffering &&
                    !musicPlayer.hasPendingPlayRequest() &&
                    st.isPlaying &&
                    !actuallyPlaying
                ) {
                    android.util.Log.w("MusicPlaybackService", "External Play did not reach live audio rendering (attempt 1) - retrying resume & syncing AVRCP")
                    musicPlayer.resume(fromExternalController = true)
                }
                // Force an unconditional PlaybackStateCompat broadcast (even if lastSessionPlaybackState
                // was already STATE_PAUSED) so car head units like Tesla that optimistically flip their
                // UI to Playing on tap snap right back to truth when another app holds focus or playback is paused.
                systemStateSignature = ""
                publishSystemState(musicPlayer.state.value, force = true)
            }
        }
    }

    /**
     * Periodically checks whether an AVRCP head unit's extrapolated seek position has drifted
     * from the real audio playhead (e.g., transient stall or route handoff) and forces a clean
     * PlaybackStateCompat resync whenever drift exceeds 3s or playing truth disagrees.
     */
    private fun startAvrcpDriftWatcher() {
        avrcpSyncJob?.cancel()
        avrcpSyncJob = scope.launch {
            while (isActive) {
                // 3 s drift checks only matter while audio is actually moving;
                // while paused, the state collector already publishes truth,
                // so a 15 s confirmation cadence is plenty and saves wakeups.
                val before = musicPlayer.state.value
                delay(if (before.isPlaying || before.isBuffering) AVRCP_DRIFT_CHECK_INTERVAL_MS else 15_000L)
                val st = musicPlayer.state.value
                val actuallyPlaying = musicPlayer.isAudioActuallyPlayingForSession(st)
                val nowElapsed = SystemClock.elapsedRealtime()
                val bufferingElapsedMs = if (st.isPlaying && (st.isBuffering || !actuallyPlaying)) {
                    if (bufferingSinceElapsedMs <= 0L) bufferingSinceElapsedMs = nowElapsed
                    (nowElapsed - bufferingSinceElapsedMs).coerceAtLeast(0L)
                } else {
                    bufferingSinceElapsedMs = 0L
                    0L
                }
                val expectedStateCode = resolveSessionPlaybackState(st, actuallyPlaying, bufferingElapsedMs)
                val actualPos = musicPlayer.currentPositionMs()
                val stateMismatch = expectedStateCode != lastSessionPlaybackState
                val drifted = lastSessionPlaybackState == PlaybackStateCompat.STATE_PLAYING &&
                    hasAvrcpPositionDrifted(
                        lastPublishedPosMs = lastSessionPositionMs,
                        lastPublishedElapsedMs = lastSessionElapsedMs,
                        lastPublishedSpeed = lastSessionSpeed,
                        actualPosMs = actualPos,
                        nowElapsedMs = nowElapsed,
                    )
                if (stateMismatch || drifted) {
                    publishSystemState(st.copy(positionMs = actualPos), force = true)
                }
            }
        }
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?,
    ): BrowserRoot? {
        if (mediaSession == null) return null
        // KWGT, Wear OS, Bluetooth companions and other third-party
        // controllers connect here as ordinary user apps — NOT as system /
        // car hosts. Returning null rejects the connection
        // (onConnectionFailed), which is why KWGT never listed LastWave as
        // a media app and its transport buttons did nothing. The browse tree
        // only exposes queue/playlist/download metadata, so any
        // UID-verified caller may browse; transport stays gated by the
        // session callback itself.
        if (!isAllowedMediaClient(clientPackageName, clientUid)) return null
        return BrowserRoot(
            AndroidAutoMediaLibrary.ROOT_ID,
            Bundle().apply {
                putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST)
                putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST)
                putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
            },
        )
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<List<MediaBrowserCompat.MediaItem>>,
    ) {
        result.detach()
        scope.launch {
            val children = runCatching {
                withContext(Dispatchers.IO) {
                    androidAutoLibrary.loadChildren(parentId, musicPlayer.state.value)
                }
            }.onFailure { error ->
                android.util.Log.w("MusicPlaybackService", "Android Auto browse failed for $parentId", error)
            }.getOrDefault(emptyList())
            result.sendResult(children)
        }
    }

    /**
     * The lists of the OriginOS music card: the queue, the playlists and the
     * downloads, all from the Android Auto browse tree. Everything else is
     * browsed as before.
     */
    override fun onLoadChildren(
        parentId: String,
        result: Result<List<MediaBrowserCompat.MediaItem>>,
        options: Bundle,
    ) {
        if (!OriginOsMusicCard.isList(parentId)) {
            super.onLoadChildren(parentId, result, options)
            return
        }
        result.detach()
        scope.launch {
            // Every list is a single page.
            val firstPage = options.getInt(OriginOsMusicCard.KEY_PAGE) == 0
            val children = if (!firstPage) emptyList() else runCatching {
                val state = musicPlayer.state.value
                when (parentId) {
                    OriginOsMusicCard.LIST_CURRENT -> state.queue.mapIndexed { index, track ->
                        MediaBrowserCompat.MediaItem(
                            MediaDescriptionCompat.Builder()
                                // Matches the media id of the metadata, so the card marks what plays.
                                .setMediaId(OriginOsMusicCard.mediaIdOf(index, track))
                                .setTitle(track.title)
                                .setSubtitle(track.artist)
                                .build(),
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE,
                        )
                    }.let { OriginOsMusicCard.singlePage(it, "Nothing playing", "Play something in Onyx Music") }
                    OriginOsMusicCard.LIST_FAVORITE -> OriginOsMusicCard.singlePage(
                        withContext(Dispatchers.IO) {
                            androidAutoLibrary.loadChildren(AndroidAutoMediaLibrary.PLAYLISTS_ID, state)
                        },
                        "No playlists",
                        "Your playlists show here",
                    )
                    else -> OriginOsMusicCard.singlePage(
                        withContext(Dispatchers.IO) {
                            androidAutoLibrary.loadChildren(AndroidAutoMediaLibrary.DOWNLOADS_ID, state)
                        },
                        "No downloads",
                        "Music downloaded in Onyx Music shows here",
                    )
                }
            }.onFailure { error ->
                android.util.Log.w("MusicPlaybackService", "Music card list failed for $parentId", error)
            }.getOrDefault(emptyList())
            result.sendResult(children)
        }
    }


    override fun onSearch(
        query: String,
        extras: Bundle?,
        result: Result<List<MediaBrowserCompat.MediaItem>>,
    ) {
        result.detach()
        scope.launch {
            val items = runCatching {
                withContext(Dispatchers.IO) { androidAutoLibrary.search(query) }
            }.onFailure { error ->
                android.util.Log.w("MusicPlaybackService", "Android Auto search failed", error)
            }.getOrDefault(emptyList())
            result.sendResult(items)
        }
    }



    /**
     * Stock Android music broadcasts (`com.android.music.metachanged` /
     * `playstatechanged` / `playbackcomplete`, plus the HTC doubles). KWGT,
     * Tasker, Zooper-style widgets and a long tail of headset/Bluetooth
     * helpers still listen for these alongside the modern MediaSession, and
     * several only list an app as a "media player" once they have seen one.
     * One ordered broadcast per track / play-state change; position ticks
     * are intentionally NOT rebroadcast.
     */
    internal fun broadcastLegacyState(state: MusicPlayerState) {
        val track = state.current
        val playing = state.isPlaying
        val signature = "${track?.title}|${track?.artist}|${track?.album}|$playing"
        if (signature == legacyBroadcastSignature) return
        legacyBroadcastSignature = signature
        val title = track?.title.orEmpty()
        val artist = track?.artist.orEmpty()
        val album = track?.album.orEmpty()
        val extras = { intent: Intent ->
            intent
                .putExtra("track", title)
                .putExtra("artist", artist)
                .putExtra("album", album)
                .putExtra("playing", playing)
                .putExtra("isPlaying", playing)
                .putExtra("duration", state.durationMs)
                .putExtra("position", state.positionMs)
                .putExtra("package", packageName)
        }
        runCatching {
            if (track != null) {
                sendBroadcast(
                    extras(Intent("com.android.music.metachanged"))
                        .putExtra("id", state.currentIndex.toLong()),
                )
                sendBroadcast(extras(Intent("com.htc.music.metachanged")))
            } else {
                sendBroadcast(Intent("com.android.music.playbackcomplete"))
            }
            sendBroadcast(extras(Intent("com.android.music.playstatechanged")))
            sendBroadcast(extras(Intent("com.htc.music.playstatechanged")))
        }.onFailure { error ->
            android.util.Log.w("MusicPlaybackService", "Legacy player broadcast failed", error)
        }
    }

    internal fun updateWakeLocks(state: MusicPlayerState) {
        val shouldHold = state.isPlaying || state.isBuffering
        if (shouldHold) {
            wakeLockReleaseJob?.cancel()
            wakeLockReleaseJob = null
            runCatching {
                if (playbackWakeLock?.isHeld == false) {
                    playbackWakeLock?.acquire()
                }
                if (playbackWifiLock?.isHeld == false) {
                    playbackWifiLock?.acquire()
                }
            }
        } else {
            if (wakeLockReleaseJob == null && (playbackWakeLock?.isHeld == true || playbackWifiLock?.isHeld == true)) {
                wakeLockReleaseJob = scope.launch {
                    delay(WAKELOCK_RELEASE_GRACE_MS)
                    runCatching {
                        if (playbackWakeLock?.isHeld == true) playbackWakeLock?.release()
                        if (playbackWifiLock?.isHeld == true) playbackWifiLock?.release()
                    }
                    wakeLockReleaseJob = null
                }
            }
        }
    }

    private fun minimalPlaybackNotification(title: String, text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_lastwave_logo_mono)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .build()
    }

    internal fun promoteForPlayback(): Boolean {
        if (isPlaybackForeground) return true
        // Browse-only Android Auto connections stay notification-free. A
        // started playback request promotes the already-bound service here.
        val notification = buildNotification(musicPlayer.state.value, artworkBitmap)
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { firstError ->
            android.util.Log.w("MusicPlaybackService", "Rich startup notification rejected; retrying minimal", firstError)
        }.recoverCatching {
            val minimal = minimalPlaybackNotification(
                title = musicPlayer.state.value.current?.title ?: "Onyx Music",
                text = musicPlayer.state.value.current?.artist ?: "Music player",
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    minimal,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(NOTIFICATION_ID, minimal)
            }
        }.isSuccess
        isPlaybackForeground = promoted
        if (promoted) foregroundClaimed = true
        if (!promoted) {
            android.util.Log.w("MusicPlaybackService", "Foreground promotion refused by system")
        }
        return promoted
    }


    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android gives startForegroundService() (e.g. a cold-start Play from a
        // Tesla/Bluetooth media button) only ~5 s to see startForeground().
        // Hilt + session + artwork setup can exceed that on a slow cold start
        // (ForegroundServiceDidNotStartInTimeException). Claim the slot with a
        // minimal notification immediately; promoteForPlayback() upgrades it to
        // the rich notification right after.
        // Promote to foreground only when playback is actually active. A
        // pause/stop/no-op command must not force a media-playback FGS; when an
        // action such as PLAY starts playback the state collector promotes the
        // service on the isPlaying edge. If we do promote while active and the
        // system refuses, bail with START_NOT_STICKY as before.
        val state = musicPlayer.state.value
        val fromWaveWidget = intent?.getBooleanExtra(
            WaveWidgetActionReceiver.EXTRA_WAVE_WIDGET,
            false,
        ) == true
        // Voice search (Google Assistant / Gemini "play X on LastWave") and
        // media buttons arrive through startForegroundService while nothing
        // plays yet. Not promoting them crashed the app ~5s later with
        // ForegroundServiceDidNotStartInTimeException; if nothing ends up
        // playing, demoteIfIdle() drops the notification again.
        val startsPlayback = intent?.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH ||
            intent?.action == Intent.ACTION_MEDIA_BUTTON
        val wantsForeground = state.isPlaying || state.isBuffering ||
            intent?.action == null || startsPlayback || state.current != null || fromWaveWidget
        // Android gives startForegroundService() only ~5 s to see
        // startForeground(). Hilt/session setup before promoteForPlayback() can
        // exceed that on a slow cold start (ForegroundServiceDidNotStartInTimeException
        // from MediaButtonReceiver). Claim the slot with a minimal notification
        // first, then promoteForPlayback() upgrades it to the rich notification.
        // Only do this when we are actually going to stay foreground, so a
        // stray STOP/NEXT on a dead service cannot leave a ghost notification.
        if (intent != null && wantsForeground && !isPlaybackForeground) {
            val fastClaimed = runCatching {
                val quick = minimalPlaybackNotification(
                    title = state.current?.title ?: "Onyx Music",
                    text = state.current?.artist ?: "Starting playback…",
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        quick,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, quick)
                }
            }.isSuccess
            if (fastClaimed) foregroundClaimed = true
        }
        if (wantsForeground) {
            if (!promoteForPlayback()) return START_NOT_STICKY
        }
        val loggedAction = intent?.action
        if (loggedAction != null) {
            val keyDetail = if (loggedAction == Intent.ACTION_MEDIA_BUTTON) {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT) as? android.view.KeyEvent)
                    ?.let { " key=${it.keyCode} event=${it.action}" }.orEmpty()
            } else ""
            com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                action = "media_action",
                detail = loggedAction + keyDetail,
            )
        }
        when (intent?.action) {
            Intent.ACTION_MEDIA_BUTTON -> {
                if (fromWaveWidget) handleWaveWidgetMediaButton(intent)
                else androidx.media.session.MediaButtonReceiver.handleIntent(mediaSession, intent)
            }
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> playCarSearch(
                resolveCarSearchQuery(intent.getStringExtra(android.app.SearchManager.QUERY), intent.extras),
            )
            ACTION_PREVIOUS -> musicPlayer.previous()
            ACTION_TOGGLE -> musicPlayer.togglePlayPause()
            ACTION_NEXT -> musicPlayer.next()
            ACTION_LIKE -> toggleNotificationLike()
            ACTION_SHUFFLE -> musicPlayer.toggleShuffle()
            ACTION_REPEAT, ACTION_TOGGLE_REPEAT -> musicPlayer.cycleRepeatMode()
            ACTION_STOP -> musicPlayer.stopAndClear()
        }
        // Any service start is also a repair point for a media notification the
        // user or an OEM cleaner removed while playback kept running.
        if (musicPlayer.state.value.current != null) {
            publishNotification(musicPlayer.state.value, force = true)
        }
        if (loggedAction != null) {
            com.lastwave.app.diagnostics.FlightRecorder.recordPlayback(
                action = "media_action_result",
                detail = loggedAction,
                result = if (musicPlayer.state.value.isPlaying) "playing" else "paused",
            )
        }
        return START_NOT_STICKY
    }



    override fun onTaskRemoved(rootIntent: Intent?) {
        // stopWithTask is false in the Manifest because it cannot express the
        // user's choice: this service deliberately stays a media-playback
        // foreground service whenever a track is loaded (even paused), and a
        // foreground service survives task removal. So the swipe behavior is
        // handled explicitly here.
        val shouldStop = musicPlayer.stopPlaybackOnTaskRemoved ||
            musicPlayer.state.value.current == null
        // Always flush exact playback position to disk before task swipe or service death.
        runCatching { musicPlayer.persistPlaybackSessionNow() }
        if (shouldStop) {
            // clearSession = false keeps the last queue/track restorable on the
            // next launch while still stopping audio, notification, cast and
            // wake/wifi locks immediately.
            scrobbleRepository.clearNowPlaying()
            musicPlayer.stopAndClear(clearSession = false)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Safety net: if the service is torn down while the singleton player is
        // still producing audio (an OEM stop, a system-initiated service stop
        // or a missed task-removal path), never leave orphaned playback behind.
        scrobbleRepository.clearNowPlaying()
        val playerState = musicPlayer.state.value
        if (playerState.isPlaying || playerState.isBuffering) {
            musicPlayer.stopAndClear(clearSession = false)
        }
        wakeLockReleaseJob?.cancel()
        wakeLockReleaseJob = null
        runCatching { if (playbackWakeLock?.isHeld == true) playbackWakeLock?.release() }
        runCatching { if (playbackWifiLock?.isHeld == true) playbackWifiLock?.release() }
        // The service is the last thing standing in a playback-only session, so
        // this is the last chance to get buffered log records onto disk.
        com.lastwave.app.diagnostics.AppLog.flush()
        detectorJob?.cancel()
        externalPauseJob?.cancel()
        externalPauseJob = null
        avrcpVerifyJob?.cancel()
        avrcpSyncJob?.cancel()
        artworkJob?.cancel()
        spotifySilentMirrorManager.detach()
        WaveWidgetUpdater.setPlaybackServiceActive(false)
        if (isPlaybackForeground || foregroundClaimed) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
            isPlaybackForeground = false
            foregroundClaimed = false
        }
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        val releasedToken = platformSessionToken
        runCatching { mediaSession?.isActive = false }
        runCatching { mediaSession?.release() }
        castVolumeProvider = null
        // Let KWGT-style listeners clear their cached track on service death.
        runCatching { sendBroadcast(Intent("com.android.music.playbackcomplete")) }
        platformSessionToken = null
        ownController?.let { controller -> ActiveMediaSessionHolder.clear(controller) }
        ActiveMediaSessionHolder.clearToken(releasedToken)
        scope.cancel()
        super.onDestroy()
    }



    internal companion object {
        const val WAKELOCK_RELEASE_GRACE_MS = 10_000L
        const val AVRCP_DRIFT_CHECK_INTERVAL_MS = 3_000L
        // Expanded RemoteViews content needs ~117dp (brand + title + artist +
        // album + 44dp controls + margins); 128dp clipped the transport row
        // whenever the album line was visible. 152dp leaves breathing room.
        const val EXPANDED_HEIGHT_DP = 152
        const val CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        const val CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        const val CONTENT_STYLE_LIST = 1
        const val MAX_CAR_QUEUE_ITEMS = 100
        const val MAX_CAR_QUEUE_BEFORE_CURRENT = 50
        const val MAX_WAVE_USER_PLAYLISTS = 5
        const val WAVE_SEEK_DISCONTINUITY_MS = 1_500L
        const val CHANNEL_ID = "lastwave_playback_v3"
        const val LEGACY_CHANNEL_ID = "lastwave_playback_v2"
        const val LEGACY_CHANNEL_ID_V1 = "lastwave_playback"
        const val NOTIFICATION_ID = 4102
        const val ACTION_PREVIOUS = "com.lastwave.app.playback.PREVIOUS"
        const val ACTION_TOGGLE = "com.lastwave.app.playback.TOGGLE"
        const val ACTION_NEXT = "com.lastwave.app.playback.NEXT"
        const val ACTION_LIKE = "com.lastwave.app.playback.LIKE"
        const val ACTION_SHUFFLE = "com.lastwave.app.playback.SHUFFLE"
        const val ACTION_REPEAT = "com.lastwave.app.playback.REPEAT"
        const val ACTION_TOGGLE_REPEAT = "com.lastwave.app.playback.TOGGLE_REPEAT"
        const val ACTION_STOP = "com.lastwave.app.playback.STOP"
    }
}
