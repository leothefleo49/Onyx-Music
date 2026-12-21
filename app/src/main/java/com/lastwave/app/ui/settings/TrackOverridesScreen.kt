package com.lastwave.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lastwave.app.data.local.AlbumOverride
import com.lastwave.app.data.local.DefaultPlayerMode
import com.lastwave.app.data.local.OverridePriority
import com.lastwave.app.data.local.PlaylistOverride
import com.lastwave.app.data.local.PlaylistTrackOverride
import com.lastwave.app.data.local.TrackOverride

/**
 * Manage playback overrides: per-song, per-playlist, per-song-inside-one-playlist
 * and whole-album, plus which layer wins when a song and its playlist disagree.
 */
@Composable
fun TrackOverridesScreen(
    onBack: () -> Unit,
    viewModel: TrackOverridesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val toast by viewModel.toast.collectAsStateWithLifecycle()
    var selectedTab by remember { mutableIntStateOf(0) }

    LaunchedEffect(toast) {
        if (toast != null) {
            kotlinx.coroutines.delay(2_200L)
            viewModel.dismissToast()
        }
    }

    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Playback Overrides",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                "${state.all.size} songs • ${state.allPlaylists.size} playlists • " +
                                    "${state.allPlaylistTracks.size} in-playlist songs • ${state.allAlbums.size} albums",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    ScrollableTabRow(
                        selectedTabIndex = selectedTab,
                        edgePadding = 12.dp,
                    ) {
                        Tab(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            text = { Text("Songs (${state.all.size})") },
                        )
                        Tab(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            text = { Text("Playlists (${state.allPlaylists.size})") },
                        )
                        Tab(
                            selected = selectedTab == 2,
                            onClick = { selectedTab = 2 },
                            text = { Text("In playlists (${state.allPlaylistTracks.size})") },
                        )
                        Tab(
                            selected = selectedTab == 3,
                            onClick = { selectedTab = 3 },
                            text = { Text("Albums (${state.allAlbums.size})") },
                        )
                    }

                    // Priority selector: which layer wins when both a song and its
                    // playlist define the same setting.
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Song vs playlist:",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OverridePriority.entries.forEach { priority ->
                            val picked = state.priority == priority
                            Surface(
                                onClick = { viewModel.setPriority(priority) },
                                shape = RoundedCornerShape(10.dp),
                                color = if (picked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                            ) {
                                Text(
                                    priority.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (picked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                    Text(
                        state.priority.subtitle + ". A song customized only inside one playlist always wins for that playlist.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )

                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = state.query,
                        onValueChange = viewModel::setQuery,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        placeholder = { Text("Search title, playlist, artist or setting") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(18.dp),
                    )
                    Spacer(Modifier.height(8.dp))

                    when (selectedTab) {
                        0 -> OverrideList(
                            items = state.filtered,
                            emptyAll = "No per-song overrides yet.\nOpen any song's ⋮ menu → Per-song settings.",
                            emptyFiltered = "No matches",
                            key = { it.id },
                        ) { override ->
                            OverrideCard(
                                override = override,
                                onChange = viewModel::save,
                                onRemove = { viewModel.remove(override.id) },
                            )
                        }
                        1 -> OverrideList(
                            items = state.filteredPlaylists,
                            emptyAll = "No playlist overrides yet.\nOpen any playlist's ⋮ menu → Playlist settings.",
                            emptyFiltered = "No matches",
                            key = { it.id },
                        ) { override ->
                            PlaylistOverrideCard(
                                override = override,
                                onChange = viewModel::savePlaylist,
                                onRemove = { viewModel.removePlaylistOverride(override.id) },
                            )
                        }
                        2 -> OverrideList(
                            items = state.filteredPlaylistTracks,
                            emptyAll = "No playlist-only song overrides yet.\nInside a playlist: song ⋮ menu → Per-song settings → Only in this playlist.",
                            emptyFiltered = "No matches",
                            key = { it.id },
                        ) { override ->
                            PlaylistTrackOverrideCard(
                                override = override,
                                onChange = { viewModel.savePlaylistTrack(override.playlistId, override.playlistTitle, it.track) },
                                onRemove = { viewModel.removePlaylistTrackOverride(override.id) },
                            )
                        }
                        else -> OverrideList(
                            items = state.filteredAlbums,
                            emptyAll = "No album defaults yet.\nOpen any album and tap the sliders icon to set defaults for the whole album.",
                            emptyFiltered = "No matches",
                            key = { it.id },
                        ) { override ->
                            AlbumOverrideCard(
                                override = override,
                                onChange = viewModel::saveAlbum,
                                onRemove = { viewModel.removeAlbum(override.id) },
                            )
                        }
                    }
                }
                toast?.let { msg ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                        tonalElevation = 4.dp,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> OverrideList(
    items: List<T>,
    emptyAll: String,
    emptyFiltered: String,
    key: (T) -> Any,
    card: @Composable (T) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    emptyAll,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items, key = key) { item -> card(item) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OverrideCard(
    override: TrackOverride,
    onChange: (TrackOverride) -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OverrideHeader(
                title = override.title,
                subtitle = override.artist,
                label = TrackOverridesViewModel.settingLabel(override),
                onRemove = onRemove,
                removeDescription = "Remove override",
            )
            ModeChipRow(selected = override.defaultPlayMode) { mode ->
                onChange(override.copy(defaultPlayMode = mode))
            }
            OverrideToggle("Disable video", override.videoDisabled) {
                onChange(override.copy(videoDisabled = it))
            }
            OverrideToggle("Disable Canvas", override.canvasDisabled) {
                onChange(override.copy(canvasDisabled = it))
            }
            OverrideToggle("Reduce motion", override.animationsDisabled) {
                onChange(override.copy(animationsDisabled = it))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistOverrideCard(
    override: PlaylistOverride,
    onChange: (PlaylistOverride) -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OverrideHeader(
                title = override.title.ifBlank { "Playlist" },
                subtitle = "Playlist settings",
                label = TrackOverridesViewModel.playlistSettingLabel(override),
                onRemove = onRemove,
                removeDescription = "Remove playlist override",
            )
            ModeChipRow(selected = override.defaultPlayMode) { mode ->
                onChange(override.copy(defaultPlayMode = mode))
            }
            OverrideToggle("Disable video", override.videoDisabled) {
                onChange(override.copy(videoDisabled = it))
            }
            OverrideToggle("Disable Canvas", override.canvasDisabled) {
                onChange(override.copy(canvasDisabled = it))
            }
            OverrideToggle("Reduce motion", override.animationsDisabled) {
                onChange(override.copy(animationsDisabled = it))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistTrackOverrideCard(
    override: PlaylistTrackOverride,
    onChange: (PlaylistTrackOverride) -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OverrideHeader(
                title = override.track.title,
                subtitle = "${override.track.artist} • only in ${override.playlistTitle.ifBlank { "playlist" }}",
                label = TrackOverridesViewModel.settingLabel(override.track),
                onRemove = onRemove,
                removeDescription = "Remove playlist-only song override",
            )
            ModeChipRow(selected = override.track.defaultPlayMode) { mode ->
                onChange(override.copy(track = override.track.copy(defaultPlayMode = mode)))
            }
            OverrideToggle("Disable video", override.track.videoDisabled) {
                onChange(override.copy(track = override.track.copy(videoDisabled = it)))
            }
            OverrideToggle("Disable Canvas", override.track.canvasDisabled) {
                onChange(override.copy(track = override.track.copy(canvasDisabled = it)))
            }
            OverrideToggle("Reduce motion", override.track.animationsDisabled) {
                onChange(override.copy(track = override.track.copy(animationsDisabled = it)))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlbumOverrideCard(
    override: AlbumOverride,
    onChange: (AlbumOverride) -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OverrideHeader(
                title = override.album,
                subtitle = override.artist,
                label = TrackOverridesViewModel.albumSettingLabel(override),
                onRemove = onRemove,
                removeDescription = "Remove album override",
            )
            ModeChipRow(selected = override.defaultPlayMode) { mode ->
                onChange(override.copy(defaultPlayMode = mode))
            }
            OverrideToggle("Disable video", override.videoDisabled) {
                onChange(override.copy(videoDisabled = it))
            }
            OverrideToggle("Disable Canvas", override.canvasDisabled) {
                onChange(override.copy(canvasDisabled = it))
            }
            OverrideToggle("Reduce motion", override.animationsDisabled) {
                onChange(override.copy(animationsDisabled = it))
            }
        }
    }
}

@Composable
private fun OverrideHeader(
    title: String,
    subtitle: String,
    label: String,
    onRemove: () -> Unit,
    removeDescription: String,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        IconButton(onClick = onRemove) {
            Icon(Icons.Filled.Delete, contentDescription = removeDescription, tint = MaterialTheme.colorScheme.error)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModeChipRow(selected: DefaultPlayerMode, onSelect: (DefaultPlayerMode) -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DefaultPlayerMode.entries.forEach { mode ->
            val isPicked = mode == selected
            Surface(
                onClick = { onSelect(mode) },
                shape = RoundedCornerShape(10.dp),
                color = if (isPicked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
            ) {
                Text(
                    text = mode.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isPicked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun OverrideToggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.size(width = 46.dp, height = 28.dp))
    }
}
