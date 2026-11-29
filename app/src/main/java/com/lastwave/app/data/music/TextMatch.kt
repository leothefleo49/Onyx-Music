package com.lastwave.app.data.music

import java.text.Normalizer
import java.util.Locale

/**
 * Script-agnostic title/artist matching used by InnerTube search, radio
 * seeds, playlist pinning, and stream resolution.
 */
internal object TextMatch {
    private val NON_WORD = Regex("[^\\p{L}\\p{N}\\p{M}]+")
    private val MULTI_SPACE = Regex("\\s+")
    private val COMPOUND_VARIANTS = listOf(
        Regex("\\blo[\\s\\-_]+fi\\b") to "lofi",
        Regex("\\b8[\\s\\-_]+bit\\b") to "8bit",
        Regex("\\bmusic[\\s\\-_]+box\\b") to "musicbox",
        Regex("\\bbossa[\\s\\-_]+nova\\b") to "bossanova",
        Regex("\\btype[\\s\\-_]+beats?\\b") to "typebeat",
        Regex("\\bsped[\\s\\-_]+up\\b") to "spedup",
        Regex("\\bbass[\\s\\-_]+boosted\\b") to "bassboosted",
    )

    val VARIANT_WORDS = setOf(
        "live", "remix", "remixes", "rmx", "karaoke", "cover", "covers", "instrumental",
        "slowed", "sped", "nightcore", "acoustic", "demo", "edit", "remaster", "remastered",
        "mono", "stereo", "version", "deluxe", "bonus", "mix", "extended", "radio", "clean",
        "explicit", "original", "orchestral", "unplugged", "rerecorded", "anniversary", "edition",
        "vip", "8d", "boosted", "bassboosted", "lofi", "phonk", "spedup", "reverb",
        "hardstyle", "techno", "rework", "bootleg", "flip", "mashup", "reprise",
        // Instrument, chill/sleep/relaxing, and cover/rendition markers that previously
        // slipped past variant & take checks and allowed piano/lofi covers to replace originals:
        "piano", "pianoversion", "lofiversion", "coverversion", "relaxing", "relax",
        "chill", "chillout", "sleep", "sleeping", "lullaby", "study", "studying",
        "ambient", "meditation", "beat", "beats", "typebeat",
        "guitar", "violin", "cello", "strings", "harp", "flute", "saxophone", "sax", "ukulele",
        "musicbox", "kalimba", "8bit", "synthwave", "vaporwave", "jazz", "bossanova", "bossa",
        "tribute", "rendition", "reimagined", "arrangement",
        "vivo", "acustico", "direct", "acoustique", "akustik", "canli",
        "ライブ", "カバー", "リミックス", "アコースティック", "ピアノ", "オルゴール",
        "라이브", "커버", "리믹스", "어쿠스틱", "피아노",
        "مباشر", "ريمكس",
        "लाइव", "कवर", "रीमिक्स",
        "现场", "翻唱", "混音", "钢琴",
        "лайв", "кавер", "ремикс", "пианино",
    )

    /**
     * Words that mark a *different recording* rather than packaging.
     * Asking for the studio cut must NEVER land on a piano/lofi/relaxing/cover/remix cut,
     * and asking for a remix/piano cut must NEVER land on the studio cut.
     */
    val TAKE_WORDS = setOf(
        "live", "remix", "remixes", "rmx", "karaoke", "cover", "covers", "instrumental",
        "slowed", "sped", "spedup", "nightcore", "acoustic", "demo", "extended", "unplugged",
        "rerecorded", "vip", "8d", "boosted", "bassboosted", "lofi", "reverb", "rework",
        "bootleg", "flip", "mashup", "medley", "reprise", "acapella", "acappella",
        "orchestral", "symphonic", "concert",
        "piano", "pianoversion", "lofiversion", "coverversion", "relaxing", "relax",
        "chill", "chillout", "sleep", "sleeping", "lullaby", "study", "studying",
        "ambient", "meditation", "beat", "beats", "typebeat",
        "guitar", "violin", "cello", "strings", "harp", "flute", "saxophone", "sax", "ukulele",
        "musicbox", "kalimba", "8bit", "synthwave", "vaporwave", "jazz", "bossanova", "bossa",
        "tribute", "rendition", "reimagined", "arrangement",
        "vivo", "acustico", "acoustique", "akustik", "canli",
        "ライブ", "カバー", "リミックス", "アコースティック", "カラオケ", "ピアノ", "オルゴール",
        "라이브", "커버", "리믹스", "어쿠스틱", "피아노",
        "مباشر", "ريمكس",
        "लाइव", "कवर", "रीमिक्स",
        "现场", "翻唱", "混音", "钢琴",
        "лайв", "кавер", "ремикс", "пианино",
    )

