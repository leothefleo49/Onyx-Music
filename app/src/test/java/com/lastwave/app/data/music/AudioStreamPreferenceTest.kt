package com.lastwave.app.data.music

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioStreamPreferenceTest {

    private fun stream(
        itag: Int,
        mime: String,
        codec: String,
        bitrate: Int,
        drc: Boolean = false,
        adaptive: Boolean = true,
    ) = YouTubeAudioStream(
        videoId = "video",
        url = "https://example.test/$itag",
        itag = itag,
        mimeType = mime,
        codec = codec,
        bitrate = bitrate,
        sampleRateHz = 48_000,
        durationMs = 252_000L,
        contentLength = 1_000L,
        isAdaptive = adaptive,
        clientProfile = "TEST",
        authScope = "anonymous",
        isDrc = drc,
    )

    @Test
    fun higherBitrateAacBeatsStandardOpus() {
        val opus = stream(251, "audio/webm", "opus", 160_000)
        val highAac = stream(258, "audio/mp4", "mp4a.40.2", 384_000)
        assertEquals(listOf(highAac, opus), listOf(opus, highAac).sortedWith(audioStreamPreference))
    }

    @Test
    fun opusWinsAtTheSameBitrate() {
        val opus = stream(251, "audio/webm", "opus", 160_000)
        val aac = stream(140, "audio/mp4", "mp4a.40.2", 160_000)
        assertEquals(listOf(opus, aac), listOf(aac, opus).sortedWith(audioStreamPreference))
    }

    @Test
    fun stableVolumeMasterBeatsHigherBitrateDrcVariant() {
        val drc = stream(251, "audio/webm", "opus", 320_000, drc = true)
        val master = stream(140, "audio/mp4", "mp4a.40.2", 128_000)
        assertEquals(listOf(master, drc), listOf(drc, master).sortedWith(audioStreamPreference))
    }

    @Test
    fun progressiveStreamDoesNotCapAdaptiveQuality() {
        val adaptive = stream(258, "audio/mp4", "mp4a.40.2", 384_000, adaptive = true)
        val progressive = stream(140, "audio/mp4", "mp4a.40.2", 128_000, adaptive = false)
        assertEquals(listOf(adaptive, progressive), listOf(progressive, adaptive).sortedWith(audioStreamPreference))
    }
}
