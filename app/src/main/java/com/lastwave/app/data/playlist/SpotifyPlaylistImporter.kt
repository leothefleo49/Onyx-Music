package com.lastwave.app.data.playlist

import android.net.Uri
import android.util.Log
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.spotify.SpotifyAuthRepository
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val TAG = "SpotifyImport"
private val NESTED_PLAYLIST_KEYS = listOf("data", "item", "playlist", "content", "items")

/**
 * Reads the track list of a Spotify playlist and matches it to playable YouTube Music tracks.
 *
 * Supports both:
 * 1. Direct Web API query when authenticated with Spotify account credentials (unlimited track count, private/account playlists).
 * 2. Public embed page scraping fallback: `https://open.spotify.com/embed/playlist/<id>` reading `__NEXT_DATA__`.
 */
@Singleton
class SpotifyPlaylistImporter @Inject constructor(
    okHttpClient: OkHttpClient,
    private val innerTube: InnerTubeMusicApi,
    private val spotifyAuthRepository: SpotifyAuthRepository,
) {
    private val client = okHttpClient.newBuilder()
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }
    // Short live cache (60s) so reopening Library stays instant while staying genuinely live;
    // callers can pass forceRefresh = true or call invalidateCache() for immediate refresh.
    @Volatile private var userPlaylistsCache: Pair<Long, List<SpotifyUserPlaylist>>? = null
    // Single-flight guards: Library refresh, live sync and foreground resume all
    // ask for the playlist list at once; they must share one fetch, not stack
    // three identical libraryV3 + home-feed paginations and blow past timeouts.
    private val userPlaylistsMutex = Mutex()
    private val countHydrateMutex = Mutex()
    private val playlistCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, ExternalPlaylistResult>>()
    private val playlistCountCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
    // Pathfinder GraphQL and the REST Web API (api.spotify.com) have separate
    // quotas. A 429 from /v1/me/playlists used to trip the global flag and skip
    // the Pathfinder Home-feed fetch entirely (so generated/prompted playlists
    // never appeared). Keep the Web API backoff separate.
    private val rateLimitedUntilMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val webApiRateLimitedUntilMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val dynamicHashes = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val homeSpT: String = java.util.UUID.randomUUID().toString().replace("-", "")
    private val cacheTtlMs = 20L * 1000L
    private val playlistCountTtlMs = 30L * 60L * 1000L

    fun isRateLimited(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < rateLimitedUntilMs.get()

    fun isWebApiRateLimited(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < webApiRateLimitedUntilMs.get()

    fun invalidateCache(playlistId: String? = null) {
        if (playlistId.isNullOrBlank()) {
            userPlaylistsCache = null
            playlistCache.clear()
            // Track counts are tiny and expensive (one Pathfinder read each); keep
            // them across list refreshes so startup/resume never re-runs the N+1.
        } else {
            userPlaylistsCache = null
            playlistCache.remove(playlistId)
            playlistCountCache.remove(playlistId)
            playlistCache.remove("__liked_songs__")
        }
    }

    /** Drops cached Spotify playlist track lists under Android low-memory pressure. */
    fun trimMemoryCache() {
        playlistCache.clear()
        userPlaylistsCache = null
    }

    private fun putPlaylistCache(id: String, result: ExternalPlaylistResult) {
        val now = System.currentTimeMillis()
        playlistCache[id] = now to result
        if (playlistCache.size > MAX_PLAYLIST_CACHE_ENTRIES) {
            // Evict expired entries first, then oldest entries to keep heap strictly bounded.
            playlistCache.entries.removeIf { now - it.value.first >= cacheTtlMs }
            while (playlistCache.size > MAX_PLAYLIST_CACHE_ENTRIES) {
                val oldestKey = playlistCache.entries.minByOrNull { it.value.first }?.key ?: break
                playlistCache.remove(oldestKey)
            }
        }
    }

    /**
     * Pure parser: Spotify embed HTML in, parsed playlist out. Performs no
     * network and never throws — unreadable input yields an empty [rows] list so
     * the caller can show a friendly "could not read that playlist" message.
     */
    internal fun parseEmbedPage(html: String, fallbackTitle: String = "Spotify Playlist"): ExternalPlaylistResult {
        val payload = NEXT_DATA.find(html)?.groupValues?.getOrNull(1)?.let(::unescapeHtml)
        if (payload.isNullOrBlank()) {
            Log.w(TAG, "No __NEXT_DATA__ payload in Spotify embed page")
            return emptyResult(fallbackTitle)
        }
        val root = try {
            json.parseToJsonElement(payload)
        } catch (e: Exception) {
            Log.w(TAG, "Unreadable __NEXT_DATA__ JSON", e)
            return emptyResult(fallbackTitle)
        }
        var title: String? = null
        val rows = mutableListOf<ExternalTrackRow>()
        val seenUris = mutableSetOf<String>()
        walk(root) parseRow@{ element ->
            val uri = element.text("uri") ?: return@parseRow
            val name = element.text("title") ?: return@parseRow
            when {
                uri.startsWith(SPOTIFY_PLAYLIST_URI) -> {
                    if (title == null) title = name.clean()
                }
                uri.startsWith(SPOTIFY_TRACK_URI) -> {
                    val trackTitle = name.clean()
                    if (trackTitle.isBlank() || !seenUris.add(uri)) return@parseRow
                    val spId = uri.removePrefix(SPOTIFY_TRACK_URI).takeIf { it.isNotBlank() && !it.contains(':') }
                    val durMs = (element["duration"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
                    val previewUrl = (element["audioPreview"] as? JsonObject)?.text("url")
                        ?: element.text("preview_url")
                    rows += ExternalTrackRow(
                        title = trackTitle,
                        artist = element.text("subtitle").orEmpty().clean(),
                        durationMs = durMs,
                        spotifyId = spId,
                        previewUrl = previewUrl,
                    )
                }
            }
        }
        return ExternalPlaylistResult(
            source = ExternalPlaylistSource.SPOTIFY,
            title = title?.takeIf(String::isNotBlank) ?: fallbackTitle,
            rows = rows,
        )
    }

    /**
     * Downloads playlist metadata and tracks. Uses authenticated Spotify Web API when available,
     * otherwise falls back to public embed page scraping.
     */
    suspend fun fetchPlaylist(
        urlOrId: String,
        forceRefresh: Boolean = false,
        onPageLoaded: ((ExternalPlaylistResult) -> Unit)? = null,
    ): ExternalPlaylistResult = withContext(Dispatchers.IO) {
        var input = urlOrId.trim()
        if (input.contains("spotify.link")) {
            val resolveReq = Request.Builder().url(input).head().build()
            runCatching {
                client.newCall(resolveReq).execute().use { resp ->
                    input = resp.request.url.toString()
                }
            }
        }
        val id = ExternalPlaylistLink.extractId(input, ExternalPlaylistSource.SPOTIFY)
            ?: throw IllegalArgumentException("That does not look like a Spotify playlist link.")

        if (!forceRefresh) {
            playlistCache[id]?.takeIf { System.currentTimeMillis() - it.first < cacheTtlMs }
                ?.let { return@withContext it.second }
        }

        // Fetch personal token and client token in parallel instead of stacking sequentially.
        val (token, clientToken) = coroutineScope {
            val tokenDef = async { spotifyAuthRepository.getPersonalToken() }
            val clientDef = async { spotifyAuthRepository.getClientToken() }
            tokenDef.await() to clientDef.await()
        }
        if (!token.isNullOrBlank()) {
            val apiResult = try {
                val pathfinder = fetchViaPathfinder(id, token, clientToken, onPageLoaded)
                val looksTruncatedAtPage1 = pathfinder != null && pathfinder.rows.size == 100
                if (pathfinder == null) {
                    if (!isWebApiRateLimited()) fetchPlaylistViaWebApi(id, token) else null
                } else if (looksTruncatedAtPage1) {
                    val webApi = if (!isWebApiRateLimited()) runCatching { fetchPlaylistViaWebApi(id, token) }.getOrNull() else null
                    if (webApi != null && webApi.rows.size > pathfinder.rows.size) webApi else pathfinder
                } else {
                    pathfinder
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Authenticated playlist fetch failed, falling back to Web API / embed: ${e.message}")
                if (!isWebApiRateLimited()) runCatching { fetchPlaylistViaWebApi(id, token) }.getOrNull() else null
            }
            if (apiResult != null && apiResult.rows.isNotEmpty()) {
                putPlaylistCache(id, apiResult)
                return@withContext apiResult
            }
            Log.w(TAG, "Authenticated fetch returned no tracks for $id; using public embed fallback")
        } else {
            Log.w(TAG, "No Spotify personal token; using public embed fallback (max ~100 tracks)")
        }

        // Fallback to public embed page scraping
        val request = Request.Builder()
            .url("$EMBED_BASE$id")
            .header("User-Agent", DESKTOP_USER_AGENT)
            .header("Accept", "text/html")
            .get()
            .build()
        val html = client.newCall(request).execute().use { response ->
            if (response.code != 200) {
                throw IOException("Spotify playlist page returned HTTP ${response.code}")
            }
            response.body?.string().orEmpty()
        }
        parseEmbedPage(html).also { putPlaylistCache(id, it) }
    }

    private suspend fun fetchViaPathfinder(
        id: String,
        token: String,
        clientToken: String?,
        onPageLoaded: ((ExternalPlaylistResult) -> Unit)? = null,
    ): ExternalPlaylistResult? {
        fun parseItems(items: List<JsonElement>): List<ExternalTrackRow> {
            val out = ArrayList<ExternalTrackRow>(items.size)
            for (itemElem in items) {
                val itemObj = itemElem as? JsonObject ?: continue
                val trackData = itemObj["itemV2"]?.jsonObject?.get("data")?.jsonObject
                    ?: (itemObj["track"] as? JsonObject)
                    ?: continue
                val name = trackData["name"]?.jsonPrimitive?.contentOrNull?.clean() ?: continue
                if (name.isBlank()) continue
                val artists = trackData["artists"]?.jsonObject?.get("items")?.jsonArray?.mapNotNull { art ->
                    (art as? JsonObject)?.get("profile")?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                        ?: (art as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                }?.joinToString(", ").orEmpty()
                val albumObj = trackData["albumOfTrack"] as? JsonObject ?: trackData["album"] as? JsonObject
                val album = albumObj?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                val trackArtwork = albumObj?.get("coverArt")?.jsonObject?.get("sources")?.jsonArray
                    ?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                    ?: albumObj?.get("images")?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                val rawUri = (trackData["uri"] as? JsonPrimitive)?.contentOrNull
                    ?: (trackData["id"] as? JsonPrimitive)?.contentOrNull
                val spotifyId = rawUri?.removePrefix(SPOTIFY_TRACK_URI)?.takeIf { it.isNotBlank() && !it.contains(':') }
                val durationMs = trackData["trackDuration"]?.jsonObject?.get("totalMilliseconds")?.jsonPrimitive?.longOrNull
                    ?: trackData["duration"]?.jsonObject?.get("totalMilliseconds")?.jsonPrimitive?.longOrNull
                    ?: (trackData["duration_ms"] as? JsonPrimitive)?.longOrNull
                val isrc = trackData["external_ids"]?.jsonObject?.get("isrc")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: trackData["isrc"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val addedAt = itemObj["addedAt"]?.jsonObject?.get("isoString")?.jsonPrimitive?.contentOrNull
                    ?: (itemObj["added_at"] as? JsonPrimitive)?.contentOrNull
                val previewUrl = (trackData["preview_url"] as? JsonPrimitive)?.contentOrNull
                    ?: trackData["previews"]?.jsonObject?.get("audioPreviews")?.jsonObject?.get("items")
                        ?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                val isExplicit = trackData["contentRating"]?.jsonObject?.get("label")?.jsonPrimitive?.contentOrNull
                    ?.equals("EXPLICIT", ignoreCase = true) == true ||
                    (trackData["explicit"] as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true) == true
                val playlistItemUid = (itemObj["uid"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                out += ExternalTrackRow(
                    title = name,
                    artist = artists,
                    album = album,
                    artworkUrl = trackArtwork,
                    durationMs = durationMs?.takeIf { it > 0L },
                    isrc = isrc,
                    spotifyId = spotifyId,
                    previewUrl = previewUrl?.takeIf { it.isNotBlank() },
                    addedAt = addedAt?.takeIf { it.isNotBlank() },
                    isExplicit = isExplicit,
                    playlistItemUid = playlistItemUid,
                )
            }
            return out
        }

        // Page 1: fetch metadata + first 100 tracks and immediately deliver to UI!
        val firstVars = """{"uri":"spotify:playlist:$id","offset":0,"limit":100,"enableWatchFeedEntrypoint":false}"""
        val firstBody = pathfinderGet("fetchPlaylist", firstVars, HASH_FETCH_PLAYLIST, token, clientToken)
            ?: return null
        if (firstBody.isBlank()) return null
        val firstRoot = runCatching { json.parseToJsonElement(firstBody).jsonObject }.getOrNull() ?: return null
        val firstPlaylist = firstRoot["data"]?.jsonObject?.get("playlistV2")?.jsonObject ?: return null

        val title = firstPlaylist["name"]?.jsonPrimitive?.contentOrNull?.clean()?.takeIf { it.isNotBlank() }
            ?: "Spotify Playlist"
        val author = firstPlaylist["ownerV2"]?.jsonObject?.get("data")?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
        val artworkUrl = firstPlaylist["images"]?.jsonObject?.get("items")?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("sources")?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
        val snapshotId = firstPlaylist["revisionId"]?.jsonPrimitive?.contentOrNull
            ?: firstPlaylist["snapshot_id"]?.jsonPrimitive?.contentOrNull
        val firstContent = firstPlaylist["content"]?.jsonObject
        val totalCount = (firstContent?.get("totalCount")?.jsonPrimitive?.intOrNull ?: 0).coerceAtMost(10_000)
        val firstItems = firstContent?.get("items")?.jsonArray.orEmpty()
        if (firstItems.isEmpty()) return null

        val rows = ArrayList<ExternalTrackRow>(totalCount.coerceAtLeast(firstItems.size))
        rows += parseItems(firstItems)
        if (onPageLoaded != null && rows.isNotEmpty()) {
            onPageLoaded.invoke(buildResult(title, author, artworkUrl, rows.toList(), snapshotId))
        }

        // Pages 2..N: advance by actual firstItems.size (never skipping tracks if Spotify caps
        // page 1 below 100!) and fetch in parallel batches of 4.
        val pageSize = firstItems.size.coerceAtLeast(1)
        if (totalCount > rows.size) {
            val remainingOffsets = mutableListOf<Int>()
            var nextOff = firstItems.size
            while (nextOff < totalCount && remainingOffsets.size < 100) {
                remainingOffsets += nextOff
                nextOff += pageSize
            }
            val pageConcurrency = if (remainingOffsets.size > 4) 2 else 4
            val pageSem = Semaphore(pageConcurrency)
            for (batch in remainingOffsets.chunked(pageConcurrency)) {
                val batchResults = coroutineScope {
                    batch.map { off ->
                        async(Dispatchers.IO) {
                            pageSem.withPermit {
                                val vars = """{"uri":"spotify:playlist:$id","offset":$off,"limit":100,"enableWatchFeedEntrypoint":false}"""
                                val body = runCatching {
                                    pathfinderGet("fetchPlaylist", vars, HASH_FETCH_PLAYLIST, token, clientToken)
                                }.getOrNull() ?: return@withPermit off to emptyList()
                                val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                                    ?: return@withPermit off to emptyList()
                                val items = root["data"]?.jsonObject?.get("playlistV2")?.jsonObject
                                    ?.get("content")?.jsonObject?.get("items")?.jsonArray.orEmpty()
                                off to parseItems(items)
                            }
                        }
                    }.awaitAll()
                }.sortedBy { it.first }
                var addedAny = false
                for ((_, pageRows) in batchResults) {
                    if (pageRows.isNotEmpty()) {
                        rows += pageRows
                        addedAny = true
                    }
                }
                if (!addedAny) break
                if (remainingOffsets.size > 4) {
                    kotlinx.coroutines.delay(100L)
                }
                if (onPageLoaded != null && rows.isNotEmpty()) {
                    onPageLoaded.invoke(buildResult(title, author, artworkUrl, rows.toList(), snapshotId))
                }
            }
        }

        if (rows.isEmpty()) return null
        return buildResult(title, author, artworkUrl, rows, snapshotId)
    }

    private fun buildResult(
        title: String,
        author: String?,
        artworkUrl: String?,
        rows: List<ExternalTrackRow>,
        snapshotId: String? = null,
    ): ExternalPlaylistResult {
        val earliestAddedMs = rows.mapNotNull { parseIsoTimestampMillis(it.addedAt) }.minOrNull()
        return ExternalPlaylistResult(
            source = ExternalPlaylistSource.SPOTIFY,
            title = title,
            author = author,
            artworkUrl = artworkUrl,
            rows = rows,
            snapshotId = snapshotId,
            createdAtMillis = earliestAddedMs,
        )
    }

    private suspend fun resolveOperationHash(operation: String, fallbackHash: String, forceRefresh: Boolean = false): String {
        if (!forceRefresh) {
            dynamicHashes[operation]?.let { return it }
        }
        val live = runCatching {
            com.lastwave.app.data.spotify.SpotifyWebPlayer.findHash(client, operation, forceRefresh = forceRefresh)
        }.getOrNull()
        if (!live.isNullOrBlank()) {
            dynamicHashes[operation] = live
            return live
        }
        return fallbackHash
    }

    /**
     * Hardened Pathfinder GET: retries transient failures (IO errors, 429, 5xx) with backoff,
     * dynamically refreshes persisted-query hashes from [SpotifyWebPlayer] on
     * `PersistedQueryNotFound` (and tries Pathfinder v2 POST if v1 GET rejects), and returns null
     * on non-recoverable GraphQL errors so callers fall back cleanly to Spotify Web API.
     */
    private suspend fun pathfinderGet(
        operation: String,
        variables: String,
        hash: String,
        token: String,
        clientToken: String?,
    ): String? {
        if (isRateLimited()) return null
        var activeHash = dynamicHashes[operation] ?: hash
        var hashRefreshed = false
        repeat(PATHFINDER_ATTEMPTS) { attempt ->
            val extensions = """{"persistedQuery":{"version":1,"sha256Hash":"$activeHash"}}"""
            val url = "$PATHFINDER_ENDPOINT?operationName=$operation&variables=${Uri.encode(variables)}&extensions=${Uri.encode(extensions)}"
            val builder = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .header("Accept", "application/json")
                .header("app-platform", "WebPlayer")
            if (!clientToken.isNullOrBlank()) builder.header("Client-Token", clientToken)
            var retry = false
            try {
                val (code, body, retryAfter) = client.newCall(builder.build()).awaitHttp()
                if (code in 200..299) {
                    if (body.contains("PersistedQueryNotFound")) {
                        Log.w(TAG, "$operation hit PersistedQueryNotFound — refreshing live hash")
                        if (!hashRefreshed) {
                            hashRefreshed = true
                            val refreshed = resolveOperationHash(operation, hash, forceRefresh = true)
                            if (refreshed != activeHash) {
                                activeHash = refreshed
                                retry = true
                            } else {
                                return null
                            }
                        } else {
                            return null
                        }
                    } else {
                        if (body.contains("\"errors\"")) {
                            Log.w(TAG, "$operation returned GraphQL errors: ${body.take(200)}")
                            if (!body.contains("\"data\"")) return null
                        }
                        return body
                    }
                } else if (code == 429) {
                    val retryAfterSec = retryAfter?.trim()?.toLongOrNull()?.coerceIn(30L, 300L) ?: 90L
                    val until = System.currentTimeMillis() + retryAfterSec * 1000L
                    rateLimitedUntilMs.set(until)
                    Log.w(TAG, "$operation rate-limited (HTTP 429) — backing off for ${retryAfterSec}s")
                    return null
                } else {
                    Log.w(TAG, "$operation failed HTTP $code (attempt ${attempt + 1})")
                    retry = code >= 500
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Log.w(TAG, "$operation I/O error (attempt ${attempt + 1}): ${e.message}")
                // Our own background-pause gate is not a transient network error;
                // retrying three times just wastes seconds and battery.
                retry = !e.message.orEmpty().contains("paused while app is in background")
            }
            if (!retry) return null
            if (attempt < PATHFINDER_ATTEMPTS - 1) kotlinx.coroutines.delay(500L * (attempt + 1))
        }
        return null
    }

    /**
     * Fetches playlists from the connected Spotify account library via Pathfinder.
     *
     * Spotify's `libraryV3` list query omits per-playlist track counts (`content.totalCount`),
     * so any playlist missing a summary count is resolved via a lightweight `fetchPlaylist`
     * (`limit=1`) query instead of defaulting to 0, cached for 15 minutes to avoid N+1 storms.
     */
    suspend fun fetchUserPlaylists(
        forceRefresh: Boolean = false,
        resolveMissingCounts: Boolean = true,
    ): List<SpotifyUserPlaylist> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        // A forced refresh racing another forced refresh (Library pull-to-refresh,
        // live sync and foreground resume all firing at once) must not paginate the
        // whole library three times over. Reuse the result fetched moments ago.
        val maxAge = if (forceRefresh) FORCE_REFRESH_MIN_INTERVAL_MS else cacheTtlMs
        userPlaylistsCache?.takeIf { now - it.first < maxAge }?.let { return@withContext it.second }
        userPlaylistsMutex.withLock {
            val lockedNow = System.currentTimeMillis()
            userPlaylistsCache?.takeIf { lockedNow - it.first < maxAge }?.let { return@withContext it.second }
            if (isRateLimited(lockedNow)) {
                return@withContext userPlaylistsCache?.second ?: emptyList()
            }
            val token = spotifyAuthRepository.getPersonalToken()
                ?: return@withContext userPlaylistsCache?.second ?: emptyList()
            val clientToken = spotifyAuthRepository.getClientToken()
            try {
                coroutineScope {
                    // Spotify's generated playlists (Made For You, Daily Mixes, AI/Prompted
                    // playlists surfaced on Home) do not all appear in libraryV3. Pull the
                    // Home feed CONCURRENTLY with the library pages so its web-player hash
                    // lookup never adds to the critical path. Pathfinder-only guard: a REST
                    // Web API 429 must never skip this.
                    val homeDeferred = async {
                        try {
                            fetchHomeGeneratedPlaylists(token, clientToken)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Home generated playlists failed: ${e.message}")
                            emptyList()
                        }
                    }

                    // Paginate Pathfinder libraryV3 beyond 50 playlists, with REST Web API
                    // fallback if Pathfinder fails. Track whether the last page was reached:
                    // a mid-pagination 429/error keeps the cached tail instead of silently
                    // dropping every playlist after the page that failed.
                    val collected = mutableListOf<SpotifyUserPlaylist>()
                    var offset = 0
                    var pages = 0
                    var pathfinderOk = false
                    var reachedEnd = false
                    while (pages < 10) {
                        pages++
                        val variables = """{"filters":["Playlists"],"order":null,"textFilter":null,"features":[],"limit":50,"offset":$offset,"flatten":false,"expandedFolders":[],"folderUri":null,"includeFoldersWhenFlattening":true}"""
                        val body = pathfinderGet("libraryV3", variables, HASH_LIBRARY_V3, token, clientToken) ?: break
                        val pageList = parseUserPlaylists(body)
                        if (pageList.isEmpty()) {
                            reachedEnd = true
                            break
                        }
                        pathfinderOk = true
                        collected += pageList
                        if (pageList.size < 50) {
                            reachedEnd = true
                            break
                        }
                        offset += pageList.size
                    }
                    if (pages >= 10 && collected.isNotEmpty()) reachedEnd = true

                    val libraryPlaylists = if (pathfinderOk && collected.isNotEmpty()) {
                        val deduped = collected.distinctBy { it.id }
                        // Enrich missing counts / snapshot_id / owner from Web API in 1-2 fast calls
                        // when any playlist omitted trackCount or snapshotId (common on libraryV3).
                        val enriched = if (!isRateLimited() && !isWebApiRateLimited() && deduped.any { it.trackCount == null || it.snapshotId == null }) {
                            val webMeta = runCatching { fetchUserPlaylistsViaWebApi(token) }.getOrDefault(emptyList())
                                .associateBy { it.id }
                            if (webMeta.isNotEmpty()) {
                                deduped.map { pl ->
                                    val w = webMeta[pl.id]
                                    if (w != null) {
                                        pl.copy(
                                            name = pl.name.ifBlank { w.name },
                                            description = pl.description ?: w.description,
                                            artworkUrl = pl.artworkUrl ?: w.artworkUrl,
                                            trackCount = w.trackCount ?: pl.trackCount,
                                            snapshotId = w.snapshotId ?: pl.snapshotId,
                                            ownerName = w.ownerName ?: pl.ownerName,
                                        )
                                    } else pl
                                }
                            } else deduped
                        } else {
                            deduped
                        }
                        if (reachedEnd) {
                            enriched
                        } else {
                            // Partial pagination: append cached playlists that were not reached yet.
                            val seen = enriched.mapTo(HashSet()) { it.id }
                            val cachedTail = (userPlaylistsCache?.second ?: emptyList())
                                .filter { it.id !in seen && !it.isFromSpotifyHome }
                            enriched + cachedTail
                        }
                    } else if (!isRateLimited() && !isWebApiRateLimited()) {
                        fetchUserPlaylistsViaWebApi(token)
                    } else {
                        userPlaylistsCache?.second ?: emptyList()
                    }

                    val homePlaylists = homeDeferred.await()
                    Log.i(
                        TAG,
                        "Spotify playlists refreshed: library=${libraryPlaylists.size} home=${homePlaylists.size} " +
                            "pathfinderLimited=${isRateLimited()} webLimited=${isWebApiRateLimited()} " +
                            "homeNames=${homePlaylists.take(8).joinToString(" | ") { it.name }}",
                    )
                    val rawPlaylists = if (homePlaylists.isEmpty()) {
                        libraryPlaylists
                    } else {
                        (libraryPlaylists + homePlaylists).distinctBy { it.id }
                    }

                    val withKnownCounts = applyKnownCounts(rawPlaylists)
                    val playlists = if (resolveMissingCounts) {
                        hydrateMissingTrackCounts(withKnownCounts, HYDRATION_BUDGET_MS)
                    } else {
                        withKnownCounts
                    }
                    if (playlists.isNotEmpty()) {
                        userPlaylistsCache = System.currentTimeMillis() to playlists
                    }
                    playlists
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Failed to fetch user Spotify playlists: ${e.message}")
                userPlaylistsCache?.second ?: if (!isWebApiRateLimited()) {
                    runCatching { fetchUserPlaylistsViaWebApi(token) }.getOrDefault(emptyList())
                } else emptyList()
            }
        }
    }

    private fun applyKnownCounts(playlists: List<SpotifyUserPlaylist>): List<SpotifyUserPlaylist> {
        val now = System.currentTimeMillis()
        return playlists.map { pl ->
            if (pl.trackCount != null) {
                playlistCountCache[pl.id] = now to pl.trackCount
                pl
            } else {
                val cached = playlistCountCache[pl.id]?.takeIf { now - it.first < playlistCountTtlMs }?.second
                if (cached != null) pl.copy(trackCount = cached) else pl
            }
        }
    }

    /**
     * Resolves missing track counts for library playlists (libraryV3 omits them) in a
     * bounded, single-flight pass. Cached counts (30 min) are applied first; at most
     * [MAX_COUNT_HYDRATIONS] playlists are queried and the whole pass stops after
     * [budgetMs] so it can never hold the visible playlist list hostage.
     */
    suspend fun hydrateMissingTrackCounts(
        playlists: List<SpotifyUserPlaylist>,
        budgetMs: Long = HYDRATION_BUDGET_MS,
    ): List<SpotifyUserPlaylist> = withContext(Dispatchers.IO) {
        val preloaded = applyKnownCounts(playlists)
        if (preloaded.none { !it.isFromSpotifyHome && it.trackCount == null } || isRateLimited()) {
            return@withContext preloaded
        }
        countHydrateMutex.withLock {
            val locked = applyKnownCounts(preloaded)
            if (locked.none { !it.isFromSpotifyHome && it.trackCount == null } || isRateLimited()) {
                return@withContext locked
            }
            val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext locked
            val clientToken = spotifyAuthRepository.getClientToken()
            val missingIds = locked.filter { it.trackCount == null && !it.isFromSpotifyHome }
                .take(MAX_COUNT_HYDRATIONS)
                .mapTo(HashSet()) { it.id }
            val resolvedCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
            val semaphore = Semaphore(USER_PLAYLIST_COUNT_CONCURRENCY)
            kotlinx.coroutines.withTimeoutOrNull(budgetMs) {
                coroutineScope {
                    missingIds.map { pid ->
                        async {
                            if (!isRateLimited()) {
                                val count = semaphore.withPermit {
                                    fetchPlaylistTrackCount(pid, token, clientToken)
                                }
                                if (count != null) {
                                    playlistCountCache[pid] = System.currentTimeMillis() to count
                                    resolvedCounts[pid] = count
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
            if (resolvedCounts.isEmpty()) {
                locked
            } else {
                locked.map { pl ->
                    val count = resolvedCounts[pl.id]
                    if (pl.trackCount == null && count != null) pl.copy(trackCount = count) else pl
                }
            }
        }
    }

    /**
     * Pulls playlist cards from Spotify's Home feed (Made For You / Daily Mixes /
     * Discover Weekly / Release Radar / AI-generated or prompted playlists that
     * Spotify surfaces there but does not always include in libraryV3).
     */
    private suspend fun fetchHomeGeneratedPlaylists(
        token: String,
        clientToken: String?,
    ): List<SpotifyUserPlaylist> {
        if (isRateLimited()) {
            Log.i(TAG, "home feed skipped: pathfinder rate-limited")
            return emptyList()
        }
        val operation = com.lastwave.app.data.spotify.SpotifyWebPlayer.HOME_OPERATION
        val hash = runCatching {
            com.lastwave.app.data.spotify.SpotifyWebPlayer.findHash(client, operation)
        }.getOrNull()?.takeIf { it.isNotBlank() }
        if (hash == null) {
            Log.w(TAG, "home feed skipped: no persisted-query hash for '$operation' found in player bundles")
            return emptyList()
        }
        val timeZone = runCatching { java.util.TimeZone.getDefault()?.id }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "UTC"
        // Exact 2026 web-player shape first (sp_t comes from a missing cookie => "",
        // includeHomeChapterVideoCards is the remote-config flag, default false;
        // includeEpisodeContentRatingsV2 is required by the current operation),
        // then older/leaner shapes as fallbacks.
        val variableVariants = listOf(
            """{"includeHomeChapterVideoCards":false,"homeEndUserIntegration":"INTEGRATION_WEB_PLAYER","timeZone":"$timeZone","sp_t":"","facet":"","sectionItemsLimit":20,"includeEpisodeContentRatingsV2":false}""",
            """{"homeEndUserIntegration":"INTEGRATION_WEB_PLAYER","timeZone":"$timeZone","sp_t":"","facet":"","sectionItemsLimit":20,"includeEpisodeContentRatingsV2":false}""",
            """{"homeEndUserIntegration":"INTEGRATION_WEB_PLAYER","timeZone":"$timeZone","sp_t":"$homeSpT","facet":"","sectionItemsLimit":12}""",
            """{"homeEndUserIntegration":"INTEGRATION_WEB_PLAYER","timeZone":"$timeZone","sp_t":"$homeSpT","facet":null,"sectionItemsLimit":10,"teaserEligible":false}""",
        )
        var parsed: List<SpotifyUserPlaylist> = emptyList()
        for ((index, variables) in variableVariants.withIndex()) {
            // Prefer POST pathfinder/v2 for the Home operation (current web
            // player); fall back to GET v1 for older bundles.
            val postBody = pathfinderPostHome(variables, hash, token, clientToken)
            val getBody = if (postBody == null) pathfinderGet(operation, variables, hash, token, clientToken) else null
            val body = postBody ?: getBody
            val parsedNow = parseHomePlaylists(body.orEmpty())
            Log.i(
                TAG,
                "home feed variant ${index + 1}: via=${if (postBody != null) "POST" else if (getBody != null) "GET" else "none"} " +
                    "chars=${body?.length ?: 0} hasSections=${body?.contains("sectionContainer") == true} " +
                    "parsed=${parsedNow.size} bodyHead=${body?.take(120)?.replace("\n", " ").orEmpty()}",
            )
            if (parsedNow.isNotEmpty()) {
                parsed = parsedNow
                break
            }
        }
        Log.i(
            TAG,
            if (parsed.isEmpty()) "home feed returned no playlist cards"
            else "home feed parsed ${parsed.size} playlists: ${parsed.take(12).joinToString(" | ") { "${it.name} (${it.id})" }}",
        )
        return parsed
    }

    private data class HttpResult(val code: Int, val body: String, val retryAfter: String?)

    /**
     * Cancellable OkHttp call: coroutine timeouts and cancellation abort the request
     * promptly instead of leaving a blocking `execute()` holding the caller until its
     * 20 s call timeout (which made every fetch timeout in Library ineffective).
     */
    private suspend fun Call.awaitHttp(): HttpResult = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use { resp ->
                        HttpResult(resp.code, resp.body?.string().orEmpty(), resp.header("Retry-After"))
                    }
                }
                if (cont.isActive) cont.resumeWith(result)
            }
        })
    }

    /** POST fallback for Pathfinder operations that reject the v1 GET form. */
    private suspend fun pathfinderPostHome(
        variables: String,
        hash: String,
        token: String,
        clientToken: String?,
    ): String? {
        if (isRateLimited() || hash.isBlank()) return null
        val bodyJson = """{"operationName":"home","variables":$variables,"extensions":{"persistedQuery":{"version":1,"sha256Hash":"$hash"}}}"""
        val request = Request.Builder()
            .url("https://api-partner.spotify.com/pathfinder/v2/query")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", DESKTOP_USER_AGENT)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("app-platform", "WebPlayer")
            .header("Origin", "https://open.spotify.com")
            .header("Referer", "https://open.spotify.com/")
            .apply { if (!clientToken.isNullOrBlank()) header("Client-Token", clientToken) }
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            val (code, responseBody, retryAfter) = client.newCall(request).awaitHttp()
            if (code == 429) {
                val retryAfterSec = retryAfter?.trim()?.toLongOrNull()?.coerceIn(30L, 300L) ?: 90L
                rateLimitedUntilMs.set(System.currentTimeMillis() + retryAfterSec * 1000L)
                null
            } else if (code !in 200..299) {
                Log.w(TAG, "home POST failed HTTP $code")
                null
            } else {
                if (!responseBody.contains("\"data\"")) {
                    Log.w(TAG, "home POST returned no data: ${responseBody.take(180)}")
                }
                responseBody.takeIf { it.contains("\"data\"") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "home POST failed: ${e.message}")
            null
        }
    }

    /**
     * Walks a JSON subtree looking for the richest object carrying a
     * `spotify:playlist:<id>` uri. Spotify keeps wrapping generated, prompted
     * and AI playlist cards in new `data`/`item` layers; a recursive search
     * survives any wrapper depth instead of hard-coding each shape.
     */
    private fun JsonObject.findSpotifyPlaylistPayload(maxDepth: Int = 8): JsonObject? {
        val queue = ArrayDeque<Pair<JsonObject, Int>>()
        queue.add(this to 0)
        var best: JsonObject? = null
        var bestScore = -1
        while (queue.isNotEmpty()) {
            val (obj, depth) = queue.removeFirst()
            val uri = (obj["uri"] as? JsonPrimitive)?.contentOrNull
            if (!uri.isNullOrBlank() && uri.startsWith(SPOTIFY_PLAYLIST_URI)) {
                val score = listOf("name", "images", "ownerV2", "owner", "content", "tracks", "description", "revisionId")
                    .count { key -> obj[key]?.let { it !is kotlinx.serialization.json.JsonNull } == true }
                if (score > bestScore) {
                    best = obj
                    bestScore = score
                }
            }
            if (depth >= maxDepth) continue
            for (key in NESTED_PLAYLIST_KEYS) {
                (obj[key] as? JsonObject)?.let { queue.add(it to depth + 1) }
            }
        }
        return best
    }

    internal fun parseHomePlaylists(body: String): List<SpotifyUserPlaylist> {
        if (body.isBlank()) return emptyList()
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val sections = root["data"]?.jsonObject?.get("home")?.jsonObject
            ?.get("sectionContainer")?.jsonObject?.get("sections")?.jsonObject
            ?.get("items")?.jsonArray.orEmpty()
        val out = LinkedHashMap<String, SpotifyUserPlaylist>()
        for (sectionEl in sections) {
            val section = sectionEl as? JsonObject ?: continue
            val sData = section["data"] as? JsonObject
            val sectionTitle = (
                sData?.get("title")?.jsonObject?.get("transformedLabel")?.jsonPrimitive?.contentOrNull
                    ?: sData?.get("title")?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                    ?: ""
                ).clean()
            val sectionItems = section["sectionItems"]?.jsonObject?.get("items")?.jsonArray.orEmpty()
            for (itemEl in sectionItems) {
                if (out.size >= MAX_HOME_PLAYLISTS) break
                val item = itemEl as? JsonObject ?: continue
                val data = item["content"]?.let { it as? JsonObject }?.findSpotifyPlaylistPayload()
                    ?: item.findSpotifyPlaylistPayload()
                    ?: continue
                val uri = data["uri"]?.jsonPrimitive?.contentOrNull ?: continue
                if (!uri.startsWith(SPOTIFY_PLAYLIST_URI)) continue
                val id = uri.removePrefix(SPOTIFY_PLAYLIST_URI).takeIf { it.isNotBlank() } ?: continue
                if (out.containsKey(id)) continue
                val name = data["name"]?.jsonPrimitive?.contentOrNull?.clean()?.takeIf { it.isNotBlank() }
                    ?: (data["profile"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.clean()?.takeIf { it.isNotBlank() }
                    ?: continue
                val imageObj = data["images"]?.jsonObject?.get("items")?.jsonArray?.firstOrNull() as? JsonObject
                val img = imageObj?.get("sources")?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                    ?: imageObj?.get("url")?.jsonPrimitive?.contentOrNull
                    ?: data["images"]?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                val ownerName = data["ownerV2"]?.jsonObject?.get("data")?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: data["owner"]?.jsonObject?.get("display_name")?.jsonPrimitive?.contentOrNull
                out[id] = SpotifyUserPlaylist(
                    id = id,
                    name = name,
                    description = sectionTitle.takeIf { it.isNotBlank() } ?: "Made for you",
                    artworkUrl = img,
                    trackCount = extractLibraryPlaylistCount(data),
                    snapshotId = data["revisionId"]?.jsonPrimitive?.contentOrNull
                        ?: data["snapshot_id"]?.jsonPrimitive?.contentOrNull,
                    ownerName = ownerName,
                    isFromSpotifyHome = true,
                )
            }
        }
        return out.values.toList()
    }

    data class LikedSongsHeadSnapshot(
        val totalCount: Int,
        val topTrackId: String?,
    )

    /**
     * Fetches a 1-request snapshot (`limit=1`) of Spotify Liked Songs: total count + newest liked
     * track's Spotify ID, with automatic Spotify Web API `/v1/me/tracks?limit=1` fallback if
     * Pathfinder fails or rotates hashes.
     */
    suspend fun fetchLikedSongsHeadSnapshot(): LikedSongsHeadSnapshot? = withContext(Dispatchers.IO) {
        if (isRateLimited()) return@withContext null
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext null
        val clientToken = spotifyAuthRepository.getClientToken()
        try {
            val variables = """{"offset":0,"limit":1}"""
            val body = pathfinderGet("fetchLibraryTracks", variables, HASH_FETCH_LIBRARY_TRACKS, token, clientToken)
            if (!body.isNullOrBlank()) {
                val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                val tracksObj = root?.get("data")?.jsonObject?.get("me")?.jsonObject
                    ?.get("library")?.jsonObject?.get("tracks")?.jsonObject
                val totalCount = tracksObj?.get("totalCount")?.jsonPrimitive?.intOrNull
                if (totalCount != null) {
                    val firstItem = tracksObj["items"]?.jsonArray?.firstOrNull() as? JsonObject
                    val trackWrapper = firstItem?.get("track") as? JsonObject
                    val trackObj = trackWrapper?.get("data") as? JsonObject ?: trackWrapper
                    val uri = (trackWrapper?.get("_uri") as? JsonPrimitive)?.contentOrNull
                        ?: (trackObj?.get("uri") as? JsonPrimitive)?.contentOrNull
                        ?: (trackObj?.get("id") as? JsonPrimitive)?.contentOrNull
                    val topId = uri?.removePrefix("spotify:track:")?.takeIf { it.isNotBlank() && !it.contains(':') }
                    return@withContext LikedSongsHeadSnapshot(totalCount = totalCount, topTrackId = topId)
                }
            }
            // Fallback to Spotify Web API /v1/me/tracks?limit=1 so rotated hashes never silence sync.
            fetchLikedSongsHeadViaWebApi(token)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            runCatching { fetchLikedSongsHeadViaWebApi(token) }.getOrNull()
        }
    }

    private fun fetchLikedSongsHeadViaWebApi(token: String): LikedSongsHeadSnapshot? {
        if (isRateLimited()) return null
        val req = Request.Builder()
            .url("https://api.spotify.com/v1/me/tracks?limit=1")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (resp.code == 429) {
                    val retryAfter = resp.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(30L, 300L) ?: 60L
                    rateLimitedUntilMs.set(System.currentTimeMillis() + retryAfter * 1000L)
                    return@use null
                }
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                val root = json.parseToJsonElement(body).jsonObject
                val total = root["total"]?.jsonPrimitive?.intOrNull ?: return@use null
                val firstTrack = (root["items"]?.jsonArray?.firstOrNull() as? JsonObject)
                    ?.get("track") as? JsonObject
                val topId = firstTrack?.get("id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                LikedSongsHeadSnapshot(totalCount = total, topTrackId = topId)
            }
        }.getOrNull()
    }

    /**
     * Fetches only the total count of the user's Spotify Liked Songs collection.
     */
    suspend fun fetchLikedSongsCount(): Int? = withContext(Dispatchers.IO) {
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext null
        val clientToken = spotifyAuthRepository.getClientToken()
        try {
            val variables = """{"offset":0,"limit":1}"""
            val body = pathfinderGet("fetchLibraryTracks", variables, HASH_FETCH_LIBRARY_TRACKS, token, clientToken)
            val parsed = body?.let(::parseLikedSongsTotalCount)
            parsed ?: fetchLikedSongsHeadViaWebApi(token)?.totalCount
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Failed to fetch Spotify Liked Songs count: ${e.message}")
            null
        }
    }

    private suspend fun fetchPlaylistTrackCount(id: String, token: String, clientToken: String?): Int? {
        val variables = """{"uri":"spotify:playlist:$id","offset":0,"limit":1,"enableWatchFeedEntrypoint":false}"""
        val body = pathfinderGet("fetchPlaylist", variables, HASH_FETCH_PLAYLIST, token, clientToken) ?: return null
        return parsePlaylistTotalCount(body)
    }

    internal fun parseUserPlaylists(body: String): List<SpotifyUserPlaylist> {
        if (body.isBlank()) return emptyList()
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val libraryItems = root["data"]?.jsonObject?.get("me")?.jsonObject
            ?.get("libraryV3")?.jsonObject?.get("items")?.jsonArray.orEmpty()

        return libraryItems.mapNotNull { itemElement ->
            val obj = itemElement as? JsonObject ?: return@mapNotNull null
            // Tolerates nested wrapper shapes used by generated / AI / prompted
            // playlists (PlaylistResponseWrapper inside PromptedPlaylistWrapper
            // inside item.data …) by searching the whole item subtree.
            val plData = (obj["item"] as? JsonObject)?.findSpotifyPlaylistPayload()
                ?: obj.findSpotifyPlaylistPayload()
                ?: return@mapNotNull null
            val uri = plData["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (!uri.startsWith(SPOTIFY_PLAYLIST_URI)) return@mapNotNull null
            val id = uri.removePrefix(SPOTIFY_PLAYLIST_URI)
            if (id.isBlank()) return@mapNotNull null

            val name = plData["name"]?.jsonPrimitive?.contentOrNull?.clean()?.takeIf { it.isNotBlank() }
                ?: "Spotify Playlist"
            val desc = plData["description"]?.jsonPrimitive?.contentOrNull
            val img = plData["images"]?.jsonObject?.get("items")?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("sources")?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            val snapshotId = plData["revisionId"]?.jsonPrimitive?.contentOrNull
                ?: plData["snapshot_id"]?.jsonPrimitive?.contentOrNull
            val ownerName = plData["ownerV2"]?.jsonObject?.get("data")?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
            val addedAtMs = parseIsoTimestampMillis(obj["addedAt"]?.jsonObject?.get("isoString")?.jsonPrimitive?.contentOrNull)

            SpotifyUserPlaylist(
                id = id,
                name = name,
                description = desc,
                artworkUrl = img,
                trackCount = extractLibraryPlaylistCount(plData),
                snapshotId = snapshotId,
                ownerName = ownerName,
                createdAtMillis = addedAtMs,
            )
        }
    }

    private fun extractLibraryPlaylistCount(plData: JsonObject): Int? =
        plData["content"]?.jsonObject?.get("totalCount")?.jsonPrimitive?.intOrNull
            ?: plData["tracks"]?.jsonObject?.get("totalCount")?.jsonPrimitive?.intOrNull
            ?: plData["tracks"]?.jsonObject?.get("total")?.jsonPrimitive?.intOrNull
            ?: plData["totalCount"]?.jsonPrimitive?.intOrNull

    internal fun parsePlaylistTotalCount(body: String): Int? {
        if (body.isBlank()) return null
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        return root["data"]?.jsonObject?.get("playlistV2")?.jsonObject
            ?.get("content")?.jsonObject?.get("totalCount")?.jsonPrimitive?.intOrNull
    }

    internal fun parseLikedSongsTotalCount(body: String): Int? {
        if (body.isBlank()) return null
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        return root["data"]?.jsonObject?.get("me")?.jsonObject
            ?.get("library")?.jsonObject?.get("tracks")?.jsonObject
            ?.get("totalCount")?.jsonPrimitive?.intOrNull
    }

    /**
     * Fetches the user's Spotify Liked Songs collection (Pathfinder + Web API fallback),
     * capturing both display metadata and Spotify track IDs for live heart sync.
     */
    suspend fun fetchLikedSongs(forceRefresh: Boolean = false): ExternalPlaylistResult = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            playlistCache["__liked_songs__"]?.takeIf { System.currentTimeMillis() - it.first < cacheTtlMs }
                ?.let { return@withContext it.second }
        }
        val entries = fetchLikedSongsWithIds(forceRefresh = forceRefresh)
        val rows = entries.map {
            ExternalTrackRow(
                title = it.title,
                artist = it.artist,
                album = it.album,
                artworkUrl = it.artworkUrl,
                durationMs = it.durationMs,
                isrc = it.isrc,
                spotifyId = it.spotifyId,
                previewUrl = it.previewUrl,
            )
        }
        ExternalPlaylistResult(
            source = ExternalPlaylistSource.SPOTIFY,
            title = "Spotify Liked Songs",
            author = "Spotify",
            rows = rows,
        ).also { result ->
            if (result.rows.isNotEmpty()) {
                putPlaylistCache("__liked_songs__", result)
            }
        }
    }

    data class SpotifyLikedTrackEntry(
        val spotifyId: String?,
        val title: String,
        val artist: String,
        val album: String? = null,
        val artworkUrl: String? = null,
        val durationMs: Long? = null,
        val isrc: String? = null,
        val previewUrl: String? = null,
        val addedAt: String? = null,
    )

    data class SpotifyLikedFetchResult(
        val entries: List<SpotifyLikedTrackEntry>,
        val isComplete: Boolean,
        val totalCount: Int = 0,
        val abortedByBackground: Boolean = false,
    )

    suspend fun fetchLikedSongsWithIds(forceRefresh: Boolean = false): List<SpotifyLikedTrackEntry> =
        fetchLikedSongsWithStatus(forceRefresh).entries

    suspend fun fetchLikedSongsWithStatus(
        forceRefresh: Boolean = false,
        cancelWhenBackgrounded: Boolean = false,
    ): SpotifyLikedFetchResult = withContext(Dispatchers.IO) {
        val token = spotifyAuthRepository.getPersonalToken()
            ?: throw IllegalStateException("Spotify account is not connected.")
        val clientToken = spotifyAuthRepository.getClientToken()

        val entries = mutableListOf<SpotifyLikedTrackEntry>()
        var offset = 0
        var totalCount = Int.MAX_VALUE
        var pages = 0
        var pathfinderComplete = false
        var abortedForBackground = false

        while (offset < totalCount && pages < MAX_LIKED_PAGES) {
            // Interactive resume sync must stop dead when the user leaves Onyx;
            // fetchLibraryTracks is exempt from the background metadata gate.
            if (cancelWhenBackgrounded && !com.lastwave.app.util.AppVisibility.isForeground) {
                abortedForBackground = true
                break
            }
            pages++
            val variables = """{"offset":$offset,"limit":50}"""
            val body = pathfinderGet("fetchLibraryTracks", variables, HASH_FETCH_LIBRARY_TRACKS, token, clientToken)
                ?: break

            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: break
            val tracksObj = root["data"]?.jsonObject?.get("me")?.jsonObject
                ?.get("library")?.jsonObject?.get("tracks")?.jsonObject ?: break

            totalCount = tracksObj["totalCount"]?.jsonPrimitive?.intOrNull ?: 0
            val items = tracksObj["items"]?.jsonArray.orEmpty()
            if (items.isEmpty()) {
                pathfinderComplete = offset >= totalCount
                break
            }

            for (item in items) {
                val itemObj = item as? JsonObject ?: continue
                val addedAt = itemObj["addedAt"]?.jsonObject?.get("isoString")?.jsonPrimitive?.contentOrNull
                    ?: (itemObj["added_at"] as? JsonPrimitive)?.contentOrNull
                val trackWrapper = itemObj["track"] as? JsonObject
                val trackObj = trackWrapper?.get("data") as? JsonObject
                    ?: trackWrapper
                    ?: continue
                val uri = (trackWrapper?.get("_uri") as? JsonPrimitive)?.contentOrNull
                    ?: (trackObj["uri"] as? JsonPrimitive)?.contentOrNull
                    ?: (trackObj["id"] as? JsonPrimitive)?.contentOrNull
                val spotifyId = uri?.removePrefix("spotify:track:")?.takeIf { it.isNotBlank() && !it.contains(':') }
                val name = trackObj["name"]?.jsonPrimitive?.contentOrNull?.clean() ?: continue
                if (name.isBlank()) continue
                val artists = trackObj["artists"]?.jsonObject?.get("items")?.jsonArray?.mapNotNull { art ->
                    (art as? JsonObject)?.get("profile")?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                        ?: (art as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                }?.joinToString(", ").orEmpty()
                val albumObj = trackObj["albumOfTrack"] as? JsonObject ?: trackObj["album"] as? JsonObject
                val album = albumObj?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                val artworkUrl = albumObj?.get("coverArt")?.jsonObject?.get("sources")?.jsonArray
                    ?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                    ?: albumObj?.get("images")?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                val durationMs = trackObj["duration"]?.jsonObject?.get("totalMilliseconds")?.jsonPrimitive?.longOrNull
                    ?: trackObj["trackDuration"]?.jsonObject?.get("totalMilliseconds")?.jsonPrimitive?.longOrNull
                    ?: (trackObj["duration_ms"] as? JsonPrimitive)?.longOrNull
                val isrc = trackObj["external_ids"]?.jsonObject?.get("isrc")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: trackObj["isrc"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val previewUrl = (trackObj["preview_url"] as? JsonPrimitive)?.contentOrNull
                    ?: trackObj["previews"]?.jsonObject?.get("audioPreviews")?.jsonObject?.get("items")
                        ?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                entries += SpotifyLikedTrackEntry(
                    spotifyId = spotifyId,
                    title = name,
                    artist = artists,
                    album = album,
                    artworkUrl = artworkUrl,
                    durationMs = durationMs?.takeIf { it > 0L },
                    isrc = isrc,
                    previewUrl = previewUrl?.takeIf { it.isNotBlank() },
                    addedAt = addedAt?.takeIf { it.isNotBlank() },
                )
            }

            offset += items.size
            if (offset >= totalCount) {
                pathfinderComplete = true
                break
            }
            if (pages % 5 == 0) kotlinx.coroutines.delay(50L)
        }

        val resolvedTotal = if (totalCount == Int.MAX_VALUE) 0 else totalCount
        if (entries.isNotEmpty() && pathfinderComplete) {
            return@withContext SpotifyLikedFetchResult(entries, isComplete = true, totalCount = resolvedTotal)
        }
        // Fallback to standard Spotify Web API /v1/me/tracks if Pathfinder hash rotated or truncated
        val webResult = if (!abortedForBackground && !isRateLimited() && !isWebApiRateLimited()) {
            fetchLikedSongsViaWebApiWithStatus(token, cancelWhenBackgrounded = cancelWhenBackgrounded)
        } else null
        if (webResult != null && (webResult.isComplete || webResult.entries.size > entries.size)) {
            return@withContext webResult
        }
        SpotifyLikedFetchResult(
            entries = entries,
            isComplete = pathfinderComplete,
            totalCount = resolvedTotal,
            abortedByBackground = abortedForBackground,
        )
    }

    /** Two-way Spotify heart sync (save/remove track in Spotify Liked Songs via Web API). */
    suspend fun setSpotifyTrackLiked(spotifyTrackId: String, liked: Boolean): Boolean = withContext(Dispatchers.IO) {
        val cleanId = spotifyTrackId.removePrefix("spotify:track:").trim()
        if (cleanId.isBlank()) return@withContext false
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext false
        val url = "https://api.spotify.com/v1/me/tracks?ids=${Uri.encode(cleanId)}"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
        val request = if (liked) {
            reqBuilder.put(okhttp3.RequestBody.create(null, ByteArray(0))).build()
        } else {
            reqBuilder.delete().build()
        }
        runCatching {
            client.newCall(request).execute().use { resp -> resp.isSuccessful }
        }.getOrDefault(false)
    }

    private suspend fun fetchUserPlaylistsViaWebApi(token: String): List<SpotifyUserPlaylist> {
        if (isWebApiRateLimited()) return emptyList()
        val out = mutableListOf<SpotifyUserPlaylist>()
        var nextUrl: String? = "https://api.spotify.com/v1/me/playlists?limit=50"
        var pages = 0
        while (!nextUrl.isNullOrBlank() && pages < 15) {
            pages++
            val req = Request.Builder()
                .url(nextUrl)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
            val body = try {
                val (code, responseBody, retryAfterHeader) = client.newCall(req).awaitHttp()
                if (code == 429) {
                    val retryAfter = retryAfterHeader?.trim()?.toLongOrNull()?.coerceIn(30L, 300L) ?: 60L
                    webApiRateLimitedUntilMs.set(System.currentTimeMillis() + retryAfter * 1000L)
                    null
                } else if (code in 200..299) {
                    responseBody
                } else {
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: break
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: break
            val items = root["items"]?.jsonArray.orEmpty()
            for (el in items) {
                val obj = el as? JsonObject ?: continue
                val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.clean()?.takeIf { it.isNotBlank() }
                    ?: "Spotify Playlist"
                val desc = obj["description"]?.jsonPrimitive?.contentOrNull
                val img = obj["images"]?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                val count = obj["tracks"]?.jsonObject?.get("total")?.jsonPrimitive?.intOrNull
                val snapshotId = obj["snapshot_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val ownerName = obj["owner"]?.jsonObject?.get("display_name")?.jsonPrimitive?.contentOrNull
                out += SpotifyUserPlaylist(
                    id = id,
                    name = name,
                    description = desc,
                    artworkUrl = img,
                    trackCount = count,
                    snapshotId = snapshotId,
                    ownerName = ownerName,
                )
            }
            nextUrl = root["next"]?.jsonPrimitive?.contentOrNull
        }
        return out.distinctBy { it.id }
    }

    private fun fetchPlaylistViaWebApi(id: String, token: String): ExternalPlaylistResult? {
        if (isWebApiRateLimited()) return null
        val metaReq = Request.Builder()
            .url("https://api.spotify.com/v1/playlists/$id?fields=name,owner(display_name),images,snapshot_id")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        val metaBody = runCatching {
            client.newCall(metaReq).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
        }.getOrNull()
        val metaRoot = metaBody?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val title = metaRoot?.get("name")?.jsonPrimitive?.contentOrNull?.clean()?.takeIf { it.isNotBlank() }
            ?: "Spotify Playlist"
        val author = metaRoot?.get("owner")?.jsonObject?.get("display_name")?.jsonPrimitive?.contentOrNull
        val artworkUrl = metaRoot?.get("images")?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
        val snapshotId = metaRoot?.get("snapshot_id")?.jsonPrimitive?.contentOrNull

        val rows = mutableListOf<ExternalTrackRow>()
        var nextUrl: String? = "https://api.spotify.com/v1/playlists/$id/tracks?limit=100"
        var pages = 0
        while (!nextUrl.isNullOrBlank() && pages < 100) {
            pages++
            val req = Request.Builder()
                .url(nextUrl)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
            val body = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 429) {
                        val retryAfter = resp.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(30L, 300L) ?: 60L
                        webApiRateLimitedUntilMs.set(System.currentTimeMillis() + retryAfter * 1000L)
                        Log.w(TAG, "Web API playlist tracks rate-limited (HTTP 429) — backing off ${retryAfter}s")
                        return@use null
                    }
                    if (resp.isSuccessful) resp.body?.string() else null
                }
            }.getOrNull() ?: break
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: break
            val items = root["items"]?.jsonArray.orEmpty()
            for (el in items) {
                val itemObj = el as? JsonObject ?: continue
                val addedAt = itemObj["added_at"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val track = itemObj["track"] as? JsonObject ?: continue
                val name = track["name"]?.jsonPrimitive?.contentOrNull?.clean() ?: continue
                if (name.isBlank()) continue
                val artists = track["artists"]?.jsonArray?.mapNotNull {
                    (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                }?.joinToString(", ").orEmpty()
                val albumObj = track["album"] as? JsonObject
                val album = albumObj?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                val trackArt = albumObj?.get("images")?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                val durationMs = (track["duration_ms"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
                val isrc = track["external_ids"]?.jsonObject?.get("isrc")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val spotifyId = track["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val previewUrl = track["preview_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                rows += ExternalTrackRow(
                    title = name,
                    artist = artists,
                    album = album,
                    artworkUrl = trackArt,
                    durationMs = durationMs,
                    isrc = isrc,
                    spotifyId = spotifyId,
                    previewUrl = previewUrl,
                    addedAt = addedAt,
                )
            }
            nextUrl = root["next"]?.jsonPrimitive?.contentOrNull
        }
        return if (rows.isEmpty()) null else buildResult(title, author, artworkUrl, rows, snapshotId)
    }

    /**
     * Fetches full Spotify metadata (title, artists, album, duration, ISRC, previewUrl, artwork)
     * for a single Spotify track ID or URL when connected, or null if unavailable.
     */
    suspend fun fetchTrackMetadata(urlOrId: String): ExternalTrackRow? = withContext(Dispatchers.IO) {
        val raw = urlOrId.trim()
        val id = when {
            raw.startsWith(SPOTIFY_TRACK_URI) -> raw.removePrefix(SPOTIFY_TRACK_URI)
            raw.contains("/track/") -> raw.substringAfter("/track/").substringBefore('?').substringBefore('/')
            raw.matches(Regex("[A-Za-z0-9]{22}")) -> raw
            else -> null
        }?.takeIf { it.isNotBlank() } ?: return@withContext null

        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext null
        val req = Request.Builder()
            .url("https://api.spotify.com/v1/tracks/$id")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        val body = runCatching {
            client.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
        }.getOrNull() ?: return@withContext null
        val track = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return@withContext null
        val name = track["name"]?.jsonPrimitive?.contentOrNull?.clean() ?: return@withContext null
        val artists = track["artists"]?.jsonArray?.mapNotNull {
            (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
        }?.joinToString(", ").orEmpty()
        val albumObj = track["album"] as? JsonObject
        val album = albumObj?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
        val artworkUrl = albumObj?.get("images")?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
        val durationMs = (track["duration_ms"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
        val isrc = track["external_ids"]?.jsonObject?.get("isrc")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val previewUrl = track["preview_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ExternalTrackRow(
            title = name,
            artist = artists,
            album = album,
            artworkUrl = artworkUrl,
            durationMs = durationMs,
            isrc = isrc,
            spotifyId = id,
            previewUrl = previewUrl,
            isExplicit = (track["explicit"] as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true) == true,
        )
    }

    private fun fetchLikedSongsViaWebApiWithStatus(
        token: String,
        cancelWhenBackgrounded: Boolean = false,
    ): SpotifyLikedFetchResult {
        if (isWebApiRateLimited()) return SpotifyLikedFetchResult(emptyList(), isComplete = false)
        val entries = mutableListOf<SpotifyLikedTrackEntry>()
        var nextUrl: String? = "https://api.spotify.com/v1/me/tracks?limit=50"
        var pages = 0
        var complete = false
        var totalCount = 0
        var abortedForBackground = false
        while (!nextUrl.isNullOrBlank() && pages < MAX_LIKED_PAGES) {
            if (cancelWhenBackgrounded && !com.lastwave.app.util.AppVisibility.isForeground) {
                abortedForBackground = true
                break
            }
            pages++
            val req = Request.Builder()
                .url(nextUrl)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
            val body = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 429) {
                        val retryAfter = resp.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(30L, 300L) ?: 60L
                        webApiRateLimitedUntilMs.set(System.currentTimeMillis() + retryAfter * 1000L)
                        return@use null
                    }
                    if (resp.isSuccessful) resp.body?.string() else null
                }
            }.getOrNull() ?: break
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: break
            root["total"]?.jsonPrimitive?.intOrNull?.let { totalCount = it }
            val items = root["items"]?.jsonArray.orEmpty()
            for (el in items) {
                val itemObj = el as? JsonObject ?: continue
                val addedAt = itemObj["added_at"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val track = itemObj["track"] as? JsonObject ?: continue
                val id = track["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val name = track["name"]?.jsonPrimitive?.contentOrNull?.clean() ?: continue
                if (name.isBlank()) continue
                val artists = track["artists"]?.jsonArray?.mapNotNull {
                    (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                }?.joinToString(", ").orEmpty()
                val albumObj = track["album"] as? JsonObject
                val album = albumObj?.get("name")?.jsonPrimitive?.contentOrNull?.clean()
                val artworkUrl = albumObj?.get("images")?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                val durationMs = (track["duration_ms"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
                val isrc = track["external_ids"]?.jsonObject?.get("isrc")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val previewUrl = track["preview_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                entries += SpotifyLikedTrackEntry(
                    spotifyId = id,
                    title = name,
                    artist = artists,
                    album = album,
                    artworkUrl = artworkUrl,
                    durationMs = durationMs,
                    isrc = isrc,
                    previewUrl = previewUrl,
                    addedAt = addedAt,
                )
            }
            nextUrl = root["next"]?.jsonPrimitive?.contentOrNull
            if (nextUrl.isNullOrBlank()) {
                complete = true
                break
            }
        }
        return SpotifyLikedFetchResult(
            entries = entries,
            isComplete = complete,
            totalCount = totalCount,
            abortedByBackground = abortedForBackground,
        )
    }

    internal fun parseIsoTimestampMillis(iso: String?): Long? {
        val raw = iso?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrNull()
    }

    /**
     * Fetches and matches the user's Spotify Liked Songs to playable YouTube Music tracks.
     */
    suspend fun fetchAndMatchLikedSongs(): ExternalImportResult = withContext(Dispatchers.IO) {
        val playlist = fetchLikedSongs()
        matchRowsToTracks(playlist.rows, playlist.title)
    }

    /**
     * Fetches the playlist and resolves every row to a playable YouTube Music
     * track, mirroring [CsvPlaylistImporter]'s bounded fan-out.
     */
    suspend fun fetchAndMatch(urlOrId: String): ExternalImportResult = withContext(Dispatchers.IO) {
        val playlist = fetchPlaylist(urlOrId)
        matchRowsToTracks(playlist.rows, playlist.title)
    }

    private suspend fun matchRowsToTracks(
        rows: List<ExternalTrackRow>,
        suggestedTitle: String,
    ): ExternalImportResult = coroutineScope {
        val limiter = Semaphore(4)
        val matchedResults = rows.map { row ->
            async {
                limiter.withPermit {
                    val match = try {
                        innerTube.findBestMatchOrNull(
                            title = row.title,
                            artist = row.artist,
                            prefetchStreams = false,
                            expectedDurationMs = row.durationMs,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    // Preserve every track with its authoritative Spotify metadata even when
                    // an immediate YouTube match isn't found — MusicPlayer resolves lazily on play.
                    val track = GeneratedTrack(
                        name = row.title,
                        artist = row.artist,
                        album = row.album ?: match?.album,
                        artworkUrl = row.artworkUrl ?: match?.artworkUrl,
                        durationMs = row.durationMs ?: match?.durationSeconds?.takeIf { it > 0 }?.times(1_000L),
                        isrc = row.isrc,
                        spotifyId = row.spotifyId,
                        previewUrl = row.previewUrl,
                        url = match?.videoId?.takeIf { it.isNotBlank() }
                            ?.let { "https://music.youtube.com/watch?v=$it" }
                            .orEmpty(),
                        // Explicit flag drives clean-version matching when "Prefer clean"
                        // is selected; Spotify rows used to lose it, so clean matching
                        // never ran for those songs (e.g. Tame Impala - Loser).
                        isExplicit = row.isExplicit || match?.isExplicit == true,
                    )
                    track to (match != null)
                }
            }
        }.awaitAll()

        ExternalImportResult(
            source = ExternalPlaylistSource.SPOTIFY,
            suggestedTitle = suggestedTitle,
            totalRows = rows.size,
            matchedCount = matchedResults.count { it.second },
            tracks = matchedResults.map { it.first },
        )
    }

    /**
     * Depth-first walk over the parsed JSON tree in document order.
     *
     * Children must be pushed in reverse: the old implementation appended
     * values/array entries in forward order and popped from the end, which
     * visited every JSON array backwards. Spotify embed trackList arrays came
     * out reversed, so pasted-link imports saved playlists in reverse order.
     */
    private fun walk(root: JsonElement, visit: (JsonObject) -> Unit) {
        val pending = ArrayDeque<JsonElement>()
        pending.addLast(root)
        while (pending.isNotEmpty()) {
            when (val current = pending.removeLast()) {
                is JsonObject -> {
                    visit(current)
                    val values = current.values.toList()
                    for (i in values.indices.reversed()) pending.addLast(values[i])
                }
                is JsonArray -> {
                    for (i in current.indices.reversed()) pending.addLast(current[i])
                }
                else -> Unit
            }
        }
    }

    /** String value of [key], or null when absent, null or not a primitive. */
    private fun JsonObject.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.contentOrNull

    /** Collapses non-breaking spaces (Spotify pads artist lists with them) and trims. */
    private fun String.clean(): String = replace('\u00a0', ' ').trim()

    /** The embed JSON is HTML-escaped inside the script tag; undo the common entities. */
    private fun unescapeHtml(value: String): String = value
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    private fun emptyResult(fallbackTitle: String) = ExternalPlaylistResult(
        source = ExternalPlaylistSource.SPOTIFY,
        title = fallbackTitle,
        rows = emptyList(),
    )

    private companion object {
        const val PATHFINDER_ENDPOINT = "https://api-partner.spotify.com/pathfinder/v1/query"
        const val HASH_FETCH_PLAYLIST = "21ea11a6ac75a5f3e01fd365d29c18e0a4a8b7dc09f89bbb5d73910190c6acaf"
        const val HASH_LIBRARY_V3 = "390c78e5b951029bad359785e69b07b536a509c581cbcd0aded5e5067f187455"
        const val HASH_FETCH_LIBRARY_TRACKS = "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240"

        const val PATHFINDER_ATTEMPTS = 3
        const val MAX_PLAYLIST_CACHE_ENTRIES = 16
        const val MAX_HOME_PLAYLISTS = 60
        const val MAX_LIKED_PAGES = 200
        const val USER_PLAYLIST_COUNT_CONCURRENCY = 6
        /** Max missing counts resolved per hydration pass (libraryV3 omits track counts). */
        const val MAX_COUNT_HYDRATIONS = 12
        /** Total budget for resolving missing track counts; the list itself ships first. */
        const val HYDRATION_BUDGET_MS = 2_500L
        /** A forced refresh reuses a list fetched this recently (coalesces parallel callers). */
        const val FORCE_REFRESH_MIN_INTERVAL_MS = 8_000L
        const val EMBED_BASE = "https://open.spotify.com/embed/playlist/"
        const val SPOTIFY_TRACK_URI = "spotify:track:"
        const val SPOTIFY_PLAYLIST_URI = "spotify:playlist:"
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        val NEXT_DATA = Regex(
            """<script[^>]*\bid=["']__NEXT_DATA__["'][^>]*>(.*?)</script>""",
            RegexOption.DOT_MATCHES_ALL,
        )
    }
}
