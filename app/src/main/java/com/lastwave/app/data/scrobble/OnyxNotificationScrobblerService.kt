package com.lastwave.app.data.scrobble

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.lastwave.app.data.handoff.ExternalHandoffTrack
import com.lastwave.app.data.handoff.ExternalPlaybackHandoffManager
import com.lastwave.app.data.local.ScrobblerPreferences
import com.lastwave.app.data.local.ScrobblerSettings
import com.lastwave.app.data.spotify.mirror.SpotifySilentMirrorManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * System-wide Android Notification Listener Scrobbler (Pano Scrobbler-style).
 *
 * Monitors active [MediaController] sessions across external music apps
 * (Spotify, Apple Music, YouTube Music, SoundCloud, TIDAL, Qobuz, Plexamp,
 * Poweramp, etc.) while ignoring Onyx Music's own package (tracked directly
 * by MusicPlaybackService with exact playback position).
 */
@AndroidEntryPoint
class OnyxNotificationScrobblerService : NotificationListenerService() {

    @Inject lateinit var syncEngine: ScrobbleSyncEngine
    @Inject lateinit var scrobblerPreferences: ScrobblerPreferences
    @Inject lateinit var appFilterDao: ScrobbleAppFilterDao
    @Inject lateinit var spotifySilentMirrorManager: SpotifySilentMirrorManager
    @Inject lateinit var musicPlayer: dagger.Lazy<com.lastwave.app.playback.MusicPlayer>
    @Inject lateinit var handoffManager: ExternalPlaybackHandoffManager

    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, error ->
                Log.e(TAG, "Unhandled scrobbler service error", error)
            },
    )

    @Volatile private var settings = ScrobblerSettings()
    @Volatile private var appFilters: Map<String, ScrobbleAppFilterEntity> = emptyMap()
    private var mediaSessionManager: MediaSessionManager? = null
    private var sessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var tickerJob: Job? = null

    private data class TrackedExternalSession(
        val packageName: String,
        val appName: String,
        val trackKey: String,
        val canonicalKey: String,
        val title: String,
        val artist: String,
        var album: String,
        var genre: String,
        val mediaCategory: String,
        var artworkUrl: String?,
        var durationMs: Long,
        var startedAtEpochSec: Long,
        var accumulatedPlayMs: Long = 0L,
        var lastTickElapsedMs: Long = SystemClock.elapsedRealtime(),
        var lastReportedPosMs: Long = 0L,
        var nearStartTicks: Int = 0,
        var nowPlayingSent: Boolean = false,
        var scrobbled: Boolean = false,
        var scrobbledAtElapsedMs: Long = 0L,
    )

    private data class RecentlyScrobbledTombstone(
        val canonicalKey: String,
        val startedAtEpochSec: Long,
        val scrobbledAtElapsedMs: Long,
        val durationMs: Long,
        val lastKnownPosMs: Long,
    )

    private val trackerLock = Any()
    private val activeTracked = LinkedHashMap<String, TrackedExternalSession>()
    private val recentlyScrobbledByPkg = LinkedHashMap<String, RecentlyScrobbledTombstone>()
    private val trackedControllers = mutableListOf<MediaController>()
    private val controllerCallbacks = LinkedHashMap<MediaController, MediaController.Callback>()
    @Volatile private var lastOwnCanonicalKey: String = ""
    @Volatile private var lastOwnActiveElapsedMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        serviceScope.launch {
            scrobblerPreferences.settings.collect { settings = it }
        }
        serviceScope.launch {
            appFilterDao.observeAll().collect { filters ->
                appFilters = filters.associateBy { it.packageName }
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnectedFlag = true
        attachSessionManager()
        startTicker()
    }

    override fun onListenerDisconnected() {
        isConnectedFlag = false
        detachSessionManager()
        tickerJob?.cancel()
        tickerJob = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        isConnectedFlag = false
        detachSessionManager()
        tickerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun attachSessionManager() {
        detachSessionManager()
        val manager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
        mediaSessionManager = manager
        val component = ComponentName(this, OnyxNotificationScrobblerService::class.java)
        val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            updateControllers(controllers.orEmpty())
        }
        sessionsListener = listener
        runCatching {
            manager.addOnActiveSessionsChangedListener(listener, component)
            updateControllers(manager.getActiveSessions(component))
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach MediaSessionManager listener: ${err.message}")
        }
    }

    private fun detachSessionManager() {
        val manager = mediaSessionManager
        val listener = sessionsListener
        if (manager != null && listener != null) {
            runCatching { manager.removeOnActiveSessionsChangedListener(listener) }
        }
        synchronized(trackerLock) {
            controllerCallbacks.forEach { (controller, cb) ->
                runCatching { controller.unregisterCallback(cb) }
            }
            controllerCallbacks.clear()
            trackedControllers.clear()
        }
        sessionsListener = null
    }

    private fun updateControllers(controllers: List<MediaController>) {
        synchronized(trackerLock) {
            controllerCallbacks.forEach { (controller, cb) ->
                runCatching { controller.unregisterCallback(cb) }
            }
            controllerCallbacks.clear()
            trackedControllers.clear()

            for (controller in controllers) {
                val pkg = controller.packageName
                // Always ignore our own package; internal playback is tracked directly.
                if (pkg == packageName) continue
                trackedControllers += controller
                val cb = object : MediaController.Callback() {
                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        inspectController(controller)
                    }

                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        inspectController(controller)
                    }

                    override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) {
                        inspectController(controller)
                    }

                    override fun onQueueTitleChanged(title: CharSequence?) {
                        inspectController(controller)
                    }

                    override fun onSessionDestroyed() {
                        val shouldClear = synchronized(trackerLock) {
                            trackedControllers.remove(controller)
                            controllerCallbacks.remove(controller)
                            val stillHasOther = trackedControllers.any { it.packageName == pkg }
                            if (!stillHasOther) {
                                val removed = activeTracked.remove(pkg)
                                if (removed != null && removed.scrobbled) {
                                    recentlyScrobbledByPkg[pkg] = RecentlyScrobbledTombstone(
                                        canonicalKey = removed.canonicalKey,
                                        startedAtEpochSec = removed.startedAtEpochSec,
                                        scrobbledAtElapsedMs = removed.scrobbledAtElapsedMs.takeIf { it > 0L }
                                            ?: SystemClock.elapsedRealtime(),
                                        durationMs = removed.durationMs,
                                        lastKnownPosMs = removed.lastReportedPosMs,
                                    )
                                }
                                true
                            } else {
                                false
                            }
                        }
                        if (shouldClear) {
                            syncEngine.clearNowPlaying(pkg)
                            handoffManager.onExternalSessionDestroyed(pkg)
                        }
                    }
                }
                handoffManager.registerPauseHandler(pkg) {
                    runCatching { controller.transportControls.pause() }
                }
                runCatching {
                    controller.registerCallback(cb)
                    controllerCallbacks[controller] = cb
                }
            }
        }
        val snapshot = synchronized(trackerLock) { trackedControllers.toList() }
        for (controller in snapshot) {
            runCatching { inspectController(controller) }
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = serviceScope.launch {
            while (isActive) {
                delay(TICK_INTERVAL_MS)
                val snapshot = synchronized(trackerLock) {
                    trackedControllers.toList()
                }
                for (controller in snapshot) {
                    runCatching { inspectController(controller) }
                }
            }
        }
    }

    private fun isPackageAllowed(pkg: String): Boolean {
        if (pkg == packageName || pkg.isBlank()) return false
        // Avoid double-scrobbling Spotify while Onyx is silently mirroring playback to it.
        if (pkg in SPOTIFY_PACKAGES && spotifySilentMirrorManager.isMirroringActive.value) {
            return false
        }
        val current = settings
        if (!current.enabled) return false
        if (pkg in current.blockedPackages) return false

        val explicitFilter = appFilters[pkg]
        if (explicitFilter != null) return explicitFilter.isAllowed

        if (pkg in current.selectedPackages) return true
        if (current.autoScrobbleKnownPlayers && pkg in ScrobbleRulesEngine.KNOWN_MUSIC_PLAYERS) {
            return true
        }
        return false
    }

    private fun inspectController(controller: MediaController) {
        val pkg = controller.packageName
        if (!isPackageAllowed(pkg)) {
            val removed = synchronized(trackerLock) { activeTracked.remove(pkg) }
            if (removed != null) {
                syncEngine.clearNowPlaying(pkg)
            }
            return
        }

        val playbackState = controller.playbackState
        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val metadata = controller.metadata ?: return

        val rawTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        val rawArtist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""
        val rawAlbum = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val rawGenre = metadata.getString(MediaMetadata.METADATA_KEY_GENRE) ?: ""
        val durationMs = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
        val artworkUrl = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ART_URI)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)

        if (rawTitle.isBlank() || rawArtist.isBlank()) {
            if (!isPlaying) syncEngine.clearNowPlaying(pkg)
            return
        }

        val cleaned = ScrobbleRulesEngine.cleanMetadata(ScrobbleMetadata(rawTitle, rawArtist, rawAlbum))
        val trackKey = normalizeScrobbleTrackKey(cleaned.artist, cleaned.title)
        val canonicalKey = canonicalScrobbleKey(cleaned.artist, cleaned.title)
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWallMs = System.currentTimeMillis()
        // If Onyx Music itself is currently playing/buffering this exact song (or just paused
        // within a short grace window, e.g. mirrored Spotify session, Cast receiver, or BT echo),
        // skip external scrobbling so Onyx never logs the same play twice!
        val ownState = runCatching { musicPlayer.get().state.value }.getOrNull()
        val ownTrack = ownState?.current
        if (ownState != null && ownTrack != null) {
            val ownCanonical = canonicalScrobbleKey(ownTrack.artist, ownTrack.title)
            if (ownCanonical.isNotBlank() && (ownState.isPlaying || ownState.isBuffering)) {
                lastOwnCanonicalKey = ownCanonical
                lastOwnActiveElapsedMs = nowElapsed
            }
            val matchesActiveOwn = ownCanonical.isNotBlank() && ownCanonical == canonicalKey &&
                (ownState.isPlaying || ownState.isBuffering ||
                    (lastOwnCanonicalKey == canonicalKey && nowElapsed - lastOwnActiveElapsedMs <= OWN_ECHO_GRACE_MS))
            if (matchesActiveOwn) {
                val removed = synchronized(trackerLock) { activeTracked.remove(pkg) }
                if (removed != null) {
                    syncEngine.clearNowPlaying(pkg)
                }
                return
            }
        }
        // Preserve PLAYBACK_POSITION_UNKNOWN (-1L) so we NEVER confuse an unknown position
        // with 0:00 and trigger a false mid-song restart/double-scrobble!
        val rawPos = playbackState?.position ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN
        val safePosForHandoff = rawPos.coerceAtLeast(0L)
        val posCapturedElapsed = playbackState?.lastPositionUpdateTime?.takeIf { it > 0L } ?: nowElapsed
        val playbackSpeed = playbackState?.playbackSpeed?.takeIf { it > 0f } ?: 1f

        // Forward live state + controller.queue (when exposed by YT Music, Apple Music, Plexamp,
        // Poweramp, etc.) to the cross-app handoff engine so users can continue in Onyx at any time.
        val appLabel = resolveAppLabel(pkg)
        val rawMediaCategory = MediaCategoryClassifier.classify(
            title = rawTitle,
            artist = rawArtist,
            album = rawAlbum,
            genre = rawGenre,
            sourcePackage = pkg,
            sourceAppName = appLabel,
            durationMs = durationMs,
        )
        if (ScrobbleMediaCategory.isMusic(rawMediaCategory)) {
            val controllerQueueTracks = extractControllerQueueTracks(controller)
            handoffManager.onExternalControllerUpdate(
                packageName = pkg,
                appName = appLabel,
                title = rawTitle,
                artist = rawArtist,
                album = rawAlbum,
                artworkUrl = artworkUrl,
                durationMs = durationMs,
                positionMs = safePosForHandoff,
                positionCapturedAtElapsedMs = posCapturedElapsed,
                playbackSpeed = playbackSpeed,
                isPlaying = isPlaying,
                queueTitle = runCatching { controller.queueTitle?.toString() }.getOrNull(),
                controllerQueue = controllerQueueTracks,
                activeQueueItemId = playbackState?.activeQueueItemId ?: MediaSession.QueueItem.UNKNOWN_ID.toLong(),
            )
        }

        // Perform all session state inspection & updates atomically under trackerLock so
        // MediaController.Callback and the 1.5s ticker can never double-submit the same play.
        var sessionToSubmit: TrackedExternalSession? = null
        var sessionToAnnounce: TrackedExternalSession? = null
        var clearNowPlayingPkg = false

        synchronized(trackerLock) {
            val existing = activeTracked[pkg]
            val sameTrack = existing != null &&
                (existing.canonicalKey == canonicalKey || (canonicalKey.isBlank() && existing.trackKey == trackKey))
            if (existing == null || !sameTrack) {
                // Submit previous track if it already crossed threshold before skipping
                if (existing != null && !existing.scrobbled &&
                    ScrobbleRulesEngine.isEligibleForScrobble(
                        existing.durationMs,
                        existing.accumulatedPlayMs,
                        settings.scrobblePercent,
                    )
                ) {
                    existing.scrobbled = true
                    existing.scrobbledAtElapsedMs = nowElapsed
                    sessionToSubmit = existing.copy()
                } else if (existing != null && existing.scrobbled) {
                    recentlyScrobbledByPkg[pkg] = RecentlyScrobbledTombstone(
                        canonicalKey = existing.canonicalKey,
                        startedAtEpochSec = existing.startedAtEpochSec,
                        scrobbledAtElapsedMs = existing.scrobbledAtElapsedMs.takeIf { it > 0L } ?: nowElapsed,
                        durationMs = existing.durationMs,
                        lastKnownPosMs = existing.lastReportedPosMs,
                    )
                }

                // If the external player bounced/recreated its MediaSession mid-song (e.g. Cast/BT
                // handoff or Spotify reconnect), restore scrobbled=true so we don't double-scrobble.
                val tombstone = recentlyScrobbledByPkg[pkg]?.takeIf { tb ->
                    tb.canonicalKey == canonicalKey &&
                        (nowElapsed - tb.scrobbledAtElapsedMs) <= maxOf(tb.durationMs + 120_000L, 10 * 60_000L)
                }
                val isBounceOfAlreadyScrobbled = tombstone != null && (
                    rawPos > 8_000L ||
                        (nowElapsed - tombstone.scrobbledAtElapsedMs) < maxOf(tombstone.durationMs / 2L, 45_000L)
                    )

                val estimatedStartSec = if (isBounceOfAlreadyScrobbled) {
                    tombstone!!.startedAtEpochSec
                } else if (rawPos in 5_000L..(durationMs.takeIf { it > 0L } ?: 600_000L)) {
                    (nowWallMs - rawPos) / 1000L
                } else {
                    nowWallMs / 1000L
                }

                val created = TrackedExternalSession(
                    packageName = pkg,
                    appName = appLabel,
                    trackKey = trackKey,
                    canonicalKey = canonicalKey,
                    title = cleaned.title,
                    artist = cleaned.artist,
                    album = cleaned.album,
                    genre = rawGenre.trim(),
                    mediaCategory = rawMediaCategory,
                    artworkUrl = artworkUrl,
                    durationMs = durationMs,
                    startedAtEpochSec = estimatedStartSec,
                    accumulatedPlayMs = 0L,
                    lastTickElapsedMs = nowElapsed,
                    lastReportedPosMs = rawPos.coerceAtLeast(0L),
                    scrobbled = isBounceOfAlreadyScrobbled,
                    scrobbledAtElapsedMs = if (isBounceOfAlreadyScrobbled) tombstone!!.scrobbledAtElapsedMs else 0L,
                )
                activeTracked[pkg] = created

                if (isPlaying && settings.submitNowPlaying) {
                    created.nowPlayingSent = true
                    sessionToAnnounce = created.copy()
                } else if (!isPlaying) {
                    clearNowPlayingPkg = true
                }
                return@synchronized
            }

            // Enrich mutable fields when late metadata arrives (e.g. duration/album/artwork).
            if (durationMs > 0L && existing.durationMs <= 0L) existing.durationMs = durationMs
            if (cleaned.album.isNotBlank() && existing.album.isBlank()) existing.album = cleaned.album
            if (rawGenre.isNotBlank() && existing.genre.isBlank()) existing.genre = rawGenre.trim()
            if (!artworkUrl.isNullOrBlank() && existing.artworkUrl.isNullOrBlank()) existing.artworkUrl = artworkUrl

            if (!isPlaying) {
                if (existing.nowPlayingSent) {
                    existing.nowPlayingSent = false
                    clearNowPlayingPkg = true
                }
                existing.lastTickElapsedMs = nowElapsed
                existing.nearStartTicks = 0
                if (rawPos >= 0L) existing.lastReportedPosMs = rawPos
                return@synchronized
            }

            if (!existing.nowPlayingSent && settings.submitNowPlaying) {
                existing.nowPlayingSent = true
                sessionToAnnounce = existing.copy()
            }

            // Detect genuine track restart / repeat of the same song (ignores PLAYBACK_POSITION_UNKNOWN
            // and requires 2 consecutive playing ticks near 0:00..0:05 after advancing past 45% of the track).
            val restartDecision = evaluateExternalRestart(
                rawPositionMs = rawPos,
                lastKnownPosMs = existing.lastReportedPosMs,
                durationMs = existing.durationMs,
                startedAtEpochSec = existing.startedAtEpochSec,
                nowEpochSec = nowWallMs / 1000L,
                alreadyScrobbled = existing.scrobbled,
                previousNearStartTicks = existing.nearStartTicks,
            )
            existing.nearStartTicks = restartDecision.nextNearStartTicks
            if (restartDecision.shouldResetForReplay) {
                existing.accumulatedPlayMs = 0L
                existing.startedAtEpochSec = nowWallMs / 1000L
                existing.scrobbled = false
                existing.scrobbledAtElapsedMs = 0L
                existing.nowPlayingSent = false
                existing.lastReportedPosMs = rawPos.coerceAtLeast(0L)
                if (settings.submitNowPlaying) {
                    existing.nowPlayingSent = true
                    sessionToAnnounce = existing.copy()
                }
            } else if (rawPos >= 0L && (rawPos > 5_000L || existing.nearStartTicks == 0)) {
                // Keep lastReportedPosMs intact across the 1st confirmation tick of a genuine restart
                // so tick #2 still sees the prior far-into-song position.
                existing.lastReportedPosMs = rawPos
            }

            val deltaMs = (nowElapsed - existing.lastTickElapsedMs).coerceIn(0L, MAX_TICK_DELTA_MS)
            existing.accumulatedPlayMs += deltaMs
            existing.lastTickElapsedMs = nowElapsed

            if (!existing.scrobbled &&
                ScrobbleRulesEngine.isEligibleForScrobble(
                    existing.durationMs,
                    existing.accumulatedPlayMs,
                    settings.scrobblePercent,
                )
            ) {
                existing.scrobbled = true
                existing.scrobbledAtElapsedMs = nowElapsed
                recentlyScrobbledByPkg[pkg] = RecentlyScrobbledTombstone(
                    canonicalKey = existing.canonicalKey,
                    startedAtEpochSec = existing.startedAtEpochSec,
                    scrobbledAtElapsedMs = nowElapsed,
                    durationMs = existing.durationMs,
                    lastKnownPosMs = existing.lastReportedPosMs,
                )
                sessionToSubmit = existing.copy()
            }
        }

        if (clearNowPlayingPkg) syncEngine.clearNowPlaying(pkg)
        sessionToAnnounce?.let { announceNowPlayingAsync(it) }
        sessionToSubmit?.let { submitTrackedSession(it) }
    }

    private fun announceNowPlayingAsync(session: TrackedExternalSession) {
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                syncEngine.updateNowPlaying(
                    artist = session.artist,
                    track = session.title,
                    album = session.album.ifBlank { null },
                    durationMs = session.durationMs,
                    sourcePackage = session.packageName,
                    sourceAppName = session.appName,
                    mediaCategory = session.mediaCategory,
                )
            }
        }
    }

    private fun submitTrackedSession(session: TrackedExternalSession) {
        val listenedSnapshot = session.accumulatedPlayMs
        val startedSnapshot = session.startedAtEpochSec
        val durationSnapshot = session.durationMs
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                syncEngine.recordAndSyncScrobble(
                    artist = session.artist,
                    track = session.title,
                    album = session.album.ifBlank { null },
                    genre = session.genre,
                    artworkUrl = session.artworkUrl,
                    durationMs = durationSnapshot,
                    listenedMs = listenedSnapshot,
                    startedAtSec = startedSnapshot,
                    sourcePackage = session.packageName,
                    sourceAppName = session.appName,
                    mediaCategory = session.mediaCategory,
                )
            }.onFailure { err ->
                Log.w(TAG, "External scrobble failed for ${session.packageName}: ${err.message}")
            }
        }
    }

    private fun extractControllerQueueTracks(controller: MediaController): List<ExternalHandoffTrack> {
        val rawQueue = runCatching { controller.queue }.getOrNull().orEmpty()
        if (rawQueue.isEmpty()) return emptyList()
        return rawQueue.take(80).mapNotNull { item ->
            val desc = item.description ?: return@mapNotNull null
            val qTitle = desc.title?.toString()?.trim().orEmpty()
            val qArtist = desc.subtitle?.toString()?.trim().orEmpty()
            if (qTitle.isBlank()) return@mapNotNull null
            val cleaned = ScrobbleRulesEngine.cleanMetadata(
                ScrobbleMetadata(qTitle, qArtist.ifBlank { "" }, desc.description?.toString()?.trim().orEmpty()),
            )
            ExternalHandoffTrack(
                title = cleaned.title.ifBlank { qTitle },
                artist = cleaned.artist.ifBlank { qArtist },
                album = cleaned.album,
                artworkUrl = desc.iconUri?.toString()?.takeIf { it.isNotBlank() },
                queueId = item.queueId,
            )
        }
    }

    private fun resolveAppLabel(pkg: String): String {
        ScrobbleRulesEngine.KNOWN_MUSIC_PLAYERS[pkg]?.let { return it }
        return runCatching {
            val pm = packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, android.content.pm.PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
            pm.getApplicationLabel(info).toString().ifBlank { pkg }
        }.getOrDefault(pkg)
    }

    internal data class ExternalRestartDecision(
        val shouldResetForReplay: Boolean,
        val nextNearStartTicks: Int,
    )

    companion object {
        private const val TAG = "OnyxScrobblerService"
        private const val TICK_INTERVAL_MS = 1_500L
        private const val MAX_TICK_DELTA_MS = 5_000L
        private const val OWN_ECHO_GRACE_MS = 15_000L
        private val SPOTIFY_PACKAGES = setOf("com.spotify.music", "com.spotify.lite")

        /**
         * Pure restart detector for external MediaSessions.
         *
         * Rejects [PlaybackState.PLAYBACK_POSITION_UNKNOWN] (`< 0L`) and single-tick `0L`
         * buffering/reconnect glitches by requiring 2 consecutive playing ticks near `0:00..0:05`
         * after advancing well into the track and spending enough real wall time listening.
         */
        internal fun evaluateExternalRestart(
            rawPositionMs: Long,
            lastKnownPosMs: Long,
            durationMs: Long,
            startedAtEpochSec: Long,
            nowEpochSec: Long,
            alreadyScrobbled: Boolean,
            previousNearStartTicks: Int,
        ): ExternalRestartDecision {
            if (!alreadyScrobbled) return ExternalRestartDecision(false, 0)
            if (rawPositionMs < 0L) return ExternalRestartDecision(false, 0)
            val safeDur = durationMs.takeIf { it > 0L } ?: 180_000L
            val minPriorPosMs = maxOf(25_000L, (safeDur * 0.45).toLong().coerceAtMost(90_000L))
            val minElapsedSec = maxOf(35L, ((safeDur * 0.40).toLong() / 1_000L).coerceAtMost(90L))
            val elapsedSec = (nowEpochSec - startedAtEpochSec).coerceAtLeast(0L)
            if (rawPositionMs in 0L..5_000L && lastKnownPosMs >= minPriorPosMs && elapsedSec >= minElapsedSec) {
                val ticks = previousNearStartTicks + 1
                return if (ticks >= 2) {
                    ExternalRestartDecision(shouldResetForReplay = true, nextNearStartTicks = 0)
                } else {
                    ExternalRestartDecision(shouldResetForReplay = false, nextNearStartTicks = ticks)
                }
            }
            return ExternalRestartDecision(false, 0)
        }

        @Volatile
        var isConnectedFlag: Boolean = false
            private set

        fun isNotificationAccessGranted(context: Context): Boolean =
            runCatching {
                NotificationManagerCompat.getEnabledListenerPackages(context)
                    .contains(context.packageName)
            }.getOrDefault(false)

        fun notificationListenerSettingsIntent(): Intent =
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}
