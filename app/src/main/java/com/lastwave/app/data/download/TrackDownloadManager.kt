package com.lastwave.app.data.download

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lastwave.app.MainActivity
import com.lastwave.app.R
import com.lastwave.app.diagnostics.AppLog
import com.lastwave.app.diagnostics.FlightRecorder
import com.lastwave.app.data.local.db.DownloadedTrackDao
import com.lastwave.app.data.local.db.DownloadedTrackEntity
import com.lastwave.app.data.lyrics.LyricsRepository
import com.lastwave.app.data.lyrics.LyricsResult
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.data.lossless.LosslessAudioStream
import com.lastwave.app.data.lossless.LosslessMusicApi
import android.media.AudioManager
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import com.lastwave.app.data.plugin.ModuleManager
import com.lastwave.app.data.plugin.ModuleOfflineLicense
import com.lastwave.app.data.plugin.ModulePlaybackResolver
import com.lastwave.app.data.plugin.OfflineKeys
import com.lastwave.app.data.plugin.OfflineSidecar
import com.lastwave.app.data.plugin.SegmentedDashBridge
import com.lastwave.app.data.plugin.SegmentedStreamDescriptor
import com.lastwave.app.data.local.DownloadFolderStructure
import com.lastwave.app.data.local.MiscSettings
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.data.local.sanitizeDownloadFolderName
import com.lastwave.app.data.artwork.ArtworkNormalizer
import com.lastwave.app.data.artwork.ArtworkRepository
import com.lastwave.app.playback.formatDetailedQualityBadge
import com.lastwave.app.util.ArtistHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Singleton
class TrackDownloadManager @Inject constructor(
    @ApplicationContext internal val context: Context,
    internal val innerTube: InnerTubeMusicApi,
    internal val artworkRepository: ArtworkRepository,
    internal val lyricsRepository: LyricsRepository,
    internal val audioTagWriter: AudioTagWriter,
    okHttpClient: OkHttpClient,
    internal val downloadedTrackDao: DownloadedTrackDao,
    internal val settingsPreferences: SettingsPreferences,
    internal val applicationScope: CoroutineScope,
    internal val moduleResolver: ModulePlaybackResolver,
    internal val segBridge: SegmentedDashBridge,
    internal val offlineLicense: ModuleOfflineLicense,
    internal val moduleManager: ModuleManager,
    internal val flacTranscoder: ModuleFlacTranscoder,
    internal val losslessMusicApi: LosslessMusicApi,
    internal val audiusApi: com.lastwave.app.data.music.AudiusApi,
    internal val soundCloudApi: SoundCloudApi,
    internal val jamendoApi: JamendoApi,
    internal val internetArchiveApi: InternetArchiveApi,
) {
    companion object {
        const val CHANNEL_ID = "lastwave_downloads"
        /** One shared notification for the whole download queue: the user asked
         *  for a single progress notification, not one per file. */
        const val DOWNLOAD_NOTIFICATION_ID = 0x0D0D
        const val ACTION_CANCEL_DOWNLOAD = "com.lastwave.app.ACTION_CANCEL_DOWNLOAD"
        const val ACTION_RECONNECT_DOWNLOAD = "com.lastwave.app.ACTION_RECONNECT_DOWNLOAD"
        const val ACTION_VIEW_DOWNLOADS = "com.lastwave.app.ACTION_VIEW_DOWNLOADS"
        const val EXTRA_DOWNLOAD_KEY = "download_key"
        const val EXTRA_DOWNLOAD_TITLE = "download_title"
        const val EXTRA_DOWNLOAD_ARTIST = "download_artist"
        const val EXTRA_NAVIGATE_TO = "navigate_to"
        internal const val PUBLIC_DIR_NAME = "LastWave"
        /** Legacy default kept for reading files downloaded before a custom folder was chosen. */
        internal const val LEGACY_PUBLIC_DIR_NAME = "LastWave"
        // 128 KB keeps per-connection buffers out of the large-object heap:
        // 512 KB chunks fragmented ART heaps on low-RAM devices and a burst
        // of parallel ranges could OOM the process after a few downloads.
        internal const val DOWNLOAD_BUFFER_SIZE = 128 * 1024 // 128 KB
        internal const val PARALLEL_YOUTUBE_PARTS = 4
        // Up to 5 tracks download at once; per-download buffers stay small
        // (128 KB x 4 ranges) so this remains safe on low-RAM devices.
        internal const val MAX_CONCURRENT_DOWNLOADS = 5
        internal const val MAX_CONCURRENT_YOUTUBE_RESOLVES = 2
        internal const val RESOLVE_RETRY_DELAY_MS = 3_000L
        internal const val RESOLVE_RETRY_NETWORK_WAIT_MS = 15_000L
        /** Reconnectable transfer failures tolerated before the attempt is abandoned. */
        internal const val MAX_TRANSFER_RETRIES = 6
        /** Bound on each YouTube stream-resolve step so one candidate can't wedge a slot. */
        internal const val YT_STREAM_RESOLVE_TIMEOUT_MS = InnerTubeMusicApi.STREAM_RESOLVE_TOTAL_TIMEOUT_MS
        /** Resolve + transfer passes before a YouTube download is given up. */
        internal const val YT_DOWNLOAD_ATTEMPTS = 3
        internal const val MIN_PARALLEL_DOWNLOAD_BYTES = 2L * 1024 * 1024
        /** googlevideo range limit (same as playback's ChunkedRangeDataSource). */
        internal const val YOUTUBE_RANGE_BYTES = 512L * 1024
        internal const val MIN_VALID_AUDIO_BYTES = 1_024L
        internal const val RECONNECT_POLL_INTERVAL_MS = 500L
        internal const val RECONNECT_RETRY_BASE_DELAY_MS = 1_000L
        internal const val RECONNECT_RETRY_MAX_DELAY_MS = 30_000L
        internal const val QUEUE_PREFS_NAME = "download_queue_prefs"
        internal const val KEY_PENDING_DOWNLOADS = "pending_downloads"
        internal const val KEY_FAILED_DOWNLOADS = "failed_downloads"
        internal const val MAX_PENDING_AGE_MS = 7L * 24L * 60L * 60L * 1000L
        internal const val MAX_FAILED_DOWNLOADS = 20
        /** A queued request must not sit behind wedged workers forever. */
        internal const val MAX_DOWNLOAD_QUEUE_WAIT_MS = 30L * 60_000L
        internal const val DOWNLOAD_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        internal val CONTENT_RANGE_PATTERN = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        fun makeDownloadKey(title: String, artist: String): String =
            "${artist.trim().lowercase()}_${title.trim().lowercase()}"

        const val SCAN_PREFS_NAME = "downloads_restore_prefs"
        const val KEY_DOWNLOADS_SCANNED = "downloads_scanned"
        internal const val HIDDEN_PREFS_NAME = "download_history_hidden"
        internal const val KEY_HIDDEN_REFS = "hidden_refs"
        internal const val SCAN_MARKER_FILE = "downloads_scanned.marker"

        fun isDownloadsScanned(context: Context): Boolean = runCatching {
            val prefs = context.getSharedPreferences(SCAN_PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_DOWNLOADS_SCANNED, false)) return@runCatching true
            val marker = File(context.noBackupFilesDir, SCAN_MARKER_FILE)
            marker.exists()
        }.getOrDefault(false)

        fun getRequiredAudioPermission(): String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_AUDIO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
        internal val AUDIO_EXTENSIONS = setOf("flac", "m4a", "mp3", "opus", "ogg", "webm", "wav", "aac")
        internal val BRACKET_SONG_ID_REGEX = Regex("""\[([a-zA-Z0-9_-]{11})\]""")
        internal val PAREN_SONG_ID_REGEX = Regex("""\(([a-zA-Z0-9_-]{11})\)""")
        internal val TRAILING_SONG_ID_REGEX = Regex("""(?:^|[\s\-_])([a-zA-Z0-9_-]{11})$""")
        internal val EXACT_SONG_ID_REGEX = Regex("""^[a-zA-Z0-9_-]{11}$""")

        fun extractSongId(nameWithoutExt: String): String? {
            BRACKET_SONG_ID_REGEX.find(nameWithoutExt)?.let { return it.groupValues[1] }
            PAREN_SONG_ID_REGEX.find(nameWithoutExt)?.let { return it.groupValues[1] }
            if (EXACT_SONG_ID_REGEX.matches(nameWithoutExt)) return nameWithoutExt
            TRAILING_SONG_ID_REGEX.find(nameWithoutExt)?.let { return it.groupValues[1] }
            return null
        }

        fun cleanSongTitle(rawTitle: String, songId: String?): String {
            var title = rawTitle.trim()
            if (!songId.isNullOrBlank()) {
                title = title
                    .replace("[$songId]", "")
                    .replace("($songId)", "")
                    .replace(" - $songId", "")
                    .replace("_$songId", "")
                    .trim()
            }
            title = title.replace(BRACKET_SONG_ID_REGEX, "")
                .replace(PAREN_SONG_ID_REGEX, "")
                .trim()
            return title.ifBlank { rawTitle.trim() }
        }

        fun parseArtistAndTitleFromFilename(nameWithoutExt: String, songId: String?): Pair<String, String> {
            val cleanName = cleanSongTitle(nameWithoutExt, songId)
            return if (cleanName.contains(" - ")) {
                val artist = cleanName.substringBefore(" - ").trim().ifBlank { "Unknown Artist" }
                val title = cleanName.substringAfter(" - ").trim().ifBlank { cleanName }
                artist to title
            } else {
                "Unknown Artist" to cleanName.ifBlank { nameWithoutExt }
            }
        }
    }

    // Dedicated HTTP client with extended timeouts and bounded pooling.
    // Caps are deliberately low: each parallel range holds a socket plus a
    // read buffer, and unbounded pooling kept idle connections (and their
    // buffers) alive for minutes across successive downloads.
    internal val downloadClient = okHttpClient.newBuilder()
        .dispatcher(Dispatcher().apply {
            // 5 concurrent downloads x 4 ranges, usually on one googlevideo
            // host: a per-host cap of 8 queued ranges behind each other.
            maxRequests = 40
            maxRequestsPerHost = 24
        })
        .connectionPool(ConnectionPool(20, 5, TimeUnit.MINUTES))
        .connectTimeout(20, TimeUnit.SECONDS)
        // A stalled socket is detected in 30s and resumed by the retry loop
        // instead of hanging the download for 2 minutes per stall.
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .build()

    // This class is constructed eagerly inside the Hilt graph. A system
    // service lookup that throws or returns null on a modified ROM would
    // otherwise fail every injection and take down app launch, so the
    // manager is resolved lazily and tolerated as absent.
    internal val notificationManager: NotificationManager? by lazy {
        runCatching {
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        }.getOrNull()
    }
    internal val activeKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    internal val activeJobs = ConcurrentHashMap<String, Job>()
    /** Shared with [downloadTrack] so a wipe can freeze admission before it snapshots jobs. */
    internal val admissionLock = Any()
    @Volatile
    internal var downloadsWiping = false
    internal val activeUris = ConcurrentHashMap<String, Uri>()
    internal val activeFiles = ConcurrentHashMap<String, File>()
    internal val reconnectGenerations = ConcurrentHashMap<String, AtomicLong>()
    internal val downloadSlots = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    internal val youtubeResolveGate = Semaphore(MAX_CONCURRENT_YOUTUBE_RESOLVES)
    internal val restoreMutex = Mutex()

    internal val _downloads = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val downloads: StateFlow<Map<String, DownloadProgress>> = _downloads.asStateFlow()

    /**
     * Reactive identity set of every downloaded row (trackKey + normalized
     * title|artist keys). Playlist screens derive their "all downloaded"
     * highlight from this instead of a transient toggle, so it survives closing
     * and reopening the app and turns off as soon as the playlist or downloads
     * change.
     */
    val downloadedIdentities: kotlinx.coroutines.flow.Flow<Set<String>> = downloadedTrackDao.getAllFileIdentities()
        .map { rows ->
            val identities = HashSet<String>(rows.size * 3)
            for (row in rows) {
                // Only claim a song is downloaded while its file can actually be opened.
                // A row whose file vanished (cleared by a cleaner, moved card, encoding
                // bug) must not keep a playlist lit as "downloaded" while playback fails.
                val refs = listOfNotNull(
                    row.mediaStoreUri?.takeIf { it.isNotBlank() },
                    row.filePath.takeIf { it.isNotBlank() },
                )
                if (refs.isNotEmpty() && recordedReferencesAvailability(refs) == false) continue
                identities.addAll(downloadedRowIdentities(row.trackKey, row.title, row.artist))
            }
            identities
        }
        .flowOn(Dispatchers.IO)
        .distinctUntilChanged()

    /**
     * A download worker is background work: an unexpected throwable must fail
     * that one job, never take down the process (and whatever song is playing).
     */
    private val downloadJobExceptionHandler = CoroutineExceptionHandler { _, error ->
        if (error is CancellationException) return@CoroutineExceptionHandler
        AppLog.e(
            "TrackDownloadManager",
            "Uncaught download worker failure: ${error.javaClass.simpleName}: ${error.message.orEmpty().take(200)}",
            error,
        )
    }

    // Persisted request bookkeeping. Every mutation is tiny (a few JSON rows),
    // so this is kept synchronous behind its own lock: a kill between "user
    // tapped download" and "worker started" must not lose the request.
    private val queuePrefs by lazy {
        context.getSharedPreferences(QUEUE_PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val queueJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val queueLock = Any()

    @Volatile
    internal var hiddenHistoryCache: HiddenHistory? = null
    internal val hiddenRefsLock = Any()

    suspend fun restoreDownloadsAfterReinstall(): Boolean = restoreDownloadsAfterReinstallImpl()
    suspend fun syncDownloadsFromStorage() = syncDownloadsFromStorageImpl()
    suspend fun removeFromHistoryOnly(track: DownloadedTrackEntity) = removeFromHistoryOnlyImpl(track)
    suspend fun clearHistoryOnly() = clearHistoryOnlyImpl()
    suspend fun deleteDownloadedTrack(track: DownloadedTrackEntity) = deleteDownloadedTrackImpl(track)
    suspend fun finishConsentedDelete(track: DownloadedTrackEntity): Boolean = finishConsentedDeleteImpl(track)
    suspend fun clearAllDownloads() = clearAllDownloadsImpl()
    suspend fun clearAllDownloadsWithConsent(): ClearAllDownloadsResult = clearAllDownloadsWithConsentImpl()
    suspend fun finishConsentedClearAllDownloads(tracks: List<DownloadedTrackEntity>): Boolean = finishConsentedClearAllDownloadsImpl(tracks)

    init {
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = notificationManager ?: return
        runCatching {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Downloads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Download progress and status notifications"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }.onFailure { error ->
            android.util.Log.w("TrackDownloadManager", "Notification channel unavailable", error)
        }
    }

    fun makeDownloadKey(title: String, artist: String): String =
        "${artist.trim().lowercase()}_${title.trim().lowercase()}"

    /** Encoded duration reported by the container, or 0 when it cannot be read. */
    internal fun measureAudioDurationMs(file: File): Long = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrDefault(0L)

    /**
     * Re-queues downloads that were lost to a process kill and restores the
     * last failure list so the Downloads screen can offer Retry instead of
     * silently swallowing the request.
     */
    fun resumePendingDownloads() {
        val (pending, failed) = synchronized(queueLock) {
            val cutoff = System.currentTimeMillis() - MAX_PENDING_AGE_MS
            val pending = readPendingLocked().filter { it.enqueuedAtMs >= cutoff }
            writePendingLocked(pending)
            pending to readFailedLocked()
        }
        if (failed.isNotEmpty()) {
            _downloads.update { current ->
                current + failed.associate { item ->
                    item.request.key to DownloadProgress(
                        key = item.request.key,
                        title = item.request.title,
                        artist = item.request.artist,
                        error = item.error,
                    )
                }
            }
        }
        if (pending.isEmpty()) return
        applicationScope.launch(Dispatchers.IO + downloadJobExceptionHandler) {
            // Give storage reconciliation/network setup a moment to finish.
            delay(1_500L)
            pending.forEach { request ->
                downloadTrack(
                    title = request.title,
                    artist = request.artist,
                    album = request.album,
                    artworkUrl = request.artworkUrl,
                    year = request.year,
                    videoId = request.videoId,
                    durationMs = request.durationMs,
                )
            }
        }
    }

    private fun readPendingLocked(): MutableList<PendingDownloadRequest> = runCatching {
        queuePrefs.getString(KEY_PENDING_DOWNLOADS, null)
            ?.let { queueJson.decodeFromString<List<PendingDownloadRequest>>(it) }
            ?.toMutableList()
    }.getOrNull() ?: mutableListOf()

    private fun writePendingLocked(requests: List<PendingDownloadRequest>) {
        runCatching {
            queuePrefs.edit()
                .putString(KEY_PENDING_DOWNLOADS, queueJson.encodeToString(requests))
                .apply()
        }
    }

    private fun readFailedLocked(): MutableList<FailedDownloadRequest> = runCatching {
        queuePrefs.getString(KEY_FAILED_DOWNLOADS, null)
            ?.let { queueJson.decodeFromString<List<FailedDownloadRequest>>(it) }
            ?.toMutableList()
    }.getOrNull() ?: mutableListOf()

    private fun writeFailedLocked(failed: List<FailedDownloadRequest>) {
        runCatching {
            queuePrefs.edit()
                .putString(KEY_FAILED_DOWNLOADS, queueJson.encodeToString(failed))
                .apply()
        }
    }

    private fun rememberPendingLocked(request: PendingDownloadRequest) {
        val pending = readPendingLocked().apply {
            removeAll { it.key == request.key }
            add(request)
        }
        writePendingLocked(pending)
        writeFailedLocked(readFailedLocked().filterNot { it.request.key == request.key })
    }

    internal fun forgetPendingDownload(key: String) {
        synchronized(queueLock) {
            writePendingLocked(readPendingLocked().filterNot { it.key == key })
        }
    }

    internal fun recordFailedDownload(key: String, title: String, artist: String, error: String) {
        synchronized(queueLock) {
            val pending = readPendingLocked()
            val request = pending.firstOrNull { it.key == key }
                ?: PendingDownloadRequest(key = key, title = title, artist = artist)
            writePendingLocked(pending.filterNot { it.key == key })
            val failed = readFailedLocked().filterNot { it.request.key == key } +
                FailedDownloadRequest(
                    request = request,
                    error = error.take(300),
                )
            writeFailedLocked(failed.takeLast(MAX_FAILED_DOWNLOADS))
        }
    }

    /** Removes the offline copy (and row) for one track, if present. */
    suspend fun removeDownloadedTrack(title: String, artist: String): Boolean = withContext(Dispatchers.IO) {
        val key = makeDownloadKey(title, artist)
        val entity = runCatching {
            downloadedTrackDao.findByTrackKey(key)
                ?: downloadedTrackDao.findByTitleAndArtist(title.trim(), artist.trim())
        }.getOrNull() ?: return@withContext false
        return@withContext deleteDownloadedTrack(entity) == DeleteDownloadResult.Deleted
    }

    /** Called from the Downloads screen Retry action. */
    fun retryFailedDownload(key: String): Boolean {
        val request = synchronized(queueLock) {
            readFailedLocked().firstOrNull { it.request.key == key }?.request
        } ?: return false
        dismissFailedDownload(key)
        downloadTrack(
            title = request.title,
            artist = request.artist,
            album = request.album,
            artworkUrl = request.artworkUrl,
            year = request.year,
            videoId = request.videoId,
            durationMs = request.durationMs,
        )
        return true
    }

    fun dismissFailedDownload(key: String) {
        synchronized(queueLock) {
            writeFailedLocked(readFailedLocked().filterNot { it.request.key == key })
            writePendingLocked(readPendingLocked().filterNot { it.key == key })
        }
        _downloads.update { it - key }
    }

    /** Active download subfolder under Music/ (sanitized single segment). */
    internal suspend fun currentDownloadDirName(): String {
        val folder = try {
            settingsPreferences.settings.first().downloadFolder
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return PUBLIC_DIR_NAME
        }
        return runCatching { sanitizeDownloadFolderName(folder) }.getOrDefault(PUBLIC_DIR_NAME)
    }

    /** All dirs to search for existing files: active folder first, then the
     *  legacy default so tracks downloaded before a folder change still resolve. */
    internal fun downloadSearchDirs(preferred: String): List<File> {
        val dirs = mutableListOf<File>()
        dirs.add(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), preferred))
        if (preferred != LEGACY_PUBLIC_DIR_NAME) {
            dirs.add(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), LEGACY_PUBLIC_DIR_NAME))
        }
        return dirs
    }

    /** Strips featured/collaborating artists for folder names:
     *  "A feat. B", "A, B", "A & B", "A x B" -> "A". */
    private fun primaryArtistName(artist: String): String {
        var name = artist.trim()
        name = name.split(Regex("(?i)\\s+(feat\\.?|ft\\.?|featuring|with)\\s+.*$"))
            .firstOrNull()?.trim().orEmpty().ifBlank { name }
        name = name.split(',', ';', '&', '/', '、', '×')
            .firstOrNull()?.trim().orEmpty().ifBlank { name }
        name = name.split(Regex("(?i)\\s+x\\s+"))
            .firstOrNull()?.trim().orEmpty().ifBlank { name }
        return name.ifBlank { artist.trim() }
    }

    /**
     * Relative subfolder under Music/<dir>/ for a track, "" = flat.
     * Singles = missing/blank/"Singles" album (no release-type metadata exists
     * to distinguish EPs, so Artist/Album and Artist/Album+Singles coincide).
     */
    private fun downloadSubpath(
        artist: String,
        albumArtist: String? = null,
        album: String? = null,
        year: String? = null,
        structure: DownloadFolderStructure = DownloadFolderStructure.FLAT,
        useAlbumArtist: Boolean = true,
        primaryOnly: Boolean = true,
    ): String {
        if (structure == DownloadFolderStructure.FLAT) return ""
        var folderArtist = (if (useAlbumArtist) albumArtist?.takeIf { it.isNotBlank() } else null)
            ?: artist
        if (primaryOnly) folderArtist = primaryArtistName(folderArtist)
        folderArtist = sanitizeFilename(folderArtist.trim()).trim().ifBlank { "Unknown Artist" }
        val rawAlbum = album?.trim().orEmpty()
        val isSingle = rawAlbum.isBlank() || rawAlbum.equals("Singles", ignoreCase = true)
        val albumSeg = sanitizeFilename(rawAlbum).trim().ifBlank { "Singles" }
        val yearSeg = year?.filter { it.isDigit() }?.take(4)?.takeIf { it.length == 4 }
        val yearAlbumSeg = if (yearSeg != null && !isSingle) "[$yearSeg] $albumSeg" else albumSeg
        val segments = when (structure) {
            DownloadFolderStructure.FLAT -> emptyList()
            DownloadFolderStructure.ARTIST_ALBUM,
            DownloadFolderStructure.ARTIST_ALBUM_SINGLES ->
                if (isSingle) listOf(folderArtist, "Singles") else listOf(folderArtist, albumSeg)
            DownloadFolderStructure.ARTIST_YEAR_ALBUM ->
                if (isSingle) listOf(folderArtist, "Singles") else listOf(folderArtist, yearAlbumSeg)
            DownloadFolderStructure.ALBUM_ONLY ->
                listOf(if (isSingle) "Singles" else albumSeg)
            DownloadFolderStructure.YEAR_ALBUM ->
                listOf(if (isSingle) "Singles" else yearAlbumSeg)
            DownloadFolderStructure.ARTIST_ALBUM_SINGLES_FLAT ->
                if (isSingle) listOf(folderArtist) else listOf(folderArtist, albumSeg)
        }
        return segments.filter { it.isNotBlank() }.joinToString("/")
    }

    fun isDownloading(title: String, artist: String): Boolean {
        val key = makeDownloadKey(title, artist)
        val progress = _downloads.value[key]
        if (activeKeys.contains(key) || (progress != null && !progress.isFinished && progress.error == null)) return true
        // Stale callers may still pass a counter string ("15 ml listens") that can
        // never match the sanitized in-flight key; fall back to title match so the
        // UI doesn't offer a duplicate download.
        if (ArtistHelper.isPlayCountOrStat(artist)) {
            return _downloads.value.values.any {
                !it.isFinished && it.error == null && it.title.equals(title.trim(), ignoreCase = true)
            }
        }
        return false
    }

    suspend fun isTrackDownloaded(
        title: String,
        artist: String,
        expectedDurationMs: Long? = null,
        externalCatalog: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        val key = makeDownloadKey(title, artist)
        val existing = runCatching {
            downloadedTrackDao.findByTrackKey(key)
                ?: downloadedTrackDao.findByTitleAndArtist(title.trim(), artist.trim())
        }.getOrNull() ?: runCatching {
            // Stat-artist lookup could never match repaired rows; fall back to
            // title-only so stale callers still see the track as downloaded.
            if (ArtistHelper.isPlayCountOrStat(artist)) {
                downloadedTrackDao.getAllList().firstOrNull {
                    it.title.equals(title.trim(), ignoreCase = true)
                }
            } else null
        }.getOrNull()

        if (existing != null) {
            val fileStillPresent = when {
                existing.mediaStoreUri != null -> runCatching {
                    context.contentResolver.openInputStream(Uri.parse(existing.mediaStoreUri))?.use { }
                    true
                }.getOrDefault(false)
                else -> runCatching {
                    val f = File(existing.filePath)
                    f.exists() && f.length() > 0
                }.getOrDefault(false)
            }
            if (fileStillPresent) {
                if (externalCatalog && expectedDurationMs != null && expectedDurationMs > 5_000L && existing.durationMs > 5_000L) {
                    val tolerance = maxOf(4_000L, (expectedDurationMs * 0.05).toLong())
                    if (kotlin.math.abs(existing.durationMs - expectedDurationMs) > tolerance) {
                        android.util.Log.i(
                            "TrackDownloadManager",
                            "Existing download '${existing.title}' (${existing.durationMs}ms) does not match catalog " +
                                "duration ${expectedDurationMs}ms; allowing re-download",
                        )
                        return@withContext false
                    }
                }
                return@withContext true
            }
        }
        // Removed from history: the file may still be on disk, but offer
        // Download again so the user can bring it back into the list.
        if (existing == null && isHiddenFromHistory(key)) return@withContext false

        val onDisk = findDownloadOnDisk(title, artist) ?: return@withContext false
        existing != null || !isHiddenFromHistory(key, onDisk.absolutePath)
    }

    /**
     * Looks for "Artist - Title.ext" in the download folders (active + legacy,
     * incl. subfolders). Guarded: on scoped-storage devices the public Music
     * dir can throw, or a concurrent download can churn it, and that must
     * degrade to "not found" rather than crashing the caller.
     */
    private suspend fun findDownloadOnDisk(title: String, artist: String): File? {
        val dirName = currentDownloadDirName()
        return runCatching {
            val sanitizedBase = sanitizeFilename("${artist.trim()} - ${title.trim()}")
            val candidateNames = listOf("flac", "m4a", "opus", "mp3", "webm").map { "$sanitizedBase.$it" }.toSet()
            downloadSearchDirs(dirName).asSequence()
                .filter { it.exists() && it.isDirectory }
                .flatMap { it.walkTopDown().maxDepth(6) }
                .firstOrNull { f -> f.isFile && f.name in candidateNames && f.length() > 0 }
        }.getOrNull()
    }

    fun cancelDownload(key: String) {
        activeKeys.remove(key)
        reconnectGenerations.remove(key)?.incrementAndGet()
        val job = activeJobs.remove(key)
        job?.cancel()
        forgetPendingDownload(key)
        dismissFailedDownload(key)

        // Clean up partial media entry/file
        activeUris.remove(key)?.let { uri ->
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
        activeFiles.remove(key)?.let { file ->
            runCatching { if (file.exists()) file.delete() }
        }

        notificationManager?.cancel(key.hashCode())
        _downloads.update { it - key }
    }

    fun cancelDownload(title: String, artist: String) {
        cancelDownload(makeDownloadKey(title, artist))
    }

    fun cancelAllDownloads() {
        val allKeys = (activeKeys + _downloads.value.keys).toSet()
        allKeys.forEach { key ->
            cancelDownload(key)
        }
    }

    fun reconnectDownload(key: String): Boolean {
        if (key !in activeKeys) return false
        reconnectGenerations[key]?.incrementAndGet() ?: return false
        return true
    }

    fun downloadTrack(
        title: String,
        artist: String,
        album: String? = null,
        artworkUrl: String? = null,
        year: String? = null,
        videoId: String? = null,
        durationMs: Long? = null,
    ) {
        val key = makeDownloadKey(title, artist)
        // Admission and job registration share [admissionLock] with the wipe so a
        // worker cannot start, or publish its handle, after the wipe has snapshotted.
        synchronized(admissionLock) {
            if (downloadsWiping) return
            if (!activeKeys.add(key)) {
                // The previous worker may have just reported its error and be
                // inside finally{} while the user already tapped Retry.
                val running = activeJobs[key]?.isActive == true
                if (running) return
                activeKeys.remove(key)
                activeJobs.remove(key)
                if (!activeKeys.add(key)) return
            }
            reconnectGenerations[key] = AtomicLong()
            synchronized(queueLock) {
                rememberPendingLocked(
                    PendingDownloadRequest(
                        key = key,
                        title = title,
                        artist = artist,
                        album = album,
                        artworkUrl = artworkUrl,
                        year = year,
                        videoId = videoId,
                        durationMs = durationMs,
                    ),
                )
            }
            // Visible immediately, even while it is waiting for one of the
            // bounded download slots. Previously queued jobs had no UI row.
            updateProgress(
                DownloadProgress(
                    key = key,
                    title = title,
                    artist = artist,
                    isWaitingForConnection = true,
                ),
            )
            FlightRecorder.record(
                category = "DOWNLOAD",
                action = "download.requested",
                target = "$title - $artist",
                detail = "videoId=${videoId.orEmpty()} durationMs=${durationMs ?: 0}",
                result = "queued",
            )
            val job = applicationScope.launch(
                Dispatchers.IO + downloadJobExceptionHandler,
                start = CoroutineStart.LAZY,
            ) {
                runDownloadJob(key, title, artist, album, artworkUrl, year, videoId, durationMs)
            }
            activeJobs[key] = job
            job.start()
        }
    }

    private suspend fun CoroutineScope.runDownloadJob(
        key: String,
        title: String,
        artist: String,
        album: String?,
        artworkUrl: String?,
        year: String?,
        videoId: String?,
        durationMs: Long?,
    ) {
            val jobStartedAtMs = android.os.SystemClock.elapsedRealtime()
            // Bound the number of simultaneous downloads: each one holds
            // sockets, buffers and (during tagging) a decoded cover bitmap,
            // and unbounded overlap OOMed low-RAM devices after a few songs.
            // acquire() is cancellable; a cancel while queued must still
            // release the key so the slot never strands.
            try {
                val acquired = kotlinx.coroutines.withTimeoutOrNull(MAX_DOWNLOAD_QUEUE_WAIT_MS) {
                    downloadSlots.acquire()
                    true
                } ?: false
                if (!acquired) {
                    forgetDownloadKey(key)
                    recordFailedDownload(
                        key,
                        title,
                        artist,
                        "Timed out waiting for another download; tap Retry",
                    )
                    FlightRecorder.recordOutcome(
                        category = "DOWNLOAD",
                        action = "download.done",
                        expected = "save '$title' by '$artist'",
                        actual = "timed out waiting for a download slot",
                        target = "$title - $artist",
                        result = "timeout",
                        durationMs = android.os.SystemClock.elapsedRealtime() - jobStartedAtMs,
                    )
                    return
                }
            } catch (cancelled: CancellationException) {
                forgetDownloadKey(key)
                return
            }
            if (downloadsWiping) {
                abandonAcquiredDownload(key)
                return
            }
            // Already downloaded? Skip re-downloading entirely rather than
            // re-fetching the file and inserting a duplicate DB row or (1).flac file.
            val existing = try {
                downloadedTrackDao.findByTrackKey(key)
                    ?: downloadedTrackDao.findByTitleAndArtist(title.trim(), artist.trim())
            } catch (cancelled: CancellationException) {
                abandonAcquiredDownload(key)
                return
            } catch (_: Exception) {
                null
            }
            if (downloadsWiping) {
                abandonAcquiredDownload(key)
                return
            }
            if (existing != null) {
                val fileStillPresent = when {
                    existing.mediaStoreUri != null -> runCatching {
                        context.contentResolver.openInputStream(Uri.parse(existing.mediaStoreUri))?.use { }
                        true
                    }.getOrDefault(false)
                    else -> runCatching {
                        val f = File(existing.filePath)
                        f.exists() && f.length() > 0
                    }.getOrDefault(false)
                }
                if (fileStillPresent) {
                    downloadSlots.release()
                    forgetDownloadKey(key)
                    return
                }
                // Row is stale (file was deleted outside the app) — fall through
                // and re-download; the unique trackKey index means the insert
                // below will REPLACE this row instead of duplicating it.
            } else {
                val found = findDownloadOnDisk(title, artist)
                if (found != null) {
                    downloadSlots.release()
                    forgetDownloadKey(key)
                    // Removed from history but the file is still here: bring
                    // the existing file back instead of downloading it again.
                    if (unhideKey(key, found.absolutePath)) {
                        try {
                            syncDownloadsFromStorage()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            android.util.Log.w("TrackDownloadManager", "Couldn't restore hidden download $key", error)
                        }
                    }
                    return
                }
            }
            val notifId = DOWNLOAD_NOTIFICATION_ID
            updateProgress(DownloadProgress(key = key, title = title, artist = artist, progressPercent = 0))
            // Notifications are best-effort: a PendingIntent/Notification
            // failure must never escape the coroutine and kill the app.
            runCatching {
                showDownloadNotification(notifId, key, title, artist, 0, false, "Preparing high-res stream...")
            }
            // Live stage text: tier failures used to be invisible until the
            // terminal skip. Stage updates are progress-only except on major
            // transitions, so notifications don't spam per tier.
            fun updateStage(stage: String, notify: Boolean = false) {
                updateProgress(
                    DownloadProgress(
                        key = key, title = title, artist = artist,
                        progressPercent = 0, formatBadge = stage,
                    ),
                )
                if (notify) {
                    runCatching {
                        showDownloadNotification(notifId, key, title, artist, 0, false, stage)
                    }
                }
            }

            val tracker = DownloadFileTracker()

            try {
                ensureDownloadStillAllowed()
                // Never let counter strings ("15 ml listens", "Track 16", "10K views")
                // leak into filenames, tags or the DB. Callers on fixed code paths
                // already pass clean values (AlbumDetailScreen safeArtist + hardened
                // InnerTube parsing), this is the safety net for stale callers and
                // for the already-queued stat-artist downloads.
                val rawTitle = title.trim()
                val rawArtistIsStat = ArtistHelper.isPlayCountOrStat(artist)
                var safeArtist = artist.trim().takeUnless { ArtistHelper.isPlayCountOrStat(it) }?.ifBlank { null }
                var safeAlbumInput = album?.trim()?.takeUnless { ArtistHelper.isPlayCountOrStat(it) }?.takeIf { it.isNotBlank() }
                // If the artist was a counter but the album title is known (album
                // download case), recover the real artist via search before any
                // network/stream work so tagging, filenames and DB stay correct.
                if (safeArtist.isNullOrBlank() && rawTitle.isNotBlank()) {
                    val recoveryQueryArtist = safeAlbumInput.orEmpty()
                    val recovered = runCatching {
                        if (recoveryQueryArtist.isNotBlank()) {
                            innerTube.findBestMatch(rawTitle, recoveryQueryArtist, prefetchStreams = false)
                        } else {
                            innerTube.findBestMatch(rawTitle, "", prefetchStreams = false)
                        }
                    }.getOrNull()
                    val recoveredArtist = recovered?.artist?.trim()
                        ?.takeUnless { ArtistHelper.isPlayCountOrStat(it) }
                        ?.takeIf { it.isNotBlank() }
                    if (recoveredArtist != null) {
                        safeArtist = recoveredArtist
                        if (safeAlbumInput.isNullOrBlank()) {
                            safeAlbumInput = recovered.album?.trim()
                                ?.takeUnless { ArtistHelper.isPlayCountOrStat(it) }
                                ?.takeIf { it.isNotBlank() }
                        }
                    }
                }
                val effTitle = rawTitle.ifBlank { title.trim() }
                // Fall back to "Unknown Artist" only for display/filename; the DB
                // repair pass below will re-resolve it when network allows.
                val effArtist = safeArtist?.takeIf { it.isNotBlank() } ?: "Unknown Artist"
                val effArtistForLookup = safeArtist?.takeIf { it.isNotBlank() } ?: ""
                val artistWasStat = rawArtistIsStat || safeArtist.isNullOrBlank()

                // Resolve missing metadata & cover art proactively
                var resolvedArtworkUrl = artworkUrl?.takeIf { ArtworkNormalizer.isRealImage(it) }
                var resolvedAlbum = safeAlbumInput?.takeIf { it.isNotBlank() }
                var preloadedBestMatch: YouTubeMusicTrack? = null

                if (!videoId.isNullOrBlank()) {
                    preloadedBestMatch = runCatching {
                        innerTube.fetchSongDetails(videoId)
                    }.getOrNull()
                }

                if (preloadedBestMatch == null && (resolvedArtworkUrl == null || resolvedAlbum == null)) {
                    preloadedBestMatch = runCatching {
                        innerTube.findBestMatch(effTitle, effArtistForLookup, prefetchStreams = false)
                    }.getOrNull()
                }

                if (preloadedBestMatch != null) {
                    val isPlausible = !videoId.isNullOrBlank() ||
                        TextMatch.isSafeTitleMatch(preloadedBestMatch.title, effTitle, effArtistForLookup)
                    if (!isPlausible) {
                        preloadedBestMatch = null
                    }
                }

                if (preloadedBestMatch != null) {
                    val cleanMatchArtist = preloadedBestMatch.artist
                        .takeUnless { ArtistHelper.isPlayCountOrStat(it) }
                    if (artistWasStat && cleanMatchArtist != null && cleanMatchArtist.isNotBlank()) {
                        safeArtist = cleanMatchArtist.trim()
                    }
                    if (resolvedArtworkUrl == null) {
                        resolvedArtworkUrl = preloadedBestMatch.artworkUrl?.takeIf { ArtworkNormalizer.isRealImage(it) }
                    }
                    if (resolvedAlbum == null) {
                        resolvedAlbum = preloadedBestMatch.album?.trim()
                            ?.takeUnless { ArtistHelper.isPlayCountOrStat(it) }
                            ?.takeIf { it.isNotBlank() }
                    }
                }
                if (resolvedAlbum != null) {
                    resolvedAlbum = resolvedAlbum?.trim()
                        ?.takeUnless { ArtistHelper.isPlayCountOrStat(it) }
                        ?.takeIf { it.isNotBlank() }
                }
                // Final sanitized values for tagging, filenames, folders and DB.
                // safeArtist may have been recovered above; effArtist was snapshotted
                // before, so recompute here.
                val finalTitle = effTitle
                val finalArtist = safeArtist?.trim()?.takeIf { it.isNotBlank() } ?: effArtist
                // DB key must never embed a counter string, otherwise one album
                // fans out into N artists/albums ("15 ml listens", "Track 3"...).
                val finalKey = makeDownloadKey(finalTitle, finalArtist)

                val artworkFallback = if (resolvedArtworkUrl == null) {
                    async(Dispatchers.IO) {
                        artworkRepository.resolve(finalTitle, finalArtist)
                        val cacheKey = ArtworkNormalizer.cacheKey(finalTitle, finalArtist)
                        artworkRepository.resolved.value[cacheKey]
                            ?.takeIf { ArtworkNormalizer.isRealImage(it) }
                            ?: kotlinx.coroutines.withTimeoutOrNull(3_500L) {
                                artworkRepository.resolved.first { it.containsKey(cacheKey) }[cacheKey]
                            }?.takeIf { ArtworkNormalizer.isRealImage(it) }
                    }
                } else {
                    null
                }

                // 1. Resolve source — respect user's download quality preference (Lossless tiers or YouTube Music)
                val misc = runCatching { settingsPreferences.settings.first() }.getOrDefault(MiscSettings())
                ensureDownloadStillAllowed()
                // Custom SAF folder (e.g. SD card): resolve once per download.
                // A stale grant (revoked permission / removed card) fails fast
                // with an actionable message instead of silently filling
                // internal storage the user explicitly moved away from.
                val customTreeUri = SafTreeFiles.parseTreeUri(misc.downloadTreeUri)
                if (customTreeUri != null && !SafTreeFiles.hasPersistedAccess(context, misc.downloadTreeUri)) {
                    val staleMsg = "Download folder unavailable — reselect it in Downloads → Download location"
                    updateProgress(
                        DownloadProgress(key = key, title = title, artist = artist, error = staleMsg),
                    )
                    runCatching { showErrorNotification(notifId, key, title, artist, staleMsg) }
                    return
                }
                val callerDurationMs = durationMs
                val requestedDownloadQuality = misc.downloadQuality
                val lossless = runLosslessStage(
                    key = key,
                    title = title,
                    artist = artist,
                    finalTitle = finalTitle,
                    finalArtist = finalArtist,
                    resolvedAlbum = resolvedAlbum,
                    requestedDownloadQuality = requestedDownloadQuality,
                    callerDurationMs = callerDurationMs,
                    preloadedBestMatch = preloadedBestMatch,
                    notifId = notifId,
                    onStage = { stage, notify -> updateStage(stage, notify) },
                    tracker = tracker,
                )
                var extension: String
                var mimeType: String
                var formatBadge: String
                var isLossless: Boolean
                var knownBitrateKbps: Int?
                var effectiveDurationMs: Long
                var resolvedYtVideoId: String?
                var moduleDescriptor: SegmentedStreamDescriptor?
                var moduleLicenseDeferred: Deferred<OfflineKeys?>?
                var dashIsFlacInMp4: Boolean
                var flacInMp4Badge: String?
                var dashManifestCodec: String
                var bytesReadTotal: Long
                var totalBytesRecorded: Long
                if (lossless != null) {
                    extension = lossless.extension
                    mimeType = lossless.mimeType
                    formatBadge = lossless.formatBadge
                    isLossless = lossless.isLossless
                    knownBitrateKbps = lossless.knownBitrateKbps
                    effectiveDurationMs = lossless.durationMs
                    moduleDescriptor = lossless.moduleDescriptor
                    moduleLicenseDeferred = lossless.moduleLicenseDeferred
                    dashIsFlacInMp4 = lossless.dashIsFlacInMp4
                    flacInMp4Badge = lossless.flacInMp4Badge
                    dashManifestCodec = lossless.dashManifestCodec
                    bytesReadTotal = lossless.bytesReadTotal
                    totalBytesRecorded = lossless.totalBytesRecorded
                    resolvedYtVideoId = videoId?.takeIf { it.isNotBlank() }
                } else {
                    val lookupArtist = safeArtist?.trim()?.takeIf { it.isNotBlank() } ?: ""
                    val fallback = runFallbackStage(
                        key = key,
                        title = title,
                        artist = artist,
                        finalTitle = finalTitle,
                        finalArtist = finalArtist,
                        lookupArtist = lookupArtist,
                        callerDurationMs = callerDurationMs,
                        preferLossless = requestedDownloadQuality == LosslessMusicApi.QUALITY_MAX_HI_RES ||
                            requestedDownloadQuality == LosslessMusicApi.QUALITY_HI_RES_96 ||
                            requestedDownloadQuality == LosslessMusicApi.QUALITY_CD_LOSSLESS,
                        explicitVideoId = videoId,
                        preloadedBestMatch = preloadedBestMatch,
                        notifId = notifId,
                        initialArtworkUrl = resolvedArtworkUrl,
                        initialAlbum = resolvedAlbum,
                        initialDurationMs = 0L,
                        initialKnownBitrateKbps = null,
                        jobStartedAtMs = jobStartedAtMs,
                        onStage = { stage, notify -> updateStage(stage, notify) },
                        tracker = tracker,
                    ) ?: return
                    extension = fallback.extension
                    mimeType = fallback.mimeType
                    formatBadge = fallback.formatBadge
                    isLossless = false
                    knownBitrateKbps = fallback.knownBitrateKbps
                    effectiveDurationMs = fallback.durationMs
                    resolvedArtworkUrl = fallback.resolvedArtworkUrl
                    resolvedAlbum = fallback.resolvedAlbum
                    resolvedYtVideoId = fallback.resolvedYtVideoId
                    moduleDescriptor = null
                    moduleLicenseDeferred = null
                    dashIsFlacInMp4 = false
                    flacInMp4Badge = null
                    dashManifestCodec = ""
                    bytesReadTotal = fallback.bytesReadTotal
                    totalBytesRecorded = fallback.totalBytesRecorded
                }

                // 3. Proactively start lyrics lookup concurrently with the download
                val shouldDownloadLyrics = runCatching {
                    settingsPreferences.settings.first().downloadLyrics
                }.getOrDefault(true)

                val lyricsDeferred = if (shouldDownloadLyrics) {
                    async(Dispatchers.IO) {
                        runCatching {
                            lyricsRepository.getLyrics(
                                title = finalTitle,
                                artist = finalArtist,
                                album = resolvedAlbum,
                                durationSeconds = null,
                            )
                        }.getOrNull()
                    }
                } else {
                    null
                }
                    val finalized = finalizeDownloadedAudio(
                        downloadedFile = tracker.temp ?: throw IOException("Downloaded file is missing"),
                        title = title,
                        artist = artist,
                        finalTitle = finalTitle,
                        finalArtist = finalArtist,
                        year = year,
                        moduleDescriptor = moduleDescriptor,
                        moduleLicenseDeferred = moduleLicenseDeferred,
                        initialExtension = extension,
                        initialMimeType = mimeType,
                        initialFormatBadge = formatBadge,
                        initialIsLossless = isLossless,
                        initialDurationMs = effectiveDurationMs,
                        initialResolvedAlbum = resolvedAlbum,
                        initialResolvedArtworkUrl = resolvedArtworkUrl,
                        preloadedBestMatch = preloadedBestMatch,
                        resolvedYtVideoId = resolvedYtVideoId,
                        initialDashIsFlacInMp4 = dashIsFlacInMp4,
                        flacInMp4BadgeInitial = flacInMp4Badge,
                        dashManifestCodec = dashManifestCodec,
                        shouldDownloadLyrics = shouldDownloadLyrics,
                        lyricsDeferred = lyricsDeferred,
                        artworkFallback = artworkFallback,
                        tracker = tracker,
                    )
                    publishAndPersistDownload(
                        key = key,
                        title = title,
                        artist = artist,
                        finalTitle = finalTitle,
                        finalArtist = finalArtist,
                        finalKey = finalKey,
                        year = year,
                        notifId = notifId,
                        jobStartedAtMs = jobStartedAtMs,
                        finalized = finalized,
                        moduleDescriptor = moduleDescriptor,
                        moduleLicenseDeferred = moduleLicenseDeferred,
                        misc = misc,
                        customTreeUri = customTreeUri,
                        knownBitrateKbpsInitial = knownBitrateKbps,
                        bytesReadTotal = bytesReadTotal,
                        totalBytesRecorded = totalBytesRecorded,
                        tracker = tracker,
                    )
            } catch (cancelled: CancellationException) {
                // Cancelled by user — clean up partial file
                tracker.uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                tracker.file?.let { runCatching { if (it.exists()) it.delete() } }
                notificationManager?.cancel(notifId)
                _downloads.update { it - key }
                FlightRecorder.record(
                    category = "DOWNLOAD",
                    action = "download.done",
                    target = "$title - $artist",
                    expected = "save '$title' by '$artist'",
                    actual = "cancelled",
                    result = "cancelled",
                )
            } catch (oom: OutOfMemoryError) {
                AppLog.e("TrackDownloadManager", "Out of memory downloading '$title' by '$artist'", oom)
                // Memory pressure (parallel ranges + decoded cover art) used
                // to escape as an uncaught Error and kill the whole process.
                // Fail just this download instead so the app survives.
                android.util.Log.e("TrackDownloadManager", "Out of memory downloading $title", oom)
                tracker.uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                tracker.file?.let { runCatching { if (it.exists()) it.delete() } }
                updateProgress(
                    DownloadProgress(
                        key = key,
                        title = title,
                        artist = artist,
                        error = "Not enough memory — close other apps and download one song at a time",
                    ),
                )
                recordFailedDownload(
                    key,
                    title,
                    artist,
                    "Not enough memory — close other apps and download one song at a time",
                )
                runCatching {
                    showErrorNotification(notifId, key, title, artist, "Not enough memory — retry one song at a time")
                }
                FlightRecorder.recordOutcome(
                    category = "DOWNLOAD",
                    action = "download.done",
                    expected = "save '$title' by '$artist'",
                    actual = "OutOfMemoryError while downloading",
                    target = "$title - $artist",
                    result = "oom",
                    durationMs = android.os.SystemClock.elapsedRealtime() - jobStartedAtMs,
                )
            } catch (error: Exception) {
                AppLog.e("TrackDownloadManager", "Download failed for '$title' by '$artist'", error)
                FlightRecorder.recordOutcome(
                    category = "DOWNLOAD",
                    action = "download.done",
                    expected = "save '$title' by '$artist'",
                    actual = "${error.javaClass.simpleName}: ${error.message.orEmpty().take(140)}",
                    target = "$title - $artist",
                    result = "err:${error.javaClass.simpleName}",
                    durationMs = android.os.SystemClock.elapsedRealtime() - jobStartedAtMs,
                )
                tracker.uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                tracker.file?.let { runCatching { if (it.exists()) it.delete() } }
                updateProgress(
                    DownloadProgress(
                        key = key,
                        title = title,
                        artist = artist,
                        error = error.localizedMessage ?: error.message ?: "Download failed",
                    ),
                )
                recordFailedDownload(
                    key,
                    title,
                    artist,
                    error.localizedMessage ?: error.message ?: "Download failed",
                )
                runCatching {
                    showErrorNotification(notifId, key, title, artist, error.localizedMessage ?: "Failed")
                }
            } finally {
                runCatching { downloadSlots.release() }
                activeKeys.remove(key)
                activeJobs.remove(key)
                activeUris.remove(key)
                activeFiles.remove(key)
                reconnectGenerations.remove(key)
                tracker.temp?.let { runCatching { if (it.exists()) it.delete() } }
            }
    }

    private suspend fun runLosslessStage(
        key: String,
        title: String,
        artist: String,
        finalTitle: String,
        finalArtist: String,
        resolvedAlbum: String?,
        requestedDownloadQuality: Int,
        callerDurationMs: Long?,
        preloadedBestMatch: YouTubeMusicTrack?,
        notifId: Int,
        onStage: (String, Boolean) -> Unit,
        tracker: DownloadFileTracker,
    ): LosslessStageResult? {
        val isYouTubeRequested = requestedDownloadQuality == LosslessMusicApi.QUALITY_YOUTUBE
        var resolvedUrl: String? = null
        var mimeType = "audio/flac"
        var extension = "flac"
        var formatBadge = "FLAC"
        var isLossless = false
        var knownBitrateKbps: Int? = null
        var durationMs = 0L
        var downloadHeaders = emptyMap<String, String>()
        var expectedContentLength: Long? = null
        var useParallelDownload = false
        var tempDownloadFile: File? = null
        fun updateStage(stage: String, notify: Boolean = false) {
            onStage(stage, notify)
        }
                // 1. Provider module (.lwp engine): progressive clear FLAC/MP3 or segmented DASH (Dolby Atmos / Tidal Hi-Res)
                var moduleDescriptor: SegmentedStreamDescriptor? = null
                var moduleLicenseDeferred: Deferred<OfflineKeys?>? = null
                var isDashModuleDownload = false
                var dashInitUrl: String? = null
                var dashMediaTemplate: String? = null
                var dashSegmentCount = 0
                var dashStartNumber = 1
                /** Real codec from the DASH manifest (`flac` / `mp4a.40.2` / `ec-3`). */
                var dashManifestCodec = ""
                /** Manifest really carries FLAC (so the .m4a wrapper should be unwrapped). */
                var dashIsFlacInMp4 = false
                /** Quality badge to use if a progressive .m4a turns out to hold FLAC. */
                var flacInMp4Badge: String? = null
                var bytesReadTotal = 0L
                var totalBytesRecorded = -1L
                var downloadSucceeded = false
                // Playback demotes Atmos to stereo on incapable devices; do
                // the same here so an Atmos request still yields playable
                // stereo FLAC instead of an unplayable spatial file.
                val atmosCapable by lazy { isAtmosCapableDevice() }
                if (!isYouTubeRequested && losslessMusicApi.isCoolingDown) {
                    android.util.Log.i(
                        "TrackDownloadManager",
                        "Lossless backend cooling down; '$finalTitle' goes straight to YouTube",
                    )
                    updateStage("YouTube • lossless cooling down", notify = true)
                }

                if (!isYouTubeRequested && !losslessMusicApi.isCoolingDown) {
                    updateStage("Finding lossless stream…")
                    // Single source of truth: same tier order as streaming
                    // (LosslessMusicApi.getQualityAttemptOrder). Rules:
                    // - YouTube requested: strict, never reaches here.
                    // - Atmos (28): atmos -> hi-res -> CD -> 320, then YouTube. Only path with 28.
                    // - Hi-Res (27/7): step DOWN only, never up to Atmos. YouTube last.
                    // - Lower tiers: preferred first, then higher above, then lower. Never Atmos.
                    // Data Saver (96k) is skipped unless explicitly chosen (YouTube beats it).
                    val qualitiesToAttempt =
                        LosslessMusicApi.getQualityAttemptOrder(requestedDownloadQuality)
                    for (downloadQuality in qualitiesToAttempt) {
                    // Spatial-tier veto: if the device cannot render spatial audio,
                    // fallback to stereo tiers unless the user explicitly configured
                    // Download Quality = Dolby Atmos.
                    if (downloadQuality == LosslessMusicApi.QUALITY_DOLBY_ATMOS &&
                        !atmosCapable &&
                        requestedDownloadQuality != LosslessMusicApi.QUALITY_DOLBY_ATMOS
                    ) {
                        android.util.Log.i(
                            "TrackDownloadManager",
                            "Atmos veto for $finalTitle by $finalArtist: device cannot render spatial; trying stereo tiers",
                        )
                        continue
                    }
                    try {
                        val expectedDurationSec = callerDurationMs?.takeIf { it > 0 }?.let { (it / 1000L).toInt() }
                            ?: preloadedBestMatch?.durationSeconds?.takeIf { it > 0 }
                        // One retry: a transient blip must not kill the tier.
                        var losslessStream: LosslessAudioStream? = null
                        for (resolveAttempt in 0..1) {
                            losslessStream = runCatching {
                                losslessMusicApi.resolveStream(
                                    title = finalTitle,
                                    artist = finalArtist,
                                    expectedDurationSeconds = expectedDurationSec,
                                    expectedAlbum = resolvedAlbum,
                                    preferredQuality = downloadQuality,
                                    isDownload = true,
                                )
                            }.getOrNull()
                            if (losslessStream != null) break
                            if (resolveAttempt == 0) delay(400)
                        }
                        if (losslessStream != null && losslessStream.url.isBlank()) losslessStream = null
                        // Duration guard: never store a different
                        // recording/edition under this song's name.
                        if (losslessStream != null && expectedDurationSec != null && expectedDurationSec > 0) {
                            val streamSec = losslessStream.durationSeconds
                            if (streamSec > 0 && kotlin.math.abs(streamSec - expectedDurationSec) > 45) {
                                android.util.Log.w(
                                    "TrackDownloadManager",
                                    "Lossless duration mismatch for $finalTitle by $finalArtist: want ${expectedDurationSec}s got ${streamSec}s; trying next tier",
                                )
                                losslessStream = null
                            }
                        }
                        if (losslessStream == null) {
                            android.util.Log.i(
                                "TrackDownloadManager",
                                "Lossless tier $downloadQuality missed for $finalTitle by $finalArtist; trying next tier",
                            )
                        }

                        if (losslessStream != null && losslessStream.url.isNotBlank()) {
                            knownBitrateKbps = losslessStream.bitrateKbps?.takeIf { it > 0 }
                            if (isDashUrl(losslessStream.url, losslessStream.mimeType)) {
                                val parsedDash = parseTidalDashManifest(losslessStream.url)
                                if (parsedDash != null) {
                                    val manifestCodec = parsedDash.codec.ifBlank { "flac" }
                                    // A stereo rendition served for an Atmos
                                    // request is fine (flac codec); a genuine
                                    // spatial manifest on an incapable device
                                    // is unplayable — cascade to stereo tiers.
                                    if (!atmosCapable &&
                                        requestedDownloadQuality != LosslessMusicApi.QUALITY_DOLBY_ATMOS &&
                                        (manifestCodec.startsWith("ec-3") ||
                                            manifestCodec.startsWith("eac3") ||
                                            manifestCodec.startsWith("ac-3"))
                                    ) {
                                        android.util.Log.w(
                                            "TrackDownloadManager",
                                            "Spatial manifest veto for $finalTitle by $finalArtist on incapable device; cascading to stereo tiers",
                                        )
                                        continue
                                    }
                                    val isAtmosStream = losslessStream.formatId == LosslessMusicApi.QUALITY_DOLBY_ATMOS ||
                                        manifestCodec.startsWith("ec-3") ||
                                        manifestCodec.startsWith("eac3") ||
                                        manifestCodec.startsWith("ac-3")
                                    val isFlacStream = manifestCodec.contains("flac")
                                    isDashModuleDownload = true
                                    dashInitUrl = parsedDash.initUrl
                                    dashMediaTemplate = parsedDash.mediaTemplate
                                    dashSegmentCount = parsedDash.segmentCount
                                    dashStartNumber = parsedDash.startNumber
                                    dashManifestCodec = manifestCodec
                                    dashIsFlacInMp4 = isFlacStream
                                    resolvedUrl = parsedDash.initUrl
                                    extension = "m4a"
                                    mimeType = "audio/mp4"
                                    val rateKHz = if (losslessStream.samplingRate > 1000.0) losslessStream.samplingRate / 1000.0 else losslessStream.samplingRate
                                    val depth = losslessStream.bitDepth.takeIf { it > 0 }
                                    formatBadge = when {
                                        isAtmosStream -> "DOLBY ATMOS"
                                        losslessStream.formatId == LosslessMusicApi.QUALITY_MP3_320 -> "320 kbps"
                                        losslessStream.formatId == LosslessMusicApi.QUALITY_DATA_SAVER -> "96 kbps"
                                        isFlacStream -> formatDetailedQualityBadge(depth, rateKHz)
                                        manifestCodec.startsWith("mp4a.40.5") -> "96 kbps"
                                        manifestCodec.startsWith("mp4a") -> "320 kbps"
                                        else -> "AAC"
                                    }
                                    isLossless = isAtmosStream || isFlacStream
                                    durationMs = (losslessStream.durationSeconds * 1000L).takeIf { it > 0 } ?: 0L
                                }
                            } else {
                                val isAtmosStream = losslessStream.formatId == LosslessMusicApi.QUALITY_DOLBY_ATMOS ||
                                    losslessStream.audioCodecOverride == "DOLBY ATMOS"
                                resolvedUrl = losslessStream.url
                                mimeType = losslessStream.mimeType.ifBlank { if (isAtmosStream) "audio/mp4" else "audio/flac" }
                                extension = when {
                                    mimeType.contains("mp3", ignoreCase = true) -> "mp3"
                                    isAtmosStream || mimeType.contains("mp4", ignoreCase = true) || mimeType.contains("m4a", ignoreCase = true) -> "m4a"
                                    mimeType.contains("aac", ignoreCase = true) -> "m4a"
                                    mimeType.contains("opus", ignoreCase = true) || mimeType.contains("ogg", ignoreCase = true) -> "opus"
                                    else -> "flac"
                                }
                                isLossless = !extension.equals("mp3", ignoreCase = true) &&
                                    !extension.equals("m4a", ignoreCase = true) &&
                                    !extension.equals("opus", ignoreCase = true) &&
                                    losslessStream.formatId != LosslessMusicApi.QUALITY_MP3_320 &&
                                    losslessStream.formatId != LosslessMusicApi.QUALITY_DATA_SAVER &&
                                    !mimeType.contains("aac", ignoreCase = true)
                                val rateKHz = if (losslessStream.samplingRate > 1000.0) losslessStream.samplingRate / 1000.0 else losslessStream.samplingRate
                                val depth = losslessStream.bitDepth.takeIf { it > 0 }
                                formatBadge = when {
                                    isAtmosStream -> "DOLBY ATMOS"
                                    losslessStream.formatId == LosslessMusicApi.QUALITY_MP3_320 -> "320 kbps"
                                    losslessStream.formatId == LosslessMusicApi.QUALITY_DATA_SAVER -> "96 kbps"
                                    isLossless -> formatDetailedQualityBadge(depth, rateKHz)
                                    else -> if (extension.equals("mp3", ignoreCase = true)) "MP3" else "AAC"
                                }
                                // Lossless tiers served as .m4a are FLAC in an MP4
                                // wrapper. The file is checked after download.
                                if (!isAtmosStream &&
                                    losslessStream.formatId != LosslessMusicApi.QUALITY_MP3_320 &&
                                    losslessStream.formatId != LosslessMusicApi.QUALITY_DATA_SAVER
                                ) {
                                    flacInMp4Badge = formatDetailedQualityBadge(depth, rateKHz)
                                    // Show the expected lossless quality in the progress
                                    // notification; it falls back to AAC if the check fails.
                                    if (extension == "m4a") formatBadge = flacInMp4Badge ?: formatBadge
                                }
                                durationMs = (losslessStream.durationSeconds * 1000L).takeIf { it > 0 } ?: 0L
                            }
                        }

                        val desc = if (resolvedUrl != null) null else runCatching {
                            moduleResolver.resolve(finalTitle, finalArtist, downloadQuality)
                        }.getOrNull()
                        if (desc != null && desc.stream.baseUrl.isNotBlank()) {
                            val s = desc.stream
                            val isAtmos = s.codec.equals("atmos", ignoreCase = true)
                            if ((s.type == "progressive" || s.segments.isEmpty()) && !isDashUrl(s.baseUrl, s.mimeType) && s.type != "dash_xml") {
                                resolvedUrl = s.baseUrl
                                downloadHeaders = desc.headers
                                mimeType = s.mimeType.ifBlank { "audio/flac" }
                                extension = when {
                                    s.codec.equals("mp3", ignoreCase = true) -> "mp3"
                                    s.codec.equals("aac", ignoreCase = true) -> "m4a"
                                    else -> "flac"
                                }
                                isLossless = !s.codec.equals("opus", ignoreCase = true) &&
                                    !s.codec.equals("mp3", ignoreCase = true) &&
                                    !s.codec.equals("aac", ignoreCase = true) &&
                                    !s.codec.contains("mp4a", ignoreCase = true)
                                val rateKHz = if (s.sampleRate > 1000) s.sampleRate / 1000.0 else s.sampleRate.toDouble()
                                val depth = s.bitDepth?.takeIf { it > 0 }
                                formatBadge = if (isLossless) {
                                    formatDetailedQualityBadge(depth, rateKHz)
                                } else s.codec.uppercase()
                                durationMs = desc.durationSec * 1000L
                            } else if (s.type == "dash_xml" || isDashUrl(s.baseUrl, s.mimeType)) {
                                val parsedDash = parseTidalDashManifest(s.baseUrl)
                                if (parsedDash != null) {
                                    // Trust the manifest's own codec, not the descriptor's
                                    // assumption. Tidal answers HI_RES/LOSSLESS with
                                    // FLAC-in-MP4 but LOW/HIGH with plain AAC (mp4a),
                                    // and the old code labelled every DASH download as
                                    // FLAC and named it .m4a either way — so a lossless
                                    // request could be stored as AAC while claiming FLAC.
                                    val manifestCodec = parsedDash.codec.ifBlank { s.codec.lowercase() }
                                    if (!atmosCapable &&
                                        requestedDownloadQuality != LosslessMusicApi.QUALITY_DOLBY_ATMOS &&
                                        (manifestCodec.startsWith("ec-3") ||
                                            manifestCodec.startsWith("eac3") ||
                                            manifestCodec.startsWith("ac-3"))
                                    ) {
                                        android.util.Log.w(
                                            "TrackDownloadManager",
                                            "Spatial module manifest veto for $finalTitle by $finalArtist on incapable device; cascading to stereo tiers",
                                        )
                                        continue
                                    }
                                    val isAtmosStream = isAtmos ||
                                        manifestCodec.startsWith("ec-3") ||
                                        manifestCodec.startsWith("eac3") ||
                                        manifestCodec.startsWith("ac-3")
                                    val isFlacStream = manifestCodec.contains("flac")
                                    isDashModuleDownload = true
                                    dashInitUrl = parsedDash.initUrl
                                    dashMediaTemplate = parsedDash.mediaTemplate
                                    dashSegmentCount = parsedDash.segmentCount
                                    dashStartNumber = parsedDash.startNumber
                                    dashManifestCodec = manifestCodec
                                    // Unwrap whenever the container really holds FLAC,
                                    // including Atmos-flagged releases: this backend serves
                                    // their stereo 24/96 FLAC rendition (never E-AC-3 JOC),
                                    // and an .m4a holding FLAC reads as AAC to players.
                                    dashIsFlacInMp4 = isFlacStream
                                    resolvedUrl = parsedDash.initUrl
                                    downloadHeaders = desc.headers
                                    extension = "m4a"
                                    mimeType = "audio/mp4"
                                    val rateKHz = if (s.sampleRate > 1000) s.sampleRate / 1000.0 else s.sampleRate.toDouble()
                                    val depth = s.bitDepth?.takeIf { it > 0 }
                                    formatBadge = when {
                                        isAtmosStream -> "DOLBY ATMOS"
                                        isFlacStream -> formatDetailedQualityBadge(depth, rateKHz)
                                        manifestCodec.startsWith("mp4a.40.5") -> "96 kbps"
                                        manifestCodec.startsWith("mp4a") -> "320 kbps"
                                        else -> "AAC"
                                    }
                                    isLossless = isAtmosStream || isFlacStream
                                    durationMs = desc.durationSec * 1000L
                                }
                            } else if (desc.drm != null && s.segments.isNotEmpty()) {
                                moduleDescriptor = desc
                                resolvedUrl = s.baseUrl
                                downloadHeaders = desc.headers
                                expectedContentLength = s.segments
                                    .mapNotNull { it.range.substringAfterLast("-").toLongOrNull() }
                                    .maxOrNull()?.plus(1)
                                useParallelDownload = true
                                extension = "m4a"
                                mimeType = "audio/mp4"
                                formatBadge = segBridge.audioBadge(desc)
                                isLossless = !s.codec.equals("opus", ignoreCase = true) &&
                                    !s.codec.equals("mp3", ignoreCase = true) &&
                                    !s.codec.equals("aac", ignoreCase = true) &&
                                    !s.codec.contains("mp4a", ignoreCase = true)
                                durationMs = desc.durationSec * 1000L
                                // Offline license in parallel with the bytes.
                                moduleLicenseDeferred = applicationScope.async(Dispatchers.IO) {
                                    runCatching { offlineLicense.acquire(desc) }.getOrNull()
                                }
                            }
                        }

                        if (resolvedUrl != null) {
                            val rawFile = File.createTempFile("dl_raw_", ".$extension", context.cacheDir)
                                tempDownloadFile = rawFile
                                tracker.temp = rawFile

                                if (isDashModuleDownload && dashInitUrl != null && dashMediaTemplate != null && dashSegmentCount > 0) {
                                    val dashResult = downloadDashSegmentsToTempFile(
                                        downloadKey = key,
                                        notificationId = notifId,
                                        title = title,
                                        artist = artist,
                                        formatBadge = formatBadge,
                                        initUrl = dashInitUrl!!,
                                        mediaTemplate = dashMediaTemplate!!,
                                        segmentCount = dashSegmentCount,
                                        startNumber = dashStartNumber,
                                        headers = downloadHeaders,
                                        target = rawFile,
                                    )
                                    bytesReadTotal = dashResult.bytesWritten
                                    totalBytesRecorded = bytesReadTotal
                                    // A truncated segment list used to be kept
                                    // as a successful (short) file. Fail loudly
                                    // instead so the next tier or YouTube gets
                                    // a chance — unless enough audio arrived
                                    // that the manifest simply over-declared.
                                    if (dashResult.stoppedEarly) {
                                        val minBytes = if (durationMs > 0) {
                                            (durationMs / 1000L) * 16_000L
                                        } else {
                                            256_000L
                                        }
                                        if (bytesReadTotal < minBytes) {
                                            throw IOException(
                                                "Incomplete DASH download for $title by $artist: " +
                                                    "${dashResult.completedSegments}/${dashResult.expectedSegments} segments",
                                            )
                                        }
                                        android.util.Log.w(
                                            "TrackDownloadManager",
                                            "DASH over-declared segments for $title by $artist " +
                                                "(${dashResult.completedSegments}/${dashResult.expectedSegments}); keeping ${bytesReadTotal} bytes",
                                        )
                                    }
                                } else {
                                    var lastProgress = 0
                                    var lastNotifTime = 0L
                                    var lastUnknownProgressBytes = 0L
                                    val progressLock = Any()
                                    val transfer = downloadToTempFile(
                                        downloadKey = key,
                                        url = checkNotNull(resolvedUrl),
                                        target = rawFile,
                                        requestHeaders = downloadHeaders,
                                        expectedContentLength = expectedContentLength,
                                        useParallelRanges = useParallelDownload,
                                        onConnectionStateChanged = { isWaiting ->
                                            _downloads.value[key]?.let { current ->
                                                val updated = current.copy(isWaitingForConnection = isWaiting)
                                                updateProgress(updated)
                                                runCatching {
                                                    showDownloadNotification(
                                                        notificationId = notifId,
                                                        downloadKey = key,
                                                        title = title,
                                                        artist = artist,
                                                        progress = updated.progressPercent,
                                                        isIndeterminate = updated.totalBytes <= 0L,
                                                        badgeText = updated.formatBadge,
                                                        isWaitingForConnection = isWaiting,
                                                    )
                                                }
                                            }
                                        },
                                    ) { downloadedBytes, totalBytes ->
                                        synchronized(progressLock) {
                                            val now = android.os.SystemClock.uptimeMillis()
                                            if (totalBytes > 0) {
                                                val progress = ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                                                if (progress > lastProgress) {
                                                    lastProgress = progress
                                                    updateProgress(
                                                        DownloadProgress(
                                                            key = key, title = title, artist = artist,
                                                            progressPercent = progress,
                                                            bytesDownloaded = downloadedBytes,
                                                            totalBytes = totalBytes,
                                                            formatBadge = formatBadge,
                                                        ),
                                                    )
                                                    if (progress == 100 || now - lastNotifTime >= 250L) {
                                                        lastNotifTime = now
                                                        runCatching {
                                                            showDownloadNotification(notifId, key, title, artist, progress, false, formatBadge)
                                                        }
                                                    }
                                                }
                                            } else if (downloadedBytes - lastUnknownProgressBytes >= 1024 * 1024) {
                                                lastUnknownProgressBytes = downloadedBytes
                                                val mbDown = String.format("%.1f MB", downloadedBytes / (1024.0 * 1024.0))
                                                updateProgress(
                                                    DownloadProgress(
                                                        key = key, title = title, artist = artist,
                                                        progressPercent = 0,
                                                        bytesDownloaded = downloadedBytes,
                                                        totalBytes = -1L,
                                                        formatBadge = "$formatBadge • $mbDown",
                                                    ),
                                                )
                                                if (now - lastNotifTime >= 500L) {
                                                    lastNotifTime = now
                                                    runCatching {
                                                        showDownloadNotification(notifId, key, title, artist, 0, true, formatBadge)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    val contentType = transfer.contentType.lowercase()
                                    if (contentType.contains("webm")) {
                                        extension = "webm"
                                        mimeType = "audio/webm"
                                        formatBadge = "WEBM OPUS"
                                    } else if (contentType.contains("ogg") || contentType.contains("opus")) {
                                        extension = "opus"
                                        mimeType = "audio/ogg"
                                        formatBadge = "OPUS"
                                    } else if (contentType.contains("mpeg") || contentType.contains("mp3")) {
                                        extension = "mp3"
                                        mimeType = "audio/mpeg"
                                        formatBadge = "MP3"
                                    } else if (contentType.contains("mp4") || contentType.contains("m4a") || contentType.contains("aac")) {
                                        extension = "m4a"
                                        mimeType = "audio/mp4"
                                        formatBadge = flacInMp4Badge ?: "M4A AAC"
                                    }
                                    bytesReadTotal = transfer.bytesDownloaded
                                    totalBytesRecorded = transfer.totalBytes
                                }

                                if (!isDashModuleDownload) {
                                    val detected = detectValidContainer(rawFile)
                                    if (detected != null) {
                                        extension = detected
                                        mimeType = when (detected) {
                                            "m4a" -> "audio/mp4"
                                            "webm" -> "audio/webm"
                                            "opus" -> "audio/ogg"
                                            "mp3" -> "audio/mpeg"
                                            "flac" -> "audio/flac"
                                            else -> mimeType
                                        }
                                    } else if (useParallelDownload && !hasExpectedContainer(rawFile, extension)) {
                                        throw IOException("Downloaded payload is not a valid ${extension.uppercase()} audio file")
                                    }
                                }
                                downloadSucceeded = true
                            }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (moduleError: Throwable) {
                        android.util.Log.w("TrackDownloadManager", "Download (quality=$downloadQuality) failed for $title by $artist; trying next tier or YouTube", moduleError)
                        moduleLicenseDeferred?.cancel()
                        moduleLicenseDeferred = null
                        moduleDescriptor = null
                        isDashModuleDownload = false
                        resolvedUrl = null
                        tempDownloadFile?.let { runCatching { if (it.exists()) it.delete() } }
                        tempDownloadFile = null
                        tracker.temp = null
                        downloadSucceeded = false
                        // Reset state for potential retry at lower quality
                        mimeType = "audio/flac"
                        extension = "flac"
                        // Depth is unknown again until the retry resolves one.
                        formatBadge = "FLAC"
                        isLossless = false
                        durationMs = 0L
                        downloadHeaders = emptyMap()
                        expectedContentLength = null
                        useParallelDownload = false
                        dashInitUrl = null
                        dashMediaTemplate = null
                        dashSegmentCount = 0
                        dashStartNumber = 1
                        dashManifestCodec = ""
                        dashIsFlacInMp4 = false
                        flacInMp4Badge = null
                        bytesReadTotal = 0L
                        totalBytesRecorded = -1L
                        continue
                    }
                    if (downloadSucceeded) break
                    } // end quality retry loop
                }
        if (!downloadSucceeded || tempDownloadFile == null) {
            moduleLicenseDeferred?.cancel()
            return null
        }
        return LosslessStageResult(
            tempFile = tempDownloadFile ?: return null,
            extension = extension,
            mimeType = mimeType,
            formatBadge = formatBadge,
            isLossless = isLossless,
            knownBitrateKbps = knownBitrateKbps,
            durationMs = durationMs,
            bytesReadTotal = bytesReadTotal,
            totalBytesRecorded = totalBytesRecorded,
            moduleDescriptor = moduleDescriptor,
            moduleLicenseDeferred = moduleLicenseDeferred,
            dashIsFlacInMp4 = dashIsFlacInMp4,
            flacInMp4Badge = flacInMp4Badge,
            dashManifestCodec = dashManifestCodec,
        )
    }

    private suspend fun runFallbackStage(
        key: String,
        title: String,
        artist: String,
        finalTitle: String,
        finalArtist: String,
        lookupArtist: String,
        callerDurationMs: Long?,
        preferLossless: Boolean,
        explicitVideoId: String?,
        preloadedBestMatch: YouTubeMusicTrack?,
        notifId: Int,
        initialArtworkUrl: String?,
        initialAlbum: String?,
        initialDurationMs: Long,
        initialKnownBitrateKbps: Int?,
        jobStartedAtMs: Long,
        onStage: (String, Boolean) -> Unit,
        tracker: DownloadFileTracker,
    ): FallbackStageResult? {
        var resolvedArtworkUrl = initialArtworkUrl
        var resolvedAlbum = initialAlbum
        var durationMs = initialDurationMs
        var knownBitrateKbps = initialKnownBitrateKbps
        var resolvedUrl: String? = null
        var downloadHeaders = emptyMap<String, String>()
        var expectedContentLength: Long? = null
        var useParallelDownload = false
        var tempDownloadFile: File? = null
        var extension = "m4a"
        var mimeType = "audio/mp4"
        var formatBadge = "AUDIO"
        var isLossless = false
        var bytesReadTotal = 0L
        var totalBytesRecorded = -1L
        var downloadSucceeded = false
        var resolvedYtVideoId: String? = explicitVideoId?.takeIf { it.isNotBlank() }
        fun updateStage(stage: String, notify: Boolean = false) {
            onStage(stage, notify)
        }
                // 2. Fallback to YouTube Music if module was not requested or module download failed
                // A failed YouTube transfer (URL expired, refused mid-file, bad
                // payload) is retried on a fresh resolve: reporting the stream
                // cools its client down, so the next pass lands on another one.
                // It used to skip the song after the first stream failed.
                var ytAttempt = 0
                val rejectedYtStreams = mutableSetOf<String>()
                var failedYtStream: com.lastwave.app.data.music.YouTubeAudioStream? = null
                while (!downloadSucceeded) {
                    ytAttempt++
                    failedYtStream = null
                    try {
                        updateStage("Finding YouTube stream…", notify = true)
                        // Same path as playback (SimpMusic/Metrolist/ArchiveTune style):
                        // explicit videoId first, then cached/broad search candidates.
                        // Never single-shot strict match — search more, try each.
                        // Budgeted so one wedged track cannot hold a
                        // download slot and stall the batch queue.
                        val ytResolveBudgetMs = 60_000L
                        val candidateTracks = linkedMapOf<String, YouTubeMusicTrack>()
                        val isPlausibleTrack: (YouTubeMusicTrack) -> Boolean = { track ->
                            isPlausibleDownloadCandidate(
                                candidate = track,
                                title = finalTitle,
                                artist = lookupArtist,
                                expectedDurationMs = callerDurationMs,
                                explicitVideoId = explicitVideoId,
                            )
                        }
                        // A row that just played already proved which upload is
                        // the right recording. Reuse that identity before any
                        // strict catalog search: the search can reject an upload
                        // playback accepted (e.g. an official video whose title
                        // carries a featured-artist clause).
                        // "If it played, it can be downloaded": remember the exact
                        // stream (YouTube id or direct provider URL) the last
                        // successful playback resolved. Only reused on the first
                        // attempt so a stale URL cannot block the normal search.
                        val playedMemory = if (ytAttempt == 1) {
                            PlaybackSourceMemory.recent(finalTitle, finalArtist)
                        } else null
                        val memoryStream = playedMemory
                            ?.takeIf { it.youtubeVideoId == null && it.url.startsWith("http") }
                            ?.let { memory ->
                                val mime = memory.mimeType.ifBlank { "audio/mpeg" }
                                val losslessMemory = memory.losslessFormatId == LosslessMusicApi.QUALITY_MAX_HI_RES ||
                                    memory.losslessFormatId == LosslessMusicApi.QUALITY_HI_RES_96 ||
                                    memory.losslessFormatId == LosslessMusicApi.QUALITY_CD_LOSSLESS ||
                                    mime.contains("flac", ignoreCase = true)
                                android.util.Log.i(
                                    "TrackDownloadManager",
                                    "Reusing playback source for $finalTitle by $finalArtist (mime=$mime lossless=$losslessMemory)",
                                )
                                com.lastwave.app.data.music.YouTubeAudioStream(
                                    videoId = "memory:${finalTitle.hashCode()}",
                                    url = memory.url,
                                    itag = null,
                                    mimeType = mime,
                                    codec = memory.audioCodec,
                                    bitrate = (memory.bitrateKbps ?: 0) * 1000,
                                    sampleRateHz = 44_100,
                                    durationMs = callerDurationMs,
                                    contentLength = null,
                                    isAdaptive = false,
                                    clientProfile = if (memory.isHls) {
                                        "SOUNDCLOUD_HLS"
                                    } else if (losslessMemory) {
                                        "LOSSLESS_MEMORY"
                                    } else {
                                        "PLAYBACK_MEMORY"
                                    },
                                    authScope = "memory",
                                    requestHeaders = memory.requestHeaders.filterKeys {
                                        !it.equals("User-Agent", ignoreCase = true)
                                    },
                                    userAgent = memory.requestHeaders.entries
                                        .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                                        ?.value ?: DOWNLOAD_USER_AGENT,
                                )
                            }
                        val recentlyPlayedId = innerTube.recentPlaybackVideoId(finalTitle, finalArtist)
                            ?: runCatching {
                                com.lastwave.app.playback.resolve.BeatMatchVerifier.confirmedVideoIdFor(
                                    previewUrl = null,
                                    trackKey = com.lastwave.app.playback.resolve.BeatMatchVerifier.trackKey(finalTitle, finalArtist),
                                )
                            }.getOrNull()
                            ?: playedMemory?.youtubeVideoId
                        recentlyPlayedId?.takeIf { it.isNotBlank() }?.let { playedId ->
                            candidateTracks.putIfAbsent(
                                playedId,
                                preloadedBestMatch?.takeIf { it.videoId == playedId }
                                    ?: YouTubeMusicTrack(
                                        videoId = playedId,
                                        title = finalTitle,
                                        artist = finalArtist,
                                    ),
                            )
                            if (playedId != explicitVideoId) {
                                android.util.Log.i(
                                    "TrackDownloadManager",
                                    "Reusing playback identity $playedId for $finalTitle by $finalArtist",
                                )
                            }
                        }
                        var trustedExplicitId: String? = null
                        explicitVideoId?.takeIf { it.isNotBlank() }?.let { explicit ->
                            // Pinned playlist rows from older versions can carry a
                            // wrong id (e.g. "MONTAGEM SANTA FÈ" for "MONTAGEM
                            // SANTA FE 2"). Verify the stored id's metadata with
                            // the same strict gate before trusting it; reject and
                            // rematch when it describes a different recording.
                            val playableMetadata = if (explicit == recentlyPlayedId) {
                                null
                            } else {
                                runCatching {
                                    kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                                        innerTube.fetchSongDetails(explicit)
                                    }
                                }.getOrNull()
                            }
                            val metadataMatches = explicit == recentlyPlayedId ||
                                playableMetadata == null ||
                                isPlausibleDownloadCandidate(
                                    candidate = playableMetadata.copy(videoId = explicit),
                                    title = finalTitle,
                                    artist = lookupArtist,
                                    expectedDurationMs = callerDurationMs,
                                    explicitVideoId = null,
                                )
                            if (metadataMatches) {
                                trustedExplicitId = explicit
                                candidateTracks[explicit] =
                                    preloadedBestMatch?.takeIf { match -> match.videoId == explicit }
                                        ?: YouTubeMusicTrack(videoId = explicit, title = finalTitle, artist = finalArtist)
                            } else {
                                android.util.Log.w(
                                    "TrackDownloadManager",
                                    "Rejected stored videoId $explicit for $finalTitle by $finalArtist " +
                                        "('${playableMetadata?.title}' by '${playableMetadata?.artist}', " +
                                        "${playableMetadata?.durationSeconds}s); rematching",
                                )
                                FlightRecorder.record(
                                    category = "DOWNLOAD",
                                    action = "download.rematch",
                                    target = "$finalTitle - $finalArtist",
                                    detail = "rejectedVideoId=$explicit candidate='${playableMetadata?.title}' by '${playableMetadata?.artist}'",
                                    result = "rematching",
                                )
                            }
                        }
                        preloadedBestMatch?.takeIf(isPlausibleTrack)?.let { match ->
                            candidateTracks.putIfAbsent(match.videoId, match)
                        }
                        // Broad search is capped inside (10 merged candidates);
                        // the 60s resolve budget below bounds the slow path.
                        runCatching {
                            innerTube.findDownloadCandidates(
                                finalTitle,
                                lookupArtist,
                                expectedDurationMs = callerDurationMs,
                            )
                        }.getOrDefault(emptyList()).filter(isPlausibleTrack).forEach { track ->
                            candidateTracks.putIfAbsent(track.videoId, track)
                        }
                        // YouTube (not just YouTube Music) search: official
                        // uploads whose metadata the strict YTM catalog gate
                        // rejects still make valid download sources. Require a
                        // safe title match, or a verified artist plus a runtime
                        // that is not a different recording.
                        if (candidateTracks.size < 2) {
                            runCatching {
                                innerTube.searchVideos("$finalTitle $lookupArtist".trim(), limit = 12)
                            }.getOrDefault(emptyList())
                                .asSequence()
                                .filter { track ->
                                    track.videoId.isNotBlank() &&
                                        track.videoId !in candidateTracks &&
                                        isPlausibleTrack(track)
                                }
                                .sortedByDescending { track ->
                                    TextMatch.matchScore(track, finalTitle, lookupArtist, callerDurationMs)
                                }
                                .take(4)
                                .forEach { track -> candidateTracks.putIfAbsent(track.videoId, track) }
                        }
                        // Last resort: legacy single strict match (kept for metadata only).
                        if (candidateTracks.isEmpty()) {
                            runCatching {
                                innerTube.findBestMatch(
                                    finalTitle,
                                    lookupArtist,
                                    prefetchStreams = false,
                                    expectedDurationMs = callerDurationMs,
                                )
                            }.getOrNull()?.takeIf(isPlausibleTrack)?.let { track ->
                                candidateTracks.putIfAbsent(track.videoId, track)
                            }
                        }
                        val trustedCandidateIds = buildSet {
                            listOfNotNull(recentlyPlayedId, trustedExplicitId, preloadedBestMatch?.videoId)
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                                .forEach(::add)
                        }
                        val orderedCandidates = candidateTracks.values.sortedWith(
                            compareBy<YouTubeMusicTrack> { track ->
                                when {
                                    track.videoId in trustedCandidateIds -> 0
                                    TextMatch.isCatalogCandidate(
                                        candidate = track,
                                        title = finalTitle,
                                        artist = lookupArtist,
                                        expectedDurationMs = callerDurationMs,
                                        allowLabelRuntimeOverride = true,
                                    ) -> 1
                                    else -> 2
                                }
                            }.thenByDescending { track ->
                                TextMatch.matchScore(track, finalTitle, lookupArtist, callerDurationMs)
                            },
                        )
                        // Last source before giving up: Audius serves a
                        // complete 320 kbps MP3, and unlike YouTube it does not
                        // need a video identity. Strict title + artist match
                        // keeps this from downloading a different recording.
                        // A stream that already played for this song (Audius,
                        // SoundCloud, lossless add-on, Jamendo, Internet Archive,
                        // manual URL...) downloads directly — no search needed.
                        // A source that just played for this exact song always wins over
                        // freshly searched candidates: it is proven to be the right recording.
                        val directMemoryStream = memoryStream
                        val audiusTrack = if (candidateTracks.isEmpty() && directMemoryStream == null) {
                            runCatching {
                                kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                                    audiusApi.findBest(finalTitle, lookupArtist, callerDurationMs)
                                }
                            }.getOrNull()
                        } else {
                            null
                        }
                        val audiusStream = audiusTrack?.let { track ->
                            com.lastwave.app.data.music.YouTubeAudioStream(
                                videoId = "audius:${track.id}",
                                url = track.streamUrl,
                                itag = null,
                                mimeType = "audio/mpeg",
                                codec = "mp3",
                                bitrate = 320_000,
                                sampleRateHz = 44_100,
                                durationMs = track.durationMs,
                                contentLength = null,
                                isAdaptive = false,
                                clientProfile = "AUDIUS",
                                authScope = "anonymous",
                                requestHeaders = emptyMap(),
                                userAgent = DOWNLOAD_USER_AGENT,
                            )
                        }
                        if (audiusStream != null) {
                            android.util.Log.i(
                                "TrackDownloadManager",
                                "Using Audius fallback (${audiusTrack?.title} by ${audiusTrack?.artist}) for $finalTitle",
                            )
                            if (resolvedArtworkUrl == null) {
                                resolvedArtworkUrl = audiusTrack?.artworkUrl
                            }
                            if (resolvedAlbum == null) {
                                resolvedAlbum = audiusTrack?.album?.takeIf { it.isNotBlank() }
                            }
                            if (durationMs <= 0L) {
                                durationMs = audiusTrack?.durationMs ?: 0L
                            }
                        }
                        var pickedStream: com.lastwave.app.data.music.YouTubeAudioStream? = directMemoryStream ?: audiusStream
                        var soundCloudTrack: SoundCloudApi.Track? = null
                        if (pickedStream == null && candidateTracks.isEmpty()) {
                            // SoundCloud carries many underground funk/phonk
                            // edits that never enter YouTube's strict search top results.
                            val scTrack = runCatching {
                                kotlinx.coroutines.withTimeoutOrNull(6_000L) {
                                    soundCloudApi.findBest(finalTitle, lookupArtist, callerDurationMs)
                                }
                            }.getOrNull()
                            if (scTrack != null) {
                                soundCloudTrack = scTrack
                                pickedStream = scTrack.toDownloadStream()
                                android.util.Log.i(
                                    "TrackDownloadManager",
                                    "Using SoundCloud fallback (${scTrack.title} by ${scTrack.uploader}, ${scTrack.bitrateKbps}kbps) for $finalTitle",
                                )
                                if (resolvedArtworkUrl == null) resolvedArtworkUrl = scTrack.artworkUrl
                                if (durationMs <= 0L) durationMs = scTrack.durationMs
                            }
                        }
                        if (pickedStream == null && candidateTracks.isEmpty()) {
                            // Jamendo public catalog: full MP3/OGG and often true FLAC.
                            val jamendoTrack = runCatching {
                                kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                                    jamendoApi.findBest(finalTitle, lookupArtist, callerDurationMs, preferLossless)
                                }
                            }.getOrNull()
                            if (jamendoTrack != null) {
                                pickedStream = jamendoTrack.toDownloadStream()
                                if (resolvedArtworkUrl == null) resolvedArtworkUrl = jamendoTrack.artworkUrl
                                if (resolvedAlbum == null) resolvedAlbum = jamendoTrack.album?.takeIf { it.isNotBlank() }
                                if (durationMs <= 0L) durationMs = jamendoTrack.durationMs
                                android.util.Log.i(
                                    "TrackDownloadManager",
                                    "Using Jamendo fallback (${jamendoTrack.title} by ${jamendoTrack.artist}, " +
                                        "${if (jamendoTrack.isLossless) "FLAC" else "${jamendoTrack.bitrateKbps ?: 0}kbps"}) for $finalTitle",
                                )
                            }
                        }
                        if (pickedStream == null && candidateTracks.isEmpty()) {
                            // Internet Archive: live/classical/public-domain recordings, often FLAC.
                            val archiveTrack = runCatching {
                                kotlinx.coroutines.withTimeoutOrNull(6_000L) {
                                    internetArchiveApi.findBest(finalTitle, lookupArtist, callerDurationMs, preferLossless)
                                }
                            }.getOrNull()
                            if (archiveTrack != null) {
                                pickedStream = archiveTrack.toDownloadStream()
                                if (durationMs <= 0L) archiveTrack.durationMs?.takeIf { it > 0L }?.let { durationMs = it }
                                android.util.Log.i(
                                    "TrackDownloadManager",
                                    "Using Internet Archive fallback (${archiveTrack.identifier}/${archiveTrack.fileName}, ${archiveTrack.codec}) for $finalTitle",
                                )
                            }
                        }
                        if (candidateTracks.isEmpty() && pickedStream == null) {
                            throw IOException(
                                "No downloadable source found for $finalTitle by $finalArtist " +
                                    "(tried lossless add-ons, YouTube Music, YouTube, Audius, SoundCloud, Jamendo, Internet Archive)",
                            )
                        }
                        var chosenTrack: YouTubeMusicTrack? = null
                        var lastResolveError: Throwable? = null
                        // Parallel resolves queue on one local cipher until their budgets
                        // expire, and bursts of player requests invite the bot check.
                        // Only resolving is limited here; transfers still run in parallel.
                        if (pickedStream == null) {
                        youtubeResolveGate.acquire()
                        try {
                            val ytFallbackStartMs = android.os.SystemClock.elapsedRealtime()
                            for (resolveRound in 0..1) {
                                for (candidateTrack in orderedCandidates) {
                                    val candidateId = candidateTrack.videoId
                                    if (android.os.SystemClock.elapsedRealtime() - ytFallbackStartMs > ytResolveBudgetMs) {
                                        android.util.Log.w(
                                            "TrackDownloadManager",
                                            "YouTube resolve budget exhausted for $finalTitle by $finalArtist; skipping remaining candidates",
                                        )
                                        break
                                    }
                                    pickedStream = try {
                                        innerTube.resolveDownloadCandidate(candidateId, rejectedYtStreams) {
                                            ytResolveBudgetMs - (android.os.SystemClock.elapsedRealtime() - ytFallbackStartMs)
                                        }
                                    } catch (error: Exception) {
                                        currentCoroutineContext().ensureActive()
                                        lastResolveError = error
                                        null
                                    }
                                    if (pickedStream != null) {
                                        resolvedYtVideoId = candidateId
                                        chosenTrack = candidateTrack
                                        break
                                    }
                                }
                                if (pickedStream != null ||
                                    android.os.SystemClock.elapsedRealtime() - ytFallbackStartMs > ytResolveBudgetMs
                                ) {
                                    break
                                }
                                // One more pass for a dropped connection or a brief failure.
                                if (resolveRound == 0) awaitNetworkForResolveRetry()
                            }
                        } finally {
                            youtubeResolveGate.release()
                        }
                        }
                        val resolvedStream = pickedStream ?: run {
                            // YouTube candidates existed but every rendition
                            // failed (age gate, region, dead upload). Audius
                            // needs no video identity and can still deliver the
                            // complete song instead of failing the download.
                            android.util.Log.i(
                                "TrackDownloadManager",
                                "YouTube candidates failed for $finalTitle by $finalArtist; trying Audius",
                            )
                            val fallback = runCatching {
                                kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                                    audiusApi.findBest(finalTitle, lookupArtist, callerDurationMs)
                                }
                            }.getOrNull()
                            fallback?.let { track ->
                                if (resolvedArtworkUrl == null) resolvedArtworkUrl = track.artworkUrl
                                if (resolvedAlbum == null) {
                                    resolvedAlbum = track.album?.trim()
                                        ?.takeUnless { ArtistHelper.isPlayCountOrStat(it) }
                                        ?.takeIf { it.isNotBlank() }
                                }
                                if (durationMs <= 0L) durationMs = track.durationMs ?: 0L
                                com.lastwave.app.data.music.YouTubeAudioStream(
                                    videoId = "audius:${track.id}",
                                    url = track.streamUrl,
                                    itag = null,
                                    mimeType = "audio/mpeg",
                                    codec = "mp3",
                                    bitrate = 320_000,
                                    sampleRateHz = 44_100,
                                    durationMs = track.durationMs,
                                    contentLength = null,
                                    isAdaptive = false,
                                    clientProfile = "AUDIUS",
                                    authScope = "anonymous",
                                    requestHeaders = emptyMap(),
                                    userAgent = DOWNLOAD_USER_AGENT,
                                )
                            } ?: run {
                                android.util.Log.i(
                                    "TrackDownloadManager",
                                    "Audius missed for $finalTitle by $finalArtist; trying SoundCloud",
                                )
                                val scTrack = runCatching {
                                    kotlinx.coroutines.withTimeoutOrNull(6_000L) {
                                        soundCloudApi.findBest(finalTitle, lookupArtist, callerDurationMs)
                                    }
                                }.getOrNull()
                                if (scTrack != null) {
                                    soundCloudTrack = scTrack
                                    if (resolvedArtworkUrl == null) resolvedArtworkUrl = scTrack.artworkUrl
                                    if (durationMs <= 0L) durationMs = scTrack.durationMs
                                    android.util.Log.i(
                                        "TrackDownloadManager",
                                        "Using SoundCloud fallback (${scTrack.title} by ${scTrack.uploader}, ${scTrack.bitrateKbps}kbps) for $finalTitle",
                                    )
                                    scTrack.toDownloadStream()
                                } else run {
                                    val jamendoTrack = runCatching {
                                        kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                                            jamendoApi.findBest(finalTitle, lookupArtist, callerDurationMs, preferLossless)
                                        }
                                    }.getOrNull()
                                    if (jamendoTrack != null) {
                                        if (resolvedArtworkUrl == null) resolvedArtworkUrl = jamendoTrack.artworkUrl
                                        if (resolvedAlbum == null) resolvedAlbum = jamendoTrack.album?.takeIf { it.isNotBlank() }
                                        if (durationMs <= 0L) durationMs = jamendoTrack.durationMs
                                        android.util.Log.i(
                                            "TrackDownloadManager",
                                            "Using Jamendo fallback (${jamendoTrack.title} by ${jamendoTrack.artist}) for $finalTitle",
                                        )
                                        jamendoTrack.toDownloadStream()
                                    } else run {
                                        val archiveTrack = runCatching {
                                            kotlinx.coroutines.withTimeoutOrNull(6_000L) {
                                                internetArchiveApi.findBest(finalTitle, lookupArtist, callerDurationMs, preferLossless)
                                            }
                                        }.getOrNull()
                                        if (archiveTrack != null) {
                                            if (durationMs <= 0L) archiveTrack.durationMs?.takeIf { it > 0L }?.let { durationMs = it }
                                            android.util.Log.i(
                                                "TrackDownloadManager",
                                                "Using Internet Archive fallback (${archiveTrack.identifier}, ${archiveTrack.codec}) for $finalTitle",
                                            )
                                            archiveTrack.toDownloadStream()
                                        } else null
                                    }
                                }
                            }
                        } ?: throw (lastResolveError ?: IOException(
                            "No downloadable source found for $finalTitle by $finalArtist " +
                                "(tried lossless add-ons, YouTube Music, YouTube, Audius, SoundCloud, Jamendo, Internet Archive)",
                        ))
                        failedYtStream = resolvedStream
                        if (resolvedArtworkUrl == null) {
                            resolvedArtworkUrl = (chosenTrack?.artworkUrl ?: preloadedBestMatch?.artworkUrl)
                                ?.takeIf { ArtworkNormalizer.isRealImage(it) }
                        }
                        if (resolvedAlbum == null) resolvedAlbum = (chosenTrack?.album ?: preloadedBestMatch?.album)?.trim()
                            ?.takeUnless { ArtistHelper.isPlayCountOrStat(it) }
                            ?.takeIf { it.isNotBlank() }
                        val ytStream = resolvedStream
                        knownBitrateKbps = when {
                            ytStream.clientProfile == "AUDIUS" -> 320
                            ytStream.clientProfile == "SOUNDCLOUD_HLS" ||
                                ytStream.clientProfile == "SOUNDCLOUD" -> {
                                soundCloudTrack?.bitrateKbps?.takeIf { it > 0 }
                                    ?: ((ytStream.bitrate + 500) / 1000).takeIf { it > 0 }
                                    ?: knownBitrateKbps
                            }
                            ytStream.bitrate > 0 -> (ytStream.bitrate + 500) / 1000
                            else -> knownBitrateKbps
                        }
                        resolvedUrl = ytStream.url
                        // The URL is bound to the client that minted it: send that
                        // client's User-Agent, as playback does, or googlevideo 403s.
                        downloadHeaders = ytStream.requestHeaders.let { headers ->
                            if (headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) headers
                            else headers + ("User-Agent" to ytStream.userAgent)
                        }
                        expectedContentLength = ytStream.contentLength
                            ?: runCatching { Uri.parse(ytStream.url).getQueryParameter("clen")?.toLongOrNull() }.getOrNull()
                        if (durationMs <= 0L) {
                            val candidateMs = pickedStream?.durationMs
                                ?: (chosenTrack?.durationSeconds?.takeIf { it > 0 }?.times(1000L))
                                ?: (preloadedBestMatch?.durationSeconds?.takeIf { it > 0 }?.times(1000L))
                            if (candidateMs != null && candidateMs > 0L) {
                                durationMs = candidateMs
                            }
                        }
                        // Audius serves a normal progressive file and does not
                        // guarantee byte-range support; keep it on the single
                        // connection path.
                        useParallelDownload = ytStream.clientProfile != "AUDIUS" &&
                            ytStream.clientProfile != "SOUNDCLOUD_HLS" &&
                            ytStream.clientProfile != "SOUNDCLOUD"
                        val rawMime = ytStream.mimeType.orEmpty().lowercase()
                        if (rawMime.contains("flac")) {
                            // True lossless from Jamendo, Internet Archive, a
                            // lossless add-on or a played lossless source.
                            extension = "flac"
                            mimeType = "audio/flac"
                            formatBadge = "FLAC"
                        } else if (rawMime.contains("mp4") || rawMime.contains("m4a") || rawMime.contains("aac")) {
                            extension = "m4a"
                            mimeType = "audio/mp4"
                            formatBadge = "M4A AAC"
                        } else if (rawMime.contains("webm")) {
                            extension = "webm"
                            mimeType = "audio/webm"
                            formatBadge = "WEBM OPUS"
                        } else if (rawMime.contains("ogg") || rawMime.contains("opus")) {
                            extension = "opus"
                            mimeType = "audio/ogg"
                            formatBadge = "OPUS"
                        } else if (rawMime.contains("mpeg") || rawMime.contains("mp3")) {
                            extension = "mp3"
                            mimeType = "audio/mpeg"
                            formatBadge = "MP3"
                        } else {
                            extension = "m4a"
                            mimeType = "audio/mp4"
                            formatBadge = "AUDIO"
                        }
                        isLossless = rawMime.contains("flac")

                        val rawFile = File.createTempFile("dl_raw_", ".$extension", context.cacheDir)
                        tempDownloadFile = rawFile
                        tracker.temp = rawFile

                        var lastProgress = 0
                        var lastNotifTime = 0L
                        var lastUnknownProgressBytes = 0L
                        val progressLock = Any()
                        val transfer = if (ytStream.clientProfile == "SOUNDCLOUD_HLS") {
                            var lastScUpdate = 0L
                            soundCloudApi.downloadHls(
                                m3u8Url = checkNotNull(resolvedUrl),
                                target = rawFile,
                                userAgent = DOWNLOAD_USER_AGENT,
                                onProgress = { downloadedBytes, _ ->
                                    val now = android.os.SystemClock.uptimeMillis()
                                    if (now - lastScUpdate >= 500L) {
                                        lastScUpdate = now
                                        val mbDown = String.format("%.1f MB", downloadedBytes / (1024.0 * 1024.0))
                                        updateProgress(
                                            DownloadProgress(
                                                key = key, title = title, artist = artist,
                                                progressPercent = 0,
                                                bytesDownloaded = downloadedBytes,
                                                totalBytes = -1L,
                                                formatBadge = "$formatBadge  $mbDown",
                                            ),
                                        )
                                        runCatching {
                                            showDownloadNotification(notifId, key, title, artist, 0, true, formatBadge)
                                        }
                                    }
                                },
                            )
                        } else {
                        downloadToTempFile(
                            downloadKey = key,
                            url = checkNotNull(resolvedUrl),
                            target = rawFile,
                            requestHeaders = downloadHeaders,
                            expectedContentLength = expectedContentLength,
                            useParallelRanges = useParallelDownload,
                            onConnectionStateChanged = { isWaiting ->
                                _downloads.value[key]?.let { current ->
                                    val updated = current.copy(isWaitingForConnection = isWaiting)
                                    updateProgress(updated)
                                    runCatching {
                                        showDownloadNotification(
                                            notificationId = notifId,
                                            downloadKey = key,
                                            title = title,
                                            artist = artist,
                                            progress = updated.progressPercent,
                                            isIndeterminate = updated.totalBytes <= 0L,
                                            badgeText = updated.formatBadge,
                                            isWaitingForConnection = isWaiting,
                                        )
                                    }
                                }
                            },
                        ) { downloadedBytes, totalBytes ->
                            synchronized(progressLock) {
                                val now = android.os.SystemClock.uptimeMillis()
                                if (totalBytes > 0) {
                                    val progress = ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                                    if (progress > lastProgress) {
                                        lastProgress = progress
                                        updateProgress(
                                            DownloadProgress(
                                                key = key, title = title, artist = artist,
                                                progressPercent = progress,
                                                bytesDownloaded = downloadedBytes,
                                                totalBytes = totalBytes,
                                                formatBadge = formatBadge,
                                            ),
                                        )
                                        if (progress == 100 || now - lastNotifTime >= 250L) {
                                            lastNotifTime = now
                                            runCatching {
                                                showDownloadNotification(notifId, key, title, artist, progress, false, formatBadge)
                                            }
                                        }
                                    }
                                } else if (downloadedBytes - lastUnknownProgressBytes >= 1024 * 1024) {
                                    lastUnknownProgressBytes = downloadedBytes
                                    val mbDown = String.format("%.1f MB", downloadedBytes / (1024.0 * 1024.0))
                                    updateProgress(
                                        DownloadProgress(
                                            key = key, title = title, artist = artist,
                                            progressPercent = 0,
                                            bytesDownloaded = downloadedBytes,
                                            totalBytes = -1L,
                                            formatBadge = "$formatBadge • $mbDown",
                                        ),
                                    )
                                    if (now - lastNotifTime >= 500L) {
                                        lastNotifTime = now
                                        runCatching {
                                            showDownloadNotification(notifId, key, title, artist, 0, true, formatBadge)
                                        }
                                    }
                                }
                            }
                        }
                        }
                        val contentType = transfer.contentType.lowercase()
                        if (contentType.contains("webm")) {
                            extension = "webm"
                            mimeType = "audio/webm"
                            formatBadge = "WEBM OPUS"
                        } else if (contentType.contains("ogg") || contentType.contains("opus")) {
                            extension = "opus"
                            mimeType = "audio/ogg"
                            formatBadge = "OPUS"
                        } else if (contentType.contains("mpeg") || contentType.contains("mp3")) {
                            extension = "mp3"
                            mimeType = "audio/mpeg"
                            formatBadge = "MP3"
                        } else if (contentType.contains("mp4") || contentType.contains("m4a") || contentType.contains("aac")) {
                            extension = "m4a"
                            mimeType = "audio/mp4"
                            formatBadge = "M4A AAC"
                        }
                        bytesReadTotal = transfer.bytesDownloaded
                        totalBytesRecorded = transfer.totalBytes

                        extension = validateDownloadedAudio(rawFile)
                        mimeType = when (extension) {
                            "m4a" -> "audio/mp4"
                            "webm" -> "audio/webm"
                            "opus" -> "audio/ogg"
                            "mp3" -> "audio/mpeg"
                            "flac" -> "audio/flac"
                            else -> mimeType
                        }
                        // A completed transfer can still be a container whose
                        // audio payload stops seconds before the catalog
                        // runtime. Reject it here so the retry loop picks a
                        // different rendition instead of storing a song that
                        // will always cut its tail off.
                        if (durationMs > 5_000L) {
                            val measuredMs = measureAudioDurationMs(rawFile)
                            if (measuredMs > 0L && durationMs - measuredMs > 2_500L) {
                                throw IOException(
                                    "Downloaded audio ends ${(durationMs - measuredMs) / 1_000L}s early " +
                                        "(${measuredMs}ms of ${durationMs}ms)",
                                )
                            }
                        }
                        downloadSucceeded = true
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (ytError: Exception) {
                        tempDownloadFile?.let { runCatching { if (it.exists()) it.delete() } }
                        tempDownloadFile = null
                        tracker.temp = null
                        val rejected = failedYtStream
                        if (ytAttempt < YT_DOWNLOAD_ATTEMPTS) {
                            android.util.Log.w(
                                "TrackDownloadManager",
                                "YouTube download failed for $title by $artist (attempt $ytAttempt); re-resolving",
                                ytError,
                            )
                            if (rejected != null) {
                                rejectedYtStreams += rejected.downloadRenditionKey()
                                runCatching { innerTube.reportPlaybackFailure(rejected.videoId, rejected) }
                            } else {
                                awaitNetworkForResolveRetry()
                            }
                            continue
                        }
                        // Surface the real reason (no match vs no stream vs
                        // network) so a playable song never shows a generic skip.
                        val reason = ytError.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "Stream unavailable"
                        val shortReason = if (reason.length > 90) reason.take(90) + "…" else reason
                        android.util.Log.w("TrackDownloadManager", "YouTube download failed for $title by $artist: $reason", ytError)
                        FlightRecorder.recordOutcome(
                            category = "DOWNLOAD",
                            action = "download.done",
                            expected = "save '$title' by '$artist'",
                            actual = "Skipped: $shortReason",
                            target = "$title - $artist",
                            result = "skipped",
                            durationMs = android.os.SystemClock.elapsedRealtime() - jobStartedAtMs,
                        )
                        tempDownloadFile?.let { runCatching { if (it.exists()) it.delete() } }
                        tempDownloadFile = null
                        tracker.temp = null
                        updateProgress(
                            DownloadProgress(
                                key = key,
                                title = title,
                                artist = artist,
                                progressPercent = 0,
                                error = "Skipped: $shortReason",
                            ),
                        )
                        recordFailedDownload(key, finalTitle, finalArtist, "Skipped: $shortReason")
                        runCatching {
                            showErrorNotification(notifId, key, title, artist, "Skipped: $shortReason")
                        }
                        return null
                    }
                }
        return FallbackStageResult(
            tempFile = tempDownloadFile ?: throw IOException("Downloaded file is missing"),
            extension = extension,
            mimeType = mimeType,
            formatBadge = formatBadge,
            knownBitrateKbps = knownBitrateKbps,
            durationMs = durationMs,
            bytesReadTotal = bytesReadTotal,
            totalBytesRecorded = totalBytesRecorded,
            resolvedArtworkUrl = resolvedArtworkUrl,
            resolvedAlbum = resolvedAlbum,
            resolvedYtVideoId = resolvedYtVideoId,
        )
    }

    private suspend fun finalizeDownloadedAudio(
        downloadedFile: File,
        title: String,
        artist: String,
        finalTitle: String,
        finalArtist: String,
        year: String?,
        moduleDescriptor: SegmentedStreamDescriptor?,
        moduleLicenseDeferred: Deferred<OfflineKeys?>?,
        initialExtension: String,
        initialMimeType: String,
        initialFormatBadge: String,
        initialIsLossless: Boolean,
        initialDurationMs: Long,
        initialResolvedAlbum: String?,
        initialResolvedArtworkUrl: String?,
        preloadedBestMatch: YouTubeMusicTrack?,
        resolvedYtVideoId: String?,
        initialDashIsFlacInMp4: Boolean,
        flacInMp4BadgeInitial: String?,
        dashManifestCodec: String,
        shouldDownloadLyrics: Boolean,
        lyricsDeferred: Deferred<LyricsResult?>?,
        artworkFallback: Deferred<String?>?,
        tracker: DownloadFileTracker,
    ): FinalizedAudio {
        var extension = initialExtension
        var mimeType = initialMimeType
        var formatBadge = initialFormatBadge
        var isLossless = initialIsLossless
        var durationMs = initialDurationMs
        var resolvedAlbum = initialResolvedAlbum
        var resolvedArtworkUrl = initialResolvedArtworkUrl
        var dashIsFlacInMp4 = initialDashIsFlacInMp4
        var flacInMp4Badge: String? = flacInMp4BadgeInitial
        tracker.temp = downloadedFile
                    var currentAudioFile = downloadedFile

                    // Losslessly remux WebM Opus into standard Ogg Opus for universal player & tag compatibility
                    if (extension == "webm") {
                        val opusFile = File.createTempFile("dl_remux_", ".opus", context.cacheDir)
                        if (WebmOpusRemuxer.remux(currentAudioFile, opusFile)) {
                            currentAudioFile.delete()
                            currentAudioFile = opusFile
                            tracker.temp = opusFile
                            extension = "opus"
                            mimeType = "audio/ogg"
                            formatBadge = "OPUS"
                        } else {
                            opusFile.delete()
                        }
                    }

                    // 2b. Tidal lossless DASH is FLAC carried inside MP4. Users who
                    // asked for FLAC expect a real .flac file, and an .m4a holding
                    // FLAC reads as "AAC" to players and tag tools. Unwrap the
                    // container losslessly — STREAMINFO from the dfLa box plus the
                    // raw frames from every mdat; nothing is decoded or re-encoded,
                    // so 24-bit hi-res stays bit-exact. On failure the .m4a is kept
                    // rather than losing a completed download.
                    // Addon streams can also be progressive FLAC-in-MP4 (served
                    // as audio/mp4), so check the file and not only the manifest.
                    // The bytes decide Atmos: the addon can omit its atmos flag
                    // (codec defaults to "flac") and the loopback always answers
                    // audio/mp4, which used to relabel E-AC-3 as FLAC or "M4A AAC".
                    if (extension == "m4a" && Mp4FlacRemuxer.isMp4Spatial(currentAudioFile)) {
                        formatBadge = "DOLBY ATMOS"
                        flacInMp4Badge = null
                        dashIsFlacInMp4 = false
                    }
                    val progressiveFlacInMp4 = !dashIsFlacInMp4 && extension == "m4a" &&
                        flacInMp4Badge != null && Mp4FlacRemuxer.isMp4Flac(currentAudioFile)
                    if (progressiveFlacInMp4) {
                        isLossless = true
                        formatBadge = flacInMp4Badge ?: "FLAC"
                    } else if (!dashIsFlacInMp4 && extension == "m4a" && flacInMp4Badge != null) {
                        // Lossless tier, but the file really is AAC.
                        isLossless = false
                        formatBadge = "M4A AAC"
                    }
                    if ((dashIsFlacInMp4 || progressiveFlacInMp4) && extension == "m4a") {
                        val nativeFlac = File.createTempFile("dl_flac_", ".flac", context.cacheDir)
                        if (Mp4FlacRemuxer.remux(currentAudioFile, nativeFlac)) {
                            runCatching { currentAudioFile.delete() }
                            currentAudioFile = nativeFlac
                            tracker.temp = nativeFlac
                            extension = "flac"
                            mimeType = "audio/flac"
                            isLossless = true
                        } else {
                            runCatching { nativeFlac.delete() }
                            android.util.Log.w(
                                "TrackDownloadManager",
                                "FLAC unwrap failed for $title by $artist (codec=$dashManifestCodec); keeping .m4a",
                            )
                        }
                    }

                    // 3a. Served clear? The box-walk proves no sample-encryption
                    // boxes anywhere: bytes are already pure playable audio.
                    // Skip transcode, license and sidecar entirely.
                    val moduleClear = moduleDescriptor?.takeIf { it.drm != null }?.let { desc ->
                        desc.stream.type != "progressive" &&
                            !Mp4EncryptionScanner.isEncrypted(currentAudioFile)
                    } == true

                    // 3b. Module DRM: transcode decrypted PCM into true FLAC so the
                    // stored file plays in any local player. Any failure falls
                    // through to the license-persisted encrypted path below.
                    var transcodedFlac: File? = null
                    val transcodeDesc = moduleDescriptor?.takeIf { it.drm != null && !moduleClear }?.takeIf { desc ->
                        // Extension decides; missing/unreachable policy keeps current behavior.
                        try {
                            moduleResolver.shouldTranscode(desc)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            true
                        }
                    }
                    if (transcodeDesc != null) {
                        val transResult = try {
                            flacTranscoder.transcodeToFlac(
                                sourceFile = currentAudioFile,
                                descriptor = transcodeDesc,
                                title = finalTitle,
                                artist = finalArtist,
                                album = resolvedAlbum,
                                artworkUri = resolvedArtworkUrl,
                            )
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            null
                        }
                        transcodedFlac = transResult?.file
                        if (transcodedFlac != null) {
                            runCatching { currentAudioFile.delete() }
                            currentAudioFile = transcodedFlac
                            tracker.temp = transcodedFlac
                            moduleLicenseDeferred?.cancel()
                            extension = "flac"
                            mimeType = "audio/flac"
                            formatBadge = try {
                                moduleResolver.badgeFor(transcodeDesc, segBridge.audioBadge(transcodeDesc))
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (_: Exception) {
                                segBridge.audioBadge(transcodeDesc)
                            }
                            isLossless = true
                        }
                    }

                    val safeFilename = sanitizeFilename("$finalArtist - $finalTitle") + ".$extension"

                    // 4. Resolve exact audio duration from downloaded file
                    val durationRetriever = android.media.MediaMetadataRetriever()
                    try {
                        durationRetriever.setDataSource(currentAudioFile.absolutePath)
                        val durStr = durationRetriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                        durStr?.toLongOrNull()?.takeIf { it > 0 }?.let { durationMs = it }
                        if (resolvedAlbum.isNullOrBlank()) {
                            resolvedAlbum = durationRetriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM)
                                ?.takeIf(String::isNotBlank)
                        }
                    } catch (_: Exception) {
                    } finally {
                        runCatching { durationRetriever.release() }
                    }

                    // 5. Complete lyrics resolution (using concurrent result or duration-assisted fallback)
                    var hasLyrics = false
                    var syncedLyrics: String? = null
                    var plainLyrics: String? = null
                    var lrcPath: String? = null

                    if (shouldDownloadLyrics) {
                        var lyricsRecord = lyricsDeferred?.await()
                        if (lyricsRecord !is LyricsResult.Success && durationMs > 0) {
                            lyricsRecord = runCatching {
                                lyricsRepository.getLyrics(
                                    title = finalTitle,
                                    artist = finalArtist,
                                    album = resolvedAlbum,
                                    durationSeconds = (durationMs / 1000).toInt(),
                                )
                            }.getOrNull()
                        }

                        if (lyricsRecord is LyricsResult.Success) {
                            val lyrics = lyricsRecord
                            syncedLyrics = lyrics.lines.takeIf { lyrics.isSynced && it.isNotEmpty() }
                                ?.joinToString("\n") { line ->
                                    val timeMs = line.timeMs.coerceAtLeast(0L)
                                    String.format(java.util.Locale.ROOT, "[%02d:%02d.%02d]%s",
                                        timeMs / 60_000, timeMs / 1_000 % 60, timeMs / 10 % 100, line.text)
                                }
                            plainLyrics = lyrics.plainLyrics?.takeIf(String::isNotBlank)
                                ?: lyrics.lines.takeIf { it.isNotEmpty() }?.joinToString("\n") { it.text }
                            hasLyrics = !(syncedLyrics.isNullOrBlank() && plainLyrics.isNullOrBlank())
                        }
                    }

                    if (resolvedArtworkUrl == null) {
                        // await() outside runCatching used to fail the whole
                        // download when the artwork fetch itself threw.
                        resolvedArtworkUrl = runCatching { artworkFallback?.await() }.getOrNull()
                    } else {
                        artworkFallback?.cancel()
                    }
                    if (resolvedArtworkUrl == null) {
                        // Last resort (SimpMusic/Metrolist style): prefer YouTube Music thumbnail if available,
                        // otherwise the YouTube thumbnail for the exact downloaded video.
                        val ytMusicThumb = preloadedBestMatch?.artworkUrl?.takeIf {
                            ArtworkNormalizer.isRealImage(it) && ArtworkNormalizer.isYtMusicThumbnail(it)
                        }
                        resolvedArtworkUrl = ytMusicThumb
                            ?: preloadedBestMatch?.artworkUrl?.takeIf { ArtworkNormalizer.isRealImage(it) }
                            ?: resolvedYtVideoId?.takeIf { it.isNotBlank() }?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }
                    }

                    // 4. Embed metadata, cover art AND lyrics directly into the
                    // downloaded audio file (container-aware: Vorbis comments +
                    // PICTURE for FLAC/Opus, Matroska tags for WebM,
                    // iTunes atoms for M4A, ID3v2.3 otherwise).
                    val metadataEmbedded = audioTagWriter.embedMetadata(
                        audioFile = currentAudioFile,
                        title = finalTitle,
                        artist = finalArtist,
                        album = resolvedAlbum,
                        artworkUrl = resolvedArtworkUrl,
                        artworkFallbackUrl = preloadedBestMatch?.artworkUrl,
                        lyrics = if (shouldDownloadLyrics) (syncedLyrics ?: plainLyrics) else null,
                        year = year,
                    )
                    if (!metadataEmbedded) {
                        android.util.Log.w("TrackDownloadManager", "Could not safely embed audio metadata; preserving audio file")
                    }

                    // 4b. Finalize fragmented MP4 indexing (Atmos & AAC .m4a):
                    // Patch duration into mvhd/mdhd and append Movie Fragment Random
                    // Access (mfra) index so ExoPlayer and external players can seek.
                    if (extension.equals("m4a", ignoreCase = true) || extension.equals("mp4", ignoreCase = true)) {
                        Fmp4IndexBuilder.finalizeFmp4(currentAudioFile, durationMs)
                    }
        return FinalizedAudio(
            audioFile = currentAudioFile,
            extension = extension,
            mimeType = mimeType,
            formatBadge = formatBadge,
            isLossless = isLossless,
            durationMs = durationMs,
            resolvedAlbum = resolvedAlbum,
            resolvedArtworkUrl = resolvedArtworkUrl,
            hasLyrics = hasLyrics,
            syncedLyrics = syncedLyrics,
            plainLyrics = plainLyrics,
            shouldDownloadLyrics = shouldDownloadLyrics,
            metadataEmbedded = metadataEmbedded,
            transcodedFlac = transcodedFlac,
            moduleClear = moduleClear,
        )
    }

    private suspend fun publishAndPersistDownload(
        key: String,
        title: String,
        artist: String,
        finalTitle: String,
        finalArtist: String,
        finalKey: String,
        year: String?,
        notifId: Int,
        jobStartedAtMs: Long,
        finalized: FinalizedAudio,
        moduleDescriptor: SegmentedStreamDescriptor?,
        moduleLicenseDeferred: Deferred<OfflineKeys?>?,
        misc: MiscSettings,
        customTreeUri: Uri?,
        knownBitrateKbpsInitial: Int?,
        bytesReadTotal: Long,
        totalBytesRecorded: Long,
        tracker: DownloadFileTracker,
    ) {
        val currentAudioFile = finalized.audioFile
        val extension = finalized.extension
        val mimeType = finalized.mimeType
        val formatBadge = finalized.formatBadge
        val isLossless = finalized.isLossless
        val durationMs = finalized.durationMs
        val resolvedAlbum = finalized.resolvedAlbum
        val resolvedArtworkUrl = finalized.resolvedArtworkUrl
        val hasLyrics = finalized.hasLyrics
        val syncedLyrics = finalized.syncedLyrics
        val plainLyrics = finalized.plainLyrics
        val metadataEmbedded = finalized.metadataEmbedded
        val shouldDownloadLyrics = finalized.shouldDownloadLyrics
        val transcodedFlac = finalized.transcodedFlac
        val moduleClear = finalized.moduleClear
        val safeFilename = sanitizeFilename("$finalArtist - $finalTitle") + ".$extension"
        var knownBitrateKbps = knownBitrateKbpsInitial
        var lrcPath: String? = null
                    // 5. Transfer tagged file to public storage / MediaStore
                    val dirName = sanitizeDownloadFolderName(misc.downloadFolder)
                    val subpath = downloadSubpath(
                        artist = finalArtist,
                        album = resolvedAlbum,
                        year = year,
                        structure = misc.downloadStructure,
                        useAlbumArtist = misc.useAlbumArtistForFolders,
                        primaryOnly = misc.primaryArtistOnly,
                    )
                    ensureDownloadStillAllowed()
                    val (destStream, uri, file) = openPublicOutputStream(
                        filename = safeFilename,
                        mimeType = mimeType,
                        title = finalTitle,
                        artist = finalArtist,
                        album = resolvedAlbum,
                        year = year,
                        durationMs = durationMs,
                        dirName = dirName,
                        subpath = subpath,
                        treeUri = customTreeUri,
                    )
                    tracker.uri = uri
                    tracker.file = file
                    if (uri != null) activeUris[key] = uri
                    if (file != null) activeFiles[key] = file

                    val taggedFileLength = currentAudioFile.length()
                    val copiedBytes = currentAudioFile.inputStream().use { input ->
                        destStream.use { output ->
                            val copied = input.copyTo(output, DOWNLOAD_BUFFER_SIZE)
                            output.flush()
                            if (output is FileOutputStream) output.fd.sync()
                            copied
                        }
                    }
                    if (copiedBytes != taggedFileLength) {
                        throw IOException("Public file copy truncated: received $copiedBytes of $taggedFileLength bytes")
                    }

                    // 6. Mark public MediaStore file as finished (IS_PENDING = 0)
                    finalizePublicFile(uri)
                    if (file != null) {
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(file.absolutePath),
                            arrayOf(mimeType),
                            null,
                        )
                    }

                    val publicMusicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), dirName)
                    val publicSubdir = if (subpath.isNotBlank()) File(publicMusicDir, subpath) else publicMusicDir
                    val expectedPublicFile = File(publicSubdir, safeFilename)
                    val finalPath = file?.absolutePath
                        ?: expectedPublicFile.takeIf { it.exists() && it.length() > 0 }?.absolutePath
                        ?: uri?.toString()
                        ?: expectedPublicFile.absolutePath


                // 7. Also write the sidecar .lrc companion file for players that read them.
                // Stop before creating lyrics or the database row if a wipe has
                // cancelled this worker; the wipe joins us before it deletes rows.
                ensureDownloadStillAllowed()
                    val lyricsText = syncedLyrics ?: plainLyrics
                    if (!lyricsText.isNullOrBlank()) {
                        val lrcFilename = sanitizeFilename("$finalArtist - $finalTitle") + ".lrc"
                        lrcPath = writePublicCompanionFile(lrcFilename, lyricsText, "text/plain", dirName, subpath, customTreeUri)
                    }

                if (knownBitrateKbps == null && !isLossless && durationMs > 5_000L && bytesReadTotal > 0L) {
                    knownBitrateKbps = ((bytesReadTotal * 8L) / (durationMs / 1_000L) / 1_000L)
                        .toInt().takeIf { it > 0 }
                }

                // 6. Persist to Room database (finalKey never embeds counters,
                // so one album can no longer fan out into N artists/albums).
                val entity = DownloadedTrackEntity(
                    trackKey = finalKey,
                    title = finalTitle,
                    artist = finalArtist,
                    album = resolvedAlbum.orEmpty(),
                    artworkUrl = resolvedArtworkUrl,
                    filePath = finalPath,
                    mediaStoreUri = uri?.toString(),
                    fileSizeBytes = currentAudioFile.length(),
                    formatBadge = formatBadge,
                    durationMs = durationMs,
                    bitrateKbps = knownBitrateKbps?.takeIf { it > 0 },
                    isLossless = isLossless,
                    hasLyrics = hasLyrics,
                    syncedLyrics = syncedLyrics,
                    plainLyrics = plainLyrics,
                    lrcFilePath = lrcPath,
                    downloadedAtMillis = System.currentTimeMillis(),
                )
                downloadedTrackDao.insert(entity)
                unhideFromHistory(entity)

                // 6b. Module DRM: persist offline keys + sidecar so the encrypted
                // file plays without network. Skipped when transcoding already
                // produced a plain FLAC, or the bytes arrived clear (3a).
                if (moduleDescriptor?.drm != null && transcodedFlac == null && !moduleClear) {
                    val drm = moduleDescriptor!!.drm!!
                    val keys = try {
                        moduleLicenseDeferred?.await()
                    } catch (_: Exception) {
                        null
                    } ?: throw IOException("Offline license refused by provider; retry while online")
                    val withKeys = moduleDescriptor!!.copy(drm = drm.copy(keySetIdB64 = keys.keySetIdB64))
                    moduleManager.writeOfflineSidecar(
                        finalTitle, finalArtist,
                        OfflineSidecar(
                            descriptorJson = moduleManager.encodeDescriptor(withKeys),
                            keySetIdB64 = keys.keySetIdB64,
                            licenseUrl = drm.licenseUrl,
                            licenseExpiresAtMs = keys.licenseExpiresAtMs,
                            audioFilePath = finalPath,
                            mediaStoreUri = uri?.toString().orEmpty(),
                            bytes = currentAudioFile.length(),
                            downloadedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }

                forgetPendingDownload(key)
                updateProgress(
                    DownloadProgress(
                        key = key,
                        title = finalTitle,
                        artist = finalArtist,
                        progressPercent = 100,
                        bytesDownloaded = bytesReadTotal,
                        totalBytes = if (totalBytesRecorded > 0) totalBytesRecorded else bytesReadTotal,
                        formatBadge = formatBadge,
                        isFinished = true,
                    ),
                )

                // Surface missing extras honestly instead of silently:
                // the file is fine, but the user sees what didn't attach.
                val missingExtras = buildList {
                    if (shouldDownloadLyrics && !hasLyrics) add("no lyrics")
                    if (resolvedArtworkUrl == null) add("no art")
                    if (!metadataEmbedded) add("untagged")
                }
                if (missingExtras.isNotEmpty()) {
                    android.util.Log.w(
                        "TrackDownloadManager",
                        "Download complete with missing extras for $finalTitle by $finalArtist: ${missingExtras.joinToString()}",
                    )
                }
                val completedBadge = if (missingExtras.isEmpty()) formatBadge else {
                    "$formatBadge • ${missingExtras.joinToString(" + ")}"
                }
                FlightRecorder.recordOutcome(
                    category = "DOWNLOAD",
                    action = "download.done",
                    expected = "save '$title' by '$artist'",
                    actual = "saved '${File(finalPath).name}' badge='$formatBadge'" +
                        if (missingExtras.isEmpty()) "" else " missing=${missingExtras.joinToString("+")}",
                    target = "$finalTitle - $finalArtist",
                    detail = "bytes=$bytesReadTotal",
                    result = if (missingExtras.isEmpty()) "ok" else "ok_partial",
                    durationMs = android.os.SystemClock.elapsedRealtime() - jobStartedAtMs,
                )
                runCatching { showCompletedNotification(notifId, finalTitle, finalArtist, completedBadge) }
    }

    internal fun updateProgress(progress: DownloadProgress) {
        _downloads.update { it + (progress.key to progress) }
    }

    sealed interface DeleteDownloadResult {
        object Deleted : DeleteDownloadResult

        /** The file belongs to another app; the user has to confirm the delete. */
        class NeedsUserConsent(val request: android.content.IntentSender) : DeleteDownloadResult

        object Failed : DeleteDownloadResult
    }

    sealed interface ClearAllDownloadsResult {
        object Cleared : ClearAllDownloadsResult

        data class NeedsUserConsent(
            val request: android.content.IntentSender,
            val tracks: List<DownloadedTrackEntity>,
        ) : ClearAllDownloadsResult

        object Failed : ClearAllDownloadsResult
    }

}

