package com.lastwave.app.data.scrobble

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import com.lastwave.app.data.genre.GenreResolver
import com.lastwave.app.data.local.ScrobblerPreferences
import com.lastwave.app.data.local.ScrobblerSettings
import com.lastwave.app.data.local.SessionPreferences
import com.lastwave.app.data.local.awaitLoadedSession
import com.lastwave.app.data.network.LastFmApiService
import com.lastwave.app.data.network.LastFmRateGuard
import com.lastwave.app.data.network.LastFmSigner
import com.lastwave.app.data.playlist.likedMarkers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

data class ActiveNowPlaying(
    val title: String,
    val artist: String,
    val album: String = "",
    val sourcePackage: String = "",
    val sourceAppName: String = "",
    val startedAtMs: Long = System.currentTimeMillis(),
    val mediaCategory: String = ScrobbleMediaCategory.MUSIC,
)

data class SyncFlushReport(
    val lastFmSynced: Int = 0,
    val listenBrainzSynced: Int = 0,
    val remainingPending: Int = 0,
)

/**
 * Unified persistent scrobble engine:
 * - Persists every scrobble event in Room ([OnyxScrobbleDatabase]) before remote upload.
 * - Applies Pano-style exact/regex edit rules automatically and retroactively.
 * - Suppresses duplicate scrobbles within a bounded window across Onyx + external players.
 * - Flushes pending scrobbles to Last.fm and ListenBrainz on writes and network restore.
 * - Handles two-way Last.fm Love synchronization (`track.love`, `track.unlove`, `user.getLovedTracks`).
 */
