package com.lastwave.app.data.music

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Finds the clean version of an explicit song.
 *
 * YouTube Music publishes clean edits as separate catalog entries that keep the
 * original title, artist and runtime, but carry no explicit badge (the explicit
 * twin carries `MUSIC_EXPLICIT_BADGE`). Some releases (for example Tame Impala's
 * "Loser") have no non-explicit catalog twin at all: the only clean copies are
 * clean-marked YouTube uploads, which the catalog search never returns unless
 * the query actually says "clean". This resolver therefore:
 *
 * 1. searches the normal title + artist catalog query and accepts a non-explicit
 *    catalog twin with the same take, verified artist and matching runtime;
 * 2. searches explicit "clean" catalog queries ("<title> <artist> clean",
 *    "<title> clean") and accepts clean-marked catalog rows there;
 * 3. as a last resort looks at YouTube videos that carry a clean marker, match
 *    the title + runtime and come from the artist's channel **or** name the
 *    artist in the title. A clean-marked upload with an exact title + exact
 *    runtime is also accepted when nothing better exists, as long as the
 *    channel is not a cover/karaoke/slowed/sped-up producer.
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
    val baseQuery = listOf(searchTitle, cleanArtist).filter { it.isNotBlank() }.joinToString(" ")
    val queries = linkedSetOf(
        baseQuery,
        searchTitle,
        listOf(baseQuery, "clean").filter { it.isNotBlank() }.joinToString(" "),
        listOf(searchTitle, "clean").filter { it.isNotBlank() }.joinToString(" "),
    ).filter { it.isNotBlank() }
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

        val candidateTitleNoClean = stripCleanAndNoiseMarkers(candidate.title)
        val titleMatches = TextMatch.isSafeTitleMatch(candidateTitleNoClean, wantedTitle, cleanArtist) ||
            TextMatch.isSafeTitleMatch(candidate.title, wantedTitle, cleanArtist)
        if (!titleMatches) return null

        val catalog = !candidate.album.isNullOrBlank()
        val hasCleanMarker = cleanMarkerText(candidate.title) ||
            cleanMarkerText(candidate.album) ||
            (candTakes - wantedTakes).contains("clean")
        val catalogCleanTwin = allowCatalogTwin && catalog && !candidate.isExplicit

        // Artist checks. Catalog rows and the artist's own uploads must verify
        // strictly. Independent clean uploads may instead prove the artist by
        // naming them in the title ("Tame Impala - Loser (Clean)").
        var artistVerified = false
        var titleCarriesArtist = false
        if (cleanArtist.isNotBlank()) {
            val candidateArtistForCheck = candidate.artist
            artistVerified = TextMatch.isVerifiedArtistMatch(candidateArtistForCheck, cleanArtist, "")
            if (TextMatch.isCoverOrDerivativeArtist(candidateArtistForCheck, cleanArtist)) return null
            titleCarriesArtist = titleNamesArtist(candidate.title, cleanArtist)
            if (!artistVerified && catalog) {
                // Catalog rows always carry a real artist credit: reject others.
                return null
            }
        }

        val candSec = candidate.durationSeconds?.takeIf { it > 0 }
        val drift = if (expectedSec != null && candSec != null) abs(candSec - expectedSec) else null
        val uploadDriftLimit = if (artistVerified || titleCarriesArtist) UPLOAD_CLEAN_DRIFT_SEC else INDEPENDENT_CLEAN_DRIFT_SEC
        if (drift != null && drift > if (catalog) CATALOG_CLEAN_DRIFT_SEC else uploadDriftLimit) return null

        if (!catalog) {
            // Non-catalog rows (YouTube uploads) must be explicitly marked clean.
            if (!hasCleanMarker) return null
            // Lyrics/radio/edit channels often sneak into YouTube results.
            val uploaderLower = (candidate.artist + " " + candidate.title).lowercase()
            if (BAD_CLEAN_UPLOAD_MARKERS.any { uploaderLower.contains(it) }) return null
            val artistKnown = artistVerified || titleCarriesArtist
            val exactRuntime = drift != null && drift <= 1
            val exactTitle = TextMatch.normalize(candidateTitleNoClean) == TextMatch.normalize(wantedTitle)
            // A random third-party upload is only trusted with exact title + runtime.
            if (!artistKnown && !(exactRuntime && exactTitle)) return null
        }
        if (!hasCleanMarker && !catalogCleanTwin) return null

        var score = 0
        if (catalogCleanTwin) score += 500
        if (!candidate.isExplicit) score += 250
        if (hasCleanMarker) score += 200
        if (catalog) score += 150
        if (artistVerified) score += 220
        if (titleCarriesArtist) score += 120
        if (candidate.videoId == excludedVideoId) score += 60 // current upload is already the catalog clean twin
        if (drift != null) score += maxOf(0, 140 - drift * 25)
        // Uploads from clean-edit channels sometimes tweak the audio (revival/
        // remix edits); prefer a plain clean upload when one exists.
        val suspiciousLower = (candidate.title + " " + candidate.artist).lowercase()
        if (!catalog && SUSPICIOUS_CLEAN_WORDS.any { suspiciousLower.contains(it) }) score -= 180
        if (catalog) {
            score += TextMatch.matchScore(
                candidate,
                candidateTitleNoClean.ifBlank { wantedTitle },
                cleanArtist,
                expectedDurationMs,
            ) / 12
        } else {
            score += TextMatch.similarity(candidateTitleNoClean, wantedTitle) * 2
        }
        return score
    }

    val ranked = mutableListOf<Pair<YouTubeMusicTrack, Int>>()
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
            }
        }
        if (foundNonExplicitCatalog) break
    }

    if (ranked.isNotEmpty()) {
        return@withContext ranked.maxByOrNull { it.second }?.first
    }

    // Last resort: clean-marked YouTube uploads (catalog search never returns
    // them unless the query says "clean"). Try a couple of phrasings because
    // YouTube's ranking for "<artist> <title> clean" differs from "clean version".
    val videoQueries = linkedSetOf(
        listOf(searchTitle, cleanArtist, "clean").filter { it.isNotBlank() }.joinToString(" "),
        listOf(searchTitle, cleanArtist, "clean version").filter { it.isNotBlank() }.joinToString(" "),
    )
    for (ytQuery in videoQueries) {
        val videos = try {
            searchVideos(ytQuery, limit = 15)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            emptyList()
        }
        for (candidate in videos) {
            if (!cleanMarkerText(candidate.title)) continue
            evaluate(candidate, allowCatalogTwin = false, allowSameVideoAsCurrent = false)?.let { score ->
                ranked += candidate to score
            }
        }
        if (ranked.isNotEmpty()) break
    }
    ranked.maxByOrNull { it.second }?.first
}

