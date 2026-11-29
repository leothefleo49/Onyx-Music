package com.lastwave.app.playback.resolve

import com.lastwave.app.data.video.ALIGNMENT_HOP_MS
import com.lastwave.app.data.video.AudioEnvelopeReader
import com.lastwave.app.data.video.onsetEnvelope
import java.io.File
import java.util.Collections
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/**
 * Pause-tolerant and quality/bitrate-invariant beat & onset matcher.
 *
 * Compares the positive log-energy onset derivative (50ms hop) of a reference
 * clip (e.g. a 30s Spotify preview MP3, even at 96 kbps) against a candidate
 * stream across arbitrary positive/negative lag offsets (handling extended
 * intros, outros, and silence padding). Piano covers, lo-fi flips, and relaxing
 * re-beats exhibit completely different transient spacing and fail correlation,
 * whereas lower-bitrate encodes or extended-intro cuts of the true master lock
 * onto the exact beat grid.
 */
internal object BeatMatchVerifier {

    data class BeatMatchResult(
        val correlation: Float,
        val peakMargin: Float,
        val bestOffsetMs: Long,
        val isConfirmedSameRecording: Boolean,
        val isRejectedDifferentBeat: Boolean,
    )

    private const val MIN_OVERLAP_MS = 12_000
    private const val CONFIRM_CORRELATION = 0.40f
    private const val REJECT_CORRELATION = 0.22f
    private const val MIN_PEAK_MARGIN = 1.12f
    private const val PEAK_EXCLUSION_MS = 1_000

    private val envelopeCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, FloatArray>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean = size > 96
        },
    )

    private val rejectedVideoIdsByPreview = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    private val confirmedVideoIdByPreview = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun rejectedVideoIdsFor(previewUrl: String): Set<String> =
        rejectedVideoIdsByPreview[previewUrl]?.toSet().orEmpty()

    fun confirmedVideoIdFor(previewUrl: String): String? =
        confirmedVideoIdByPreview[previewUrl]

    fun recordVerification(previewUrl: String, videoId: String, result: BeatMatchResult) {
        if (previewUrl.isBlank() || videoId.isBlank()) return
        if (result.isConfirmedSameRecording) {
            confirmedVideoIdByPreview[previewUrl] = videoId
            rejectedVideoIdsByPreview[previewUrl]?.remove(videoId)
        } else if (result.isRejectedDifferentBeat) {
            rejectedVideoIdsByPreview
                .computeIfAbsent(previewUrl) { Collections.synchronizedSet(linkedSetOf()) }
                .add(videoId)
            if (confirmedVideoIdByPreview[previewUrl] == videoId) {
                confirmedVideoIdByPreview.remove(previewUrl)
            }
        }
    }

    /**
     * Pure onset-envelope cross-correlation across all valid lag positions so long
     * pauses/intros at the start or end of either clip never hurt matching.
     */
    fun computeBeatMatchConfidence(
        referenceOnsets: FloatArray,
        candidateOnsets: FloatArray,
    ): BeatMatchResult {
        val minOverlap = MIN_OVERLAP_MS / ALIGNMENT_HOP_MS
        if (referenceOnsets.size < minOverlap || candidateOnsets.size < minOverlap) {
            return BeatMatchResult(
                correlation = 0f,
                peakMargin = 1f,
                bestOffsetMs = 0L,
                isConfirmedSameRecording = false,
                isRejectedDifferentBeat = false,
            )
        }

        val minLag = -(referenceOnsets.size - minOverlap)
        val maxLag = candidateOnsets.size - minOverlap
        val totalLags = maxLag - minLag + 1
        if (totalLags <= 0) {
            return BeatMatchResult(0f, 1f, 0L, isConfirmedSameRecording = false, isRejectedDifferentBeat = false)
        }

        var bestLagIdx = 0
        var bestCorr = -1f
        val correlations = FloatArray(totalLags)
        for (idx in 0 until totalLags) {
            val c = pearsonAtLag(referenceOnsets, candidateOnsets, minLag + idx)
            correlations[idx] = c
            if (c > bestCorr) {
                bestCorr = c
                bestLagIdx = idx
            }
        }

        val exclusion = PEAK_EXCLUSION_MS / ALIGNMENT_HOP_MS
        var runnerUp = 0f
        for (idx in 0 until totalLags) {
            if (abs(idx - bestLagIdx) > exclusion && correlations[idx] > runnerUp) {
                runnerUp = correlations[idx]
            }
        }
        val margin = if (runnerUp > 1e-4f) bestCorr / runnerUp else if (bestCorr > 0f) 2f else 1f
        val offsetMs = (minLag + bestLagIdx).toLong() * ALIGNMENT_HOP_MS
        val confirmed = bestCorr >= CONFIRM_CORRELATION && margin >= MIN_PEAK_MARGIN
        val rejected = bestCorr < REJECT_CORRELATION
        return BeatMatchResult(
            correlation = bestCorr,
            peakMargin = margin,
            bestOffsetMs = offsetMs,
            isConfirmedSameRecording = confirmed,
            isRejectedDifferentBeat = rejected,
        )
    }

    suspend fun verifyStreamAgainstPreview(
        http: OkHttpClient,
        cacheDir: File,
        previewUrl: String,
        candidateUrl: String,
        candidateHeaders: Map<String, String> = emptyMap(),
        candidateBitrateBps: Int = 160_000,
        timeoutMs: Long = 2_600L,
    ): BeatMatchResult? = withContext(Dispatchers.IO) {
        if (previewUrl.isBlank() || candidateUrl.isBlank()) return@withContext null
        withTimeoutOrNull(timeoutMs) {
            try {
                val reader = AudioEnvelopeReader(http, cacheDir)
                val refOnsets = envelopeCache[previewUrl] ?: run {
                    val rms = reader.read(
                        url = previewUrl,
                        headers = emptyMap(),
                        bitrate = 128_000,
                        seconds = 28,
                    )
                    onsetEnvelope(rms).also { if (it.isNotEmpty()) envelopeCache[previewUrl] = it }
                }
                if (refOnsets.isEmpty()) return@withTimeoutOrNull null

                val candKey = candidateUrl.substringBefore('?')
                val candOnsets = envelopeCache[candKey] ?: run {
                    val rms = reader.read(
                        url = candidateUrl,
                        headers = candidateHeaders,
                        bitrate = candidateBitrateBps.coerceIn(64_000, 1_500_000),
                        seconds = 65,
                    )
                    onsetEnvelope(rms).also { if (it.isNotEmpty()) envelopeCache[candKey] = it }
                }
                if (candOnsets.isEmpty()) return@withTimeoutOrNull null
                computeBeatMatchConfidence(refOnsets, candOnsets)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun pearsonAtLag(ref: FloatArray, cand: FloatArray, lag: Int): Float {
        val start = maxOf(0, -lag)
        val end = minOf(ref.size, cand.size - lag)
        val count = end - start
        if (count <= 0) return 0f

        var sumA = 0f
        var sumB = 0f
        for (i in start until end) {
            sumA += ref[i]
            sumB += cand[i + lag]
        }
        val meanA = sumA / count
        val meanB = sumB / count

        var cov = 0f
        var varA = 0f
        var varB = 0f
        for (i in start until end) {
            val da = ref[i] - meanA
            val db = cand[i + lag] - meanB
            cov += da * db
            varA += da * da
            varB += db * db
        }
        val denom = sqrt(varA * varB)
        return if (denom > 1e-6f) cov / denom else 0f
    }
}