private fun SoundCloudApi.Track.toDownloadStream(): com.lastwave.app.data.music.YouTubeAudioStream =
    com.lastwave.app.data.music.YouTubeAudioStream(
        videoId = "soundcloud:$id",
        url = streamUrl,
        itag = null,
        mimeType = mimeType,
        codec = if (isHls) "aac" else mimeType.substringAfter('/', "mpeg"),
        bitrate = bitrateKbps * 1000,
        sampleRateHz = 44_100,
        durationMs = durationMs,
        contentLength = null,
        isAdaptive = isHls,
        clientProfile = if (isHls) "SOUNDCLOUD_HLS" else "SOUNDCLOUD",
        authScope = "anonymous",
        requestHeaders = emptyMap(),
        userAgent = TrackDownloadManager.DOWNLOAD_USER_AGENT,
    )

private fun JamendoApi.Track.toDownloadStream(): com.lastwave.app.data.music.YouTubeAudioStream =
    com.lastwave.app.data.music.YouTubeAudioStream(
        videoId = "jamendo:$id",
        url = url,
        itag = null,
        mimeType = mimeType,
        codec = codec.lowercase(),
        bitrate = (bitrateKbps ?: 0) * 1000,
        sampleRateHz = 44_100,
        durationMs = durationMs,
        contentLength = null,
        isAdaptive = false,
        clientProfile = "JAMENDO",
        authScope = "anonymous",
        requestHeaders = emptyMap(),
        userAgent = TrackDownloadManager.DOWNLOAD_USER_AGENT,
    )

