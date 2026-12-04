package com.lastwave.app.playback.haptics

import androidx.media3.common.C
import androidx.media3.common.Format
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Receives detected musical transients from [MusicHapticsAnalyzer]. */
interface HapticPulseListener {
    /**
     * @param leadTimeMs how long until this pulse's audio is audible. PCM reaches
     *   the sink well before the speaker plays it, so the listener delays the
     *   vibration by this amount to land on the beat.
     */
    fun onHapticPulse(
        bassEnergy: Float,
        vocalEnergy: Float,
        isKick: Boolean,
        isSharpTransient: Boolean,
        leadTimeMs: Long,
    )

    /** Seek / flush: any pulse still scheduled belongs to audio that will never play. */
    fun onAnalysisFlushed() {}

    /**
     * Every 10 ms window: the bass envelope, 0..1 against the recent peak.
     * The beat-synced background follows this.
     */
    fun onBassLevel(level: Float, leadTimeMs: Long) {}

    /**
     * Every 10 ms window: 8 logarithmic frequency bands (65 Hz .. 8.8 kHz), each
     * auto-gain normalised to 0..1, timed to when the audio becomes audible.
     * Drives the Lumn ambient edge glow, smooth edge curves, and edge EQ bars.
     */
    fun onSpectrumBands(bands: FloatArray, leadTimeMs: Long) {}
}

/**
 * Read-only PCM analyser fed straight from the player's audio sink.
 *
 * It used to be a Media3 AudioProcessor inside DefaultAudioSink, but Media3 1.2.1
 * drops custom processors whenever the sink outputs float, and LastWave always
 * hands its delegates float PCM, so the old tap never received a single sample.
 * The sink now calls [analyze] with every decoded buffer and its exact
 * presentation time, on the playback thread. The buffer is never modified.
 */
