package com.lastwave.app.data.spotify

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SpotifyLikedHeadDecisionTest {

    private val now = 1_000_000_000L

    private fun decide(
        force: Boolean = false,
        cachedCount: Int = 3_780,
        cachedTopId: String? = "top",
        cachedTotalCount: Int = 3_788,
        headTotalCount: Int? = 3_788,
        headTopId: String? = "top",
        cacheAgeMs: Long = 60 * 60_000L,
        lastFullFetchAtMs: Long = 0L,
        nowMs: Long = now,
    ) = shouldFullRefreshLikedSongs(
        force = force,
        cachedCount = cachedCount,
        cachedTopId = cachedTopId,
        cachedTotalCount = cachedTotalCount,
        headTotalCount = headTotalCount,
        headTopId = headTopId,
        cacheAgeMs = cacheAgeMs,
        lastFullFetchAtMs = lastFullFetchAtMs,
        nowMs = nowMs,
    )

    @Test
    fun `stored API total prevents all-liked-songs repagination when parser dropped items`() {
        // 3780 parsed rows out of 3788 API total: this used to full-paginate all
        // 76 pages on every foreground resume.
        assertThat(decide()).isFalse()
    }

    @Test
    fun `legacy cache without stored total does not repaginate when newest liked track matches`() {
        assertThat(decide(cachedTotalCount = 0)).isFalse()
    }

    @Test
    fun `new like or changed total still refreshes likes`() {
        assertThat(decide(headTopId = "new-top")).isTrue()
        assertThat(decide(cachedTotalCount = 3_788, headTotalCount = 3_789)).isTrue()
    }

    @Test
    fun `full likes refresh is throttled for ten minutes and bypassed by force or empty cache`() {
        assertThat(decide(headTopId = "new-top", lastFullFetchAtMs = now - 60_000L)).isFalse()
        assertThat(decide(force = true)).isTrue()
        assertThat(decide(cachedCount = 0)).isTrue()
    }
}
