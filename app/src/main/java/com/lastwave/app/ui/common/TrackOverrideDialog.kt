package com.lastwave.app.ui.common

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.lastwave.app.data.artwork.ArtworkCandidate
import com.lastwave.app.data.local.DefaultPlayerMode
import com.lastwave.app.data.local.ExplicitHandling
import com.lastwave.app.data.local.LyricsProvider
import com.lastwave.app.data.local.OverridePriority
import com.lastwave.app.data.local.PlaylistOverride
import com.lastwave.app.data.local.TrackOverride
import com.lastwave.app.ui.player.LyricsSourceDialog
import com.lastwave.app.ui.settings.AudioSourceCandidate
import com.lastwave.app.ui.settings.TrackOverridesViewModel

/** Playlist scope for a per-song override opened from inside a playlist. */
data class PlaylistOverrideContext(
    val playlistId: String,
    val playlistTitle: String,
)

enum class TrackOverrideScope { GLOBAL, PLAYLIST }

internal fun fileDisplayName(context: Context, uri: Uri): String {
    val fromProvider = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    return fromProvider?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Lyrics file"
}

@Composable
private fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun OptionRow(
    title: String,
    subtitle: String,
    onClick: (() -> Unit)? = null,
    actionLabel: String? = null,
    action: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            Modifier.weight(1f).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (actionLabel != null && action != null) {
            TextButton(onClick = action) { Text(actionLabel) }
        }
    }
}

/**
 * Per-song escape hatches: this one track can differ from global / playlist
 * defaults for explicit handling, audio source, lyrics source/file, cover art,
 * video, Canvas and motion. When opened from a playlist the user can choose
 * whether the override applies everywhere or only in that playlist.
 */
@Composable
fun TrackOverrideDialog(
    track: TrackOverride,
    onDismiss: () -> Unit,
    playlistContext: PlaylistOverrideContext? = null,
    viewModel: TrackOverridesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var scope by remember(track.id, playlistContext?.playlistId) {
        mutableStateOf(if (playlistContext != null) TrackOverrideScope.PLAYLIST else TrackOverrideScope.GLOBAL)
    }
    val globalOverride = state.all.firstOrNull { it.id == track.id }
    val rowOverride = playlistContext?.let { ctx ->
        state.allPlaylistTracks.firstOrNull { it.playlistId == ctx.playlistId && it.track.id == track.id }?.track
    }
    val effectiveScope = if (playlistContext == null) TrackOverrideScope.GLOBAL else scope
    val source = when (effectiveScope) {
        TrackOverrideScope.GLOBAL -> globalOverride ?: track
        TrackOverrideScope.PLAYLIST -> rowOverride ?: TrackOverride(
            id = track.id,
            title = track.title,
            artist = track.artist,
        )
    }
    key(effectiveScope, source) {
        TrackOverrideEditor(
            base = track,
            source = source,
            playlistContext = playlistContext,
            scope = effectiveScope,
            onScopeChange = { scope = it },
            onDismiss = onDismiss,
            viewModel = viewModel,
        )
    }
}

