package com.lastwave.app.ui.stats

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import java.util.TimeZone
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lastwave.app.R
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.ui.common.adaptiveContentWidth
import com.lastwave.app.ui.player.LocalMusicPlayer
import com.lastwave.app.ui.settings.ScrobblerSettingsScreen
import com.lastwave.app.ui.shell.FloatingNavDefaults

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListeningStatsScreen(
    onBack: () -> Unit,
    onOpenGenres: () -> Unit = {},
    viewModel: ListeningStatsViewModel = hiltViewModel(),
    genreExplorer: com.lastwave.app.ui.genres.GenreExplorer = hiltViewModel<com.lastwave.app.ui.home.GenreExplorerBridgeHome>().explorer,
    artistAlbumNavigator: com.lastwave.app.ui.navigation.ArtistAlbumNavigator = hiltViewModel<com.lastwave.app.ui.home.ArtistAlbumNavBridgeHome>().navigator,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val musicPlayer = LocalMusicPlayer.current
    val context = LocalContext.current

    var showHistorySheet by remember { mutableStateOf(false) }
    var showScrobblerControls by remember { mutableStateOf(false) }
    var showCustomDatePicker by remember { mutableStateOf(false) }
    var showWrapped by remember { mutableStateOf(false) }
    var showSyncHubSheet by remember { mutableStateOf(false) }
    var showDriveImportDialog by remember { mutableStateOf(false) }
    var showDedupDialog by remember { mutableStateOf(false) }
    var showResetHistoryDialog by remember { mutableStateOf(false) }
    var driveLinkInput by remember { mutableStateOf("") }

    val importFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importHistoryFromUris(uris)
        }
    }

    BackHandler(enabled = showScrobblerControls) {
        showScrobblerControls = false
        viewModel.refresh()
    }

    if (showScrobblerControls) {
        ScrobblerSettingsScreen(
            onBack = {
                showScrobblerControls = false
                viewModel.refresh()
            },
        )
        return
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            Surface(
                color = MaterialTheme.colorScheme.background,
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .adaptiveContentWidth(maxWidth = 860.dp)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "Insights",
                        style = MaterialTheme.typography.headlineMedium.copy(fontSize = 22.sp),
                        fontWeight = FontWeight.Black,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { showWrapped = true }) {
                        Icon(
                            imageVector = Icons.Filled.AutoAwesome,
                            contentDescription = "Onyx Wrapped",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    IconButton(onClick = { showSyncHubSheet = true }) {
                        Icon(
                            imageVector = Icons.Filled.CloudSync,
                            contentDescription = "Sync & Import History",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    IconButton(onClick = { showScrobblerControls = true }) {
                        Icon(
                            imageVector = Icons.Filled.Tune,
                            contentDescription = stringResource(R.string.stats_open_scrobbler_cd),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        },
    ) { paddingValues ->
        if (uiState.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .adaptiveContentWidth(maxWidth = 860.dp),
        ) {
            // Sticky live sync / cleanup / import progress & completion banners (always visible regardless of scroll)
            if (uiState.syncProgress.isRunning || !uiState.syncProgress.statusText.isNullOrBlank()) {
                val sync = uiState.syncProgress
                val isError = sync.lastError != null && !sync.isRunning
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isError) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    shadowElevation = 2.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (sync.isRunning) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Filled.CloudSync,
                                contentDescription = null,
                                tint = if (isError) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                },
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Text(
                            text = sync.statusText.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isError) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                if (sync.isRunning) viewModel.cancelHistorySync()
                                else viewModel.dismissSyncBanner()
                            },
                        ) {
                            Text(if (sync.isRunning) "Stop" else "OK")
                        }
                    }
                }
            }

            uiState.statusBanner?.let { banner ->
                Surface(
                    onClick = viewModel::clearStatusBanner,
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = banner,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = viewModel::clearStatusBanner) {
                            Text("OK")
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 8.dp,
                    bottom = FloatingNavDefaults.contentBottomPadding() + 28.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
            // ── LIVE NOW PLAYING / SYNC BANNER ──
            uiState.nowPlaying?.let { np ->
                item {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.GraphicEq,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Now scrobbling via ${np.sourceAppName.ifBlank { "Onyx Music" }}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = "${np.title} \u00b7 ${np.artist}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            if (uiState.pendingSyncCount > 0) {
                item {
                    Surface(
                        onClick = viewModel::flushPendingSync,
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CloudQueue,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = "${uiState.pendingSyncCount} scrobbles queued offline \u00b7 Tap to sync",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }

            // ── MEDIA CATEGORY TABS (MUSIC vs VIDEOS vs PODCASTS & OTHER) + TIME WINDOW CHIPS ──
            item {
                val visibleMediaTabs = remember(uiState.otherScrobbleCount, uiState.selectedMediaTab) {
                    MediaCategoryTab.entries.filter { tab ->
                        tab != MediaCategoryTab.OTHER ||
                            uiState.otherScrobbleCount > 0 ||
                            uiState.selectedMediaTab == MediaCategoryTab.OTHER
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(visibleMediaTabs) { tab ->
                            val chipLabel = when (tab) {
                                MediaCategoryTab.MUSIC -> "Music (${uiState.musicScrobbleCount})"
                                MediaCategoryTab.VIDEOS -> "Videos (${uiState.videoScrobbleCount})"
                                MediaCategoryTab.OTHER -> if (uiState.otherScrobbleCount > 0) {
                                    "Podcasts & Other (${uiState.otherScrobbleCount})"
                                } else {
                                    "Podcasts & Other"
                                }
                                MediaCategoryTab.ALL -> "All"
                            }
                            StatsFilterChip(
                                label = chipLabel,
                                selected = uiState.selectedMediaTab == tab,
                                onClick = { viewModel.setMediaTab(tab) },
                            )
                        }
                    }

                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(StatsTimeRange.entries) { range ->
                            val chipLabel = if (range == StatsTimeRange.CUSTOM && uiState.customRange != null) {
                                uiState.customRange!!.label
                            } else {
                                range.label
                            }
                            StatsFilterChip(
                                label = chipLabel,
                                selected = uiState.selectedRange == range,
                                onClick = {
                                    if (range == StatsTimeRange.CUSTOM) {
                                        showCustomDatePicker = true
                                    } else {
                                        viewModel.setTimeRange(range)
                                    }
                                },
                            )
                        }
                    }

                    if (uiState.availableSources.size > 1) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            item {
                                StatsFilterChip(
                                    label = "All sources",
                                    selected = uiState.selectedSource == null,
                                    onClick = { viewModel.setSource(null) },
                                )
                            }
                            items(uiState.availableSources) { source ->
                                StatsFilterChip(
                                    label = source,
                                    selected = uiState.selectedSource == source,
                                    onClick = { viewModel.setSource(source) },
                                )
                            }
                        }
                    }

                    // Quick Hub Action Bar (Play Feed + Sync & Import + Scrobbler)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            onClick = { showHistorySheet = true },
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.History,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "Feed",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                        }
                        Surface(
                            onClick = { showSyncHubSheet = true },
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                            modifier = Modifier.weight(1.25f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CloudSync,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "Sync & Import",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                )
                            }
                        }
                        Surface(
                            onClick = { showScrobblerControls = true },
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Tune,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "Rules",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            val isVideoTab = uiState.selectedMediaTab == MediaCategoryTab.VIDEOS

            // ── HERO KPI GRID ──
            item {
                HeroKpiGrid(
                    kpis = uiState.heroKpis,
                    mediaTab = uiState.selectedMediaTab,
                )
            }

            // ── SOURCE APP BREAKDOWN ──
            if (uiState.sourceBreakdown.isNotEmpty()) {
                item {
                    SourceAppBreakdownCard(
                        title = if (isVideoTab) "Watching by source app" else "Listening by source app",
                        sources = uiState.sourceBreakdown,
                        selectedSource = uiState.selectedSource,
                        onSelectSource = viewModel::setSource,
                    )
                }
            }

            // ── TOP RANKINGS (TRACKS/VIDEOS, ARTISTS/CHANNELS, ALBUMS, GENRES) ──
            item {
                val visibleCategories = if (isVideoTab) {
                    listOf(CategoryFilter.SONG, CategoryFilter.ARTIST)
                } else {
                    CategoryFilter.entries
                }
                fun categoryDisplayLabel(cat: CategoryFilter): String = if (isVideoTab) {
                    when (cat) {
                        CategoryFilter.SONG -> "Videos"
                        CategoryFilter.ARTIST -> "Channels"
                        else -> cat.label
                    }
                } else {
                    cat.label
                }
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = if (isVideoTab) "Top video stats" else "Top charts",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Black,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(visibleCategories) { cat ->
                            StatsFilterChip(
                                label = categoryDisplayLabel(cat),
                                selected = uiState.selectedCategory == cat,
                                onClick = { viewModel.setCategory(cat) },
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "Top ${categoryDisplayLabel(uiState.selectedCategory).lowercase()}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(Modifier.height(12.dp))
                            if (uiState.categoryItems.isEmpty()) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = when {
                                            uiState.selectedCategory == CategoryFilter.GENRE && uiState.isBackfillingGenres ->
                                                "Detecting genres from your music library…"
                                            uiState.selectedCategory == CategoryFilter.GENRE ->
                                                "No genre tags found for this window yet. Tap below to detect genres from your artists."
                                            isVideoTab ->
                                                "No YouTube or video ${categoryDisplayLabel(uiState.selectedCategory).lowercase()} recorded in this window yet. Import Google Takeout or enable YouTube tracking to see video stats here."
                                            else ->
                                                "No ${categoryDisplayLabel(uiState.selectedCategory).lowercase()} captured in this window yet."
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (!isVideoTab && uiState.selectedCategory == CategoryFilter.GENRE && !uiState.isBackfillingGenres) {
                                        androidx.compose.material3.FilledTonalButton(
                                            onClick = { viewModel.backfillGenresNow(silent = false) },
                                        ) {
                                            Text("Detect Genres Now")
                                        }
                                    }
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    uiState.categoryItems.forEach { item ->
                                        val clickAction: (() -> Unit)? = when (uiState.selectedCategory) {
                                            CategoryFilter.SONG -> ({
                                                viewModel.openTrackDetail(item.title, item.artist)
                                            })
                                            CategoryFilter.ARTIST -> ({
                                                viewModel.openArtistDetail(item.title)
                                            })
                                            CategoryFilter.ALBUM -> ({
                                                artistAlbumNavigator.openAlbum(
                                                    title = item.title,
                                                    artist = item.artist,
                                                    browseId = "",
                                                )
                                            })
                                            CategoryFilter.GENRE -> ({
                                                genreExplorer.explore(item.artist.ifBlank { item.title })
                                                onOpenGenres()
                                            })
                                        }
                                        RankedCategoryRow(item = item, onClick = clickAction)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ── 24-HOUR RADIAL LISTENING CLOCK ──
            if (uiState.hourlyRhythm.isNotEmpty()) {
                item {
                    ListeningClockCard(bars = uiState.hourlyRhythm)
                }
            }

            // ── 7x24 MATRIX & 12-WEEK CALENDAR HEATMAP ──
            if (uiState.matrixHeatmap.isNotEmpty() || uiState.activityHeatmap.isNotEmpty()) {
                item {
                    ListeningActivityHeatmapCard(
                        matrixCells = uiState.matrixHeatmap,
                        calendarDays = uiState.activityHeatmap,
                    )
                }
            }

            // ── LISTENING / WATCH TIMELINE ──
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = if (isVideoTab) "Watch timeline" else "Listening timeline",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Black,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(TimelineMetric.entries) { metric ->
                            StatsFilterChip(
                                label = metric.label,
                                selected = uiState.selectedTimelineMetric == metric,
                                onClick = { viewModel.setTimelineMetric(metric) },
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(20.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${uiState.selectedRange.label} progression",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                ) {
                                    Text(
                                        text = uiState.selectedTimelineMetric.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                            ListeningStatsBarChart(bars = uiState.timelineBars)
                        }
                    }

                    if (uiState.peakSegmentName.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primaryContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.TrendingUp,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                Spacer(Modifier.width(14.dp))
                                Column {
                                    Text(
                                        text = "Peak segment",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "${uiState.peakSegmentName} \u00b7 ${uiState.peakSegmentDuration}",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ── RHYTHM, STAGES & PERSONAL RECORDS ──
            uiState.consistency?.let { consistency ->
                item { ConsistencyScoreCard(data = consistency) }
            }
            uiState.stages?.let { stages ->
                item { ListeningStagesCard(stages = stages) }
            }
            uiState.records?.let { records ->
                item { PersonalRecordsCard(records = records) }
            }
            uiState.weeklyRhythm?.let { rhythm ->
                item { WeeklyRhythmCard(rhythm = rhythm) }
            }
            uiState.monthComparison?.let { comparison ->
                item { MonthComparisonCard(comparison = comparison) }
            }

            // Skip insights (lifetime): songs you skip early most often and the
            // playlists where they cluster, so you know what to reconsider/remove.
            if (!isVideoTab) {
                item(key = "skip_insights_card") {
                    SkipInsightsCard(
                        data = uiState.skipInsights,
                        onTrackClick = { insight -> viewModel.openTrackDetail(insight.title, insight.artist) },
                    )
                }
                item(key = "playlist_skip_rates_card") {
                    PlaylistSkipRatesCard(data = uiState.skipInsights)
                }
            }

            // ── LISTENING / WATCH HABITS ──
            uiState.habits?.let { habits ->
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = if (isVideoTab) "Watch habits" else "Listening habits",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Black,
                        )
                        HabitItemRow("Total sessions", habits.totalSessions.toString(), Icons.Filled.History)
                        HabitItemRow("Average session", habits.avgSessionLabel, Icons.Filled.Timer)
                        HabitItemRow("Longest session", habits.longestSessionLabel, Icons.Filled.Bolt)
                        HabitItemRow("Sessions per day", habits.sessionsPerDay, Icons.Filled.AutoAwesome)
                        HabitItemRow("Most active weekday", habits.mostActiveDay, Icons.Filled.CalendarMonth)
                        HabitItemRow(
                            if (isVideoTab) "Peak watch day" else "Peak listening day",
                            habits.peakTimelineSlot,
                            Icons.Filled.TrendingUp,
                        )
                    }
                }
            }

            // ── TRACK / VIDEO CONCENTRATION ──
            uiState.concentration?.let { conc ->
                item {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            DonutConcentrationChart(percentage = conc.top3SharePercent)
                            Spacer(Modifier.height(14.dp))
                            Text(
                                text = if (isVideoTab) "Watch concentration" else "Listening concentration",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = if (isVideoTab) {
                                    "Top 3 videos represent ${conc.top3SharePercent}% of watch time (${conc.avgPlaysPerTrack} avg views/video)."
                                } else {
                                    "Top 3 tracks represent ${conc.top3SharePercent}% of listening time (${conc.avgPlaysPerTrack} avg plays/track)."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(14.dp))
                            Column(
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                ConcentrationRow("Top 1", conc.top1Percent, conc.top1DurationLabel, MaterialTheme.colorScheme.primary)
                                ConcentrationRow("Top 2-3", conc.top2To3Percent, conc.top2To3DurationLabel, MaterialTheme.colorScheme.tertiary)
                                ConcentrationRow("Others", conc.othersPercent, conc.othersDurationLabel, MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                }
            }

            // Duplicate "Most played tracks" block removed — Top Charts -> Tracks already displays ranked tracks with deep-dive sheets.
            }
        }
    }

    if (showHistorySheet) {
        ScrobbleHistorySheet(
            events = uiState.recentScrobbles,
            initialMediaTab = uiState.selectedMediaTab,
            onDismiss = { showHistorySheet = false },
            onToggleLove = viewModel::toggleLoveForEvent,
            onDelete = viewModel::deleteScrobble,
            onEdit = { ev, title, artist, album, saveRule, retro ->
                viewModel.editScrobble(ev, title, artist, album, saveRule, retro)
            },
            onPlayTrack = { ev ->
                musicPlayer.playQueue(
                    tracks = listOf(
                        PlayableTrack(
                            title = ev.title,
                            artist = ev.artist,
                            album = ev.album.ifBlank { null },
                            artworkUrl = ev.artworkUrl,
                            durationMs = ev.durationMs.takeIf { it > 0L && it != 210_000L },
                        ),
                    ),
                    startIndex = 0,
                    sourceLabel = "Scrobble History",
                )
            },
            onChangeCategory = viewModel::changeScrobbleCategory,
            onEditGenre = { ev, genre ->
                viewModel.editScrobble(ev, ev.title, ev.artist, ev.album, false, false, newGenre = genre)
            },
        )
    }

    if (showSyncHubSheet) {
        androidx.compose.material3.ModalBottomSheet(
            onDismissRequest = { showSyncHubSheet = false },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Sync & Import All Past History",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Auto-sync your connected Spotify, YouTube Music, Last.fm, or ListenBrainz accounts — or select one or multiple lifetime history exports at once (.zip, .json, .html, .jsonl, .csv) from Spotify, Google Takeout, Last.fm, and more.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    androidx.compose.material3.Button(
                        onClick = {
                            viewModel.syncSpotifyRecentNow()
                            showSyncHubSheet = false
                        },
                        enabled = !uiState.syncProgress.isRunning,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Spotify Sync", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    androidx.compose.material3.Button(
                        onClick = {
                            viewModel.syncYouTubeMusicNow()
                            showSyncHubSheet = false
                        },
                        enabled = !uiState.syncProgress.isRunning,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("YT Music Sync", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    androidx.compose.material3.FilledTonalButton(
                        onClick = {
                            viewModel.syncLastFmNow()
                            showSyncHubSheet = false
                        },
                        enabled = !uiState.syncProgress.isRunning,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Last.fm Full", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    androidx.compose.material3.FilledTonalButton(
                        onClick = {
                            viewModel.syncListenBrainzNow()
                            showSyncHubSheet = false
                        },
                        enabled = !uiState.syncProgress.isRunning,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("ListenBrainz", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                androidx.compose.material3.FilledTonalButton(
                    onClick = {
                        showSyncHubSheet = false
                        importFileLauncher.launch(
                            arrayOf("application/zip", "application/json", "application/gzip", "text/html", "text/csv", "text/plain", "*/*"),
                        )
                    },
                    enabled = !uiState.syncProgress.isRunning,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Import Exports (1 or Multiple ZIP / JSON / HTML / CSV)")
                }
                androidx.compose.material3.OutlinedButton(
                    onClick = {
                        showSyncHubSheet = false
                        showDriveImportDialog = true
                    },
                    enabled = !uiState.syncProgress.isRunning,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.CloudSync, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Import from Google Drive (No Download)")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    androidx.compose.material3.OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.spotify.com/account/privacy/")))
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Get Spotify Export", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    androidx.compose.material3.OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://takeout.google.com/")))
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Get YT Takeout", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            showSyncHubSheet = false
                            showDedupDialog = true
                        },
                        enabled = !uiState.syncProgress.isRunning,
                    ) {
                        Text("Clean Duplicates…")
                    }
                    TextButton(
                        onClick = {
                            showSyncHubSheet = false
                            showResetHistoryDialog = true
                        },
                        enabled = !uiState.syncProgress.isRunning,
                    ) {
                        Text(
                            text = "Reset History…",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(
                        onClick = {
                            showSyncHubSheet = false
                            showScrobblerControls = true
                        },
                    ) {
                        Text("Settings")
                    }
                }
            }
        }
    }

    if (showDedupDialog) {
        SafeDuplicateCleanupDialog(
            totalLocalPlays = viewModel.totalStoredEventsCount(),
            onLoadPreview = { scope -> viewModel.previewDuplicates(scope) },
            onConfirmClean = { scope ->
                showDedupDialog = false
                viewModel.deduplicateHistoryNow(scope)
            },
            onDismiss = { showDedupDialog = false },
        )
    }

    if (showResetHistoryDialog) {
        DangerResetHistoryDialog(
            totalLocalPlays = viewModel.totalStoredEventsCount(),
            hasLastFmConnected = viewModel.isLastFmConnected(),
            onConfirmReset = { resyncLastFm ->
                showResetHistoryDialog = false
                viewModel.resetAllListeningHistory(resyncLastFm)
            },
            onDismiss = { showResetHistoryDialog = false },
        )
    }

    if (showDriveImportDialog) {
        com.lastwave.app.ui.settings.GoogleDriveImportDialog(
            linkValue = driveLinkInput,
            onLinkChange = { driveLinkInput = it },
            onPickFromDriveApp = {
                showDriveImportDialog = false
                importFileLauncher.launch(
                    arrayOf(
                        "application/zip",
                        "application/x-zip-compressed",
                        "application/json",
                        "application/gzip",
                        "text/html",
                        "text/csv",
                        "*/*",
                    ),
                )
            },
            onStreamLink = { link ->
                showDriveImportDialog = false
                driveLinkInput = ""
                viewModel.importHistoryFromGoogleDriveLink(link)
            },
            onDismiss = { showDriveImportDialog = false },
        )
    }

    uiState.selectedArtistDetail?.let { artistDetail ->
        ArtistDetailStatsSheet(
            detail = artistDetail,
            onDismiss = viewModel::dismissArtistDetail,
            onSelectTrack = { title, artist ->
                viewModel.dismissArtistDetail()
                viewModel.openTrackDetail(title, artist)
            },
        )
    }

    uiState.selectedTrackDetail?.let { trackDetail ->
        TrackDetailStatsSheet(
            detail = trackDetail,
            onDismiss = viewModel::dismissTrackDetail,
            onPlay = {
                val knownDurationMs = trackDetail.recentEvents.firstNotNullOfOrNull {
                    it.durationMs.takeIf { d -> d > 0L && d != 210_000L }
                }
                musicPlayer.playQueue(
                    tracks = listOf(
                        PlayableTrack(
                            title = trackDetail.title,
                            artist = trackDetail.artist,
                            album = trackDetail.album.ifBlank { null },
                            artworkUrl = trackDetail.artworkUrl,
                            durationMs = knownDurationMs,
                        ),
                    ),
                    startIndex = 0,
                    sourceLabel = "Listening Stats",
                )
            },
            onToggleLove = viewModel::toggleLoveForSelectedTrack,
        )
    }

    if (showCustomDatePicker) {
        val pickerState = rememberDateRangePickerState()
        DatePickerDialog(
            onDismissRequest = { showCustomDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        val s = pickerState.selectedStartDateMillis
                        val e = pickerState.selectedEndDateMillis ?: s
                        if (s != null && e != null) {
                            // Material3 DateRangePicker returns UTC midnight; adjust into local timezone midnight..23:59:59.999
                            val tz = TimeZone.getDefault()
                            val localStart = s - tz.getOffset(s)
                            val localEnd = e - tz.getOffset(e) + 86_399_999L
                            viewModel.setCustomRange(localStart, localEnd)
                        }
                        showCustomDatePicker = false
                    },
                    enabled = pickerState.selectedStartDateMillis != null,
                ) {
                    Text("Apply")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCustomDatePicker = false }) {
                    Text("Cancel")
                }
            },
        ) {
            DateRangePicker(
                state = pickerState,
                modifier = Modifier.height(420.dp),
            )
        }
    }

    if (showWrapped) {
        OnyxWrappedScreen(onClose = { showWrapped = false })
    }
}

@Composable
private fun ConcentrationRow(
    label: String,
    percentage: Int,
    duration: String,
    dotColor: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "${percentage}%",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = duration,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
