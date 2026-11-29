package com.lastwave.app.data.scrobble

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MediaCategoryClassifierTest {

    @Test
    fun youtubeMusic_classifiesSongsAsMusic() {
        val category = MediaCategoryClassifier.classify(
            title = "Linus and Lucy",
            artist = "Vince Guaraldi Trio",
            sourcePackage = "com.google.android.apps.youtube.music",
            sourceAppName = "YouTube Music",
            durationMs = 185_000L,
        )
        assertThat(category).isEqualTo(ScrobbleMediaCategory.MUSIC)
    }

    @Test
    fun regularYouTube_explicitOfficialMusicAndTopicChannelsAreMusic() {
        val officialMv = MediaCategoryClassifier.classify(
            title = "The Weeknd - Blinding Lights (Official Music Video)",
            artist = "The Weeknd",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
        )
        assertThat(officialMv).isEqualTo(ScrobbleMediaCategory.MUSIC)

        val topicChannel = MediaCategoryClassifier.classify(
            title = "Blue in Green",
            artist = "Miles Davis - Topic",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
        )
        assertThat(topicChannel).isEqualTo(ScrobbleMediaCategory.MUSIC)

        val vevoChannel = MediaCategoryClassifier.classify(
            title = "Sleigh Ride",
            artist = "EllaFitzgeraldVEVO",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
        )
        assertThat(vevoChannel).isEqualTo(ScrobbleMediaCategory.MUSIC)

        val pianoCover = MediaCategoryClassifier.classify(
            title = "Christmas Time Is Here (Piano Cover)",
            artist = "JazzPianist",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
        )
        assertThat(pianoCover).isEqualTo(ScrobbleMediaCategory.MUSIC)
    }

    @Test
    fun regularYouTube_nonMusicVideosWithLooseWordsStayInVideosTab() {
        val audioReview = MediaCategoryClassifier.classify(
            title = "Best Audio Interface Review 2026",
            artist = "Julian Krause",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
            durationMs = 720_000L,
        )
        assertThat(audioReview).isEqualTo(ScrobbleMediaCategory.VIDEO)

        val phoneCover = MediaCategoryClassifier.classify(
            title = "Galaxy S26 Cover Unboxing & Hands On",
            artist = "MKBHD",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
            durationMs = 540_000L,
        )
        assertThat(phoneCover).isEqualTo(ScrobbleMediaCategory.VIDEO)

        val gamingVideo = MediaCategoryClassifier.classify(
            title = "Minecraft Hardcore Survival - Day 100 Gameplay",
            artist = "Luke TheNotable",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
            durationMs = 300_000L,
        )
        assertThat(gamingVideo).isEqualTo(ScrobbleMediaCategory.VIDEO)

        val dashUnknownDurationTakeout = MediaCategoryClassifier.classify(
            title = "Linus Tech Tips - Building a Silent PC",
            artist = "Linus Tech Tips",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
            durationMs = 0L,
        )
        assertThat(dashUnknownDurationTakeout).isEqualTo(ScrobbleMediaCategory.VIDEO)

        val shortsVideo = MediaCategoryClassifier.classify(
            title = "Crazy basketball shot #shorts",
            artist = "Dude Perfect",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
            durationMs = 45_000L,
        )
        assertThat(shortsVideo).isEqualTo(ScrobbleMediaCategory.VIDEO)
    }

    @Test
    fun regularYouTube_podcastEpisodesRouteToPodcast() {
        val podcast = MediaCategoryClassifier.classify(
            title = "The Tech Podcast Episode #142 - Future of Audio",
            artist = "Waveform",
            sourcePackage = "com.google.android.youtube",
            sourceAppName = "YouTube",
            durationMs = 3_600_000L,
        )
        assertThat(podcast).isEqualTo(ScrobbleMediaCategory.PODCAST)
    }
}