    /** Channel / uploader branding words that expose cover/lofi/piano accounts (e.g. "Lofi Girl", "Relaxing Piano Covers"). */
    private val COVER_CHANNEL_WORDS = setOf(
        "lofi", "piano", "relaxing", "relax", "chill", "chillout", "sleep", "lullaby",
        "karaoke", "tribute", "covers", "cover", "instrumental", "musicbox", "kalimba",
        "8bit", "meditation", "ambient", "study", "typebeat", "nightcore", "slowed", "spedup",
        "bossanova", "acoustic",
    )

    const val SEVERE_DURATION_DRIFT_SEC = 30
    /** Official music videos by the verified artist can carry longer dramatic intros/outros. */
    const val VERIFIED_ARTIST_MAX_DURATION_DRIFT_SEC = 75
    const val RUNTIME_CONFIRM_DRIFT_SEC = 5

    fun takes(title: String, ignore: Set<String> = emptySet()): Set<String> =
        normalize(title).split(' ').filter { it in TAKE_WORDS && it !in ignore }.toSet()

    /**
     * True when both titles (and optional candidate album) describe the same take.
     * IMPORTANT: Only pass the WANTED artist(s) in [wantedArtists] — NEVER pass
     * `candidate.artist`, otherwise a cover channel like "Lofi Fruits" or "Piano Covers"
     * erases "lofi" / "piano" / "cover" from `takes(candidateTitle)`!
     */
    fun isSameTake(
        candidateTitle: String,
        wantedTitle: String,
        vararg wantedArtists: String,
        candidateAlbum: String? = null,
    ): Boolean {
        val ignore = wantedArtists.flatMap { normalize(it).split(' ') }.filter { it.isNotBlank() }.toSet()
        val wantedTakes = takes(wantedTitle, ignore)
        val candTakes = takes(candidateTitle, ignore)
        if (candTakes != wantedTakes) return false
        if (!candidateAlbum.isNullOrBlank()) {
            val albumTakes = takes(candidateAlbum, ignore) - takes(wantedTitle, emptySet())
            // Reject tracks sitting on a "Piano Covers", "Lo-Fi Remixes", or "Relaxing Sleep" album
            // unless the wanted song itself carried those take markers.
            val forbiddenAlbumTakes = albumTakes - wantedTakes
            if (forbiddenAlbumTakes.any { it in COVER_CHANNEL_WORDS || it == "remix" || it == "remixes" || it == "live" }) {
                return false
            }
        }
        return true
    }

    /**
     * Detects cover/lofi/piano/karaoke channels pretending to be or covering the wanted artist
     * (e.g. "Piano Peace", "Lofi Fruits Music", "Guitar Tribute Players").
     */
    fun isCoverOrDerivativeArtist(candidateArtist: String, wantedArtist: String): Boolean {
        if (candidateArtist.isBlank()) return false
        val candTokens = normalize(candidateArtist).split(' ').filter { it.isNotBlank() }.toSet()
        val wantTokens = normalize(wantedArtist).split(' ').filter { it.isNotBlank() }.toSet()
        val extraCoverWords = (candTokens intersect COVER_CHANNEL_WORDS) - wantTokens
        return extraCoverWords.isNotEmpty()
    }

