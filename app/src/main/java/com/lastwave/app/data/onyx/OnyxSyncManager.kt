package com.lastwave.app.data.onyx

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.lastwave.app.data.autoeq.autoEqDataStore
import com.lastwave.app.data.local.db.DownloadedTrackDao
import com.lastwave.app.data.local.db.DownloadedTrackEntity
import com.lastwave.app.data.local.db.RecommendationExclusionDao
import com.lastwave.app.data.local.db.RecommendationExclusionEntity
import com.lastwave.app.data.local.db.SavedPlaylistDao
import com.lastwave.app.data.local.db.SavedPlaylistEntity
import com.lastwave.app.data.local.db.SongPlayStatsDao
import com.lastwave.app.data.local.db.SongPlayStatsEntity
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.playback.automix.api.autoMixDataStore
import com.lastwave.app.playback.loudnessDataStore
import com.lastwave.app.playback.usb.internalDirectDataStore
import com.lastwave.app.playback.usb.usbExclusiveDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.StoredTrack
import com.lastwave.app.data.generate.distinctSongs
import com.lastwave.app.data.generate.toGenerated
import com.lastwave.app.data.generate.toStored
import com.lastwave.app.data.playlist.likedMarkers
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okio.ByteString.Companion.encodeUtf8

data class OnyxSyncStatus(
    val running: Boolean = false,
    val syncing: Boolean = false,
    val message: String = "",
    val lastError: String? = null,
    val pendingUploads: Int = 0,
    val uploadedFiles: Int = 0,
    val uploadedBytes: Long = 0L,
)

private data class LocalDoc(
    val key: String,
    val doc: OnyxDocDto,
    val hash: String,
)

private val onyxPlaylistJson = Json { ignoreUnknownKeys = true }

private fun parseStoredTracks(tracksJson: String): List<StoredTrack>? =
    try {
        onyxPlaylistJson.decodeFromString<List<StoredTrack>>(tracksJson)
    } catch (_: Exception) {
        null
    }

/**
 * Deterministic serialization for the synced Liked Songs payload so every
 * device that has the same set of liked tracks produces the same bytes. The
 * local playlist keeps its own display order; only the Hub copy is sorted.
 * Without this, two devices merging in different orders kept re-uploading the
 * same union forever with fresh timestamps.
 */
private fun canonicalLikedTracksJson(tracksJson: String): String {
    val tracks = parseStoredTracks(tracksJson) ?: return tracksJson
    if (tracks.isEmpty()) return "[]"
    val sorted = tracks.sortedWith(
        compareBy<StoredTrack>(
            { it.name.orEmpty().lowercase() },
            { it.artist.orEmpty().lowercase() },
            { it.url.orEmpty() },
            { it.album.orEmpty() },
            { it.spotifyId.orEmpty() },
            { it.isrc.orEmpty() },
            { it.durationMs ?: 0L },
            { it.trackNumber ?: 0 },
            { it.image.orEmpty() },
        ),
    )
    // Match the Hub's canonicalSyncPayload text exactly (sorted object keys,
    // compact separators) so Android's payload hash equals the server hash and
    // no device re-uploads an unchanged list.
    return canonicalJson(onyxPlaylistJson.encodeToJsonElement(sorted))
}

private data class CachedPlaylistDoc(
    val fingerprint: String,
    val localDoc: LocalDoc,
)

private data class UploadSource(
    val file: File,
    val cleanup: () -> Unit,
)

private data class RemoteDownload(
    val trackKey: String,
    val title: String,
    val artist: String,
    val album: String,
    val artworkUrl: String?,
    val sha256: String,
    val filename: String,
    val contentType: String,
    val formatBadge: String,
    val durationMs: Long,
    val bitrateKbps: Int?,
    val isLossless: Boolean,
    val hasLyrics: Boolean,
    val syncedLyrics: String?,
    val plainLyrics: String?,
    val downloadedAtMillis: Long,
)

/**
 * Local-first bridge between Onyx and the self-hosted Hub.
 *
 * Every stable piece of state is represented as a JSON document (settings,
 * playlists, stats, download metadata) and changes are pushed in small diffs.
 * Audio files use the Hub's content-addressed blob store, so the same file
 * never uploads twice and either device can fetch it on demand.
 */
