package com.lastwave.app.data.music

import java.text.Normalizer
import java.util.Locale

/**
 * Script-agnostic title/artist matching used by InnerTube search, radio
 * seeds, playlist pinning, and stream resolution.
 */
internal object TextMatch {
    val VARIANT_WORDS = setOf(
        "live", "remix", "remixes", "rmx", "karaoke", "cover", "covers", "instrumental",
        "slowed", "slow", "sped", "speed", "speedup", "nightcore", "daycore", "pitched", "acoustic", "demo", "edit", "remaster", "remastered",
        "mono", "stereo", "version", "deluxe", "bonus", "mix", "clubmix", "dubmix", "extended", "radio", "clean",
        "explicit", "original", "orchestral", "orchestra", "quartet", "choir", "organ", "unplugged", "rerecorded", "anniversary", "edition",
        "vip", "8d", "boosted", "bassboosted", "lofi", "phonk", "spedup", "reverb",
        "hardstyle", "techno", "amapiano", "afrobeat", "afrobeats", "dubstep", "dnb", "ukg",
        "rework", "bootleg", "flip", "mashup", "reprise", "acapella", "acappella", "cappella", "redux", "rescore",
        "tiktok", "unreleased", "leak", "loop", "hour", "stripped", "intro", "outro",
        "interlude", "reaction", "tutorial", "drill", "trap", "jersey", "chopped", "screwed",
        "freestyle", "snippet",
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
        "slowed", "slow", "sped", "speed", "speedup", "spedup", "nightcore", "daycore", "pitched", "acoustic", "demo", "mix",
        "clubmix", "dubmix", "extended", "unplugged", "rerecorded", "vip", "8d", "boosted", "bassboosted", "lofi",
        "phonk", "hardstyle", "techno", "amapiano", "afrobeat", "afrobeats", "dubstep", "dnb", "ukg",
        "reverb", "rework", "bootleg", "flip", "mashup", "medley", "redux", "rescore",
        "reprise", "acapella", "acappella", "cappella", "orchestral", "orchestra", "quartet", "choir", "organ", "symphonic", "concert",
        "tiktok", "unreleased", "leak", "loop", "hour", "stripped", "intro", "outro",
        "interlude", "reaction", "tutorial", "drill", "trap", "jersey", "chopped", "screwed",
        "freestyle", "snippet",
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

    private val ARTIST_STOP_WORDS = setOf(
        "the", "a", "an", "and", "of", "dj", "lil", "young", "big", "mc", "mr", "ms", "mrs", "dr",
        "feat", "ft", "featuring", "with", "x", "topic", "vevo", "official", "music", "records",
    )

    private val ARTIST_CREDIT_SPLIT = Regex(
        """\s*(?:[,&/;·|]|\band\b|\bx\b|\bvs\.?\b|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b)\s*""",
        RegexOption.IGNORE_CASE,
    )

    private val GENERIC_LABEL_ARTISTS = setOf(
        "unknown artist", "various artists", "soundtrack", "t series", "tseries",
        "sony music", "sony music india", "zee music", "zee music company", "yrf",
        "tips official", "saregama", "universal music", "warner music",
    )

    /**
     * Auto-generated YouTube Topic channels are frequently named after the
     * distributor/label ("Release - Topic", "Label - Topic"), not the artist.
     * Stripping the suffix then yields a word like "Release" that no artist
     * verification can ever match, causing the exact, correct videoId to be
     * rejected as "poisoned" and then excluded from rematching.
     */
    private val UNINFORMATIVE_ARTIST_NAMES = setOf(
        "release", "topic", "label", "labels", "records", "recordings",
        "distribution", "youtube music", "auto generated", "auto-generated",
        "provided to youtube", "music", "official",
    )

    fun isUninformativeArtistName(raw: String?): Boolean {
        val value = raw?.trim().orEmpty()
        if (value.isBlank()) return true
        val stripped = value.replace(TOPIC_SUFFIX_REGEX, "").trim()
        val norm = normalize(stripped)
        if (norm.isBlank()) return true
        if (norm in UNINFORMATIVE_ARTIST_NAMES) return true
        return isGenericOrLabelArtist(stripped)
    }

    /**
     * Reads the label-delivery credit line that YouTube Topic uploads carry in
     * their description: "HONEY PIE FUNK ? Habazane ? nulled. ? Hwungii".
     */
    fun topicArtistFromDescription(title: String?, description: String?): String? {
        val desc = description?.trim().orEmpty()
        if (desc.isBlank()) return null
        val titleNorm = title?.trim()?.takeIf { it.isNotBlank() }?.let(::normalize).orEmpty()
        val lines = desc.lines().map { it.trim() }.filter { it.isNotEmpty() }.take(8)
        for (line in lines) {
            val parts = line.split('?', '?', '|').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size < 2) continue
            val lineTitle = parts.first()
            val lineTitleNorm = normalize(lineTitle)
            if (titleNorm.isNotBlank()) {
                val titleMatches = lineTitleNorm == titleNorm ||
                    (minOf(lineTitleNorm.length, titleNorm.length) >= 4 &&
                        (titleNorm.contains(lineTitleNorm) || lineTitleNorm.contains(titleNorm)))
                if (!titleMatches) continue
            }
            val artists = parts.drop(1)
                .map { it.trim().trim('&', ',', ';', '-', '?', '?').trim() }
                .filter { it.isNotBlank() && !it.equals("topic", ignoreCase = true) }
            if (artists.isNotEmpty()) return artists.joinToString(", ")
        }
        return null
    }

