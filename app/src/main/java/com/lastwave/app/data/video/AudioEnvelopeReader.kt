package com.lastwave.app.data.video

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.lastwave.app.data.download.YOUTUBE_RANGE_BYTES
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.PI
import kotlin.math.sqrt

private const val CODEC_TIMEOUT_US = 10_000L

/**
 * Codec- and loudness-invariant multi-band audio fingerprint (50ms hop):
 * - [rms]: broadband RMS envelope (used for positive log-energy onset derivative)
 * - [lowBand]: normalized log-ratio of < 200 Hz sub/bass contour
 * - [lowMidBand]: normalized log-ratio of 200–850 Hz warmth/harmony/snare contour
 * - [vocalBand]: normalized log-ratio of 850–3200 Hz lead vocal/melodic presence contour
 * - [reachedEndOfStream]: true when the full stream was covered (or decoded to EOS)
 */
internal class AudioFingerprint(
    val rms: FloatArray,
    val lowBand: FloatArray,
    val lowMidBand: FloatArray,
    val vocalBand: FloatArray,
    val reachedEndOfStream: Boolean,
) {
    val isEmpty: Boolean get() = rms.isEmpty()
}

/** Downloads the start of an audio stream and reduces it to a loudness/spectral envelope. */
internal class AudioEnvelopeReader(
    private val http: OkHttpClient,
    private val cacheDir: File,
) {
    suspend fun read(
        url: String,
        headers: Map<String, String>,
        bitrate: Int,
        seconds: Int,
        maxBytesCap: Long = DEFAULT_MAX_BYTES_CAP,
    ): FloatArray = readFingerprint(url, headers, bitrate, seconds, maxBytesCap).rms

    suspend fun readFingerprint(
        url: String,
        headers: Map<String, String>,
        bitrate: Int,
        seconds: Int,
        maxBytesCap: Long = DEFAULT_MAX_BYTES_CAP,
    ): AudioFingerprint {
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val file = File.createTempFile("sync_align", ".audio", cacheDir)
        try {
            val targetBytes = (bitrate.toLong() * seconds / 8L).coerceIn(MIN_DOWNLOAD_BYTES, maxBytesCap)
            val downloadedCompleteFile = download(url, headers, maxBytes = targetBytes, file)
            return decodeFingerprint(file, seconds, downloadedCompleteFile)
        } finally {
            file.delete()
        }
    }

    /** Fetches bounded ranges, as the player does: googlevideo throttles or 403s open-ended
     *  ones and ranges over 512 KB. Also tolerates HTTP 200 (common on small iTunes/Spotify/Deezer
     *  30-second preview clips) by strictly capping bytes copied to [maxBytes].
     *  @return true if the remote server reached end-of-resource before hitting [maxBytes]. */
    private suspend fun download(url: String, headers: Map<String, String>, maxBytes: Long, file: File): Boolean {
        var reachedRemoteEof = false
        file.outputStream().use { output ->
            var position = 0L
            val buffer = ByteArray(16 * 1024)
            while (position < maxBytes) {
                currentCoroutineContext().ensureActive()
                val end = minOf(position + YOUTUBE_RANGE_BYTES, maxBytes) - 1
                val request = Request.Builder()
                    .url(url)
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=$position-$end")
                    .apply { headers.forEach { (name, value) -> header(name, value) } }
                    .build()
                var doneAfterResponse = false
                val received = http.newCall(request).execute().use { response ->
                    if (response.code == 416) {
                        reachedRemoteEof = true
                        return reachedRemoteEof
                    }
                    if (response.code != 206 && response.code != 200) {
                        throw IOException("Audio download failed with HTTP ${response.code}")
                    }
                    // HTTP 200 ignores Range and streams from byte 0: copy up to maxBytes once and stop.
                    val remainingCap = if (response.code == 200) {
                        doneAfterResponse = true
                        val cl = response.body?.contentLength() ?: -1L
                        if (cl in 1..maxBytes) reachedRemoteEof = true
                        maxBytes
                    } else {
                        val contentRangeTotal = parseContentRangeTotal(response.header("Content-Range"))
                        if (contentRangeTotal != null && end + 1 >= contentRangeTotal) {
                            doneAfterResponse = true
                            reachedRemoteEof = true
                        }
                        maxBytes - position
                    }
                    val bodyStream = response.body?.byteStream() ?: return@use 0L
                    var copied = 0L
                    while (copied < remainingCap) {
                        currentCoroutineContext().ensureActive()
                        val toRead = minOf(buffer.size.toLong(), remainingCap - copied).toInt()
                        val n = bodyStream.read(buffer, 0, toRead)
                        if (n <= 0) {
                            if (copied < remainingCap) reachedRemoteEof = true
                            if (copied < (end - position + 1)) doneAfterResponse = true
                            break
                        }
                        output.write(buffer, 0, n)
                        copied += n
                    }
                    copied
                }
                if (received <= 0L) {
                    reachedRemoteEof = true
                    return reachedRemoteEof
                }
                position += received
                if (doneAfterResponse) return reachedRemoteEof
            }
        }
        return reachedRemoteEof
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    private companion object {
        private const val MIN_DOWNLOAD_BYTES = 128L * 1024L
        private const val DEFAULT_MAX_BYTES_CAP = 6L * 1024L * 1024L
    }

    private suspend fun decodeFingerprint(
        file: File,
        seconds: Int,
        downloadedCompleteFile: Boolean,
    ): AudioFingerprint {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio track to align")
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            // Request 16-bit PCM up front so 24-bit FLAC decoders don't default to float unless needed;
            // drain() still supports 16-bit, 24-bit packed, 32-bit, and float outputs safely.
            runCatching { format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) }
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            return drain(extractor, decoder, format, seconds, downloadedCompleteFile)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    private fun lowPassAlpha(cutoffHz: Double, sampleRate: Int): Double {
        if (sampleRate <= 0) return 0.1
        val dt = 1.0 / sampleRate.toDouble()
        val rc = 1.0 / (2.0 * PI * cutoffHz)
        return (dt / (rc + dt)).coerceIn(0.0005, 0.999)
    }

    private fun readPcmSample(buf: ByteBuffer, pcmEncoding: Int): Double = when (pcmEncoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> buf.float.toDouble().coerceIn(-1.0, 1.0)
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
            val b0 = buf.get().toInt() and 0xFF
            val b1 = buf.get().toInt() and 0xFF
            val b2 = buf.get().toInt() // sign-extended MSB
            (((b2 shl 16) or (b1 shl 8) or b0) / 8_388_608.0).coerceIn(-1.0, 1.0)
        }
        AudioFormat.ENCODING_PCM_32BIT -> (buf.int / 2_147_483_648.0).coerceIn(-1.0, 1.0)
        else -> buf.short / 32_768.0
    }

    private fun bytesPerPcmSample(pcmEncoding: Int): Int = when (pcmEncoding) {
        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        else -> 2
    }

    private suspend fun drain(
        extractor: MediaExtractor,
        decoder: MediaCodec,
        inputFormat: MediaFormat,
        seconds: Int,
        downloadedCompleteFile: Boolean,
    ): AudioFingerprint {
        val maxHops = (seconds * 1_000 / ALIGNMENT_HOP_MS).coerceAtLeast(1)
        val rmsHops = ArrayList<Float>(maxHops)
        val lowHops = ArrayList<Float>(maxHops)
        val lowMidHops = ArrayList<Float>(maxHops)
        val vocalHops = ArrayList<Float>(maxHops)

        var sampleRate = runCatching { inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(44_100)
        var channels = runCatching { inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(2).coerceAtLeast(1)
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

        var alpha200 = lowPassAlpha(200.0, sampleRate)
        var alpha850 = lowPassAlpha(850.0, sampleRate)
        var alpha3200 = lowPassAlpha(3_200.0, sampleRate)
        var lp200 = 0.0
        var lp850 = 0.0
        var lp3200 = 0.0

        var sumSqTotal = 0.0
        var sumSqLow = 0.0
        var sumSqLowMid = 0.0
        var sumSqVocal = 0.0
        var framesInHop = 0

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var hitOutputEos = false

        while (rmsHops.size < maxHops) {
            currentCoroutineContext().ensureActive()
            if (!inputDone) {
                val inputIndex = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inputIndex >= 0) {
                    // A cut-off download can fail the last read; treat that as the end of the audio.
                    val size = runCatching { extractor.readSampleData(decoder.getInputBuffer(inputIndex)!!, 0) }
                        .getOrDefault(-1)
                    if (size < 0) {
                        decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            val outputIndex = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val outFmt = decoder.outputFormat
                sampleRate = runCatching { outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(sampleRate)
                channels = runCatching { outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(channels).coerceAtLeast(1)
                pcmEncoding = if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else {
                    AudioFormat.ENCODING_PCM_16BIT
                }
                alpha200 = lowPassAlpha(200.0, sampleRate)
                alpha850 = lowPassAlpha(850.0, sampleRate)
                alpha3200 = lowPassAlpha(3_200.0, sampleRate)
            } else if (outputIndex >= 0) {
                val framesPerHop = (sampleRate * ALIGNMENT_HOP_MS / 1_000).coerceAtLeast(1)
                val outBuf = decoder.getOutputBuffer(outputIndex)
                if (outBuf != null && info.size > 0) {
                    val view = outBuf.duplicate().apply {
                        position(info.offset)
                        limit((info.offset + info.size).coerceAtMost(capacity()))
                        order(ByteOrder.nativeOrder())
                    }
                    val frameBytes = bytesPerPcmSample(pcmEncoding) * channels
                    while (view.remaining() >= frameBytes && rmsHops.size < maxHops) {
                        var mono = 0.0
                        for (c in 0 until channels) {
                            mono += readPcmSample(view, pcmEncoding)
                        }
                        mono /= channels

                        lp200 += alpha200 * (mono - lp200)
                        lp850 += alpha850 * (mono - lp850)
                        lp3200 += alpha3200 * (mono - lp3200)

                        val bLow = lp200
                        val bLowMid = lp850 - lp200
                        val bVocal = lp3200 - lp850

                        sumSqTotal += mono * mono
                        sumSqLow += bLow * bLow
                        sumSqLowMid += bLowMid * bLowMid
                        sumSqVocal += bVocal * bVocal

                        if (++framesInHop >= framesPerHop) {
                            val totalRms = sqrt(sumSqTotal / framesInHop)
                            val denom = totalRms + 1e-4
                            val lowRms = sqrt(sumSqLow / framesInHop)
                            val lowMidRms = sqrt(sumSqLowMid / framesInHop)
                            val vocalRms = sqrt(sumSqVocal / framesInHop)

                            rmsHops += totalRms.toFloat()
                            lowHops += ln(1e-3 + lowRms / denom).toFloat()
                            lowMidHops += ln(1e-3 + lowMidRms / denom).toFloat()
                            vocalHops += ln(1e-3 + vocalRms / denom).toFloat()

                            sumSqTotal = 0.0
                            sumSqLow = 0.0
                            sumSqLowMid = 0.0
                            sumSqVocal = 0.0
                            framesInHop = 0
                        }
                    }
                }
                decoder.releaseOutputBuffer(outputIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    hitOutputEos = true
                    break
                }
            }
        }
        return AudioFingerprint(
            rms = rmsHops.toFloatArray(),
            lowBand = lowHops.toFloatArray(),
            lowMidBand = lowMidHops.toFloatArray(),
            vocalBand = vocalHops.toFloatArray(),
            reachedEndOfStream = downloadedCompleteFile && hitOutputEos,
        )
    }
}
