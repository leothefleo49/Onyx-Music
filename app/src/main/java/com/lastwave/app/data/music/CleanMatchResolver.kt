package com.lastwave.app.data.music

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Finds the official clean version of an explicit song.
 *
 * YouTube Music publishes clean edits as separate catalog entries that keep the
 * original title, artist and runtime, but carry no explicit badge (the explicit
 * twin carries `MUSIC_EXPLICIT_BADGE`). Searching `"<title> clean"` used to
 * require the literal take word "clean" in the candidate title, so those
 * catalog twins never matched and playback could fall through to arbitrary
 * user uploads whose titles merely said "(clean)" (often badly synced covers or
 * sped-up edits). This resolver instead:
 *
 * 1. searches the normal title + artist catalog query and accepts a non-explicit
 *    catalog twin with the same take, verified artist and matching runtime;
 * 2. accepts explicit "clean"-marked catalog rows only when the marker is the
 *    only extra take word;
 * 3. as a last resort looks at YouTube videos that both carry a clean marker and
 *    come from a channel verified as the artist (Topic/VEVO/official channel),
 *    with a tight runtime check. User "lyrics"/"slowed"/cover channels never pass.
 */
internal suspend fun InnerTubeMusicApi.findCleanMatchImpl(
    title: String,
    artist: String,
    expectedDurationMs: Long?,
    excludedVideoId: String?,
): YouTubeMusicTrack? = withContext(Dispatchers.IO) {
    val wantedTitle = title.trim()
    if (wantedTitle.isBlank()) return@withContext null
    val cleanArtist = artist.trim().takeUnless {
        it.isBlank() || it.equals("Unknown artist", ignoreCase = true)
    }.orEmpty()
    val artistTokens = TextMatch.normalize(cleanArtist).split(' ')
        .filter { it.isNotBlank() }
        .toSet()
    val wantedTakes = TextMatch.takes(wantedTitle, artistTokens)
    val expectedSec = expectedDurationMs?.takeIf { it > 0L }?.let { ((it + 500L) / 1_000L).toInt() }
    val searchTitle = TextMatch.baseTitle(wantedTitle).trim().ifBlank { wantedTitle }
    val queries = linkedSetOf(
        listOf(searchTitle, cleanArtist).filter { it.isNotBlank() }.joinToString(" "),
        searchTitle,
    )
    val seen = HashSet<String>()

    fun cleanMarkerText(raw: String?): Boolean =
        raw != null && CLEAN_MARKER_REGEX.containsMatchIn(raw)

    fun evaluate(
        candidate: YouTubeMusicTrack,
        allowCatalogTwin: Boolean,
        allowSameVideoAsCurrent: Boolean,
    ): Int? {
        if (candidate.videoId.isBlank()) return null
        if (candidate.videoId == excludedVideoId && !allowSameVideoAsCurrent) return null
        if (!seen.add(candidate.videoId)) return null
        if (candidate.videoId == excludedVideoId && candidate.isExplicit) return null

        val candTakes = TextMatch.takes(candidate.title, artistTokens)
        val albumTakes = candidate.album?.let { TextMatch.takes(it, artistTokens) }.orEmpty()
        // Only "clean" may be added to the wanted take set. Remix/live/sped-up/
        // karaoke/cover/instrumental uploads are never a clean substitute.
        if ((candTakes - wantedTakes - "clean").isNotEmpty()) return null
        if ((albumTakes - wantedTakes - "clean").isNotEmpty()) return null
        if (wantedTakes.any { it != "clean" && it !in candTakes && it !in albumTakes }) return null

        val candidateTitleNoClean = candidate.title.replace(CLEAN_MARKER_REGEX, " ").trim()
        val titleMatches = TextMatch.isSafeTitleMatch(candidateTitleNoClean, wantedTitle, cleanArtist) ||
            TextMatch.isSafeTitleMatch(candidate.title, wantedTitle, cleanArtist)
        if (!titleMatches) return null

        if (cleanArtist.isNotBlank()) {
            val artistVerified = TextMatch.isVerifiedArtistMatch(candidate.artist, cleanArtist, "")
            if (!artistVerified) return null
            if (TextMatch.isCoverOrDerivativeArtist(candidate.artist, cleanArtist)) return null
        }

        val catalog = !candidate.album.isNullOrBlank()
        val candSec = candidate.durationSeconds?.takeIf { it > 0 }
        val drift = if (expectedSec != null && candSec != null) abs(candSec - expectedSec) else null
        if (drift != null && drift > if (catalog) CATALOG_CLEAN_DRIFT_SEC else UPLOAD_CLEAN_DRIFT_SEC) return null

        val hasCleanMarker = cleanMarkerText(candidate.title) ||
            cleanMarkerText(candidate.album) ||
            (candTakes - wantedTakes).contains("clean")
        val catalogCleanTwin = allowCatalogTwin && catalog && !candidate.isExplicit
        if (!hasCleanMarker && !catalogCleanTwin) return null
        if (!catalog) {
            // Non-catalog rows (YouTube uploads) must be explicitly marked clean.
            if (!hasCleanMarker) return null
            // Lyrics/radio/edit channels often sneak into YouTube results.
            val uploaderLower = (candidate.artist + " " + candidate.title).lowercase()
            if (BAD_CLEAN_UPLOAD_MARKERS.any { uploaderLower.contains(it) }) return null
        }

        var score = 0
        if (catalogCleanTwin) score += 500
        if (!candidate.isExplicit) score += 250
        if (hasCleanMarker) score += 150
        if (catalog) score += 120
        if (candidate.videoId == excludedVideoId) score += 60 // current upload is already the catalog clean twin
        if (drift != null) score += maxOf(0, 120 - drift * 20)
        score += TextMatch.matchScore(
            candidate,
            candidateTitleNoClean.ifBlank { wantedTitle },
            cleanArtist,
            expectedDurationMs,
        ) / 12
        return score
    }

    val ranked = mutableListOf<Pair<YouTubeMusicTrack, Int>>()
    var bestCatalogScore = Int.MIN_VALUE
    var foundNonExplicitCatalog = false

    for (query in queries) {
        val results = try {
            searchSongs(query = query, limit = 25, prefetchStreams = false, allowFallbacks = false)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            emptyList()
        }
        for (candidate in results) {
            if (candidate.videoId == excludedVideoId && !candidate.isExplicit) {
                // The current upload may itself be the catalog clean twin (Spotify
                // marks the song explicit while YouTube Music's entry is clean).
                evaluate(candidate, allowCatalogTwin = true, allowSameVideoAsCurrent = true)?.let { score ->
                    ranked += candidate to score
                    foundNonExplicitCatalog = true
                }
                continue
            }
            evaluate(candidate, allowCatalogTwin = true, allowSameVideoAsCurrent = false)?.let { score ->
                ranked += candidate to score
                if (!candidate.album.isNullOrBlank() && !candidate.isExplicit) foundNonExplicitCatalog = true
                if (score > bestCatalogScore) bestCatalogScore = score
            }
        }
        if (foundNonExplicitCatalog) break
    }

    if (ranked.isNotEmpty()) {
        return@withContext ranked.maxByOrNull { it.second }?.first
    }

    // Last resort: a clean-marked YouTube upload from the artist's own channel.
    val ytQuery = listOf(searchTitle, cleanArtist, "clean")
        .filter { it.isNotBlank() }
        .joinToString(" ")
    val videos = try {
        searchVideos(ytQuery, limit = 15)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Throwable) {
        emptyList()
    }
    for (candidate in videos) {
        // Only explicit clean-marked uploads with channel-verified artist pass here.
        if (!cleanMarkerText(candidate.title)) continue
        evaluate(candidate, allowCatalogTwin = false, allowSameVideoAsCurrent = false)?.let { score ->
            ranked += candidate to score
        }
    }
    ranked.maxByOrNull { it.second }?.first
}

private val CLEAN_MARKER_REGEX = Regex("""(?i)(?:[\(\[]\s*clean(?:\s+(?:version|edit))?\s*[\)\]]|\bclean\s+(?:version|edit)\b)""")

private val BAD_CLEAN_UPLOAD_MARKERS = listOf(
    "lyric", "slowed", "sped up", "speed up", "nightcore", "reverb", "bass boost",
    "karaoke", "instrumental", "cover", "tribute", "8d", "mashup", "remix", "reaction",
    "tutorial", "piano", "lofi", "lo-fi",
)

private const val CATALOG_CLEAN_DRIFT_SEC = 6
private const val UPLOAD_CLEAN_DRIFT_SEC = 3