private fun InternetArchiveApi.Track.toDownloadStream(): com.lastwave.app.data.music.YouTubeAudioStream =
    com.lastwave.app.data.music.YouTubeAudioStream(
        videoId = "archive:$identifier:$fileName",
        url = url,
        itag = null,
        mimeType = mimeType,
        codec = codec.lowercase(),
        bitrate = (bitrateKbps ?: 0) * 1000,
        sampleRateHz = 44_100,
        durationMs = durationMs,
        contentLength = null,
        isAdaptive = false,
        clientProfile = "ARCHIVE",
        authScope = "anonymous",
        requestHeaders = emptyMap(),
        userAgent = TrackDownloadManager.DOWNLOAD_USER_AGENT,
    )


private data class LosslessStageResult(
    val tempFile: File,
    val extension: String,
    val mimeType: String,
    val formatBadge: String,
    val isLossless: Boolean,
    val knownBitrateKbps: Int?,
    val durationMs: Long,
    val bytesReadTotal: Long,
    val totalBytesRecorded: Long,
    val moduleDescriptor: SegmentedStreamDescriptor?,
    val moduleLicenseDeferred: Deferred<OfflineKeys?>?,
    val dashIsFlacInMp4: Boolean,
    val flacInMp4Badge: String?,
    val dashManifestCodec: String,
)

private data class FallbackStageResult(
    val tempFile: File,
    val extension: String,
    val mimeType: String,
    val formatBadge: String,
    val knownBitrateKbps: Int?,
    val durationMs: Long,
    val bytesReadTotal: Long,
    val totalBytesRecorded: Long,
    val resolvedArtworkUrl: String?,
    val resolvedAlbum: String?,
    val resolvedYtVideoId: String?,
)

private data class FinalizedAudio(
    val audioFile: File,
    val extension: String,
    val mimeType: String,
    val formatBadge: String,
    val isLossless: Boolean,
    val durationMs: Long,
    val resolvedAlbum: String?,
    val resolvedArtworkUrl: String?,
    val hasLyrics: Boolean,
    val syncedLyrics: String?,
    val plainLyrics: String?,
    val shouldDownloadLyrics: Boolean,
    val metadataEmbedded: Boolean,
    val transcodedFlac: File?,
    val moduleClear: Boolean,
)

private class DownloadFileTracker {
    var uri: Uri? = null
    var file: File? = null
    var temp: File? = null
}
