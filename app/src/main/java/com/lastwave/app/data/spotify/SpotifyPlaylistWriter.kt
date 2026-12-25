package com.lastwave.app.data.spotify

import android.net.Uri
import android.util.Log
import com.lastwave.app.data.canvas.SpotifyCanvas
import com.lastwave.app.data.playlist.PlaylistRecencyStore
import com.lastwave.app.data.playlist.SpotifyPlaylistImporter
import com.lastwave.app.data.spotify.mirror.SpotifyMatchResult
import com.lastwave.app.data.spotify.mirror.SpotifyTrackMatcher
import com.lastwave.app.data.spotify.mirror.SpotifyTrackNormalizer
import com.lastwave.app.playback.PlayableTrack
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val TAG = "SpotifyPlaylistWriter"
private const val PATHFINDER_ENDPOINT = "https://api-partner.spotify.com/pathfinder/v2/query"
private const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * Performs live write mutations against the user's connected Spotify account:
 * - Adding tracks from Onyx into any Spotify playlist (Pathfinder v2 GraphQL `addToPlaylist`
 *   with automatic live-hash discovery + Spotify Web API REST fallback).
 * - Liking / unliking tracks in Spotify Liked Songs (Pathfinder v2 `addToLibrary` /
 *   `removeFromLibrary` + REST `/v1/me/tracks` fallback).
 */