    /** Resolves a real artist credit for a YouTube video, handling Topic channels. */
    fun resolveYoutubeArtist(
        rawAuthor: String?,
        videoTitle: String?,
        description: String?,
    ): String? {
        val author = rawAuthor?.trim().orEmpty()
        if (author.isBlank()) return null
        if (!author.endsWith("- Topic", ignoreCase = true)) return author
        topicArtistFromDescription(videoTitle, description)?.takeIf { it.isNotBlank() }?.let { return it }
        val stripped = author.replace(TOPIC_SUFFIX_REGEX, "").trim()
        if (isUninformativeArtistName(stripped)) return null
        return stripped
    }

    /** Channel / uploader branding words that expose cover/lofi/piano accounts (e.g. "Lofi Girl", "Relaxing Piano Covers"). */
    private val COVER_CHANNEL_WORDS = setOf(
        "lofi", "piano", "relaxing", "relax", "chill", "chillout", "sleep", "lullaby",
        "karaoke", "tribute", "covers", "cover", "instrumental", "musicbox", "kalimba",
        "8bit", "meditation", "ambient", "study", "typebeat", "nightcore", "slowed", "spedup",
        "bossanova", "acoustic",
    )

    // 15s still allows normal YouTube-vs-Spotify padding differences while
    // rejecting a genuinely different shorter/longer recording (e.g. the 89s
    // "MONTAGEM SANTA FÈ" vs the 106s "MONTAGEM SANTA FE 2").
    const val SEVERE_DURATION_DRIFT_SEC = 15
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
    /** Release-format suffixes ("Song - Single", "Song - EP") that never change the recording. */
    private val PACKAGING_WORDS = setOf("single", "ep", "album")

    private val FEATURING_CLAUSE = Regex("(?i)[(\\[]\\s*(feat(?:uring)?|ft|with|w/)\\.?\\s+.*?[)\\]]")
    // Bare trailing credit: "Justin Bieber - Baby ft. Ludacris". "with" is
    // deliberately excluded because it is often part of the real title
    // ("Stay With Me"), while ft/feat/featuring are always credit markers.
    private val BARE_FEATURING_CLAUSE = Regex("(?i)\\s+(?:feat(?:uring)?|ft)\\.?\\s+.*$")
    // Streaming catalogs suffix soundtracks with " - From \"Movie\"" (Spotify)
    // while YouTube Music often uses parentheses; strip the bare dash form too
    // so "Merry-Go-Round of Life - from 'Howl's Moving Castle'" matches its YTM
    // catalog entry instead of failing every search and being skipped.
    private val BARE_SOUNDTRACK_CLAUSE =
        Regex("(?i)\\s+-\\s+(?:from\\s+|the\\s+official\\s+(?:motion\\s+picture\\s+)?soundtrack\\b).*$")
    private val FEATURE_MARKER_WORDS = setOf("ft", "feat", "featuring")
    private val SOUNDTRACK_OR_OST_CLAUSE =
        Regex("(?i)[(\\[]\\s*(from\\s+[\"']?|ost\\b|original\\s+(?:motion\\s+picture\\s+)?soundtrack)[^)\\]]*[)\\]]")
    // Only strip harmless display/packaging clauses in baseTitle — NEVER strip remix/acoustic/live/piano/lofi!
    private val VERSION_OR_LABEL_CLAUSE =
        Regex("(?i)[(\\[][^)\\]]*(official|music\\s*video|audio|video|visualizer|lyrics?|hd|hq|4k|remaster(?:ed)?|mono|stereo|deluxe|bonus|explicit|clean)[^)\\]]*[)\\]]")

