package com.lastwave.app

import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import coil.EventListener
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.annotation.ExperimentalCoilApi
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.lastwave.app.data.local.CacheStoragePolicy
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.data.repository.ThemeRepository
import com.lastwave.app.widget.WidgetUpdater
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

@HiltAndroidApp
class LastWaveApplication : Application(), ImageLoaderFactory {

    @Inject lateinit var themeRepository: dagger.Lazy<ThemeRepository>
    @Inject lateinit var applicationScope: CoroutineScope
    @Inject lateinit var okHttpClient: dagger.Lazy<okhttp3.OkHttpClient>
    @Inject lateinit var streamExtractor: dagger.Lazy<com.lastwave.app.data.music.YouTubeStreamExtractor>
    @Inject lateinit var innerTubeMusicApi: dagger.Lazy<com.lastwave.app.data.music.InnerTubeMusicApi>
    @Inject lateinit var ytMusicSyncManager: dagger.Lazy<com.lastwave.app.data.ytmusic.YtMusicSyncManager>
    @Inject lateinit var ytMusicLibraryManager: dagger.Lazy<com.lastwave.app.data.ytmusic.YtMusicLibraryManager>
    @Inject lateinit var ytMusicHistorySyncManager: dagger.Lazy<com.lastwave.app.data.ytmusic.YtMusicHistorySyncManager>
    @Inject lateinit var onyxSyncManager: dagger.Lazy<com.lastwave.app.data.onyx.OnyxSyncManager>
    @Inject lateinit var nowPlayingPublisher: dagger.Lazy<com.lastwave.app.data.onyx.NowPlayingPublisher>
    @Inject lateinit var universalHistorySyncManager: dagger.Lazy<com.lastwave.app.data.scrobble.UniversalHistorySyncManager>
    @Inject lateinit var likedSongsManager: dagger.Lazy<com.lastwave.app.data.playlist.LikedSongsManager>
    @Inject lateinit var spotifyLikedSongsSync: dagger.Lazy<com.lastwave.app.data.spotify.SpotifyLikedSongsSync>
    @Inject lateinit var spotifyPlaylistMirror: dagger.Lazy<com.lastwave.app.data.spotify.SpotifyPlaylistMirror>
    @Inject lateinit var spotifyPlaylistImporter: dagger.Lazy<com.lastwave.app.data.playlist.SpotifyPlaylistImporter>
    @Inject lateinit var artworkRepository: dagger.Lazy<com.lastwave.app.data.artwork.ArtworkRepository>
    @Inject lateinit var playlistRepository: dagger.Lazy<com.lastwave.app.data.playlist.PlaylistRepository>
    @Inject lateinit var trackDownloadManager: dagger.Lazy<com.lastwave.app.data.download.TrackDownloadManager>
    @Inject lateinit var discordPresenceManager: dagger.Lazy<com.lastwave.app.presence.DiscordPresenceManager>
    @Inject lateinit var appLocaleManager: dagger.Lazy<com.lastwave.app.util.AppLocaleManager>
    @Inject lateinit var settingsPreferences: SettingsPreferences

    @Volatile private var cacheTrackingImageLoader: ImageLoader? = null
    private val artworkCacheRefreshAt = AtomicLong(0L)

    override fun attachBaseContext(base: Context) {
        // Pin the selected locale before any component (providers, services,
        // widgets) can load resources with the wrong configuration.
        super.attachBaseContext(com.lastwave.app.util.AppLocaleManager.wrap(base))
        // Content providers (including AndroidX startup/profile components)
        // are created before Application.onCreate(). Install diagnostics here
        // so failures in that earlier device-dependent phase are not lost.
        // This replaces CrashGuard: it records the same uncaught exceptions plus
        // ANRs, native crashes and low-memory kills, keeping the last 10 as
        // separate readable files instead of one truncating log.
        com.lastwave.app.diagnostics.Diagnostics.install(this)
        StartupTrail.begin(this)
        StartupTrail.mark("app.attach")
    }

