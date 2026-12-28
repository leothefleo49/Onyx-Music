package com.lastwave.app.data.download

import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.music.YouTubeMusicTrack
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Shared search cache, single-flight and light pacing for download candidate
 * discovery.
 *
 * Downloading a playlist used to fire 4 catalog queries per song (each with
 * its own unfiltered / fresh-visitor / YouTube-web fallbacks) simultaneously
 * for several songs. That burst of 100+ searches inside a few seconds made
 * YouTube Music answer HTTP 200 with empty result sets, so perfectly playable
 * songs failed with "No downloadable source found". Caching non-empty results,
 * coalescing identical in-flight queries and spacing network searches keeps
 * the request volume low while making retries instant.
 */
internal object DownloadSearchCache {
    private const val TTL_MS = 10 * 60_000L
    private const val MAX_ENTRIES = 180
    private const val MIN_INTERVAL_MS = 140L

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, Pair<Long, List<YouTubeMusicTrack>>>(64, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Pair<Long, List<YouTubeMusicTrack>>>?,
        ): Boolean = size > MAX_ENTRIES
    }
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<List<YouTubeMusicTrack>>>()
    private val paceLock = Mutex()
    private val networkSlots = Semaphore(3)
    @Volatile private var lastNetworkAtMs = 0L

    fun cached(key: String, nowMs: Long = System.currentTimeMillis()): List<YouTubeMusicTrack>? =
        synchronized(lock) {
            cache[key]?.takeIf { nowMs - it.first < TTL_MS }?.second
        }

    fun put(key: String, results: List<YouTubeMusicTrack>, nowMs: Long = System.currentTimeMillis()) {
        // Never cache empty result sets: they are usually a transient soft block.
        if (results.isEmpty()) return
        synchronized(lock) { cache[key] = nowMs to results }
    }

    fun clear() {
        synchronized(lock) { cache.clear() }
        inFlight.clear()
    }

    /** Cached, single-flight, lightly paced search. Empty results are not cached. */
    suspend fun search(
        key: String,
        loader: suspend () -> List<YouTubeMusicTrack>,
    ): List<YouTubeMusicTrack> {
        cached(key)?.let { return it }
        val mine = CompletableDeferred<List<YouTubeMusicTrack>>()
        val existing = inFlight.putIfAbsent(key, mine)
        if (existing != null) {
            return try {
                existing.await()
            } catch (e: CancellationException) {
                // A different caller may have cancelled the shared request.
                currentCoroutineContext().ensureActive()
                inFlight.remove(key, existing)
                search(key, loader)
            }
        }
        try {
            val results = networkSlots.withPermit {
                paceLock.withLock {
                    val wait = MIN_INTERVAL_MS - (System.currentTimeMillis() - lastNetworkAtMs)
                    if (wait > 0L) delay(wait)
                    lastNetworkAtMs = System.currentTimeMillis()
                }
                loader()
            }
            put(key, results)
            mine.complete(results)
            return results
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, mine)
        }
    }
}

/**
 * Ordered, de-duplicated catalog queries for one track. The primary credited
 * artist always comes first: queries with a full comma-separated credit list
 * ("Alex Jean, De La Cruz") often push the wanted song out of YouTube Music's
 * song shelf while "Matthew 18:20 Alex Jean" returns it at #1.
 */
internal fun buildDownloadSearchQueries(title: String, artist: String, limit: Int = 4): List<String> {
    val cleanTitle = title.trim()
    if (cleanTitle.isBlank()) return emptyList()
    val base = TextMatch.baseTitle(cleanTitle).trim().ifBlank { cleanTitle }
    val cleanArtist = artist.trim()
        .takeUnless { it.isBlank() || it.equals("Unknown artist", ignoreCase = true) }
        .orEmpty()
    val primaryArtist = downloadPrimaryArtist(cleanArtist)
    val queries = LinkedHashSet<String>()
    fun add(value: String) {
        val trimmed = value.trim().replace(Regex("\\s+"), " ")
        if (trimmed.isNotBlank()) queries += trimmed
    }
    if (primaryArtist.isNotBlank()) add("$base $primaryArtist") else add(base)
    if (cleanArtist.isNotBlank() && !cleanArtist.equals(primaryArtist, ignoreCase = true)) {
        add("$base $cleanArtist")
    }
    if (base != cleanTitle) {
        if (primaryArtist.isNotBlank()) add("$cleanTitle $primaryArtist")
        add(cleanTitle)
    }
    add(base)
    return queries.take(limit.coerceAtLeast(1))
}

