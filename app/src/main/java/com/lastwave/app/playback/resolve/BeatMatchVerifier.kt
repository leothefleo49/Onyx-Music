package com.lastwave.app.playback.resolve

import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.video.ALIGNMENT_HOP_MS
import com.lastwave.app.data.video.AudioEnvelopeReader
import com.lastwave.app.data.video.AudioFingerprint
import com.lastwave.app.data.video.onsetEnvelope
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Pause-tolerant, codec-invariant multi-feature audio verifier (Onset + 3-Band Spectral Contour).
 *
 * Compares both the positive log-energy onset derivative AND the normalized sub-bass (<200 Hz),
 * low-mid (200–850 Hz), and vocal/melodic (850–3200 Hz) contours (50ms hop) of an official 30s
 * reference preview (Spotify / Apple iTunes / Deezer) against a candidate stream across all valid
 * lag offsets.
 *
 * Unrelated songs, piano/acoustic/lofi covers, and DJ/club/phonk/sped-up remixes fail either
 * rhythmic transient alignment or multi-band harmonic/spectral alignment, whereas genuine
 * lossy/lossless/Hi-Res masters (including official videos with extended intros) lock onto the
 * exact millisecond offset with high multi-band correlation.
 */

/**
 * Persisted trust memory for [BeatMatchVerifier].
 *
 * Queues and playlists saved before audio verification existed carry videoIds
 * that were never proven right. Without this surviving restarts, every app
 * launch re-trusted the same poisoned id and an old queue kept replaying the
 * wrong song forever.
 */
@Serializable
internal data class BeatMatchMemorySnapshot(
    /** previewUrl/trackKey -> audio-verified videoId. */
    val confirmed: Map<String, String> = emptyMap(),
    /** previewUrl/trackKey -> videoIds proven wrong (audio or metadata). */
    val rejected: Map<String, List<String>> = emptyMap(),
    /** trackKey -> cached 30s reference preview URL. */
    val previews: Map<String, String> = emptyMap(),
    /** videoId -> catalog-metadata verdict (still describes the wanted track). */
    val identity: Map<String, Boolean> = emptyMap(),
    /**
     * Schema version of the rejection/identity verdicts. Bump when matching
     * logic fixes a class of false negatives so stale rejections are discarded.
     * v2: Topic-channel artist credits fix (Release - Topic).
     * v3: Rematch gate fix (numeric title tokens + 15s drift) invalidates
     *     wrong cached identity verdicts from the old 30s/digit-ignoring gate.
     */
    val verdictVersion: Int = 0,
)

internal object BeatMatchVerifier {

    data class BeatMatchResult(
        val correlation: Float,
        val peakMargin: Float,
        val bestOffsetMs: Long,
        val isConfirmedSameRecording: Boolean,
        val isRejectedDifferentBeat: Boolean,
        val spectralCorrelation: Float = correlation,
    )

    data class ReferencePreviewHit(
        val previewUrl: String,
        val durationMs: Long?,
    )

    private const val MIN_OVERLAP_MS = 12_000
    private const val MIN_CANDIDATE_COVERAGE_FOR_REJECT_MS = 75_000L
    private const val CONFIRM_CORRELATION = 0.50f
    private const val REJECT_CORRELATION = 0.30f
    private const val MULTIBAND_CONFIRM_COMBINED = 0.48f
    private const val MULTIBAND_CONFIRM_ONSET = 0.38f
    private const val MULTIBAND_CONFIRM_SPECTRAL = 0.34f
    private const val MULTIBAND_REJECT_COMBINED = 0.31f
    private const val MULTIBAND_REJECT_SPECTRAL = 0.16f
    private const val MIN_PEAK_MARGIN = 1.20f
    private const val MULTIBAND_MIN_PEAK_MARGIN = 1.15f
    private const val PEAK_EXCLUSION_MS = 1_000
    private const val DEFAULT_CANDIDATE_SECONDS = 150
    private const val DEFAULT_TIMEOUT_MS = 10_000L
    private const val LOSSLESS_TIMEOUT_MS = 16_000L
    private const val MAX_LOSSY_CANDIDATE_BYTES = 6_000_000L
    private const val MAX_LOSSLESS_CANDIDATE_BYTES = 22_000_000L

