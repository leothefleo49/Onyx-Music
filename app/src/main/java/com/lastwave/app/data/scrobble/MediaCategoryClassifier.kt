package com.lastwave.app.data.scrobble

/**
 * Pure-Kotlin media classifier that separates Music from Videos, Podcasts, and
 * Other media so external scrobblers and multi-platform imports (e.g. YouTube
 * Takeout, Spotify podcasts, Twitch, browsers) can keep everything recorded
 * without polluting Music listening stats.
 */
object MediaCategoryClassifier {

    private val PURE_MUSIC_PACKAGES = setOf(
        "com.leothefleo49.onyxmusic",
        "com.lastwave.app",
        "com.google.android.apps.youtube.music",
        "com.apple.android.music",
        "com.aspiro.tidal",
        "com.qobuz.music",
        "tv.plex.labs.plexamp",
        "com.maxmpz.audioplayer",
        "com.amazon.mp3",
        "deezer.android.app",
        "com.bandcamp.android",
        "in.krosbits.musicolet",
        "com.neutroncode.mp",
        "com.hiby.music",
        "com.foobar2000.foobar2000",
        "app.symfonik.music.player",
        "com.pandora.android",
        "com.soundcloud.android",
    )

    private val VIDEO_PACKAGES = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "app.rvx.android.youtube",
        "org.schabi.newpipe",
        "com.netflix.mediaclient",
        "tv.twitch.android.app",
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.disney.disneyplus",
        "com.hulu.plus",
        "com.amazon.avod.thirdpartyclient",
        "com.vimeo.android.videoapp",
        "org.videolan.vlc",
        "com.mxtech.videoplayer.ad",
        "com.mxtech.videoplayer.pro",
        "com.android.chrome",
        "org.mozilla.firefox",
        "com.brave.browser",
        "com.opera.browser",
    )

    private val PODCAST_PACKAGES = setOf(
        "au.com.shiftyjelly.pocketcasts",
        "de.danoeh.antennapod",
        "com.google.android.apps.podcasts",
        "com.bambuna.podcastaddict",
        "fm.castbox.audiobook.radio.podcast",
        "com.audible.application",
        "com.overdrive.mobile.android.libby",
    )

    private val PODCAST_TITLE_REGEX = Regex(
        """\b(podcast|episode\s*#?\d+|ep\.?\s*#?\d+|audiobook|chapter\s+\d+|full\s+interview|q&a\s+session|commentary\s+track)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Explicit official music release signals (e.g. "Official Music Video", "Official Audio",
     * "- Topic", "VEVO"). Strong enough to keep genuine music videos in Music even if the song
     * title itself happens to contain a word like "Reaction" or "Review".
     */
    private val EXPLICIT_OFFICIAL_MUSIC_REGEX = Regex(
        """(\bofficial\s+music\s+video\b|\bofficial\s+audio\b|\bofficial\s+lyric(s)?\s+video\b|\bofficial\s+lyric(s)?\b|\bofficial\s+visualizer\b|\bofficial\s+video\b|\bmusic\s+video\b|\blyrics?\s+video\b|\btiny\s+desk\s+concert\b|\bcolors\s+show\b|\bvevo\b|-\s*topic$)""",
        RegexOption.IGNORE_CASE,
    )

    private val STRONG_MUSIC_CUE_REGEX = Regex(
        """(\bofficial\s+(music\s+|lyric(s)?\s+|visualizer\s+)?video\b|\bofficial\s+audio\b|\bofficial\s+lyric(s)?\b|\blyrics?\s+video\b|\bmusic\s+video\b|\bvisualizer\b|\b(official\s+|club\s+|vip\s+)?remix\b|\bacoustic\s+(version|cover|live|session|performance)\b|\b(piano|guitar|vocal|drum|bass|violin|song|full)\s+cover\b|\bfeat\.?\s+\w+|\bft\.?\s+\w+|\bprod\.?\s+(by\s+)?\w+|\bost\b|\bsoundtrack\b|\btiny\s+desk\b|\bcolors\s+show\b|\bvevo\b|-\s*topic\b|\blofi\b|\blo-fi\b|\bfull\s+album\b|\bmixtape\b|\btrack\s+\d+\b|\bdj\s+set\b|\bsped\s+up\b|\bslowed\s*(\+|&|and)\s*reverb\b|\bnightcore\b|\binstrumental\s+version\b|\bkaraoke\s+version\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val MUSIC_CHANNEL_REGEX = Regex(
        """(-\s*topic$|vevo$|\brecords\b|\brecordings\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val VIDEO_NON_MUSIC_REGEX = Regex(
        """(\bvlog\b|\bgameplay\b|\bwalkthrough\b|\bplaythrough\b|\blet'?s\s+play\b|\btutorial\b|\bhow\s+to\b|\breview\b|\bunboxing\b|\bhands\s+on\b|\bfirst\s+impressions?\b|\breaction\b|\breacts?\s+to\b|\breacting\s+to\b|\btrailer\b|\bteaser\b|#?\bshorts?\b|\blivestream\b|\bvod\b|\bhighlights?\b|\bcompilation\b|\btier\s*list\b|\bexplained\b|\bdocumentary\b|\bvideo\s+essay\b|\bessay\b|\bnews\b|\bupdate\b|\bpatch\s+notes\b|\bspeedrun\b|\bchallenge\b|\bprank\b|\brecipe\b|\bcooking\b|\bworkout\b|\basmr\b|\bpart\s+\d+\b|\bpt\.?\s*\d+\b|\bday\s+in\s+the\s+life\b|\branked\b|\branking\b|\btop\s+\d+\b|\bvs\.?\b|\bminecraft\b|\bfortnite\b|\bvalorant\b|\broblox\b|\bgta\b|\belden\s+ring\b|\bsetup\s+tour\b|\btech\b|\bbenchmark\b|\binterview\b|\bbehind\s+the\s+scenes\b|\bmaking\s+of\b|\bq&a\b|\bpodcast\b|\bcommentary\b|\bdrama\b|\bexposed\b|\brecap\b|\bskit\b|\bcomedy\b|\bstand-?up\b|\bclips?\b|\btwitch\b|\bstream\b|\bguide\b|\btips\b|\btricks\b|\bbuilds?\b|\bmods?\b|\bepisode\b|\bep\.?\s*#?\d+|\bfull\s+movie\b|\bfight\s+scene\b|\bbreakdown\b|\banalysis\b|\bcomparison\b|\bworth\s+it\b|\btesting\b|\bdon'?t\s+buy\b)""",
        RegexOption.IGNORE_CASE,
    )

    /** True when a YouTube title strongly indicates a non-music video/interview/vlog/podcast. */
    fun isDefinitelyNonMusicTitle(title: String): Boolean =
        VIDEO_NON_MUSIC_REGEX.containsMatchIn(title) || PODCAST_TITLE_REGEX.containsMatchIn(title)

    private val NON_MUSIC_GENRES = setOf(
        "podcast",
        "podcasts",
        "audiobook",
        "audiobooks",
        "spoken word",
        "comedy",
        "news",
        "sports",
        "gaming",
        "education",
        "science",
        "technology",
        "film",
        "animation",
        "howto",
        "people & blogs",
        "entertainment",
    )

    /**
     * Classifies a playback or import item into [ScrobbleMediaCategory].
     * Conservative towards keeping genuine music as [ScrobbleMediaCategory.MUSIC]
     * on music players, while accurately routing YouTube/video-app vlogs, tutorials,
     * streams, and podcasts to [ScrobbleMediaCategory.VIDEO] / [ScrobbleMediaCategory.PODCAST].
     */
    fun classify(
        title: String,
        artist: String,
        album: String = "",
        genre: String = "",
        sourcePackage: String = "",
        sourceAppName: String = "",
        durationMs: Long = 0L,
        isExplicitPodcast: Boolean = false,
    ): String {
        if (isExplicitPodcast) return ScrobbleMediaCategory.PODCAST

        val pkg = sourcePackage.trim().lowercase()
        val app = sourceAppName.trim().lowercase()
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        val cleanGenre = genre.trim().lowercase()

        if (pkg in PODCAST_PACKAGES || app.contains("podcast") || app.contains("audible")) {
            return ScrobbleMediaCategory.PODCAST
        }
        if (cleanGenre in NON_MUSIC_GENRES) {
            return if (cleanGenre.contains("podcast") || cleanGenre.contains("audiobook") || cleanGenre.contains("spoken")) {
                ScrobbleMediaCategory.PODCAST
            } else {
                ScrobbleMediaCategory.VIDEO
            }
        }
        if (cleanArtist.equals("Podcast", ignoreCase = true) || cleanTitle.equals("Podcast", ignoreCase = true)) {
            return ScrobbleMediaCategory.PODCAST
        }

        val combined = "$cleanTitle $cleanArtist $album"
        val hasExplicitOfficialMusic = EXPLICIT_OFFICIAL_MUSIC_REGEX.containsMatchIn(cleanTitle) ||
            MUSIC_CHANNEL_REGEX.containsMatchIn(cleanArtist)
        val hasMusicCue = hasExplicitOfficialMusic || STRONG_MUSIC_CUE_REGEX.containsMatchIn(cleanTitle)
        val hasPodcastCue = PODCAST_TITLE_REGEX.containsMatchIn(combined)
        val hasVideoCue = VIDEO_NON_MUSIC_REGEX.containsMatchIn(cleanTitle)

        // Spotify & mixed audio apps can play both music and podcasts/audiobooks.
        val isSpotify = pkg.startsWith("com.spotify") || app == "spotify"
        if (isSpotify) {
            if (hasPodcastCue && !hasMusicCue) return ScrobbleMediaCategory.PODCAST
            if (durationMs >= 25L * 60_000L && !hasMusicCue) return ScrobbleMediaCategory.PODCAST
            return ScrobbleMediaCategory.MUSIC
        }

        // Dedicated music apps default to MUSIC unless explicitly a podcast episode.
        if (pkg in PURE_MUSIC_PACKAGES || app in setOf(
                "onyx music", "youtube music", "apple music", "tidal", "qobuz",
                "soundcloud", "deezer", "bandcamp", "poweramp", "plexamp", "amazon music",
                "last.fm", "last.fm import", "listenbrainz", "stats.fm", "pano scrobbler",
            )
        ) {
            if (hasPodcastCue && !hasMusicCue && durationMs >= 15L * 60_000L) {
                return ScrobbleMediaCategory.PODCAST
            }
            return ScrobbleMediaCategory.MUSIC
        }

        // YouTube & video/browser apps: strictly keep normal videos out of Music stats;
        // only confirmed music videos / songs count as MUSIC.
        val isVideoApp = pkg in VIDEO_PACKAGES ||
            app == "youtube" ||
            app.contains("twitch") ||
            app.contains("netflix") ||
            app.contains("tiktok") ||
            app.contains("chrome") ||
            app.contains("firefox") ||
            app.contains("vlc")

        if (isVideoApp) {
            if (hasPodcastCue && !hasExplicitOfficialMusic) return ScrobbleMediaCategory.PODCAST
            if (hasVideoCue && !hasExplicitOfficialMusic) return ScrobbleMediaCategory.VIDEO
            if (hasExplicitOfficialMusic || hasMusicCue) return ScrobbleMediaCategory.MUSIC
            // Standard YouTube music uploads often format titles as "Artist - Track" and have known song duration (1-10 min).
            // Never auto-classify unknown-duration (0ms) Takeout videos as MUSIC purely because of a dash in the title.
            val hasDashSplit = cleanTitle.contains(" - ") || cleanTitle.contains(" — ") || cleanTitle.contains(" – ")
            if (hasDashSplit && durationMs in 60_000L..600_000L && !hasVideoCue && !hasPodcastCue) {
                return ScrobbleMediaCategory.MUSIC
            }
            if (durationMs >= 20L * 60_000L) {
                return if (hasPodcastCue) ScrobbleMediaCategory.PODCAST else ScrobbleMediaCategory.VIDEO
            }
            return ScrobbleMediaCategory.VIDEO
        }

        if (hasPodcastCue && !hasMusicCue) return ScrobbleMediaCategory.PODCAST
        if (hasVideoCue && !hasExplicitOfficialMusic) return ScrobbleMediaCategory.VIDEO
        return ScrobbleMediaCategory.MUSIC
    }
}