/**
 * Resilient download candidate discovery used by [InnerTubeMusicApi.findDownloadCandidates]:
 *  - catalog queries run with `allowFallbacks = false` (no visitor-refresh storm), paced + cached;
 *  - one backed-off retry with the full fallback path if every catalog query came back empty;
 *  - a regular YouTube video search (primary artist first) when the YouTube Music
 *    songs shelf has no verified candidate — official Topic uploads and videos are valid
 *    download sources too.
 */
internal suspend fun InnerTubeMusicApi.findDownloadCandidatesResilient(
    title: String,
    artist: String,
    expectedDurationMs: Long? = null,
    limit: Int = 6,
    excludedVideoIds: Set<String> = emptySet(),
): List<YouTubeMusicTrack> {
    if (title.isBlank()) return emptyList()
    val cleanArtist = artist.trim()
        .takeUnless { it.isBlank() || it.equals("Unknown artist", ignoreCase = true) }
        .orEmpty()
    val queries = buildDownloadSearchQueries(title, cleanArtist)
    if (queries.isEmpty()) return emptyList()
    val merged = LinkedHashMap<String, YouTubeMusicTrack>()
    var rawResultCount = 0

    suspend fun runQueries(useFallbacks: Boolean, onlyFirst: Boolean) {
        val selected = if (onlyFirst) queries.take(1) else queries
        for (query in selected) {
            currentCoroutineContext().ensureActive()
            val key = "songs|${if (useFallbacks) "full" else "lean"}|${query.lowercase()}"
            val results = try {
                DownloadSearchCache.search(key) {
                    searchSongs(
                        query = query,
                        limit = 15,
                        prefetchStreams = false,
                        allowFallbacks = useFallbacks,
                    )
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                emptyList()
            }
            rawResultCount += results.size
            for (track in results) {
                if (track.videoId.isBlank() || track.videoId in excludedVideoIds) continue
                merged.putIfAbsent(track.videoId, track)
            }
            val verified = merged.values.count {
                isPlausibleDownloadCandidate(it, title, cleanArtist, expectedDurationMs)
            }
            if (verified >= limit.coerceIn(1, 10)) break
        }
    }

    runQueries(useFallbacks = false, onlyFirst = false)
    if (rawResultCount == 0) {
        // Soft-block / stale visitor: back off briefly, then retry the primary
        // query with the full fallback chain once.
        delay(700L)
        runQueries(useFallbacks = true, onlyFirst = true)
    }

    val verifiedCatalog = merged.values
        .filter { isPlausibleDownloadCandidate(it, title, cleanArtist, expectedDurationMs) }
        .toMutableList()

    if (verifiedCatalog.isEmpty()) {
        val primaryArtist = downloadPrimaryArtist(cleanArtist)
        val base = TextMatch.baseTitle(title).trim().ifBlank { title.trim() }
        val videoQueries = linkedSetOf(
            listOf(base, primaryArtist.ifBlank { cleanArtist }).filter { it.isNotBlank() }.joinToString(" "),
            listOf(base, cleanArtist).filter { it.isNotBlank() }.joinToString(" "),
        ).filter { it.isNotBlank() }
        for (videoQuery in videoQueries) {
            currentCoroutineContext().ensureActive()
            val key = "videos|${videoQuery.lowercase()}"
            val videos = try {
                DownloadSearchCache.search(key) { searchVideos(videoQuery, limit = 12) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                emptyList()
            }
            for (video in videos) {
                if (video.videoId.isBlank() || video.videoId in excludedVideoIds) continue
                if (isPlausibleDownloadCandidate(video, title, cleanArtist, expectedDurationMs)) {
                    merged.putIfAbsent(video.videoId, video)
                    verifiedCatalog += video
                }
            }
            if (verifiedCatalog.size >= limit.coerceIn(1, 10)) break
        }
    }

    return verifiedCatalog
        .distinctBy { it.videoId }
        .sortedByDescending { TextMatch.matchScore(it, title, cleanArtist, expectedDurationMs) }
        .take(limit.coerceIn(1, 10))
}