    /**
     * Bounded memoization for normalize(). Every search result, liked track
     * marker, stat row and scrobble event normalizes repeated artist/title
     * strings; without this cache the regex/Normalizer work below was the
     * single largest source of GC churn and main-thread stalls in the app.
     */
    private val normalizeCache = java.util.concurrent.ConcurrentHashMap<String, String>(2048)
    private const val NORMALIZE_CACHE_MAX = 8192

    /**
     * All compound variants in one regex so a multi-word title runs one regex
     * pass instead of fifteen separate passes. Replacement is resolved from
     * the matched phrase by stripping separators (see [compoundReplacement]).
     */
    private val COMPOUND_ALL = Regex(
        "\\b(?:lo[\\s\\-_]+fi|8[\\s\\-_]+bit|music[\\s\\-_]+box|bossa[\\s\\-_]+nova|" +
            "type[\\s\\-_]+beats?|sped[\\s\\-_]+up|speed[\\s\\-_]+up|slowed[\\s\\-_]+down|" +
            "bass[\\s\\-_]+boosted|a[\\s\\-_]+capp?ella|day[\\s\\-_]*core|club[\\s\\-_]+mix|" +
            "dub[\\s\\-_]+mix|original[\\s\\-_]+mix|drum[\\s\\-_]*(?:and|&|n)[\\s\\-_]*bass)\\b",
    )

    private fun compoundReplacement(match: MatchResult): String {
        val raw = match.value
        val compact = buildString(raw.length) {
            for (ch in raw) {
                if (ch != ' ' && ch != '-' && ch != '_' && !ch.isWhitespace()) append(ch)
            }
        }
        return when (compact) {
            "lofi" -> "lofi"
            "8bit" -> "8bit"
            "musicbox" -> "musicbox"
            "bossanova" -> "bossanova"
            "typebeat", "typebeats" -> "typebeat"
            "spedup", "speedup" -> "spedup"
            "sloweddown" -> "slowed"
            "bassboosted" -> "bassboosted"
            "acapella", "acappella" -> "acapella"
            "daycore" -> "daycore"
            "clubmix" -> "clubmix"
            "dubmix" -> "dubmix"
            "originalmix" -> "original"
            "drumandbass", "drum&bass", "drumnbass" -> "dnb"
            else -> raw
        }
    }

    private fun isWordCodePoint(cp: Int): Boolean {
        if (Character.isLetterOrDigit(cp)) return true
        return when (Character.getType(cp)) {
            Character.LETTER_NUMBER.toInt(),
            Character.OTHER_NUMBER.toInt(),
            Character.NON_SPACING_MARK.toInt(),
            Character.COMBINING_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt(),
            -> true
            else -> false
        }
    }