class MusicHapticsAnalyzer(
    private val pulseListener: HapticPulseListener
) {

    @Volatile
    var isAnalysisActive: Boolean = false

    // Current stream format
    private var encoding = C.ENCODING_INVALID
    private var channels = 0
    private var sampleRate = 0
    private var bytesPerFrame = 0
    private var decimation = BASE_DECIMATION

    // Biquad low-pass (kick / sub-bass, 100 Hz) in Double precision so Hi-Res 192/384 kHz never drifts
    private var lpB0 = 1.0; private var lpB1 = 0.0; private var lpB2 = 0.0
    private var lpA1 = 0.0; private var lpA2 = 0.0
    private var lpX1 = 0.0; private var lpX2 = 0.0
    private var lpY1 = 0.0; private var lpY2 = 0.0

    // Biquad band-pass (vocals / snare texture, 1.1 kHz, Q 0.85)
    private var bpB0 = 1.0; private var bpB1 = 0.0; private var bpB2 = 0.0
    private var bpA1 = 0.0; private var bpA2 = 0.0
    private var bpX1 = 0.0; private var bpX2 = 0.0
    private var bpY1 = 0.0; private var bpY2 = 0.0

    // Envelopes
    private var fastBassEnv = 0f
    private var slowBassEnv = 0.01f
    private var fastVocalEnv = 0f
    private var slowVocalEnv = 0.01f
    // Auto-gain: slowly decaying peaks so quiet or loudness-normalised
    // tracks still drive the motor & AOD as expressively as loud masters.
    private var bassPeak = 0.05f
    private var vocalPeak = 0.05f

    // 8-band real-time logarithmic bandpass bank (65 Hz .. 8.8 kHz) for Lumn edge visualizers.
    private val bandB0 = DoubleArray(SPECTRUM_BANDS)
    private val bandB2 = DoubleArray(SPECTRUM_BANDS)
    private val bandA1 = DoubleArray(SPECTRUM_BANDS)
    private val bandA2 = DoubleArray(SPECTRUM_BANDS)
    private val bandX1 = DoubleArray(SPECTRUM_BANDS)
    private val bandX2 = DoubleArray(SPECTRUM_BANDS)
    private val bandY1 = DoubleArray(SPECTRUM_BANDS)
    private val bandY2 = DoubleArray(SPECTRUM_BANDS)
    private val bandAccum = DoubleArray(SPECTRUM_BANDS)
    private val bandEnv = FloatArray(SPECTRUM_BANDS)
    private val bandPeak = FloatArray(SPECTRUM_BANDS) { 0.04f }
    private val bandOut = FloatArray(SPECTRUM_BANDS)
    private var bandMaxActive = SPECTRUM_BANDS

    private var analysisWindowFrames = 480
    private var windowCount = 0
    private var windowBassAccum = 0.0
    private var windowVocalAccum = 0.0
    private var framesSinceBassTrigger = COUNTER_CAP
    private var framesSinceAnyTrigger = COUNTER_CAP
    private var minBassIntervalFrames = 5280
    private var minAnyIntervalFrames = 3840

    /**
     * @param presentationTimeUs media time of the buffer's first frame.
     * @param positionUs the sink's currently audible media position, or
     *   [Long.MIN_VALUE] when the clock has not started yet.
     */
    fun analyze(
        buffer: ByteBuffer,
        format: Format?,
        presentationTimeUs: Long,
        positionUs: () -> Long,
        playbackSpeed: () -> Float,
    ) {
        if (!isAnalysisActive || format == null || !buffer.hasRemaining()) return
        if (!ensureFormat(format)) return

        val byteOrder = when (encoding) {
            C.ENCODING_PCM_16BIT_BIG_ENDIAN,
            C.ENCODING_PCM_24BIT_BIG_ENDIAN,
            C.ENCODING_PCM_32BIT_BIG_ENDIAN -> ByteOrder.BIG_ENDIAN
            else -> ByteOrder.LITTLE_ENDIAN
        }
        val data = buffer.duplicate().order(byteOrder)
        var frameIndex = 0L
        val dec = decimation
        while (data.remaining() >= bytesPerFrame) {
            // Adaptive decimation (averaging dec frames keeps effective analysis rate ~22–48 kHz
            // even on 192/384 kHz Hi-Res & DSD streams and prevents Nyquist aliasing).
            var acc = 0.0
            var read = 0
            while (read < dec && data.remaining() >= bytesPerFrame) {
                acc += readMonoFrame(data).toDouble()
                read++
            }
            if (read == 0) break
            val mono = acc / read
            frameIndex += read

            val rawLpY = lpB0 * mono + lpB1 * lpX1 + lpB2 * lpX2 - lpA1 * lpY1 - lpA2 * lpY2
            val lpY = if (rawLpY.isFinite()) rawLpY else 0.0
            lpX2 = lpX1; lpX1 = mono; lpY2 = lpY1; lpY1 = lpY

            val rawBpY = bpB0 * mono + bpB1 * bpX1 + bpB2 * bpX2 - bpA1 * bpY1 - bpA2 * bpY2
            val bpY = if (rawBpY.isFinite()) rawBpY else 0.0
            bpX2 = bpX1; bpX1 = mono; bpY2 = bpY1; bpY1 = bpY

            for (b in 0 until bandMaxActive) {
                val rawY = bandB0[b] * mono + bandB2[b] * bandX2[b] - bandA1[b] * bandY1[b] - bandA2[b] * bandY2[b]
                val y = if (rawY.isFinite()) rawY else 0.0
                bandX2[b] = bandX1[b]; bandX1[b] = mono
                bandY2[b] = bandY1[b]; bandY1[b] = y
                bandAccum[b] += y * y
            }

            windowBassAccum += lpY * lpY
            windowVocalAccum += bpY * bpY
            windowCount += read
            framesSinceBassTrigger += read
            framesSinceAnyTrigger += read

            if (windowCount >= analysisWindowFrames) {
                val samples = (windowCount / dec).coerceAtLeast(1)
                val bassRms = sqrt((windowBassAccum / samples).coerceAtLeast(0.0)).toFloat().let { if (it.isFinite()) it else 0f }
                val vocalRms = sqrt((windowVocalAccum / samples).coerceAtLeast(0.0)).toFloat().let { if (it.isFinite()) it else 0f }
                windowBassAccum = 0.0
                windowVocalAccum = 0.0
                for (b in 0 until SPECTRUM_BANDS) {
                    val rms = if (b < bandMaxActive) {
                        sqrt((bandAccum[b] / samples).coerceAtLeast(0.0)).toFloat().let { if (it.isFinite()) it else 0f }
                    } else 0f
                    bandAccum[b] = 0.0
                    val prev = bandEnv[b]
                    val next = if (rms > prev) prev * 0.35f + rms * 0.65f else prev * 0.78f + rms * 0.22f
                    bandEnv[b] = if (next.isFinite()) next else 0f
                    bandPeak[b] = max(bandEnv[b], bandPeak[b] * BAND_PEAK_DECAY).coerceAtLeast(MIN_PEAK)
                    bandOut[b] = if (bandEnv[b] > SPECTRUM_NOISE_FLOOR) {
                        (bandEnv[b] / bandPeak[b]).coerceIn(0f, 1f)
                    } else 0f
                }
                windowCount = 0
                evaluate(
                    bassRms = bassRms,
                    vocalRms = vocalRms,
                    hapticLead = { leadTimeMs(presentationTimeUs, frameIndex, positionUs, playbackSpeed, clampOutOfRange = false) },
                    visualLead = { leadTimeMs(presentationTimeUs, frameIndex, positionUs, playbackSpeed, clampOutOfRange = true) },
                )
            }
        }
    }

    fun flush() {
        resetState()
        // Only the bound player's analyser may drop the shared pulse queue.
        if (isAnalysisActive) pulseListener.onAnalysisFlushed()
    }

    fun reset() {
        resetState()
        encoding = C.ENCODING_INVALID
        // Only the bound player's analyser may drop the shared pulse queue.
        if (isAnalysisActive) pulseListener.onAnalysisFlushed()
    }

    private fun ensureFormat(format: Format): Boolean {
        val enc = format.pcmEncoding
        val ch = format.channelCount
        val sr = format.sampleRate
        if (enc == encoding && ch == channels && sr == sampleRate) return bytesPerFrame > 0
        encoding = enc
        channels = ch
        sampleRate = sr
        val bytesPerSample = when (enc) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 2
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
        if (bytesPerSample == 0 || ch <= 0 || sr < 8000) {
            bytesPerFrame = 0
            return false
        }
        bytesPerFrame = bytesPerSample * ch
        // Keep decimated filter rate around ~22-48 kHz for crisp low-frequency precision across 44.1-384 kHz.
        decimation = (sr / 48_000).coerceAtLeast(BASE_DECIMATION).coerceAtMost(16)
        analysisWindowFrames = (sr * 0.010f).toInt().coerceAtLeast(128)
        minBassIntervalFrames = (sr * BASS_COOLDOWN_S).toInt()
        minAnyIntervalFrames = (sr * ANY_COOLDOWN_S).toInt()
        computeCoefficients(sr.toDouble() / decimation.toDouble())
        resetState()
        return true
    }

    private fun readMonoFrame(data: ByteBuffer): Float {
        var sum = 0f
        when (encoding) {
            C.ENCODING_PCM_FLOAT -> repeat(channels) {
                val s = data.getFloat()
                if (s.isFinite()) sum += s.coerceIn(-1f, 1f)
            }
            C.ENCODING_PCM_8BIT -> repeat(channels) {
                sum += ((data.get().toInt() and 0xFF) - 128) / 128f
            }
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> repeat(channels) {
                sum += data.getShort() / 32768f
            }
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> repeat(channels) {
                sum += data.getInt() / 2147483648f
            }
            C.ENCODING_PCM_24BIT -> repeat(channels) {
                val b0 = data.get().toInt() and 0xFF
                val b1 = data.get().toInt() and 0xFF
                val b2 = data.get().toInt()
                sum += ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
            }
            C.ENCODING_PCM_24BIT_BIG_ENDIAN -> repeat(channels) {
                val b2 = data.get().toInt()
                val b1 = data.get().toInt() and 0xFF
                val b0 = data.get().toInt() and 0xFF
                sum += ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
            }
        }
        val avg = sum / channels
        return if (avg.isFinite()) avg.coerceIn(-1f, 1f) else 0f
    }

    private fun leadTimeMs(
        presentationTimeUs: Long,
        frameIndex: Long,
        positionUs: () -> Long,
        playbackSpeed: () -> Float,
        clampOutOfRange: Boolean,
    ): Long? {
        val nowUs = runCatching { positionUs() }.getOrDefault(Long.MIN_VALUE)
        if (nowUs == Long.MIN_VALUE || presentationTimeUs == C.TIME_UNSET) {
            // For visual AOD/edge-glow, emit with minimal fallback latency rather than going dark
            // when a sink clock hasn't reported yet.
            return if (clampOutOfRange) 80L else null
        }
        // The onset is detected at the END of the analysis window it fell in
        // (after the fast envelope has risen), so stamp the pulse at the start
        // of that window: about 10 ms earlier, where the beat actually begins.
        val onsetFrame = frameIndex - analysisWindowFrames
        val pulseUs = presentationTimeUs + onsetFrame * 1_000_000L / sampleRate
        val speed = runCatching { playbackSpeed() }.getOrDefault(1f).coerceIn(0.25f, 4f)
        val leadMs = ((pulseUs - nowUs) / 1000f / speed).toLong()
        return when {
            leadMs in 0..MAX_LEAD_MS -> leadMs
            leadMs in -MAX_LATE_MS until 0 -> 0L
            clampOutOfRange -> {
                // Bluetooth deep buffers (6s), slowed playback (0.5x), or gapless/USB clock skew
                // used to drop 100% of AOD frames here. Clamp sensibly instead of killing AOD.
                if (leadMs in (MAX_LEAD_MS + 1)..(MAX_LEAD_MS + 4_000L)) MAX_LEAD_MS else 60L
            }
            else -> null
        }
    }

    private inline fun evaluate(
        bassRms: Float,
        vocalRms: Float,
        hapticLead: () -> Long?,
        visualLead: () -> Long?,
    ) {
        fastBassEnv = if (bassRms > fastBassEnv) fastBassEnv * 0.45f + bassRms * 0.55f
        else fastBassEnv * 0.85f + bassRms * 0.15f
        slowBassEnv = slowBassEnv * 0.96f + bassRms * 0.04f
        fastVocalEnv = if (vocalRms > fastVocalEnv) fastVocalEnv * 0.50f + vocalRms * 0.50f
        else fastVocalEnv * 0.88f + vocalRms * 0.12f
        slowVocalEnv = slowVocalEnv * 0.95f + vocalRms * 0.05f

        // Cap the cooldown counters so hours of silence can never overflow them.
        framesSinceBassTrigger = min(framesSinceBassTrigger, COUNTER_CAP)
        framesSinceAnyTrigger = min(framesSinceAnyTrigger, COUNTER_CAP)

        bassPeak = max(fastBassEnv, bassPeak * PEAK_DECAY).coerceAtLeast(MIN_PEAK)
        vocalPeak = max(fastVocalEnv, vocalPeak * PEAK_DECAY).coerceAtLeast(MIN_PEAK)

        val normBass = (fastBassEnv / bassPeak).coerceIn(0f, 1f)
        val normVocal = (fastVocalEnv / vocalPeak).coerceIn(0f, 1f)
        val bassRatio = fastBassEnv / max(slowBassEnv, 0.004f)
        // Blend bass + vocal/mid + full-spectrum energy so acoustic, classical, piano, vocal,
        // folk, and quiet tracks animate AOD expressively instead of dropping to 0f.
        var specSum = 0f
        for (b in 0 until SPECTRUM_BANDS) specSum += bandOut[b]
        val specAvg = specSum / SPECTRUM_BANDS
        val hasMusicalSignal = fastBassEnv > VISUAL_NOISE_FLOOR ||
            fastVocalEnv > VISUAL_NOISE_FLOOR ||
            specAvg > 0.04f
        val visualPulse = if (hasMusicalSignal) {
            max(normBass, max(normVocal * 0.86f, specAvg * 0.90f)).coerceIn(0f, 1f)
        } else 0f

        visualLead()?.let { leadMs ->
            pulseListener.onBassLevel(visualPulse, leadMs)
            pulseListener.onSpectrumBands(bandOut.copyOf(), leadMs)
        }
        val vocalRatio = fastVocalEnv / max(slowVocalEnv, 0.004f)

        // Relative (gain-independent) onset tests plus a small absolute floor
        // so silence and hiss never trigger.
        val isKick = framesSinceBassTrigger >= minBassIntervalFrames &&
            fastBassEnv > 0.006f && bassRatio > 1.30f && normBass > 0.45f
        val isAccent = framesSinceAnyTrigger >= minAnyIntervalFrames &&
            fastVocalEnv > 0.005f && vocalRatio > 1.28f && normVocal > 0.45f

        if (!isKick && !isAccent) return
        framesSinceAnyTrigger = 0
        if (isKick) framesSinceBassTrigger = 0
        val leadTimeMs = hapticLead() ?: return
        pulseListener.onHapticPulse(
            bassEnergy = if (isKick) max(normBass, 0.55f) else normBass,
            vocalEnergy = normVocal,
            isKick = isKick,
            isSharpTransient = isKick && bassRatio > 1.55f,
            leadTimeMs = leadTimeMs,
        )
    }

    private fun computeCoefficients(rate: Double) {
        val fcLp = 100.0.coerceAtMost(rate * 0.45)
        val w0Lp = 2.0 * PI * fcLp / rate
        val cosLp = cos(w0Lp)
        val alphaLp = sin(w0Lp) / (2.0 * 0.7071)
        val a0Lp = 1.0 + alphaLp
        lpB0 = ((1.0 - cosLp) * 0.5) / a0Lp
        lpB1 = (1.0 - cosLp) / a0Lp
        lpB2 = lpB0
        lpA1 = (-2.0 * cosLp) / a0Lp
        lpA2 = (1.0 - alphaLp) / a0Lp

        val fcBp = 1100.0.coerceAtMost(rate * 0.45)
        val w0Bp = 2.0 * PI * fcBp / rate
        val cosBp = cos(w0Bp)
        val alphaBp = sin(w0Bp) / (2.0 * 0.85)
        val a0Bp = 1.0 + alphaBp
        bpB0 = alphaBp / a0Bp
        bpB1 = 0.0
        bpB2 = -alphaBp / a0Bp
        bpA1 = (-2.0 * cosBp) / a0Bp
        bpA2 = (1.0 - alphaBp) / a0Bp

        val nyquistLimit = rate * 0.44
        var active = 0
        for (b in 0 until SPECTRUM_BANDS) {
            val fc = BAND_CENTERS_HZ[b].toDouble()
            if (fc >= nyquistLimit) break
            active = b + 1
            val w0 = 2.0 * PI * fc / rate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * BAND_Q[b].toDouble())
            val a0 = 1.0 + alpha
            bandB0[b] = alpha / a0
            bandB2[b] = -alpha / a0
            bandA1[b] = (-2.0 * cosW) / a0
            bandA2[b] = (1.0 - alpha) / a0
        }
        bandMaxActive = active.coerceAtLeast(1)
    }

    private fun resetState() {
        lpX1 = 0.0; lpX2 = 0.0; lpY1 = 0.0; lpY2 = 0.0
        bpX1 = 0.0; bpX2 = 0.0; bpY1 = 0.0; bpY2 = 0.0
        bandX1.fill(0.0); bandX2.fill(0.0); bandY1.fill(0.0); bandY2.fill(0.0)
        bandAccum.fill(0.0); bandEnv.fill(0f); bandOut.fill(0f)
        // Reset adaptive peaks gently on track/seek/format change so quiet songs following
        // loud masters react immediately instead of staying flat for 25 seconds.
        bassPeak = 0.05f
        vocalPeak = 0.05f
        bandPeak.fill(0.04f)
        fastBassEnv = 0f; slowBassEnv = 0.01f
        fastVocalEnv = 0f; slowVocalEnv = 0.01f
        windowBassAccum = 0.0; windowVocalAccum = 0.0; windowCount = 0
        framesSinceBassTrigger = COUNTER_CAP
        framesSinceAnyTrigger = COUNTER_CAP
    }

    private companion object {
        const val BASE_DECIMATION = 2
        const val SPECTRUM_BANDS = 8
        val BAND_CENTERS_HZ = floatArrayOf(65f, 140f, 290f, 620f, 1250f, 2500f, 4900f, 8800f)
        val BAND_Q = floatArrayOf(1.2f, 1.4f, 1.5f, 1.6f, 1.6f, 1.7f, 1.8f, 1.8f)
        const val BAND_PEAK_DECAY = 0.9935f
        // Covers 6s Bluetooth deep buffers, 8x speed-headroom AudioTracks, and slowed playback.
        const val MAX_LEAD_MS = 10_000L
        /** A pulse this late still lands within the motor's own spin-up time. */
        const val MAX_LATE_MS = 50L
        const val VISUAL_NOISE_FLOOR = 0.0012f
        const val SPECTRUM_NOISE_FLOOR = 0.0008f
        const val BASS_COOLDOWN_S = 0.110f
        const val ANY_COOLDOWN_S = 0.080f
        const val PEAK_DECAY = 0.9945f
        const val MIN_PEAK = 0.006f
        const val COUNTER_CAP = 1 shl 28
    }
}
