package com.lastwave.app.data.download

import com.lastwave.app.data.music.TextMatch
import java.io.IOException
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** Small shared helpers for the open-catalog download sources. */
private fun urlEnc(value: String): String = URLEncoder.encode(value, "UTF-8")

private fun OkHttpClient.getText(url: String, range: String? = null): Pair<Int, String> {
    val builder = Request.Builder()
        .url(url)
        .header("User-Agent", BROWSER_UA)
        .header("Accept", "application/json, text/plain;q=0.9, */*;q=0.8")
    if (range != null) builder.header("Range", range)
    newCall(builder.build()).execute().use { response ->
        return response.code to (response.body?.string().orEmpty())
    }
}

private fun OkHttpClient.probeAudioContent(url: String): Pair<Int, String> {
    val request = Request.Builder()
        .url(url)
        .header("User-Agent", BROWSER_UA)
        .header("Range", "bytes=0-1023")
        .get()
        .build()
    newCall(request).execute().use { response ->
        return response.code to (response.header("Content-Type").orEmpty().lowercase())
    }
}

private const val BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

/**
 * Jamendo public catalog (Creative Commons music).
 *
 * Every track exposes a full-length stream in MP3/OGG and — when the artist
 * allows downloads — a real **FLAC** rendition (`format=flac`), giving Onyx a
 * free lossless source that does not depend on any add-on credentials.
 */
