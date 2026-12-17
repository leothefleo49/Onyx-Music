package com.lastwave.app.playback

import java.util.Locale

/**
 * Recognizes natural-language voice commands that mean "restart the current
 * song from 0:00". Grok / Assistant / Android Auto forward these through
 * MediaSession.onPlayFromSearch; without normalization they used to fall into
 * YouTube search and start some unrelated track instead of seeking back.
 */
internal object VoicePlaybackCommandPolicy {
    private val FILLER_PREFIXES = listOf(
        "hey grok", "ok grok", "grok", "hey google", "ok google", "hey onyx", "ok onyx",
        "hey onyx music", "hey lastwave", "please", "can you", "could you", "would you",
        "will you", "i want you to", "i want to", "i would like you to", "i would like to",
        "i'd like you to", "i'd like to", "let's", "lets", "now",
    )
    private val APP_SUFFIXES = listOf(
        "on onyx music", "on onyx", "in onyx music", "in onyx", "on lastwave", "in lastwave",
        "on the onyx app", "on the app", "in the app", "on onyx music app",
    )
    private const val PLACE = "(?:the )?(?:very )?(?:beginning|start|top)"
    private const val SONG = "(?:the |this )?(?:song|track|music|it)"
    private val RESTART_PATTERNS = listOf(
        // "go back to the beginning of the song", "take me back to the start",
        // "back to the beginning", "go to start of track", "jump to the beginning"
        Regex("^(?:(?:go|take (?:me|it|us)|put (?:it|me)|jump|skip|seek|move) )?(?:back )?to $PLACE(?: of $SONG)?$"),
        // "beginning of the song", "the very start of this track"
        // ("start" alone is ambiguous, so require "start of <song>" there.)
        Regex("^(?:the )?(?:very )?(?:(?:beginning|top)(?: of $SONG)?|start of $SONG)$"),
        // "start over", "start the song over", "play it from the beginning",
        // "play the song again from the start", "begin the track from the beginning"
        Regex("^(?:start|play|begin) (?:it |$SONG )?(?:over|again|(?:again )?from $PLACE(?: of $SONG)?)$"),
        // "restart", "restart the song", "replay this track from the beginning"
        Regex("^(?:restart|replay)(?: $SONG)?(?: from $PLACE(?: of $SONG)?)?$"),
        // "rewind", "rewind the song", "rewind back to the beginning"
        Regex("^rewind(?: $SONG)?(?: (?:back )?to $PLACE(?: of $SONG)?)?$"),
        // "play it again", "play the song again from the beginning"
        Regex("^play (?:it |$SONG )?again(?: from $PLACE(?: of $SONG)?)?$"),
    )

    fun isRestartCommand(rawQuery: String?): Boolean {
        val canonical = canonicalize(rawQuery) ?: return false
        return RESTART_PATTERNS.any { it.matches(canonical) }
    }

    internal fun canonicalize(rawQuery: String?): String? {
        var text = rawQuery?.trim().orEmpty().lowercase(Locale.ROOT)
        if (text.isBlank()) return null
        text = text.replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        if (text.isBlank()) return null
        var changed = true
        while (changed) {
            changed = false
            for (suffix in APP_SUFFIXES) {
                if (text == suffix) return null
                if (text.endsWith(" $suffix")) {
                    text = text.removeSuffix(" $suffix").trim()
                    changed = true
                }
            }
            for (prefix in FILLER_PREFIXES) {
                if (text == prefix) return null
                if (text.startsWith("$prefix ")) {
                    text = text.removePrefix("$prefix ").trim()
                    changed = true
                }
            }
            if (text.endsWith(" please")) {
                text = text.removeSuffix(" please").trim()
                changed = true
            }
        }
        return text.takeIf { it.isNotBlank() }
    }
}
