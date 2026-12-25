package com.lastwave.app.di

import android.content.Context
import com.lastwave.app.BuildConfig
import com.lastwave.app.data.network.LastFmApiService
import com.lastwave.app.data.network.LastFmRateGuard
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import android.util.Log
import android.os.SystemClock
import retrofit2.Retrofit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    // Metadata/JSON responses are small; a large HTTP cache only duplicates
    // data already held by Room and the dedicated artwork/media caches.
    private const val HTTP_CACHE_SIZE = 8L * 1024 * 1024
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36 LastWave/1.0"

    @Provides
    @Singleton
    fun provideOkHttpClient(
        @ApplicationContext context: Context,
        rateGuard: LastFmRateGuard,
    ): OkHttpClient {
        val logging = HttpLoggingInterceptor().apply {
            // Release logging still formats every request and writes logcat
            // on the networking threads. Keep it for diagnostics only.
            level = if (BuildConfig.DEBUG) {
                HttpLoggingInterceptor.Level.BASIC
            } else {
                HttpLoggingInterceptor.Level.NONE
            }
        }

        // Playback stability beats raw metadata throughput. The old 64/16
        // dispatcher let feed, artwork, lyrics and recommendation calls stampede
        // the CPU/GC while a song was starting. Stream bytes use a separate
        // client, so this cap only affects API/metadata work.
        val dispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 4
        }

        val cacheDir = File(context.cacheDir, "lfm_http_cache")
        val cache = Cache(cacheDir, HTTP_CACHE_SIZE)

        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .cache(cache)
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .dns(com.lastwave.app.data.network.Ipv4FirstDnsResolver(context = context))
            .retryOnConnectionFailure(true)
            .addInterceptor(TrafficPriorityInterceptor())
            .addInterceptor { chain ->
                val original = chain.request()
                val isLastFm = original.url.host.endsWith("audioscrobbler.com", ignoreCase = true)
                val request = if (original.header("User-Agent") != null) {
                    original
                } else {
                    original.newBuilder()
                        .header("User-Agent", BROWSER_USER_AGENT)
                        .header("Accept", "application/json, text/plain, */*")
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .build()
                }

                if (!isLastFm) {
                    chain.proceed(request)
                } else {
                    val isAuthCall = request.url.queryParameter("method")
                        ?.startsWith("auth.", ignoreCase = true) == true
                    if (!isAuthCall && request.method.equals("GET", ignoreCase = true) && rateGuard.isAuthBlocked()) {
                        return@addInterceptor Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(403)
                            .message("Last.fm auth cooldown")
                            .body(ResponseBody.create(null, ""))
                            .build()
                    }
                    val response = chain.proceed(request)
                    if (response.code == 429 || response.code == 503) {
                        response.closeQuietly()
                        rateGuard.onRequestLimited()
                        runCatching { Thread.sleep(1500L) }
                        chain.proceed(request)
                    } else if (response.code == 401 || response.code == 403) {
                        if (!isAuthCall) rateGuard.onAuthRejected()
                        response
                    } else {
                        if (response.isSuccessful) rateGuard.onRequestSucceeded()
                        response
                    }
                }
            }
            .addInterceptor(logging)
            .build()
    }

    private fun Response.closeQuietly() {
        runCatching { close() }
    }

    /**
     * One line per call so background metadata is visible next to playback.
     * Priority is inferred from the host. Playback requests are not delayed.
     */
    private class TrafficPriorityInterceptor : Interceptor {
        // All metadata/API work shares a small global lane. Audio stream hosts
        // bypass it so playback never queues behind search, feeds, artwork or
        // lyrics. Four at a time keeps the phone responsive on a bad network.
        private val metadataSlots = java.util.concurrent.Semaphore(4, true)
        @Volatile private var lastVisibleAt = SystemClock.elapsedRealtime()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val host = request.url.host
            val path = request.url.encodedPath
            val isAudioStream = host.contains("googlevideo", ignoreCase = true) ||
                host.contains("audio-ssl.itunes.apple.com", ignoreCase = true)
            // Stream resolution (NewPipe/InnerTube player calls) is explicitly
            // tagged and must never queue behind feed/search/artwork metadata —
            // a cold Home refresh fires dozens of InnerTube calls, and sharing
            // the 4-slot metadata lane made a tap-to-play wait many seconds.
            val isPlaybackCritical = request.header("X-Onyx-Playback") != null ||
                (path.startsWith("/youtubei/v1/player") &&
                    (host.contains("youtube.com", ignoreCase = true) || host.contains("youtubei", ignoreCase = true)))
            val isMetadata = !isAudioStream && !isPlaybackCritical
            // Background playlist reconciliation marks its own InnerTube calls.
            // Those are paced by the sync manager, so let them through while
            // still blocking abandoned feed/search requests from the UI.
            // Spotify liked-songs background sync uses fetchLibraryTracks on the
            // same pacing, so exempt only that operation when it is not visible.
            // `X-Onyx-NowPlaying` marks the one-shot lookups for the song that is actually
            // playing (lyrics / Spotify color-lyrics search / its Apple match). Those must
            // still work on the lock screen, in the car or while another app is open —
            // they used to fail with "Onyx metadata paused while app is in background",
            // which is why lyrics for common songs often never showed up.
            val nowPlayingLookup = request.header("X-Onyx-NowPlaying") != null
            val backgroundSync = request.header("X-Onyx-Background-Sync") != null ||
                nowPlayingLookup ||
                request.url.queryParameter("operationName") == "fetchLibraryTracks"
            if (com.lastwave.app.util.AppVisibility.isVisible) {
                lastVisibleAt = SystemClock.elapsedRealtime()
            } else if (isMetadata &&
                !backgroundSync &&
                SystemClock.elapsedRealtime() - lastVisibleAt > 3_000L &&
                isHeavyBackgroundMetadata(request)
            ) {
                // A search or feed that was left open used to keep hammering
                // Spotify/Apple/YouTube for minutes after the app went to the
                // background. Pause that work; stream/player calls stay allowed.
                throw java.io.IOException("Onyx metadata paused while app is in background")
            }
            var slotHeld = false
            try {
                if (isMetadata) {
                    // Wait for a metadata slot, but give up the instant OkHttp cancels
                    // the call (title switch, cancelled Home refresh, abandoned
                    // artwork lookup). Plain Semaphore.acquire() kept cancelled calls
                    // parked in this 4-slot FIFO lane, so a cancelled refresh's dead
                    // requests starved the next refresh / Library sync / artwork and
                    // they looked like an infinite spinner.
                    while (true) {
                        if (chain.call().isCanceled()) throw java.io.IOException("Canceled")
                        val got = try {
                            metadataSlots.tryAcquire(150L, TimeUnit.MILLISECONDS)
                        } catch (interrupted: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw java.io.IOException("Canceled", interrupted)
                        }
                        if (got) {
                            slotHeld = true
                            break
                        }
                    }
                    if (chain.call().isCanceled()) throw java.io.IOException("Canceled")
                }
                // A burst created while Home was briefly visible used to drain its whole
                // queued backlog after the app went to the background. Re-check after the
                // slot wait so abandoned metadata work stops immediately.
                if (isMetadata &&
                    !backgroundSync &&
                    !com.lastwave.app.util.AppVisibility.isVisible &&
                    SystemClock.elapsedRealtime() - lastVisibleAt > 3_000L &&
                    isHeavyBackgroundMetadata(request)
                ) {
                    throw java.io.IOException("Onyx metadata paused while app is in background")
                }
                val started = SystemClock.elapsedRealtime()
                try {
                    val response = chain.proceed(request)
                    val elapsed = SystemClock.elapsedRealtime() - started
                    val isSuppressedAuthCooldown = response.code == 403 && response.message == "Last.fm auth cooldown"
                    if (!isSuppressedAuthCooldown) {
                        log(request, elapsed, response.code)
                        if (com.lastwave.app.diagnostics.LogConfig.isFlightRecorderEnabled()) {
                            com.lastwave.app.diagnostics.FlightRecorder.recordNetwork(
                                method = request.method,
                                host = request.url.host,
                                path = request.url.encodedPath,
                                code = response.code,
                                durationMs = elapsed,
                            )
                        }
                    }
                    return response
                } catch (error: Exception) {
                    val elapsed = SystemClock.elapsedRealtime() - started
                    log(request, elapsed, 0)
                    if (com.lastwave.app.diagnostics.LogConfig.isFlightRecorderEnabled()) {
                        com.lastwave.app.diagnostics.FlightRecorder.recordNetwork(
                            method = request.method,
                            host = request.url.host,
                            path = request.url.encodedPath,
                            code = null,
                            durationMs = elapsed,
                            error = "${error.javaClass.simpleName}: ${error.message}",
                        )
                    }
                    throw error
                }
            } finally {
                if (slotHeld) metadataSlots.release()
            }
        }

        private fun isHeavyBackgroundMetadata(request: Request): Boolean {
            val host = request.url.host.lowercase()
            val path = request.url.encodedPath
            return when {
                host == "music.youtube.com" || host == "www.youtube.com" ||
                    host == "youtubei.googleapis.com" ->
                    path.startsWith("/youtubei/v1/search") ||
                        path.startsWith("/youtubei/v1/browse") ||
                        path.startsWith("/youtubei/v1/get_transcript")
                host.contains("api-partner.spotify.com") ||
                    host.contains("itunes.apple.com") ||
                    host.contains("api.deezer.com") ||
                    host.contains("amp-api.music.apple.com") ||
                    host.contains("mzstatic.com") -> true
                // Lyrics providers (lrclib, musixmatch, genius, lyrics-api.*, lyricsplus.*,
                // spclient color-lyrics ...) are intentionally NOT here: they are one-shot
                // lookups for the song that is currently playing, needed while the screen is
                // off or another app is in front, and never form a feed/search storm.
                else -> false
            }
        }

        private fun log(request: Request, elapsedMs: Long, status: Int) {
            val host = request.url.host
            val priority = when {
                host.contains("googlevideo") || host.contains("youtubei") || host.contains("youtube.com") -> "playback"
                host.contains("ytimg") || host.contains("googleusercontent") -> "artwork"
                host.contains("apple") || host.contains("itunes") || host.contains("mzstatic") -> "apple"
                host.contains("tidal") -> "tidal"
                host.contains("lrclib") || host.contains("lyrics") || host.contains("kugou") ||
                    host.contains("boidu") || host.contains("simpmusic") || host.contains("musixmatch") ||
                    host.contains("lrc.red") -> "lyrics"
                else -> "other"
            }
            val videoId = request.url.queryParameter("v")
                ?: request.url.queryParameter("id")
                ?: request.url.pathSegments.lastOrNull()?.takeIf { it.length == 11 }
                ?: ""
            Log.i(
                TAG,
                "method=${request.method} source=$host path=${request.url.encodedPath} videoId=$videoId priority=$priority elapsedMs=$elapsedMs status=$status",
            )
        }

        private companion object {
            const val TAG = "LastWaveTraffic"
        }
    }

    @Provides
    @Singleton
    fun provideRetrofit(client: OkHttpClient): Retrofit =
        Retrofit.Builder()
            .baseUrl(LastFmApiService.BASE_URL)
            .client(client)
            .build()

    @Provides
    @Singleton
    fun provideLastFmApiService(retrofit: Retrofit): LastFmApiService =
        retrofit.create(LastFmApiService::class.java)
}