@Singleton
class JamendoApi @Inject constructor(
    private val okHttpClient: OkHttpClient,
) {
    data class Track(
        val id: String,
        val title: String,
        val artist: String,
        val album: String?,
        val durationMs: Long,
        val url: String,
        val mimeType: String,
        val codec: String,
        val bitrateKbps: Int?,
        val isLossless: Boolean,
        val artworkUrl: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun findBest(
        title: String,
        artist: String,
        expectedDurationMs: Long?,
        preferLossless: Boolean = true,
    ): Track? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return@withContext null
        val cleanArtist = artist.trim().takeUnless { it.isBlank() || it.equals("Unknown artist", ignoreCase = true) }.orEmpty()
        val primary = downloadPrimaryArtist(cleanArtist)
        val queries = linkedSetOf(
            listOf(TextMatch.baseTitle(cleanTitle).trim().ifBlank { cleanTitle }, primary)
                .filter { it.isNotBlank() }.joinToString(" "),
            cleanTitle,
        )
        for (query in queries) {
            val url = "https://api.jamendo.com/v3.0/tracks/?client_id=$JAMENDO_CLIENT_ID&format=json&limit=12&namesearch=${urlEnc(query)}"
            val body = runCatching { okHttpClient.getText(url).second }.getOrNull() ?: continue
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: continue
            val results = root["results"] as? JsonArray ?: continue
            val ranked = results.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val trackArtist = obj["artist_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val durationSec = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L
                if (name.isBlank() || id.isBlank()) return@mapNotNull null
                isPlausibleJamendoTrack(
                    candidateTitle = name,
                    candidateArtist = trackArtist,
                    wantedTitle = cleanTitle,
                    wantedArtist = cleanArtist,
                    candidateDurationMs = durationSec.takeIf { it > 0L }?.times(1_000L),
                    expectedDurationMs = expectedDurationMs,
                ) to obj
            }.sortedByDescending { it.first }
            for ((score, obj) in ranked.take(3)) {
                val id = obj["id"]!!.jsonPrimitive.contentOrNull!!.trim()
                val name = obj["name"]!!.jsonPrimitive.contentOrNull!!.trim()
                val trackArtist = obj["artist_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val album = obj["album_name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                val durationMs = (obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L).takeIf { it > 0L }?.times(1_000L) ?: 0L
                val mp3Url = obj["audio"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") }
                val artwork = obj["image"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") }
                val downloadAllowed = (obj["audiodownload_allowed"] as? JsonPrimitive)?.contentOrNull
                    ?.equals("true", ignoreCase = true) != false
                val flacUrl = "https://prod-1.storage.jamendo.com/?trackid=$id&format=flac"
                if (preferLossless && downloadAllowed) {
                    val (code, contentType) = runCatching { okHttpClient.probeAudioContent(flacUrl) }
                        .getOrDefault(0 to "")
                    if (code in 200..299 && (contentType.contains("flac") || contentType.contains("octet-stream"))) {
                        return@withContext Track(
                            id = id, title = name, artist = trackArtist, album = album, durationMs = durationMs,
                            url = flacUrl, mimeType = "audio/flac", codec = "FLAC", bitrateKbps = null,
                            isLossless = true, artworkUrl = artwork,
                        )
                    }
                }
                val streamUrl = mp3Url ?: "https://prod-1.storage.jamendo.com/?trackid=$id&format=mp32"
                return@withContext Track(
                    id = id, title = name, artist = trackArtist, album = album, durationMs = durationMs,
                    url = streamUrl, mimeType = "audio/mpeg", codec = "MP3", bitrateKbps = 192,
                    isLossless = false, artworkUrl = artwork,
                )
            }
        }
        null
    }

    private companion object {
        /** Jamendo's public API demo client id (documented for API exploration). */
        const val JAMENDO_CLIENT_ID = "2c9a11b9"
    }
}

/** Pure acceptance score for a Jamendo result; null when it is a different recording. */
internal fun isPlausibleJamendoTrack(
    candidateTitle: String,
    candidateArtist: String,
    wantedTitle: String,
    wantedArtist: String,
    candidateDurationMs: Long?,
    expectedDurationMs: Long?,
): Int? {
    if (candidateTitle.isBlank() || wantedTitle.isBlank()) return null
    if (!TextMatch.isSameTake(candidateTitle, wantedTitle, wantedArtist)) return null
    if (!TextMatch.isSafeTitleMatch(candidateTitle, wantedTitle, wantedArtist)) return null
    if (wantedArtist.isNotBlank()) {
        if (TextMatch.isCoverOrDerivativeArtist(candidateArtist, wantedArtist)) return null
        val artistOk = TextMatch.isVerifiedArtistMatch(candidateArtist, wantedArtist, candidateTitle) ||
            TextMatch.normalize(candidateArtist).let { norm ->
                norm.isNotBlank() && TextMatch.normalize(wantedArtist).let { want ->
                    want.isNotBlank() && (want.contains(norm) || norm.contains(want))
                }
            }
        if (!artistOk) return null
    }
    val expected = expectedDurationMs?.takeIf { it > 0L }
    val got = candidateDurationMs?.takeIf { it > 0L }
    if (expected != null && got != null) {
        val tolerance = if (got > expected) 8_000L else 6_000L
        if (kotlin.math.abs(got - expected) > tolerance) return null
    }
    val expectedSec = expected?.div(1000L) ?: 0L
    val gotSec = got?.div(1000L) ?: 0L
    val drift = if (expectedSec > 0L && gotSec > 0L) kotlin.math.abs(expectedSec - gotSec) else 30L
    return 1000 - drift.toInt() * 5
}

/**
 * Internet Archive audio catalog: live recordings, classical and public-domain
 * releases, often in true FLAC. Search by title/creator, inspect candidate
 * items, then pick a file whose name/title matches the wanted recording.
 */
@Singleton
class InternetArchiveApi @Inject constructor(
    private val okHttpClient: OkHttpClient,
) {
    data class Track(
        val identifier: String,
        val fileName: String,
        val title: String,
        val artist: String,
        val url: String,
        val mimeType: String,
        val codec: String,
        val bitrateKbps: Int?,
        val isLossless: Boolean,
        val durationMs: Long?,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun findBest(
        title: String,
        artist: String,
        expectedDurationMs: Long?,
        preferLossless: Boolean = true,
    ): Track? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return@withContext null
        val cleanArtist = artist.trim().takeUnless { it.isBlank() || it.equals("Unknown artist", ignoreCase = true) }.orEmpty()
        val safeTitle = cleanTitle.replace("\"", " ").replace(":", " ").trim()
        val safeArtist = cleanArtist.replace("\"", " ").trim()
        val query = buildString {
            append("mediatype:(audio)")
            append(" AND (title:(\"").append(safeTitle).append("\")")
            if (safeArtist.isNotBlank()) append(" OR creator:(\"").append(safeArtist).append("\")")
            append(")")
        }
        val searchUrl = "https://archive.org/advancedsearch.php?q=${urlEnc(query)}" +
            "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator&rows=4&page=1&output=json"
        val searchBody = runCatching { okHttpClient.getText(searchUrl).second }.getOrNull() ?: return@withContext null
        val docs = runCatching {
            json.parseToJsonElement(searchBody).jsonObject["response"]?.jsonObject?.get("docs")?.jsonArray
        }.getOrNull() ?: return@withContext null
        val identifiers = docs.mapNotNull {
            (it as? JsonObject)?.get("identifier")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        }.distinct().take(3)
        for (identifier in identifiers) {
            val metadataBody = runCatching {
                okHttpClient.getText("https://archive.org/metadata/${urlEnc(identifier)}").second
            }.getOrNull() ?: continue
            val metadata = runCatching { json.parseToJsonElement(metadataBody).jsonObject }.getOrNull() ?: continue
            val itemTitle = metadata["metadata"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull.orEmpty()
            val itemCreator = metadata["metadata"]?.jsonObject?.get("creator")?.jsonPrimitive?.contentOrNull.orEmpty()
            val files = metadata["files"] as? JsonArray ?: continue
            val candidates = files.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val format = obj["format"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val kind = internetArchiveAudioKind(name, format) ?: return@mapNotNull null
                val size = obj["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                if (size > 0L && (size < 150_000L || size > MAX_ARCHIVE_FILE_BYTES)) return@mapNotNull null
                val fileTitle = internetArchiveCandidateTitle(name, obj["title"]?.jsonPrimitive?.contentOrNull)
                val fileArtist = obj["artist"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: obj["creator"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: itemCreator
                val durationMs = parseArchiveLengthMs(obj["length"]?.jsonPrimitive?.contentOrNull)
                val match = isPlausibleArchiveFile(
                    fileTitle = fileTitle,
                    fileArtist = fileArtist,
                    itemTitle = itemTitle,
                    wantedTitle = cleanTitle,
                    wantedArtist = cleanArtist,
                    candidateDurationMs = durationMs,
                    expectedDurationMs = expectedDurationMs,
                ) ?: return@mapNotNull null
                ArchiveCandidate(obj, identifier, name, fileTitle, fileArtist, kind, size, durationMs, match)
            }
            val chosen = candidates.sortedWith(
                compareByDescending<ArchiveCandidate> { preferLossless && it.kind.isLossless }
                    .thenByDescending { it.kind.qualityRank }
                    .thenByDescending { it.score },
            ).firstOrNull() ?: continue
            val url = "https://archive.org/download/${urlEnc(chosen.identifier)}/" +
                chosen.fileName.split('/').joinToString("/") { urlEnc(it) }
            val kind = chosen.kind
            return@withContext Track(
                identifier = chosen.identifier,
                fileName = chosen.fileName,
                title = chosen.fileTitle,
                artist = chosen.fileArtist,
                url = url,
                mimeType = kind.mimeType,
                codec = kind.codec,
                bitrateKbps = kind.bitrateKbps,
                isLossless = kind.isLossless,
                durationMs = chosen.durationMs,
            )
        }
        null
    }

    private data class ArchiveCandidate(
        val obj: JsonObject,
        val identifier: String,
        val fileName: String,
        val fileTitle: String,
        val fileArtist: String,
        val kind: ArchiveAudioKind,
        val size: Long,
        val durationMs: Long?,
        val score: Int,
    )

    private companion object {
        const val MAX_ARCHIVE_FILE_BYTES = 180L * 1024L * 1024L
    }
}

internal data class ArchiveAudioKind(
    val mimeType: String,
    val codec: String,
    val bitrateKbps: Int?,
    val isLossless: Boolean,
    val qualityRank: Int,
)

/** Classifies an Internet Archive file by format tag / extension; null = not audio. */
internal fun internetArchiveAudioKind(fileName: String, format: String): ArchiveAudioKind? {
    val lowerName = fileName.lowercase()
    val lowerFormat = format.lowercase()
    val isFlac = lowerFormat.contains("flac") || lowerName.endsWith(".flac")
    val isMp3 = lowerFormat.contains("mp3") || lowerName.endsWith(".mp3")
    val isOgg = lowerFormat.contains("ogg") || lowerFormat.contains("vorbis") || lowerName.endsWith(".ogg") || lowerName.endsWith(".oga")
    val isM4a = lowerFormat.contains("aac") || lowerFormat.contains("m4a") || lowerName.endsWith(".m4a")
    return when {
        isFlac -> ArchiveAudioKind("audio/flac", "FLAC", null, true, 1000)
        isMp3 && (lowerFormat.contains("vbr") || lowerFormat.contains("320")) ->
            ArchiveAudioKind("audio/mpeg", "MP3", 256, false, 700)
        isMp3 -> ArchiveAudioKind("audio/mpeg", "MP3", 128, false, 500)
        isM4a -> ArchiveAudioKind("audio/mp4", "AAC", 128, false, 450)
        isOgg -> ArchiveAudioKind("audio/ogg", "VORBIS", 160, false, 400)
        else -> null
    }
}

internal fun internetArchiveCandidateTitle(fileName: String, fileTitle: String?): String {
    val fromMeta = fileTitle?.trim()?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
    if (fromMeta != null) return fromMeta
    val base = fileName.substringAfterLast('/').substringBeforeLast('.')
    return base.replace(Regex("""^[\s_\-.0-9]+"""), "").replace('_', ' ').trim().ifBlank { base }
}

internal fun parseArchiveLengthMs(raw: String?): Long? {
    val value = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    value.toDoubleOrNull()?.let { seconds -> if (seconds > 0) return (seconds * 1000.0).toLong() }
    val parts = value.split(':').mapNotNull { it.toDoubleOrNull() }
    if (parts.size in 2..3) {
        var total = 0.0
        for (part in parts) total = total * 60.0 + part
        if (total > 0.0) return (total * 1000.0).toLong()
    }
    return null
}

/** Pure gate for archive files: same take/title, artist or item context, close runtime. */
internal fun isPlausibleArchiveFile(
    fileTitle: String,
    fileArtist: String,
    itemTitle: String,
    wantedTitle: String,
    wantedArtist: String,
    candidateDurationMs: Long?,
    expectedDurationMs: Long?,
): Int? {
    if (fileTitle.isBlank() || wantedTitle.isBlank()) return null
    val titleMatch = TextMatch.isSameTake(fileTitle, wantedTitle, wantedArtist) &&
        TextMatch.isSafeTitleMatch(fileTitle, wantedTitle, wantedArtist)
    val itemMatch = itemTitle.isNotBlank() && itemTitle.length >= 3 &&
        TextMatch.isSameTake(itemTitle, wantedTitle, wantedArtist) &&
        (TextMatch.isSafeTitleMatch(itemTitle, wantedTitle, wantedArtist) ||
            TextMatch.normalize(itemTitle).contains(TextMatch.normalize(wantedTitle)))
    if (!titleMatch && !itemMatch) return null
    if (wantedArtist.isNotBlank()) {
        val artistOk = TextMatch.isVerifiedArtistMatch(fileArtist, wantedArtist, fileTitle) ||
            TextMatch.isVerifiedArtistMatch(itemTitle, wantedArtist, fileTitle) ||
            TextMatch.normalize(itemTitle).let { norm ->
                val want = TextMatch.normalize(wantedArtist)
                want.isNotBlank() && norm.contains(want)
            }
        if (!artistOk) return null
    }
    val expected = expectedDurationMs?.takeIf { it > 0L }
    val got = candidateDurationMs?.takeIf { it > 0L }
    if (expected != null && got != null) {
        val tolerance = maxOf(7_000L, (expected * 0.04).toLong())
        if (kotlin.math.abs(got - expected) > tolerance) return null
    }
    val drift = if (expected != null && got != null) kotlin.math.abs(expected - got) / 1000L else 30L
    return (if (titleMatch) 1000 else 700) - drift.toInt() * 3
}
