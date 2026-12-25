package com.lastwave.app.playback

import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.LocalAudioFormats

internal fun PlayableTrack.toGeneratedTrack() = GeneratedTrack(
    name = title,
    artist = artist,
    artworkUrl = artworkUrl,
    album = album,
    trackNumber = trackNumber,
    durationMs = durationMs,
    isrc = isrc,
    spotifyId = spotifyId,
    previewUrl = previewUrl,
    // A song with a YouTube id keeps its canonical YouTube URL even while it is playing
    // from a downloaded local copy. Storing the download's file:// path used to break
    // playlists as soon as the file moved and made the song unmatchable on YouTube Music
    // / Spotify ("Vibey Yet Upbeat": 8 of 15 tracks stored `/storage/...%20...` paths and
    // failed with ERROR_CODE_IO_FILE_NOT_FOUND). Local playback still happens
    // automatically: the player resolves downloaded copies from the downloads table first.
    // Pure device-local files (no videoId) keep their decoded storage path / content URI.
    url = if (!videoId.isNullOrBlank()) {
        "https://music.youtube.com/watch?v=$videoId"
    } else {
        LocalAudioFormats.normalizeLocalAudioUrl(playbackUrl).orEmpty()
    },
    isExplicit = isExplicit,
)
