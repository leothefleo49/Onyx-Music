package com.lastwave.app.data.artwork

import android.util.Log
import com.lastwave.app.data.local.SessionPreferences
import com.lastwave.app.data.local.awaitLoadedSession
import com.lastwave.app.data.model.TrackInfoEnvelope
import com.lastwave.app.data.network.LastFmApiService
import com.lastwave.app.data.network.LastFmRateGuard
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ArtworkPipeline"
private const val CRASH_TAG = "ArtworkCrash"

/** Port of _resolveTrackArt()'s Step 1 — a dedicated track.getInfo call,
 *  preferring album art (best quality) and falling back to the track's own
 *  image, both filtered through [ArtworkNormalizer.isRealImage]. */
@Singleton
class LastFmTrackInfoProvider @Inject constructor(
    private val api: LastFmApiService,
    private val sessionPreferences: SessionPreferences,
    private val rateGuard: LastFmRateGuard,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchArtworkUrl(name: String, artist: String): String? {
        if (ArtworkNormalizer.isNonTrackArtist(artist)) return null
        if (rateGuard.isAuthBlocked()) return null
        // No shared key: without a personal key this provider abstains and
        // the artwork chain falls through to iTunes/other providers.
        val apiKey = sessionPreferences.awaitLoadedSession().apiKey
        if (apiKey.isBlank()) return null
        val params = mapOf(
            "method" to "track.getInfo",
            "track" to name,
            "artist" to artist,
            "autocorrect" to "0",
            "api_key" to apiKey,
            "format" to "json",
        )
        val requestUrl = "https://ws.audioscrobbler.com/2.0/?" + params.entries.joinToString("&") { "${it.key}=${it.value}" }
        return try {
            val response = api.get(params)
            Log.d(TAG, "Provider: lastfm | Track: $name | Artist: $artist | Request URL: $requestUrl | Response code: ${response.code()}")
            if (!response.isSuccessful) {
                if (response.code() == 401 || response.code() == 403) {
                    rateGuard.onAuthRejected()
                } else if (response.code() == 429) {
                    rateGuard.onRequestLimited()
                }
                Log.d(TAG, "Provider: lastfm | Track: $name | Artist: $artist | Result: miss | Reason: HTTP ${response.code()}")
                return null
            }
            rateGuard.onRequestSucceeded()
            val body = response.body()?.string()
            if (body.isNullOrBlank()) {
                Log.d(TAG, "Provider: lastfm | Track: $name | Artist: $artist | Result: miss | Reason: empty response body")
                return null
            }
            val parsed = json.decodeFromString<TrackInfoEnvelope>(body)
            val detail = parsed.track ?: return null
            // Strictly verify returned title & artist so Last.fm never serves a different song's cover art.
            val gotName = detail.name?.trim().orEmpty()
            val gotArtist = detail.artist?.name?.trim().orEmpty()
            if (gotName.isNotBlank() && name.isNotBlank()) {
                if (!com.lastwave.app.data.lyrics.LrclibLyricsApi.sameVersion(name, gotName) ||
                    !com.lastwave.app.data.lyrics.LrclibLyricsApi.titlesMatch(
                        com.lastwave.app.data.lyrics.LrclibLyricsApi.cleanTrackTitle(gotName),
                        com.lastwave.app.data.lyrics.LrclibLyricsApi.cleanTrackTitle(name),
                        artist,
                    )
                ) {
                    Log.d(TAG, "Provider: lastfm | Rejected title mismatch: got='$gotName' want='$name'")
                    return null
                }
            }
            if (artist.isNotBlank() && gotArtist.isNotBlank() &&
                !com.lastwave.app.data.lyrics.LrclibLyricsApi.artistMatches(
                    com.lastwave.app.data.lyrics.LrclibLyricsApi.cleanArtistName(gotArtist),
                    com.lastwave.app.data.lyrics.LrclibLyricsApi.cleanArtistName(artist),
                )
            ) {
                Log.d(TAG, "Provider: lastfm | Rejected artist mismatch: got='$gotArtist' want='$artist'")
                return null
            }
            val albumArt = detail.album?.image?.let { ArtworkNormalizer.bestImageUrl(it) }
            val trackArt = detail.image.let { ArtworkNormalizer.bestImageUrl(it) }
            val result = albumArt ?: trackArt
            Log.d(TAG, "Provider: lastfm | Track: $name | Artist: $artist | Result: ${if (result != null) "hit" else "miss"}")
            result
        } catch (e: Exception) {
            Log.e(CRASH_TAG, "Provider: lastfm | Track: $name | Artist: $artist | Request URL: $requestUrl | Exception during fetch/parse", e)
            null
        }
    }
}
