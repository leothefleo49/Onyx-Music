package com.lastwave.app.data.scrobble

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.Immutable
import com.lastwave.app.data.local.ScrobblerPreferences
import com.lastwave.app.data.local.SessionPreferences
import com.lastwave.app.data.local.awaitLoadedSession
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.spotify.SpotifyAuthRepository
import com.lastwave.app.data.spotify.SpotifyPreferences
import com.lastwave.app.data.ytmusic.YtMusicAuthManager
import com.lastwave.app.data.repository.HomeRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Immutable
data class HistorySyncProgress(
    val isRunning: Boolean = false,
    val sourceName: String = "",
    val fetchedCount: Int = 0,
    val importedCount: Int = 0,
    val skippedCount: Int = 0,
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val statusText: String? = null,
    val lastError: String? = null,
    val lastCompletedSummary: String? = null,
)

/**
 * Application-scoped multi-platform history sync & import coordinator.
 *
 * Runs inside [externalScope] so navigating away from Settings or Stats never
 * interrupts a large Last.fm / ListenBrainz / YouTube Music / Spotify / Takeout
 * sync, and commits batches incrementally into [OnyxScrobbleDatabase] so newly
 * imported plays appear live in Stats immediately.
 */
@Singleton
class UniversalHistorySyncManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val homeRepository: HomeRepository,
    private val scrobbleSyncEngine: ScrobbleSyncEngine,
    private val listenBrainzApi: ListenBrainzApi,
    private val innerTubeMusicApi: InnerTubeMusicApi,
    private val ytAuth: YtMusicAuthManager,
    private val spotifyAuth: SpotifyAuthRepository,
    private val spotifyPreferences: SpotifyPreferences,
    private val okHttpClient: OkHttpClient,
    private val sessionPreferences: SessionPreferences,
    private val scrobblerPreferences: ScrobblerPreferences,
    private val songPlayStatsDao: com.lastwave.app.data.local.db.SongPlayStatsDao,
    private val googleDriveStreamImporter: GoogleDriveStreamImporter,
    private val externalScope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val _progress = MutableStateFlow(HistorySyncProgress())
    val progress: StateFlow<HistorySyncProgress> = _progress.asStateFlow()

    @Volatile private var activeJob: Job? = null
    @Volatile private var activeJobIsFileImport: Boolean = false
    private val pendingImportLock = Any()
    private val pendingImportQueue = ArrayDeque<Pair<Uri, String?>>()
    private val autoSyncStarted = AtomicBoolean(false)
    private val videoReclassifyTriggered = AtomicBoolean(false)
    private val lastAutoSyncAtMs = AtomicLong(0L)
    private val spotifyHistoryBackoffUntilMs = AtomicLong(0L)
