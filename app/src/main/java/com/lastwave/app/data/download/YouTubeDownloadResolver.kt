package com.lastwave.app.data.download

import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.music.YouTubeAudioStream
import com.lastwave.app.data.music.YouTubeMusicTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.io.IOException

internal suspend fun InnerTubeMusicApi.resolveDownloadCandidate(
    videoId: String,
    rejectedStreams: Set<String>,
    remainingBudgetMs: () -> Long,
): YouTubeAudioStream {
    var lastError: Exception? = null
    fun wasRejected(stream: YouTubeAudioStream) = stream.downloadRenditionKey() in rejectedStreams

    suspend fun attempt(resolve: suspend () -> YouTubeAudioStream): YouTubeAudioStream? = try {
        val timeoutMs = minOf(YT_STREAM_RESOLVE_TIMEOUT_MS, remainingBudgetMs())
        if (timeoutMs <= 0L) throw IOException("YouTube stream resolution timed out")
        withTimeout(timeoutMs) { resolve() }.takeUnless { it.isHlsPlaylist() }
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        lastError = when (error) {
            is TimeoutCancellationException -> IOException("YouTube stream resolution timed out", error)
            is CancellationException -> IOException("YouTube stream resolution interrupted; retrying may help", error)
            else -> error
        }
        null
    }

    val playback = attempt {
        peekCachedStream(videoId)?.takeUnless { it.isHlsPlaylist() || wasRejected(it) } ?: resolveAudioStream(videoId)
    }
    val opus = playback?.takeIf { it.isOpusStream() && !wasRejected(it) }
        ?: attempt { resolveDownloadStream(videoId) }
    val candidates = listOfNotNull(opus?.takeIf { it.isOpusStream() }, playback, opus)
    // Prefer an alternative after a failed rendition, but allow its renewed URL if it is all we have.
    return candidates.firstOrNull { !wasRejected(it) } ?: candidates.firstOrNull()
        ?: throw (lastError ?: IOException("YouTube returned no downloadable audio file"))
}

internal fun YouTubeAudioStream.downloadRenditionKey(): String =
    "$videoId|$clientProfile|${itag?.toString() ?: "$mimeType|$codec"}"

/** Tight runtime tolerance for uploads whose uploader cannot be verified as the artist. */
internal const val UNVERIFIED_DOWNLOAD_DURATION_DRIFT_SEC = 4

/**
 * Gate for non-playback download candidates. Unlike the old title-only filter,
 * an unrelated upload with a similar title ("HONEYPIE FUNK" by djcelex., 134s
 * for the 123s HONEY PIE FUNK) is rejected by runtime drift and artist checks.
 */
internal fun isPlausibleDownloadCandidate(
    candidate: YouTubeMusicTrack,
    title: String,
    artist: String,
    expectedDurationMs: Long?,
    explicitVideoId: String? = null,
): Boolean {
    if (candidate.videoId.isBlank()) return false
    if (!explicitVideoId.isNullOrBlank() && candidate.videoId == explicitVideoId) return true
    val lookupArtist = artist.trim().takeUnless { it.equals("Unknown artist", ignoreCase = true) }.orEmpty()
    // 1. Strict catalog gate: exact take/title/artist/cover-channel/duration checks.
    if (TextMatch.isCatalogCandidate(
            candidate = candidate,
            title = title,
            artist = lookupArtist,
            expectedDurationMs = expectedDurationMs,
            allowLabelRuntimeOverride = true,
        )
    ) return true
    // 2. Official label/Topic uploads whose uploader name is not the credited
    //    artist: require same take + safe title + very close runtime (<= 4s).
    val titleSafe = TextMatch.isSafeTitleMatch(candidate.title, title, lookupArtist)
    if (!titleSafe) return false
    val expectedSec = expectedDurationMs?.takeIf { it > 0L }?.let { ((it + 500L) / 1_000L).toInt() }
    val candSec = candidate.durationSeconds?.takeIf { it > 0 }
    val artistVerified = lookupArtist.isNotBlank() &&
        TextMatch.isVerifiedArtistMatch(candidate.artist, lookupArtist, candidate.title)
    if (artistVerified) {
        return !TextMatch.isSevereDurationMismatch(
            expectedMs = expectedDurationMs,
            candidateSec = candSec,
            hasVerifiedArtistMatch = true,
        )
    }
    if (expectedSec != null && candSec != null) {
        return kotlin.math.abs(candSec - expectedSec) <= UNVERIFIED_DOWNLOAD_DURATION_DRIFT_SEC
    }
    return false
}
