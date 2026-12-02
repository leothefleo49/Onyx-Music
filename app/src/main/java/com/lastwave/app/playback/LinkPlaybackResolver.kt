package com.lastwave.app.playback

import android.content.Intent
import android.net.Uri
import android.util.Log
import com.lastwave.app.data.generate.isLocalAudioPath
import com.lastwave.app.data.localmusic.LocalMusicLibrary
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.data.playlist.SpotifyPlaylistImporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "LinkPlaybackResolver"

@Singleton
class LinkPlaybackResolver @Inject constructor(
    private val musicPlayer: MusicPlayer,
    private val innerTube: InnerTubeMusicApi,
    private val http: OkHttpClient,
    private val localMusicLibrary: LocalMusicLibrary,
    private val spotifyPlaylistImporter: SpotifyPlaylistImporter,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    fun handleIntent(intent: Intent?): Boolean {
        if (intent == null) return false

        val action = intent.action
        val dataUri = intent.data
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)

        val rawTarget = when {
            action == Intent.ACTION_VIEW && dataUri != null -> dataUri.toString()
            action == Intent.ACTION_SEND && !sharedText.isNullOrBlank() -> extractUrlOrText(sharedText)
            dataUri != null -> dataUri.toString()
            else -> null
        } ?: return false

        scope.launch {
            resolveAndPlay(rawTarget)
        }
        return true
    }

    private fun extractUrlOrText(text: String): String {
        val trimmed = text.trim()
        val urlRegex = Regex("(https?://[^\\s]+)")
        val match = urlRegex.find(trimmed)
        return match?.value ?: trimmed
    }

    suspend fun resolveAndPlay(target: String) = withContext(Dispatchers.IO) {
        val clean = target.trim()
        Log.d(TAG, "Resolving incoming target for direct playback: $clean")

        try {
            when {
                // 0. Device-local audio files ("Open With" content:// or file://)
                isLocalAudioPath(clean) -> resolveLocalAudio(clean)

                // 1. YouTube & YouTube Music URLs
                isYouTubeUrl(clean) -> resolveYouTube(clean)

                // 2. Spotify URLs
                isSpotifyUrl(clean) -> resolveSpotify(clean)

                // 3. Plain search query shared to app
                clean.isNotBlank() -> resolveGenericQuery(clean)

                else -> Unit
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Never eat cancellation — it would keep a cancelled resolve
            // "running" and mask structured shutdown.
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve link for playback: $clean", e)
        }
    }

    private suspend fun resolveLocalAudio(target: String) {
        val uri = if (target.startsWith("/")) Uri.fromFile(java.io.File(target)) else Uri.parse(target)
        val generated = localMusicLibrary.inspectAudioUri(uri)
        val playable = generated.toPlayableTrack()
        withContext(Dispatchers.Main) {
            musicPlayer.play(playable, sourceLabel = "Device Audio", startRadio = false)
        }
    }

    private fun isYouTubeUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("youtube.com") || lower.contains("youtu.be") || lower.contains("music.youtube")
    }

    private fun isSpotifyUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("spotify.com") || lower.contains("spotify.link")
    }

    private suspend fun resolveYouTube(url: String) {
        // A) Playlist URL
        if (url.contains("list=")) {
            val playlist = innerTube.fetchPlaylist(url)
            if (playlist != null && playlist.tracks.isNotEmpty()) {
                val playableList = playlist.tracks.map { it.toPlayable() }
                withContext(Dispatchers.Main) {
                    musicPlayer.playQueue(playableList, startIndex = 0, sourceLabel = playlist.title)
                }
                return
            }
        }

        // B) Direct Song / Video URL
        val videoId = extractYouTubeVideoId(url)
        if (!videoId.isNullOrBlank()) {
            val songDetails = innerTube.fetchSongDetails(videoId)
            val playable = if (songDetails != null) {
                songDetails.toPlayable()
            } else {
                val tracks = innerTube.searchSongs(videoId, limit = 1)
                val matched = tracks.firstOrNull { it.videoId == videoId }
                    ?: innerTube.searchSongs(url, limit = 1).firstOrNull()

                if (matched != null) {
                    matched.toPlayable()
                } else {
                    PlayableTrack(
                        title = "YouTube Stream",
                        artist = "YouTube Music",
                        artworkUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
                        videoId = videoId,
                    )
                }
            }

            withContext(Dispatchers.Main) {
                musicPlayer.play(playable, sourceLabel = "YouTube Music", startRadio = true)
            }
        }
    }

    private fun extractYouTubeVideoId(url: String): String? {
        val clean = url.trim()
        if (clean.contains("youtu.be/")) {
            return clean.substringAfter("youtu.be/").substringBefore('?').substringBefore('&').substringBefore('/')
        }
        if (clean.contains("v=")) {
            return clean.substringAfter("v=").substringBefore('&').substringBefore('#')
        }
        if (clean.contains("/watch/")) {
            return clean.substringAfter("/watch/").substringBefore('?').substringBefore('&')
        }
        if (clean.contains("/shorts/")) {
            return clean.substringAfter("/shorts/").substringBefore('?').substringBefore('&')
        }
        return null
    }

    private suspend fun resolveSpotify(url: String) {
        // 0. If this is a Spotify playlist link, resolve and play the playlist directly
        if (url.contains("/playlist/")) {
            val playlist = runCatching { spotifyPlaylistImporter.fetchPlaylist(url) }.getOrNull()
            if (playlist != null && playlist.rows.isNotEmpty()) {
                val playableList = playlist.rows.map { row ->
                    PlayableTrack(
                        title = row.title,
                        artist = row.artist.ifBlank { "Spotify" },
                        album = row.album,
                        artworkUrl = row.artworkUrl ?: playlist.artworkUrl,
                        durationMs = row.durationMs,
                        isrc = row.isrc,
                        spotifyId = row.spotifyId,
                        previewUrl = row.previewUrl,
                    )
                }
                withContext(Dispatchers.Main) {
                    musicPlayer.playQueue(playableList, startIndex = 0, sourceLabel = playlist.title)
                }
                return
            }
        }

        // 1. Prefer full Spotify Web API track metadata (gives exact duration, ISRC, previewUrl)
        val fullTrack = runCatching { spotifyPlaylistImporter.fetchTrackMetadata(url) }.getOrNull()
        var title = fullTrack?.title.orEmpty()
        var artist = fullTrack?.artist.orEmpty()
        var album = fullTrack?.album
        var artworkUrl: String? = fullTrack?.artworkUrl
        val expectedDurationMs = fullTrack?.durationMs
        val isrc = fullTrack?.isrc
        val spotifyId = fullTrack?.spotifyId
        val previewUrl = fullTrack?.previewUrl

        // 2. Fall back to Spotify's public oEmbed service if unauthenticated or unavailable
        if (title.isBlank()) {
            val oembedUrl = "https://open.spotify.com/oembed?url=${Uri.encode(url)}"
            val request = Request.Builder()
                .url(oembedUrl)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                .build()

            val response = runCatching { http.newCall(request).execute() }.getOrNull()
            // use{} guarantees the connection returns to the pool even when the
            // body is abandoned; without it a failed parse leaked the socket.
            val jsonString = response?.use { it.body?.string().orEmpty() } ?: ""

            if (jsonString.isNotBlank()) {
                runCatching {
                    val obj = json.parseToJsonElement(jsonString).jsonObject
                    val rawTitle = obj["title"]?.jsonPrimitive?.content.orEmpty()
                    artworkUrl = artworkUrl ?: obj["thumbnail_url"]?.jsonPrimitive?.content

                    if (rawTitle.contains(" - ")) {
                        title = rawTitle.substringBefore(" - ").trim()
                        artist = rawTitle.substringAfter(" - ").trim()
                    } else if (rawTitle.contains(" by ")) {
                        title = rawTitle.substringBefore(" by ").trim()
                        artist = rawTitle.substringAfter(" by ").trim()
                    } else {
                        title = rawTitle
                        artist = obj["author_name"]?.jsonPrimitive?.content.orEmpty()
                    }
                }
            }
        }

        if (title.isBlank()) {
            title = url.substringAfterLast('/').substringBefore('?')
        }

        // Match the song with exact high quality audio, honoring Spotify's exact duration
        val match = runCatching {
            innerTube.findBestMatch(
                title = title,
                artist = artist,
                expectedDurationMs = expectedDurationMs,
            )
        }.getOrNull()
        val playable = if (match != null) {
            PlayableTrack(
                title = title.ifBlank { match.title },
                artist = artist.ifBlank { match.artist },
                album = album ?: match.album,
                artworkUrl = artworkUrl ?: match.artworkUrl,
                videoId = match.videoId,
                durationMs = expectedDurationMs ?: match.durationSeconds?.takeIf { it > 0 }?.times(1_000L),
                isrc = isrc,
                spotifyId = spotifyId,
                previewUrl = previewUrl,
            )
        } else {
            PlayableTrack(
                title = title,
                artist = artist.ifBlank { "Spotify" },
                album = album,
                artworkUrl = artworkUrl,
                durationMs = expectedDurationMs,
                isrc = isrc,
                spotifyId = spotifyId,
                previewUrl = previewUrl,
            )
        }

        withContext(Dispatchers.Main) {
            musicPlayer.play(playable, sourceLabel = "Spotify Link", startRadio = true)
        }
    }

    private suspend fun resolveGenericQuery(query: String) {
        val clean = query.trim()
        val parsedPair = when {
            clean.contains(" - ") -> clean.substringBefore(" - ").trim() to clean.substringAfter(" - ").trim()
            clean.contains(" — ") -> clean.substringBefore(" — ").trim() to clean.substringAfter(" — ").trim()
            clean.contains(" by ") -> clean.substringBefore(" by ").trim() to clean.substringAfter(" by ").trim()
            else -> null
        }
        val matched = parsedPair?.let { (title, artist) ->
            innerTube.findBestMatchOrNull(title = title, artist = artist)
        } ?: innerTube.searchSongs(clean, limit = 5).firstOrNull() ?: return
        withContext(Dispatchers.Main) {
            musicPlayer.play(matched.toPlayable(), sourceLabel = "Shared Song", startRadio = true)
        }
    }

    private fun YouTubeMusicTrack.toPlayable(): PlayableTrack = PlayableTrack(
        title = title,
        artist = artist,
        album = album,
        artworkUrl = artworkUrl,
        videoId = videoId,
        durationMs = durationSeconds?.takeIf { it > 0 }?.times(1_000L),
    )
}