    /** Runtimes too far apart to be the same master, with intro/outro leeway for verified official uploads. */
    fun isSevereDurationMismatch(
        expectedMs: Long?,
        candidateSec: Int?,
        limitSec: Int = SEVERE_DURATION_DRIFT_SEC,
        hasVerifiedArtistMatch: Boolean = false,
    ): Boolean {
        val expected = expectedMs?.takeIf { it > 0 }?.div(1000L) ?: return false
        val got = candidateSec?.takeIf { it > 0 } ?: return false
        val diff = got - expected
        val effectiveLimit = if (hasVerifiedArtistMatch && diff > 0) {
            // Official music videos often have a longer intro/outro pause (+diff), rarely much shorter.
            maxOf(limitSec, VERIFIED_ARTIST_MAX_DURATION_DRIFT_SEC)
        } else {
            limitSec
        }
        return kotlin.math.abs(diff) > effectiveLimit
    }

    fun isRuntimeConfirmedTitleMatch(
        candidateTitle: String,
        wantedTitle: String,
        expectedMs: Long?,
        candidateSec: Int?,
    ): Boolean {
        val expected = expectedMs?.takeIf { it > 0 }?.div(1000L) ?: return false
        val got = candidateSec?.takeIf { it > 0 } ?: return false
        if (kotlin.math.abs(got - expected) > RUNTIME_CONFIRM_DRIFT_SEC) return false
        if (!isSameTake(candidateTitle, wantedTitle)) return false
        val wanted = normalize(baseTitle(wantedTitle))
        return wanted.isNotBlank() && wanted == normalize(baseTitle(candidateTitle))
    }

    val MATCH_NOISE_WORDS = setOf(
        "official", "audio", "video", "visualizer", "lyrics", "lyric", "hd", "hq", "4k", "track", "music",
        "ost", "soundtrack", "lyrical", "full",
    )
    private val FEATURING_CLAUSE = Regex("(?i)[(\\[]\\s*(feat(?:uring)?|ft)\\.?\\s+.*?[)\\]]")
    private val SOUNDTRACK_OR_OST_CLAUSE =
        Regex("(?i)[(\\[]\\s*(from\\s+[\"']?|ost\\b|original\\s+(?:motion\\s+picture\\s+)?soundtrack)[^)\\]]*[)\\]]")
    // Only strip harmless display/packaging clauses in baseTitle — NEVER strip remix/acoustic/live/piano/lofi!
    private val VERSION_OR_LABEL_CLAUSE =
        Regex("(?i)[(\\[][^)\\]]*(official|music\\s*video|audio|video|visualizer|lyrics?|hd|hq|4k|remaster(?:ed)?|mono|stereo|deluxe|bonus|explicit|clean)[^)\\]]*[)\\]]")

    fun normalize(value: String): String {
        val lower = value.lowercase(Locale.ROOT)
        val nfd = Normalizer.normalize(lower, Normalizer.Form.NFD)
        val stripped = nfd.replace(LATIN_DIACRITICS, "")
        var composed = Normalizer.normalize(stripped, Normalizer.Form.NFKC)
        composed = foldArabic(composed)
        for ((pattern, replacement) in COMPOUND_VARIANTS) {
            composed = composed.replace(pattern, replacement)
        }
        return composed
            .replace(NON_WORD, " ")
            .trim()
            .replace(MULTI_SPACE, " ")
    }

    private val LATIN_DIACRITICS = Regex("(?<=[A-Za-z])\\p{M}+")
    private val ARABIC_ALEF = Regex("[أإآٱ]")
    private val ARABIC_TASHKEEL = Regex("[\u064B-\u0655\u0670]")

    private fun foldArabic(value: String): String {
        if (value.none { it in '\u0600'..'\u06FF' }) return value
        return value
            .replace(ARABIC_ALEF, "ا")
            .replace('ؤ', 'و')
            .replace('ئ', 'ي')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
            .replace(ARABIC_TASHKEEL, "")
    }

    private fun hasNonLatinLetter(value: String): Boolean =
        value.any { it.isLetter() && it !in 'a'..'z' && it !in 'A'..'Z' }

    fun tokens(value: String): Set<String> = normalize(value)
        .split(' ')
        .filter { it.isNotBlank() && it !in MATCH_NOISE_WORDS }
        .toSet()

