package com.lastwave.app.ui.search

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import com.lastwave.app.ui.recognition.MusicRecognitionButton
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import com.lastwave.app.R
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.lastwave.app.data.search.SearchResultItem
import com.lastwave.app.data.search.SearchTab
import com.lastwave.app.data.search.effectiveTab
import com.lastwave.app.ui.common.ArtworkImage
import com.lastwave.app.ui.common.ArtworkViewModel
import com.lastwave.app.ui.common.scrollMarquee
import com.lastwave.app.ui.common.ExpressiveMotion
import com.lastwave.app.ui.common.HeaderActionIcon
import com.lastwave.app.ui.common.TrackContextMenuSheet
import com.lastwave.app.ui.common.TrackMenuCapabilities
import com.lastwave.app.ui.common.TrackMenuTarget
import com.lastwave.app.ui.common.TrackMiniTrayData
import com.lastwave.app.ui.common.TrackMiniTraySheet
import com.lastwave.app.ui.common.safeDrawingBottomPadding
import com.lastwave.app.ui.common.safeHorizontalContentPadding
import com.lastwave.app.ui.common.adaptiveContentWidth
import com.lastwave.app.ui.player.LocalMiniPlayerScrollClearance

import androidx.compose.foundation.background

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor



private val SearchHeaderShape = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp)

private val EXPLORE_GENRES = listOf(
    "Pop", "Rock", "Hip-Hop", "Lo-Fi", "Electronic", "Indie",
    "R&B", "Bollywood", "Jazz", "Metal", "Acoustic", "Chill",
    "Anime", "Classical", "Synthwave",
)

