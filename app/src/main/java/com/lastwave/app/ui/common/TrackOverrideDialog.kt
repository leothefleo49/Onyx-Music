package com.lastwave.app.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.lastwave.app.data.artwork.ArtworkCandidate
import com.lastwave.app.data.local.ExplicitHandling
import com.lastwave.app.data.local.LyricsProvider
import com.lastwave.app.data.local.TrackOverride
import com.lastwave.app.ui.player.LyricsSourceDialog
import com.lastwave.app.ui.settings.TrackOverridesViewModel

/** Per-song escape hatches: this one track can differ from global video,
 *  canvas, motion and cover-art defaults. */
@Composable
fun TrackOverrideDialog(
    track: TrackOverride,
    onDismiss: () -> Unit,
    viewModel: TrackOverridesViewModel = hiltViewModel(),
) {
    var videoDisabled by remember(track.id) { mutableStateOf(track.videoDisabled) }
    var canvasDisabled by remember(track.id) { mutableStateOf(track.canvasDisabled) }
    var animationsDisabled by remember(track.id) { mutableStateOf(track.animationsDisabled) }
    var selectedArtwork by remember(track.id, track.preferredArtworkUrl) {
        mutableStateOf(track.preferredArtworkUrl)
    }
    var lyricsProviderId by remember(track.id, track.lyricsProviderId) {
        mutableStateOf(track.lyricsProviderId)
    }
    var explicitPreference by remember(track.id, track.explicitPreference) {
        mutableStateOf(track.explicitPreference)
    }
    var showLyricsPicker by remember(track.id) { mutableStateOf(false) }
    val candidates by viewModel.artworkCandidates.collectAsStateWithLifecycle()

    LaunchedEffect(track.id, track.title, track.artist) {
        viewModel.clearArtworkCandidates()
        viewModel.loadArtworkCandidates(track.title, track.artist)
    }

    @Composable
    fun row(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }

    @Composable
    fun coverChoice(label: String, url: String?, selected: Boolean, onClick: () -> Unit) {
        Column(
            modifier = Modifier
                .width(78.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onClick)
                .padding(3.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(66.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .then(
                        if (selected) {
                            Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp))
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (url.isNullOrBlank()) {
                    Icon(
                        Icons.Filled.MusicNote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(26.dp),
                    )
                } else {
                    AsyncImage(
                        model = url,
                        contentDescription = label,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().size(66.dp),
                    )
                }
            }
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Per-song settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    track.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    track.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                Text("Cover art", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Pin the cover you want. Onyx keeps it instead of switching when another provider answers later.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item(key = "automatic_cover") {
                        coverChoice(
                            label = "Automatic",
                            url = null,
                            selected = selectedArtwork.isNullOrBlank(),
                            onClick = { selectedArtwork = null },
                        )
                    }
                    items(candidates, key = ArtworkCandidate::url) { candidate ->
                        coverChoice(
                            label = candidate.provider,
                            url = candidate.url,
                            selected = selectedArtwork == candidate.url,
                            onClick = { selectedArtwork = candidate.url },
                        )
                    }
                }
                if (candidates.isEmpty()) {
                    Text(
                        "Looking for alternate covers…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
                    )
                }
                Text(
                    "Explicit handling",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Text(
                    "This song only. Default follows the global setting; a clean version is found automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                val handlingOptions = listOf<Pair<String, ExplicitHandling?>>("Default" to null) +
                    ExplicitHandling.entries.map { it.title to it }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(handlingOptions) { option ->
                        val selected = explicitPreference == option.second
                        Surface(
                            onClick = { explicitPreference = option.second },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                        ) {
                            Text(
                                option.first,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
                val pickedLyricsProvider = lyricsProviderId
                    ?.let(LyricsProvider::fromId)
                    ?.takeIf { it != LyricsProvider.AUTO }
                    ?: LyricsProvider.AUTO
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Lyrics source", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            pickedLyricsProvider.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { showLyricsPicker = true }) { Text("Change") }
                }
                row("Disable video", "No synced video for this song", videoDisabled) { videoDisabled = it }
                row("Disable Canvas", "No looping Canvas artwork", canvasDisabled) { canvasDisabled = it }
                row("Reduce motion", "Static backgrounds and no beat sync", animationsDisabled) { animationsDisabled = it }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                viewModel.save(
                    track.copy(
                        videoDisabled = videoDisabled,
                        canvasDisabled = canvasDisabled,
                        animationsDisabled = animationsDisabled,
                        preferredArtworkUrl = selectedArtwork,
                        lyricsProviderId = lyricsProviderId,
                        explicitPreference = explicitPreference,
                    ),
                )
                viewModel.clearArtworkCandidates()
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = {
                viewModel.clearArtworkCandidates()
                onDismiss()
            }) { Text("Cancel") }
        },
    )
    if (showLyricsPicker) {
        LyricsSourceDialog(
            currentSource = null,
            currentProvider = lyricsProviderId
                ?.let(LyricsProvider::fromId)
                ?.takeIf { it != LyricsProvider.AUTO }
                ?: LyricsProvider.AUTO,
            onSelectProvider = { provider ->
                lyricsProviderId = provider.id
                    .takeIf { provider != LyricsProvider.AUTO }
                showLyricsPicker = false
            },
            onTryAnotherSource = { showLyricsPicker = false },
            onDismiss = { showLyricsPicker = false },
        )
    }
}
