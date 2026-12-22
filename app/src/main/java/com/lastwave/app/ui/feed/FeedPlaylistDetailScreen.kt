package com.lastwave.app.ui.feed

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.playback.toPlayableTrack
import com.lastwave.app.data.music.YouTubePlaylistResult
import com.lastwave.app.ui.common.ArtworkImage
import com.lastwave.app.ui.common.ExpressiveGroupTrackRow
import com.lastwave.app.ui.common.ExpressiveHeader
import com.lastwave.app.ui.common.GlassHeaderLayout
import com.lastwave.app.ui.common.ExpressiveLoadingIndicator
import com.lastwave.app.ui.common.GroupGap
import com.lastwave.app.ui.common.groupPositionFor
import com.lastwave.app.ui.common.safeDrawingBottomPadding
import com.lastwave.app.ui.common.adaptiveContentWidth
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.ui.common.TrackContextMenuSheet
import com.lastwave.app.ui.common.TrackMenuCapabilities
import com.lastwave.app.ui.common.TrackMenuTarget
import com.lastwave.app.ui.common.TrackMiniTrayData
import com.lastwave.app.ui.common.TrackMiniTraySheet
import com.lastwave.app.ui.player.LocalMiniPlayerScrollClearance

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun FeedPlaylistDetailScreen(
    playlistId: String,
    onBack: () -> Unit,
    viewModel: FeedPlaylistDetailViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val skipInsights by viewModel.skipInsights.collectAsStateWithLifecycle()
    var pausedAtElapsedMs by remember(playlistId) { mutableStateOf(0L) }

    LaunchedEffect(playlistId) {
        viewModel.load(playlistId)
    }

    // Only refresh when the user left for >= 25s and returns to a live synced playlist
    // (never force-reload after a quick sheet/player bounce!).
    LifecycleResumeEffect(playlistId) {
        val pausedAt = pausedAtElapsedMs
        if (pausedAt > 0L) {
            pausedAtElapsedMs = 0L
            val awayMs = android.os.SystemClock.elapsedRealtime() - pausedAt
            val isLiveUserPlaylist = playlistId.startsWith("sp_") ||
                playlistId.startsWith("spotify:") ||
                playlistId == "yt_liked" ||
                playlistId == "yt_recent" ||
                playlistId == "LM"
            if (isLiveUserPlaylist && awayMs >= 4_000L) {
                viewModel.load(playlistId, force = true)
            }
        }
        onPauseOrDispose {
            pausedAtElapsedMs = android.os.SystemClock.elapsedRealtime()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        val playlist = (state as? FeedPlaylistDetailUiState.Success)?.playlist
        GlassHeaderLayout(
            modifier = Modifier
                .fillMaxSize()
                .adaptiveContentWidth(maxWidth = 860.dp),
            header = { headerModifier, headerBackdrop ->
        ExpressiveHeader(
            modifier = headerModifier,
            backdrop = headerBackdrop,
            title = playlist?.title?.takeIf(String::isNotBlank) ?: "Playlist",
            subtitle = playlist?.author?.takeIf { it.isNotBlank() }
                ?: when {
                    playlistId.startsWith("sp_") || playlistId.startsWith("spotify") -> "Spotify"
                    playlistId.startsWith("dz_") || playlistId.startsWith("deezer:") -> "Deezer"
                    else -> "YouTube Music"
                },
            onBack = onBack,
            actions = {
                com.lastwave.app.ui.common.HeaderActionIcon(
                    icon = Icons.Filled.Refresh,
                    contentDescription = "Refresh playlist",
                    onClick = { viewModel.load(playlistId, force = true) },
                )
            },
        )
            },
        ) { headerInset ->
        val isRefreshing = (state as? FeedPlaylistDetailUiState.Success)?.isLoadingMore == true
        androidx.compose.material3.pulltorefresh.PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = { viewModel.load(playlistId, force = true) },
            modifier = Modifier.fillMaxSize(),
        ) {
        Column(Modifier.fillMaxSize()) {
        when (val current = state) {
            FeedPlaylistDetailUiState.Loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    ExpressiveLoadingIndicator(message = stringResource(R.string.fpd_opening))
                }
            }

            is FeedPlaylistDetailUiState.Error -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.MusicNote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(44.dp),
                    )
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(18.dp))
                    FilledTonalButton(onClick = { viewModel.load(playlistId) }) {
                        Text(stringResource(R.string.fpd_retry))
                    }
                }
            }

            is FeedPlaylistDetailUiState.Success -> {
                // Status rows sit above the list, so they need the inset themselves.
                if (current.isLoadingMore || current.loadError != null) Spacer(Modifier.height(headerInset))
                if (current.isLoadingMore) {
                    Text(stringResource(R.string.fpd_loading_more), modifier = Modifier.padding(horizontal = 16.dp))
                }
                if (current.loadError != null) {
                    FilledTonalButton(onClick = { viewModel.load(playlistId, force = true) }) {
                        Text(stringResource(if (current.playlist.isComplete) R.string.fpd_retry else R.string.fpd_incomplete))
                    }
                }
                val downloadedIdentities by viewModel.downloadedIdentities.collectAsStateWithLifecycle()
                PlaylistContent(
                    playlist = current.playlist,
                    onPlay = { tracks, index, shuffled, preserveStart -> viewModel.playTracks(tracks, index, shuffled, preserveStartIndex = preserveStart) },
                    onSave = viewModel::saveToLibrary,
                    onUnsave = viewModel::unsaveFromLibrary,
                    onDownloadAll = viewModel::downloadAll,
                    onRemoveDownloads = viewModel::removeDownloads,
                    downloadedIdentities = downloadedIdentities,
                    isSaving = current.isSaving,
                    savedToLibrary = current.savedToLibrary,
                    saveError = current.saveError,
                    skipInsights = skipInsights,
                    topInset = if (current.isLoadingMore || current.loadError != null) 0.dp else headerInset,
                )
            }
        }
        }
        }
        }
    }
}