@Composable
private fun TrackOverrideEditor(
    base: TrackOverride,
    source: TrackOverride,
    playlistContext: PlaylistOverrideContext?,
    scope: TrackOverrideScope,
    onScopeChange: (TrackOverrideScope) -> Unit,
    onDismiss: () -> Unit,
    viewModel: TrackOverridesViewModel,
) {
    val context = LocalContext.current
    val candidates by viewModel.artworkCandidates.collectAsStateWithLifecycle()
    val audioCandidates by viewModel.audioCandidates.collectAsStateWithLifecycle()
    val audioLoading by viewModel.audioCandidatesLoading.collectAsStateWithLifecycle()
    var videoDisabled by remember { mutableStateOf(source.videoDisabled) }
    var canvasDisabled by remember { mutableStateOf(source.canvasDisabled) }
    var animationsDisabled by remember { mutableStateOf(source.animationsDisabled) }
    var defaultPlayMode by remember { mutableStateOf(source.defaultPlayMode) }
    var selectedArtwork by remember { mutableStateOf(source.preferredArtworkUrl) }
    var lyricsProviderId by remember { mutableStateOf(source.lyricsProviderId) }
    var customLyricsUri by remember { mutableStateOf(source.customLyricsUri) }
    var customLyricsName by remember { mutableStateOf(source.customLyricsName) }
    var explicitPreference by remember { mutableStateOf(source.explicitPreference) }
    var preferredAudioVideoId by remember { mutableStateOf(source.preferredAudioVideoId) }
    var preferredAudioUrl by remember { mutableStateOf(source.preferredAudioUrl) }
    var preferredAudioMime by remember { mutableStateOf(source.preferredAudioMime) }
    var preferredAudioLabel by remember { mutableStateOf(source.preferredAudioLabel) }
    var showLyricsPicker by remember { mutableStateOf(false) }
    var showAudioPicker by remember { mutableStateOf(false) }
    val allowsExtras = scope == TrackOverrideScope.GLOBAL

    LaunchedEffect(base.id, base.title, base.artist) {
        viewModel.clearArtworkCandidates()
        viewModel.loadArtworkCandidates(base.title, base.artist)
    }
    val lyricsPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            customLyricsUri = uri.toString()
            customLyricsName = fileDisplayName(context, uri)
        }
    }

    @Composable
    fun toggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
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
    fun sectionLabel(text: String) {
        Text(
            text,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
        )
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
        title = {
            Text(
                when (scope) {
                    TrackOverrideScope.GLOBAL -> "Per-song settings"
                    TrackOverrideScope.PLAYLIST -> "Playlist-only song settings"
                },
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    base.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    base.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                if (playlistContext != null) {
                    sectionLabel("Applies to")
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        item {
                            ChoiceChip(
                                label = "Everywhere",
                                selected = scope == TrackOverrideScope.GLOBAL,
                                onClick = { onScopeChange(TrackOverrideScope.GLOBAL) },
                            )
                        }
                        item {
                            ChoiceChip(
                                label = "Only in ${playlistContext.playlistTitle.ifBlank { "this playlist" }}",
                                selected = scope == TrackOverrideScope.PLAYLIST,
                                onClick = { onScopeChange(TrackOverrideScope.PLAYLIST) },
                            )
                        }
                    }
                    if (scope == TrackOverrideScope.PLAYLIST) {
                        Text(
                            "Only applies while this playlist is playing. It beats both the song override and the playlist settings.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                sectionLabel("Audio source")
                OptionRow(
                    title = "Audio source",
                    subtitle = when {
                        !preferredAudioUrl.isNullOrBlank() -> preferredAudioLabel?.takeIf { it.isNotBlank() } ?: "Custom audio URL"
                        !preferredAudioVideoId.isNullOrBlank() -> (preferredAudioLabel?.takeIf { it.isNotBlank() } ?: "YouTube video") + " · $preferredAudioVideoId"
                        else -> "Automatic (best verified source)"
                    },
                    actionLabel = "Change",
                    action = { showAudioPicker = true },
                )

                sectionLabel("Explicit & clean")
                Text(
                    "When this song plays, use clean or explicit. Default follows the playlist / global setting; a clean version is found automatically when possible.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                val handlingOptions = listOf<Pair<String, ExplicitHandling?>>("Default" to null) +
                    ExplicitHandling.entries.map { it.title to it }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(handlingOptions) { option ->
                        ChoiceChip(
                            label = option.first,
                            selected = explicitPreference == option.second,
                            onClick = { explicitPreference = option.second },
                        )
                    }
                }

                sectionLabel("Lyrics")
                val pickedLyricsProvider = lyricsProviderId
                    ?.let(LyricsProvider::fromId)
                    ?.takeIf { it != LyricsProvider.AUTO }
                    ?: LyricsProvider.AUTO
                OptionRow(
                    title = "Lyrics source",
                    subtitle = pickedLyricsProvider.title,
                    actionLabel = "Change",
                    action = { showLyricsPicker = true },
                )
                OptionRow(
                    title = "Lyrics file",
                    subtitle = customLyricsName?.takeIf { it.isNotBlank() }
                        ?: customLyricsUri?.takeIf { it.isNotBlank() }
                        ?: "Automatic (use the lyrics source)",
                    actionLabel = if (customLyricsUri.isNullOrBlank()) "Choose" else null,
                    action = { lyricsPicker.launch(arrayOf("text/*", "application/octet-stream", "*/*")) },
                )
                if (!customLyricsUri.isNullOrBlank()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { lyricsPicker.launch(arrayOf("text/*", "application/octet-stream", "*/*")) }) {
                            Text("Replace file")
                        }
                        TextButton(onClick = {
                            customLyricsUri = null
                            customLyricsName = null
                        }) { Text("Use automatic") }
                    }
                }
                Text(
                    "A chosen .lrc or .txt file is pinned for this song and used before every online lyrics provider.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (allowsExtras) {
                    sectionLabel("Cover art")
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
                }

                sectionLabel("Player look")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(DefaultPlayerMode.entries) { mode ->
                        ChoiceChip(
                            label = mode.label,
                            selected = defaultPlayMode == mode,
                            onClick = { defaultPlayMode = mode },
                        )
                    }
                }
                toggleRow("Disable video", "No synced video for this song", videoDisabled) { videoDisabled = it }
                toggleRow("Disable Canvas", "No looping Canvas artwork", canvasDisabled) { canvasDisabled = it }
                toggleRow("Reduce motion", "Static backgrounds and no beat sync", animationsDisabled) { animationsDisabled = it }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val updated = source.copy(
                    videoDisabled = videoDisabled,
                    canvasDisabled = canvasDisabled,
                    animationsDisabled = animationsDisabled,
                    defaultPlayMode = defaultPlayMode,
                    preferredArtworkUrl = if (allowsExtras) selectedArtwork else source.preferredArtworkUrl,
                    lyricsProviderId = lyricsProviderId,
                    explicitPreference = explicitPreference,
                    preferredAudioVideoId = preferredAudioVideoId,
                    preferredAudioUrl = preferredAudioUrl,
                    preferredAudioMime = preferredAudioMime,
                    preferredAudioLabel = preferredAudioLabel,
                    customLyricsUri = customLyricsUri,
                    customLyricsName = customLyricsName,
                )
                if (scope == TrackOverrideScope.PLAYLIST && playlistContext != null) {
                    viewModel.savePlaylistTrack(playlistContext.playlistId, playlistContext.playlistTitle, updated)
                } else {
                    viewModel.save(updated)
                }
                viewModel.clearArtworkCandidates()
                viewModel.clearAudioCandidates()
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = {
                viewModel.clearArtworkCandidates()
                viewModel.clearAudioCandidates()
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
                lyricsProviderId = provider.id.takeIf { provider != LyricsProvider.AUTO }
                showLyricsPicker = false
            },
            onTryAnotherSource = { showLyricsPicker = false },
            onDismiss = { showLyricsPicker = false },
        )
    }
    if (showAudioPicker) {
        AudioSourcePickerDialog(
            currentVideoId = preferredAudioVideoId,
            currentUrl = preferredAudioUrl,
            currentLabel = preferredAudioLabel,
            candidates = audioCandidates,
            loading = audioLoading,
            onLoadCandidates = { viewModel.loadAudioCandidates(base.title, base.artist, null) },
            onSelect = { candidate ->
                when {
                    candidate == null -> {
                        preferredAudioVideoId = null
                        preferredAudioUrl = null
                        preferredAudioMime = null
                        preferredAudioLabel = null
                    }
                    candidate.videoId != null -> {
                        preferredAudioVideoId = candidate.videoId
                        preferredAudioUrl = null
                        preferredAudioMime = null
                        preferredAudioLabel = candidate.label.take(80)
                    }
                    candidate.url != null -> {
                        preferredAudioVideoId = null
                        preferredAudioUrl = candidate.url
                        preferredAudioMime = candidate.mime
                        preferredAudioLabel = candidate.label.take(80)
                    }
                }
                showAudioPicker = false
            },
            onDismiss = {
                viewModel.clearAudioCandidates()
                showAudioPicker = false
            },
        )
    }
}