/**
 * YouTube Music styled search experience with live auto-complete suggestions,
 * persistent search history, top result card, explore tags, and 4 tabs.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    onBack: () -> Unit = {},
    onOpenArtist: (name: String, browseId: String?) -> Unit = { _, _ -> },
    onOpenAlbum: (title: String, artist: String, browseId: String?) -> Unit = { _, _, _ -> },
    onOpenPlaylist: (playlistId: String) -> Unit = {},
    viewModel: SearchViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) {
        onDispose { viewModel.cancelInFlight() }
    }
    var queryField by remember { mutableStateOf(TextFieldValue(state.query)) }
    var searchFieldFocused by remember { mutableStateOf(false) }
    LaunchedEffect(state.query) {
        if (queryField.text != state.query) {
            queryField = TextFieldValue(state.query, TextRange(state.query.length))
        }
    }
    val artworkViewModel: ArtworkViewModel = hiltViewModel()
    val musicPlayer = com.lastwave.app.ui.player.LocalMusicPlayer.current
    val playbackState by musicPlayer.listPlaybackState.collectAsStateWithLifecycle()
    var menuTarget by remember { mutableStateOf<TrackMenuTarget?>(null) }
    var menuPlayableTrack by remember { mutableStateOf<com.lastwave.app.playback.PlayableTrack?>(null) }
    // Long-press (deep press) on a TRACKS row opens the mini tray;
    // the overflow button keeps the full sheet.
    var miniTrayItem by remember { mutableStateOf<SearchResultItem?>(null) }
    val focusManager = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val voiceSearchLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spokenQuery = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!spokenQuery.isNullOrBlank()) {
                viewModel.executeSearch(spokenQuery)
            }
        }
    }

    val fullPlayerVisible = com.lastwave.app.ui.player.LocalFullPlayerVisible.current
    var didInitialAutoFocus by remember { mutableStateOf(false) }
    LaunchedEffect(fullPlayerVisible) {
        if (fullPlayerVisible) {
            // Do not steal focus back while the player sheet is covering
            // search. This was the keyboard popping up over the player after
            // every configuration/insets change.
            focusManager.clearFocus()
            keyboardController?.hide()
        } else if (!didInitialAutoFocus && state.query.isBlank() && state.results.isEmpty()) {
            // Auto-focus only on fresh empty open; never pop the keyboard back
            // up over results when returning from album/artist detail or player.
            didInitialAutoFocus = true
            focusRequester.requestFocus()
            keyboardController?.show()
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.fillMaxSize(),
    ) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .adaptiveContentWidth(maxWidth = 860.dp),
        ) {
        Surface(
            shape = SearchHeaderShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                    )
                    .padding(horizontal = 10.dp)
                    .padding(top = 6.dp, bottom = 10.dp),
            ) {
                // Top Search Input Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HeaderActionIcon(Icons.AutoMirrored.Filled.ArrowBack, "Back", onBack)
                    Spacer(Modifier.width(6.dp))

                    val pillBg = MaterialTheme.colorScheme.surfaceContainerHighest


                    BasicTextField(
                        value = queryField,
                        onValueChange = { value ->
                            queryField = value
                            if (value.text != state.query) viewModel.setQuery(value.text)
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(
                            onSearch = {
                                focusManager.clearFocus()
                                viewModel.searchNow()
                            },
                            onDone = {
                                focusManager.clearFocus()
                                viewModel.searchNow()
                            },
                            onGo = {
                                focusManager.clearFocus()
                                viewModel.searchNow()
                            },
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp)
                            .focusRequester(focusRequester)
                            .onFocusChanged { focusState ->
                                // Entering the field puts the caret after the
                                // last character, so deleting a long query is
                                // immediate. Once focused, the caret still
                                // follows the user's tap/drag.
                                if (focusState.isFocused && !searchFieldFocused) {
                                    queryField = queryField.copy(
                                        selection = TextRange(queryField.text.length),
                                    )
                                }
                                searchFieldFocused = focusState.isFocused
                            },
                        decorationBox = { innerTextField ->
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(CircleShape)
                                    .background(pillBg)
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Search,
                                    contentDescription = stringResource(R.string.search_cd),
                                    tint = if (state.query.isNotEmpty()) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.70f)
                                    },
                                    modifier = Modifier
                                        .size(19.dp)
                                        .clickable(enabled = state.query.isNotBlank()) {
                                            focusManager.clearFocus()
                                            viewModel.searchNow()
                                        },
                                )
                                Spacer(Modifier.width(6.dp))
                                Box(
                                    modifier = Modifier.weight(1f),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    if (state.query.isEmpty()) {
                                        Text(
                                            text = when (state.tab) {
                                                SearchTab.USERS -> stringResource(R.string.search_hint_users)
                                                SearchTab.LOCAL -> stringResource(R.string.search_hint_local)
                                                else -> stringResource(R.string.search_hint_yt)
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.74f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    innerTextField()
                                }
                                if (state.query.isNotEmpty()) {
                                    IconButton(
                                        onClick = viewModel::clearQuery,
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(
                                            Icons.Filled.Clear,
                                            contentDescription = stringResource(R.string.search_clear_cd),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                        },
                    )

                    Spacer(Modifier.width(4.dp))

                    MusicRecognitionButton(key = "recognition_search")

                    IconButton(
                        onClick = {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                putExtra(
                                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                                )
                                putExtra(
                                    RecognizerIntent.EXTRA_PROMPT,
                                    context.getString(R.string.search_voice_prompt),
                                )
                                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                            }
                            try {
                                voiceSearchLauncher.launch(intent)
                            } catch (_: ActivityNotFoundException) {
                                Toast.makeText(
                                    context,
                                    R.string.search_voice_unavailable,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Mic,
                            contentDescription = stringResource(R.string.search_voice_cd),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Modern Segmented Filter Pills
                SearchFilterPills(
                    selectedTab = state.tab,
                    onTabSelected = viewModel::setTab,
                )
            }
        }

        Box(Modifier.fillMaxSize().safeHorizontalContentPadding()) {
            when {
                // 2. Empty Query State: Show Recent Search History & Explore Tags
                state.query.isBlank() -> {
                    LazyColumn(
                        contentPadding = PaddingValues(
                            top = 12.dp,
                            bottom = 24.dp + LocalMiniPlayerScrollClearance.current + safeDrawingBottomPadding(),
                        ),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (state.recentSearches.isNotEmpty()) {
                            item(key = "history_header") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        stringResource(R.string.search_recent),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    TextButton(onClick = viewModel::clearRecentSearches) {
                                        Text(stringResource(R.string.search_clear_all), style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                            itemsIndexed(state.recentSearches.distinct(), key = { idx, recentQuery -> "hist_${recentQuery}_$idx" }) { _, recentQuery ->
                                RecentSearchRow(
                                    text = recentQuery,
                                    onClick = {
                                        focusManager.clearFocus()
                                        viewModel.executeSearch(recentQuery)
                                    },
                                    onDelete = { viewModel.removeRecentSearch(recentQuery) },
                                )
                            }
                            item(key = "history_spacer") {
                                Spacer(Modifier.height(16.dp))
                            }
                        }

                        item(key = "explore_section") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(bottom = 12.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.Explore,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        stringResource(R.string.search_explore),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    EXPLORE_GENRES.forEach { genre ->
                                        AssistChip(
                                            onClick = {
                                                focusManager.clearFocus()
                                                viewModel.executeSearch(genre)
                                            },
                                            label = { Text(genre, style = MaterialTheme.typography.labelLarge) },
                                            colors = AssistChipDefaults.assistChipColors(
                                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                                labelColor = MaterialTheme.colorScheme.onSurface,
                                            ),
                                            shape = RoundedCornerShape(12.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. Search Results State: Loading, Empty, Results
                else -> Column(Modifier.fillMaxSize()) {
                    if (state.isShowingSuggestions) {
                        val matchingRecent = remember(state.query, state.recentSearches) {
                            val q = state.query.trim().lowercase()
                            if (q.isEmpty()) emptyList()
                            else state.recentSearches.filter { it.lowercase().contains(q) }.take(1)
                        }
                        // Keep the text suggestion strip strictly text-only so
                        // asynchronous song results never shove rows above the
                        // text suggestions mid-tap and cause misclicks.
                        val compactSuggestions = remember(
                            state.suggestions,
                            matchingRecent,
                        ) {
                            val out = ArrayList<CompactSuggestion>(3)
                            matchingRecent.firstOrNull()?.let { out += CompactSuggestion(it, history = true) }
                            state.suggestions
                                .asSequence()
                                .filter { suggestion -> out.none { it.text.equals(suggestion, ignoreCase = true) } }
                                .take((3 - out.size).coerceAtLeast(0))
                                .forEach { suggestion -> out += CompactSuggestion(suggestion, history = false) }
                            out.take(3)
                        }
                        if (compactSuggestions.isNotEmpty()) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column {
                                    compactSuggestions.forEach { suggestion ->
                                        SuggestionRow(
                                            fullText = suggestion.text,
                                            query = state.query,
                                            isHistory = suggestion.history,
                                            onClick = {
                                                focusManager.clearFocus()
                                                keyboardController?.hide()
                                                viewModel.executeSearch(suggestion.text)
                                            },
                                            onInsert = { viewModel.setQuery(suggestion.text) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Crossfade(
                        targetState = state.status,
                        modifier = Modifier.weight(1f),
                        animationSpec = tween(ExpressiveMotion.Standard, easing = FastOutSlowInEasing),
                        label = "searchState",
                    ) { status ->
                        when (status) {
                            SearchStatus.IDLE -> Box(Modifier.fillMaxSize())
                            SearchStatus.LOADING -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                com.lastwave.app.ui.common.ExpressiveLoadingIndicator()
                            }
                            SearchStatus.EMPTY -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        Icons.Filled.Search,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(44.dp),
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    Text(stringResource(R.string.search_no_results, state.query), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            SearchStatus.RESULTS -> {
                                val resultsListState = rememberLazyListState()
                                LaunchedEffect(resultsListState.isScrollInProgress) {
                                    if (resultsListState.isScrollInProgress) {
                                        viewModel.dismissSuggestions()
                                    }
                                }
                                // Stable, content-derived keys (never the row index):
                                // when late provider results re-rank the list, Compose keeps
                                // each row's identity and click target with its data instead
                                // of reusing the node at the old position for a different song.
                                val keyedResults = remember(state.results) {
                                    val seen = HashMap<String, Int>()
                                    state.results.map { item ->
                                        val base = buildString {
                                            append(item.resultType?.name ?: "X")
                                            append('|')
                                            append(item.entityId.orEmpty())
                                            append('|')
                                            append(item.videoId.orEmpty())
                                            append('|')
                                            append(item.url)
                                            append('|')
                                            append(item.name.trim().lowercase())
                                            append('|')
                                            append(item.artist.orEmpty().trim().lowercase())
                                            append('|')
                                            append(item.subtitle.orEmpty().trim().lowercase())
                                        }
                                        val occurrence = (seen[base] ?: 0) + 1
                                        seen[base] = occurrence
                                        item to if (occurrence == 1) base else "$base#$occurrence"
                                    }
                                }
                                LazyColumn(
                                    state = resultsListState,
                                    contentPadding = PaddingValues(
                                        top = 8.dp,
                                        bottom = 24.dp + LocalMiniPlayerScrollClearance.current + safeDrawingBottomPadding(),
                                    ),
                                ) {
                                    items(
                                        items = keyedResults,
                                        key = { it.second },
                                        contentType = { "search_result" },
                                    ) { (item, _) ->
                                        val itemTab = item.effectiveTab(state.tab)
                                        val isOfflinePlaylist = item.entityId?.startsWith("offline_playlist:") == true
                                        val isTrackRow = (itemTab == SearchTab.TRACKS || itemTab == SearchTab.LOCAL || itemTab == SearchTab.PODCASTS) && !isOfflinePlaylist
                                        val isItemPlaying = isTrackRow && playbackState.isPlaying &&
                                            playbackState.current?.title.equals(item.name, ignoreCase = true) &&
                                            (item.artist.isNullOrBlank() || playbackState.current?.artist.equals(item.artist, ignoreCase = true))

                                        val openItemMenu = {
                                            menuPlayableTrack = if (isTrackRow) {
                                                item.toPlayableTrack(podcast = itemTab == SearchTab.PODCASTS)
                                            } else null
                                            menuTarget = when (itemTab) {
                                                SearchTab.TRACKS, SearchTab.LOCAL, SearchTab.PODCASTS -> if (isTrackRow) {
                                                    TrackMenuTarget.Track(item.name, item.artist.orEmpty(), item.url)
                                                } else null
                                                SearchTab.ARTISTS -> TrackMenuTarget.Artist(item.name, item.url)
                                                SearchTab.ALBUMS -> TrackMenuTarget.Album(item.name, item.artist.orEmpty(), item.url)
                                                SearchTab.PLAYLISTS, SearchTab.USERS, SearchTab.ALL -> null
                                            }
                                        }

                                        SearchResultRow(
                                            item = item,
                                            tab = itemTab,
                                            showTypePrefix = state.tab == SearchTab.ALL,
                                            isPlaying = isItemPlaying,
                                            onAddToQueue = { viewModel.queueResult(item) },
                                            onClick = {
                                                // Leaving the field focused kept the IME and
                                                // caret alive behind the full player, so taps
                                                // could still land on the search pill.
                                                focusManager.clearFocus()
                                                keyboardController?.hide()
                                                viewModel.dismissSuggestions()
                                                when (itemTab) {
                                                    SearchTab.ARTISTS -> onOpenArtist(item.name, item.entityId)
                                                    SearchTab.ALBUMS -> onOpenAlbum(item.name, item.artist.orEmpty(), item.entityId)
                                                    SearchTab.PLAYLISTS -> item.entityId?.let(onOpenPlaylist)
                                                    else -> viewModel.playResult(item)
                                                }
                                            },
                                            onLongClick = {
                                                if (isTrackRow) {
                                                    miniTrayItem = item
                                                } else {
                                                    openItemMenu()
                                                }
                                            },
                                            onMenu = openItemMenu,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
    }

    menuTarget?.let { target ->
        TrackContextMenuSheet(
            target = target,
            playableTrack = menuPlayableTrack,
            capabilities = TrackMenuCapabilities(showDeleteScrobble = state.tab != SearchTab.PODCASTS),
            playbackSourceLabel = "Search",
            onRefreshArtwork = (target as? TrackMenuTarget.Track)?.let { trackTarget ->
                { artworkViewModel.refresh(trackTarget.name, trackTarget.artist) }
            },
            onDismiss = { menuTarget = null },
        )
    }

    miniTrayItem?.let { item ->
        TrackMiniTraySheet(
            data = TrackMiniTrayData(
                title = item.name,
                artist = item.artist.orEmpty(),
                album = item.subtitle,
                artworkUrl = item.artworkUrl,
                videoId = item.videoId,
                durationMs = item.durationMs,
                sourceLabel = "Search",
                onPlay = { viewModel.playResult(item) },
            ),
            onDismiss = { miniTrayItem = null },
        )
    }
}

private data class CompactSuggestion(
    val text: String,
    val history: Boolean,
)

@Composable
private fun SuggestionRow(
    fullText: String,
    query: String,
    isHistory: Boolean,
    onClick: () -> Unit,
    onInsert: () -> Unit,
) {
    val baseColor = MaterialTheme.colorScheme.onSurface
    val highlightColor = MaterialTheme.colorScheme.primary
    val annotated = remember(fullText, query, baseColor, highlightColor) {
        buildHighlightedSuggestion(fullText, query, baseColor, highlightColor)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (isHistory) Icons.Filled.History else Icons.Filled.Search,
            contentDescription = null,
            tint = if (isHistory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = annotated,
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 14.dp),
        )
        IconButton(
            onClick = onInsert,
            modifier = Modifier.size(32.dp),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.search_insert_cd),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(18.dp)
                    .graphicsLayer { rotationZ = 135f },
            )
        }
    }
}

private fun buildHighlightedSuggestion(
    suggestion: String,
    query: String,
    baseColor: Color,
    highlightColor: Color,
): AnnotatedString {
    val q = query.trim()
    if (q.isEmpty()) {
        return buildAnnotatedString {
            withStyle(SpanStyle(color = baseColor, fontWeight = FontWeight.Medium)) {
                append(suggestion)
            }
        }
    }
    val lowerSug = suggestion.lowercase()
    val lowerQ = q.lowercase()
    val idx = lowerSug.indexOf(lowerQ)
    if (idx < 0) {
        return buildAnnotatedString {
            withStyle(SpanStyle(color = baseColor, fontWeight = FontWeight.Medium)) {
                append(suggestion)
            }
        }
    }

    return buildAnnotatedString {
        if (idx > 0) {
            withStyle(SpanStyle(color = baseColor, fontWeight = FontWeight.Normal)) {
                append(suggestion.substring(0, idx))
            }
        }
        withStyle(SpanStyle(color = highlightColor, fontWeight = FontWeight.Bold)) {
            append(suggestion.substring(idx, idx + q.length))
        }
        if (idx + q.length < suggestion.length) {
            withStyle(SpanStyle(color = baseColor, fontWeight = FontWeight.SemiBold)) {
                append(suggestion.substring(idx + q.length))
            }
        }
    }
}

@Composable
private fun RecentSearchRow(
    text: String,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Filled.History,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 14.dp),
        )
        IconButton(
            onClick = onDelete,
            modifier = Modifier.size(32.dp),
        ) {
            Icon(
                Icons.Filled.Close,
                contentDescription = stringResource(R.string.search_remove_cd),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun SearchResultRow(
    item: SearchResultItem,
    tab: SearchTab,
    showTypePrefix: Boolean = false,
    isPlaying: Boolean = false,
    onAddToQueue: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    fun openLastFm(path: String) {
        val base = item.url.ifBlank { "https://www.last.fm/user/${item.name}" }.trimEnd('/')
        try {
            context.startActivity(
                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("$base$path"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) { }
    }

    val isOfflinePlaylist = item.entityId?.startsWith("offline_playlist:") == true
    val canQueue = (tab == SearchTab.TRACKS || tab == SearchTab.LOCAL || tab == SearchTab.PODCASTS) && !isOfflinePlaylist
    com.lastwave.app.ui.common.SwipeToQueueContainer(
        enabled = canQueue,
        onAddToQueue = onAddToQueue,
        modifier = modifier,
    ) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                enabled = tab != SearchTab.USERS,
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                    onLongClick()
                },
            )
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fallback = when (tab) {
            SearchTab.ALL, SearchTab.TRACKS -> if (isPlaying) Icons.Filled.GraphicEq else Icons.Filled.MusicNote
            SearchTab.LOCAL -> when {
                isPlaying -> Icons.Filled.GraphicEq
                item.entityId?.startsWith("offline_playlist:") == true -> Icons.AutoMirrored.Filled.QueueMusic
                else -> Icons.Filled.MusicNote
            }
            SearchTab.PODCASTS -> if (isPlaying) Icons.Filled.GraphicEq else Icons.Filled.Mic
            SearchTab.ARTISTS -> Icons.Filled.Person
            SearchTab.ALBUMS -> Icons.Filled.Album
            SearchTab.PLAYLISTS -> Icons.AutoMirrored.Filled.QueueMusic
            SearchTab.USERS -> Icons.Filled.Person
        }
        Box(modifier = Modifier.size(48.dp)) {
            ArtworkImage(
                name = item.name,
                artist = item.artist.orEmpty(),
                embeddedUrl = item.artworkUrl,
                fallbackIcon = fallback,
                modifier = Modifier.fillMaxSize().clip(if (tab == SearchTab.ARTISTS || tab == SearchTab.USERS) CircleShape else RoundedCornerShape(4.dp)),
            )
            if (isPlaying) {
                com.lastwave.app.ui.player.PlayingWaveBars(
                    modifier = Modifier.align(Alignment.BottomEnd).padding(2.dp).size(24.dp, 18.dp),
                )
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                item.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isPlaying) FontWeight.Bold else FontWeight.Normal,
                color = if (isPlaying) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.scrollMarquee(),
            )
            val rawSubtitle = when (tab) {
                SearchTab.ALL, SearchTab.TRACKS -> listOfNotNull(item.artist, item.subtitle).joinToString(" \u2022 ")
                SearchTab.LOCAL -> listOfNotNull(item.artist, item.subtitle).distinct().joinToString(" \u2022 ")
                SearchTab.PODCASTS -> listOfNotNull(item.artist, item.subtitle).distinct().joinToString(" \u2022 ")
                SearchTab.ALBUMS -> item.subtitle ?: item.artist.orEmpty()
                SearchTab.PLAYLISTS -> item.subtitle.orEmpty()
                SearchTab.ARTISTS -> item.subtitle.orEmpty()
                SearchTab.USERS -> listOfNotNull(item.artist, item.listeners?.let { "$it scrobbles" }).joinToString(" \u2022 ")
            }
            val typeLabel = if (showTypePrefix) {
                when (tab) {
                    SearchTab.TRACKS, SearchTab.ALL -> "Song"
                    SearchTab.LOCAL -> if (isOfflinePlaylist) "Local Playlist" else "Local"
                    SearchTab.PODCASTS -> "Podcast"
                    SearchTab.ALBUMS -> "Album"
                    SearchTab.ARTISTS -> "Artist"
                    SearchTab.PLAYLISTS -> "Playlist"
                    SearchTab.USERS -> "User"
                }
            } else null
            val subtitle = if (typeLabel != null) {
                val alreadyTagged = rawSubtitle.startsWith(typeLabel, ignoreCase = true) ||
                    (tab == SearchTab.ALBUMS && (rawSubtitle.startsWith("EP", ignoreCase = true) || rawSubtitle.startsWith("Single", ignoreCase = true)))
                when {
                    rawSubtitle.isBlank() -> typeLabel
                    alreadyTagged -> rawSubtitle
                    else -> "$typeLabel \u2022 $rawSubtitle"
                }
            } else {
                rawSubtitle
            }
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.scrollMarquee(),
                )
            }
            val lyricSnippet = item.matchedLyricSnippet?.takeIf { it.isNotBlank() }
            if (lyricSnippet != null && tab == SearchTab.TRACKS) {
                Text(
                    text = if (lyricSnippet.equals("Matched by lyrics", ignoreCase = true)) {
                        "Lyrics match"
                    } else {
                        "Lyrics: \u201c$lyricSnippet\u201d"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.scrollMarquee(),
                )
            }
        }
        if (tab == SearchTab.USERS) {
            IconButton(onClick = { openLastFm("/+addfriend") }) {
                Icon(Icons.Filled.PersonAdd, contentDescription = stringResource(R.string.search_follow_cd, item.name))
            }
            IconButton(onClick = { openLastFm("/+removefriend") }) {
                Icon(Icons.Filled.PersonRemove, contentDescription = stringResource(R.string.search_unfollow_cd, item.name))
            }
        } else if (tab == SearchTab.PLAYLISTS) {
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 8.dp).size(20.dp),
            )
        } else if (!isOfflinePlaylist) {
            if (showTypePrefix && (tab == SearchTab.ALBUMS || tab == SearchTab.ARTISTS)) {
                Icon(
                    Icons.Filled.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            com.lastwave.app.ui.common.OverflowMenuButton(onClick = onMenu)
        }
    }
    }
}

@Composable
private fun SearchFilterPills(
    selectedTab: SearchTab,
    onTabSelected: (SearchTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabs = listOf(
        SearchTab.ALL to R.string.search_tab_all,
        SearchTab.TRACKS to R.string.search_tab_tracks,
        SearchTab.LOCAL to R.string.search_tab_local,
        SearchTab.PODCASTS to R.string.search_tab_podcasts,
        SearchTab.ARTISTS to R.string.search_tab_artists,
        SearchTab.ALBUMS to R.string.search_tab_albums,
        SearchTab.PLAYLISTS to R.string.search_tab_playlists,
        SearchTab.USERS to R.string.search_tab_users,
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEach { (tab, labelRes) ->
            val selected = selectedTab == tab
            val interactionSource = remember { MutableInteractionSource() }

            val pillBg = when {
                selected -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.60f)
            }

            val contentColor = when {
                selected -> MaterialTheme.colorScheme.onPrimary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }

            Surface(
                shape = CircleShape,
                color = pillBg,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = { onTabSelected(tab) },
                    ),
            ) {
                Text(
                    text = stringResource(labelRes),
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = contentColor,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                )
            }
        }
    }
}