    override fun onCreate() {
        super.onCreate()
        StartupTrail.mark("app.onCreate.start")
        runCatching { com.lastwave.app.util.AppVisibility.install(this) }
        // Sync per-app locale (Settings -> Language) before any UI is drawn.
        // AppCompat restores the last requested locale itself; the collector
        // inside keeps it in sync with DataStore afterwards.
        runCatching { appLocaleManager.get().start() }
        runCatching { com.lastwave.app.playback.PlaybackDiagnostics.install(this) }
        runCatching { com.lastwave.app.data.music.potoken.BotGuardTokenGenerator.initialize(this) }
        runCatching { com.lastwave.app.data.canvas.CanvasCache.init(this) }
        // On-demand lyric translation/romanization keeps its bounded result
        // cache under the app cache directory so Android may reclaim it.
        runCatching { com.lastwave.app.data.lyrics.LyricsTranslation.cacheDir = cacheDir }
        // First-song OPUS warmup: visitorData + NewPipe + BotGuard must be
        // ready before the first tap, not 2.5s after. Immediate and never
        // throws; the delayed block below keeps the rest lazy.
        // Duplicate launcher icons after an update or icon change: make sure only
        // the saved icon's alias is enabled. No-op when already correct.
        applicationScope.launch(Dispatchers.IO) {
            runCatching { themeRepository.get().reconcileAppIcon() }
        }
        // Under real system memory pressure, drop the three most expensive
        // decorative effects before the first frame. The recordings, playback,
        // sync and accessibility features are untouched.
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                val memory = ActivityManager.MemoryInfo()
                getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
                val runtime = Runtime.getRuntime()
                val used = runtime.totalMemory() - runtime.freeMemory()
                val heapPct = used * 100L / runtime.maxMemory().coerceAtLeast(1L)
                val availablePct = memory.availMem * 100L / memory.totalMem.coerceAtLeast(1L)
                val pressure = memory.lowMemory || availablePct <= 12L || heapPct >= 80L
                if (pressure) {
                    if (themeRepository.get().uiState.first().liquidGlass) {
                        themeRepository.get().setLiquidGlass(false)
                    }
                    val settings = settingsPreferences.settings.first()
                    if (settings.fluidBeatSyncEnabled) {
                        settingsPreferences.setFluidBeatSyncEnabled(false)
                    }
                    if (settings.edgeGlowEnabled) {
                        settingsPreferences.setEdgeGlowEnabled(false)
                    }
                }
            }
        }
        applicationScope.launch(Dispatchers.IO) {
            // NewPipe is optional fallback infrastructure. A broken extractor
            // install must not escape an application-scope coroutine.
            runCatching { streamExtractor.get().preWarm() }
            // Warm the InnerTube web config (visitor data) so the first
            // playback's direct-URL fast path can attach it immediately.
            runCatching { innerTubeMusicApi.get().preWarmPlayback() }
        }
        // Pre-load the user's storage cache limit off-main so Coil's first diskCache init never
        // needs runBlocking(Dispatchers.IO) on the Main composition frame.
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                if (::settingsPreferences.isInitialized) {
                    val limitMb = settingsPreferences.storageCacheLimitMb.first()
                    CacheStoragePolicy.setLimitMb(limitMb)
                }
            }
        }
        // Hydrate liked-songs & Spotify cached heart state promptly on IO so heart indicators
        // are immediately accurate right after launch instead of waiting 2.5 seconds.
        applicationScope.launch(Dispatchers.IO) {
            runCatching { likedSongsManager.get().start() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Liked Songs startup disabled", it) }
            runCatching { spotifyLikedSongsSync.get().start() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Spotify live sync startup disabled", it) }
            // Onyx -> Spotify playlist mirror (linked playlists push new songs automatically).
            runCatching { spotifyPlaylistMirror.get().start() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Spotify playlist mirror startup disabled", it) }
        }
        // Stagger optional background cleanup across 2.5s -> 9.0s instead of waking all subsystems at
        // once, keeping cold start and the user's first playlist tap completely uncontended.
        applicationScope.launch(Dispatchers.IO) {
            delay(OPTIONAL_STARTUP_DELAY_MS)
            // A process kill can bypass TrackDownloadManager's finally block
            // and strand a full lossless track in cache. Remove only old temp
            // files so cleanup cannot race a newly started download.
            runCatching {
                val orphanCutoff = System.currentTimeMillis() - ORPHAN_TEMP_MAX_AGE_MS
                val orphanPrefixes = setOf(
                    "dl_raw_", "dl_remux_", "tagged_",
                    "untagged_", "trans_pcm_", "trans_flac_",
                )
                cacheDir.listFiles { file ->
                    file.isFile &&
                        orphanPrefixes.any { prefix -> file.name.startsWith(prefix) } &&
                        file.lastModified() < orphanCutoff
                }?.forEach { file -> runCatching { file.delete() } }
            }
        }
        // YouTube Music playlist & playback-history sync (staggered at +5.0s).
        applicationScope.launch(Dispatchers.IO) {
            delay(OPTIONAL_STARTUP_DELAY_MS + 2_500L)
            runCatching { ytMusicSyncManager.get().start() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "YT sync startup disabled", it) }
            runCatching { ytMusicHistorySyncManager.get().start() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "YT history sync startup disabled", it) }
            runCatching { onyxSyncManager.get().start() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Onyx Hub sync startup disabled", it) }
            runCatching { nowPlayingPublisher.get().start() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Now Playing relay startup disabled", it) }
        }
        // Storage reconciliation & universal history auto-sync (staggered at +7.5s).
        applicationScope.launch(Dispatchers.IO) {
            delay(OPTIONAL_STARTUP_DELAY_MS + 5_000L)
            // syncDownloadsFromStorage() already runs restoreDownloadsAfterReinstall() once.
            runCatching { trackDownloadManager.get().syncDownloadsFromStorage() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Download sync startup failed", it) }
            // Requests interrupted by a process kill are resumed here; the
            // manager keeps its own persisted queue so nothing is silently lost.
            runCatching { trackDownloadManager.get().resumePendingDownloads() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Download queue resume failed", it) }
            runCatching { universalHistorySyncManager.get().startAutoSync() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Universal history auto-sync disabled", it) }
        }
        // Discord Rich Presence & widget theme observer (staggered at +9.0s).
        applicationScope.launch(Dispatchers.IO) {
            delay(OPTIONAL_STARTUP_DELAY_MS + 6_500L)
            runCatching { discordPresenceManager.get().start() }
                .onFailure { com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Discord presence startup disabled", it) }
            try {
                themeRepository.get().uiState
                    .map { it.colorScheme.primary to it.colorScheme.onPrimary }
                    .distinctUntilChanged()
                    .collect {
                        WidgetUpdater.refreshTheme(this@LastWaveApplication)
                    }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                com.lastwave.app.diagnostics.AppLog.e("LastWaveStartup", "Widget theme observer disabled", error)
            }
        }
        // Clean up any legacy v1.3.0 hot-swap payload files and ensure background auto-update
        // JobScheduler is scheduled (enabled by default unless manually turned off).
        applicationScope.launch(Dispatchers.IO) {
            runCatching { com.lastwave.app.shell.OnyxShellBridge.resetToBundledShell(this@LastWaveApplication) }
            runCatching { com.lastwave.app.data.update.OnyxAutoUpdateJobService.syncSchedule(this@LastWaveApplication) }
        }
        StartupTrail.mark("app.onCreate.end")
    }

    /**
     * App-wide Coil configuration (purely a performance concern — request
     * semantics are unchanged):
     *  - respectCacheHeaders(false): Last.fm / iTunes artwork URLs are
     *    immutable, but their CDNs send conservative cache headers; honoring
     *    them meant already-seen artwork could be re-fetched over the
     *    network on later scroll-bys. Ignoring the headers makes the disk
     *    cache authoritative, so each artwork downloads at most once.
     *  - Bounded, explicit memory/disk caches so scroll-bys of previously
     *    seen rows are pure in-memory hits.
     *  - Hardware acceleration enabled for fast GPU texture uploading.
     */
    /**
     * Gives memory back when One UI / Android asks, so LastWave is a less
     * attractive low-memory-kill target. Coil already trims its own cache.
     * Only once the process is an idle background app (TRIM_MEMORY_BACKGROUND
     * and above: no visible UI and no playback foreground service) is the
     * headless BotGuard WebView released; playback rebuilds it on demand.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            runCatching { cacheTrackingImageLoader?.memoryCache?.clear() }
            runCatching { spotifyPlaylistImporter.get().trimMemoryCache() }
            runCatching { artworkRepository.get().trimMemoryCache() }
            runCatching { playlistRepository.get().trimMemoryCache() }
            runCatching { ytMusicLibraryManager.get().trimMemoryCache() }
            runCatching { innerTubeMusicApi.get().trimMemoryCache() }
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            applicationScope.launch {
                runCatching { com.lastwave.app.data.music.potoken.BotGuardTokenGenerator.releaseForMemoryPressure() }
            }
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    override fun newImageLoader(): ImageLoader {
        val lowRamDevice = runCatching {
            (getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        }.getOrDefault(false)
        // Dedicated Coil OkHttpClient: no shared API dispatcher contention, no duplicate OkHttp
        // HTTP disk cache (Coil already manages its own image_cache), and no FlightRecorder
        // interceptor firing on every thumbnail fetch.
        val imageClient = okhttp3.OkHttpClient.Builder()
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = if (lowRamDevice) 20 else 48
                maxRequestsPerHost = if (lowRamDevice) 6 else 12
            })
            .connectionPool(okhttp3.ConnectionPool(if (lowRamDevice) 8 else 16, 5, java.util.concurrent.TimeUnit.MINUTES))
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        val imageLoader = ImageLoader.Builder(this)
            .okHttpClient(imageClient)
            .memoryCache {
                MemoryCache.Builder(this)
                    // SDK 36+ keeps a tighter bitmap cache: the Samsung Vulkan HWUI driver
                    // falls over under sustained texture pressure (RenderThread SIGSEGV).
                    .maxSizePercent(
                        when {
                            lowRamDevice -> 0.06
                            android.os.Build.VERSION.SDK_INT >= 36 -> 0.08
                            else -> 0.12
                        },
                    )
                    .build()
            }
            .diskCache {
                val imageCacheLimitBytes = CacheStoragePolicy.imageCacheBytes(lowRamDevice)
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(imageCacheLimitBytes)
                    .build()
            }
            .eventListenerFactory {
                object : EventListener {
                    private fun updateCacheSize() {
                        refreshArtworkCacheUsage()
                    }

                    override fun onSuccess(request: ImageRequest, result: SuccessResult) {
                        updateCacheSize()
                    }

                    override fun onError(request: ImageRequest, result: ErrorResult) {
                        updateCacheSize()
                    }

                    override fun onCancel(request: ImageRequest) {
                        updateCacheSize()
                    }
                }
            }
            .respectCacheHeaders(false)
            // Android 16+ (Samsung One UI 8.5/Android 17) renders HWUI through the
            // vendor Skia Vulkan driver, where binding AHardwareBuffer-backed
            // bitmaps occasionally SIGSEGVs in libhwui RenderThread
            // (GrVkPipelineState::setAndBindTextures — crash report 2026-12-22
            // 10:10:38 while album art was drawn). Software bitmaps use ordinary
            // textures everywhere; keep hardware bitmaps only where HWUI is stable.
            .allowHardware(android.os.Build.VERSION.SDK_INT < 36)
            .crossfade(150)
            .build()
        cacheTrackingImageLoader = imageLoader
        applicationScope.launch(Dispatchers.IO) { refreshArtworkCacheUsage() }
        return imageLoader
    }

    @OptIn(ExperimentalCoilApi::class)
    private fun refreshArtworkCacheUsage() {
        // DiskLruCache.size() takes its journal lock and has blocked main for
        // >150 ms during startup. Coil reports every image completion on main,
        // so scan off-main and coalesce bursts instead of stalling per image.
        val now = SystemClock.elapsedRealtime()
        val last = artworkCacheRefreshAt.get()
        if (now - last < 2_000L) return
        if (!artworkCacheRefreshAt.compareAndSet(last, now)) return
        applicationScope.launch(Dispatchers.IO) {
            CacheStoragePolicy.setArtworkCacheBytes(
                runCatching { cacheTrackingImageLoader?.diskCache?.size ?: 0L }.getOrDefault(0L),
            )
        }
    }

    private companion object {
        const val ORPHAN_TEMP_MAX_AGE_MS = 6L * 60 * 60 * 1000
        const val OPTIONAL_STARTUP_DELAY_MS = 2_500L
    }
}
