package com.lastwave.app.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.lastwave.app.data.artwork.ArtworkNormalizer
import com.lastwave.app.data.playlist.SavedPlaylist

/** Custom/remote cover first, then the earliest track carrying real artwork metadata. */
@Composable
fun PlaylistCover(
    playlist: SavedPlaylist,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 14.dp,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(cornerRadius)
    val directCover = playlist.customCoverUri?.takeIf(String::isNotBlank)
        ?: playlist.remoteArtworkUrl?.takeIf(String::isNotBlank)
    var lastSuccessfulPainter by remember(playlist.id) { mutableStateOf<Painter?>(null) }
    var lastValidCover by remember(playlist.id) { mutableStateOf(directCover?.takeIf(String::isNotBlank)) }
    LaunchedEffect(directCover) {
        if (!directCover.isNullOrBlank()) {
            lastValidCover = directCover
        }
    }
    val effectiveCover = directCover?.takeIf(String::isNotBlank) ?: lastValidCover
    // A "collage:" custom cover stores 2–4 artwork URLs joined by "|", so the
    // user can build a Spotify-style mosaic straight from the playlist's own
    // song art without generating a bitmap.
    val collageUrls = remember(effectiveCover) {
        effectiveCover?.takeIf { it.startsWith("collage:") }
            ?.removePrefix("collage:")
            ?.split("|")
            ?.filter { it.isNotBlank() }
            ?.take(4)
            .orEmpty()
    }
    var customCoverFailed by remember(effectiveCover) { mutableStateOf(false) }

    val automaticTrack = remember(playlist.tracks) {
        playlist.tracks.firstOrNull { ArtworkNormalizer.isRealImage(it.artworkUrl) }
            ?: playlist.tracks.firstOrNull()
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Filled.MusicNote,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (collageUrls.size >= 2) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f)) {
                    CollageCell(collageUrls.getOrNull(0), Modifier.weight(1f))
                    CollageCell(collageUrls.getOrNull(1), Modifier.weight(1f))
                }
                if (collageUrls.size > 2) {
                    Row(Modifier.weight(1f)) {
                        CollageCell(collageUrls.getOrNull(2), Modifier.weight(1f))
                        CollageCell(collageUrls.getOrNull(3), Modifier.weight(1f))
                    }
                }
            }
        } else if (!effectiveCover.isNullOrBlank() && (!customCoverFailed || lastSuccessfulPainter != null)) {
            val imageRequest = remember(effectiveCover, context) {
                ImageRequest.Builder(context)
                    .data(effectiveCover)
                    .size(240)
                    .crossfade(false)
                    .build()
            }
            AsyncImage(
                model = imageRequest,
                contentDescription = "${playlist.title} cover",
                contentScale = ContentScale.Crop,
                placeholder = lastSuccessfulPainter,
                error = lastSuccessfulPainter,
                onSuccess = { lastSuccessfulPainter = it.painter },
                onError = { customCoverFailed = true },
                modifier = Modifier.fillMaxSize(),
            )
        } else if (automaticTrack != null) {
            ArtworkImage(
                name = automaticTrack.name,
                artist = automaticTrack.artist,
                embeddedUrl = automaticTrack.artworkUrl,
                fallbackIcon = Icons.Filled.MusicNote,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun CollageCell(url: String?, modifier: Modifier = Modifier) {
    if (url.isNullOrBlank()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        )
    } else {
        val context = LocalContext.current
        AsyncImage(
            model = remember(url, context) {
                ImageRequest.Builder(context).data(url).size(240).crossfade(false).build()
            },
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier.fillMaxSize(),
        )
    }
}
