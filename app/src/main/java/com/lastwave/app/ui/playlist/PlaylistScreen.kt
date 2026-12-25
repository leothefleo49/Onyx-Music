package com.lastwave.app.ui.playlist

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import com.lastwave.app.R
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.playlist.SavedPlaylist
import com.lastwave.app.data.playlist.LIKED_SONGS_MODE
import com.lastwave.app.data.playlist.LOCAL_SONGS_MODE
import com.lastwave.app.data.playlist.isYouTubeOnly
import com.lastwave.app.playback.toPlayableTrack
import com.lastwave.app.ui.common.ArtworkImage
import com.lastwave.app.ui.common.ExpressiveHeader
import com.lastwave.app.ui.common.HeaderActionIcon
import com.lastwave.app.ui.common.PlaylistCover
import com.lastwave.app.ui.common.TopCurvedSectionClipShape
import com.lastwave.app.ui.common.TrackContextMenuSheet
import com.lastwave.app.ui.common.TrackMenuCapabilities
import com.lastwave.app.ui.common.TrackMenuTarget
import com.lastwave.app.ui.common.adaptiveContentWidth
import com.lastwave.app.ui.shell.FloatingNavDefaults
import com.lastwave.app.ui.theme.ExpressivePillShape
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Faithful port of playlist.js's saved-playlists screen (§4): card list
 * backed by Room via PlaylistViewModel, expand/collapse with lazy track
 * rendering, the "just generated" regenerate bar, export bottom sheet
 * (CSV/M3U), Generate Similar, and delete — plus the shared track context
 * menu (§1.7) with Copy + Delete Scrobble enabled (this screen's full
 * capability set, matching the original's playlist.js menu exactly).
 */

private enum class PlaylistFilter(val label: String) {
    ALL("All"),
    GENERATED("Generated"),
    YTMUSIC("YT Music"),
    SPOTIFY("Spotify"),
    IMPORTED("Imported"),
    PINNED("Pinned"),
}

private sealed interface LibraryCardItem {
    val stableKey: String
    val sortTitle: String
    val isPinned: Boolean
    val isUnifiedLiked: Boolean
    val recencyMs: Long
    val createdMs: Long
    val trackCount: Int

    data class Saved(
        val playlist: SavedPlaylist,
        override val recencyMs: Long,
    ) : LibraryCardItem {
        override val stableKey: String = "pl_${playlist.id}_${playlist.remotePlaylistId ?: "local"}"
        override val sortTitle: String = playlist.title.lowercase()
        override val isPinned: Boolean = playlist.isPinned
        override val isUnifiedLiked: Boolean = playlist.mode == LIKED_SONGS_MODE
        override val createdMs: Long = playlist.createdAtMillis
        override val trackCount: Int = playlist.remoteTrackCount ?: playlist.tracks.size
    }

    data class Spotify(
        val playlist: com.lastwave.app.data.playlist.SpotifyUserPlaylist,
        override val recencyMs: Long,
    ) : LibraryCardItem {
        override val stableKey: String = "sp_${playlist.id}"
        override val sortTitle: String = playlist.name.lowercase()
        override val isPinned: Boolean = playlist.id == "liked"
        override val isUnifiedLiked: Boolean = false
        override val createdMs: Long = playlist.createdAtMillis ?: 0L
        override val trackCount: Int = playlist.trackCount ?: 0
    }
}

/**
 * Sort timestamp for a library card in DATE_DESC: latest play time from any of
 * [keys], falling back to the playlist's own created/added date. Shared by the
 * Onyx/YT cards and the live Spotify cards so a newly added Spotify playlist
 * ranks by its addedAt date at the top of the library instead of sinking to the
 * bottom with a recency of 0.
 */
internal fun libraryRecencyMs(
    recencyMap: Map<String, Long>,
    createdAtMs: Long?,
    vararg keys: String?,
): Long {
    var best = createdAtMs?.takeIf { it > 0L } ?: 0L
    for (key in keys) {
        if (key.isNullOrBlank()) continue
        val played = recencyMap[key] ?: 0L
        if (played > best) best = played
    }
    return best
}

private fun connectedShape(index: Int, count: Int): RoundedCornerShape {
    val outer = 24.dp
    val inner = 6.dp
    return RoundedCornerShape(
        topStart = if (index == 0) outer else inner,
        bottomStart = if (index == 0) outer else inner,
        topEnd = if (index == count - 1) outer else inner,
        bottomEnd = if (index == count - 1) outer else inner,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistScreen(
    onOpenPlaylist: (Long) -> Unit = {},
    onOpenFeedPlaylist: (String) -> Unit = {},
    onOpenGenerator: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenFriends: () -> Unit = {},
    onOpenExternalImportLink: () -> Unit = {},
    viewModel: PlaylistViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val musicPlayer = com.lastwave.app.ui.player.LocalMusicPlayer.current
    val playbackState by musicPlayer.listPlaybackState.collectAsStateWithLifecycle()
    val addToPlaylist = com.lastwave.app.ui.player.LocalAddToPlaylist.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by rememberSaveable { mutableStateOf(PlaylistFilter.ALL) }
    var coverEditorPlaylistId by remember { mutableStateOf<Long?>(null) }
    var coverPickerPlaylistId by remember { mutableStateOf<Long?>(null) }
    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val playlistId = coverPickerPlaylistId
        if (uri != null && playlistId != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            viewModel.setCustomCover(playlistId, uri.toString())
        }
        coverPickerPlaylistId = null
    }

    // Lightweight live auto-sync (3s cooldown) whenever Library becomes visible so
    // playlist changes made in Spotify or YouTube Music appear within seconds.
    LifecycleResumeEffect(Unit) {
        viewModel.syncLiveIfStale()
        onPauseOrDispose { }
    }

    var menuTarget by remember { mutableStateOf<Pair<Long, GeneratedTrack>?>(null) }
    var selectedPlaylists by remember { mutableStateOf(setOf<Long>()) }
    var showMultipleDeleteConfirm by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .adaptiveContentWidth(maxWidth = 860.dp)
                .align(Alignment.TopCenter),
        ) {
            var sortMenuExpanded by remember { mutableStateOf(false) }
            ExpressiveHeader(
                title = if (selectedPlaylists.isNotEmpty()) stringResource(R.string.pl_selected_count, selectedPlaylists.size) else stringResource(R.string.pl_title),
                subtitle = if (selectedPlaylists.isNotEmpty()) {
                    stringResource(R.string.pl_select_more_hint)
                } else {
                    val headerSaved = remember(state.playlists) {
                        state.playlists.filter { pl ->
                            pl.mode != LOCAL_SONGS_MODE &&
                                pl.remotePlaylistId?.let { com.lastwave.app.data.playlist.PlaylistImportManager.isYtLikedId(it) } != true
                        }
                    }
                    val headerSpotify = remember(state.spotifyPlaylists, state.isSpotifySyncEnabled) {
                        if (state.isSpotifySyncEnabled) state.spotifyPlaylists.filter { it.id != "liked" } else emptyList()
                    }
                    val totalPlaylistsCount = headerSaved.size + headerSpotify.size
                    val totalTracks = headerSaved.sumOf { it.remoteTrackCount ?: it.tracks.size } +
                        headerSpotify.sumOf { it.trackCount ?: 0 }
                    stringResource(R.string.pl_count_tracks, totalPlaylistsCount, totalTracks)
                },
                actions = {
                    if (selectedPlaylists.isNotEmpty()) {
                        IconButton(
                            onClick = { showMultipleDeleteConfirm = true },
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.pl_delete_selected_cd), tint = MaterialTheme.colorScheme.error)
                        }
                        HeaderActionIcon(
                            Icons.Filled.Close,
                            stringResource(R.string.pl_clear_selection_cd),
                        ) { selectedPlaylists = setOf() }
                    } else {
                        com.lastwave.app.ui.recognition.MusicRecognitionButton(key = "recognition_library")
                        // Link import lives once on this screen as the card below; no duplicate corner icon.
                        HeaderActionIcon(
                            Icons.Filled.Add,
                            stringResource(R.string.pl_create_cd),
                            viewModel::openCreateDialog,
                        )
                        HeaderActionIcon(Icons.Filled.Settings, "Settings", onOpenSettings)
                    }
                },
            )

            // Base pill container holding filter chips
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.75f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PlaylistFilter.entries.forEach { filter ->
                            val isSelected = selectedFilter == filter
                            Surface(
                                onClick = {
                                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                    selectedFilter = filter
                                },
                                shape = RoundedCornerShape(16.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent,
                                modifier = Modifier.height(34.dp),
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 12.dp),
                                ) {
                                    val chipTint = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        val icon = when (filter) {
                                            PlaylistFilter.ALL -> Icons.Filled.LibraryMusic
                                            PlaylistFilter.GENERATED -> Icons.Filled.AutoAwesome
                                            PlaylistFilter.YTMUSIC -> Icons.Filled.PlayCircle
                                            PlaylistFilter.SPOTIFY -> com.lastwave.app.ui.player.QualityGlyphs.Spotify
                                            PlaylistFilter.IMPORTED -> Icons.Filled.Download
                                            PlaylistFilter.PINNED -> Icons.Filled.PushPin
                                        }
                                        Icon(
                                            imageVector = icon,
                                            contentDescription = null,
                                            tint = chipTint,
                                            modifier = Modifier.size(15.dp),
                                        )
                                        Text(
                                            text = filter.label,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = chipTint,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Box {
                        Surface(
                            onClick = { sortMenuExpanded = true },
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier.height(34.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Sort,
                                    contentDescription = stringResource(R.string.pl_sort_cd),
                                    modifier = Modifier.size(15.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    stringResource(R.string.pl_sort_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        DropdownMenu(
                            expanded = sortMenuExpanded,
                            onDismissRequest = { sortMenuExpanded = false },
                            shape = RoundedCornerShape(22.dp),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            tonalElevation = 4.dp,
                            shadowElevation = 10.dp,
                            modifier = Modifier.padding(vertical = 4.dp),
                        ) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.pl_sort_newest)) }, onClick = { viewModel.setSortMode(PlaylistSortMode.DATE_DESC); sortMenuExpanded = false })
                            DropdownMenuItem(text = { Text(stringResource(R.string.pl_sort_oldest)) }, onClick = { viewModel.setSortMode(PlaylistSortMode.DATE_ASC); sortMenuExpanded = false })
                            DropdownMenuItem(text = { Text(stringResource(R.string.pl_sort_name)) }, onClick = { viewModel.setSortMode(PlaylistSortMode.NAME); sortMenuExpanded = false })
                            DropdownMenuItem(text = { Text(stringResource(R.string.pl_sort_track_count)) }, onClick = { viewModel.setSortMode(PlaylistSortMode.TRACK_COUNT); sortMenuExpanded = false })
                        }
                    }
                }
            }

            // Search Bar + Generator button matching Downloads tab design
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = {
                        Text(
                            "Search playlists...",
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Icon(Icons.Filled.Search, contentDescription = "Search", modifier = Modifier.size(20.dp))
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Filled.Clear, contentDescription = "Clear", modifier = Modifier.size(18.dp))
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp),
                )

                FilledTonalButton(
                    onClick = onOpenGenerator,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.heightIn(min = 52.dp),
                ) {
                    Icon(
                        Icons.Filled.AutoAwesome,
                        contentDescription = "Generator",
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        "Mix",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }

            val localSongsPlaylist = remember(state.playlists, searchQuery) {
                state.playlists.firstOrNull {
                    it.mode == LOCAL_SONGS_MODE && it.matchesPlaylistSearch(searchQuery)
                }
            }

            val filteredPlaylists = remember(state.playlists, state.savedServicesById, searchQuery, selectedFilter) {
                state.playlists
                    .filter { it.mode != LOCAL_SONGS_MODE && it.matchesPlaylistSearch(searchQuery) }
                    .filter { pl ->
                        // Hide the duplicate YT "Liked Yt Song" in ALL since Onyx's unified
                        // Liked Songs card merges Onyx + Spotify + YT Music + Local likes.
                        if (selectedFilter == PlaylistFilter.ALL) {
                            val isYtLiked = pl.remotePlaylistId?.let {
                                com.lastwave.app.data.playlist.PlaylistImportManager.isYtLikedId(it)
                            } == true
                            if (isYtLiked) return@filter false
                        }
                        com.lastwave.app.data.playlist.savedCardMatchesFilter(
                            filterName = selectedFilter.name,
                            mode = pl.mode,
                            isYouTubeOnly = pl.isYouTubeOnly,
                            isPinned = pl.isPinned,
                            services = state.savedServicesById[pl.id].orEmpty(),
                        )
                    }
            }

            val filteredSpotifyPlaylists = remember(state.spotifyPlaylists, state.linkedServicesBySpotifyId, searchQuery, selectedFilter) {
                state.spotifyPlaylists
                    .filter { pl ->
                        com.lastwave.app.data.playlist.spotifyCardMatchesFilter(
                            filterName = selectedFilter.name,
                            isSpotifyHome = pl.isFromSpotifyHome,
                            isSpotifyLiked = pl.id == "liked",
                            services = state.linkedServicesBySpotifyId[pl.id].orEmpty(),
                        )
                    }
                    .filter { pl -> searchQuery.isBlank() || pl.name.contains(searchQuery, ignoreCase = true) }
            }

            val effectiveSpotify = if (state.isSpotifySyncEnabled) filteredSpotifyPlaylists else emptyList()

            val unifiedItems = remember(
                filteredPlaylists,
                effectiveSpotify,
                state.sortMode,
                state.lastPlayedByKey,
            ) {
                val recency = state.lastPlayedByKey
                val savedItems = filteredPlaylists.map { pl ->
                    val key = if (pl.remotePlaylistId != null) {
                        com.lastwave.app.data.playlist.PlaylistRecencyStore.ytKey(pl.remotePlaylistId)
                    } else {
                        com.lastwave.app.data.playlist.PlaylistRecencyStore.localKey(pl.id)
                    }
                    val lastPlayed = libraryRecencyMs(
                        recencyMap = recency,
                        createdAtMs = pl.createdAtMillis,
                        key,
                        com.lastwave.app.data.playlist.PlaylistRecencyStore.titleKey(pl.title),
                    )
                    LibraryCardItem.Saved(pl, recencyMs = lastPlayed)
                }
                val spotifyItems = effectiveSpotify.map { pl ->
                    val key = com.lastwave.app.data.playlist.PlaylistRecencyStore.spotifyKey(pl.id)
                    // Newly added Spotify playlists carry their library addedAt date.
                    // Saved (Onyx / YT) items already use createdAt when never played;
                    // without this a new Spotify playlist had recency 0 and sank below
                    // every older local/YT list instead of appearing at the top.
                    val lastPlayed = libraryRecencyMs(
                        recencyMap = recency,
                        createdAtMs = pl.createdAtMillis,
                        key,
                        com.lastwave.app.data.playlist.PlaylistRecencyStore.titleKey(pl.name),
                    )
                    LibraryCardItem.Spotify(pl, recencyMs = lastPlayed)
                }
                val combined = savedItems + spotifyItems
                combined.sortedWith(
                    when (state.sortMode) {
                        PlaylistSortMode.DATE_DESC -> compareByDescending<LibraryCardItem> { it.isUnifiedLiked && it.isPinned }
                            .thenByDescending { it.isPinned }
                            .thenByDescending { it.recencyMs }
                            .thenBy { it.sortTitle }
                        PlaylistSortMode.DATE_ASC -> compareByDescending<LibraryCardItem> { it.isUnifiedLiked && it.isPinned }
                            .thenByDescending { it.isPinned }
                            .thenBy { it.createdMs }
                            .thenBy { it.sortTitle }
                        PlaylistSortMode.NAME -> compareByDescending<LibraryCardItem> { it.isUnifiedLiked && it.isPinned }
                            .thenByDescending { it.isPinned }
                            .thenBy { it.sortTitle }
                        PlaylistSortMode.TRACK_COUNT -> compareByDescending<LibraryCardItem> { it.isUnifiedLiked && it.isPinned }
                            .thenByDescending { it.isPinned }
                            .thenByDescending { it.trackCount }
                            .thenBy { it.sortTitle }
                    },
                )
            }
            val linkedLocalBySpotify = remember(state.linkedSpotifyByLocalId) {
                state.linkedSpotifyByLocalId.entries.associate { (localId, spotifyId) -> spotifyId to localId }
            }
            val downloadedCount by viewModel.downloadedCount.collectAsStateWithLifecycle()
            // Downloads lives here now (it left the Home/Stats headers): always
            // shown, except while a search for something else is typed.
            val showDownloadsCard = (searchQuery.isBlank() ||
                "downloads".contains(searchQuery.trim(), ignoreCase = true)) &&
                (selectedFilter == PlaylistFilter.ALL || selectedFilter == PlaylistFilter.IMPORTED)

            androidx.compose.material3.pulltorefresh.PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = viewModel::refreshLibrary,
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
            ) {
                when {
                    state.isLoading && state.playlists.isEmpty() && !state.isGenerating -> LoadingState()
                    // The Local songs / Downloads hero cards only belong to the All and Imported
                    // views; YT Music, Spotify, Generated and Pinned list their own playlists only.
                    (localSongsPlaylist == null || (selectedFilter != PlaylistFilter.ALL && selectedFilter != PlaylistFilter.IMPORTED)) &&
                        filteredPlaylists.isEmpty() && !state.isGenerating &&
                        effectiveSpotify.isEmpty() && (downloadedCount == 0 || !showDownloadsCard) -> EmptyState()
                    else -> LazyColumn(
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = FloatingNavDefaults.contentBottomPadding()),
                        verticalArrangement = Arrangement.spacedBy(com.lastwave.app.ui.common.GroupGap),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(TopCurvedSectionClipShape(horizontalInset = 16.dp, cornerRadius = 28.dp)),
                    ) {
                        if ((localSongsPlaylist != null || showDownloadsCard) &&
                            (selectedFilter == PlaylistFilter.ALL || selectedFilter == PlaylistFilter.IMPORTED)
                        ) {
                            item(key = "heroes_side_by_side", contentType = "heroes_side_by_side") {
                                Box(modifier = Modifier.animateItem()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (localSongsPlaylist != null) {
                                            Box(Modifier.weight(1f)) {
                                                LocalSongsHeroCard(
                                                    playlist = localSongsPlaylist,
                                                    isPlaying = playbackState.isPlaying,
                                                    playbackSource = playbackState.sourceLabel,
                                                    shape = if (showDownloadsCard) connectedShape(0, 2) else RoundedCornerShape(24.dp),
                                                    onClick = { onOpenPlaylist(localSongsPlaylist.id) },
                                                    onPlay = {
                                                        musicPlayer.playQueue(
                                                            localSongsPlaylist.tracks.map(GeneratedTrack::toPlayableTrack),
                                                            startIndex = 0,
                                                            sourceLabel = localSongsPlaylist.title,
                                                            enableRadioContinuation = false,
                                                            startShuffled = com.lastwave.app.playback.PlaylistShuffleMemory.isShuffled(
                                                                context,
                                                                localSongsPlaylist.id.toString(),
                                                            ),
                                                            sourcePlaylistId = localSongsPlaylist.id.toString(),
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                        if (showDownloadsCard) {
                                            Box(Modifier.weight(1f)) {
                                                DownloadsHeroCard(
                                                    downloadedCount = downloadedCount,
                                                    shape = if (localSongsPlaylist != null) connectedShape(1, 2) else RoundedCornerShape(24.dp),
                                                    onClick = viewModel::openDownloads,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (state.isGenerating) {
                            item(key = "generationProgress", contentType = "generationProgress") {
                                com.lastwave.app.ui.common.GenerationProgressCard(message = state.generatingMessage)
                            }
                        }

                        if (state.justSavedBannerVisible) {
                            item(key = "banner") {
                                LaunchedEffect(state.justSavedBannerVisible) {
                                    kotlinx.coroutines.delay(3000)
                                    viewModel.dismissJustSavedBanner()
                                }
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        "Playlist saved!",
                                        modifier = Modifier.padding(14.dp),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }

                        // Prompted/AI Spotify playlists sometimes only exist behind
                        // a Share link. Keep a one-tap manual link importer right on
                        // the Library screen instead of burying it in Settings.
                        if (state.isSpotifySyncEnabled &&
                            (selectedFilter == PlaylistFilter.ALL || selectedFilter == PlaylistFilter.SPOTIFY) &&
                            searchQuery.isBlank()
                        ) {
                            item(key = "spotify_link_import", contentType = "spotify_link_import") {
                                Surface(
                                    onClick = onOpenExternalImportLink,
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.82f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Link,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                text = "Import a Spotify playlist by link",
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Text(
                                                text = "Paste a link from Spotify (Share \u2192 Copy link) \u2014 works for prompted/AI, private or public playlists.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        val groupedPlaylistCount = unifiedItems.size

                        itemsIndexed(
                            items = unifiedItems,
                            key = { _, item -> item.stableKey },
                        ) { index, item ->
                            val position = com.lastwave.app.ui.common.groupPositionFor(index, groupedPlaylistCount)
                            Box(Modifier.animateItem()) {
                                when (item) {
                                    is LibraryCardItem.Spotify -> {
                                        val pl = item.playlist
                                        val spKey = com.lastwave.app.data.playlist.PlaylistRecencyStore.spotifyKey(pl.id)
                                        val isActiveSp = state.activePlaylistKey == spKey
                                        SpotifyPlaylistCard(
                                            playlist = pl,
                                            position = position,
                                            isPlaying = playbackState.isPlaying,
                                            playbackSource = playbackState.sourceLabel,
                                            isActivePlaylist = isActiveSp,
                                            linkedServices = state.linkedServicesBySpotifyId[pl.id].orEmpty(),
                                            onRefresh = viewModel::refreshLibrary,
                                            onManageSpotifySync = linkedLocalBySpotify[pl.id]?.let { localId ->
                                                { viewModel.openSpotifySyncDialog(localId) }
                                            },
                                            onClick = {
                                                val routeId = if (pl.id == "liked") "sp_liked" else "sp_${pl.id}"
                                                com.lastwave.app.ui.feed.FeedPlaylistDetailViewModel.primeMetadataHint(
                                                    playlistId = routeId,
                                                    title = pl.name,
                                                    author = pl.ownerName ?: "Spotify",
                                                    artworkUrl = pl.artworkUrl,
                                                )
                                                onOpenFeedPlaylist(routeId)
                                            },
                                        )
                                    }
                                    is LibraryCardItem.Saved -> {
                                        val playlist = item.playlist
                                        val isNewest = playlist.id == state.newestId
                                        val plKey = if (playlist.remotePlaylistId != null) {
                                            com.lastwave.app.data.playlist.PlaylistRecencyStore.ytKey(playlist.remotePlaylistId)
                                        } else {
                                            com.lastwave.app.data.playlist.PlaylistRecencyStore.localKey(playlist.id)
                                        }
                                        val isActiveSaved = state.activePlaylistKey == plKey
                                        PlaylistCard(
                                            playlist = playlist,
                                            services = state.savedServicesById[playlist.id].orEmpty(),
                                            isNewest = isNewest,
                                            position = position,
                                            isRegenerating = state.regeneratingId == playlist.id,
                                            currentTrack = playbackState.current,
                                            isPlaying = playbackState.isPlaying,
                                            playbackSource = playbackState.sourceLabel,
                                            isActivePlaylist = isActiveSaved,
                                            onClick = {
                                                if (selectedPlaylists.isNotEmpty()) {
                                                    selectedPlaylists = if (selectedPlaylists.contains(playlist.id)) selectedPlaylists - playlist.id else selectedPlaylists + playlist.id
                                                } else {
                                                    onOpenPlaylist(playlist.id)
                                                }
                                            },
                                            onExport = { viewModel.openExportSheet(playlist.id) },
                                            onRename = { viewModel.requestRename(playlist.id) },
                                            onEditCover = { coverEditorPlaylistId = playlist.id },
                                            onTogglePin = { viewModel.togglePinned(playlist.id) },
                                            onDownload = { viewModel.downloadPlaylist(playlist.id) },
                                            onRegenerate = {
                                                viewModel.regenerate(playlist.id) { newId ->
                                                    onOpenPlaylist(newId)
                                                }
                                            },
                                            onDelete = { viewModel.requestDelete(playlist.id) },
                                            onMakeLocal = { viewModel.makeLocal(playlist.id) },
                                            onPlay = {
                                                viewModel.markPlaylistPlayed(playlist)
                                                musicPlayer.playQueue(
                                                    playlist.tracks.map(GeneratedTrack::toPlayableTrack),
                                                    startIndex = 0,
                                                    sourceLabel = playlist.title,
                                                    startShuffled = com.lastwave.app.playback.PlaylistShuffleMemory.isShuffled(
                                                        context,
                                                        playlist.id.toString(),
                                                    ),
                                                    sourcePlaylistId = playlist.id.toString(),
                                                )
                                            },
                                            isSelected = selectedPlaylists.contains(playlist.id),
                                            onToggleSelect = {
                                                selectedPlaylists = if (selectedPlaylists.contains(playlist.id)) selectedPlaylists - playlist.id else selectedPlaylists + playlist.id
                                            },
                                            onSyncSpotify = if (
                                                !playlist.isYouTubeOnly &&
                                                playlist.mode != LIKED_SONGS_MODE &&
                                                playlist.mode != LOCAL_SONGS_MODE &&
                                                playlist.mode != com.lastwave.app.data.playlist.DETECTED_SONGS_MODE
                                            ) {
                                                { viewModel.openSpotifySyncDialog(playlist.id) }
                                            } else null,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showMultipleDeleteConfirm) {
            AlertDialog(
                onDismissRequest = { showMultipleDeleteConfirm = false },
                title = { Text(stringResource(R.string.pl_delete_multi_title)) },
                text = { Text(stringResource(R.string.pl_delete_multi_text, selectedPlaylists.size)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            viewModel.deleteMultiple(selectedPlaylists)
                            selectedPlaylists = setOf()
                            showMultipleDeleteConfirm = false
                        }
                    ) {
                        Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showMultipleDeleteConfirm = false }) { Text(stringResource(R.string.common_cancel)) }
                },
            )
        }

        state.spotifySyncTarget?.let { target ->
            SpotifyMirrorDialog(
                playlist = target,
                spotifyPlaylists = state.spotifyPlaylists,
                linkedSpotifyId = state.linkedSpotifyByLocalId[target.id],
                autoSync = state.spotifyAutoMirrorEnabled,
                busy = state.spotifyMirrorBusy,
                onLink = { spId -> viewModel.linkSpotifyPlaylist(target.id, spId) },
                onSyncNow = { viewModel.syncSpotifyPlaylistNow(target.id) },
                onUnlink = { viewModel.unlinkSpotifyPlaylist(target.id) },
                onAutoSyncChange = viewModel::setSpotifyPlaylistAutoSync,
                onDismiss = viewModel::dismissSpotifySyncDialog,
            )
        }

        state.toastMessage?.let { msg ->
            LaunchedEffect(msg) {
                kotlinx.coroutines.delay(3000)
                viewModel.dismissToast()
            }
            Surface(
                shape = ExpressivePillShape,
                color = MaterialTheme.colorScheme.inverseSurface,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = FloatingNavDefaults.contentBottomPadding() + 12.dp),
            ) {
                Text(msg, color = MaterialTheme.colorScheme.inverseOnSurface, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
            }
        }
    }

    // ── Export bottom sheet (§4.6) ──
    state.exportSheetForPlaylistId?.let { id ->
        ExportBottomSheet(
            onDismiss = viewModel::dismissExportSheet,
            onSaveCsv = { viewModel.exportSave(id, ExportFormat.CSV) },
            onSaveM3u = { viewModel.exportSave(id, ExportFormat.M3U) },
            onShareCsv = { viewModel.exportShare(id, ExportFormat.CSV) },
            onShareM3u = { viewModel.exportShare(id, ExportFormat.M3U) },
        )
    }

    // ── Delete confirm dialog ──
    if (state.deleteConfirmForPlaylistId != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissDeleteConfirm,
            title = { Text(stringResource(R.string.pl_delete_single_title)) },
            text = { Text(stringResource(R.string.pl_delete_undone)) },
            confirmButton = { TextButton(onClick = viewModel::confirmDelete) { Text(stringResource(R.string.common_delete)) } },
            dismissButton = { TextButton(onClick = viewModel::dismissDeleteConfirm) { Text(stringResource(R.string.common_cancel)) } },
        )
    }

    // ── Delete-scrobble authorization-required dialog ──
    if (state.createDialogVisible) {
        var title by remember(state.createDialogVisible) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = viewModel::dismissCreateDialog,
            title = { Text(stringResource(R.string.pl_create_title)) },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.pl_name_label)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.createCustomPlaylist(title) }, enabled = title.isNotBlank()) { Text(stringResource(R.string.common_create)) }
            },
            dismissButton = { TextButton(onClick = viewModel::dismissCreateDialog) { Text(stringResource(R.string.common_cancel)) } },
        )
    }

    state.renamePlaylistId?.let { playlistId ->
        val playlist = state.playlists.firstOrNull { it.id == playlistId }
        var title by remember(playlistId) { mutableStateOf(playlist?.title.orEmpty()) }
        AlertDialog(
            onDismissRequest = viewModel::dismissRename,
            title = { Text(stringResource(R.string.pl_rename_title)) },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.pl_name_label)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.renamePlaylist(title) }, enabled = title.isNotBlank()) { Text(stringResource(R.string.common_rename)) }
            },
            dismissButton = { TextButton(onClick = viewModel::dismissRename) { Text(stringResource(R.string.common_cancel)) } },
        )
    }

    coverEditorPlaylistId?.let { playlistId ->
        state.playlists.firstOrNull { it.id == playlistId }?.let { playlist ->
            AlertDialog(
                onDismissRequest = { coverEditorPlaylistId = null },
                title = { Text(stringResource(R.string.pl_cover_title)) },
                text = {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        PlaylistCover(playlist = playlist, modifier = Modifier.size(132.dp), cornerRadius = 26.dp)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            if (playlist.customCoverUri.isNullOrBlank()) {
                                stringResource(R.string.pl_cover_auto_desc)
                            } else {
                                stringResource(R.string.pl_cover_custom_desc)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            coverPickerPlaylistId = playlist.id
                            coverEditorPlaylistId = null
                            coverPicker.launch(arrayOf("image/*"))
                        },
                    ) {
                        Text(if (playlist.customCoverUri.isNullOrBlank()) stringResource(R.string.pl_choose_image) else stringResource(R.string.pl_change_image))
                    }
                },
                dismissButton = {
                    Row {
                        if (!playlist.customCoverUri.isNullOrBlank()) {
                            TextButton(
                                onClick = {
                                    viewModel.setCustomCover(playlist.id, null)
                                    coverEditorPlaylistId = null
                                },
                            ) { Text(stringResource(R.string.pl_use_automatic)) }
                        }
                        TextButton(onClick = { coverEditorPlaylistId = null }) { Text(stringResource(R.string.common_done)) }
                    }
                },
            )
        }
    }

    if (state.deleteScrobbleAuthRequired) {
        AlertDialog(
            onDismissRequest = viewModel::dismissDeleteScrobbleAuthRequired,
            title = { Text(stringResource(R.string.pl_scrobble_auth_title)) },
            text = { Text(stringResource(R.string.pl_scrobble_auth_text)) },
            confirmButton = { TextButton(onClick = viewModel::dismissDeleteScrobbleAuthRequired) { Text(stringResource(R.string.pl_scrobble_auth_ok)) } },
        )
    }

    // ── Shared track context menu (§1.7) ──
    menuTarget?.let { (playlistId, track) ->
        TrackContextMenuSheet(
            target = TrackMenuTarget.Track(track.name, track.artist, track.url),
            capabilities = TrackMenuCapabilities(showDeleteScrobble = true),
            playbackSourceLabel = state.playlists.firstOrNull { it.id == playlistId }?.title ?: "Playlists",
            onDismiss = { menuTarget = null },
            onDeleteScrobble = { name, artist -> viewModel.deleteScrobble(name, artist) },
            onRefreshArtwork = { viewModel.refreshArtwork(track.name, track.artist) },
        )
    }
}

private fun SavedPlaylist.matchesPlaylistSearch(query: String): Boolean =
    query.isBlank() ||
        title.contains(query, ignoreCase = true) ||
        tracks.any { t ->
            t.name.contains(query, ignoreCase = true) ||
                t.artist.contains(query, ignoreCase = true)
        }