enum class OnlinePlaylistSort(val labelRes: Int) {
    DEFAULT(R.string.pd_sort_custom),
    TITLE(R.string.pd_sort_name),
    ARTIST(R.string.pd_sort_artist),
    DURATION(R.string.pd_sort_playtime),
}

private object OnlinePlaylistSortMemory {
    private const val PREFS = "online_playlist_sort_prefs"
    private const val GLOBAL_KEY = "global_last_sort"

    fun load(context: android.content.Context, playlistId: String): Pair<OnlinePlaylistSort, Boolean> {
        val prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        val raw = prefs.getString(playlistId, null) ?: prefs.getString(GLOBAL_KEY, null) ?: return OnlinePlaylistSort.DEFAULT to true
        val sort = OnlinePlaylistSort.entries.firstOrNull { it.name == raw.substringBefore(':') } ?: return OnlinePlaylistSort.DEFAULT to true
        return sort to (raw.substringAfter(':', "asc") != "desc")
    }

    fun save(context: android.content.Context, playlistId: String, sort: OnlinePlaylistSort, ascending: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit()
        val serialized = "${sort.name}:${if (ascending) "asc" else "desc"}"
        prefs.putString(playlistId, serialized)
        prefs.putString(GLOBAL_KEY, serialized)
        prefs.apply()
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun PlaylistContent(
    playlist: YouTubePlaylistResult,
    onPlay: (List<YouTubeMusicTrack>, Int, Boolean, Boolean) -> Unit,
    onSave: () -> Unit,
    onUnsave: () -> Unit,
    onDownloadAll: (List<YouTubeMusicTrack>) -> Int,
    onRemoveDownloads: (List<YouTubeMusicTrack>) -> Int,
    downloadedIdentities: Set<String> = emptySet(),
    isSaving: Boolean,
    savedToLibrary: Boolean,
    saveError: String?,
    skipInsights: com.lastwave.app.data.repository.PlaylistSkipInsights? = null,
    topInset: androidx.compose.ui.unit.Dp = 0.dp,
) {
    val context = LocalContext.current
    val musicPlayer = com.lastwave.app.ui.player.LocalMusicPlayer.current
    val playbackState by musicPlayer.chromeState.collectAsStateWithLifecycle()
    val isThisPlaylistActive = playbackState.sourceLabel == playlist.title
    val shuffleMemoryKey = playlist.id
    var shuffleRequested by remember(playlist.id) {
        mutableStateOf(com.lastwave.app.playback.PlaylistShuffleMemory.isShuffled(context, shuffleMemoryKey))
    }
    val shuffleOn = if (isThisPlaylistActive) playbackState.shuffleEnabled else shuffleRequested
    LaunchedEffect(isThisPlaylistActive, playbackState.shuffleEnabled, playlist.id) {
        if (isThisPlaylistActive) {
            shuffleRequested = playbackState.shuffleEnabled
            com.lastwave.app.playback.PlaylistShuffleMemory.setShuffled(
                context,
                shuffleMemoryKey,
                playbackState.shuffleEnabled,
            )
        }
    }
    var showRemoveDownloadsConfirm by remember(playlist.id) { mutableStateOf(false) }
    var showUnsaveConfirm by remember(playlist.id) { mutableStateOf(false) }
    val savedSort = remember(playlist.id) { OnlinePlaylistSortMemory.load(context, playlist.id) }
    var sortMode by remember(playlist.id) { mutableStateOf(savedSort.first) }
    var sortAscending by remember(playlist.id) { mutableStateOf(savedSort.second) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showSkipInsightsSheet by remember(playlist.id) { mutableStateOf(false) }

    val displayedTracks = remember(playlist.tracks, sortMode, sortAscending) {
        if (sortMode == OnlinePlaylistSort.DEFAULT) {
            if (sortAscending) playlist.tracks else playlist.tracks.reversed()
        } else {
            when (sortMode) {
                OnlinePlaylistSort.TITLE -> playlist.tracks.sortedWith(
                    if (sortAscending) compareBy { it.title.lowercase() } else compareByDescending { it.title.lowercase() }
                )
                OnlinePlaylistSort.ARTIST -> playlist.tracks.sortedWith(
                    if (sortAscending) compareBy({ it.artist.lowercase() }, { it.title.lowercase() })
                    else compareByDescending<YouTubeMusicTrack> { it.artist.lowercase() }.thenBy { it.title.lowercase() }
                )
                OnlinePlaylistSort.DURATION -> playlist.tracks.sortedWith(
                    compareBy<YouTubeMusicTrack> { (it.durationSeconds ?: 0) == 0 }
                        .then(if (sortAscending) compareBy { it.durationSeconds ?: 0 } else compareByDescending { it.durationSeconds ?: 0 })
                )
                OnlinePlaylistSort.DEFAULT -> playlist.tracks
            }
        }
    }

    // Persistent "all downloaded" highlight derived from the real downloads
    // table: survives closing/reopening the app and clears itself when tracks
    // are added or downloads removed.
    val allDownloadsComplete = remember(displayedTracks, downloadedIdentities) {
        com.lastwave.app.data.download.areAllPlaylistTracksDownloaded(
            displayedTracks.map { track ->
                com.lastwave.app.data.download.PlaylistDownloadCheck(
                    title = track.title,
                    artist = track.artist,
                    isLocal = false,
                )
            },
            downloadedIdentities,
        )
    }

    var menuTrack by remember { mutableStateOf<YouTubeMusicTrack?>(null) }
    // Long-press (deep press) opens the mini tray; 3-dot keeps the full sheet.
    var miniTrayIndex by remember { mutableStateOf<Int?>(null) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = 20.dp + topInset,
            bottom = 24.dp + LocalMiniPlayerScrollClearance.current + safeDrawingBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(GroupGap),
    ) {
        item(key = "hero") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ArtworkImage(
                    name = playlist.title,
                    artist = playlist.author.orEmpty(),
                    embeddedUrl = playlist.artworkUrl ?: playlist.tracks.firstOrNull()?.artworkUrl,
                    fallbackIcon = if (playlist.id == "yt_liked") Icons.Filled.Favorite else Icons.Filled.MusicNote,
                    modifier = Modifier
                        .size(196.dp)
                        .clip(RoundedCornerShape(26.dp)),
                )
                Spacer(Modifier.height(18.dp))
                Text(
                    text = playlist.title.ifBlank { "Playlist" },
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = listOfNotNull(
                        playlist.author?.takeIf(String::isNotBlank),
                        "${playlist.tracks.size} tracks",
                    ).joinToString(" \u2022 "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(18.dp))
                // Synced Spotify / YouTube Music library playlists are ALREADY in the user's
                // library — never show a confusing "Save to library" button on them, and use
                // the same polished circular action bar + Play FAB as AlbumDetailScreen.
                val isAlreadySynced = playlist.id.startsWith("sp_") ||
                    playlist.id.startsWith("spotify:") ||
                    playlist.id == "yt_liked" ||
                    playlist.id == "yt_recent"

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilledTonalIconButton(
                            onClick = {
                                if (isThisPlaylistActive) {
                                    val next = !playbackState.shuffleEnabled
                                    musicPlayer.setShuffleEnabled(next)
                                    shuffleRequested = next
                                    com.lastwave.app.playback.PlaylistShuffleMemory.setShuffled(context, shuffleMemoryKey, next)
                                } else {
                                    val next = !shuffleRequested
                                    shuffleRequested = next
                                    com.lastwave.app.playback.PlaylistShuffleMemory.setShuffled(context, shuffleMemoryKey, next)
                                }
                            },
                            enabled = displayedTracks.isNotEmpty(),
                            shape = CircleShape,
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = if (shuffleOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = if (shuffleOn) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary,
                            ),
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                Icons.Filled.Shuffle,
                                contentDescription = stringResource(R.string.feed_shuffle),
                                modifier = Modifier.size(21.dp),
                            )
                        }

                        FilledTonalIconButton(
                            onClick = {
                                if (allDownloadsComplete) {
                                    showRemoveDownloadsConfirm = true
                                } else {
                                    val count = onDownloadAll(displayedTracks)
                                    if (count > 0) {
                                        android.widget.Toast.makeText(
                                            context,
                                            "Downloading $count tracks",
                                            android.widget.Toast.LENGTH_SHORT,
                                        ).show()
                                    } else {
                                        android.widget.Toast.makeText(
                                            context,
                                            "All tracks are already downloaded",
                                            android.widget.Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            },
                            enabled = displayedTracks.isNotEmpty(),
                            shape = CircleShape,
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = if (allDownloadsComplete) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                            ),
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                if (allDownloadsComplete) Icons.Filled.DownloadDone else Icons.Filled.Download,
                                contentDescription = "Download all tracks",
                                tint = if (allDownloadsComplete) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(21.dp),
                            )
                        }

                        if (!isAlreadySynced) {
                            FilledTonalIconButton(
                                onClick = {
                                    if (savedToLibrary) showUnsaveConfirm = true else onSave()
                                },
                                enabled = !isSaving && displayedTracks.isNotEmpty(),
                                shape = CircleShape,
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = if (savedToLibrary) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                                ),
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    if (savedToLibrary) Icons.Filled.Check else Icons.Filled.BookmarkAdd,
                                    contentDescription = if (savedToLibrary) "Saved to library" else "Save to library",
                                    tint = if (savedToLibrary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(21.dp),
                                )
                            }
                        }

                        FilledTonalIconButton(
                            onClick = {
                                com.lastwave.app.util.ShareHelper.sharePlaylist(
                                    context = context,
                                    playlistTitle = playlist.title.ifBlank { "Playlist" },
                                    playlistId = playlist.id,
                                    tracksPreview = displayedTracks.take(10).map { t ->
                                        PlayableTrack(title = t.title, artist = t.artist, album = t.album, videoId = t.videoId)
                                    },
                                )
                            },
                            shape = CircleShape,
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            ),
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                Icons.Filled.Share,
                                contentDescription = "Share playlist",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(21.dp),
                            )
                        }
                    }

                    Surface(
                        // When this playlist is already the active queue, the
                        // hero button must resume/pause, not rebuild the queue
                        // from track 0 (which wiped the user's place and edits).
                        onClick = {
                            if (isThisPlaylistActive) {
                                musicPlayer.togglePlayPause()
                            } else {
                                onPlay(displayedTracks, 0, shuffleOn, true)
                            }
                        },
                        enabled = displayedTracks.isNotEmpty(),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        shadowElevation = 6.dp,
                        modifier = Modifier.size(56.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                if (isThisPlaylistActive && playbackState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (isThisPlaylistActive && playbackState.isPlaying) "Pause" else stringResource(R.string.home_play),
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                    }
                }
                if (isAlreadySynced) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (playlist.id.startsWith("sp_") || playlist.id.startsWith("spotify:")) {
                            "Synced with your Spotify library"
                        } else {
                            "Synced with your YouTube Music library"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                saveError?.let { message ->
                    Spacer(Modifier.height(6.dp))
                    Text(message, color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "TRACKS (${displayedTracks.size})",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Box {
                        Surface(
                            onClick = { showSortMenu = true },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Sort,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = stringResource(sortMode.labelRes),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Icon(
                                    imageVector = if (sortAscending) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                        DropdownMenu(
                            expanded = showSortMenu,
                            onDismissRequest = { showSortMenu = false },
                        ) {
                            OnlinePlaylistSort.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(mode.labelRes)) },
                                    leadingIcon = {
                                        if (sortMode == mode) {
                                            Icon(
                                                imageVector = if (sortAscending) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    },
                                    onClick = {
                                        if (sortMode == mode) {
                                            sortAscending = !sortAscending
                                        } else {
                                            sortMode = mode
                                            sortAscending = true
                                        }
                                        OnlinePlaylistSortMemory.save(context, playlist.id, sortMode, sortAscending)
                                        showSortMenu = false
                                    },
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        skipInsights?.let { insights ->
            item(key = "skip_insights_entry") {
                Surface(
                    onClick = { showSkipInsightsSheet = true },
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.SkipNext,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Skip insights",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = if (insights.totalSkips > 0) {
                                    "${insights.totalSkips} skips \u00b7 ${insights.skipRatePercent}% skip rate \u00b7 ${insights.skippedTrackCount} songs"
                                } else {
                                    "See which songs in this playlist you skip most"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = "Review",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        itemsIndexed(
            items = displayedTracks,
            key = { index, track ->
                // Use stable track identity that doesn't mutate when Spotify firstWave
                // resolves a missing videoId, preventing LazyColumn row teardown/re-fetch.
                "row_${index}_${track.title.hashCode()}_${track.artist.hashCode()}"
            },
            contentType = { _, _ -> "playlist_track" },
        ) { index, track ->
            val musicPlayer = com.lastwave.app.ui.player.LocalMusicPlayer.current
            ExpressiveGroupTrackRow(
                title = track.title,
                subtitle = track.artistAndAlbum(),
                position = groupPositionFor(index, displayedTracks.size),
                onClick = { onPlay(displayedTracks, index, shuffleOn, true) },
                onLongClick = { menuTrack = track },
                onSwipeToQueue = {
                    musicPlayer.addToQueue(track.toPlayableTrack())
                },
                modifier = Modifier.padding(horizontal = 16.dp),
                leading = {
                    ArtworkImage(
                        name = track.title,
                        artist = track.artist,
                        embeddedUrl = track.artworkUrl,
                        fallbackIcon = Icons.Filled.MusicNote,
                        decodeSizePx = 192,
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(12.dp)),
                    )
                },
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        track.durationSeconds?.let { duration ->
                            Text(
                                text = duration.toDurationLabel(),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = { menuTrack = track },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                Icons.Filled.MoreVert,
                                contentDescription = stringResource(R.string.fpd_track_options_cd),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                },
            )
        }
    }

    menuTrack?.let { track ->
        TrackContextMenuSheet(
            target = TrackMenuTarget.Track(track.title, track.artist, ""),
            capabilities = TrackMenuCapabilities(showDeleteScrobble = false),
            playableTrack = PlayableTrack(
                title = track.title,
                artist = track.artist,
                album = track.album,
                artworkUrl = track.artworkUrl,
                videoId = track.videoId.takeIf(String::isNotBlank),
            ),
            playbackSourceLabel = playlist.title.ifBlank { "Mix" },
            onDismiss = { menuTrack = null },
        )
    }

    miniTrayIndex?.let { trayIndex ->
        displayedTracks.getOrNull(trayIndex)?.let { track ->
            TrackMiniTraySheet(
                data = TrackMiniTrayData(
                    title = track.title,
                    artist = track.artist,
                    album = track.album,
                    artworkUrl = track.artworkUrl,
                    videoId = track.videoId.takeIf(String::isNotBlank),
                    sourceLabel = playlist.title.ifBlank { "Mix" },
                    onPlay = { onPlay(displayedTracks, trayIndex, shuffleOn, true) },
                ),
                onDismiss = { miniTrayIndex = null },
            )
        }
    }

    if (showRemoveDownloadsConfirm) {
        AlertDialog(
            onDismissRequest = { showRemoveDownloadsConfirm = false },
            title = { Text("Remove downloads?") },
            text = { Text("This removes the downloaded copies of every song in this playlist from this device. The playlist itself stays.") },
            confirmButton = {
                TextButton(onClick = {
                    showRemoveDownloadsConfirm = false
                    val removed = onRemoveDownloads(displayedTracks)
                    Toast.makeText(context, "Removed $removed downloads", Toast.LENGTH_SHORT).show()
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showRemoveDownloadsConfirm = false }) { Text("Cancel") }
            },
        )
    }

    if (showUnsaveConfirm) {
        AlertDialog(
            onDismissRequest = { showUnsaveConfirm = false },
            title = { Text("Remove from library?") },
            text = { Text("This removes the saved copy of this playlist from your Onyx library. Your streaming playlist is not changed.") },
            confirmButton = {
                TextButton(onClick = {
                    showUnsaveConfirm = false
                    onUnsave()
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showUnsaveConfirm = false }) { Text("Cancel") }
            },
        )
    }

    if (showSkipInsightsSheet) {
        androidx.compose.material3.ModalBottomSheet(
            onDismissRequest = { showSkipInsightsSheet = false },
            sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 28.dp),
            ) {
                com.lastwave.app.ui.stats.PlaylistSkipInsightsContent(
                    title = playlist.title,
                    insights = skipInsights,
                    onRemoveTrack = null,
                )
            }
        }
    }
}

private fun YouTubeMusicTrack.artistAndAlbum(): String =
    listOfNotNull(artist.takeIf(String::isNotBlank), album?.takeIf(String::isNotBlank))
        .joinToString(" \u2022 ")
        .ifBlank { "Unknown artist" }

private fun Int.toDurationLabel(): String = "%d:%02d".format(this / 60, this % 60)