    fun baseTitle(value: String): String = value
        .substringBefore(" | ")
        .substringBefore(" // ")
        .replace(FEATURING_CLAUSE, " ")
        .replace(SOUNDTRACK_OR_OST_CLAUSE, " ")
        .replace(VERSION_OR_LABEL_CLAUSE, " ")

    fun similarity(a: String, b: String): Int {
        val normA = normalize(a)
        val normB = normalize(b)
        if (normA == normB) return 100
        if (normA.isBlank() || normB.isBlank()) return 0
        if (normA.contains(normB) || normB.contains(normA)) {
            val ratio = (minOf(normA.length, normB.length) * 100) / maxOf(normA.length, normB.length)
            val bar = if (hasNonLatinLetter(normA) || hasNonLatinLetter(normB)) 45 else 75
            if (ratio >= bar) return maxOf(85, ratio)
        }
        val left = tokens(a)
        val right = tokens(b)
        if (left.isEmpty() || right.isEmpty()) return 0
        val common = left.intersect(right).size
        val dice = (200 * common) / (left.size + right.size)
        val extraWords = (left + right) - left.intersect(right)
        // NEVER grant subset similarity credit when the extra words are different takes (piano, lofi, remix, cover...)!
        val isSafeSubset = common > 0 && common == minOf(left.size, right.size) &&
            extraWords.none { it in TAKE_WORDS } &&
            extraWords.all { word -> word in VARIANT_WORDS || word in MATCH_NOISE_WORDS || word.all(Char::isDigit) }
        val subset = if (isSafeSubset) 80 else 0
        return maxOf(dice, subset)
    }

    fun isSafeTitleMatch(candidateTitle: String, wantedTitle: String, artist: String = ""): Boolean {
        if (!isSameTake(candidateTitle, wantedTitle, artist)) return false
        val normWanted = normalize(wantedTitle)
        val normCandidate = normalize(candidateTitle)
        if (normWanted == normCandidate) return true
        if (normWanted.isBlank() || normCandidate.isBlank()) return false

        val cleanCandidate = if (artist.isNotBlank()) {
            val normArtist = normalize(artist)
            if (normArtist.isNotBlank() && normCandidate.startsWith(normArtist)) {
                normCandidate.removePrefix(normArtist).trim().removePrefix("-").trim()
            } else normCandidate
        } else normCandidate

        if (cleanCandidate == normWanted) return true

        val baseWanted = normalize(baseTitle(wantedTitle))
        val rawBaseCandidate = normalize(baseTitle(candidateTitle))
        val baseCandidate = if (artist.isNotBlank()) {
            val normArtist = normalize(artist)
            if (normArtist.isNotBlank() && rawBaseCandidate.startsWith(normArtist)) {
                rawBaseCandidate.removePrefix(normArtist).trim()
            } else rawBaseCandidate
        } else rawBaseCandidate
        if (baseWanted.isNotBlank() && baseWanted == baseCandidate) return true

        val wantedTokens = tokens(wantedTitle)
        val candidateTokens = tokens(cleanCandidate)
        if (wantedTokens.isEmpty() || candidateTokens.isEmpty()) return false

        val common = wantedTokens.intersect(candidateTokens)
        if (common.size == wantedTokens.size || common.size == candidateTokens.size) {
            val extraWords = (wantedTokens + candidateTokens) - common
            val artistTokens = if (artist.isNotBlank()) tokens(artist) else emptySet()
            val allAllowedNoise = (VARIANT_WORDS - TAKE_WORDS) + MATCH_NOISE_WORDS + artistTokens
            if (extraWords.all { it in allAllowedNoise || it.all(Char::isDigit) }) {
                return true
            }
        }

        val sim = maxOf(
            similarity(cleanCandidate, wantedTitle),
            similarity(baseCandidate, baseWanted),
        )
        return sim >= 65
    }