/** Removes "(Clean)", "(Clean Version)", "(Clean - Lyrics)" and similar
 *  presentation markers before comparing titles. */
internal fun stripCleanAndNoiseMarkers(raw: String): String = raw
    .replace(CLEAN_TAKE_BRACKET_REGEX, " ")
    .replace(CLEAN_MARKER_REGEX, " ")
    .replace(PRESENTATION_NOISE_BRACKET_REGEX, " ")
    .replace(Regex("""\s{2,}"""), " ")
    .trim()

internal fun titleNamesArtist(candidateTitle: String, wantedArtist: String): Boolean {
    val normArtist = TextMatch.normalize(wantedArtist)
    if (normArtist.length < 3) return false
    val normTitle = TextMatch.normalize(candidateTitle)
    return " $normTitle ".contains(" $normArtist ")
}

private val CLEAN_MARKER_REGEX = Regex("""(?i)(?:[\(\[]\s*clean(?:\s+(?:version|edit))?\s*[\)\]]|\bclean\s+(?:version|edit)\b)""")
private val CLEAN_TAKE_BRACKET_REGEX = Regex("""(?i)[\(\[]\s*clean\b[^\)\]]*[\)\]]""")
private val PRESENTATION_NOISE_BRACKET_REGEX = Regex("""(?i)[\(\[]\s*(?:official\s+)?(?:lyrics?|lyric\s+video|visuali[sz]er|audio|video|music\s+video|hd|hq|4k)\s*[\)\]]""")

private val BAD_CLEAN_UPLOAD_MARKERS = listOf(
    "slowed", "sped up", "speed up", "nightcore", "reverb", "bass boost",
    "karaoke", "instrumental", "cover", "tribute", "8d", "mashup", "remix", "reaction",
    "tutorial", "piano", "lofi", "lo-fi",
)

/** Extra caution for uploads that are clean *and* edited (reverb/revival/etc.). */
private val SUSPICIOUS_CLEAN_WORDS = listOf(
    "revival", "revive", "reverb", "echo", "bass", "8d", "nightcore", "sped", "slowed",
    "remix", "flip", "mashup", "edit", "edited", "version mix",
)

private const val CATALOG_CLEAN_DRIFT_SEC = 6
private const val UPLOAD_CLEAN_DRIFT_SEC = 3
/** Third-party clean uploads without an artist credit must match the runtime almost exactly. */
private const val INDEPENDENT_CLEAN_DRIFT_SEC = 2