private val spotifyHistoryRateLimitStrikes = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * One-time upgrade pass (gated by SharedPreferences) that:
     *  1. Moves previously-imported non-music YouTube videos out of Music stats into the
     *     dedicated Videos tab without overwriting future manual user overrides.
     *  2. Runs a safe 1-to-1 origin-aware deduplication pass so any duplicate rows accrued
     *     under older versions are cleaned up automatically while preserving all real replays.
     */
    fun ensureYouTubeVideoReclassificationOnce() {
        if (!videoReclassifyTriggered.compareAndSet(false, true)) return
        externalScope.launch(Dispatchers.IO) {
            runCatching {
                val prefs = context.getSharedPreferences("onyx_scrobble_migrations", Context.MODE_PRIVATE)
                if (!prefs.getBoolean("yt_video_reclassify_v132_done", false)) {
                    val moved = scrobbleSyncEngine.reclassifyYouTubeVideoCategories()
                    prefs.edit().putBoolean("yt_video_reclassify_v132_done", true).apply()
                    if (moved > 0) {
                        Log.i(TAG, "Auto-moved $moved non-music YouTube videos out of Music into Videos tab")
                    }
                }
                if (!prefs.getBoolean("scrobble_dedup_v136_done", false)) {
                    val removed = scrobbleSyncEngine.deduplicateDatabase(DedupScope.ALL_SAFE_OVERLAPS)
                    prefs.edit().putBoolean("scrobble_dedup_v136_done", true).apply()
                    if (removed > 0) {
                        Log.i(TAG, "Post-upgrade v1.3.6 auto-dedup cleaned $removed duplicate plays")
                    }
                }
            }
        }
    }

    private fun showCompletionToast(message: String) {
        if (message.isBlank()) return
        mainHandler.post {
            runCatching {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Starts lightweight automatic background history sync (Spotify recently-played
     * + YouTube Music history) every 15 minutes while foregrounded, keeping Stats
     * continuously up to date without manual taps.
     */
    fun startAutoSync() {
        ensureYouTubeVideoReclassificationOnce()
        if (!autoSyncStarted.compareAndSet(false, true)) return
        externalScope.launch(Dispatchers.IO) {
            delay(8_000L)
            while (true) {
                runCatching { runAutoSyncOnce() }
                delay(AUTO_SYNC_INTERVAL_MS)
            }
        }
    }

    suspend fun runAutoSyncOnce(force: Boolean = false) {
        if (activeJob?.isActive == true) return
        val settings = runCatching { scrobblerPreferences.settings.first() }.getOrNull() ?: return
        if (!force && !settings.autoSyncHistoryEnabled) return
        // Background polling of Spotify's REST endpoint just produced a 429
        // every 15 minutes with the screen off; only auto-poll interactively.
        if (!force && !com.lastwave.app.util.AppVisibility.isForeground) return
        val now = System.currentTimeMillis()
        if (!force && now - lastAutoSyncAtMs.get() < AUTO_SYNC_MIN_GAP_MS) return
        lastAutoSyncAtMs.set(now)

        // Only auto-sync Spotify recent API (exact ISO timestamps). YouTube Music's
        // FEmusic_history endpoint lacks exact timestamps (returns coarse day/week buckets),
        // so auto-polling it in the background caused duplicate scrobbles; keep YT Music
        // history sync manual / Google Takeout-driven instead.
        if (spotifyPreferences.isConnected.first()) {
            runCatching { syncSpotifyRecentInternal(silent = true) }
        }
    }

    suspend fun previewDuplicates(scope: DedupScope = DedupScope.ALL_SAFE_OVERLAPS): DedupPlan =
        scrobbleSyncEngine.previewDeduplication(scope = scope)

    fun deduplicateHistory(scope: DedupScope = DedupScope.ALL_SAFE_OVERLAPS) {
        startSyncJob("Deduplicate") {
            _progress.value = HistorySyncProgress(
                isRunning = true,
                sourceName = "Cleanup",
                statusText = "Scanning & cleaning duplicate plays (${scope.title})…",
            )
            val removed = scrobbleSyncEngine.deduplicateDatabase(scope = scope)
            val summary = if (removed > 0) {
                "Cleaned up $removed duplicate plays — 0 remaining (real replays kept)"
            } else {
                "History is already clean — 0 duplicates found!"
            }
            _progress.update {
                it.copy(
                    isRunning = false,
                    statusText = summary,
                    lastCompletedSummary = summary,
                    lastError = null,
                )
            }
            showCompletionToast(summary)
        }
    }

    /**
     * Danger Zone: permanently wipes all local listening history (`scrobble_events` +
     * `song_play_stats` + recent sync cursors) while preserving connected accounts,
     * playlists, liked songs, downloads, settings, and auto-edit rules.
     * Optionally starts a clean all-time Last.fm pull immediately afterward.
     */
    fun resetAllListeningHistory(resyncLastFmAfter: Boolean = false) {
        startSyncJob("Reset History") {
            _progress.value = HistorySyncProgress(
                isRunning = true,
                sourceName = "Reset History",
                statusText = "Clearing local listening history…",
            )
            scrobbleSyncEngine.clearAllScrobbles()
            runCatching { songPlayStatsDao.clearAll() }
            runCatching { spotifyPreferences.saveLastHistorySyncAfterMs(0L) }
            runCatching { scrobblerPreferences.setLastLovedSyncAt(0L) }

            if (resyncLastFmAfter) {
                _progress.update {
                    it.copy(
                        sourceName = "Last.fm",
                        statusText = "History cleared — pulling full all-time Last.fm history…",
                    )
                }
                runLastFmFullHistorySyncInternal()
            } else {
                val summary = "Listening history reset to 0 plays. Ready for a clean Last.fm / Spotify / YouTube Takeout import."
                _progress.update {
                    it.copy(
                        isRunning = false,
                        fetchedCount = 0,
                        importedCount = 0,
                        skippedCount = 0,
                        statusText = summary,
                        lastCompletedSummary = summary,
                        lastError = null,
                    )
                }
                showCompletionToast("Listening history reset to 0 plays")
            }
        }
    }

    fun cancelActiveSync() {
        activeJob?.cancel()
        activeJob = null
        _progress.update {
            it.copy(
                isRunning = false,
                statusText = "Sync paused (${it.importedCount} plays saved so far)",
            )
        }
    }

    fun clearBanner() {
        _progress.update { it.copy(statusText = null, lastError = null, lastCompletedSummary = null) }
    }

    /**
     * Pulls the connected user's full Last.fm history across ALL pages (no 200-page
     * cap), using [com.lastwave.app.data.model.ArtistRef.displayName] and
     * [com.lastwave.app.data.model.AlbumRef.displayName], with retry/backoff on
     * transient errors and incremental Room batch commits.
     */
    fun syncLastFmFullHistory() {
        startSyncJob("Last.fm") {
            runLastFmFullHistorySyncInternal()
        }
    }

    private suspend fun runLastFmFullHistorySyncInternal() {
        val session = sessionPreferences.awaitLoadedSession()
        if (session.username.isBlank() || session.username.equals("Guest User", ignoreCase = true) || session.apiKey.isBlank()) {
            _progress.update {
                it.copy(
                    isRunning = false,
                    lastError = "Connect your Last.fm account in Settings first",
                    statusText = "Last.fm not connected",
                )
            }
            return
        }

        _progress.value = HistorySyncProgress(
            isRunning = true,
            sourceName = "Last.fm",
            statusText = "Connecting to Last.fm for ${session.username}…",
        )

        val importSession = scrobbleSyncEngine.openImportSession()
        var page = 1
        var totalPages = 1
        var totalExpectedScrobbles = 0L
        var totalFetched = 0
        var totalImported = 0
        var totalSkipped = 0
        val pendingBatch = mutableListOf<ScrobbleEventEntity>()
        var consecutiveFailures = 0

        while (page <= totalPages) {
            currentCoroutineContext().ensureActive()
            val result = homeRepository.fetchRecentTracks(
                page = page,
                limit = LASTFM_PAGE_SIZE,
                username = session.username,
                forceRefresh = true,
            )
            val data = result.getOrNull()
            if (data == null) {
                consecutiveFailures++
                if (consecutiveFailures >= MAX_PAGE_RETRIES) {
                    val errMsg = result.exceptionOrNull()?.message ?: "Last.fm paused after page $page"
                    if (pendingBatch.isNotEmpty()) {
                        val saved = importSession.commitBatch(pendingBatch, "Last.fm Sync")
                        totalImported += saved.events.size
                        totalSkipped += saved.skippedCount
                        pendingBatch.clear()
                    }
                    _progress.update {
                        it.copy(
                            isRunning = false,
                            fetchedCount = totalFetched,
                            importedCount = totalImported,
                            skippedCount = totalSkipped,
                            lastError = errMsg,
                            statusText = if (totalImported > 0) {
                                "Saved $totalImported plays before Last.fm rate-limited ($errMsg)"
                            } else {
                                "Last.fm sync failed: $errMsg"
                            },
                        )
                    }
                    return
                }
                val backoffMs = minOf(20_000L, 2_000L * consecutiveFailures * consecutiveFailures)
                _progress.update {
                    it.copy(statusText = "Last.fm busy on page $page — retrying in ${backoffMs / 1000}s…")
                }
                delay(backoffMs)
                continue
            }

            consecutiveFailures = 0
            totalPages = data.totalPages.coerceAtLeast(page)
            if (data.totalScrobbles > totalExpectedScrobbles) {
                totalExpectedScrobbles = data.totalScrobbles
            }
            if (data.tracks.isEmpty()) break

            data.tracks.filterNot { it.isNowPlaying }.forEach { track ->
                val seconds = track.date?.uts?.toLongOrNull() ?: return@forEach
                val cleanTitle = track.name.trim()
                val cleanArtist = track.artist.displayName.trim()
                val cleanAlbum = track.album.displayName.trim()
                if (cleanTitle.isBlank() || cleanArtist.isBlank()) return@forEach
                val tsMs = seconds * 1000L
                pendingBatch += ScrobbleEventEntity(
                    trackKey = normalizeScrobbleTrackKey(cleanArtist, cleanTitle),
                    title = cleanTitle,
                    artist = cleanArtist,
                    album = cleanAlbum,
                    artworkUrl = track.artworkUrl?.takeIf { it.isNotBlank() },
                    durationMs = 210_000L,
                    listenedMs = 210_000L,
                    startedAtMs = tsMs,
                    scrobbledAtMs = tsMs,
                    sourcePackage = "fm.last.android.sync",
                    sourceAppName = "Last.fm",
                    lastFmSyncStatus = ScrobbleSyncStatus.SYNCED,
                    listenBrainzSyncStatus = ScrobbleSyncStatus.SKIPPED,
                    mediaCategory = ScrobbleMediaCategory.MUSIC,
                )
                totalFetched++
            }

            // Commit every 2 pages (up to 400 tracks) using the indexed session so Stats
            // updates live and survives interruption without re-scanning SQLite on every page.
            if (pendingBatch.size >= COMMIT_BATCH_SIZE || page >= totalPages) {
                val saved = importSession.commitBatch(pendingBatch, "Last.fm Sync")
                totalImported += saved.events.size
                totalSkipped += saved.skippedCount
                pendingBatch.clear()
            }

            val totalHint = if (totalExpectedScrobbles > 0L) " / $totalExpectedScrobbles" else ""
            _progress.update {
                it.copy(
                    isRunning = true,
                    fetchedCount = totalFetched,
                    importedCount = totalImported,
                    skippedCount = totalSkipped,
                    currentPage = page,
                    totalPages = totalPages,
                    statusText = "Last.fm: $totalFetched$totalHint fetched · $totalImported new (page $page/$totalPages)",
                )
            }

            page++
            // Polite pacing keeps Last.fm under 5 req/sec so large libraries never trip error 29.
            delay(LASTFM_PAGE_DELAY_MS)
        }

        var autoCleaned = 0
        if (totalImported > 0) {
            _progress.update { it.copy(statusText = "Auto-cleaning duplicates after Last.fm sync…") }
            autoCleaned = runCatching {
                scrobbleSyncEngine.deduplicateDatabase(scope = DedupScope.ALL_SAFE_OVERLAPS)
            }.getOrDefault(0)
        }

        val cleanSuffix = if (autoCleaned > 0) " · auto-cleaned $autoCleaned duplicates" else ""
        val summary = if (totalImported > 0) {
            "Synced $totalImported all-time plays from Last.fm ($totalSkipped already saved)$cleanSuffix"
        } else if (totalFetched > 0) {
            "Last.fm is up to date ($totalFetched all-time plays checked)"
        } else {
            "No Last.fm history found for ${session.username}"
        }
        _progress.update {
            it.copy(
                isRunning = false,
                fetchedCount = totalFetched,
                importedCount = totalImported,
                skippedCount = totalSkipped,
                statusText = summary,
                lastCompletedSummary = summary,
                lastError = null,
            )
        }
        showCompletionToast(summary)
        // Enrich newly imported artists with genres in background.
        if (totalImported > 0) {
            externalScope.launch(Dispatchers.IO) {
                runCatching { scrobbleSyncEngine.backfillMissingGenres(maxArtists = 40) }
            }
        }
    }

    /**
     * Pulls full listen history from ListenBrainz for the configured user (or explicit username).
     */
    fun syncListenBrainzFullHistory(usernameOverride: String? = null) {
        startSyncJob("ListenBrainz") {
            val settings = runCatching { scrobblerPreferences.settings.first() }.getOrNull()
            val username = usernameOverride?.trim()?.takeIf { it.isNotBlank() }
                ?: settings?.listenBrainzUsername?.trim().orEmpty()
            if (username.isBlank()) {
                _progress.update {
                    it.copy(
                        isRunning = false,
                        lastError = "Connect your ListenBrainz token or enter a username first",
                        statusText = "ListenBrainz not connected",
                    )
                }
                return@startSyncJob
            }

            _progress.value = HistorySyncProgress(
                isRunning = true,
                sourceName = "ListenBrainz",
                statusText = "Fetching ListenBrainz listens for $username…",
            )

            var maxTs: Long? = null
            var page = 0
            var totalFetched = 0
            var totalImported = 0
            var totalSkipped = 0

            while (page < MAX_LB_PAGES) {
                currentCoroutineContext().ensureActive()
                page++
                val batchRes = listenBrainzApi.fetchUserListens(username, maxTs = maxTs, count = 100)
                val listens = batchRes.getOrElse { err ->
                    _progress.update {
                        it.copy(
                            isRunning = false,
                            lastError = err.message ?: "ListenBrainz request failed",
                            statusText = "ListenBrainz sync paused after $totalImported new plays",
                        )
                    }
                    return@startSyncJob
                }
                if (listens.isEmpty()) break

                val entities = listens.map { item ->
                    val tsMs = item.listenedAtSec * 1000L
                    ScrobbleEventEntity(
                        trackKey = normalizeScrobbleTrackKey(item.artist, item.title),
                        title = item.title,
                        artist = item.artist,
                        album = item.album,
                        durationMs = item.durationMs.takeIf { it > 0L } ?: 210_000L,
                        listenedMs = item.durationMs.takeIf { it > 0L } ?: 210_000L,
                        startedAtMs = tsMs,
                        scrobbledAtMs = tsMs,
                        sourcePackage = "org.listenbrainz.android",
                        sourceAppName = "ListenBrainz",
                        lastFmSyncStatus = ScrobbleSyncStatus.SYNCED,
                        listenBrainzSyncStatus = ScrobbleSyncStatus.SYNCED,
                        mediaCategory = ScrobbleMediaCategory.MUSIC,
                    )
                }
                totalFetched += entities.size
                val saved = scrobbleSyncEngine.importScrobbleEvents(entities, "ListenBrainz")
                totalImported += saved.events.size
                totalSkipped += saved.skippedCount

                _progress.update {
                    it.copy(
                        isRunning = true,
                        fetchedCount = totalFetched,
                        importedCount = totalImported,
                        skippedCount = totalSkipped,
                        currentPage = page,
                        statusText = "ListenBrainz: $totalFetched fetched · $totalImported new",
                    )
                }

                val oldestSec = listens.minOfOrNull { it.listenedAtSec } ?: break
                if (maxTs != null && oldestSec >= maxTs) break
                maxTs = oldestSec
                if (listens.size < 100) break
                delay(250L)
            }

            var autoCleaned = 0
            if (totalImported > 0) {
                _progress.update { it.copy(statusText = "Auto-cleaning duplicates after ListenBrainz sync…") }
                autoCleaned = runCatching {
                    scrobbleSyncEngine.deduplicateDatabase(scope = DedupScope.ALL_SAFE_OVERLAPS)
                }.getOrDefault(0)
            }
            val cleanSuffix = if (autoCleaned > 0) " · auto-cleaned $autoCleaned duplicates" else ""
            val summary = if (totalImported > 0) {
                "Synced $totalImported new plays from ListenBrainz$cleanSuffix"
            } else {
                "ListenBrainz is up to date ($totalFetched listens checked)"
            }
            _progress.update {
                it.copy(
                    isRunning = false,
                    statusText = summary,
                    lastCompletedSummary = summary,
                    lastError = null,
                )
            }
            showCompletionToast(summary)
            if (totalImported > 0) {
                externalScope.launch(Dispatchers.IO) {
                    runCatching { scrobbleSyncEngine.backfillMissingGenres(maxArtists = 35) }
                }
            }
        }
    }

    /**
     * Pulls recent Spotify plays automatically via `GET /v1/me/player/recently-played?limit=50`
     * with a persisted cursor so ongoing multi-device Spotify plays flow into Onyx Stats live.
     * (Spotify's API returns the last 50 plays; for lifetime history, import Spotify Extended
     * Streaming History ZIP/JSON via [importFromUri].)
     */
    fun syncSpotifyRecentHistory() {
        startSyncJob("Spotify") {
            if (!spotifyPreferences.isConnected.first()) {
                _progress.update {
                    it.copy(
                        isRunning = false,
                        lastError = "Connect Spotify in Settings first (or import your Spotify Extended History ZIP)",
                        statusText = "Spotify not connected",
                    )
                }
                return@startSyncJob
            }
            syncSpotifyRecentInternal(silent = false)
        }
    }

    private suspend fun syncSpotifyRecentInternal(silent: Boolean) {
        val nowMs = System.currentTimeMillis()
        if (silent && nowMs < spotifyHistoryBackoffUntilMs.get()) {
            return
        }
        if (!silent) {
            _progress.value = HistorySyncProgress(
                isRunning = true,
                sourceName = "Spotify",
                statusText = "Fetching recent Spotify listening history…",
            )
        }
        val token = spotifyAuth.getPersonalToken()
        if (token.isNullOrBlank()) {
            if (!silent) {
                _progress.update {
                    it.copy(
                        isRunning = false,
                        lastError = "Spotify session expired — reconnect in Settings → Spotify",
                        statusText = "Spotify auth expired",
                    )
                }
            }
            return
        }
        val clientToken = spotifyAuth.getClientToken()
        val afterCursor = spotifyPreferences.getLastHistorySyncAfterMs()
        val url = if (afterCursor > 0L) {
            "https://api.spotify.com/v1/me/player/recently-played?limit=50&after=$afterCursor"
        } else {
            "https://api.spotify.com/v1/me/player/recently-played?limit=50"
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
        if (!clientToken.isNullOrBlank()) {
            reqBuilder.header("client-token", clientToken)
        }
        val bodyText = okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == 429) {
                    val headerRetrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        ?.coerceIn(60L, 600L) ?: 180L
                    // Repeated 429s used to retry every 15 minutes forever. Escalate
                    // 5m -> 10m -> 20m ... capped at 6h, reset on success.
                    val strikes = spotifyHistoryRateLimitStrikes.incrementAndGet().coerceAtMost(8)
                    val escalatedSec = (300L shl (strikes - 1)).coerceAtMost(6 * 3600L)
                    val backoffSec = maxOf(headerRetrySec, escalatedSec)
                    spotifyHistoryBackoffUntilMs.set(System.currentTimeMillis() + backoffSec * 1000L)
                    Log.w(TAG, "Spotify recently-played rate-limited (HTTP 429) — backing off ${backoffSec}s")
                }
                if (!silent) {
                    val errText = if (resp.code == 429) {
                        "Spotify rate-limited briefly — please retry in a couple minutes (or import Spotify Extended History ZIP)"
                    } else {
                        "Spotify returned HTTP ${resp.code} — for full lifetime history, import Spotify Extended History ZIP"
                    }
                    _progress.update {
                        it.copy(
                            isRunning = false,
                            lastError = errText,
                            statusText = "Spotify history unavailable (HTTP ${resp.code})",
                        )
                    }
                    showCompletionToast("Spotify history unavailable (HTTP ${resp.code})")
                }
                return
            }
            spotifyHistoryRateLimitStrikes.set(0)
            resp.body?.string().orEmpty()
        }
        val root = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull() ?: return
        val items = root["items"] as? JsonArray ?: JsonArray(emptyList())
        var maxPlayedAtMs = afterCursor
        val events = items.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val trackObj = obj["track"] as? JsonObject ?: return@mapNotNull null
            val title = (trackObj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val artistsArr = trackObj["artists"] as? JsonArray
            val artist = artistsArr?.mapNotNull {
                (it as? JsonObject)?.get("name")?.let { n -> (n as? JsonPrimitive)?.contentOrNull?.trim() }
            }?.filter { it.isNotBlank() }?.joinToString(", ").orEmpty()
            if (title.isBlank() || artist.isBlank()) return@mapNotNull null
            val albumObj = trackObj["album"] as? JsonObject
            val album = (albumObj?.get("name") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val artUrl = (albumObj?.get("images") as? JsonArray)?.firstOrNull()
                ?.let { (it as? JsonObject)?.get("url") as? JsonPrimitive }?.contentOrNull
            val durMs = (trackObj["duration_ms"] as? JsonPrimitive)?.longOrNull ?: 210_000L
            val playedAtStr = (obj["played_at"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val playedAtMs = ScrobbleImportExport.parseIsoTimestampMs(playedAtStr) ?: return@mapNotNull null
            if (playedAtMs > maxPlayedAtMs) maxPlayedAtMs = playedAtMs
            val startedMs = (playedAtMs - durMs).coerceAtLeast(1L)
            ScrobbleEventEntity(
                trackKey = normalizeScrobbleTrackKey(artist, title),
                title = title,
                artist = artist,
                album = album,
                artworkUrl = artUrl,
                durationMs = durMs,
                listenedMs = durMs,
                startedAtMs = startedMs,
                scrobbledAtMs = startedMs,
                sourcePackage = "com.spotify.music.api",
                sourceAppName = "Spotify",
                lastFmSyncStatus = ScrobbleSyncStatus.SYNCED,
                listenBrainzSyncStatus = ScrobbleSyncStatus.SKIPPED,
                mediaCategory = ScrobbleMediaCategory.MUSIC,
            )
        }
        if (maxPlayedAtMs > afterCursor) {
            spotifyPreferences.saveLastHistorySyncAfterMs(maxPlayedAtMs)
        }
        val saved = scrobbleSyncEngine.importScrobbleEvents(events, "Spotify Live Sync")
        var autoCleaned = 0
        if (saved.events.isNotEmpty()) {
            if (!silent) {
                _progress.update { it.copy(statusText = "Auto-cleaning duplicates after Spotify sync…") }
            }
            autoCleaned = runCatching {
                scrobbleSyncEngine.deduplicateDatabase(scope = DedupScope.ALL_SAFE_OVERLAPS)
            }.getOrDefault(0)
        }
        if (!silent) {
            val cleanSuffix = if (autoCleaned > 0) " · auto-cleaned $autoCleaned duplicates" else ""
            val summary = if (saved.events.isNotEmpty()) {
                "Synced ${saved.events.size} new Spotify plays (${saved.skippedCount} already saved)$cleanSuffix"
            } else {
                "Spotify recent history is up to date (${events.size} checked). For lifetime history, import Spotify Extended History ZIP."
            }
            _progress.update {
                it.copy(
                    isRunning = false,
                    fetchedCount = events.size,
                    importedCount = saved.events.size,
                    skippedCount = saved.skippedCount,
                    statusText = summary,
                    lastCompletedSummary = summary,
                    lastError = null,
                )
            }
            showCompletionToast(summary)
        }
        if (saved.events.isNotEmpty()) {
            externalScope.launch(Dispatchers.IO) {
                runCatching { scrobbleSyncEngine.backfillMissingGenres(maxArtists = 25) }
            }
        }
    }

    /**
     * Pulls deep YouTube Music listening history directly across ALL continuation pages
     * of `FEmusic_history` using deterministic calendar-anchored shelf timestamps (never
     * duplicating on re-sync). For multi-year YouTube/YT Music history beyond InnerTube's
     * retention window, users can also drop Google Takeout `watch-history.json`/`.html`/`.zip`.
     */
    fun syncYouTubeMusicHistory() {
        startSyncJob("YouTube Music") {
            if (!ytAuth.connection.value.isConnected) {
                _progress.update {
                    it.copy(
                        isRunning = false,
                        lastError = "Connect YouTube Music in Settings first (or import Google Takeout ZIP/JSON/HTML)",
                        statusText = "YouTube Music not connected",
                    )
                }
                return@startSyncJob
            }
            syncYouTubeMusicInternal(maxPages = 25, silent = false)
        }
    }

    private suspend fun syncYouTubeMusicInternal(maxPages: Int, silent: Boolean) {
        if (!silent) {
            _progress.value = HistorySyncProgress(
                isRunning = true,
                sourceName = "YouTube Music",
                statusText = "Reading all available YouTube Music history pages…",
            )
        }
        val entries = innerTubeMusicApi.fetchFullListeningHistory(maxPages = maxPages) { page, count ->
            if (!silent) {
                _progress.update {
                    it.copy(
                        isRunning = true,
                        currentPage = page,
                        fetchedCount = count,
                        statusText = "YouTube Music: $count tracks read (page $page)…",
                    )
                }
            }
        }
        if (entries.isEmpty()) {
            if (!silent) {
                _progress.update {
                    it.copy(
                        isRunning = false,
                        statusText = "No YouTube Music history returned. For full all-time history, import Google Takeout ZIP/JSON/HTML.",
                    )
                }
            }
            return
        }
        val events = entries.mapNotNull { entry ->
            val item = entry.track
            val title = item.title.trim()
            val artist = item.artist.trim()
            if (title.isBlank() || artist.isBlank()) return@mapNotNull null
            val durMs = (item.durationSeconds?.takeIf { it > 0 }?.times(1000L)) ?: 210_000L
            // Deterministic anchor per date shelf + item index so re-syncing NEVER shifts timestamps
            // or creates duplicate rows!
            val anchoredTs = anchorTimestampForYtBucket(entry.bucketLabel, entry.indexInBucket)
            val category = MediaCategoryClassifier.classify(
                title = title,
                artist = artist,
                album = item.album.orEmpty(),
                sourcePackage = "com.google.android.apps.youtube.music",
                sourceAppName = "YouTube Music",
                durationMs = durMs,
            )
            ScrobbleEventEntity(
                trackKey = normalizeScrobbleTrackKey(artist, title),
                title = title,
                artist = artist,
                album = item.album.orEmpty(),
                artworkUrl = item.artworkUrl,
                durationMs = durMs,
                listenedMs = durMs,
                startedAtMs = anchoredTs,
                scrobbledAtMs = anchoredTs,
                sourcePackage = "com.google.android.apps.youtube.music.history",
                sourceAppName = "YouTube Music History",
                lastFmSyncStatus = ScrobbleSyncStatus.SYNCED,
                listenBrainzSyncStatus = ScrobbleSyncStatus.SKIPPED,
                mediaCategory = category,
            )
        }
        val saved = scrobbleSyncEngine.importScrobbleEvents(events, "YouTube Music")
        var autoCleaned = 0
        if (saved.events.isNotEmpty()) {
            if (!silent) {
                _progress.update { it.copy(statusText = "Auto-cleaning duplicates after YouTube Music sync…") }
            }
            autoCleaned = runCatching {
                scrobbleSyncEngine.deduplicateDatabase(scope = DedupScope.ALL_SAFE_OVERLAPS)
            }.getOrDefault(0)
        }
        if (!silent) {
            val cleanSuffix = if (autoCleaned > 0) " · auto-cleaned $autoCleaned duplicates" else ""
            val summary = "Synced ${saved.events.size} new YouTube Music plays (${saved.skippedCount} already saved)$cleanSuffix"
            _progress.update {
                it.copy(
                    isRunning = false,
                    fetchedCount = events.size,
                    importedCount = saved.events.size,
                    skippedCount = saved.skippedCount,
                    statusText = summary,
                    lastCompletedSummary = summary,
                    lastError = null,
                )
            }
            showCompletionToast(summary)
        }
        if (saved.events.isNotEmpty()) {
            externalScope.launch(Dispatchers.IO) {
                runCatching { scrobbleSyncEngine.backfillMissingGenres(maxArtists = 35) }
            }
        }
    }

    /**
     * Converts a YouTube Music `FEmusic_history` shelf header ("Today", "Yesterday",
     * "This week", "Last week", "October 2026", "2025", etc.) into a stable, deterministic
     * epoch-ms timestamp so repeated syncs map the exact same track/slot to the same instant.
     */
    private fun anchorTimestampForYtBucket(bucketLabel: String, indexInBucket: Int): Long {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 20)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val low = bucketLabel.trim().lowercase(Locale.US)
        when {
            low.isBlank() || low == "today" || low == "recent" -> Unit
            low == "yesterday" -> cal.add(Calendar.DAY_OF_YEAR, -1)
            low.contains("this week") -> cal.add(Calendar.DAY_OF_YEAR, -3)
            low.contains("last week") -> cal.add(Calendar.DAY_OF_YEAR, -10)
            low.contains("this month") -> cal.add(Calendar.DAY_OF_YEAR, -14)
            low.contains("last month") -> cal.add(Calendar.MONTH, -1)
            else -> {
                val parsed = listOf("MMMM yyyy", "MMM yyyy", "yyyy").firstNotNullOfOrNull { pat ->
                    runCatching { SimpleDateFormat(pat, Locale.US).parse(bucketLabel.trim()) }.getOrNull()
                }
                if (parsed != null) {
                    cal.time = parsed
                    cal.set(Calendar.DAY_OF_MONTH, 15)
                    cal.set(Calendar.HOUR_OF_DAY, 18)
                } else {
                    cal.add(Calendar.DAY_OF_YEAR, -21)
                }
            }
        }
        // Space tracks 4 minutes apart backwards inside their deterministic calendar bucket
        // (capped to never cross into the future).
        val raw = cal.timeInMillis - (indexInBucket.toLong() + 1L) * 240_000L
        return raw.coerceAtMost(System.currentTimeMillis() - 60_000L)
    }

    /**
     * Universal file & `.zip`/`.tgz` importer supporting Spotify (Extended + Account + ZIP),
     * YouTube / Google Takeout (JSON + HTML + ZIP + TGZ), SoundCloud, stats.fm, Pano Scrobbler,
     * Last.fm (JSON + CSV), ListenBrainz (JSON/JSONL), Apple Music CSV, and Onyx backups.
     *
     * Uses random-access [org.apache.commons.compress.archivers.zip.ZipFile] via seekable
     * [java.nio.channels.FileChannel] whenever the URI supports seeking (skips irrelevant
     * multi-GB Takeout entries in 0 ms and eliminates Android zlib "invalid block lengths"),
     * and falls back cleanly to streaming [ZipArchiveInputStream] for non-seekable cloud pipes
     * (such as Google Drive SAF streaming with zero local download).
     */
    fun importFromUri(uri: Uri, fileNameHint: String? = null) {
        enqueueFileImports(listOf(uri to fileNameHint))
    }

    /**
     * Imports multiple selected export archives/files in one batch (e.g., multiple Spotify
     * Extended History ZIPs + Google Takeout YouTube/YT Music ZIPs + Last.fm CSV/JSON files),
     * isolating per-file errors, never cancelling an already-running file import if the user
     * picks additional files mid-import, and running a single convergent duplicate cleanup pass at the end.
     */
    fun importFromUris(uris: List<Uri>) {
        val clean = uris.distinct()
        if (clean.isEmpty()) return
        enqueueFileImports(clean.map { it to it.lastPathSegment })
    }

    private fun enqueueFileImports(items: List<Pair<Uri, String?>>) {
        if (items.isEmpty()) return
        val shouldStart = synchronized(pendingImportLock) {
            for (item in items) {
                if (pendingImportQueue.none { it.first == item.first }) {
                    pendingImportQueue.addLast(item)
                }
            }
            if (activeJob?.isActive == true && activeJobIsFileImport) {
                val queuedCount = pendingImportQueue.size
                _progress.update {
                    it.copy(
                        isRunning = true,
                        statusText = "${it.statusText ?: "Importing…"} (+$queuedCount queued)",
                    )
                }
                false
            } else {
                true
            }
        }
        if (!shouldStart) return
        startSyncJob("File Import", isFileImport = true) {
            processPendingFileImports()
        }
    }

    private suspend fun processPendingFileImports() {
        var processedFiles = 0
        var succeededFiles = 0
        var totalImported = 0
        var totalMusic = 0
        var totalVideos = 0
        var totalOther = 0
        var totalSkipped = 0
        val detectedFormats = LinkedHashSet<String>()
        val failedNames = mutableListOf<String>()
        val emptyNames = mutableListOf<String>()

        while (true) {
            val nextItem = synchronized(pendingImportLock) {
                if (pendingImportQueue.isEmpty()) null else pendingImportQueue.removeFirst()
            } ?: break
            val remainingAfter = synchronized(pendingImportLock) { pendingImportQueue.size }
            currentCoroutineContext().ensureActive()
            processedFiles++
            val totalKnown = processedFiles + remainingAfter
            val (uri, hint) = nextItem
            val displayName = resolveDisplayName(uri) ?: hint ?: uri.lastPathSegment ?: "File $processedFiles"
            val prefix = if (totalKnown > 1) "File $processedFiles/$totalKnown ($displayName)" else displayName
            _progress.update {
                it.copy(
                    isRunning = true,
                    sourceName = if (totalKnown > 1) "Import ($processedFiles/$totalKnown)" else "File Import",
                    currentPage = processedFiles,
                    totalPages = totalKnown,
                    importedCount = totalImported,
                    skippedCount = totalSkipped,
                    statusText = "$prefix — reading…",
                )
            }
            val perFileResult = runCatching {
                importSingleUriInternal(uri, displayName) { msg ->
                    val currentQueued = synchronized(pendingImportLock) { pendingImportQueue.size }
                    val curTotal = processedFiles + currentQueued
                    val curPrefix = if (curTotal > 1) "File $processedFiles/$curTotal ($displayName)" else displayName
                    _progress.update {
                        it.copy(
                            isRunning = true,
                            currentPage = processedFiles,
                            totalPages = curTotal,
                            fetchedCount = totalImported + totalSkipped,
                            importedCount = totalImported,
                            skippedCount = totalSkipped,
                            statusText = "$curPrefix: $msg",
                        )
                    }
                }
            }
            perFileResult.fold(
                onSuccess = { res ->
                    succeededFiles++
                    detectedFormats += res.formatDetected
                    totalImported += res.events.size
                    totalSkipped += res.skippedCount
                    if (res.events.isEmpty() && res.skippedCount == 0) {
                        emptyNames += displayName
                    }
                    res.events.forEach { ev ->
                        when {
                            ScrobbleMediaCategory.isMusic(ev.mediaCategory) -> totalMusic++
                            ev.mediaCategory == ScrobbleMediaCategory.VIDEO -> totalVideos++
                            else -> totalOther++
                        }
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) throw err
                    Log.w(TAG, "Import failed for '$displayName': ${err.message}", err)
                    failedNames += "$displayName (${err.message ?: err.javaClass.simpleName})"
                },
            )
        }

        if (processedFiles == 0) return

        if (succeededFiles == 0) {
            val failMsg = if (failedNames.size == 1) {
                "Import failed: ${failedNames.first()}"
            } else {
                "Import failed for all $processedFiles files"
            }
            _progress.update {
                it.copy(
                    isRunning = false,
                    lastError = failMsg,
                    statusText = failMsg,
                )
            }
            showCompletionToast(failMsg)
            return
        }

        var autoCleaned = 0
        if (totalImported > 0) {
            _progress.update {
                it.copy(
                    isRunning = true,
                    importedCount = totalImported,
                    skippedCount = totalSkipped,
                    statusText = "Auto-cleaning duplicates across imported history…",
                )
            }
            autoCleaned = runCatching {
                scrobbleSyncEngine.deduplicateDatabase(scope = DedupScope.ALL_SAFE_OVERLAPS)
            }.getOrDefault(0)
        }

        val parts = buildList {
            if (totalMusic > 0) add("$totalMusic music")
            if (totalVideos > 0) add("$totalVideos videos")
            if (totalOther > 0) add("$totalOther podcasts/other")
        }
        val breakdown = if (parts.isNotEmpty()) " (${parts.joinToString(", ")})" else ""
        val cleanPart = if (autoCleaned > 0) " · auto-cleaned $autoCleaned duplicates" else " · 0 duplicates"
        val failedPart = if (failedNames.isNotEmpty()) " · ${failedNames.size} file(s) failed" else ""
        val summary = when {
            totalImported > 0 -> {
                val srcDesc = if (processedFiles > 1) {
                    "$succeededFiles/$processedFiles files"
                } else {
                    detectedFormats.firstOrNull() ?: "export"
                }
                "Imported $totalImported plays$breakdown from $srcDesc$cleanPart$failedPart"
            }
            totalSkipped > 0 -> {
                "Checked ${detectedFormats.joinToString(" + ").ifBlank { "export" }} — all $totalSkipped plays were already saved or under 30s$failedPart"
            }
            else -> {
                val hint = emptyNames.firstOrNull()?.let { " in $it" }.orEmpty()
                "No Spotify, YouTube, or Last.fm history entries found$hint. Make sure you pick the Spotify Streaming History ZIP/JSON or Google Takeout watch-history file."
            }
        }

        com.lastwave.app.diagnostics.FlightRecorder.recordImportOrSync(
            source = if (processedFiles > 1) "BatchHistoryImport" else "HistoryImport",
            action = "complete",
            detail = "$summary [formats=${detectedFormats.joinToString(", ")}]",
            result = if (totalImported > 0 || totalSkipped > 0) "ok" else "empty",
        )
        _progress.update {
            it.copy(
                isRunning = false,
                fetchedCount = totalImported + totalSkipped,
                importedCount = totalImported,
                skippedCount = totalSkipped,
                currentPage = processedFiles,
                totalPages = processedFiles,
                statusText = summary,
                lastCompletedSummary = summary,
                lastError = when {
                    failedNames.isNotEmpty() -> "Could not parse: ${failedNames.take(3).joinToString(", ")}"
                    totalImported == 0 && totalSkipped == 0 -> summary
                    else -> null
                },
            )
        }
        showCompletionToast(summary)
        if (totalMusic > 0) {
            externalScope.launch(Dispatchers.IO) {
                runCatching { scrobbleSyncEngine.backfillMissingGenres(maxArtists = 40) }
            }
        }
    }

    private suspend fun importSingleUriInternal(
        uri: Uri,
        resolvedName: String?,
        progressUpdater: (String) -> Unit,
    ): ScrobbleImportExport.ImportResult {
        // 1. Try random-access seekable ZIP first (fast Central Directory read on local files).
        val seekableResult = tryImportSeekableZip(uri, resolvedName, progressUpdater)
        if (seekableResult != null && (seekableResult.events.isNotEmpty() || seekableResult.skippedCount > 0)) {
            return seekableResult
        }
        // 2. Direct zero-copy stream (Google Drive SAF pipes, .json, .html, .csv, .tgz, non-seekable .zip).
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open selected file")
        val streamedResult = stream.use { input ->
            scrobbleSyncEngine.importFromStream(
                inputStream = input,
                fileNameHint = resolvedName,
                onProgress = progressUpdater,
            )
        }
        return if (streamedResult.events.isNotEmpty() || streamedResult.skippedCount > 0) {
            streamedResult
        } else {
            seekableResult ?: streamedResult
        }
    }

    /**
     * Streams a Spotify Extended History or Google Takeout archive directly from a
     * Google Drive share link (`drive.google.com/...`) without downloading it locally.
     */
    fun importFromGoogleDriveLink(urlOrId: String) {
        startSyncJob("Google Drive Stream") {
            _progress.value = HistorySyncProgress(
                isRunning = true,
                sourceName = "Google Drive Stream",
                statusText = "Connecting to Google Drive…",
            )
            val result = runCatching {
                val parsed = googleDriveStreamImporter.streamAndParse(urlOrId) { msg ->
                    _progress.update { it.copy(statusText = msg) }
                }
                _progress.update { it.copy(statusText = "Saving ${parsed.events.size} plays to Onyx…") }
                scrobbleSyncEngine.importScrobbleEvents(
                    events = parsed.events,
                    formatLabel = "${parsed.formatDetected} (Google Drive)",
                    initialSkipped = parsed.skippedCount,
                )
            }
            publishImportOutcome(result)
        }
    }

    private suspend fun tryImportSeekableZip(
        uri: Uri,
        resolvedName: String?,
        onProgress: (String) -> Unit,
    ): ScrobbleImportExport.ImportResult? {
        val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
        return pfd.use { descriptor ->
            val fis = java.io.FileInputStream(descriptor.fileDescriptor)
            try {
                val channel = fis.channel
                val size = runCatching { channel.size() }.getOrDefault(-1L)
                if (size < 22L) return@use null // Too small or non-seekable pipe (returns <= 0 / throws ESPIPE)
                val probe = java.nio.ByteBuffer.allocate(4)
                val n = runCatching { channel.read(probe, 0L) }.getOrDefault(-1)
                if (n < 4) return@use null
                val arr = probe.array()
                val isZipMagic = arr[0] == 0x50.toByte() && arr[1] == 0x4B.toByte() &&
                    (arr[2] == 0x03.toByte() || arr[2] == 0x05.toByte() || arr[2] == 0x07.toByte())
                if (!isZipMagic && resolvedName?.endsWith(".zip", ignoreCase = true) != true) {
                    return@use null
                }
                runCatching { channel.position(0L) }.getOrNull() ?: return@use null
                onProgress("Reading ZIP directory (${size / (1024 * 1024)} MB)…")
                runCatching {
                    scrobbleSyncEngine.importFromZipChannel(channel, onProgress)
                }.getOrNull()
            } finally {
                runCatching { fis.close() }
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
            } else null
        }
    }.getOrNull()

    private suspend fun publishImportOutcome(result: Result<ScrobbleImportExport.ImportResult>) {
        result.fold(
            onSuccess = { res ->
                _progress.update {
                    it.copy(
                        isRunning = true,
                        statusText = "Auto-cleaning duplicates after ${res.formatDetected} import…",
                    )
                }
                val autoCleaned = runCatching {
                    scrobbleSyncEngine.deduplicateDatabase(scope = DedupScope.ALL_SAFE_OVERLAPS)
                }.getOrDefault(0)

                val musicCount = res.events.count { ScrobbleMediaCategory.isMusic(it.mediaCategory) }
                val otherCount = res.events.size - musicCount
                val breakdown = if (otherCount > 0) " ($musicCount music, $otherCount videos/podcasts)" else ""
                val skippedPart = if (res.skippedCount > 0) " · ${res.skippedCount} skipped" else ""
                val cleanPart = if (autoCleaned > 0) " · auto-cleaned $autoCleaned duplicates" else " · 0 duplicates"
                val summary = "Imported ${res.events.size} plays$breakdown from ${res.formatDetected}$skippedPart$cleanPart"
                com.lastwave.app.diagnostics.FlightRecorder.recordImportOrSync(
                    source = "HistoryImport",
                    action = "complete",
                    detail = summary,
                    result = "ok",
                )
                _progress.update {
                    it.copy(
                        isRunning = false,
                        fetchedCount = res.events.size + res.skippedCount,
                        importedCount = res.events.size,
                        skippedCount = res.skippedCount,
                        statusText = summary,
                        lastCompletedSummary = summary,
                        lastError = null,
                    )
                }
                showCompletionToast(summary)
                if (musicCount > 0) {
                    externalScope.launch(Dispatchers.IO) {
                        runCatching { scrobbleSyncEngine.backfillMissingGenres(maxArtists = 40) }
                    }
                }
            },
            onFailure = { err ->
                Log.w(TAG, "History import failed", err)
                com.lastwave.app.diagnostics.FlightRecorder.recordImportOrSync(
                    source = "HistoryImport",
                    action = "failed",
                    detail = err.message ?: err.javaClass.simpleName,
                    result = "ERROR",
                )
                val failMsg = "Import failed: ${err.message ?: "Unsupported file"}"
                _progress.update {
                    it.copy(
                        isRunning = false,
                        lastError = err.message ?: "Import failed",
                        statusText = failMsg,
                    )
                }
                showCompletionToast(failMsg)
            },
        )
    }

    private fun startSyncJob(
        sourceName: String,
        isFileImport: Boolean = false,
        block: suspend () -> Unit,
    ) {
        activeJob?.cancel()
        activeJobIsFileImport = isFileImport
        activeJob = externalScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "$sourceName sync failed", e)
                _progress.update {
                    it.copy(
                        isRunning = false,
                        lastError = e.message ?: "$sourceName sync failed",
                        statusText = "$sourceName sync failed: ${e.message ?: "unexpected error"}",
                    )
                }
            } finally {
                if (isFileImport) {
                    activeJobIsFileImport = false
                }
            }
        }
    }

    companion object {
        private const val TAG = "HistorySyncManager"
        private const val LASTFM_PAGE_SIZE = 200
        private const val COMMIT_BATCH_SIZE = 350
        private const val LASTFM_PAGE_DELAY_MS = 260L
        private const val MAX_PAGE_RETRIES = 6
        private const val MAX_LB_PAGES = 250
        private const val AUTO_SYNC_INTERVAL_MS = 15L * 60L * 1000L
        private const val AUTO_SYNC_MIN_GAP_MS = 5L * 60L * 1000L
    }
}