    fun matchScore(candidate: YouTubeMusicTrack, title: String, artist: String, expectedDurationMs: Long?): Int {
        val base = matchScore(candidate, title, artist)
        val expected = expectedDurationMs?.takeIf { it > 0 }?.div(1000L) ?: return base
        val got = candidate.durationSeconds?.takeIf { it > 0 }?.toLong() ?: return base
        val diff = kotlin.math.abs(got - expected)
        val strongArtist = artist.isNotBlank() &&
            !isCoverOrDerivativeArtist(candidate.artist, artist) &&
            similarity(candidate.artist.replace(Regex("(?i)\\s*-\\s*topic$"), ""), artist) >= 80
        return base + when {
            diff <= 3 -> 350
            diff <= 8 -> 150
            diff <= 20 && strongArtist && got > expected -> 0 // Official intro/outro pause: neutral instead of harsh penalty
            strongArtist && got > expected -> -minOf(450L, (diff - 20) * 10).toInt()
            else -> -minOf(1_100L, (diff - 8) * 30).toInt()
        }
    }

    fun matchScore(candidate: YouTubeMusicTrack, title: String, artist: String): Int {
        val wantedTitle = normalize(title)
        val cleanCandArtistRaw = candidate.artist.replace(Regex("(?i)\\s*-\\s*topic$"), "").trim()
        val isTopicChannel = candidate.artist.contains("- Topic", ignoreCase = true)
        val wantedArtist = normalize(artist)
        val candidateTitle = normalize(candidate.title)
        val candidateArtist = normalize(cleanCandArtistRaw)
        val titleSim = maxOf(
            similarity(candidate.title, title),
            similarity(baseTitle(candidate.title), baseTitle(title)),
        )
        val artistSim = similarity(cleanCandArtistRaw, artist)
        var score = titleSim * 5 + artistSim * 4
        if (candidateTitle == wantedTitle) score += 600
        if (wantedArtist.isNotBlank() && candidateArtist == wantedArtist) score += 450
        if (isTopicChannel && artistSim >= 80) score += 250

        val ignoreArtistTokens = normalize(artist).split(' ').filter { it.isNotBlank() }.toSet()
        val wantedVariants = tokens(title).intersect(VARIANT_WORDS)
        val unexpectedTitleVariants = (tokens(candidate.title).intersect(VARIANT_WORDS) - wantedVariants) - ignoreArtistTokens
        val unexpectedTakeWords = unexpectedTitleVariants.intersect(TAKE_WORDS)
        score -= (unexpectedTitleVariants.size - unexpectedTakeWords.size) * 500
        score -= unexpectedTakeWords.size * 2_200

        if (!candidate.album.isNullOrBlank()) {
            val albumUnexpectedTakes = (takes(candidate.album, ignoreArtistTokens) - takes(title, ignoreArtistTokens))
            if (albumUnexpectedTakes.isNotEmpty()) {
                score -= albumUnexpectedTakes.size * 2_000
            }
        }

        if (isCoverOrDerivativeArtist(candidate.artist, artist)) {
            score -= 2_500
        }

        if (wantedArtist.isNotBlank()) {
            val artistContains = candidateArtist.contains(wantedArtist) || wantedArtist.contains(candidateArtist)
            // Do NOT let a cover channel pass artist verification merely by putting "- The Weeknd" in the video title!
            val titleContainsArtist = candidateTitle.contains(wantedArtist) && !isCoverOrDerivativeArtist(candidate.artist, artist)
            if (artistSim < 40 && !artistContains && !titleContainsArtist) {
                score -= 1_400
            }
        }
        if (titleSim < 50) {
            score -= 1_500
        }

        val art = candidate.artworkUrl.orEmpty()
        val isYtMusicThumb = (art.contains("googleusercontent.com") || art.contains("ggpht.com")) && !art.contains("ytimg.com")
        if (isYtMusicThumb) score += 350
        if (!candidate.album.isNullOrBlank()) score += 200

        val isVideoThumb = art.contains("ytimg.com") || art.contains("youtube.com/vi")
        if (isVideoThumb) score -= 350

        val candidateTokens = tokens(candidate.title)
        val videoNoise = setOf("video", "mv", "musicvideo")
        val unwantedVideoWords = candidateTokens.intersect(videoNoise) - tokens(title).intersect(videoNoise)
        if (unwantedVideoWords.isNotEmpty()) {
            score -= unwantedVideoWords.size * 200
        }

        return score
    }
}