    private val fingerprintCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, AudioFingerprint>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AudioFingerprint>?): Boolean = size > 96
        },
    )

    private val rejectedVideoIdsByKey = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    private val confirmedVideoIdByKey = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val previewUrlByTrackKey = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** videoId -> catalog-metadata verdict for stored ids (null = never checked). */
    private val storedIdIdentityByKey = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private const val MAX_PERSISTED_MEMORY_KEYS = 600
    private val memoryJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    @Volatile private var memoryWriter: ((String) -> Unit)? = null
    @Volatile private var lastPersistedMemory: String? = null
    private const val VERDICT_VERSION = 3

    /**
     * Wires persistence (MusicPlayer points this at the playback SharedPreferences).
     * Without a writer the memory stays in-process, exactly as before v1.4.6.
     */
    fun setMemoryWriter(writer: ((String) -> Unit)?) {
        memoryWriter = writer
        lastPersistedMemory = null
    }

    /**
     * Replaces all trust memory from a previously [snapshotMemory]-d JSON blob,
     * restoring audio verdicts, poisoned-id rejections, cached previews and
     * stored-id metadata verdicts across an app restart. No-op on blank or
     * invalid input — corrupt memory must never wipe fresh state.
     */
    fun hydrateMemory(json: String?) {
        if (json.isNullOrBlank()) return
        val snapshot = runCatching {
            memoryJson.decodeFromString(BeatMatchMemorySnapshot.serializer(), json)
        }.getOrNull() ?: return
        val staleRejections = snapshot.verdictVersion < VERDICT_VERSION
        confirmedVideoIdByKey.clear()
        confirmedVideoIdByKey.putAll(snapshot.confirmed)
        rejectedVideoIdsByKey.clear()
        storedIdIdentityByKey.clear()
        if (!staleRejections) {
            snapshot.rejected.forEach { (key, ids) ->
                rejectedVideoIdsByKey[key] =
                    Collections.synchronizedSet(linkedSetOf<String>().apply { addAll(ids) })
            }
            storedIdIdentityByKey.putAll(snapshot.identity)
        }
        previewUrlByTrackKey.clear()
        previewUrlByTrackKey.putAll(snapshot.previews)
        // Stale verdicts stay dropped; the next real verdict writes a v2
        // snapshot so the poisoned ids can never come back after a restart.
        lastPersistedMemory = if (staleRejections) null else json
    }

    /** Serializes the current trust memory for persistence. */
    fun snapshotMemory(): String = memoryJson.encodeToString(
        BeatMatchMemorySnapshot.serializer(),
        BeatMatchMemorySnapshot(
            confirmed = confirmedVideoIdByKey.toMap(),
            rejected = rejectedVideoIdsByKey.mapValues { (_, ids) ->
                synchronized(ids) { ids.toList() }
            },
            previews = previewUrlByTrackKey.toMap(),
            identity = storedIdIdentityByKey.toMap(),
            verdictVersion = VERDICT_VERSION,
        ),
    )

    private fun persistMemory() {
        val writer = memoryWriter ?: return
        val json = runCatching { snapshotMemory() }.getOrNull() ?: return
        if (json == lastPersistedMemory) return
        lastPersistedMemory = json
        writer(json)
    }

    /** Keeps the snapshot small enough for SharedPreferences: arbitrary single eviction (verdict order carries no meaning). */
    private fun evictIfFull(map: java.util.concurrent.ConcurrentHashMap<String, *>) {
        if (map.size < MAX_PERSISTED_MEMORY_KEYS) return
        map.keys.firstOrNull()?.let { map.remove(it) }
    }

    /**
     * Cached metadata verdict for a stored videoId; null when this install never checked it.
     * When [trackKey] is supplied, scopes the verdict strictly to `(videoId, trackKey)` so a
     * videoId that is genuine for Song A is NEVER blindly trusted when Song B was poisoned with
     * Song A's videoId (and legacy bare-id verdicts from v1.4.6 never bypass per-track checks).
     */
    fun storedIdIdentity(videoId: String, trackKey: String = ""): Boolean? {
        if (videoId.isBlank()) return null
        val scopedKey = if (trackKey.isNotBlank()) "$videoId@@$trackKey" else videoId
        return storedIdIdentityByKey[scopedKey]
    }

    /** Remembers whether catalog metadata still describes the wanted track for [videoId]. */
    fun rememberStoredIdIdentity(videoId: String, matches: Boolean, trackKey: String = "") {
        if (videoId.isBlank()) return
        val scopedKey = if (trackKey.isNotBlank()) "$videoId@@$trackKey" else videoId
        if (storedIdIdentityByKey[scopedKey] == matches) return
        evictIfFull(storedIdIdentityByKey)
        storedIdIdentityByKey[scopedKey] = matches
        persistMemory()
    }

    /**
     * Records a videoId that must never answer for this track again — metadata
     * mismatch or audio rejection — and drops any stale confirmation of it.
     */
    fun rememberRejectedVideoId(previewUrl: String?, videoId: String, trackKey: String = "") {
        if (videoId.isBlank()) return
        val keys = listOfNotNull(
            previewUrl?.takeIf { it.isNotBlank() },
            trackKey.takeIf { it.isNotBlank() },
        )
        if (keys.isEmpty()) return
        for (key in keys) {
            evictIfFull(rejectedVideoIdsByKey)
            rejectedVideoIdsByKey
                .computeIfAbsent(key) { Collections.synchronizedSet(linkedSetOf()) }
                .add(videoId)
            if (confirmedVideoIdByKey[key] == videoId) {
                confirmedVideoIdByKey.remove(key)
            }
        }
        persistMemory()
    }

    /** Canonical cache key for a (title, artist) pair when `previewUrl` is absent (e.g. Stats -> List). */
    fun trackKey(title: String, artist: String): String {
        val cleanTitle = title.trim().lowercase().replace(Regex("\\s+"), " ")
        val cleanArtist = artist.trim().lowercase().replace(Regex("\\s+"), " ")
        if (cleanTitle.isBlank()) return ""
        return "track:$cleanTitle|$cleanArtist"
    }

    fun rememberPreviewUrl(trackKey: String, previewUrl: String) {
        if (trackKey.isNotBlank() && previewUrl.isNotBlank() &&
            previewUrlByTrackKey[trackKey] != previewUrl
        ) {
            evictIfFull(previewUrlByTrackKey)
            previewUrlByTrackKey[trackKey] = previewUrl
            persistMemory()
        }
    }

    fun cachedPreviewUrlFor(trackKey: String): String? =
        trackKey.takeIf { it.isNotBlank() }?.let(previewUrlByTrackKey::get)

    /**
     * Estimates realistic stream bitrate (bps) for prefix download sizing so 16-bit and
     * 24-bit FLAC streams (where `bitrateKbps` is often null) download enough audio to
     * reach chorus-centered 30s previews instead of starving at 128 kbps (~4-15s of intro).
     */
    fun estimateCandidateBitrateBps(
        reportedBitrateKbps: Int?,
        isLossless: Boolean,
        bitDepth: Int?,
        samplingRateKHz: Double?,
    ): Int {
        if (reportedBitrateKbps != null && reportedBitrateKbps > 0) {
            return (reportedBitrateKbps * 1_000).coerceIn(64_000, 6_000_000)
        }
        if (!isLossless) return 160_000
        val rate = samplingRateKHz ?: 44.1
        val depth = bitDepth ?: 16
        return when {
            rate > 96.0 -> 4_600_000
            rate > 48.0 || depth > 16 -> 2_600_000
            else -> 1_050_000
        }
    }

    /**
     * Builds a collision-free cache key for a candidate stream's onset/spectral fingerprint.
     * NEVER strips query strings from YouTube `googlevideo.com/videoplayback?...` URLs
     * because the stream identity lives inside the query parameters.
     */
    internal fun envelopeCacheKey(url: String, explicitKey: String = ""): String {
        if (explicitKey.isNotBlank()) return "id:$explicitKey"
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            hex.append(String.format("%02x", b))
        }
        return "url:$hex"
    }

    fun rejectedVideoIdsFor(previewUrl: String?, trackKey: String = ""): Set<String> {
        val out = linkedSetOf<String>()
        previewUrl?.takeIf { it.isNotBlank() }?.let { rejectedVideoIdsByKey[it]?.let(out::addAll) }
        trackKey.takeIf { it.isNotBlank() }?.let { rejectedVideoIdsByKey[it]?.let(out::addAll) }
        return out
    }

    fun confirmedVideoIdFor(previewUrl: String?, trackKey: String = ""): String? {
        previewUrl?.takeIf { it.isNotBlank() }?.let { confirmedVideoIdByKey[it] }?.let { return it }
        trackKey.takeIf { it.isNotBlank() }?.let { confirmedVideoIdByKey[it] }?.let { return it }
        return null
    }

    fun recordVerification(
        previewUrl: String?,
        videoId: String,
        result: BeatMatchResult,
        trackKey: String = "",
    ) {
        if (videoId.isBlank()) return
        val keys = listOfNotNull(
            previewUrl?.takeIf { it.isNotBlank() },
            trackKey.takeIf { it.isNotBlank() },
        )
        if (keys.isEmpty()) return
        for (key in keys) {
            if (result.isConfirmedSameRecording) {
                evictIfFull(confirmedVideoIdByKey)
                confirmedVideoIdByKey[key] = videoId
                rejectedVideoIdsByKey[key]?.remove(videoId)
            } else if (result.isRejectedDifferentBeat) {
                evictIfFull(rejectedVideoIdsByKey)
                rejectedVideoIdsByKey
                    .computeIfAbsent(key) { Collections.synchronizedSet(linkedSetOf()) }
                    .add(videoId)
                if (confirmedVideoIdByKey[key] == videoId) {
                    confirmedVideoIdByKey.remove(key)
                }
            }
        }
        persistMemory()
    }

    /**
     * Secondary unauthenticated reference preview lookup via Deezer public catalog API
     * when neither the track itself nor Apple iTunes has a 30s preview clip.
     */
    suspend fun fetchDeezerPreview(
        http: OkHttpClient,
        title: String,
        artist: String,
        expectedDurationSeconds: Int? = null,
    ): ReferencePreviewHit? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null
        withTimeoutOrNull(4_000L) {
            try {
                val query = listOf(TextMatch.baseTitle(title).trim().ifBlank { title.trim() }, artist.trim())
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                val encoded = URLEncoder.encode(query, "UTF-8")
                val client = http.newBuilder()
                    .connectTimeout(3, TimeUnit.SECONDS)
                    .readTimeout(3, TimeUnit.SECONDS)
                    .build()
                val req = Request.Builder()
                    .url("https://api.deezer.com/search?q=$encoded&limit=10")
                    .header("Accept", "application/json")
                    .build()
                val body = client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body?.string()
                } ?: return@withTimeoutOrNull null

                val data = JSONObject(body).optJSONArray("data") ?: return@withTimeoutOrNull null
                var bestPreview: String? = null
                var bestDurationMs: Long? = null
                var bestDiff = Int.MAX_VALUE
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val preview = item.optString("preview").trim()
                    if (preview.isBlank() || !preview.startsWith("http")) continue
                    val candTitle = item.optString("title").trim()
                    val candArtist = item.optJSONObject("artist")?.optString("name")?.trim().orEmpty()
                    val candAlbum = item.optJSONObject("album")?.optString("title")?.trim()
                    val candDurSec = item.optInt("duration", 0)
                    if (candTitle.isBlank()) continue
                    if (artist.isNotBlank() && !TextMatch.isVerifiedArtistMatch(candArtist, artist, candTitle)) continue
                    if (!TextMatch.isSameTake(candTitle, title, artist, candidateAlbum = candAlbum)) continue
                    if (!TextMatch.isSafeTitleMatch(candTitle, title, artist)) continue
                    val diff = if (expectedDurationSeconds != null && expectedDurationSeconds > 0 && candDurSec > 0) {
                        val d = abs(candDurSec - expectedDurationSeconds)
                        if (d > 10) continue
                        d
                    } else 0
                    if (diff < bestDiff) {
                        bestDiff = diff
                        bestPreview = preview
                        bestDurationMs = candDurSec.takeIf { it > 0 }?.times(1_000L)
                        if (diff <= 1) break
                    }
                }
                bestPreview?.let { ReferencePreviewHit(it, bestDurationMs) }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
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

    /**
     * Joint onset + 3-band spectral/tonal contour correlation at aligned lags.
     * Catches same-BPM remixes, piano/acoustic/lofi arrangements, and wrong songs while
     * refusing to falsely reject a candidate when only a short prefix was downloaded.
     */
    fun computeMultiBandMatchConfidence(
        reference: AudioFingerprint,
        candidate: AudioFingerprint,
        expectedCandidateDurationMs: Long? = null,
    ): BeatMatchResult {
        val refOnsets = onsetEnvelope(reference.rms)
        val candOnsets = onsetEnvelope(candidate.rms)
        val minOverlap = MIN_OVERLAP_MS / ALIGNMENT_HOP_MS
        if (refOnsets.size < minOverlap || candOnsets.size < minOverlap) {
            return BeatMatchResult(0f, 1f, 0L, isConfirmedSameRecording = false, isRejectedDifferentBeat = false, spectralCorrelation = 0f)
        }

        val minLag = -(refOnsets.size - minOverlap)
        val maxLag = candOnsets.size - minOverlap
        val totalLags = maxLag - minLag + 1
        if (totalLags <= 0) {
            return BeatMatchResult(0f, 1f, 0L, isConfirmedSameRecording = false, isRejectedDifferentBeat = false, spectralCorrelation = 0f)
        }

        val onsetCorrs = FloatArray(totalLags)
        for (idx in 0 until totalLags) {
            onsetCorrs[idx] = pearsonAtLag(refOnsets, candOnsets, minLag + idx)
        }

        // Evaluate full 3-band spectral contour around the top distinct onset peaks
        val exclusion = PEAK_EXCLUSION_MS / ALIGNMENT_HOP_MS
        val topPeakIndices = ArrayList<Int>(6)
        repeat(6) {
            var bestIdx = -1
            var bestVal = -2f
            for (idx in 0 until totalLags) {
                if (topPeakIndices.any { abs(it - idx) <= exclusion }) continue
                if (onsetCorrs[idx] > bestVal) {
                    bestVal = onsetCorrs[idx]
                    bestIdx = idx
                }
            }
            if (bestIdx >= 0) topPeakIndices += bestIdx
        }

        var chosenIdx = topPeakIndices.firstOrNull() ?: 0
        var bestCombined = -1f
        var bestOnset = 0f
        var bestSpectral = 0f
        for (peakIdx in topPeakIndices) {
            for (delta in -2..2) {
                val idx = (peakIdx + delta).coerceIn(0, totalLags - 1)
                val lag = minLag + idx
                val onsetC = onsetCorrs[idx]
                val lowC = pearsonAtLag(reference.lowBand, candidate.lowBand, lag)
                val midC = pearsonAtLag(reference.lowMidBand, candidate.lowMidBand, lag)
                val vocalC = pearsonAtLag(reference.vocalBand, candidate.vocalBand, lag)
                val specC = 0.30f * lowC + 0.35f * midC + 0.35f * vocalC
                val combined = 0.55f * onsetC + 0.45f * specC
                if (combined > bestCombined) {
                    bestCombined = combined
                    bestOnset = onsetC
                    bestSpectral = specC
                    chosenIdx = idx
                }
            }
        }

        var runnerUpOnset = 0f
        for (idx in 0 until totalLags) {
            if (abs(idx - chosenIdx) > exclusion && onsetCorrs[idx] > runnerUpOnset) {
                runnerUpOnset = onsetCorrs[idx]
            }
        }
        val margin = if (runnerUpOnset > 1e-4f) bestOnset / runnerUpOnset else if (bestOnset > 0f) 2f else 1f
        val offsetMs = (minLag + chosenIdx).toLong() * ALIGNMENT_HOP_MS

        val confirmed = bestCombined >= MULTIBAND_CONFIRM_COMBINED &&
            bestOnset >= MULTIBAND_CONFIRM_ONSET &&
            bestSpectral >= MULTIBAND_CONFIRM_SPECTRAL &&
            margin >= MULTIBAND_MIN_PEAK_MARGIN

        val decodedCandidateMs = candidate.rms.size.toLong() * ALIGNMENT_HOP_MS
        val coveredEnoughForRejection = candidate.reachedEndOfStream ||
            decodedCandidateMs >= MIN_CANDIDATE_COVERAGE_FOR_REJECT_MS ||
            (expectedCandidateDurationMs != null && expectedCandidateDurationMs > 0L &&
                decodedCandidateMs >= (expectedCandidateDurationMs * 3L) / 4L)

        val rejected = !confirmed && coveredEnoughForRejection && (
            bestCombined < MULTIBAND_REJECT_COMBINED ||
                bestOnset < REJECT_CORRELATION ||
                bestSpectral < MULTIBAND_REJECT_SPECTRAL
            )

        return BeatMatchResult(
            correlation = bestCombined,
            peakMargin = margin,
            bestOffsetMs = offsetMs,
            isConfirmedSameRecording = confirmed,
            isRejectedDifferentBeat = rejected,
            spectralCorrelation = bestSpectral,
        )
    }

    suspend fun verifyStreamAgainstPreview(
        http: OkHttpClient,
        cacheDir: File,
        previewUrl: String,
        candidateUrl: String,
        candidateHeaders: Map<String, String> = emptyMap(),
        candidateBitrateBps: Int = 160_000,
        candidateCacheKey: String = "",
        candidateSeconds: Int = DEFAULT_CANDIDATE_SECONDS,
        expectedCandidateDurationMs: Long? = null,
        isLosslessCandidate: Boolean = false,
        isUnmeteredNetwork: Boolean = true,
        timeoutMs: Long = if (isLosslessCandidate) LOSSLESS_TIMEOUT_MS else DEFAULT_TIMEOUT_MS,
    ): BeatMatchResult? = withContext(Dispatchers.IO) {
        if (previewUrl.isBlank() || candidateUrl.isBlank()) return@withContext null
        withTimeoutOrNull(timeoutMs) {
            try {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val reader = AudioEnvelopeReader(http, cacheDir)
                val refKey = envelopeCacheKey(previewUrl)
                val refFp = fingerprintCache[refKey] ?: run {
                    reader.readFingerprint(
                        url = previewUrl,
                        headers = emptyMap(),
                        bitrate = 128_000,
                        seconds = 30,
                        maxBytesCap = 1_500_000L,
                    ).also { if (!it.isEmpty) fingerprintCache[refKey] = it }
                }
                if (refFp.isEmpty) return@withTimeoutOrNull null

                val candKey = envelopeCacheKey(candidateUrl, candidateCacheKey)
                val effectiveBitrate = candidateBitrateBps.coerceIn(64_000, 6_000_000)
                val maxBytes = when {
                    isLosslessCandidate && isUnmeteredNetwork -> MAX_LOSSLESS_CANDIDATE_BYTES
                    isLosslessCandidate -> 10_000_000L
                    else -> MAX_LOSSY_CANDIDATE_BYTES
                }
                val candFp = fingerprintCache[candKey] ?: run {
                    reader.readFingerprint(
                        url = candidateUrl,
                        headers = candidateHeaders,
                        bitrate = effectiveBitrate,
                        seconds = candidateSeconds.coerceIn(45, 180),
                        maxBytesCap = maxBytes,
                    ).also { if (!it.isEmpty) fingerprintCache[candKey] = it }
                }
                if (candFp.isEmpty) return@withTimeoutOrNull null
                computeMultiBandMatchConfidence(
                    reference = refFp,
                    candidate = candFp,
                    expectedCandidateDurationMs = expectedCandidateDurationMs,
                )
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
