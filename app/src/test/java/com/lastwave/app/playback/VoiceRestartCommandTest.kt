package com.lastwave.app.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRestartCommandTest {

    @Test
    fun `grok go back to the beginning phrases restart the current song`() {
        val phrases = listOf(
            "go back to the beginning of the song",
            "Go back to the beginning of the song.",
            "go back to the beginning of this song",
            "go back to the beginning of the track",
            "go back to the beginning",
            "go back to beginning",
            "go to the beginning of the song",
            "go to the start of the song",
            "back to the beginning",
            "back to the beginning of the song",
            "take me back to the beginning of the song",
            "take it back to the start",
            "jump to the beginning of the song",
            "beginning of the song",
            "the very beginning of this track",
            "start of the song",
            "restart the song from the beginning",
            "start the song from the beginning",
            "start the song over",
            "start over",
            "play it from the beginning",
            "play the song from the beginning",
            "play the song again from the start",
            "play from the beginning",
            "play it again",
            "replay this song",
            "rewind to the beginning of the song",
        )
        phrases.forEach { phrase ->
            assertTrue("expected restart: $phrase", VoicePlaybackCommandPolicy.isRestartCommand(phrase))
        }
    }

    @Test
    fun `assistant prefixes and app suffixes are tolerated`() {
        val phrases = listOf(
            "Hey Grok, go back to the beginning of the song",
            "Can you go back to the beginning of the song please?",
            "Could you start the song over on Onyx Music",
            "Please restart the track on LastWave",
            "ok google, play it from the beginning on the app",
        )
        phrases.forEach { phrase ->
            assertTrue("expected restart: $phrase", VoicePlaybackCommandPolicy.isRestartCommand(phrase))
        }
    }

    @Test
    fun `normal play and non restart queries are not treated as restart`() {
        val phrases = listOf(
            "",
            "play HOMAGE FUNK",
            "put on HONEY PIE FUNK by Habazane",
            "go back",
            "start",
            "the start",
            "play the song",
            "play restart",
            "restart the weekend",
            "next song",
            "pause",
            "play the beginning song",
        )
        phrases.forEach { phrase ->
            assertFalse("must not restart: $phrase", VoicePlaybackCommandPolicy.isRestartCommand(phrase))
        }
    }
}