    /** Single-pass equivalent of .replace(NON_WORD, " ").trim().replace(MULTI_SPACE, " "). */
    private fun collapseNonWord(input: String): String {
        val out = StringBuilder(input.length)
        var pendingSpace = false
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            i += Character.charCount(cp)
            if (isWordCodePoint(cp)) {
                if (pendingSpace && out.isNotEmpty()) out.append(' ')
                pendingSpace = false
                out.appendCodePoint(cp)
            } else {
                pendingSpace = true
            }
        }
        return out.toString()
    }

    /** Drops combining marks that follow a Latin base letter, like LATIN_DIACRITICS. */
    private fun stripLatinDiacritics(nfd: String): String {
        var needsWork = false
        for (ch in nfd) {
            if (ch.code > 0x7F) { needsWork = true; break }
        }
        if (!needsWork) return nfd
        val out = StringBuilder(nfd.length)
        var prevWasLatin = false
        var i = 0
        while (i < nfd.length) {
            val cp = nfd.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            val isMark = type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt()
            if (isMark) {
                if (!prevWasLatin) out.appendCodePoint(cp)
                continue
            }
            prevWasLatin = cp in 'a'.code..'z'.code
            out.appendCodePoint(cp)
        }
        return out.toString()
    }

    fun normalize(value: String): String {
        if (value.isEmpty()) return ""
        normalizeCache[value]?.let { return it }
        val lower = value.lowercase(Locale.ROOT)
        val ascii = lower.all { it.code <= 0x7F }
        var composed: String
        fun mayContainCompound(text: String): Boolean {
            for (ch in text) {
                if (ch == '-' || ch == '_' || ch.isWhitespace()) return true
            }
            return false
        }
        if (ascii) {
            composed = if (mayContainCompound(lower)) {
                lower.replace(COMPOUND_ALL, ::compoundReplacement)
            } else {
                lower
            }
        } else {
            val nfd = Normalizer.normalize(lower, Normalizer.Form.NFD)
            val stripped = stripLatinDiacritics(nfd)
            composed = Normalizer.normalize(stripped, Normalizer.Form.NFKC)
            composed = foldArabic(composed)
            if (mayContainCompound(composed)) {
                composed = composed.replace(COMPOUND_ALL, ::compoundReplacement)
            }
        }
        val result = collapseNonWord(composed)
        if (normalizeCache.size >= NORMALIZE_CACHE_MAX) normalizeCache.clear()
        normalizeCache[value] = result
        return result
    }

    private val TOPIC_SUFFIX_REGEX = Regex("(?i)\\s*-\\s*topic$")
    private val VEVO_SUFFIX_REGEX = Regex("(?i)vevo$")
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
        .replace(BARE_FEATURING_CLAUSE, " ")
        .replace(BARE_SOUNDTRACK_CLAUSE, " ")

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

    /**
     * Strips a leading artist credit from a normalized title. Tries the full
     * artist string first, then every individual credit, so
     * "Justin Bieber - Baby" matches wanted artist "Justin Bieber, Ludacris".
     */
    private fun stripArtistPrefixes(normText: String, artist: String): String {
        if (artist.isBlank() || normText.isBlank()) return normText
        val prefixes = buildList {
            add(normalize(artist))
            artist.split(ARTIST_CREDIT_SPLIT).forEach { add(normalize(it)) }
        }.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        for (prefix in prefixes) {
            // Require a word boundary so artist "Sia" never strips the start of
            // "Siam", and "Tyler" never eats into "Tylers".
            if (normText.startsWith("$prefix ")) {
                val rest = normText.removePrefix(prefix).trim().removePrefix("-").trim()
                if (rest.isNotBlank()) return rest
            }
        }
        return normText
    }

    fun isSafeTitleMatch(candidateTitle: String, wantedTitle: String, artist: String = ""): Boolean {
        if (!isSameTake(candidateTitle, wantedTitle, artist)) return false
        val normWanted = normalize(wantedTitle)
        val normCandidate = normalize(candidateTitle)
        if (normWanted == normCandidate) return true
        if (normWanted.isBlank() || normCandidate.isBlank()) return false

        val cleanCandidate = stripArtistPrefixes(normCandidate, artist)

        if (cleanCandidate == normWanted) return true

        val baseWanted = normalize(baseTitle(wantedTitle))
        val rawBaseCandidate = normalize(baseTitle(candidateTitle))
        val baseCandidate = stripArtistPrefixes(rawBaseCandidate, artist)
        if (baseWanted.isNotBlank() && baseWanted == baseCandidate) return true

        val wantedTokens = tokens(wantedTitle)
        val candidateTokens = tokens(cleanCandidate)
        if (wantedTokens.isEmpty() || candidateTokens.isEmpty()) return false

        val artistTokens = if (artist.isNotBlank()) tokens(artist) else emptySet()
        val allAllowedNoise = (VARIANT_WORDS - TAKE_WORDS) + MATCH_NOISE_WORDS + artistTokens +
            PACKAGING_WORDS + FEATURE_MARKER_WORDS
        val common = wantedTokens.intersect(candidateTokens)
        if (common.size == wantedTokens.size || common.size == candidateTokens.size) {
            val extraWords = (wantedTokens + candidateTokens) - common
            // Numeric title tokens ("2", "3", "Pt. 2") distinguish different
            // songs: "MONTAGEM SANTA FE" must never satisfy "MONTAGEM SANTA FE 2".
            if (extraWords.all { it in allAllowedNoise }) {
                return true
            }
        }

        // Hyphenated vs closed compounds ("Anti-Hero" vs "Antihero", "Spider-Man" vs "Spiderman")
        val joinedWanted = baseWanted.replace(" ", "")
        val joinedCandidate = baseCandidate.replace(" ", "")
        if (joinedWanted.length >= 4 && joinedWanted == joinedCandidate) {
            return true
        }

        // Single-word titles (like "clouds", "her", "stay") must NOT match unrelated 2-word songs
        // (like "Dark Clouds" or "Clouds Above") merely because Dice(1, 2) == 66 >= 65.
        if (wantedTokens.size == 1 && candidateTokens.size > 1) {
            return false
        }
        if (candidateTokens.size == 1 && wantedTokens.size > 1) {
            return false
        }

        val sim = maxOf(
            similarity(cleanCandidate, wantedTitle),
            similarity(baseCandidate, baseWanted),
        )
        if (hasNonLatinLetter(baseWanted) || hasNonLatinLetter(baseCandidate)) {
            return sim >= 75
        }

        // Block same-artist different-song collisions that share generic stop words
        // (e.g. "In My Head" vs "In My Mind", "Back To You" vs "Back To Me",
        // "Don't Let Me Down" vs "Don't Let Me Go", or unlabeled DJ remixes "Latch (Jamie Jones)"):
        // every distinctive core token must match exactly or within strict 1-2 char typo tolerance on >=5-char words.
        val coreWanted = tokens(baseWanted).filterNot { it in allAllowedNoise }
        val coreCandidate = tokens(baseCandidate).filterNot { it in allAllowedNoise }
        if (coreWanted.isEmpty() || coreCandidate.isEmpty()) return false

        fun tokenMatches(a: String, b: String): Boolean {
            if (a == b) return true
            val minLen = minOf(a.length, b.length)
            if (minLen < 5) return false
            val maxDist = if (minLen >= 9) 2 else 1
            if (kotlin.math.abs(a.length - b.length) > maxDist) return false
            return editDistance(a, b) <= maxDist
        }

        val allWantedPresent = coreWanted.all { w -> coreCandidate.any { c -> tokenMatches(w, c) } }
        val allCandidatePresent = coreCandidate.all { c -> coreWanted.any { w -> tokenMatches(w, c) } }
        return allWantedPresent && allCandidatePresent && sim >= 75
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(minOf(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            for (j in 0..b.length) prev[j] = curr[j]
        }
        return prev[b.length]
    }

    fun isGenericOrLabelArtist(artist: String): Boolean {
        val norm = normalize(artist)
        if (norm.isBlank()) return true
        return norm in GENERIC_LABEL_ARTISTS || GENERIC_LABEL_ARTISTS.any { it.length >= 6 && norm.contains(it) }
    }

    /**
     * Strict artist verification that blocks empty-string containment (`"jvke".contains("")`),
     * 1-2 char substring accidents (`"jvke".contains("v")`), stop-word collisions
     * (`"The Weeknd"` vs `"The Neighbourhood"`, `"Lil Baby"` vs `"Lil Uzi"`), and cover channels.
     */
    fun isVerifiedArtistMatch(
        candidateArtist: String,
        wantedArtist: String,
        candidateTitle: String = "",
    ): Boolean {
        val cleanWantedRaw = wantedArtist.replace(TOPIC_SUFFIX_REGEX, "").trim()
        val normWanted = normalize(cleanWantedRaw)
        if (normWanted.isBlank()) return true
        if (isCoverOrDerivativeArtist(candidateArtist, wantedArtist)) return false

        val cleanCandRaw = candidateArtist
            .replace(TOPIC_SUFFIX_REGEX, "")
            .replace(VEVO_SUFFIX_REGEX, "")
            .trim()
        val normCand = normalize(cleanCandRaw)

        fun creditsOf(raw: String): List<String> = raw
            .split(ARTIST_CREDIT_SPLIT)
            .map { normalize(it) }
            .filter { it.isNotBlank() && it != "unknown artist" }
            .distinct()

        fun creditNamesMatch(a: String, b: String): Boolean {
            if (a.isBlank() || b.isBlank()) return false
            if (a == b) return true
            val shorter = if (a.length <= b.length) a else b
            val longer = if (a.length <= b.length) b else a
            if (shorter.length >= 3) {
                val wholeWord = " $longer ".contains(" $shorter ")
                val ratio = shorter.length.toDouble() / longer.length.toDouble()
                if (wholeWord && (ratio >= 0.50 || shorter.split(' ').size >= 2)) return true
                if (longer.contains(shorter) && ratio >= 0.72) return true
            }
            val aSig = a.split(' ').filter { it.isNotBlank() && it !in ARTIST_STOP_WORDS }.toSet()
            val bSig = b.split(' ').filter { it.isNotBlank() && it !in ARTIST_STOP_WORDS }.toSet()
            if (aSig.isEmpty() || bSig.isEmpty()) return false
            val inter = aSig.intersect(bSig).size
            if (inter == 0) return false
            val dice = (200 * inter) / (aSig.size + bSig.size)
            return dice >= 75
        }

        if (normCand.isNotBlank() && normCand != "unknown artist") {
            if (creditNamesMatch(normCand, normWanted)) return true
            val candCredits = creditsOf(cleanCandRaw)
            val wantCredits = creditsOf(cleanWantedRaw)
            if (candCredits.any { cc -> wantCredits.any { wc -> creditNamesMatch(cc, wc) } }) {
                return true
            }
        }

        // Only allow title-contains-artist fallback for whole-word matches on real artist names (>= 3 chars)
        // when the channel itself isn't a cover/derivative account.
        if (candidateTitle.isNotBlank()) {
            val normTitle = normalize(candidateTitle)
            val wantCredits = creditsOf(cleanWantedRaw).ifEmpty { listOf(normWanted) }
            for (wc in wantCredits) {
                if (wc.length >= 3 && " $normTitle ".contains(" $wc ")) {
                    return true
                }
            }
        }
        return false
    }

    fun matchScore(candidate: YouTubeMusicTrack, title: String, artist: String, expectedDurationMs: Long?): Int {
        val base = matchScore(candidate, title, artist)
        val expected = expectedDurationMs?.takeIf { it > 0 }?.div(1000L) ?: return base
        val got = candidate.durationSeconds?.takeIf { it > 0 }?.toLong() ?: return base
        val diff = kotlin.math.abs(got - expected)
        val strongArtist = artist.isNotBlank() &&
            !isCoverOrDerivativeArtist(candidate.artist, artist) &&
            similarity(candidate.artist.replace(TOPIC_SUFFIX_REGEX, ""), artist) >= 80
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
        val cleanCandArtistRaw = candidate.artist.replace(TOPIC_SUFFIX_REGEX, "").trim()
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
            if (!isVerifiedArtistMatch(candidate.artist, artist, candidate.title)) {
                score -= 1_800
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

    /** Below this a "passing" candidate is ranking noise, not a reliable match. */
    const val MIN_RELIABLE_MATCH_SCORE = 350

    /**
     * The boolean candidate gate every playback search applies before a catalog
     * video may answer for a track: cover-channel veto, take markers (remix /
     * live / sped-up / piano ...), severe runtime drift, strict title match and
     * strict artist verification. Score is NOT part of this gate — search ranks
     * and floors with [matchScore] separately.
     *
     * @param allowLabelRuntimeOverride mirrors playback search: a generic label
     * artist ("Various Artists", "Soundtrack") may accept a runtime-confirmed
     * title even when the uploader name cannot be verified. Download search
     * keeps this off, as it always has.
     */
    fun isCatalogCandidate(
        candidate: YouTubeMusicTrack,
        title: String,
        artist: String,
        expectedDurationMs: Long?,
        allowLabelRuntimeOverride: Boolean = true,
    ): Boolean {
        val cleanArtist = artist.takeUnless { it.equals("Unknown artist", ignoreCase = true) }.orEmpty()
        val cleanCandArtist = candidate.artist.replace(TOPIC_SUFFIX_REGEX, "").trim()
        val notCoverChannel = !isCoverOrDerivativeArtist(candidate.artist, cleanArtist)
        val verifiedArtist = cleanArtist.isBlank() ||
            isVerifiedArtistMatch(candidate.artist, cleanArtist, candidate.title)
        val strongArtistMatch = cleanArtist.isNotBlank() && notCoverChannel && verifiedArtist && (
            similarity(cleanCandArtist, cleanArtist) >= 80 ||
                normalize(cleanCandArtist) == normalize(cleanArtist)
            )
        val labelRuntimeOverride = allowLabelRuntimeOverride &&
            !verifiedArtist &&
            isGenericOrLabelArtist(cleanArtist) &&
            isRuntimeConfirmedTitleMatch(candidate.title, title, expectedDurationMs, candidate.durationSeconds)
        // A cover/remix album tag vetoes the candidate, except when the artist
        // is strongly verified and the exact runtime confirms this is the same
        // recording. Legitimate releases like Joe Hisaishi's "FREEDOM PIANO
        // STORIES 4" carry the word PIANO in the album title and used to be
        // rejected as if they were a piano-cover compilation.
        val artistIgnore = normalize(cleanArtist).split(' ').filter { it.isNotBlank() }.toSet()
        val forbiddenAlbumTakes = if (candidate.album.isNullOrBlank()) {
            emptySet()
        } else {
            (takes(candidate.album, artistIgnore) - takes(title, artistIgnore)).filter {
                it in COVER_CHANNEL_WORDS || it == "remix" || it == "remixes" || it == "live"
            }.toSet()
        }
        val albumTakeOk = forbiddenAlbumTakes.isEmpty() ||
            (verifiedArtist && strongArtistMatch &&
                isRuntimeConfirmedTitleMatch(candidate.title, title, expectedDurationMs, candidate.durationSeconds))
        return notCoverChannel &&
            albumTakeOk &&
            isSameTake(candidate.title, title, cleanArtist) &&
            !isSevereDurationMismatch(
                expectedMs = expectedDurationMs,
                candidateSec = candidate.durationSeconds,
                hasVerifiedArtistMatch = strongArtistMatch,
            ) &&
            isSafeTitleMatch(candidate.title, title, cleanArtist) &&
            (verifiedArtist || labelRuntimeOverride)
    }

    /**
     * Full playback-search acceptance for one candidate: the [isCatalogCandidate]
     * gate plus the reliable-score floor. Used to re-validate STORED videoIds
     * (queues/playlists persisted before audio verification existed) against
     * freshly fetched video metadata — a stored id may only win if fresh search
     * would accept that exact video for this exact track, so a same-runtime
     * remix or completely different song never replays from an old queue.
     */
    fun isAcceptedPlaybackMatch(
        candidate: YouTubeMusicTrack,
        title: String,
        artist: String,
        expectedDurationMs: Long?,
    ): Boolean {
        val cleanArtist = artist.takeUnless { it.equals("Unknown artist", ignoreCase = true) }.orEmpty()
        if (!isCatalogCandidate(candidate, title, cleanArtist, expectedDurationMs)) return false
        return matchScore(candidate, title, cleanArtist, expectedDurationMs) >= MIN_RELIABLE_MATCH_SCORE
    }
}