@Singleton
class ScrobbleSyncEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val eventDao: ScrobbleEventDao,
    private val editRuleDao: ScrobbleEditRuleDao,
    private val appFilterDao: ScrobbleAppFilterDao,
    private val lastFmApi: LastFmApiService,
    private val listenBrainzApi: ListenBrainzApi,
    private val genreResolver: GenreResolver,
    private val sessionPreferences: SessionPreferences,
    private val scrobblerPreferences: ScrobblerPreferences,
    private val rateGuard: LastFmRateGuard,
    private val externalScope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lastFmMutex = Mutex()
    private val flushMutex = Mutex()
    private val genreBackfillMutex = Mutex()
    private val writeMutex = Mutex()
    private var lastWriteAtElapsed = 0L
    @Volatile private var lastNowPlayingKey: String? = null

    private val _scrobbleEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val scrobbleEvents: SharedFlow<Unit> = _scrobbleEvents.asSharedFlow()

    private val _nowPlaying = MutableStateFlow<ActiveNowPlaying?>(null)
    val nowPlaying: StateFlow<ActiveNowPlaying?> = _nowPlaying.asStateFlow()

    /** Cross-service heart markers for tracks loved on Last.fm (persisted in SharedPreferences). */
    private val _lovedTrackMarkers = MutableStateFlow<Set<String>>(emptySet())
    val lovedTrackMarkers: StateFlow<Set<String>> = _lovedTrackMarkers.asStateFlow()
    private val lovedLock = Any()
    private val lovedTracksCache = LinkedHashSet<Pair<String, String>>()
    private val lovedPrefs by lazy {
        context.getSharedPreferences("onyx_lastfm_loved_markers_v1", Context.MODE_PRIVATE)
    }

    init {
        externalScope.launch(Dispatchers.IO) {
            loadPersistedLovedMarkers()
            // Silently pull Last.fm loved tracks on startup when Last.fm is connected
            // so tracks loved on Last.fm also light up hearted in Onyx.
            runCatching {
                val session = sessionPreferences.awaitLoadedSession()
                if (session.username.isNotBlank() && session.apiKey.isNotBlank()) {
                    pullLovedTracksFromLastFm(limit = 500)
                }
            }
        }
    }

    private fun loadPersistedLovedMarkers() {
        runCatching {
            val saved = lovedPrefs.getStringSet("loved_pairs", emptySet()).orEmpty()
            if (saved.isNotEmpty()) {
                synchronized(lovedLock) {
                    for (entry in saved) {
                        val idx = entry.indexOf('\u001F')
                        if (idx > 0 && idx < entry.lastIndex) {
                            lovedTracksCache.add(entry.substring(0, idx) to entry.substring(idx + 1))
                        }
                    }
                }
                rebuildLovedMarkers()
            }
        }
    }

    private fun rebuildLovedMarkers() {
        val snapshot = synchronized(lovedLock) { lovedTracksCache.toList() }
        val markers = HashSet<String>(snapshot.size * 3)
        for ((artist, title) in snapshot) {
            val gen = com.lastwave.app.data.generate.GeneratedTrack(name = title, artist = artist, url = "")
            markers.addAll(gen.likedMarkers())
        }
        _lovedTrackMarkers.value = markers
    }

    private fun persistLovedCache() {
        runCatching {
            val encoded = synchronized(lovedLock) {
                lovedTracksCache.mapTo(HashSet(lovedTracksCache.size)) { "${it.first}\u001F${it.second}" }
            }
            lovedPrefs.edit().putStringSet("loved_pairs", encoded).apply()
        }
    }

    val pendingSyncCount: Flow<Int> = eventDao.observePendingSyncCount()
    val totalScrobbleCount: Flow<Int> = eventDao.observeCount()

    /**
     * Detects external Android scrobblers (official Last.fm app, Pano Scrobbler,
     * Simple Last.fm Scrobbler, etc.) that are currently enabled as active
     * Notification Listeners on this device. When one is active, it already watches
     * Onyx Music's MediaSession — so Onyx pauses outbound Last.fm pushes by default
     * to prevent double-scrobbling on Last.fm while keeping local stats 100% intact.
     */
    fun detectActiveExternalScrobblers(): List<String> {
        val enabled = runCatching {
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context)
        }.getOrDefault(emptySet())
        val activeNames = mutableListOf<String>()
        for ((pkg, label) in KNOWN_EXTERNAL_SCROBBLERS) {
            if (pkg in enabled) activeNames += label
        }
        return activeNames
    }

    /** Returns installed external scrobbler apps even if listener access isn't visible. */
    fun detectInstalledExternalScrobblers(): List<String> {
        val pm = context.packageManager
        val installed = mutableListOf<String>()
        for ((pkg, label) in KNOWN_EXTERNAL_SCROBBLERS) {
            val found = runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
            if (found) installed += label
        }
        return installed
    }

    /**
     * True when outbound Last.fm push should be skipped to prevent doubling on Last.fm
     * (local Onyx stats are ALWAYS still saved!):
     *  - Global push switch is off
     *  - An external NotificationListener scrobbler (Last.fm app, Pano, etc.) is active
     *    on this device (it watches both Onyx AND external players!)
     *  - Source is Spotify and `skipSpotifyLastFmPush` is enabled (prevents doubling with
     *    Last.fm's built-in server-side Spotify scrobbling integration)
     */
    fun isDoubleScrobbleGuardActive(settings: ScrobblerSettings, sourcePackage: String): Boolean {
        if (!settings.pushToLastFm) return true
        val pkgLower = sourcePackage.trim().lowercase()
        if (settings.skipSpotifyLastFmPush && pkgLower.startsWith("com.spotify.")) {
            return true
        }
        if (!settings.avoidExternalScrobblerDuplicates) return false
        return detectActiveExternalScrobblers().isNotEmpty()
    }

    sealed interface RemoteResult {
        data object Success : RemoteResult
        data object NoSessionKey : RemoteResult
        data class Failed(val message: String, val retryable: Boolean = false) : RemoteResult
    }

    init {
        registerNetworkRestoreHook()
    }

    private fun registerNetworkRestoreHook() {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        externalScope.launch(Dispatchers.IO) {
                            runCatching { flushPendingQueue() }
                        }
                    }
                },
            )
        }.onFailure { err ->
            Log.d(TAG, "Network restore callback unavailable: ${err.message}")
        }
    }

    suspend fun updateNowPlaying(
        artist: String,
        track: String,
        album: String? = null,
        durationMs: Long = 0L,
        sourcePackage: String = context.packageName,
        sourceAppName: String = DEFAULT_OWN_APP_NAME,
        mediaCategory: String = ScrobbleMediaCategory.MUSIC,
    ): RemoteResult {
        val rules = runCatching { editRuleDao.getEnabledRules() }.getOrDefault(emptyList())
        val cleaned = ScrobbleRulesEngine.cleanMetadata(ScrobbleMetadata(track, artist, album.orEmpty()))
        val edited = ScrobbleRulesEngine.applyRules(cleaned, rules)
        if (edited.artist.isBlank() || edited.title.isBlank()) return RemoteResult.Success

        _nowPlaying.value = ActiveNowPlaying(
            title = edited.title,
            artist = edited.artist,
            album = edited.album,
            sourcePackage = sourcePackage,
            sourceAppName = sourceAppName,
            startedAtMs = System.currentTimeMillis(),
            mediaCategory = mediaCategory,
        )

        // Non-music (videos, podcasts, streams) stays tracked locally without polluting external Last.fm/LB music status.
        if (!ScrobbleMediaCategory.isMusic(mediaCategory)) {
            return RemoteResult.Success
        }

        val key = "${normalizeScrobbleTrackKey(edited.artist, edited.title)}|$sourcePackage"
        if (key == lastNowPlayingKey) {
            return RemoteResult.Success
        }

        val settings = currentScrobblerSettings()
        if (settings.listenBrainzEnabled && settings.listenBrainzToken.isNotBlank()) {
            externalScope.launch(Dispatchers.IO) {
                runCatching {
                    listenBrainzApi.submitNowPlaying(
                        token = settings.listenBrainzToken,
                        artist = edited.artist,
                        track = edited.title,
                        album = edited.album.ifBlank { null },
                        durationMs = durationMs.takeIf { it > 0L },
                    )
                }
            }
        }

        if (isDoubleScrobbleGuardActive(settings, sourcePackage)) {
            lastNowPlayingKey = key
            return RemoteResult.Success
        }

        val lastFmResult = lastFmSignedCall(
            method = "track.updateNowPlaying",
            extra = buildMap {
                put("artist", edited.artist)
                put("track", edited.title)
                if (edited.album.isNotBlank()) put("album", edited.album)
                if (durationMs > 0L) put("duration", (durationMs / 1000L).toString())
            },
        )
        if (lastFmResult is RemoteResult.Success) {
            lastNowPlayingKey = key
        }
        return lastFmResult
    }

    fun clearNowPlaying(sourcePackage: String? = null) {
        val current = _nowPlaying.value
        if (sourcePackage == null || current?.sourcePackage == sourcePackage) {
            _nowPlaying.value = null
            lastNowPlayingKey = null
        }
    }

    /**
     * Records a scrobble persistently in Room (after applying Pano edit rules and
     * duplicate suppression), then immediately attempts remote sync to Last.fm and
     * ListenBrainz plus flushing any previously pending items.
     */
    suspend fun recordAndSyncScrobble(
        artist: String,
        track: String,
        album: String? = null,
        genre: String = "",
        artworkUrl: String? = null,
        durationMs: Long = 0L,
        listenedMs: Long = 0L,
        startedAtSec: Long = System.currentTimeMillis() / 1000L,
        sourcePackage: String = context.packageName,
        sourceAppName: String = DEFAULT_OWN_APP_NAME,
        mediaCategory: String = ScrobbleMediaCategory.MUSIC,
    ): RemoteResult = withContext(Dispatchers.IO) {
        val rules = runCatching { editRuleDao.getEnabledRules() }.getOrDefault(emptyList())
        val cleaned = ScrobbleRulesEngine.cleanMetadata(ScrobbleMetadata(track, artist, album.orEmpty()))
        val edited = ScrobbleRulesEngine.applyRules(cleaned, rules)
        if (edited.artist.isBlank() || edited.title.isBlank()) {
            return@withContext RemoteResult.Success
        }

        val resolvedCategory = if (mediaCategory.isBlank()) {
            MediaCategoryClassifier.classify(
                title = edited.title,
                artist = edited.artist,
                album = edited.album,
                genre = genre,
                sourcePackage = sourcePackage,
                sourceAppName = sourceAppName,
                durationMs = durationMs,
            )
        } else {
            mediaCategory
        }
        val isMusic = ScrobbleMediaCategory.isMusic(resolvedCategory)

        val settings = currentScrobblerSettings()
        if (edited.artist.trim().lowercase() in settings.blockedArtists) {
            return@withContext RemoteResult.Success
        }

        val nowMs = System.currentTimeMillis()
        val startedAtMs = if (startedAtSec > 0L) startedAtSec * 1000L else nowMs
        // Align scrobbledAtMs with startedAtMs (Last.fm / ListenBrainz standard) so
        // syncing history back from Last.fm NEVER creates a +2min timestamp mismatch duplicate!
        val canonicalTsMs = startedAtMs
        val trackKey = normalizeScrobbleTrackKey(edited.artist, edited.title)
        val canonicalKey = canonicalScrobbleKey(edited.artist, edited.title)
        val canonicalKeys = canonicalScrobbleKeys(edited.artist, edited.title)

        val effectiveDuration = if (durationMs > 0L) durationMs else 210_000L
        val effectiveListened = if (listenedMs > 0L) listenedMs else effectiveDuration

        val candidatePreview = ScrobbleEventEntity(
            trackKey = trackKey,
            title = edited.title,
            artist = edited.artist,
            album = edited.album,
            genre = genre.trim(),
            artworkUrl = artworkUrl,
            durationMs = effectiveDuration,
            listenedMs = effectiveListened,
            startedAtMs = startedAtMs,
            scrobbledAtMs = canonicalTsMs,
            sourcePackage = sourcePackage,
            sourceAppName = sourceAppName.ifBlank { DEFAULT_OWN_APP_NAME },
            mediaCategory = resolvedCategory,
        )

        val session = sessionPreferences.awaitLoadedSession()
        val guardBlocksLastFm = isDoubleScrobbleGuardActive(settings, sourcePackage)
        val wantsLastFm = isMusic &&
            !guardBlocksLastFm &&
            session.apiKey.isNotBlank() &&
            session.apiSecret.isNotBlank() &&
            session.sessionKey.isNotBlank()
        val wantsListenBrainz = isMusic && settings.listenBrainzEnabled && settings.listenBrainzToken.isNotBlank()

        val activeOutputLabel = runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            val outs = am?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            val bt = outs.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER
            }
            val usb = outs.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
            }
            val wired = outs.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
            }
            when {
                usb != null -> usb.productName?.toString()?.takeIf { it.isNotBlank() } ?: "USB DAC"
                bt != null -> bt.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth"
                wired != null -> "Wired Headphones"
                else -> "Phone Speaker"
            }
        }.getOrDefault("")

        // Serialize nearby dedup check + insert/update under writeMutex so concurrent live
        // scrobblers, background syncs, and imports can NEVER race and insert two rows for one play!
        val insertedId: Long? = writeMutex.withLock {
            val nearbyWindowMs = maxOf(CROSS_SOURCE_DEDUP_WINDOW_MS, effectiveDuration + 180_000L)
                .coerceAtMost(MAX_CROSS_SOURCE_DEDUP_WINDOW_MS)
            val nearby = eventDao.getWindow(
                minTimeMs = canonicalTsMs - nearbyWindowMs,
                maxTimeMs = canonicalTsMs + nearbyWindowMs,
            )
            val existing = nearby
                .asSequence()
                .filter { prev ->
                    prev.trackKey == trackKey ||
                        canonicalScrobbleKey(prev.artist, prev.title) == canonicalKey ||
                        (canonicalKeys.isNotEmpty() &&
                            canonicalScrobbleKeys(prev.artist, prev.title).any { it in canonicalKeys })
                }
                .mapNotNull { prev ->
                    val delta = ScrobbleDeduplicator.matchDeltaMsOrNull(
                        a = prev,
                        b = candidatePreview,
                        ownPackage = context.packageName,
                        allowSameOriginGlitch = true,
                    )
                    if (delta != null) prev to delta else null
                }
                .minByOrNull { it.second }
                ?.first
            if (existing != null) {
                // Merge better duration/listened time/metadata if the new report is richer.
                val candRicher = ScrobbleDeduplicator.sourceRichnessScore(candidatePreview, context.packageName) >
                    ScrobbleDeduplicator.sourceRichnessScore(existing, context.packageName)
                val merged = ScrobbleDeduplicator.mergeMetadata(
                    primary = if (candRicher) {
                        candidatePreview.copy(
                            id = existing.id,
                            lastFmSyncStatus = existing.lastFmSyncStatus,
                            listenBrainzSyncStatus = existing.listenBrainzSyncStatus,
                        )
                    } else {
                        existing
                    },
                    secondary = if (candRicher) existing else candidatePreview,
                )
                if (merged != existing) {
                    eventDao.update(merged)
                    _scrobbleEvents.tryEmit(Unit)
                }
                null
            } else {
                if (settings.historyExplicitlyReset) {
                    runCatching { scrobblerPreferences.setHistoryExplicitlyReset(false) }
                }
                eventDao.insert(
                    ScrobbleEventEntity(
                        trackKey = trackKey,
                        title = edited.title,
                        artist = edited.artist,
                        album = edited.album,
                        genre = genre.trim(),
                        artworkUrl = artworkUrl,
                        durationMs = effectiveDuration,
                        listenedMs = effectiveListened,
                        startedAtMs = startedAtMs,
                        scrobbledAtMs = canonicalTsMs,
                        sourcePackage = sourcePackage,
                        sourceAppName = sourceAppName.ifBlank { DEFAULT_OWN_APP_NAME },
                        isLoved = false,
                        lastFmSyncStatus = if (wantsLastFm) ScrobbleSyncStatus.PENDING else ScrobbleSyncStatus.SKIPPED,
                        listenBrainzSyncStatus = if (wantsListenBrainz) ScrobbleSyncStatus.PENDING else ScrobbleSyncStatus.SKIPPED,
                        retryCount = 0,
                        mediaCategory = resolvedCategory,
                        outputDevice = activeOutputLabel,
                        wasSkipped = false,
                        completed = effectiveListened >= (effectiveDuration * 0.85).toLong(),
                    ),
                ).also {
                    _scrobbleEvents.tryEmit(Unit)
                }
            }
        }

        if (insertedId == null) {
            return@withContext RemoteResult.Success
        }

        // Enrich missing genre asynchronously for music scrobbles so Genre Stats stay accurate.
        if (isMusic && genre.isBlank()) {
            externalScope.launch(Dispatchers.IO) {
                val resolvedGenre = runCatching { genreResolver.resolve(edited.title, edited.artist) }
                    .getOrDefault("")
                    .trim()
                if (resolvedGenre.isNotBlank()) {
                    runCatching {
                        eventDao.updateGenreById(insertedId, resolvedGenre)
                        eventDao.updateMissingGenreByArtist(edited.artist.trim().lowercase(), resolvedGenre)
                        _scrobbleEvents.tryEmit(Unit)
                    }
                }
            }
        }

        if (!isMusic) {
            return@withContext RemoteResult.Success
        }

        // Attempt ListenBrainz submission asynchronously if configured
        if (wantsListenBrainz) {
            externalScope.launch(Dispatchers.IO) {
                submitListenBrainzForEvent(
                    id = insertedId,
                    token = settings.listenBrainzToken,
                    artist = edited.artist,
                    title = edited.title,
                    album = edited.album,
                    startedAtSec = startedAtMs / 1000L,
                    durationMs = effectiveDuration,
                    currentRetry = 0,
                )
            }
        }

        if (!wantsLastFm) {
            return@withContext RemoteResult.NoSessionKey
        }

        // Flush older queued scrobbles first when not under active cooldown
        if (rateGuard.cooldownRemainingMs <= 0L) {
            runCatching { flushPendingQueue(excludeId = insertedId) }
        }

        val lastFmRes = lastFmSignedCall(
            method = "track.scrobble",
            extra = buildMap {
                put("artist", edited.artist)
                put("track", edited.title)
                put("timestamp", (startedAtMs / 1000L).toString())
                if (edited.album.isNotBlank()) put("album", edited.album)
            },
        )
        when (lastFmRes) {
            RemoteResult.Success -> {
                eventDao.updateLastFmStatus(insertedId, ScrobbleSyncStatus.SYNCED, 0)
                _scrobbleEvents.tryEmit(Unit)
            }
            RemoteResult.NoSessionKey -> {
                eventDao.updateLastFmStatus(insertedId, ScrobbleSyncStatus.SKIPPED, 0)
            }
            is RemoteResult.Failed -> {
                val status = if (lastFmRes.retryable) ScrobbleSyncStatus.PENDING else ScrobbleSyncStatus.FAILED
                eventDao.updateLastFmStatus(insertedId, status, 1)
            }
        }
        lastFmRes
    }

    /**
     * Flushes all persisted `PENDING` scrobbles to Last.fm and ListenBrainz.
     * Safe to invoke concurrently; guarded by [flushMutex].
     */
    suspend fun flushPendingQueue(excludeId: Long = -1L): SyncFlushReport = withContext(Dispatchers.IO) {
        flushMutex.withLock {
            var lastFmSynced = 0
            var listenBrainzSynced = 0

            val session = sessionPreferences.awaitLoadedSession()
            val hasLastFmSession = session.apiKey.isNotBlank() &&
                session.apiSecret.isNotBlank() &&
                session.sessionKey.isNotBlank()

            if (hasLastFmSession && rateGuard.cooldownRemainingMs <= 0L) {
                val pendingLastFm = eventDao.getPendingLastFm(MAX_RETRIES, FLUSH_BATCH_SIZE)
                    .filter { it.id != excludeId }
                for (event in pendingLastFm) {
                    val tsSec = ((event.startedAtMs.takeIf { it > 0L } ?: event.scrobbledAtMs) / 1000L)
                        .coerceAtLeast(1L)
                    val res = lastFmSignedCall(
                        method = "track.scrobble",
                        extra = buildMap {
                            put("artist", event.artist)
                            put("track", event.title)
                            put("timestamp", tsSec.toString())
                            if (event.album.isNotBlank()) put("album", event.album)
                        },
                    )
                    when (res) {
                        RemoteResult.Success -> {
                            eventDao.updateLastFmStatus(event.id, ScrobbleSyncStatus.SYNCED, event.retryCount)
                            lastFmSynced++
                            _scrobbleEvents.tryEmit(Unit)
                        }
                        RemoteResult.NoSessionKey -> break
                        is RemoteResult.Failed -> {
                            val nextRetry = event.retryCount + 1
                            val nextStatus = if (res.retryable && nextRetry < MAX_RETRIES) {
                                ScrobbleSyncStatus.PENDING
                            } else {
                                ScrobbleSyncStatus.FAILED
                            }
                            eventDao.updateLastFmStatus(event.id, nextStatus, nextRetry)
                            if (res.retryable) break
                        }
                    }
                }
            }

            val settings = currentScrobblerSettings()
            if (settings.listenBrainzEnabled && settings.listenBrainzToken.isNotBlank()) {
                val pendingLb = eventDao.getPendingListenBrainz(MAX_RETRIES, FLUSH_BATCH_SIZE)
                    .filter { it.id != excludeId }
                if (pendingLb.isNotEmpty()) {
                    val batchRes = listenBrainzApi.submitImportBatch(settings.listenBrainzToken, pendingLb)
                    when (batchRes) {
                        ListenBrainzApi.SubmitResult.Success -> {
                            pendingLb.forEach { ev ->
                                eventDao.updateListenBrainzStatus(ev.id, ScrobbleSyncStatus.SYNCED, ev.retryCount)
                                listenBrainzSynced++
                            }
                        }
                        ListenBrainzApi.SubmitResult.Disabled -> Unit
                        is ListenBrainzApi.SubmitResult.Failed -> {
                            pendingLb.forEach { ev ->
                                val nextRetry = ev.retryCount + 1
                                val nextStatus = if (batchRes.retryable && nextRetry < MAX_RETRIES) {
                                    ScrobbleSyncStatus.PENDING
                                } else {
                                    ScrobbleSyncStatus.FAILED
                                }
                                eventDao.updateListenBrainzStatus(ev.id, nextStatus, nextRetry)
                            }
                        }
                    }
                }
            }

            val remaining = eventDao.getPendingLastFm(MAX_RETRIES, 500).size +
                eventDao.getPendingListenBrainz(MAX_RETRIES, 500).size
            SyncFlushReport(
                lastFmSynced = lastFmSynced,
                listenBrainzSynced = listenBrainzSynced,
                remainingPending = remaining,
            )
        }
    }

    private suspend fun submitListenBrainzForEvent(
        id: Long,
        token: String,
        artist: String,
        title: String,
        album: String,
        startedAtSec: Long,
        durationMs: Long,
        currentRetry: Int,
    ) {
        val result = listenBrainzApi.submitSingle(
            token = token,
            artist = artist,
            track = title,
            album = album.ifBlank { null },
            listenedAtSec = startedAtSec.coerceAtLeast(1L),
            durationMs = durationMs.takeIf { it > 0L },
        )
        when (result) {
            ListenBrainzApi.SubmitResult.Success ->
                eventDao.updateListenBrainzStatus(id, ScrobbleSyncStatus.SYNCED, currentRetry)
            ListenBrainzApi.SubmitResult.Disabled ->
                eventDao.updateListenBrainzStatus(id, ScrobbleSyncStatus.SKIPPED, currentRetry)
            is ListenBrainzApi.SubmitResult.Failed -> {
                val nextRetry = currentRetry + 1
                val nextStatus = if (result.retryable && nextRetry < MAX_RETRIES) {
                    ScrobbleSyncStatus.PENDING
                } else {
                    ScrobbleSyncStatus.FAILED
                }
                eventDao.updateListenBrainzStatus(id, nextStatus, nextRetry)
            }
        }
    }

    /**
     * Two-way Last.fm Love/Unlove: updates local Room history immediately and
     * pushes `track.love` / `track.unlove` when two-way love sync is enabled.
     */
    suspend fun setTrackLoved(
        artist: String,
        title: String,
        loved: Boolean,
        eventId: Long? = null,
    ): RemoteResult = withContext(Dispatchers.IO) {
        val key = normalizeScrobbleTrackKey(artist, title)
        if (eventId != null) {
            eventDao.updateLovedById(eventId, loved)
        }
        eventDao.updateLovedByTrackKey(key, loved)
        synchronized(lovedLock) {
            if (loved) {
                lovedTracksCache.add(artist.trim() to title.trim())
            } else {
                val targetKey = key
                lovedTracksCache.removeAll { (a, t) -> normalizeScrobbleTrackKey(a, t) == targetKey }
            }
        }
        rebuildLovedMarkers()
        persistLovedCache()
        _scrobbleEvents.tryEmit(Unit)

        val settings = currentScrobblerSettings()
        if (!settings.twoWayLoveSync) return@withContext RemoteResult.Success

        lastFmSignedCall(
            method = if (loved) "track.love" else "track.unlove",
            extra = mapOf(
                "artist" to artist.trim(),
                "track" to title.trim(),
            ),
        )
    }

    /**
     * Pulls the user's loved tracks from Last.fm (`user.getLovedTracks`) across multiple
     * pages, updates [lovedTrackMarkers] for Onyx's heart UI, and reconciles `isLoved`
     * on matching events in [OnyxScrobbleDatabase].
     */
    suspend fun pullLovedTracksFromLastFm(limit: Int = 500): Result<Int> = withContext(Dispatchers.IO) {
        val session = sessionPreferences.awaitLoadedSession()
        if (session.username.isBlank() || session.apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Last.fm account not connected"))
        }
        try {
            val perPage = limit.coerceIn(1, 500)
            var page = 1
            var totalPages = 1
            var syncedCount = 0
            val fetchedPairs = LinkedHashSet<Pair<String, String>>()
            while (page <= totalPages && page <= 5) {
                val response = lastFmApi.get(
                    mapOf(
                        "method" to "user.getLovedTracks",
                        "user" to session.username,
                        "api_key" to session.apiKey,
                        "limit" to perPage.toString(),
                        "page" to page.toString(),
                        "format" to "json",
                    ),
                )
                if (!response.isSuccessful) {
                    if (page == 1) {
                        return@withContext Result.failure(IOException("Last.fm HTTP ${response.code()}"))
                    }
                    break
                }
                val text = response.body()?.string().orEmpty()
                val root = json.parseToJsonElement(text).jsonObject
                val lovedTracksObj = root["lovedtracks"] as? JsonObject
                totalPages = ((lovedTracksObj?.get("@attr") as? JsonObject)?.get("totalPages") as? JsonPrimitive)
                    ?.contentOrNull?.toIntOrNull()?.coerceIn(1, 5) ?: 1
                val tracksArray = lovedTracksObj?.get("track") as? JsonArray ?: JsonArray(emptyList())
                if (tracksArray.isEmpty()) break
                for (item in tracksArray) {
                    val obj = item as? JsonObject ?: continue
                    val title = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val artistObj = obj["artist"] as? JsonObject
                    val artist = (artistObj?.get("name") as? JsonPrimitive)?.contentOrNull?.trim()
                        ?: (obj["artist"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (title.isNotBlank() && artist.isNotBlank()) {
                        fetchedPairs.add(artist to title)
                        eventDao.updateLovedByTrackKey(normalizeScrobbleTrackKey(artist, title), true)
                        syncedCount++
                    }
                }
                page++
            }
            if (fetchedPairs.isNotEmpty()) {
                synchronized(lovedLock) {
                    lovedTracksCache.clear()
                    lovedTracksCache.addAll(fetchedPairs)
                }
                rebuildLovedMarkers()
                persistLovedCache()
            }
            scrobblerPreferences.setLastLovedSyncAt(System.currentTimeMillis())
            _scrobbleEvents.tryEmit(Unit)
            Result.success(syncedCount)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Edits a scrobble event in place and optionally saves a Pano-style edit rule
     * (with optional retroactive application across all matching history rows).
     */
    suspend fun editScrobbleEvent(
        event: ScrobbleEventEntity,
        newTitle: String,
        newArtist: String,
        newAlbum: String,
        saveAsAutoRule: Boolean = false,
        applyRetroactively: Boolean = false,
    ): Int = withContext(Dispatchers.IO) {
        val cleanTitle = newTitle.trim().ifBlank { event.title }
        val cleanArtist = newArtist.trim().ifBlank { event.artist }
        val cleanAlbum = newAlbum.trim()
        eventDao.updateMetadata(
            id = event.id,
            trackKey = normalizeScrobbleTrackKey(cleanArtist, cleanTitle),
            title = cleanTitle,
            artist = cleanArtist,
            album = cleanAlbum,
        )
        var affected = 1
        if (saveAsAutoRule) {
            val rule = ScrobbleEditRuleEntity(
                matchArtist = event.artist,
                matchTitle = if (event.title != cleanTitle) event.title else "",
                matchAlbum = if (event.album != cleanAlbum && event.album.isNotBlank()) event.album else "",
                replaceArtist = if (event.artist != cleanArtist) cleanArtist else "",
                replaceTitle = if (event.title != cleanTitle) cleanTitle else "",
                replaceAlbum = if (event.album != cleanAlbum) cleanAlbum else "",
                isRegex = false,
                enabled = true,
            )
            editRuleDao.upsert(rule)
            if (applyRetroactively) {
                affected += applyRuleRetroactively(rule)
            }
        }
        _scrobbleEvents.tryEmit(Unit)
        affected
    }

    suspend fun saveEditRule(rule: ScrobbleEditRuleEntity, applyRetroactively: Boolean = false): Int =
        withContext(Dispatchers.IO) {
            editRuleDao.upsert(rule)
            val updated = if (applyRetroactively) applyRuleRetroactively(rule) else 0
            _scrobbleEvents.tryEmit(Unit)
            updated
        }

    suspend fun deleteEditRule(ruleId: Long) = withContext(Dispatchers.IO) {
        editRuleDao.deleteById(ruleId)
    }

    suspend fun applyRuleRetroactively(rule: ScrobbleEditRuleEntity): Int = withContext(Dispatchers.IO) {
        val all = eventDao.getAll()
        var updatedCount = 0
        for (ev in all) {
            val before = ScrobbleMetadata(ev.title, ev.artist, ev.album)
            val after = ScrobbleRulesEngine.applyRules(before, listOf(rule))
            if (after != before) {
                eventDao.updateMetadata(
                    id = ev.id,
                    trackKey = normalizeScrobbleTrackKey(after.artist, after.title),
                    title = after.title,
                    artist = after.artist,
                    album = after.album,
                )
                updatedCount++
            }
        }
        if (updatedCount > 0) _scrobbleEvents.tryEmit(Unit)
        updatedCount
    }

    suspend fun deleteScrobble(id: Long) = withContext(Dispatchers.IO) {
        eventDao.deleteById(id)
        _scrobbleEvents.tryEmit(Unit)
    }

    suspend fun updateScrobbleCategory(id: Long, category: String) = withContext(Dispatchers.IO) {
        eventDao.updateMediaCategory(id, category)
        _scrobbleEvents.tryEmit(Unit)
    }

    suspend fun updateFullScrobbleMetadata(
        id: Long,
        title: String,
        artist: String,
        album: String,
        genre: String,
    ) = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isBlank() || cleanArtist.isBlank()) return@withContext
        eventDao.updateFullMetadata(
            id = id,
            trackKey = normalizeScrobbleTrackKey(cleanArtist, cleanTitle),
            title = cleanTitle,
            artist = cleanArtist,
            album = album.trim(),
            genre = genre.trim(),
        )
        _scrobbleEvents.tryEmit(Unit)
    }

    /**
     * Updates the final listened duration and completion/skip flags once a
     * scrobbled track finishes or transitions, fixing the 50%-threshold undercount.
     */
    suspend fun finalizeScrobblePlayback(
        artist: String,
        track: String,
        startedAtSec: Long,
        finalListenedMs: Long,
        durationMs: Long,
        completedNaturally: Boolean,
    ) = withContext(Dispatchers.IO) {
        if (finalListenedMs <= 0L) return@withContext
        val rules = runCatching { editRuleDao.getEnabledRules() }.getOrDefault(emptyList())
        val cleaned = ScrobbleRulesEngine.cleanMetadata(ScrobbleMetadata(track, artist, ""))
        val edited = ScrobbleRulesEngine.applyRules(cleaned, rules)
        val canonicalKey = canonicalScrobbleKey(edited.artist, edited.title)
        val tsMs = startedAtSec * 1000L
        val match = eventDao.getWindow(tsMs - 90_000L, tsMs + 300_000L)
            .firstOrNull {
                it.sourcePackage == context.packageName &&
                    canonicalScrobbleKey(it.artist, it.title) == canonicalKey
            } ?: return@withContext
        val effDur = durationMs.takeIf { it > 0L } ?: match.durationMs
        val clampedListened = if (effDur > 0L) finalListenedMs.coerceAtMost(effDur + 5_000L) else finalListenedMs
        val isCompleted = completedNaturally || (effDur > 0L && clampedListened >= (effDur * 0.85).toLong())
        val wasSkipped = !isCompleted
        eventDao.updateFinalListened(
            id = match.id,
            listenedMs = maxOf(match.listenedMs, clampedListened),
            completed = isCompleted,
            wasSkipped = wasSkipped,
        )
        _scrobbleEvents.tryEmit(Unit)
    }

    /**
     * Non-destructive duplicate scan returning exact counts, source-pair breakdown,
     * and sample pairs so the user can review before removing anything.
     * Guarantees legitimate consecutive/back-to-back replays are NEVER deleted.
     */
    suspend fun previewDeduplication(
        scope: DedupScope = DedupScope.ALL_SAFE_OVERLAPS,
        customCutoffMs: Long? = null,
    ): DedupPlan = withContext(Dispatchers.IO) {
        val all = eventDao.getAll()
        ScrobbleDeduplicator.planDeduplication(
            allEvents = all,
            ownPackage = context.packageName,
            scope = scope,
            customCutoffMs = customCutoffMs,
        )
    }

    /**
     * Applies a safe, 1-to-1 origin-aware deduplication pass over the scrobble database,
     * merging richer metadata into surviving rows and preserving all genuine back-to-back replays.
     * @return number of duplicate rows removed.
     */
    suspend fun deduplicateDatabase(
        scope: DedupScope = DedupScope.ALL_SAFE_OVERLAPS,
        customCutoffMs: Long? = null,
    ): Int = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val plan = previewDeduplication(scope = scope, customCutoffMs = customCutoffMs)
            if (plan.updatedWinners.isNotEmpty()) {
                plan.updatedWinners.forEach { winner -> eventDao.update(winner) }
            }
            if (plan.idsToDelete.isNotEmpty()) {
                plan.idsToDelete.chunked(400).forEach { chunk -> eventDao.deleteByIds(chunk) }
                _scrobbleEvents.tryEmit(Unit)
            }
            plan.idsToDelete.size
        }
    }

    /**
     * Re-evaluates existing regular-YouTube rows currently marked as MUSIC using the tightened
     * [MediaCategoryClassifier], cleanly moving normal non-music YouTube videos (vlogs, reviews,
     * tutorials, gaming, podcasts, shorts) out of Music stats and into the Videos / Podcasts tabs.
     * Pure music apps (Onyx, Spotify, YouTube Music, Last.fm, etc.) are never demoted.
     */
    suspend fun reclassifyYouTubeVideoCategories(): Int = withContext(Dispatchers.IO) {
        val all = eventDao.getAll()
        val regularYouTubePackages = setOf(
            "com.google.android.youtube",
            "com.google.android.youtube.takeout",
            "app.revanced.android.youtube",
            "app.rvx.android.youtube",
        )
        // Collect verified music artists strictly from pure music sources (never regular YouTube).
        val verifiedMusicArtists = HashSet<String>(512)
        for (ev in all) {
            val pkg = ev.sourcePackage.trim().lowercase()
            val isRegularYt = pkg in regularYouTubePackages ||
                ev.sourceAppName.equals("YouTube", ignoreCase = true)
            if (!isRegularYt && ScrobbleMediaCategory.isMusic(ev.mediaCategory)) {
                val normArtist = ev.artist.trim().lowercase()
                if (normArtist.length >= 2 && normArtist != "youtube" && normArtist != "unknown artist") {
                    verifiedMusicArtists += normArtist
                }
            }
        }

        val looseOldVideoFalsePositiveRegex = Regex(
            """\b(audio|cover|topic|live\s+session|setup|guide|tips|why|how|what|when|best|worst|every|trying|testing|building|fixing|buying|reacting|unboxing|review|shorts?)\b""",
            RegexOption.IGNORE_CASE,
        )

        var reclassified = 0
        for (ev in all) {
            if (!ScrobbleMediaCategory.isMusic(ev.mediaCategory)) continue
            val pkg = ev.sourcePackage.trim().lowercase()
            val isRegularYt = pkg in regularYouTubePackages ||
                ev.sourceAppName.equals("YouTube", ignoreCase = true)
            if (!isRegularYt) continue

            // Takeout rows use a synthetic 210_000ms default duration; pass 0L so the classifier
            // does not promote an unknown-length video purely because of a dash in its title.
            val effectiveDuration = if (pkg.endsWith(".takeout")) 0L else ev.durationMs
            val classified = MediaCategoryClassifier.classify(
                title = ev.title,
                artist = ev.artist,
                album = ev.album,
                genre = ev.genre,
                sourcePackage = "com.google.android.youtube",
                sourceAppName = "YouTube",
                durationMs = effectiveDuration,
            )
            if (!ScrobbleMediaCategory.isMusic(classified)) {
                val normArtist = ev.artist.trim().lowercase()
                val isVerifiedMusicArtist = normArtist in verifiedMusicArtists
                val definiteNonMusic = MediaCategoryClassifier.isDefinitelyNonMusicTitle(ev.title)
                val looksLikeGenericYouTubeVideo = normArtist == "youtube" ||
                    ev.title.length >= 65 ||
                    looseOldVideoFalsePositiveRegex.containsMatchIn(ev.title)
                val shouldMove = definiteNonMusic ||
                    classified == ScrobbleMediaCategory.PODCAST ||
                    (!isVerifiedMusicArtist && looksLikeGenericYouTubeVideo)
                if (shouldMove) {
                    eventDao.updateMediaCategory(ev.id, classified)
                    reclassified++
                }
            }
        }
        if (reclassified > 0) {
            _scrobbleEvents.tryEmit(Unit)
        }
        reclassified
    }

    /**
     * Permanently erases all local scrobble events and marks history as explicitly reset
     * (so Stats displays a clean 0-play slate instead of synthesizing fallback rows from downloads).
     * Does NOT touch accounts, playlists, liked songs, downloads, settings, or auto-edit rules.
     */
    suspend fun clearAllScrobbles() = withContext(Dispatchers.IO) {
        eventDao.clearAll()
        runCatching { scrobblerPreferences.setHistoryExplicitlyReset(true) }
        _scrobbleEvents.tryEmit(Unit)
    }

    /**
     * Resolves missing genre tags for the user's top untagged music artists in Room
     * via [GenreResolver] (Last.fm top tags + iTunes fallback) so Genre Stats show
     * real genre breakdowns even for YouTube Music / Spotify / Last.fm imports.
     */
    suspend fun backfillMissingGenres(maxArtists: Int = 35): Int = withContext(Dispatchers.IO) {
        genreBackfillMutex.withLock {
            val all = eventDao.getAll()
            val musicMissing = all.filter {
                ScrobbleMediaCategory.isMusic(it.mediaCategory) &&
                    it.genre.isBlank() &&
                    it.artist.isNotBlank() &&
                    it.title.isNotBlank()
            }
            if (musicMissing.isEmpty()) return@withLock 0

            val byArtist = musicMissing
                .groupBy { it.artist.trim().lowercase() }
                .entries
                .sortedByDescending { it.value.size }
                .take(maxArtists.coerceAtLeast(1))

            var enrichedArtists = 0
            for ((artistLower, events) in byArtist) {
                val sample = events.first()
                val resolved = runCatching { genreResolver.resolve(sample.title, sample.artist) }
                    .getOrDefault("")
                    .trim()
                if (resolved.isNotBlank()) {
                    eventDao.updateMissingGenreByArtist(artistLower, resolved)
                    enrichedArtists++
                }
                delay(120L)
            }
            if (enrichedArtists > 0) {
                _scrobbleEvents.tryEmit(Unit)
            }
            enrichedArtists
        }
    }

    suspend fun importScrobbles(rawText: String): ScrobbleImportExport.ImportResult =
        withContext(Dispatchers.IO) {
            val parsed = ScrobbleImportExport.importFromText(rawText)
            importScrobbleEvents(parsed.events, parsed.formatDetected, parsed.skippedCount)
        }

    suspend fun importFromStream(
        inputStream: InputStream,
        fileNameHint: String? = null,
        onProgress: ((String) -> Unit)? = null,
    ): ScrobbleImportExport.ImportResult = withContext(Dispatchers.IO) {
        val parsed = ScrobbleImportExport.importFromStream(inputStream, fileNameHint, onProgress)
        importScrobbleEvents(parsed.events, parsed.formatDetected, parsed.skippedCount, onProgress = onProgress)
    }

    suspend fun importFromZipChannel(
        channel: java.nio.channels.SeekableByteChannel,
        onProgress: ((String) -> Unit)? = null,
    ): ScrobbleImportExport.ImportResult = withContext(Dispatchers.IO) {
        val parsed = ScrobbleImportExport.importFromZipChannel(channel, onProgress)
        importScrobbleEvents(parsed.events, parsed.formatDetected, parsed.skippedCount, onProgress = onProgress)
    }

    /**
     * Stateful indexed import session for multi-page cloud syncs (e.g. Last.fm All-Time
     * across 200+ pages) so existing rows are indexed ONCE instead of re-reading the entire
     * Room table on every batch.
     */
    inner class BatchImportSession internal constructor(
        private val rules: List<ScrobbleEditRuleEntity>,
        existing: List<ScrobbleEventEntity>,
    ) {
        private inner class IndexedRow(
            var entity: ScrobbleEventEntity,
            val origins: MutableSet<String>,
        )

        private val byKey = HashMap<String, MutableList<IndexedRow>>(existing.size / 2 + 32)
        private val knownMusicArtists = HashSet<String>(512)

        private fun isRegularYouTubeEvent(ev: ScrobbleEventEntity): Boolean {
            val pkg = ev.sourcePackage.trim().lowercase()
            return pkg == "com.google.android.youtube" ||
                pkg == "com.google.android.youtube.takeout" ||
                pkg == "app.revanced.android.youtube" ||
                pkg == "app.rvx.android.youtube" ||
                ev.sourceAppName.equals("YouTube", ignoreCase = true)
        }

        init {
            for (ex in existing) {
                val keys = canonicalScrobbleKeys(ex.artist, ex.title).ifEmpty {
                    listOfNotNull(canonicalScrobbleKey(ex.artist, ex.title).takeIf { it.isNotBlank() })
                }
                if (keys.isNotEmpty()) {
                    val origin = ScrobbleDeduplicator.originBucketOf(ex, context.packageName)
                    val row = IndexedRow(ex, hashSetOf(origin))
                    for (k in keys) {
                        byKey.getOrPut(k) { mutableListOf() }.add(row)
                    }
                }
                if (ScrobbleMediaCategory.isMusic(ex.mediaCategory) && !isRegularYouTubeEvent(ex)) {
                    val normArtist = ex.artist.trim().lowercase()
                    if (normArtist.length >= 2 && normArtist != "youtube" && normArtist != "unknown artist") {
                        knownMusicArtists += normArtist
                    }
                }
            }
        }

        suspend fun commitBatch(
            events: List<ScrobbleEventEntity>,
            formatLabel: String,
            initialSkipped: Int = 0,
            onProgress: ((String) -> Unit)? = null,
        ): ScrobbleImportExport.ImportResult = withContext(Dispatchers.IO) {
            if (events.isEmpty()) {
                return@withContext ScrobbleImportExport.ImportResult(emptyList(), formatLabel, initialSkipped)
            }
            writeMutex.withLock {
            // Learn known music artists strictly from pure music sources in this batch (e.g.
            // YouTube Music / Spotify / Last.fm), never from regular YouTube channels so
            // non-music YouTubers cannot pollute knownMusicArtists.
            for (rawEvent in events) {
                if (ScrobbleMediaCategory.isMusic(rawEvent.mediaCategory) && !isRegularYouTubeEvent(rawEvent)) {
                    val normArtist = rawEvent.artist.trim().lowercase()
                    if (normArtist.length >= 2 && normArtist != "youtube" && normArtist != "unknown artist") {
                        knownMusicArtists += normArtist
                    }
                }
            }

            val toInsert = mutableListOf<ScrobbleEventEntity>()
            val updatedExisting = LinkedHashMap<Long, ScrobbleEventEntity>()
            var skippedDupes = 0
            val ownPkg = context.packageName

            for (rawEvent in events) {
                val cleaned = ScrobbleRulesEngine.cleanMetadata(
                    ScrobbleMetadata(rawEvent.title, rawEvent.artist, rawEvent.album),
                )
                val edited = ScrobbleRulesEngine.applyRules(cleaned, rules)
                if (edited.artist.isBlank() || edited.title.isBlank()) {
                    skippedDupes++
                    continue
                }
                val key = normalizeScrobbleTrackKey(edited.artist, edited.title)
                val cKey = canonicalScrobbleKey(edited.artist, edited.title)
                val cKeys = canonicalScrobbleKeys(edited.artist, edited.title).ifEmpty {
                    listOfNotNull(cKey.takeIf { it.isNotBlank() })
                }

                // For unfiltered YouTube Takeout: if a video's artist matches a known music artist
                // from the user's Last.fm / Spotify / YT Music history and its title is NOT a vlog/
                // interview/gameplay/short, promote it to MUSIC so true music totals include it!
                var resolvedCategory = rawEvent.mediaCategory
                if (resolvedCategory == ScrobbleMediaCategory.VIDEO &&
                    (rawEvent.sourcePackage == "com.google.android.youtube.takeout" ||
                        rawEvent.sourcePackage == "com.google.android.youtube") &&
                    edited.artist.trim().lowercase() in knownMusicArtists &&
                    !MediaCategoryClassifier.isDefinitelyNonMusicTitle(edited.title)
                ) {
                    resolvedCategory = ScrobbleMediaCategory.MUSIC
                }

                val candidate = rawEvent.copy(
                    trackKey = key,
                    title = edited.title,
                    artist = edited.artist,
                    album = edited.album,
                    mediaCategory = resolvedCategory,
                )
                val candOrigin = ScrobbleDeduplicator.originBucketOf(candidate, ownPkg)
                val matchedRows = LinkedHashSet<IndexedRow>()
                for (k in cKeys) {
                    byKey[k]?.let(matchedRows::addAll)
                }

                // Strict 1-to-1 origin-aware matching:
                //  - Same origin: suppresses rapid glitches + shifted ytm_synthetic buckets while
                //    preserving all legitimate back-to-back replays!
                //  - Cross origin: picks closest unmatched play where this origin hasn't already merged!
                val bestMatch = matchedRows
                    .asSequence()
                    .mapNotNull { row ->
                        val sameOrigin = candOrigin in row.origins
                        val delta = if (sameOrigin) {
                            if (candOrigin == "ytm_synthetic" &&
                                ScrobbleDeduplicator.originBucketOf(row.entity, ownPkg) == "ytm_synthetic"
                            ) {
                                ScrobbleDeduplicator.matchDeltaMsOrNull(
                                    a = row.entity,
                                    b = candidate,
                                    ownPackage = ownPkg,
                                    allowSameOriginGlitch = true,
                                )
                            } else {
                                // Never allow a second play from an already-represented origin to
                                // consume a cross-origin slot — only suppress rapid glitches!
                                val gap = kotlin.math.abs(
                                    ScrobbleDeduplicator.effectiveStartMs(row.entity) -
                                        ScrobbleDeduplicator.effectiveStartMs(candidate),
                                )
                                val minDur = minOf(
                                    row.entity.durationMs.takeIf { it > 0L } ?: 210_000L,
                                    candidate.durationMs.takeIf { it > 0L } ?: 210_000L,
                                )
                                val glitchLimit = minOf(
                                    ScrobbleDeduplicator.SAME_ORIGIN_GLITCH_MS,
                                    (minDur * 0.35).toLong().coerceAtLeast(15_000L),
                                )
                                if (gap < glitchLimit) gap else null
                            }
                        } else {
                            ScrobbleDeduplicator.matchDeltaMsOrNull(
                                a = row.entity,
                                b = candidate,
                                ownPackage = ownPkg,
                                allowSameOriginGlitch = false,
                            )
                        }
                        if (delta != null) row to delta else null
                    }
                    .minByOrNull { it.second }
                    ?.first

                if (bestMatch != null) {
                    val prev = bestMatch.entity
                    bestMatch.origins += candOrigin
                    if (prev.id > 0L) {
                        val merged = if (ScrobbleDeduplicator.sourceRichnessScore(candidate, ownPkg) >
                            ScrobbleDeduplicator.sourceRichnessScore(prev, ownPkg)
                        ) {
                            ScrobbleDeduplicator.mergeMetadata(
                                primary = candidate.copy(id = prev.id),
                                secondary = prev,
                            )
                        } else {
                            ScrobbleDeduplicator.mergeMetadata(primary = prev, secondary = candidate)
                        }
                        if (merged != prev) {
                            bestMatch.entity = merged
                            updatedExisting[prev.id] = merged
                        }
                    }
                    skippedDupes++
                    continue
                }

                val newRow = IndexedRow(candidate, hashSetOf(candOrigin))
                for (k in cKeys) {
                    byKey.getOrPut(k) { mutableListOf() }.add(newRow)
                }
                toInsert += candidate
            }

            val updatesList = updatedExisting.values.toList()
            if (updatesList.isNotEmpty() || toInsert.isNotEmpty()) {
                val totalToWrite = toInsert.size
                val chunkSize = 2_500
                if (updatesList.isNotEmpty() && toInsert.isEmpty()) {
                    updatesList.chunked(chunkSize).forEach { chunk ->
                        eventDao.commitImportChunk(updates = chunk, inserts = emptyList())
                    }
                } else {
                    var written = 0
                    val insertChunks = toInsert.chunked(chunkSize)
                    insertChunks.forEachIndexed { idx, chunk ->
                        val chunkUpdates = if (idx == 0) updatesList else emptyList()
                        eventDao.commitImportChunk(updates = chunkUpdates, inserts = chunk)
                        written += chunk.size
                        if (totalToWrite >= 1_000) {
                            onProgress?.invoke("Saving plays ($written / $totalToWrite)…")
                        }
                    }
                }
                if (toInsert.isNotEmpty()) {
                    runCatching { scrobblerPreferences.setHistoryExplicitlyReset(false) }
                }
                _scrobbleEvents.tryEmit(Unit)
            }
            ScrobbleImportExport.ImportResult(
                events = toInsert,
                formatDetected = formatLabel,
                skippedCount = initialSkipped + skippedDupes,
            )
            }
        }
    }

    suspend fun openImportSession(): BatchImportSession = withContext(Dispatchers.IO) {
        val rules = runCatching { editRuleDao.getEnabledRules() }.getOrDefault(emptyList())
        val existing = eventDao.getAll()
        BatchImportSession(rules, existing)
    }

    suspend fun importScrobbleEvents(
        events: List<ScrobbleEventEntity>,
        formatLabel: String,
        initialSkipped: Int = 0,
        onProgress: ((String) -> Unit)? = null,
    ): ScrobbleImportExport.ImportResult = withContext(Dispatchers.IO) {
        if (events.isEmpty()) {
            return@withContext ScrobbleImportExport.ImportResult(emptyList(), formatLabel, initialSkipped)
        }
        val session = openImportSession()
        session.commitBatch(events, formatLabel, initialSkipped, onProgress)
    }

    suspend fun exportJson(): String = withContext(Dispatchers.IO) {
        ScrobbleImportExport.exportToJson(eventDao.getAll())
    }

    suspend fun exportCsv(): String = withContext(Dispatchers.IO) {
        ScrobbleImportExport.exportToCsv(eventDao.getAll())
    }

    suspend fun setAppAllowed(packageName: String, appName: String, allowed: Boolean) =
        withContext(Dispatchers.IO) {
            appFilterDao.upsert(
                ScrobbleAppFilterEntity(
                    packageName = packageName,
                    appName = appName,
                    isAllowed = allowed,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            scrobblerPreferences.setPackageAllowed(packageName, allowed)
        }

    private suspend fun currentScrobblerSettings(): ScrobblerSettings =
        runCatching { scrobblerPreferences.settings.first() }.getOrDefault(ScrobblerSettings())

    private suspend fun lastFmSignedCall(
        method: String,
        extra: Map<String, String>,
    ): RemoteResult = withContext(Dispatchers.IO) {
        lastFmMutex.withLock {
            val session = sessionPreferences.awaitLoadedSession()
            if (session.apiKey.isBlank() || session.apiSecret.isBlank()) {
                return@withLock RemoteResult.Failed("API credentials missing")
            }
            if (session.sessionKey.isBlank()) {
                return@withLock RemoteResult.NoSessionKey
            }

            if (!rateGuard.suspendAwaitClearance(WRITE_COOLDOWN_WAIT_MS)) {
                return@withLock RemoteResult.Failed(
                    "Rate limit cooldown active — queued for retry",
                    retryable = true,
                )
            }

            val sinceLastWrite = SystemClock.elapsedRealtime() - lastWriteAtElapsed
            if (sinceLastWrite in 1 until WRITE_SPACING_MS) {
                delay(WRITE_SPACING_MS - sinceLastWrite)
            }

            try {
                val signParams = extra + mapOf(
                    "method" to method,
                    "sk" to session.sessionKey,
                    "api_key" to session.apiKey,
                )
                val sig = LastFmSigner.sign(signParams, session.apiSecret)
                val body = signParams + mapOf("api_sig" to sig, "format" to "json")
                val response = lastFmApi.post(body)
                lastWriteAtElapsed = SystemClock.elapsedRealtime()

                if (response.code() == 429) {
                    rateGuard.onRequestLimited()
                    return@withLock RemoteResult.Failed("Last.fm rate limited (429)", retryable = true)
                }

                val text = response.body()?.string()
                    ?: return@withLock RemoteResult.Failed("Empty response from Last.fm")
                val parsed = json.parseToJsonElement(text).jsonObject
                val errorCode = (parsed["error"] as? JsonPrimitive)?.intOrNull
                if (errorCode != null) {
                    if (errorCode == 29 || errorCode == 11 || errorCode == 16) {
                        if (errorCode == 29) rateGuard.onRequestLimited()
                        return@withLock RemoteResult.Failed(
                            "Last.fm temporary error ($errorCode)",
                            retryable = true,
                        )
                    }
                    RemoteResult.Failed("Last.fm error $errorCode")
                } else {
                    rateGuard.onRequestSucceeded()
                    RemoteResult.Success
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: IOException) {
                RemoteResult.Failed(e.message ?: "Could not reach Last.fm", retryable = true)
            } catch (e: Exception) {
                RemoteResult.Failed(e.message ?: "Could not reach Last.fm")
            }
        }
    }

    private companion object {
        const val TAG = "ScrobbleSyncEngine"
        const val DEFAULT_OWN_APP_NAME = "Onyx Music"
        const val WRITE_COOLDOWN_WAIT_MS = 25_000L
        const val WRITE_SPACING_MS = 700L
        const val MAX_RETRIES = 8
        const val FLUSH_BATCH_SIZE = 50
        const val LIVE_DEDUP_WINDOW_MS = 90_000L
        const val CROSS_SOURCE_DEDUP_WINDOW_MS = 300_000L // +/- 5 min base window
        const val MAX_CROSS_SOURCE_DEDUP_WINDOW_MS = 20L * 60_000L // Handles long tracks logged at start vs end
        val KNOWN_EXTERNAL_SCROBBLERS = listOf(
            "fm.last.android" to "Last.fm",
            "com.arn.scrobble" to "Pano Scrobbler",
            "com.adam.aslfms" to "Simple Last.fm Scrobbler",
            "com.kawaii.scrobbler" to "Kawaii Scrobbler",
            "com.simplelastfmscrobbler" to "Simple Scrobbler",
            "com.peterjosling.scroball" to "Scroball",
        )
    }
}