@Singleton
class OnyxSyncManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dataStore: DataStore<Preferences>,
    private val accountStore: OnyxAccountStore,
    private val api: OnyxHubApi,
    private val playlistDao: SavedPlaylistDao,
    private val playlistRepository: PlaylistRepository,
    private val exclusionDao: RecommendationExclusionDao,
    private val downloadDao: DownloadedTrackDao,
    private val statsDao: SongPlayStatsDao,
    private val scope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val _status = MutableStateFlow(OnyxSyncStatus())
    val status: StateFlow<OnyxSyncStatus> = _status.asStateFlow()

    private var job: Job? = null
    private val pushMutex = Mutex()
    private val pullMutex = Mutex()
    private val meta = ConcurrentHashMap<String, OnyxDocMeta>()
    private val blobMap = ConcurrentHashMap<String, String>()
    private val playlistDocCache = ConcurrentHashMap<Long, CachedPlaylistDoc>()
    /** length, tracksJson.hashCode(), canonical Hub JSON for the liked list. */
    @Volatile private var likedCanonicalCache: Triple<Int, Int, String>? = null

    /**
     * One-shot flag set after repairing the local Liked Songs display order.
     * The Hub sync hash ignores track order (so devices with the same set never
     * ping-pong uploads), which would otherwise leave the Hub copy sorted
     * alphabetically. While this is set, the next push treats the liked doc as
     * changed and uploads the repaired order once.
     */
    @Volatile private var forceLikedOrderUpload = false

    /** Ask the next sync pass to upload the current local Liked Songs order. */
    fun requestLikedOrderUpload() {
        forceLikedOrderUpload = true
        pushRequests.tryEmit(Unit)
    }
    private val pushRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val pendingDownloads = ConcurrentHashMap<String, RemoteDownload>()
    private val downloadSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var activeState: OnyxAccountState? = null

    @Volatile
    private var reauthStarted = false

    @Volatile
    private var lastAutoPairAttemptMs = 0L

    @Volatile
    private var loggedLikedPlaylist = false

    // The working Hub URL after the last successful probe. Re-probing every
    // candidate (/api/health) on every push/pull/download tick cost extra radio
    // wakeups and battery; re-check only after a failure or every few minutes.
    @Volatile
    private var verifiedUrl: String? = null

    @Volatile
    private var verifiedAtMs: Long = 0L

    // When no candidate URL answered, pause re-probing briefly so concurrent
    // loops do not storm unreachable LAN/Tailscale addresses.
    @Volatile
    private var lastResolveFailureAtMs: Long = 0L

    // Several loops (push, pull, SSE, downloads, uploads) call resolveState
    // concurrently. Without serializing, a fresh network change let every
    // coroutine probe every unreachable candidate at once (208 /api/health
    // requests in a 5-minute phone log). One probe at a time, result shared.
    private val resolveMutex = Mutex()

    fun start() = restart()

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun restart() {
        job?.cancel()
        job = scope.launch {
            var state = accountStore.state.first()
            activeState = state
            if (!state.enabled) {
                _status.value = OnyxSyncStatus(running = false)
                return@launch
            }
            if (!state.isSignedIn) {
                _status.value = OnyxSyncStatus(
                    running = false,
                    message = "Looking for your PC…",
                )
                if (!autoPairNearby()) {
                    _status.value = OnyxSyncStatus(
                        running = false,
                        message = "Pair this phone to sync",
                    )
                    return@launch
                }
                state = accountStore.state.first()
            }
            activeState = state
            loadPersistedState(state)
            if (!state.isSignedIn) {
                _status.value = OnyxSyncStatus(running = false)
                return@launch
            }
            _status.value = OnyxSyncStatus(
                running = true,
                message = if (state.cursor == 0L) "Connecting for the first time…" else "Connected",
                pendingUploads = pendingDownloads.size,
            )
            supervisorScope {
                launch { pushLoop() }
                launch { pullLoop() }
                launch { eventLoop() }
                launch { downloadLoop() }
                launch { diagnosticsLoop() }
                // Likes, playlist edits and external YouTube/Spotify imports
                // arrive as playlist changes; push them without waiting for the
                // periodic fallback tick.
                launch {
                    playlistRepository.changes.collect { pushRequests.tryEmit(Unit) }
                }
                launch {
                    statsDao.observeTotalPlays().collect { pushRequests.tryEmit(Unit) }
                }
                launch {
                    // A burst of likes / imports / play counts must become one
                    // library rebuild, not a queue of full 1 MB liked-list hashes.
                    pushRequests
                        .debounce(900L)
                        .collect {
                            activeState?.let { live ->
                                runCatching { pushOnce(live) }.onFailure(::setError)
                            }
                        }
                }
                if (state.syncMusic) launch { audioUploadLoop() }
            }
        }
    }

    /**
     * First run on the home Wi-Fi should not require opening Settings. Quick
     * Pair is one UDP probe; if the PC is nearby, claim its short-lived code
     * and persist the session. Away-from-home pairing still uses the 8-digit
     * code entered in Onyx Account & Sync.
     */
    private suspend fun autoPairNearby(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastAutoPairAttemptMs < 30_000L) return false
        lastAutoPairAttemptMs = now
        val hub = runCatching { api.discoverNearby() }.getOrNull() ?: return false
        if (!hub.pair || hub.code.isBlank()) return false
        val urls = hub.urls
            .map(api::normalizeBaseUrl)
            .filter { it.isNotBlank() }
            .distinct()
        if (urls.isEmpty()) return false
        val ordered = urls.sortedWith(
            compareBy(
                { url: String -> if (url.startsWith("https://")) 0 else 1 },
                { url: String -> serverUrlPriority(url, false) },
            ),
        )
        val name = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .filter { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
            .joinToString(" ")
            .ifBlank { "Android phone" }
        for (baseUrl in ordered) {
            if (!api.isReachable(baseUrl)) continue
            val session = runCatching {
                api.claimPair(baseUrl, hub.code, name)
            }.getOrNull() ?: continue
            accountStore.saveSession(baseUrl, session, urls)
            return true
        }
        return false
    }

    fun syncNow() {
        scope.launch {
            val state = activeState ?: accountStore.state.first().also { activeState = it }
            if (!state.isSignedIn) return@launch
            runCatching {
                val live = resolveState(state)
                pullOnce(live)
                pushOnce(live)
                flushRemoteDownloads(live)
            }.onFailure { setError(it) }
        }
    }

    fun uploadMusicNow() {
        scope.launch {
            val state = activeState ?: accountStore.state.first().also { activeState = it }
            if (!state.isSignedIn) return@launch
            runCatching { uploadPendingAudio(resolveState(state)) }.onFailure { setError(it) }
        }
    }

    private fun loadPersistedState(state: OnyxAccountState) {
        meta.clear()
        blobMap.clear()
        if (state.docStateJson.isNotBlank()) {
            runCatching {
                json.decodeFromString<Map<String, OnyxDocMeta>>(state.docStateJson)
            }.getOrNull()?.let(meta::putAll)
        }
        if (state.blobMapJson.isNotBlank()) {
            runCatching {
                json.decodeFromString<Map<String, String>>(state.blobMapJson)
            }.getOrNull()?.let(blobMap::putAll)
        }
    }

    /**
     * The phone may have paired over the home Wi-Fi and later moved to
     * cellular. Try the LAN address first, then the Tailscale/remote address
     * the Hub advertised, and remember whichever actually answers.
     */
    private suspend fun resolveState(input: OnyxAccountState): OnyxAccountState = resolveMutex.withLock {
        val base = input.baseUrl.trim().trimEnd('/')
        val now = System.currentTimeMillis()
        if (base.isNotBlank() && base == verifiedUrl && now - verifiedAtMs < VERIFY_WINDOW_MS) {
            return@withLock input
        }
        // When every candidate just failed (for example the phone left home
        // Wi-Fi and the saved LAN URLs are dead), wait before probing the whole
        // list again. Otherwise each loop (push/pull/events/downloads) hammers
        // unreachable private IPs and floods the network error log.
        if (lastResolveFailureAtMs > 0L && now - lastResolveFailureAtMs < RESOLVE_FAILURE_BACKOFF_MS) {
            return@withLock input
        }
        val onWifi = isOnWifiNetwork()
        // Always try the last known-good URL first, then the remaining
        // candidates. On Wi-Fi LAN addresses win; on cellular the public HTTPS
        // and Tailscale (100.x) addresses come first and LAN IPs last so the
        // phone does not sit in 1.5s connect timeouts for dead home addresses.
        val others = input.serverUrls
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotBlank() }
            .sortedBy { serverUrlPriority(it, onWifi) }
        val candidates = (listOf(base) + others).filter { it.isNotBlank() }.distinct()
        if (candidates.isEmpty()) return@withLock input
        for (url in candidates) {
            if (!api.isReachable(url)) continue
            verifiedUrl = url
            verifiedAtMs = now
            lastResolveFailureAtMs = 0L
            if (url != base) {
                accountStore.setBaseUrl(url)
            }
            val next = input.copy(baseUrl = url)
            activeState = next
            return@withLock next
        }
        verifiedUrl = null
        lastResolveFailureAtMs = now
        input
    }

    private fun isOnWifiNetwork(): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return@runCatching true
        val network = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(true)

    private fun serverUrlPriority(url: String, onWifi: Boolean): Int {
        val host = url.substringAfter("://", url).substringBefore('/').substringBefore(':')
        val isLan = host.startsWith("192.168.") || host.startsWith("10.") ||
            host.matches(Regex("172\\.(1[6-9]|2[0-9]|3[01])\\..*"))
        if (!onWifi) {
            return when {
                isLan -> 8
                host.startsWith("100.") -> 1
                url.startsWith("https://") -> 0
                else -> 2
            }
        }
        return when {
            host.startsWith("192.168.") -> 0
            host.startsWith("10.") -> 1
            host.startsWith("100.") -> 3
            host.matches(Regex("172\\.(1[6-9]|2[0-9]|3[01])\\..*")) -> 4
            else -> 9
        }
    }

    private suspend fun pushLoop() {
        while (currentCoroutineContext().isActive) {
            val state = activeState
            if (state != null && state.enabled) {
                runCatching { pushOnce(state) }.onFailure { setError(it) }
            }
            // Event-driven pushes handle likes, playlist edits, stats and
            // settings edits only need a low-frequency safety net. This tick
            // rebuilds every local document, so keep it off the hot battery path.
            delay(if (com.lastwave.app.util.AppVisibility.isForeground) 60_000L else 300_000L)
        }
    }

    private suspend fun pullLoop() {
        while (currentCoroutineContext().isActive) {
            val state = activeState
            if (state != null && state.enabled) {
                runCatching { pullOnce(state) }.onFailure { setError(it) }
            }
            // Saves and streamed SSE changes arrive through eventLoop; this is
            // only the fallback when the stream is blocked by a proxy.
            delay(if (com.lastwave.app.util.AppVisibility.isForeground) 60_000L else 300_000L)
        }
    }

    private suspend fun eventLoop() {
        while (currentCoroutineContext().isActive) {
            val state = activeState ?: return
            if (!state.enabled || !state.isSignedIn) {
                delay(2_000)
                continue
            }
            val live = resolveState(state)
            runCatching {
                api.events(live.baseUrl, live.token).collect {
                    runCatching { pullOnce(state) }.onFailure { setError(it) }
                }
            }.onFailure { setError(it) }
            delay(if (com.lastwave.app.util.AppVisibility.isForeground) 3_000L else 60_000L)
        }
    }

    private suspend fun downloadLoop() {
        while (currentCoroutineContext().isActive) {
            downloadSignal.trySend(Unit)
            val state = activeState
            if (state != null && state.enabled) {
                runCatching { flushRemoteDownloads(resolveState(state)) }.onFailure { setError(it) }
            }
            delay(if (com.lastwave.app.util.AppVisibility.isForeground) 20_000L else 120_000L)
        }
    }

    private suspend fun audioUploadLoop() {
        while (currentCoroutineContext().isActive) {
            val state = activeState
            if (state != null && state.enabled && state.syncMusic) {
                runCatching { uploadPendingAudio(resolveState(state)) }.onFailure { setError(it) }
            }
            delay(if (com.lastwave.app.util.AppVisibility.isForeground) 45_000L else 180_000L)
        }
    }

    /**
     * Uploads a redacted diagnostics bundle to the paired Hub shortly after
     * startup (so logs from the version that was just replaced are preserved),
     * whenever the app version changes, and every six hours after that. The
     * Hub keeps the last 30 bundles and only lets the Hub PC read them.
     */
    private suspend fun diagnosticsLoop() {
        delay(60_000L)
        while (currentCoroutineContext().isActive) {
            runCatching { uploadDiagnosticsIfDue() }.onFailure { error ->
                com.lastwave.app.diagnostics.FlightRecorder.record(
                    category = com.lastwave.app.diagnostics.FlightRecorder.CAT_BACKGROUND,
                    action = "diagnostics.upload",
                    detail = "${error.javaClass.simpleName}: ${error.message.orEmpty().take(120)}",
                    result = "not_uploaded",
                )
            }
            delay(6 * 60 * 60 * 1000L)
        }
    }

    /**
     * Runs right before an update APK is handed to the Android installer:
     * 1. uploads a full diagnostics bundle to the paired Hub PC so the logs
     *    from the outgoing version are always stored on the PC first;
     * 2. only after that upload succeeds, resets every on-device log (flight
     *    timeline, operational log, crashes, auto-bug list) so the next
     *    version starts clean.
     *
     * Returns true when the backup upload succeeded and local logs were reset.
     * If the Hub is unreachable the logs are kept (never lost) and the update
     * still proceeds.
     */
    suspend fun backupAndResetLogsBeforeUpdate(targetVersion: String): Boolean {
        val diag = com.lastwave.app.diagnostics.FlightRecorder
        diag.recordImportOrSync(
            source = "update.pre_install",
            action = "log_backup",
            detail = "target=$targetVersion from ${com.lastwave.app.BuildConfig.VERSION_NAME}",
            result = "started",
        )
        val state = resolveState(accountStore.state.first())
        if (!state.isSignedIn || state.baseUrl.isBlank()) {
            diag.recordImportOrSync("update.pre_install", "log_backup", "target=$targetVersion", "skipped_not_signed_in")
            return false
        }
        val bundle = com.lastwave.app.diagnostics.DebugBundleExporter.buildAutoUploadBundle(context)
        if (bundle == null) {
            diag.recordImportOrSync("update.pre_install", "log_backup", "target=$targetVersion", "bundle_failed")
            return false
        }
        return try {
            // Hard-cap the upload at 30s so a stuck Hub connection can never
            // delay the update prompt for long; the blocking OkHttp call aborts
            // on its own callTimeout, and logs are kept when it fails.
            api.uploadDiagnostics(state.baseUrl, state.token, bundle, callTimeoutSeconds = 30L)
            val uploadedBytes = bundle.length()
            // Logs are safely stored on the Hub PC. Reset the phone right
            // before the installer session is committed.
            val reset = com.lastwave.app.diagnostics.DiagnosticsReset.resetLocalLogs(context)
            val prefs = context.getSharedPreferences("onyx_diagnostics_upload", Context.MODE_PRIVATE)
            val versionCode = runCatching {
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode
                else @Suppress("DEPRECATION") info.versionCode.toLong()
            }.getOrDefault(0L)
            prefs.edit()
                .putLong("last_upload_at", System.currentTimeMillis())
                .putLong("last_version_code", versionCode)
                .putBoolean("reset_after_backup", reset)
                .apply()
            // This single record lands in the fresh log and documents the handoff.
            diag.recordImportOrSync(
                source = "update.pre_install",
                action = "log_backup",
                detail = "target=$targetVersion uploaded=$uploadedBytes bytes reset=$reset",
                result = if (reset) "ok_reset" else "uploaded_reset_failed",
            )
            reset
        } catch (error: Exception) {
            diag.recordImportOrSync(
                source = "update.pre_install",
                action = "log_backup",
                detail = "target=$targetVersion ${error.javaClass.simpleName}: ${error.message.orEmpty().take(120)}",
                result = "not_uploaded_logs_kept",
            )
            false
        } finally {
            runCatching { bundle.delete() }
        }
    }

    private suspend fun uploadDiagnosticsIfDue() {
        if (!com.lastwave.app.diagnostics.LogConfig.isFlightRecorderEnabled()) return
        val prefs = context.getSharedPreferences("onyx_diagnostics_upload", android.content.Context.MODE_PRIVATE)
        val versionCode = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        }.getOrDefault(0L)
        val lastAt = prefs.getLong("last_upload_at", 0L)
        val lastVersion = prefs.getLong("last_version_code", 0L)
        val now = System.currentTimeMillis()
        val due = lastAt == 0L || lastVersion != versionCode || now - lastAt >= 6 * 60 * 60 * 1000L
        if (!due) return
        val state = resolveState(accountStore.state.first())
        if (!state.isSignedIn || state.baseUrl.isBlank()) return
        val bundle = com.lastwave.app.diagnostics.DebugBundleExporter.buildAutoUploadBundle(context) ?: return
        try {
            api.uploadDiagnostics(state.baseUrl, state.token, bundle)
            prefs.edit()
                .putLong("last_upload_at", now)
                .putLong("last_version_code", versionCode)
                .apply()
            com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                category = com.lastwave.app.diagnostics.FlightRecorder.CAT_BACKGROUND,
                action = "diagnostics.upload",
                expected = "store diagnostics bundle on Hub (versionCode=$versionCode)",
                actual = "uploaded ${bundle.length()} bytes",
                result = "ok",
            )
        } finally {
            runCatching { bundle.delete() }
        }
    }

    private suspend fun pushOnce(input: OnyxAccountState) = pushMutex.withLock {
        val state = resolveState(input)
        if (!state.isSignedIn) return@withLock
        _status.update { it.copy(syncing = true, lastError = null) }
        val startedAtMs = android.os.SystemClock.elapsedRealtime()
        val host = state.baseUrl.substringAfter("://").substringBefore('/')
        try {
            val local = buildLocalDocs()
            val changed = local.values.filter { meta[it.key]?.hash != it.hash }
            if (changed.isEmpty()) {
                _status.update { it.copy(syncing = false, message = "Up to date") }
                com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                    category = com.lastwave.app.diagnostics.FlightRecorder.CAT_IMPORT_SYNC,
                    action = "hub.push",
                    expected = "upload local changes to $host",
                    actual = "0 changed docs (local docs=${local.size})",
                    result = "noop",
                    durationMs = android.os.SystemClock.elapsedRealtime() - startedAtMs,
                )
                return@withLock
            }
            _status.update { it.copy(message = "Sending ${changed.size} changes…") }
            var applied = 0
            var conflicts = 0
            var rejected = 0
            for (chunk in changed.chunked(200)) {
                val response = api.push(
                    baseUrl = state.baseUrl,
                    token = state.token,
                    docs = chunk.map { it.doc },
                )
                for ((index, result) in response.results.withIndex()) {
                    val sent = chunk.getOrNull(index)
                    if (sent == null) continue
                    when (result.status) {
                        "applied" -> {
                            applied++
                            val updated = maxOf(result.updatedAt, sent.doc.updatedAt)
                            meta[sent.key] = OnyxDocMeta(
                                hash = hashPayload(sent.doc.payload),
                                updatedAt = updated,
                            )
                        }
                        "conflict" -> {
                            conflicts++
                            val serverPayload = result.payload
                            if (serverPayload != null) {
                                val serverDoc = sent.doc.copy(
                                    updatedAt = result.updatedAt,
                                    deleted = result.deleted,
                                    payload = serverPayload,
                                )
                                if (result.updatedAt >= (meta[sent.key]?.updatedAt ?: 0L)) {
                                    applyRemote(state, serverDoc)
                                    meta[sent.key] = OnyxDocMeta(
                                        hash = hashPayload(serverPayload),
                                        updatedAt = result.updatedAt,
                                    )
                                }
                            }
                        }
                        else -> rejected++
                    }
                }
            }
            if (applied > 0) forceLikedOrderUpload = false
            persistState()
            accountStore.setLastSync(System.currentTimeMillis())
            _status.update { it.copy(syncing = false, message = "Synced just now") }
            com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                category = com.lastwave.app.diagnostics.FlightRecorder.CAT_IMPORT_SYNC,
                action = "hub.push",
                expected = "upload ${changed.size} changed docs to $host",
                actual = "applied=$applied conflicts=$conflicts rejected=$rejected",
                detail = "docs=${local.size} changed=${changed.size}",
                result = if (rejected > 0) "partial" else "ok",
                durationMs = android.os.SystemClock.elapsedRealtime() - startedAtMs,
            )
        } catch (error: Exception) {
            setError(error)
            com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                category = com.lastwave.app.diagnostics.FlightRecorder.CAT_IMPORT_SYNC,
                action = "hub.push",
                expected = "upload local changes to $host",
                actual = "${error.javaClass.simpleName}: ${error.message.orEmpty().take(120)}",
                result = "err:${error.javaClass.simpleName}",
                durationMs = android.os.SystemClock.elapsedRealtime() - startedAtMs,
            )
            throw error
        }
    }

    private suspend fun pullOnce(input: OnyxAccountState) = pullMutex.withLock {
        val state = resolveState(input)
        if (!state.isSignedIn) return@withLock
        var since = activeState?.cursor ?: state.cursor
        var pulled = 0
        do {
            val response = api.changes(state.baseUrl, state.token, since, 500)
            for (doc in response.changes) {
                val key = "${doc.collection}/${doc.id}"
                if (doc.deviceId == state.session?.device?.id) {
                    // Our own write coming back; never re-apply it. Keep the
                    // local hash we stored when pushing: the Hub canonicalizes
                    // payloads (sorted keys, normalized tracksJson), so replacing
                    // the hash with the server copy made the next push look like
                    // a change and re-uploaded the same documents forever.
                    if (meta[key] == null) {
                        meta[key] = OnyxDocMeta(
                            hash = hashPayload(doc.payload),
                            updatedAt = doc.updatedAt,
                        )
                    }
                    continue
                }
                val previous = meta[key]
                if (previous != null && doc.updatedAt < previous.updatedAt) continue
                applyRemote(state, doc)
                meta[key] = OnyxDocMeta(
                    hash = hashPayload(doc.payload),
                    updatedAt = doc.updatedAt,
                )
                pulled++
            }
            since = response.cursor
            activeState = activeState?.copy(cursor = since)
            accountStore.setCursor(since)
        } while (response.hasMore)
        if (pulled > 0) {
            persistState()
            accountStore.setLastSync(System.currentTimeMillis())
            _status.update { it.copy(message = "$pulled changes from your other devices") }
        }
        com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
            category = com.lastwave.app.diagnostics.FlightRecorder.CAT_IMPORT_SYNC,
            action = "hub.pull",
            expected = "fetch remote changes since cursor",
            actual = "pulled=$pulled cursor=$since",
            result = if (pulled > 0) "ok" else "empty",
        )
    }

    /**
     * Liked Songs sync payload with its track array in canonical set order.
     * Used only for equality hashing: the payload actually sent to the Hub
     * keeps the local display order.
     */
    private fun canonicalizeLikedPayloadForHash(payload: JsonElement): JsonElement {
        val obj = payload as? JsonObject ?: return payload
        if ((obj["mode"] as? JsonPrimitive)?.contentOrNull != com.lastwave.app.data.playlist.LIKED_SONGS_MODE) return payload
        val raw = (obj["tracksJson"] as? JsonPrimitive)?.contentOrNull ?: return payload
        val canonicalTracks = likedCanonicalCache
            ?.takeIf { it.first == raw.length && it.second == raw.hashCode() }
            ?.third
            ?: canonicalLikedTracksJson(raw).also { likedCanonicalCache = Triple(raw.length, raw.hashCode(), it) }
        if (canonicalTracks == raw) return payload
        return JsonObject(obj.toMutableMap().apply { put("tracksJson", JsonPrimitive(canonicalTracks)) })
    }

    /** Must match the hash used by [buildLocalDocs] for change detection. */
    private fun hashPayload(payload: JsonElement?): String =
        canonicalJson(canonicalizeLikedPayloadForHash(payload ?: JsonNull)).encodeUtf8().sha256().hex()

    private suspend fun buildLocalDocs(): Map<String, LocalDoc> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<String, LocalDoc>()
        val now = System.currentTimeMillis()

        fun add(collection: String, id: String, payload: JsonElement) {
            val key = "$collection/$id"
            val encoded = payload.toString()
            if (encoded.length > 4_000_000) {
                android.util.Log.w(
                    "OnyxSync",
                    "Skipping oversized sync document $key (${encoded.length} bytes)",
                )
                return
            }
            // Liked Songs hashes by its canonical *set* so two devices with the
            // same songs but different display order never re-upload each other's
            // doc forever. The document payload itself keeps the local order.
            val isLikedPlaylist = collection == "playlist" &&
                (payload.jsonObject["mode"] as? JsonPrimitive)?.contentOrNull == com.lastwave.app.data.playlist.LIKED_SONGS_MODE
            val hash = if (isLikedPlaylist && forceLikedOrderUpload) {
                canonicalJson(payload).encodeUtf8().sha256().hex()
            } else {
                hashPayload(payload)
            }
            val previous = meta[key]
            val updatedAt = if (previous != null && previous.hash == hash) {
                previous.updatedAt
            } else {
                maxOf(now, (previous?.updatedAt ?: 0L) + 1L)
            }
            out[key] = LocalDoc(
                key = key,
                hash = hash,
                doc = OnyxDocDto(
                    collection = collection,
                    id = id,
                    updatedAt = updatedAt,
                    payload = payload,
                ),
            )
        }

        // Main settings.
        dataStore.data.first().asMap().forEach { (prefKey, value) ->
            if (!isSyncableSetting(prefKey.name)) return@forEach
            val payload = value.toJsonElement() ?: return@forEach
            add("setting", prefKey.name, payload)
        }

        // Extra settings stores (EQ, loudness, automix, direct/USB output).
        extraStores().forEach { (name, store) ->
            store.data.first().asMap().forEach { (prefKey, value) ->
                if (!isSyncableSetting(prefKey.name)) return@forEach
                val payload = value.toJsonElement() ?: return@forEach
                add("setting_$name", prefKey.name, payload)
            }
        }

        val allPlaylists = playlistDao.getAll()
        val likedEntities = allPlaylists.filter {
            it.mode == com.lastwave.app.data.playlist.LIKED_SONGS_MODE
        }
        // Publish only ONE canonical Liked Songs row, and only when it actually
        // has tracks. Duplicate/empty liked rows (e.g. a fresh secondary device)
        // used to sync to Hub and blank/duplicate Liked Songs everywhere.
        val canonicalLiked = likedEntities.maxByOrNull { it.tracksJson.length }
        if (!loggedLikedPlaylist) {
            val liked = canonicalLiked
            if (liked == null) {
                android.util.Log.w("OnyxSync", "No Liked Songs playlist in local DB")
            } else {
                android.util.Log.i(
                    "OnyxSync",
                    "Liked playlist ${liked.id}: ${liked.tracksJson.length} chars, " +
                        "${liked.tracksJson.count { it == '{' }} track objects",
                )
            }
            loggedLikedPlaylist = true
        }
        allPlaylists.forEach { playlist ->
            val isLiked = playlist.mode == com.lastwave.app.data.playlist.LIKED_SONGS_MODE
            if (isLiked && playlist.id != canonicalLiked?.id) return@forEach
            // Preserve the local Liked Songs order in the Hub document. Order-
            // insensitive convergence is handled by [hashPayload] above; sorting
            // the payload itself made every device that adopted the Hub copy show
            // Liked Songs alphabetically.
            val payloadTracksJson = playlist.tracksJson
            if (isLiked && (payloadTracksJson == "[]" || payloadTracksJson.length <= 2)) return@forEach
            val key = "playlist/${playlist.id}"
            val fingerprint = buildString {
                append(playlist.title).append('|')
                append(playlist.subtitle).append('|')
                append(playlist.mode).append('|')
                append(payloadTracksJson.length).append('|')
                append(payloadTracksJson.hashCode()).append('|')
                append(playlist.createdAtMillis).append('|')
                append(playlist.discoverSignature.orEmpty()).append('|')
                append(playlist.customCoverUri.orEmpty()).append('|')
                append(playlist.isPinned)
            }
            val cached = playlistDocCache[playlist.id]
            if (cached != null && cached.fingerprint == fingerprint) {
                out[key] = cached.localDoc
                return@forEach
            }
            add(
                "playlist",
                playlist.id.toString(),
                buildJsonObject {
                    put("id", playlist.id)
                    put("title", playlist.title)
                    put("subtitle", playlist.subtitle)
                    put("mode", playlist.mode)
                    put("tracksJson", payloadTracksJson)
                    put("createdAtMillis", playlist.createdAtMillis)
                    put("discoverSignature", playlist.discoverSignature ?: "")
                    put("customCoverUri", playlist.customCoverUri ?: "")
                    put("isPinned", playlist.isPinned)
                },
            )
            out[key]?.let { playlistDocCache[playlist.id] = CachedPlaylistDoc(fingerprint, it) }
        }

        exclusionDao.getAll().forEach { exclusion ->
            add(
                "exclusion",
                exclusion.trackKey,
                buildJsonObject {
                    put("trackKey", exclusion.trackKey)
                    put("excludedAtMillis", exclusion.excludedAtMillis)
                    put("trackName", exclusion.trackName)
                    put("artistName", exclusion.artistName)
                },
            )
        }

        statsDao.getAll().forEach { stat ->
            add(
                "stat",
                stat.trackKey,
                buildJsonObject {
                    put("trackKey", stat.trackKey)
                    put("title", stat.title)
                    put("artist", stat.artist)
                    put("videoId", stat.videoId ?: "")
                    put("artworkUrl", stat.artworkUrl ?: "")
                    put("totalPlayTimeMs", stat.totalPlayTimeMs)
                    put("playCount", stat.playCount)
                    put("skipCount", stat.skipCount)
                    put("lastPlayedAtMillis", stat.lastPlayedAtMillis)
                },
            )
        }

        downloadDao.getAllList().forEach { download ->
            val sha = blobMap[download.trackKey]
            if (sha.isNullOrBlank()) return@forEach
            add(
                "download",
                download.trackKey,
                buildJsonObject {
                    put("trackKey", download.trackKey)
                    put("title", download.title)
                    put("artist", download.artist)
                    put("album", download.album)
                    put("artworkUrl", download.artworkUrl ?: "")
                    put("blobSha", sha)
                    put("filename", File(download.filePath).name)
                    put("formatBadge", download.formatBadge)
                    put("durationMs", download.durationMs)
                    put("bitrateKbps", download.bitrateKbps ?: 0)
                    put("isLossless", download.isLossless)
                    put("hasLyrics", download.hasLyrics)
                    put("syncedLyrics", download.syncedLyrics ?: "")
                    put("plainLyrics", download.plainLyrics ?: "")
                    put("downloadedAtMillis", download.downloadedAtMillis)
                },
            )
        }

        out
    }

    private suspend fun applyRemote(state: OnyxAccountState, doc: OnyxDocDto) {
        if (doc.payload == null) return
        when {
            doc.collection == "playlist" -> applyPlaylist(doc)
            doc.collection == "exclusion" -> applyExclusion(doc)
            doc.collection == "stat" -> applyStat(doc)
            doc.collection == "download" -> applyDownload(doc)
            doc.collection == "setting" -> applySetting(dataStore, doc.id, doc.payload)
            doc.collection.startsWith("setting_") -> {
                val store = extraStores()[doc.collection.removePrefix("setting_")] ?: return
                applySetting(store, doc.id, doc.payload)
            }
        }
    }

    private suspend fun applyPlaylist(doc: OnyxDocDto) {
        val id = doc.id.toLongOrNull() ?: return
        val existing = playlistDao.getById(id)
        if (doc.deleted) {
            // Never delete the Liked Songs row from a remote tombstone.
            if (existing?.mode == com.lastwave.app.data.playlist.LIKED_SONGS_MODE) return
            playlistDao.deleteById(id)
            playlistRepository.notifyExternalPlaylistChange()
            return
        }
        val obj = doc.payload?.jsonObject ?: return
        val mode = obj.string("mode").ifBlank { "custom" }
        val incomingTracksJson = obj.string("tracksJson").ifBlank { "[]" }
        if (mode == com.lastwave.app.data.playlist.LIKED_SONGS_MODE) {
            applyRemoteLikedPlaylist(id, obj, incomingTracksJson, existing)
            return
        }
        playlistDao.upsert(
            SavedPlaylistEntity(
                id = id,
                title = obj.string("title"),
                subtitle = obj.string("subtitle"),
                mode = mode,
                tracksJson = incomingTracksJson,
                createdAtMillis = obj.long("createdAtMillis"),
                discoverSignature = obj.string("discoverSignature").ifBlank { null },
                customCoverUri = obj.string("customCoverUri").ifBlank { null },
                isPinned = obj.boolean("isPinned"),
            ),
        )
        playlistRepository.notifyExternalPlaylistChange()
    }

    /**
     * Liked Songs from another device are merged additively into the single
     * canonical local liked row. An empty snapshot (a fresh install or a second
     * device that never liked anything) is ignored, a remote row with a
     * different id never creates a duplicate liked list, and local likes are
     * never replaced by a shorter remote list. Explicit unlikes made here are
     * still persisted locally and pushed (the canonical payload is sorted, so
     * devices converge without push/pull loops).
     */
    private suspend fun applyRemoteLikedPlaylist(
        id: Long,
        obj: JsonObject,
        incomingTracksJson: String,
        existing: SavedPlaylistEntity?,
    ) {
        val incomingStored = parseStoredTracks(incomingTracksJson)
        if (incomingStored == null || incomingStored.isEmpty()) {
            // Ignore blank liked snapshots entirely; also drop a local empty
            // duplicate row with this id if one was created by an older build.
            if (existing != null && existing.tracksJson.length <= 2) {
                playlistDao.deleteById(id)
                playlistRepository.notifyExternalPlaylistChange()
            }
            return
        }
        val incoming = incomingStored.map { it.toGenerated() }
        val likedRows = playlistDao.getAll().filter {
            it.mode == com.lastwave.app.data.playlist.LIKED_SONGS_MODE
        }
        val canonicalLocal = likedRows.maxByOrNull { it.tracksJson.length } ?: existing
        if (canonicalLocal == null) {
            // No liked list on this device yet: adopt the remote one.
            playlistDao.upsert(
                SavedPlaylistEntity(
                    id = id,
                    title = obj.string("title").ifBlank { "Liked Songs" },
                    subtitle = obj.string("subtitle").ifBlank { "Songs you like in Onyx Music" },
                    mode = com.lastwave.app.data.playlist.LIKED_SONGS_MODE,
                    // Adopt the sender's order verbatim (the canonical sort is
                    // only for equality hashing, never for the stored playlist).
                    tracksJson = incomingTracksJson,
                    createdAtMillis = obj.long("createdAtMillis").takeIf { it > 0L } ?: System.currentTimeMillis(),
                    discoverSignature = null,
                    customCoverUri = obj.string("customCoverUri").ifBlank { null },
                    isPinned = true,
                ),
            )
            playlistRepository.notifyExternalPlaylistChange()
            return
        }
        val localTracks = parseStoredTracks(canonicalLocal.tracksJson).orEmpty().map { it.toGenerated() }
        val existingMarkers = localTracks.flatMapTo(HashSet(localTracks.size * 4 + 16)) { it.likedMarkers() }
        val additions = incoming.filter { track ->
            track.likedMarkers().none { it in existingMarkers }
        }
        if (additions.isNotEmpty()) {
            val merged = (localTracks + additions).distinctSongs().map { it.toStored() }
            val encoded = onyxPlaylistJson.encodeToString(merged)
            if (playlistDao.updateTracksIfUnchanged(canonicalLocal.id, canonicalLocal.tracksJson, encoded) == 0) {
                // Row changed under us (user tap/import). Retry once from fresh state.
                val fresh = playlistDao.getById(canonicalLocal.id)
                if (fresh != null) {
                    val freshTracks = parseStoredTracks(fresh.tracksJson).orEmpty().map { it.toGenerated() }
                    val freshMarkers = freshTracks.flatMapTo(HashSet(freshTracks.size * 4 + 16)) { it.likedMarkers() }
                    val more = incoming.filter { track -> track.likedMarkers().none { it in freshMarkers } }
                    if (more.isNotEmpty()) {
                        val mergedAgain = (freshTracks + more).distinctSongs().map { it.toStored() }
                        playlistDao.updateTracksIfUnchanged(
                            fresh.id,
                            fresh.tracksJson,
                            onyxPlaylistJson.encodeToString(mergedAgain),
                        )
                    }
                }
            }
        }
        // Remove empty duplicate liked rows and any duplicate row carrying the
        // remote id so the canonical row is the only liked list on this device.
        for (row in likedRows) {
            if (row.id != canonicalLocal.id && (row.id == id || row.tracksJson.length <= 2)) {
                playlistDao.deleteById(row.id)
            }
        }
        playlistRepository.notifyExternalPlaylistChange()
    }

    private suspend fun applyExclusion(doc: OnyxDocDto) {
        if (doc.deleted) {
            exclusionDao.delete(doc.id)
            return
        }
        val obj = doc.payload?.jsonObject ?: return
        exclusionDao.upsert(
            RecommendationExclusionEntity(
                trackKey = obj.string("trackKey").ifBlank { doc.id },
                excludedAtMillis = obj.long("excludedAtMillis"),
                trackName = obj.string("trackName"),
                artistName = obj.string("artistName"),
            ),
        )
    }

    private suspend fun applyStat(doc: OnyxDocDto) {
        if (doc.deleted) return
        val obj = doc.payload?.jsonObject ?: return
        statsDao.upsert(
            SongPlayStatsEntity(
                trackKey = obj.string("trackKey").ifBlank { doc.id },
                title = obj.string("title"),
                artist = obj.string("artist"),
                videoId = obj.string("videoId").ifBlank { null },
                artworkUrl = obj.string("artworkUrl").ifBlank { null },
                totalPlayTimeMs = obj.long("totalPlayTimeMs"),
                playCount = obj.int("playCount"),
                skipCount = obj.int("skipCount"),
                lastPlayedAtMillis = obj.long("lastPlayedAtMillis"),
            ),
        )
    }

    private suspend fun applyDownload(doc: OnyxDocDto) {
        if (doc.deleted) return
        val obj = doc.payload?.jsonObject ?: return
        val sha = obj.string("blobSha")
        if (sha.isBlank()) return
        val trackKey = obj.string("trackKey").ifBlank { doc.id }
        val existing = downloadDao.findByTrackKey(trackKey)
        val existingFile = existing?.filePath?.let { File(it) }
        if (existing != null && existingFile != null && existingFile.isFile) {
            blobMap[trackKey] = sha
            return
        }
        pendingDownloads[trackKey] = RemoteDownload(
            trackKey = trackKey,
            title = obj.string("title"),
            artist = obj.string("artist"),
            album = obj.string("album"),
            artworkUrl = obj.string("artworkUrl").ifBlank { null },
            sha256 = sha,
            filename = obj.string("filename"),
            contentType = "application/octet-stream",
            formatBadge = obj.string("formatBadge").ifBlank { "AUDIO" },
            durationMs = obj.long("durationMs"),
            bitrateKbps = obj.int("bitrateKbps").takeIf { it > 0 },
            isLossless = obj.boolean("isLossless"),
            hasLyrics = obj.boolean("hasLyrics"),
            syncedLyrics = obj.string("syncedLyrics").ifBlank { null },
            plainLyrics = obj.string("plainLyrics").ifBlank { null },
            downloadedAtMillis = obj.long("downloadedAtMillis"),
        )
        _status.update { it.copy(pendingUploads = pendingDownloads.size) }
        downloadSignal.trySend(Unit)
    }

    private suspend fun applySetting(
        store: DataStore<Preferences>,
        name: String,
        payload: JsonElement,
    ) {
        if (!isSyncableSetting(name)) return
        store.edit { prefs ->
            val existing = prefs.asMap().entries.firstOrNull { it.key.name == name }?.value
            when (payload) {
                is JsonNull -> removePreference(prefs, name)
                is JsonArray -> {
                    prefs[stringSetPreferencesKey(name)] = payload
                        .mapNotNull { it.jsonPrimitive.contentOrNull }
                        .toSet()
                }
                is JsonPrimitive -> when {
                    existing is Boolean -> prefs[booleanPreferencesKey(name)] = payload.booleanOrNull ?: false
                    existing is Int -> payload.intOrNull?.let { prefs[intPreferencesKey(name)] = it }
                    existing is Long -> payload.longOrNull?.let { prefs[longPreferencesKey(name)] = it }
                    existing is Float -> payload.floatOrNull?.let { prefs[floatPreferencesKey(name)] = it }
                    existing is String -> prefs[stringPreferencesKey(name)] = payload.content
                    payload.isString -> prefs[stringPreferencesKey(name)] = payload.content
                    payload.booleanOrNull != null -> prefs[booleanPreferencesKey(name)] = payload.booleanOrNull!!
                    payload.intOrNull != null -> prefs[intPreferencesKey(name)] = payload.intOrNull!!
                    payload.longOrNull != null -> prefs[longPreferencesKey(name)] = payload.longOrNull!!
                    payload.floatOrNull != null -> prefs[floatPreferencesKey(name)] = payload.floatOrNull!!
                }
                else -> Unit
            }
        }
    }

    private fun removePreference(prefs: androidx.datastore.preferences.core.MutablePreferences, name: String) {
        prefs.remove(stringPreferencesKey(name))
        prefs.remove(booleanPreferencesKey(name))
        prefs.remove(intPreferencesKey(name))
        prefs.remove(longPreferencesKey(name))
        prefs.remove(floatPreferencesKey(name))
        prefs.remove(stringSetPreferencesKey(name))
    }

    private suspend fun flushRemoteDownloads(state: OnyxAccountState) {
        if (pendingDownloads.isEmpty()) return
        if (state.wifiOnly && !isOnWifi()) {
            _status.update { it.copy(message = "Waiting for Wi-Fi to download music") }
            return
        }
        val audioDir = File(context.filesDir, "onyx_sync_audio").apply { mkdirs() }
        val items = pendingDownloads.values.toList()
        for (item in items) {
            if (!currentCoroutineContext().isActive) return
            _status.update { it.copy(syncing = true, message = "Downloading ${item.title}…") }
            val extension = item.filename.substringAfterLast('.', "audio").take(8)
            val safeTitle = item.title.replace(Regex("[^A-Za-z0-9 ._-]"), "_").take(80).ifBlank { "audio" }
            val destination = File(audioDir, "${item.sha256.take(12)}-$safeTitle.$extension")
            if (!destination.isFile) {
                api.downloadBlob(state.baseUrl, state.token, item.sha256, destination)
            }
            val existing = downloadDao.findByTrackKey(item.trackKey)
            downloadDao.insert(
                DownloadedTrackEntity(
                    id = existing?.id ?: 0L,
                    trackKey = item.trackKey,
                    title = item.title,
                    artist = item.artist,
                    album = item.album,
                    artworkUrl = item.artworkUrl,
                    filePath = destination.absolutePath,
                    fileSizeBytes = destination.length(),
                    formatBadge = item.formatBadge,
                    durationMs = item.durationMs,
                    bitrateKbps = item.bitrateKbps,
                    isLossless = item.isLossless,
                    hasLyrics = item.hasLyrics,
                    syncedLyrics = item.syncedLyrics,
                    plainLyrics = item.plainLyrics,
                    downloadedAtMillis = item.downloadedAtMillis.takeIf { it > 0 }
                        ?: System.currentTimeMillis(),
                ),
            )
            blobMap[item.trackKey] = item.sha256
            pendingDownloads.remove(item.trackKey)
            persistState()
            _status.update {
                it.copy(
                    syncing = false,
                    pendingUploads = pendingDownloads.size,
                    message = "Downloaded ${item.title}",
                )
            }
        }
    }

    private suspend fun uploadPendingAudio(state: OnyxAccountState) {
        if (!state.syncMusic) return
        if (state.wifiOnly && !isOnWifi()) {
            _status.update { it.copy(message = "Music uploads wait for Wi-Fi") }
            return
        }
        val downloads = downloadDao.getAllList()
        var uploaded = 0
        var bytes = 0L
        for (download in downloads) {
            if (!currentCoroutineContext().isActive) return
            if (blobMap.containsKey(download.trackKey)) continue
            val source = uploadSource(download) ?: continue
            val file = source.file
            if (!file.isFile || file.length() <= 0) {
                source.cleanup()
                continue
            }
            _status.update { it.copy(syncing = true, message = "Uploading ${download.title}…") }
            val sha = sha256(file)
            val init = api.blobInit(
                baseUrl = state.baseUrl,
                token = state.token,
                request = OnyxBlobInitRequest(
                    sha256 = sha,
                    size = file.length(),
                    contentType = "application/octet-stream",
                    filename = file.name,
                ),
            )
            if (!init.exists) {
                val uploadId = init.uploadId ?: continue
                api.uploadBlob(
                    baseUrl = state.baseUrl,
                    token = state.token,
                    uploadId = uploadId,
                    file = file,
                    contentType = "application/octet-stream",
                )
            }
            source.cleanup()
            blobMap[download.trackKey] = sha
            uploaded++
            bytes += file.length()
            persistState()
            _status.update {
                it.copy(
                    uploadedFiles = it.uploadedFiles + 1,
                    uploadedBytes = it.uploadedBytes + file.length(),
                    message = "Uploaded ${download.title}",
                )
            }
        }
        if (uploaded > 0) {
            _status.update {
                it.copy(syncing = false, message = "Uploaded $uploaded music file(s), ${bytes / 1024 / 1024} MB")
            }
            pushOnce(state)
        } else {
            _status.update { it.copy(syncing = false) }
        }
    }

    private fun uploadSource(download: DownloadedTrackEntity): UploadSource? {
        val path = download.filePath
        if (!path.startsWith("content://")) {
            return UploadSource(File(path)) {}
        }
        val temp = File(context.cacheDir, "onyx_upload_${download.trackKey.hashCode()}.tmp")
        return runCatching {
            val uri = android.net.Uri.parse(path)
            val input = context.contentResolver.openInputStream(uri)
                ?: return@runCatching null
            input.use { source -> temp.outputStream().use { source.copyTo(it) } }
            if (temp.length() <= 0) {
                temp.delete()
                null
            } else {
                UploadSource(temp) { temp.delete() }
            }
        }.getOrNull()
    }

    private suspend fun persistState() {
        runCatching {
            accountStore.setDocState(json.encodeToString(meta.toMap()))
            accountStore.setBlobMap(json.encodeToString(blobMap.toMap()))
        }
    }

    private fun setError(error: Throwable) {
        // Only a transport failure means the cached URL may be wrong (LAN
        // dropped / remote address needed). HTTP responses (4xx/5xx) prove the
        // URL works; clearing the cache there made every error re-probe LAN
        // candidates from cellular.
        if (error is java.io.IOException) verifiedUrl = null
        // A 401 means the Hub no longer recognizes this device (for example
        // after its database was reset). Do not leave the user staring at a
        // dead account card: drop the stale session so the Pair this phone
        // screen appears. Pairing is the only required setup step.
        if (error is OnyxHubException && error.statusCode == 401) {
            _status.update {
                it.copy(
                    running = false,
                    syncing = false,
                    lastError = "This phone needs to be paired again",
                    message = "Open Onyx Account & Sync and tap Quick pair",
                )
            }
            if (!reauthStarted) {
                reauthStarted = true
                scope.launch {
                    runCatching { accountStore.clearSession() }
                    activeState = null
                    _status.value = OnyxSyncStatus(
                        running = false,
                        message = "Pair this phone to reconnect",
                    )
                    reauthStarted = false
                }
            }
            return
        }
        val message = error.message?.takeIf { it.isNotBlank() } ?: "Onyx Hub is unreachable"
        _status.update {
            it.copy(
                running = false,
                syncing = false,
                lastError = message,
                message = "Will retry automatically",
            )
        }
    }

    private fun isOnWifi(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun extraStores(): Map<String, DataStore<Preferences>> = mapOf(
        "autoeq" to context.autoEqDataStore,
        "loudness" to context.loudnessDataStore,
        "automix" to context.autoMixDataStore,
        "internal" to context.internalDirectDataStore,
        "usb" to context.usbExclusiveDataStore,
    )

    private fun Any?.toJsonElement(): JsonElement? = when (this) {
        is String -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is Int -> JsonPrimitive(this)
        is Long -> JsonPrimitive(this)
        is Float -> JsonPrimitive(this)
        is Double -> JsonPrimitive(this)
        is Set<*> -> JsonArray(mapNotNull { it as? String }.map(::JsonPrimitive))
        else -> null
    }

    private fun isSyncableSetting(name: String): Boolean {
        if (name.isBlank()) return false
        if (name.startsWith("onyx_")) return false
        if (name in blockedSettingKeys) return false
        if (name.startsWith("lw_lyrics_offset_")) return false
        val lower = name.lowercase()
        if (lower.contains("auth") && !lower.contains("autohide")) return false
        return blockedSettingParts.none { lower.contains(it) }
    }

    private companion object {
        const val VERIFY_WINDOW_MS = 5 * 60_000L
private const val RESOLVE_FAILURE_BACKOFF_MS = 20_000L

        val blockedSettingKeys = setOf(
            "state",
            "enabled",
            "auto_per_device",
            "device_labels",
            "device_profiles",
            "force_software_volume",
            "internal_direct_enabled",
            "usb_exclusive_enabled",
            "lw_guest_mode",
            "lw_download_tree_uri",
            "lw_app_volume",
            "lw_app_volume_cast_fix_done",
            "lw_storage_cache_last_clear_at",
            "lw_storage_cache_last_clear_freed_bytes",
            "lw_scrobbler_history_reset",
            "lw_now_playing",
            "ytm_last_sync_at",
            "ytm_playlist_mappings",
            "ytm_library_playlist_cache",
            "yt_liked_songs_journal_v1",
            "lw_clarity_preset",
            "lw_playback_mode",
            "lw_mini_pos_x",
            "lw_mini_pos_y",
            "lw_ignored_update_version",
        )
        val blockedSettingParts = listOf(
            "token",
            "cookie",
            "secret",
            "session",
            "apikey",
            "api_key",
            "password",
            "credential",
            "sp_dc",
            "oauth",
            "authorization",
            "device_id",
        )
    }
}

private fun JsonObject.string(name: String): String =
    this[name]?.jsonPrimitive?.contentOrNull.orEmpty()

private fun JsonObject.long(name: String): Long =
    this[name]?.jsonPrimitive?.longOrNull ?: 0L

private fun JsonObject.int(name: String): Int =
    this[name]?.jsonPrimitive?.intOrNull ?: 0

private fun JsonObject.boolean(name: String): Boolean =
    this[name]?.jsonPrimitive?.booleanOrNull ?: false

/**
 * Stable JSON text independent of map insertion order. The Hub canonicalizes
 * payloads before storing/comparing them; hashing Kotlin's raw `toString()`
 * meant field order (and `\u0026` escaping) could make identical data look
 * changed and trigger repeat 1 MB playlist uploads.
 */
private fun canonicalJson(element: JsonElement): String = when (element) {
    is JsonObject -> element.entries
        .sortedBy { it.key }
        .joinToString(prefix = "{", postfix = "}", separator = ",") { (key, value) ->
            JsonPrimitive(key).toString() + ":" + canonicalJson(value)
        }
    is JsonArray -> element.joinToString(prefix = "[", postfix = "]", separator = ",") { canonicalJson(it) }
    else -> element.toString()
}
