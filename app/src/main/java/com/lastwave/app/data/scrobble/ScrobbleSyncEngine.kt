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
    private var lastWriteAtElapsed = 0L
    @Volatile private var lastNowPlayingKey: String? = null

    private val _scrobbleEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val scrobbleEvents: SharedFlow<Unit> = _scrobbleEvents.asSharedFlow()

    private val _nowPlaying = MutableStateFlow<ActiveNowPlaying?>(null)
    val nowPlaying: StateFlow<ActiveNowPlaying?> = _nowPlaying.asStateFlow()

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

    /** True when outbound Last.fm push for Onyx playback should be skipped to prevent doubling. */
    fun isDoubleScrobbleGuardActive(settings: ScrobblerSettings, sourcePackage: String): Boolean {
        if (!settings.pushToLastFm) return true
        if (!settings.avoidExternalScrobblerDuplicates) return false
        if (sourcePackage != context.packageName) return false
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

        // Deduplicate rapid/mirror/cross-source scrobbles within +/- 5 minutes using canonical keys
        val nearby = eventDao.getWindow(
            minTimeMs = canonicalTsMs - CROSS_SOURCE_DEDUP_WINDOW_MS,
            maxTimeMs = canonicalTsMs + CROSS_SOURCE_DEDUP_WINDOW_MS,
        )
        val existing = nearby.firstOrNull { prev ->
            (prev.trackKey == trackKey || canonicalScrobbleKey(prev.artist, prev.title) == canonicalKey) &&
                kotlin.math.abs(prev.scrobbledAtMs - canonicalTsMs) <= LIVE_DEDUP_WINDOW_MS
        }
        if (existing != null) {
            // Merge better duration/listened time if the new report is richer.
            if (listenedMs > existing.listenedMs) {
                eventDao.updateFinalListened(existing.id, listenedMs, existing.completed, existing.wasSkipped)
            }
            return@withContext RemoteResult.Success
        }

        val session = sessionPreferences.awaitLoadedSession()
        val guardBlocksLastFm = isDoubleScrobbleGuardActive(settings, sourcePackage)
        val wantsLastFm = isMusic &&
            !guardBlocksLastFm &&
            session.apiKey.isNotBlank() &&
            session.apiSecret.isNotBlank() &&
            session.sessionKey.isNotBlank()
        val wantsListenBrainz = isMusic && settings.listenBrainzEnabled && settings.listenBrainzToken.isNotBlank()

        val effectiveDuration = if (durationMs > 0L) durationMs else 210_000L
        val effectiveListened = if (listenedMs > 0L) listenedMs else effectiveDuration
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

        val insertedId = eventDao.insert(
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
        )
        _scrobbleEvents.tryEmit(Unit)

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
     * Pulls the user's loved tracks from Last.fm (`user.getLovedTracks`) and
     * reconciles `isLoved` on matching events in [OnyxScrobbleDatabase].
     */
    suspend fun pullLovedTracksFromLastFm(limit: Int = 200): Result<Int> = withContext(Dispatchers.IO) {
        val session = sessionPreferences.awaitLoadedSession()
        if (session.username.isBlank() || session.apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Last.fm account not connected"))
        }
        try {
            val response = lastFmApi.get(
                mapOf(
                    "method" to "user.getLovedTracks",
                    "user" to session.username,
                    "api_key" to session.apiKey,
                    "limit" to limit.coerceIn(1, 500).toString(),
                    "format" to "json",
                ),
            )
            if (!response.isSuccessful) {
                return@withContext Result.failure(IOException("Last.fm HTTP ${response.code()}"))
            }
            val text = response.body()?.string().orEmpty()
            val root = json.parseToJsonElement(text).jsonObject
            val lovedTracksObj = root["lovedtracks"] as? JsonObject
            val tracksArray = lovedTracksObj?.get("track") as? JsonArray ?: JsonArray(emptyList())
            var syncedCount = 0
            for (item in tracksArray) {
                val obj = item as? JsonObject ?: continue
                val title = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val artistObj = obj["artist"] as? JsonObject
                val artist = (artistObj?.get("name") as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (obj["artist"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (title.isNotBlank() && artist.isNotBlank()) {
                    eventDao.updateLovedByTrackKey(normalizeScrobbleTrackKey(artist, title), true)
                    syncedCount++
                }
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
     * Scans the entire scrobble database and removes cross-source duplicate plays
     * (same canonical artist + track within a duration-aware window across Onyx,
     * Last.fm, Spotify Extended/Account exports, and YouTube / YT Music Takeout),
     * merging richer metadata (artwork, genre, album, exact ms_played, loved flag)
     * into the surviving row so nothing is lost and nothing is double-counted.
     * @return number of duplicate rows removed.
     */
    suspend fun deduplicateDatabase(): Int = withContext(Dispatchers.IO) {
        val all = eventDao.getAll().sortedBy { minTimestampOf(it) }
        if (all.size < 2) return@withContext 0

        val lastKeptByKey = HashMap<String, ScrobbleEventEntity>()
        val idsToDelete = mutableListOf<Long>()
        val updatedWinners = LinkedHashMap<Long, ScrobbleEventEntity>()

        for (ev in all) {
            val cKey = canonicalScrobbleKey(ev.artist, ev.title)
            if (cKey.isBlank()) continue
            val prev = lastKeptByKey[cKey]
            if (prev != null && areSamePlayEvent(prev, ev)) {
                val (winner, loser) = if (sourceRichnessScore(ev) > sourceRichnessScore(prev)) {
                    mergeScrobbleMetadata(primary = ev, secondary = prev) to prev
                } else {
                    mergeScrobbleMetadata(primary = prev, secondary = ev) to ev
                }
                idsToDelete += loser.id
                updatedWinners.remove(loser.id)
                updatedWinners[winner.id] = winner
                lastKeptByKey[cKey] = winner
            } else {
                lastKeptByKey[cKey] = ev
            }
        }
        if (updatedWinners.isNotEmpty()) {
            updatedWinners.values.forEach { winner -> eventDao.update(winner) }
        }
        if (idsToDelete.isNotEmpty()) {
            idsToDelete.chunked(400).forEach { chunk -> eventDao.deleteByIds(chunk) }
            _scrobbleEvents.tryEmit(Unit)
        }
        idsToDelete.size
    }

    private fun minTimestampOf(e: ScrobbleEventEntity): Long =
        if (e.startedAtMs > 0L) minOf(e.startedAtMs, e.scrobbledAtMs) else e.scrobbledAtMs

    private fun sourceRichnessScore(e: ScrobbleEventEntity): Int {
        var s = 0
        when {
            e.sourcePackage == context.packageName -> s += 6
            e.sourcePackage == "com.spotify.music" -> s += 5 // Exact ms_played & timestamps
            e.sourcePackage == "com.google.android.apps.youtube.music" && !isSyntheticYtHistory(e) -> s += 4
            e.sourcePackage == "fm.last.android" -> s += 3
            isSyntheticYtHistory(e) -> s += 1
            else -> s += 2
        }
        if (!e.artworkUrl.isNullOrBlank()) s += 2
        if (e.genre.isNotBlank()) s += 2
        if (e.album.isNotBlank()) s += 1
        if (e.outputDevice.isNotBlank()) s += 1
        if (e.listenedMs > 0L && e.listenedMs != 210_000L) s += 2
        return s
    }

    private fun isSyntheticYtHistory(e: ScrobbleEventEntity): Boolean =
        e.sourceAppName.equals("YouTube Music History", ignoreCase = true) ||
            e.sourcePackage == "com.google.android.apps.youtube.music.history"

    /**
     * Checks whether two events for the same canonical song represent the same play
     * across Last.fm (start/threshold timestamp), Spotify (start/end timestamp),
     * YouTube Takeout (start timestamp), and Onyx playback.
     */
    private fun areSamePlayEvent(a: ScrobbleEventEntity, b: ScrobbleEventEntity): Boolean {
        val maxDurMs = maxOf(a.durationMs, b.durationMs, a.listenedMs, b.listenedMs)
            .takeIf { it > 0L } ?: 210_000L
        val dynamicWindowMs = maxOf(CROSS_SOURCE_DEDUP_WINDOW_MS, maxDurMs + 180_000L)
            .coerceAtMost(MAX_CROSS_SOURCE_DEDUP_WINDOW_MS)

        val aTimes = longArrayOf(a.scrobbledAtMs, a.startedAtMs.takeIf { it > 0L } ?: a.scrobbledAtMs)
        val bTimes = longArrayOf(b.scrobbledAtMs, b.startedAtMs.takeIf { it > 0L } ?: b.scrobbledAtMs)
        for (ta in aTimes) {
            for (tb in bTimes) {
                if (kotlin.math.abs(ta - tb) <= dynamicWindowMs) return true
            }
        }
        // Synthetic FEmusic_history rows only know the calendar day (not exact seconds):
        // collapse them into any real-timestamped play of the same song on the same day.
        if (isSyntheticYtHistory(a) != isSyntheticYtHistory(b)) {
            val dayA = a.scrobbledAtMs / 86_400_000L
            val dayB = b.scrobbledAtMs / 86_400_000L
            if (kotlin.math.abs(dayA - dayB) <= 1L) return true
        }
        return false
    }

    private fun mergeScrobbleMetadata(
        primary: ScrobbleEventEntity,
        secondary: ScrobbleEventEntity,
    ): ScrobbleEventEntity {
        val bestListened = when {
            primary.listenedMs > 0L && primary.listenedMs != 210_000L -> primary.listenedMs
            secondary.listenedMs > 0L && secondary.listenedMs != 210_000L -> secondary.listenedMs
            else -> maxOf(primary.listenedMs, secondary.listenedMs)
        }
        val bestDuration = when {
            primary.durationMs > 0L && primary.durationMs != 210_000L -> primary.durationMs
            secondary.durationMs > 0L && secondary.durationMs != 210_000L -> secondary.durationMs
            else -> maxOf(primary.durationMs, secondary.durationMs)
        }
        return primary.copy(
            album = primary.album.ifBlank { secondary.album },
            genre = primary.genre.ifBlank { secondary.genre },
            artworkUrl = primary.artworkUrl?.takeIf { it.isNotBlank() } ?: secondary.artworkUrl,
            outputDevice = primary.outputDevice.ifBlank { secondary.outputDevice },
            listenedMs = bestListened,
            durationMs = bestDuration,
            isLoved = primary.isLoved || secondary.isLoved,
        )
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
        importScrobbleEvents(parsed.events, parsed.formatDetected, parsed.skippedCount)
    }

    suspend fun importFromZipChannel(
        channel: java.nio.channels.SeekableByteChannel,
        onProgress: ((String) -> Unit)? = null,
    ): ScrobbleImportExport.ImportResult = withContext(Dispatchers.IO) {
        val parsed = ScrobbleImportExport.importFromZipChannel(channel, onProgress)
        importScrobbleEvents(parsed.events, parsed.formatDetected, parsed.skippedCount)
    }

    suspend fun importScrobbleEvents(
        events: List<ScrobbleEventEntity>,
        formatLabel: String,
        initialSkipped: Int = 0,
    ): ScrobbleImportExport.ImportResult = withContext(Dispatchers.IO) {
        if (events.isEmpty()) {
            return@withContext ScrobbleImportExport.ImportResult(emptyList(), formatLabel, initialSkipped)
        }

        val rules = runCatching { editRuleDao.getEnabledRules() }.getOrDefault(emptyList())
        val existing = eventDao.getAll()
        // Duration-aware cross-source deduplication (checking BOTH startedAtMs & scrobbledAtMs
        // across Last.fm, Onyx, Spotify full exports, and YouTube / YT Music Takeout) with
        // metadata merging so Last.fm + Spotify/YT full exports NEVER double-count plays!
        val keptByKey = HashMap<String, MutableList<ScrobbleEventEntity>>(existing.size / 2 + 16)
        for (ex in existing) {
            val cKey = canonicalScrobbleKey(ex.artist, ex.title)
            if (cKey.isNotBlank()) {
                keptByKey.getOrPut(cKey) { mutableListOf() }.add(ex)
            }
        }

        val toInsert = mutableListOf<ScrobbleEventEntity>()
        val updatedExisting = LinkedHashMap<Long, ScrobbleEventEntity>()
        var skippedDupes = 0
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
            val candidate = rawEvent.copy(
                trackKey = key,
                title = edited.title,
                artist = edited.artist,
                album = edited.album,
            )
            val bucket = keptByKey[cKey]
            val matchIdx = bucket?.indexOfFirst { prev -> areSamePlayEvent(prev, candidate) } ?: -1
            if (matchIdx >= 0 && bucket != null) {
                val prev = bucket[matchIdx]
                // Merge richer metadata into existing persisted row (e.g. upgrading a Last.fm
                // scrobble with Spotify's exact ms_played, or copying Last.fm artwork/album
                // onto a Spotify/Takeout play) without creating a duplicate row.
                if (prev.id > 0L) {
                    val merged = if (sourceRichnessScore(candidate) > sourceRichnessScore(prev)) {
                        mergeScrobbleMetadata(
                            primary = candidate.copy(id = prev.id),
                            secondary = prev,
                        )
                    } else {
                        mergeScrobbleMetadata(primary = prev, secondary = candidate)
                    }
                    if (merged != prev) {
                        bucket[matchIdx] = merged
                        updatedExisting[prev.id] = merged
                    }
                }
                skippedDupes++
                continue
            }
            keptByKey.getOrPut(cKey) { mutableListOf() }.add(candidate)
            toInsert += candidate
        }
        if (updatedExisting.isNotEmpty()) {
            updatedExisting.values.forEach { merged -> eventDao.update(merged) }
        }
        if (toInsert.isNotEmpty()) {
            toInsert.chunked(250).forEach { chunk -> eventDao.insertAll(chunk) }
        }
        if (toInsert.isNotEmpty() || updatedExisting.isNotEmpty()) {
            _scrobbleEvents.tryEmit(Unit)
        }
        ScrobbleImportExport.ImportResult(
            events = toInsert,
            formatDetected = formatLabel,
            skippedCount = initialSkipped + skippedDupes,
        )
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