@Singleton
class SpotifyPlaylistWriter @Inject constructor(
    okHttpClient: OkHttpClient,
    private val spotifyAuthRepository: SpotifyAuthRepository,
    private val spotifyTrackMatcher: SpotifyTrackMatcher,
    private val spotifyCanvas: SpotifyCanvas,
    private val spotifyPlaylistImporter: SpotifyPlaylistImporter,
    private val playlistRecencyStore: PlaylistRecencyStore,
) {
    private val client = okHttpClient.newBuilder()
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    data class AddResult(
        val success: Boolean,
        val spotifyTrackUri: String? = null,
        val errorMessage: String? = null,
    )

    /**
     * Resolves [track] to a Spotify track URI and appends it to [playlistId].
     */
    suspend fun addTrackToPlaylist(
        playlistId: String,
        track: PlayableTrack,
        playlistTitle: String? = null,
    ): AddResult = withContext(Dispatchers.IO) {
        val trackUri = resolveSpotifyTrackUri(track, forceRefresh = true)
            ?: resolveSpotifyTrackUriViaWebPlayer(
                track,
                spotifyAuthRepository.getPersonalToken().orEmpty(),
                spotifyAuthRepository.getClientToken(),
            )
            ?: return@withContext AddResult(false, errorMessage = "Couldn't match '${track.title}' on Spotify")
        addTrackUriToPlaylist(playlistId, trackUri, playlistTitle)
    }

    /**
     * Adds an already-resolved Spotify track URI. Bulk "add to playlists"
     * resolves the song once, then calls this for each playlist so Spotify's
     * search rate limit is not consumed N times.
     */
    suspend fun addTrackUriToPlaylist(
        playlistId: String,
        trackUri: String,
        playlistTitle: String? = null,
    ): AddResult = withContext(Dispatchers.IO) {
        val cleanPlaylistId = playlistId
            .removePrefix("sp_")
            .removePrefix("sp:")
            .removePrefix("spotify:playlist:")
            .trim()
        if (cleanPlaylistId.isBlank()) {
            return@withContext AddResult(false, errorMessage = "Invalid Spotify playlist ID")
        }
        val normalizedUri = SpotifyTrackNormalizer.extractSpotifyUri(trackUri)
            ?: return@withContext AddResult(false, errorMessage = "Invalid Spotify track URI")
        val token = spotifyAuthRepository.getPersonalToken()
            ?: return@withContext AddResult(false, errorMessage = "Connect Spotify to add tracks to Spotify playlists")
        val clientToken = spotifyAuthRepository.getClientToken()

        val playlistUri = "spotify:playlist:$cleanPlaylistId"

        // 1. Primary path: Spotify Web Player Pathfinder v2 GraphQL mutation
        val pathfinderOk = executeAddToPlaylistPathfinder(
            playlistUri = playlistUri,
            trackUris = listOf(normalizedUri),
            token = token,
            clientToken = clientToken,
        )

        // 2. Fallback path: Official Spotify Web API REST POST /v1/playlists/{id}/tracks
        val added = pathfinderOk || executeAddToPlaylistRest(
            playlistId = cleanPlaylistId,
            trackUri = normalizedUri,
            token = token,
        )

        if (added) {
            spotifyPlaylistImporter.invalidateCache(cleanPlaylistId)
            playlistRecencyStore.markModified(
                key = PlaylistRecencyStore.spotifyKey(cleanPlaylistId),
                title = playlistTitle,
            )
            Log.i(TAG, "Added $normalizedUri to Spotify playlist $cleanPlaylistId (via ${if (pathfinderOk) "pathfinder" else "rest"})")
            AddResult(success = true, spotifyTrackUri = normalizedUri)
        } else {
            AddResult(false, spotifyTrackUri = normalizedUri, errorMessage = "Spotify rejected adding to this playlist")
        }
    }

    /**
     * Resolves a track to its `spotify:track:<id>` URI using direct metadata first,
     * falling back to [SpotifyTrackMatcher] (ISRC + catalog fuzzy match).
     */
    suspend fun resolveSpotifyTrackUri(
        track: PlayableTrack,
        forceRefresh: Boolean = false,
        /** Extra Pathfinder search when the matcher returns LocalOnly (manual adds want it; bulk sync does not). */
        webPlayerFallback: Boolean = true,
    ): String? = withContext(Dispatchers.IO) {
        SpotifyTrackNormalizer.extractSpotifyUri(track)?.let { return@withContext it }
        val matched = try {
            when (val match = spotifyTrackMatcher.resolveTrack(track, forceRefresh = forceRefresh, minConfidence = 0.55f)) {
                is SpotifyMatchResult.Matched -> {
                    SpotifyTrackNormalizer.extractSpotifyUri(match.entity.spotifyUri)
                }
                is SpotifyMatchResult.LocalOnly -> null
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "Failed resolving Spotify URI for '${track.title}': ${e.message}")
            null
        }
        if (matched != null) return@withContext matched
        if (!webPlayerFallback) return@withContext null
        // The catalog matcher missed (often a stale LocalOnly verdict cached while the Web
        // API was 429-limited): ask the signed-in web player's Pathfinder search directly
        // before telling the user the song "couldn't be matched on Spotify".
        val personal = spotifyAuthRepository.getPersonalToken().orEmpty()
        val client = spotifyAuthRepository.getClientToken()
        if (personal.isNotBlank() && !client.isNullOrBlank()) {
            runCatching { resolveSpotifyTrackUriViaWebPlayer(track, personal, client) }.getOrNull()
        } else {
            null
        }
    }

    /**
     * Spotify's Web API catalog search is region/token sensitive and can miss
     * a track that the signed-in web player still finds. Try the player's own
     * Pathfinder search as a second resolver before reporting "couldn't match".
     */
    private suspend fun resolveSpotifyTrackUriViaWebPlayer(
        track: PlayableTrack,
        personalToken: String,
        clientToken: String?,
    ): String? = withContext(Dispatchers.IO) {
        if (clientToken.isNullOrBlank()) return@withContext null
        val match = runCatching {
            spotifyCanvas.searchTrack(
                personalToken = personalToken,
                clientToken = clientToken,
                title = track.title,
                artist = track.artist,
                durationMs = track.durationMs,
            )
        }.getOrNull() ?: return@withContext null
        val uri = match.uri?.takeIf { it.startsWith("spotify:track:") }
            ?: match.resolvedId?.takeIf { it.isNotBlank() }?.let { "spotify:track:$it" }
        uri
    }

    /**
     * Two-way Spotify Liked Songs mutation: tries Pathfinder `addToLibrary` / `removeFromLibrary`
     * first (works with web-player session tokens), then falls back to REST `/v1/me/tracks`.
     */
    suspend fun setTrackLiked(spotifyTrackIdOrUri: String, liked: Boolean): Boolean = withContext(Dispatchers.IO) {
        val trackUri = SpotifyTrackNormalizer.extractSpotifyUri(spotifyTrackIdOrUri) ?: return@withContext false
        val cleanId = trackUri.removePrefix("spotify:track:")
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext false
        val clientToken = spotifyAuthRepository.getClientToken()

        val operation = if (liked) {
            SpotifyWebPlayer.ADD_TO_LIBRARY_OPERATION
        } else {
            SpotifyWebPlayer.REMOVE_FROM_LIBRARY_OPERATION
        }
        val hash = resolveOperationHash(operation, SpotifyWebPlayer.LIBRARY_MUTATION_FALLBACK_HASH)
        val payload = buildJsonObject {
            put("operationName", operation)
            putJsonObject("variables") {
                put(
                    "libraryItemUris",
                    buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(trackUri)) },
                )
            }
            putJsonObject("extensions") {
                putJsonObject("persistedQuery") {
                    put("version", 1)
                    put("sha256Hash", hash)
                }
            }
        }.toString()

        if (postPathfinder(payload, token, clientToken)) {
            spotifyPlaylistImporter.invalidateCache()
            return@withContext true
        }
        // Fallback to REST /v1/me/tracks
        val restOk = spotifyPlaylistImporter.setSpotifyTrackLiked(cleanId, liked)
        if (restOk) spotifyPlaylistImporter.invalidateCache()
        restOk
    }

    /**
     * Batch-adds Spotify track URIs (`spotify:track:...`) to [playlistId] (chunks of 100).
     * Returns the number of URIs successfully added.
     */
    suspend fun addTrackUrisToPlaylist(
        playlistId: String,
        trackUris: List<String>,
    ): Int = withContext(Dispatchers.IO) {
        val cleanPlaylistId = cleanSpotifyPlaylistId(playlistId) ?: return@withContext 0
        val normalized = trackUris.mapNotNull { SpotifyTrackNormalizer.extractSpotifyUri(it) }.distinct()
        if (normalized.isEmpty()) return@withContext 0
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext 0
        val clientToken = spotifyAuthRepository.getClientToken()
        var added = 0
        for (chunk in normalized.chunked(100)) {
            val restPayload = buildJsonObject {
                put("uris", buildJsonArray { chunk.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            }.toString()
            val req = Request.Builder()
                .url("https://api.spotify.com/v1/playlists/${Uri.encode(cleanPlaylistId)}/tracks")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .post(restPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val restOk = runCatching { client.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
            if (restOk) {
                added += chunk.size
            } else {
                // Fallback to per-track Pathfinder v2 when Web API rejects web-player tokens.
                for (uri in chunk) {
                    if (executeAddToPlaylistPathfinder("spotify:playlist:$cleanPlaylistId", listOf(uri), token, clientToken)) {
                        added++
                    }
                }
            }
        }
        if (added > 0) spotifyPlaylistImporter.invalidateCache(cleanPlaylistId)
        added
    }

    /**
     * Batch-adds Spotify track URIs using the web player's `addToPlaylist` Pathfinder mutation
     * first (it keeps working while api.spotify.com is 429-limited for the account), with the
     * REST endpoint as a fallback. Returns the number of URIs added.
     */
    suspend fun addTrackUrisViaPathfinder(playlistId: String, trackUris: List<String>): Int = withContext(Dispatchers.IO) {
        val cleanPlaylistId = cleanSpotifyPlaylistId(playlistId) ?: return@withContext 0
        val normalized = trackUris.mapNotNull { SpotifyTrackNormalizer.extractSpotifyUri(it) }.distinct()
        if (normalized.isEmpty()) return@withContext 0
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext 0
        val clientToken = spotifyAuthRepository.getClientToken()
        val playlistUri = "spotify:playlist:$cleanPlaylistId"
        var added = 0
        for (chunk in normalized.chunked(ADD_TO_PLAYLIST_BATCH)) {
            if (executeAddToPlaylistPathfinder(playlistUri, chunk, token, clientToken)) {
                added += chunk.size
            } else {
                // A multi-item payload can be rejected as a whole: fall back to one by one.
                for (uri in chunk) {
                    val ok = executeAddToPlaylistPathfinder(playlistUri, listOf(uri), token, clientToken) ||
                        executeAddToPlaylistRest(cleanPlaylistId, uri, token)
                    if (ok) added++
                    delay(350L)
                }
            }
            if (added > 0 && added < normalized.size) delay(300L)
        }
        if (added > 0) spotifyPlaylistImporter.invalidateCache(cleanPlaylistId)
        added
    }

    /**
     * Removes Spotify tracks (by URI) from [playlistId] with the web player's
     * `removeFromPlaylist` mutation. The official REST endpoint is 429-limited for many
     * accounts, so this is what makes unticking a Spotify playlist in "Add to playlist"
     * actually remove the song. Needs the playlist item `uid`s, read via Pathfinder.
     */
    suspend fun removeTrackUrisViaPathfinder(playlistId: String, trackUris: List<String>): Boolean = withContext(Dispatchers.IO) {
        val cleanPlaylistId = cleanSpotifyPlaylistId(playlistId) ?: return@withContext false
        val wantedIds = trackUris.mapNotNull {
            SpotifyTrackNormalizer.extractSpotifyUri(it)?.removePrefix("spotify:track:")
        }.toSet()
        if (wantedIds.isEmpty()) return@withContext true
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext false
        val clientToken = spotifyAuthRepository.getClientToken()
        val playlist = runCatching {
            spotifyPlaylistImporter.fetchPlaylist("https://open.spotify.com/playlist/$cleanPlaylistId", forceRefresh = true)
        }.getOrNull() ?: return@withContext false
        val uids = playlist.rows
            .filter { it.spotifyId != null && it.spotifyId in wantedIds }
            .mapNotNull { it.playlistItemUid }
            .distinct()
        if (uids.isEmpty()) return@withContext true
        var allOk = true
        for (chunk in uids.chunked(100)) {
            val ok = executeRemoveFromPlaylistPathfinder("spotify:playlist:$cleanPlaylistId", chunk, token, clientToken)
            if (!ok) allOk = false
            delay(250L)
        }
        if (allOk) spotifyPlaylistImporter.invalidateCache(cleanPlaylistId)
        allOk
    }

    /**
     * Removes specific Spotify track URIs from [playlistId] (used by Quick Fix Undo & Backup Restore).
     */
    suspend fun removeTrackUrisFromPlaylist(
        playlistId: String,
        trackUris: List<String>,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanPlaylistId = cleanSpotifyPlaylistId(playlistId) ?: return@withContext false
        val normalized = trackUris.mapNotNull { SpotifyTrackNormalizer.extractSpotifyUri(it) }.distinct()
        if (normalized.isEmpty()) return@withContext true
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext false
        var allOk = true
        for (chunk in normalized.chunked(100)) {
            val payload = buildJsonObject {
                put(
                    "tracks",
                    buildJsonArray {
                        chunk.forEach { uri ->
                            add(buildJsonObject { put("uri", uri) })
                        }
                    },
                )
            }.toString()
            val req = Request.Builder()
                .url("https://api.spotify.com/v1/playlists/${Uri.encode(cleanPlaylistId)}/tracks")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .delete(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val ok = runCatching { client.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
            if (!ok) allOk = false
        }
        spotifyPlaylistImporter.invalidateCache(cleanPlaylistId)
        allOk
    }

    /**
     * Deterministically replaces a Spotify playlist's full ordered track list with [orderedTrackUris]
     * (used exclusively by Full Backup Restore / Undo so Spotify returns to the exact snapshot state).
     */
    suspend fun replacePlaylistTracks(
        playlistId: String,
        orderedTrackUris: List<String>,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanPlaylistId = cleanSpotifyPlaylistId(playlistId) ?: return@withContext false
        val normalized = orderedTrackUris.mapNotNull { SpotifyTrackNormalizer.extractSpotifyUri(it) }
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext false
        val firstBatch = normalized.take(100)
        val putPayload = buildJsonObject {
            put("uris", buildJsonArray { firstBatch.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        }.toString()
        val putReq = Request.Builder()
            .url("https://api.spotify.com/v1/playlists/${Uri.encode(cleanPlaylistId)}/tracks")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .put(putPayload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val putOk = runCatching { client.newCall(putReq).execute().use { it.isSuccessful } }.getOrDefault(false)
        if (!putOk) return@withContext false
        val remainder = normalized.drop(100)
        for (chunk in remainder.chunked(100)) {
            val postPayload = buildJsonObject {
                put("uris", buildJsonArray { chunk.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            }.toString()
            val postReq = Request.Builder()
                .url("https://api.spotify.com/v1/playlists/${Uri.encode(cleanPlaylistId)}/tracks")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .post(postPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val ok = runCatching { client.newCall(postReq).execute().use { it.isSuccessful } }.getOrDefault(false)
            if (!ok) return@withContext false
        }
        spotifyPlaylistImporter.invalidateCache(cleanPlaylistId)
        true
    }

    /** Updates a Spotify playlist's name and optional description (used by Backup Restore / Undo). */
    suspend fun updatePlaylistDetails(
        playlistId: String,
        name: String,
        description: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanPlaylistId = cleanSpotifyPlaylistId(playlistId) ?: return@withContext false
        val cleanName = name.trim().takeIf { it.isNotBlank() } ?: return@withContext false
        val token = spotifyAuthRepository.getPersonalToken() ?: return@withContext false
        val payload = buildJsonObject {
            put("name", cleanName)
            if (description != null) put("description", description)
        }.toString()
        val req = Request.Builder()
            .url("https://api.spotify.com/v1/playlists/${Uri.encode(cleanPlaylistId)}")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .put(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val ok = runCatching { client.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
        if (ok) spotifyPlaylistImporter.invalidateCache(cleanPlaylistId)
        ok
    }

    private fun cleanSpotifyPlaylistId(raw: String): String? = raw
        .removePrefix("sp_")
        .removePrefix("sp:")
        .removePrefix("spotify:playlist:")
        .trim()
        .takeIf { it.isNotBlank() }

    private suspend fun executeAddToPlaylistPathfinder(
        playlistUri: String,
        trackUris: List<String>,
        token: String,
        clientToken: String?,
    ): Boolean {
        if (trackUris.isEmpty()) return true
        val hash = resolveOperationHash(
            SpotifyWebPlayer.ADD_TO_PLAYLIST_OPERATION,
            SpotifyWebPlayer.ADD_TO_PLAYLIST_FALLBACK_HASH,
        )
        val payload = buildJsonObject {
            put("operationName", SpotifyWebPlayer.ADD_TO_PLAYLIST_OPERATION)
            putJsonObject("variables") {
                put("playlistUri", playlistUri)
                put(
                    "playlistItemUris",
                    buildJsonArray { trackUris.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } },
                )
                putJsonObject("newPosition") {
                    put("moveType", "BOTTOM_OF_PLAYLIST")
                    put("fromUid", kotlinx.serialization.json.JsonNull)
                }
                put("interactionId", kotlinx.serialization.json.JsonNull)
            }
            putJsonObject("extensions") {
                putJsonObject("persistedQuery") {
                    put("version", 1)
                    put("sha256Hash", hash)
                }
            }
        }.toString()

        if (postPathfinder(payload, token, clientToken)) return true

        // If the cached hash rotated, force-refresh Spotify's web-player bundle once and retry.
        val refreshedScript = runCatching { SpotifyWebPlayer.script(client, forceRefresh = true) }.getOrNull()
        val refreshedHash = refreshedScript?.let {
            SpotifyWebPlayer.queryHash(it, SpotifyWebPlayer.ADD_TO_PLAYLIST_OPERATION)
        }
        if (!refreshedHash.isNullOrBlank() && refreshedHash != hash) {
            val retryPayload = payload.replace(hash, refreshedHash)
            return postPathfinder(retryPayload, token, clientToken)
        }
        return false
    }

    /** Web player `removeFromPlaylist` mutation: `{ playlistUri, uids: [...] }`. */
    private suspend fun executeRemoveFromPlaylistPathfinder(
        playlistUri: String,
        uids: List<String>,
        token: String,
        clientToken: String?,
    ): Boolean {
        if (uids.isEmpty()) return true
        val hash = resolveOperationHash(
            SpotifyWebPlayer.REMOVE_FROM_PLAYLIST_OPERATION,
            SpotifyWebPlayer.ADD_TO_PLAYLIST_FALLBACK_HASH,
        )
        val payload = buildJsonObject {
            put("operationName", SpotifyWebPlayer.REMOVE_FROM_PLAYLIST_OPERATION)
            putJsonObject("variables") {
                put("playlistUri", playlistUri)
                put("uids", buildJsonArray { uids.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            }
            putJsonObject("extensions") {
                putJsonObject("persistedQuery") {
                    put("version", 1)
                    put("sha256Hash", hash)
                }
            }
        }.toString()
        if (postPathfinder(payload, token, clientToken)) return true
        val refreshedScript = runCatching { SpotifyWebPlayer.script(client, forceRefresh = true) }.getOrNull()
        val refreshedHash = refreshedScript?.let {
            SpotifyWebPlayer.queryHash(it, SpotifyWebPlayer.REMOVE_FROM_PLAYLIST_OPERATION)
        }
        if (!refreshedHash.isNullOrBlank() && refreshedHash != hash) {
            return postPathfinder(payload.replace(hash, refreshedHash), token, clientToken)
        }
        return false
    }

    private suspend fun executeAddToPlaylistRest(
        playlistId: String,
        trackUri: String,
        token: String,
    ): Boolean {
        val payload = buildJsonObject {
            put(
                "uris",
                buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(trackUri)) },
            )
        }.toString()
        repeat(2) { attempt ->
            var retryAfterMs = 0L
            val ok = runCatching {
                val request = Request.Builder()
                    .url("https://api.spotify.com/v1/playlists/${Uri.encode(playlistId)}/tracks")
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                client.newCall(request).execute().use { resp ->
                    if (resp.code == 429 && attempt == 0) {
                        retryAfterMs = resp.header("Retry-After")
                            ?.toLongOrNull()
                            ?.times(1_000L)
                            ?.coerceIn(600L, 4_000L)
                            ?: 1_000L
                    }
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "REST addToPlaylist failed HTTP ${resp.code}")
                    }
                    resp.isSuccessful
                }
            }.getOrDefault(false)
            if (ok) return true
            if (retryAfterMs <= 0L) return false
            Log.i(TAG, "Spotify rate limited playlist add; retrying in ${retryAfterMs}ms")
            delay(retryAfterMs)
        }
        return false
    }

    private suspend fun postPathfinder(
        payload: String,
        token: String,
        clientToken: String?,
    ): Boolean {
        repeat(2) { attempt ->
            var retryAfterMs = 0L
            val builder = Request.Builder()
                .url(PATHFINDER_ENDPOINT)
                .header("Authorization", "Bearer $token")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("Origin", "https://open.spotify.com")
                .header("Referer", "https://open.spotify.com/")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            if (!clientToken.isNullOrBlank()) {
                builder.header("Client-Token", clientToken)
            }
            val ok = runCatching {
                client.newCall(builder.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code == 429 && attempt == 0) {
                        retryAfterMs = resp.header("Retry-After")
                            ?.toLongOrNull()
                            ?.times(1_000L)
                            ?.coerceIn(600L, 4_000L)
                            ?: 1_000L
                    }
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Pathfinder mutation HTTP ${resp.code}: ${body.take(180)}")
                        return@use false
                    }
                    if (body.contains("PersistedQueryNotFound") || body.contains("\"errors\"")) {
                        Log.w(TAG, "Pathfinder mutation GraphQL error: ${body.take(200)}")
                        return@use false
                    }
                    true
                }
            }.getOrDefault(false)
            if (ok) return true
            if (retryAfterMs <= 0L) return false
            Log.i(TAG, "Spotify rate limited Pathfinder add; retrying in ${retryAfterMs}ms")
            delay(retryAfterMs)
        }
        return false
    }

    private suspend fun resolveOperationHash(operation: String, fallback: String): String {
        val script = runCatching { SpotifyWebPlayer.script(client) }.getOrNull()
        return script?.let { SpotifyWebPlayer.queryHash(it, operation) } ?: fallback
    }

    private companion object {
        const val ADD_TO_PLAYLIST_BATCH = 20
    }
}