/**
 * Manual audio source chooser: real candidates found across YouTube Music,
 * YouTube, Audius and SoundCloud, plus free-form video id / direct URL entry.
 */
@Composable
private fun AudioSourcePickerDialog(
    currentVideoId: String?,
    currentUrl: String?,
    currentLabel: String?,
    candidates: List<AudioSourceCandidate>,
    loading: Boolean,
    onLoadCandidates: () -> Unit,
    onSelect: (AudioSourceCandidate?) -> Unit,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(Unit) { onLoadCandidates() }
    var manualVideoId by remember { mutableStateOf("") }
    var manualUrl by remember { mutableStateOf("") }
    val isAutomatic = currentVideoId.isNullOrBlank() && currentUrl.isNullOrBlank()
    val currentKey = when {
        !currentVideoId.isNullOrBlank() -> "yt:$currentVideoId"
        !currentUrl.isNullOrBlank() -> candidates.firstOrNull { it.url == currentUrl }?.key ?: "url:$currentUrl"
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose audio source") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    "Pick the exact upload or URL to play for this song. Manual picks bypass automatic matching and clean-version lookup.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AudioCandidateRow(
                    title = "Automatic (best verified source)",
                    subtitle = "Onyx chooses YouTube / lossless / Audius / SoundCloud",
                    selected = isAutomatic,
                    onClick = { onSelect(null) },
                )
                if (loading) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("Looking for sources across YouTube, Audius and SoundCloud…", style = MaterialTheme.typography.bodySmall)
                    }
                } else if (candidates.isEmpty()) {
                    Text(
                        "No automatic candidates found. Enter a YouTube video id or a direct audio URL below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                }
                candidates.forEach { candidate ->
                    AudioCandidateRow(
                        title = candidate.label,
                        subtitle = candidate.subtitle,
                        selected = currentKey == candidate.key,
                        onClick = { onSelect(candidate) },
                    )
                }
                Text(
                    "Manual entry",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 10.dp),
                )
                OutlinedTextField(
                    value = manualVideoId,
                    onValueChange = { manualVideoId = it.trim() },
                    label = { Text("YouTube video id") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    enabled = manualVideoId.length >= 6,
                    onClick = {
                        onSelect(
                            AudioSourceCandidate(
                                key = "yt:$manualVideoId",
                                kind = "youtube",
                                label = "Manual YouTube video · $manualVideoId",
                                subtitle = "Pinned YouTube video id",
                                videoId = manualVideoId,
                            ),
                        )
                    },
                    modifier = Modifier.align(Alignment.End),
                ) { Text("Use video id") }
                OutlinedTextField(
                    value = manualUrl,
                    onValueChange = { manualUrl = it.trim() },
                    label = { Text("Direct audio URL (mp3, m4a, m3u8…)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    enabled = manualUrl.startsWith("http://") || manualUrl.startsWith("https://"),
                    onClick = {
                        onSelect(
                            AudioSourceCandidate(
                                key = "url:$manualUrl",
                                kind = "url",
                                label = "Custom URL · ${manualUrl.take(48)}",
                                subtitle = "Direct audio URL",
                                url = manualUrl,
                                mime = com.lastwave.app.playback.guessAudioMimeType(manualUrl),
                            ),
                        )
                    },
                    modifier = Modifier.align(Alignment.End),
                ) { Text("Use URL") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun AudioCandidateRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f) else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = onClick, modifier = Modifier.size(30.dp))
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Playlist-wide settings: every per-song option can be set once here and
 * applies to every song while this playlist plays. The priority chips decide
 * whether these beat each song's own override or the other way around.
 */
@Composable
fun PlaylistOverrideDialog(
    playlistId: String,
    playlistTitle: String,
    onDismiss: () -> Unit,
    viewModel: TrackOverridesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val stored = state.allPlaylists.firstOrNull { it.id == playlistId }
    val context = LocalContext.current
    var videoDisabled by remember(stored, playlistId) { mutableStateOf(stored?.videoDisabled == true) }
    var canvasDisabled by remember(stored, playlistId) { mutableStateOf(stored?.canvasDisabled == true) }
    var animationsDisabled by remember(stored, playlistId) { mutableStateOf(stored?.animationsDisabled == true) }
    var defaultPlayMode by remember(stored, playlistId) { mutableStateOf(stored?.defaultPlayMode ?: DefaultPlayerMode.FOLLOW_GLOBAL) }
    var lyricsProviderId by remember(stored, playlistId) { mutableStateOf(stored?.lyricsProviderId) }
    var explicitPreference by remember(stored, playlistId) { mutableStateOf(stored?.explicitPreference) }
    var customLyricsUri by remember(stored, playlistId) { mutableStateOf(stored?.customLyricsUri) }
    var customLyricsName by remember(stored, playlistId) { mutableStateOf(stored?.customLyricsName) }
    var showLyricsPicker by remember { mutableStateOf(false) }
    val lyricsPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            customLyricsUri = uri.toString()
            customLyricsName = fileDisplayName(context, uri)
        }
    }

    @Composable
    fun toggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Playlist settings") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    playlistTitle.ifBlank { "This playlist" },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "Applies to every song while this playlist plays. Per-song overrides and playlist-only song overrides can still differ.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text(
                    "Override priority",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 10.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OverridePriority.entries.forEach { priority ->
                        ChoiceChip(
                            label = priority.label,
                            selected = state.priority == priority,
                            onClick = { viewModel.setPriority(priority) },
                        )
                    }
                }
                Text(
                    state.priority.subtitle + ". A song customized only inside this playlist always wins.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text(
                    "Explicit & clean",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 10.dp),
                )
                val handlingOptions = listOf<Pair<String, ExplicitHandling?>>("Default" to null) +
                    ExplicitHandling.entries.map { it.title to it }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(handlingOptions) { option ->
                        ChoiceChip(
                            label = option.first,
                            selected = explicitPreference == option.second,
                            onClick = { explicitPreference = option.second },
                        )
                    }
                }

                Text(
                    "Lyrics",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 10.dp),
                )
                val pickedProvider = lyricsProviderId
                    ?.let(LyricsProvider::fromId)
                    ?.takeIf { it != LyricsProvider.AUTO }
                    ?: LyricsProvider.AUTO
                OptionRow(
                    title = "Lyrics source",
                    subtitle = pickedProvider.title,
                    actionLabel = "Change",
                    action = { showLyricsPicker = true },
                )
                OptionRow(
                    title = "Lyrics file",
                    subtitle = customLyricsName?.takeIf { it.isNotBlank() }
                        ?: customLyricsUri?.takeIf { it.isNotBlank() }
                        ?: "Automatic (use the lyrics source)",
                    actionLabel = if (customLyricsUri.isNullOrBlank()) "Choose" else null,
                    action = { lyricsPicker.launch(arrayOf("text/*", "application/octet-stream", "*/*")) },
                )
                if (!customLyricsUri.isNullOrBlank()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { lyricsPicker.launch(arrayOf("text/*", "application/octet-stream", "*/*")) }) {
                            Text("Replace file")
                        }
                        TextButton(onClick = {
                            customLyricsUri = null
                            customLyricsName = null
                        }) { Text("Use automatic") }
                    }
                }

                Text(
                    "Player look",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 10.dp),
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(DefaultPlayerMode.entries) { mode ->
                        ChoiceChip(
                            label = mode.label,
                            selected = defaultPlayMode == mode,
                            onClick = { defaultPlayMode = mode },
                        )
                    }
                }
                toggleRow("Disable video", "No synced video for songs in this playlist", videoDisabled) { videoDisabled = it }
                toggleRow("Disable Canvas", "No looping Canvas artwork in this playlist", canvasDisabled) { canvasDisabled = it }
                toggleRow("Reduce motion", "Static backgrounds and no beat sync", animationsDisabled) { animationsDisabled = it }
                Text(
                    "Tip: open a song's ⋮ menu inside this playlist → Per-song settings to make a rule that only applies to that song while this playlist plays.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                viewModel.savePlaylist(
                    PlaylistOverride(
                        id = playlistId,
                        title = playlistTitle,
                        videoDisabled = videoDisabled,
                        canvasDisabled = canvasDisabled,
                        animationsDisabled = animationsDisabled,
                        defaultPlayMode = defaultPlayMode,
                        lyricsProviderId = lyricsProviderId,
                        explicitPreference = explicitPreference,
                        customLyricsUri = customLyricsUri,
                        customLyricsName = customLyricsName,
                    ),
                )
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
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
                lyricsProviderId = provider.id.takeIf { provider != LyricsProvider.AUTO }
                showLyricsPicker = false
            },
            onTryAnotherSource = { showLyricsPicker = false },
            onDismiss = { showLyricsPicker = false },
        )
    }
}
