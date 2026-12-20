package com.lastwave.app.data.download

import com.lastwave.app.data.music.TextMatch
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Last-resort full-track download source for underground tracks (Brazilian
 * funk / phonk edits) that are missing from the lossless add-ons, Audius and
 * YouTube's catalog search. SoundCloud's public API is queried strictly by
 * title/take/runtime so slowed or unrelated re-uploads are never downloaded.
 * Tracks are fetched as 160 kbps fMP4 HLS segments and joined into a normal
 * seekable .m4a file, ready for the existing tagger and indexer.
 */
@Singleton
class SoundCloudApi @Inject constructor(
    private val okHttpClient: OkHttpClient,
) {
    data class Track(
        val id: Long,
        val title: String,
        val uploader: String,
        val durationMs: Long,
        val artworkUrl: String?,
        val streamUrl: String,
        val isHls: Boolean,
        val mimeType: String,
        val bitrateKbps: Int,
    )

    private data class Candidate(
        val id: Long,
        val title: String,
        val uploader: String,
        val durationMs: Long,
        val artworkUrl: String?,
        val artistVerified: Boolean,
        val qualityRank: Int,
        val transcodingUrl: String,
        val transcodingProtocol: String,
        val transcodingMime: String,
        val transcodingPreset: String,
        val bitrateKbps: Int,
        val trackAuthorization: String?,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    @Volatile private var cachedClientId: String? = null
    private val clientIdMutex = Mutex()

    suspend fun findBest(
        title: String,
        artist: String,
        expectedDurationMs: Long?,
    ): Track? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return@withContext null
        val cleanArtist = artist.trim()
            .takeUnless { it.isBlank() || it.equals("Unknown artist", ignoreCase = true) }
            .orEmpty()
        val queries = linkedSetOf(
            listOf(cleanTitle, cleanArtist).filter { it.isNotBlank() }.joinToString(" "),
            cleanTitle,
        ).filter { it.isNotBlank() }.take(2)

        var clientId = ensureClientId() ?: return@withContext null
        for (attempt in 0..1) {
            val found = runCatching {
                findBestWithClient(clientId, queries, cleanTitle, cleanArtist, expectedDurationMs)
            }.getOrNull()
            if (found != null) return@withContext found
            if (attempt == 0) {
                clientId = ensureClientId(forceRefresh = true) ?: return@withContext null
            }
        }
        null
    }

    private fun findBestWithClient(
        clientId: String,
        queries: List<String>,
        wantedTitle: String,
        wantedArtist: String,
        expectedDurationMs: Long?,
    ): Track? {
        val candidates = LinkedHashMap<Long, Candidate>()
        for (query in queries) {
            val collection = searchTracks(clientId, query) ?: continue
            for (element in collection) {
                val item = element as? JsonObject ?: continue
                val candidate = parseCandidate(item, wantedTitle, wantedArtist, expectedDurationMs) ?: continue
                candidates.putIfAbsent(candidate.id, candidate)
            }
            if (candidates.isNotEmpty()) break
        }
        val ranked = candidates.values.sortedWith(
            compareByDescending<Candidate> { it.artistVerified }
                .thenBy { candidate ->
                    expectedDurationMs?.takeIf { it > 0L }?.let { kotlin.math.abs(candidate.durationMs - it) } ?: 0L
                }
                .thenByDescending { it.qualityRank },
        )
        // A single candidate's transcoding can be geo-blocked/removed (404 on
        // resolve) while another matching upload of the same recording still
        // streams. Try the top few before giving up on SoundCloud.
        for (best in ranked.take(3)) {
            val stream = resolveStreamUrl(clientId, best) ?: continue
            return Track(
                id = best.id,
                title = best.title,
                uploader = best.uploader,
                durationMs = best.durationMs,
                artworkUrl = best.artworkUrl,
                streamUrl = stream.first,
                isHls = best.transcodingProtocol == "hls",
                mimeType = best.transcodingMime,
                bitrateKbps = best.bitrateKbps,
            )
        }
        return null
    }

    private fun searchTracks(clientId: String, query: String): JsonArray? {
        val url = "https://api-v2.soundcloud.com/search/tracks".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("q", query)
            ?.addQueryParameter("client_id", clientId)
            ?.addQueryParameter("limit", "12")
            ?.addQueryParameter("offset", "0")
            ?.addQueryParameter("linked_partitioning", "false")
            ?.build()?.toString() ?: return null
        val body = httpGetText(url)
        return json.parseToJsonElement(body).jsonObject["collection"]?.jsonArray
    }

    private fun parseCandidate(
        item: JsonObject,
        wantedTitle: String,
        wantedArtist: String,
        expectedDurationMs: Long?,
    ): Candidate? {
        val id = item["id"]?.jsonPrimitive?.longOrNull ?: return null
        val title = item["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (title.isBlank()) return null
        if (item["streamable"]?.jsonPrimitive?.booleanOrNull == false) return null
        if (item["snipped"]?.jsonPrimitive?.booleanOrNull == true) return null
        val durationMs = item["duration"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L } ?: return null
        val uploader = item["user"]?.jsonObject?.get("username")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (!isPlausibleSoundCloudCandidate(title, uploader, wantedTitle, wantedArtist, expectedDurationMs, durationMs)) {
            return null
        }
        val transcodings = item["media"]?.jsonObject?.get("transcodings")?.jsonArray ?: return null
        val chosen = chooseTranscoding(transcodings) ?: return null
        val artwork = item["artwork_url"]?.jsonPrimitive?.contentOrNull
            ?.replace("-large.", "-t500x500.")
            ?.takeIf { it.startsWith("https://") }
        return Candidate(
            id = id,
            title = title,
            uploader = uploader,
            durationMs = durationMs,
            artworkUrl = artwork,
            artistVerified = soundCloudArtistVerified(title, uploader, wantedArtist),
            qualityRank = chosen.rank,
            transcodingUrl = chosen.url,
            transcodingProtocol = chosen.protocol,
            transcodingMime = chosen.mimeType,
            transcodingPreset = chosen.preset,
            bitrateKbps = chosen.bitrateKbps,
            trackAuthorization = item["track_authorization"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() },
        )
    }

    private data class ChosenTranscoding(
        val url: String,
        val protocol: String,
        val mimeType: String,
        val preset: String,
        val bitrateKbps: Int,
        val rank: Int,
    )

    private fun chooseTranscoding(transcodings: JsonArray): ChosenTranscoding? {
        var best: ChosenTranscoding? = null
        for (element in transcodings) {
            val obj = element as? JsonObject ?: continue
            if (obj["snipped"]?.jsonPrimitive?.booleanOrNull == true) continue
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") } ?: continue
            val format = obj["format"]?.jsonObject ?: continue
            val protocol = format["protocol"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val formatMime = format["mime_type"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val preset = obj["preset"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val quality = obj["quality"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val parsedBitrate = Regex("""(\d{2,3})\s*k""").find(preset)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val isProgressive = protocol == "progressive" || formatMime.contains("mpeg") && protocol != "hls"
            val isHlsMp4 = protocol == "hls" &&
                (formatMime.contains("mp4") || formatMime.contains("aac"))
            if (!isProgressive && !isHlsMp4) continue
            val mimeType = when {
                formatMime.contains("mp4") || formatMime.contains("aac") -> "audio/mp4"
                formatMime.contains("mpeg") || preset.contains("mp3", ignoreCase = true) -> "audio/mpeg"
                isProgressive -> "audio/mpeg"
                else -> continue
            }
            val bitrate = parsedBitrate ?: when {
                quality == "sq" && isHlsMp4 -> 160
                preset.contains("sq", ignoreCase = true) || preset.contains("160") -> 160
                quality == "lq" -> 96
                else -> 128
            }
            val rank = (if (isProgressive) 1000 else 500) + bitrate
            val candidate = ChosenTranscoding(
                url = url,
                protocol = if (protocol == "hls") "hls" else "progressive",
                mimeType = mimeType,
                preset = preset,
                bitrateKbps = bitrate,
                rank = rank,
            )
            if (best == null || candidate.rank > best!!.rank) best = candidate
        }
        return best
    }

    private fun resolveStreamUrl(clientId: String, candidate: Candidate): Pair<String, String>? {
        // SoundCloud rejects transcoding resolves without the per-track
        // authorization token for monetized uploads (HTTP 404).
        val url = candidate.transcodingUrl.toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("client_id", clientId)
            ?.apply {
                candidate.trackAuthorization?.let { addQueryParameter("track_authorization", it) }
            }
            ?.build()?.toString()
            ?: buildString {
                append(candidate.transcodingUrl)
                append(if (candidate.transcodingUrl.contains('?')) "&" else "?")
                append("client_id=").append(clientId)
                candidate.trackAuthorization?.let {
                    append("&track_authorization=").append(java.net.URLEncoder.encode(it, "UTF-8"))
                }
            }
        val body = httpGetText(url)
        val streamUrl = json.parseToJsonElement(body).jsonObject["url"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.startsWith("https://") } ?: return null
        return streamUrl to candidate.transcodingProtocol
    }

    /**
     * Downloads an fMP4 HLS playlist (init.mp4 + ordered media segments) into
     * one progressive fragmented MP4. The existing Fmp4IndexBuilder finalizes
     * its duration/seek index and AudioTagWriter embeds tags afterwards.
     */
    internal suspend fun downloadHls(
        m3u8Url: String,
        target: File,
        userAgent: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): DownloadTransfer = withContext(Dispatchers.IO) {
        val playlistUrl = m3u8Url.toHttpUrlOrNull() ?: throw IOException("Invalid SoundCloud HLS URL")
        val playlistText = httpGetText(m3u8Url, userAgent)
        var initUrl: String? = null
        val segmentUrls = ArrayList<String>()
        for (rawLine in playlistText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MAP:")) {
                val uri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.getOrNull(1)
                if (!uri.isNullOrBlank()) {
                    initUrl = playlistUrl.resolve(uri)?.toString() ?: uri
                }
            } else if (!line.startsWith("#")) {
                segmentUrls += playlistUrl.resolve(line)?.toString() ?: line
            }
        }
        if (segmentUrls.isEmpty()) throw IOException("SoundCloud HLS playlist had no segments")
        if (segmentUrls.size > HLS_MAX_SEGMENTS) throw IOException("SoundCloud HLS playlist was unexpectedly long")
        var downloaded = 0L
        FileOutputStream(target).use { output ->
            if (initUrl != null) {
                downloaded += fetchInto(initUrl, output, userAgent)
            }
            for ((index, segmentUrl) in segmentUrls.withIndex()) {
                currentCoroutineContext().ensureActive()
                var lastError: Exception? = null
                var succeeded = false
                for (attempt in 0..1) {
                    try {
                        downloaded += fetchInto(segmentUrl, output, userAgent)
                        succeeded = true
                        break
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: Exception) {
                        lastError = error
                        if (attempt == 0) delay(250L)
                    }
                }
                if (!succeeded) {
                    throw IOException("SoundCloud segment ${index + 1} failed", lastError)
                }
                onProgress(downloaded, -1L)
            }
            output.flush()
        }
        if (downloaded < 1_024L) throw IOException("SoundCloud HLS download was empty")
        DownloadTransfer(bytesDownloaded = downloaded, totalBytes = downloaded, contentType = "audio/mp4")
    }

    private fun fetchInto(url: String, output: FileOutputStream, userAgent: String): Long {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
            .header("Referer", "https://soundcloud.com/")
            .get()
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("SoundCloud stream HTTP ${response.code}")
            val body = response.body ?: throw IOException("SoundCloud stream had no body")
            var copied = 0L
            val buffer = ByteArray(128 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    output.write(buffer, 0, read)
                    copied += read
                }
            }
            return copied
        }
    }

    private suspend fun ensureClientId(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) cachedClientId?.let { return it }
        return clientIdMutex.withLock {
            if (!forceRefresh) cachedClientId?.let { return@withLock it }
            val fetched = runCatching { scrapeClientId() }.getOrNull()
            if (!fetched.isNullOrBlank()) cachedClientId = fetched
            fetched
        }
    }

    private fun scrapeClientId(): String? {
        val html = httpGetText("https://soundcloud.com/")
        val scripts = Regex("""<script[^>]+src="(https://a-v2\.sndcdn\.com/assets/[^"]+\.js)"""").findAll(html)
            .map { it.groupValues[1] }
            .toList()
        for (scriptUrl in scripts.asReversed()) {
            val js = runCatching { httpGetText(scriptUrl) }.getOrNull() ?: continue
            val match = Regex("""client_id["']?\s*[:=]\s*["']?([a-zA-Z0-9]{32})""").find(js)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    private fun httpGetText(url: String, userAgent: String = DEFAULT_USER_AGENT): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "application/json, text/html;q=0.9, */*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .get()
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("SoundCloud HTTP ${response.code}")
            return response.body?.string() ?: throw IOException("SoundCloud returned an empty response")
        }
    }

    companion object {
        private const val HLS_MAX_SEGMENTS = 600
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    }
}

private fun soundCloudArtistVerified(candidateTitle: String, uploader: String, wantedArtist: String): Boolean {
    if (wantedArtist.isBlank()) return false
    val wantedTokens = TextMatch.tokens(wantedArtist)
    if (wantedTokens.isEmpty()) return false
    val uploaderTokens = TextMatch.tokens(uploader)
    if (uploaderTokens.isNotEmpty() && uploaderTokens.all { it in wantedTokens }) return true
    if (uploader.isNotBlank() && TextMatch.isVerifiedArtistMatch(uploader, wantedArtist, candidateTitle)) return true
    val titleTokens = TextMatch.tokens(candidateTitle)
    val overlap = wantedTokens.count { it in titleTokens }
    return overlap >= minOf(2, wantedTokens.size) && overlap > 0
}

/**
 * Pure matcher for SoundCloud search results. Keeps exact-title, same-take,
 * runtime-close uploads and rejects slowed/sped/remix/cover derivatives.
 */
internal fun isPlausibleSoundCloudCandidate(
    candidateTitle: String,
    uploader: String,
    wantedTitle: String,
    wantedArtist: String,
    expectedDurationMs: Long?,
    candidateDurationMs: Long?,
): Boolean {
    if (candidateTitle.isBlank() || wantedTitle.isBlank()) return false
    if (uploader.isNotBlank() && TextMatch.isCoverOrDerivativeArtist(uploader, wantedArtist)) return false
    val ignoreTokens = TextMatch.tokens(wantedArtist) + TextMatch.tokens(wantedTitle)
    val wantedTakes = TextMatch.takes(wantedTitle, ignoreTokens)
    val candidateTakes = TextMatch.takes(candidateTitle, ignoreTokens)
    if ((candidateTakes - wantedTakes).isNotEmpty()) return false
    if (TextMatch.isCoverOrDerivativeArtist(candidateTitle, wantedArtist)) return false

    val normWanted = TextMatch.normalize(wantedTitle)
    val normCandidate = TextMatch.normalize(candidateTitle)
    val suffix = candidateTitle.split(" - ", " ? ", " ? ", " | ").lastOrNull()?.trim().orEmpty()
    val normSuffix = TextMatch.normalize(TextMatch.baseTitle(suffix.ifBlank { candidateTitle }))
    val titleMatches = normCandidate == normWanted ||
        normSuffix == normWanted ||
        TextMatch.isSafeTitleMatch(candidateTitle, wantedTitle, wantedArtist) ||
        (suffix.isNotBlank() && TextMatch.isSafeTitleMatch(suffix, wantedTitle, wantedArtist))
    if (!titleMatches) return false

    val artistVerified = soundCloudArtistVerified(candidateTitle, uploader, wantedArtist)
    val expectedMs = expectedDurationMs?.takeIf { it > 0L }
    val gotMs = candidateDurationMs?.takeIf { it > 0L }
    if (expectedMs != null && gotMs != null) {
        val toleranceMs = if (artistVerified) 3_500L else 2_500L
        return kotlin.math.abs(gotMs - expectedMs) <= toleranceMs
    }
    return artistVerified
}
