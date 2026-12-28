@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.lastwave.app.ui.player

import com.lastwave.app.R
import com.lastwave.app.data.local.SeekbarStyle
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.filled.CheckCircle
import com.lastwave.app.data.playlist.isLikedIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.combinedClickable
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.lastwave.app.ui.common.PredictiveBackScreen
import com.lastwave.app.playback.haptics.MusicHapticsConfig
import com.lastwave.app.playback.haptics.MusicHapticsEngineMode
import com.lastwave.app.playback.haptics.MusicHapticsIntensity
import com.lastwave.app.playback.haptics.MusicHapticsMode
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.spring
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.graphics.lerp
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import kotlin.math.roundToInt
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.windowInsetsPadding
import com.lastwave.app.ui.common.adaptiveContentWidth
import com.lastwave.app.ui.common.isTabletOrWideScreen
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.AllInclusive
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.VolumeMute
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.SmartDisplay
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.automirrored.filled.ArrowForwardIos
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.zIndex
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import androidx.media3.common.Player
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.lyrics.LyricsRepository
import com.lastwave.app.data.lyrics.LyricsResult
import com.lastwave.app.data.lyrics.LyricsSyncType
import kotlinx.coroutines.flow.update
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.playlist.SavedPlaylist
import com.lastwave.app.data.playlist.LIKED_SONGS_MODE
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.playback.MusicPlayerState
import com.lastwave.app.playback.PlaybackChromeState
import com.lastwave.app.playback.formatSampleRateKHz
import com.lastwave.app.playback.withoutProgress
import com.lastwave.app.playback.isSpatialAudioCodec
import com.lastwave.app.playback.qualityBadgeLabel
import com.lastwave.app.playback.SignalPathReport
import com.lastwave.app.playback.PlaybackProgressState
import androidx.hilt.navigation.compose.hiltViewModel
import com.lastwave.app.data.artwork.ArtworkNormalizer
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.playback.toGeneratedTrack
import com.lastwave.app.playback.resolve.MetadataLog
import com.lastwave.app.ui.common.ArtworkImage
import com.lastwave.app.ui.common.ArtworkViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import androidx.compose.material.icons.filled.Timer
import com.lastwave.app.ui.common.ExpressiveInlineLoadingIndicator
import com.lastwave.app.ui.common.ExpressiveMotion
import com.lastwave.app.ui.common.PlaylistCover
import com.lastwave.app.ui.common.TrackContextMenuSheet
import com.lastwave.app.ui.common.TrackMenuCapabilities
import com.lastwave.app.ui.common.TrackMenuTarget
import com.lastwave.app.ui.common.GroupGap
import com.lastwave.app.ui.common.TopCurvedSectionClipShape
import com.lastwave.app.ui.common.groupPositionFor
import com.lastwave.app.ui.common.groupShape
import com.lastwave.app.ui.theme.LocalLiquidGlass
import com.lastwave.app.ui.theme.LocalMd3NavBar
import com.lastwave.app.ui.theme.LocalIsDarkTheme
import com.lastwave.app.ui.theme.LiquidGlassSurface
import com.lastwave.app.ui.theme.liquidGlass
import com.lastwave.app.ui.theme.liquidGlassChrome
import com.lastwave.app.ui.theme.liquidGlassContainerColor
import com.lastwave.app.ui.theme.liquidGlassSource
import com.lastwave.app.ui.theme.isLiquidGlassBackdropSupported
import com.lastwave.app.ui.theme.LocalLiquidGlassBackdrop
import com.lastwave.app.ui.theme.LocalLiquidGlassOverlayBackdrop
import com.lastwave.app.ui.theme.LiquidGlassPreset
import com.lastwave.app.ui.theme.Backdrop
import com.lastwave.app.ui.theme.rememberLayerBackdrop
import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.scale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.IntBuffer
import kotlin.time.Duration.Companion.seconds
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.roundToInt

enum class FullPlayerTab {
    NOW_PLAYING,
    LYRICS,
    QUEUE
}

val LocalMusicPlayer = staticCompositionLocalOf<MusicPlayer> {
    error("MusicPlayer is only available inside PlayerHost")
}

/** True while the full player sheet covers the navigation content. */
val LocalFullPlayerVisible = staticCompositionLocalOf { false }

val LocalAddToPlaylist = staticCompositionLocalOf<(PlayableTrack) -> Unit> {
    error("Add-to-playlist is only available inside PlayerHost")
}

/**
 * Extra list-end clearance needed while the collapsed player overlays a
 * screen. The Material 3 bar is about 86dp tall; 88dp clears it without
 * leaving a large empty band at the end of short lists.
 */
val LocalMiniPlayerScrollClearance = staticCompositionLocalOf { 0.dp }
val LocalMiniPlayerSnackbarClearance = staticCompositionLocalOf { 0.dp }


val LocalBottomNavSlot = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.runtime.MutableState<BottomNavigationContent>> {
    error("LocalBottomNavSlot not provided")
}

/** App-wide collapsed + maximized player layered over every navigation route. */
@Composable
fun PlayerHost(
    viewModel: PlayerViewModel = hiltViewModel(),
    hasBottomNavigation: Boolean = false,
    material3NavigationEnabled: Boolean = false,
    hideMiniPlayer: Boolean = false,
    /**
     * A screen built around a WebView (Spotify / YouTube sign-in). The mini player is
     * hidden and the liquid-glass backdrop stops capturing the page: re-recording a
     * WebView into an offscreen layer every frame (the mini player animates while
     * music plays) makes the page stutter and jitter on some GPUs/ROMs.
     */
    webContentScreen: Boolean = false,
    content: @Composable () -> Unit,
) {
    @Suppress("NAME_SHADOWING")
    val hideMiniPlayer = hideMiniPlayer || webContentScreen
    val state by viewModel.chromeState.collectAsStateWithLifecycle()
    val playbackState by viewModel.player.stateWithoutProgress.collectAsStateWithLifecycle()
    val activeDownloads by viewModel.activeDownloads.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(false) }
    // Swiping the mini player down hides the tray but keeps playback and the
    // queue alive; a small draggable button (held 10s to fully stop) replaces it.
    var miniCollapsed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        // Reopening the player restores the normal tray for the next collapse.
        if (expanded) miniCollapsed = false
    }
    // Long-holding the floating button tucks it away and pauses. The queue and
    // session are never touched; resuming playback, opening the full player or
    // moving to another track brings the button back.
    var nowPlayingButtonTucked by rememberSaveable { mutableStateOf(false) }
    var currentTab by rememberSaveable { mutableStateOf(FullPlayerTab.NOW_PLAYING) }
    // Lyrics shown inline on Now Playing. Kept beside currentTab, not as a tab,
    // so the regular lyrics tab returns to it on back.
    var playerLyrics by rememberSaveable { mutableStateOf(false) }
    var playlistTrack by remember { mutableStateOf<PlayableTrack?>(null) }
    // Unified Always-On Display overlay (OLED black clock/artwork/live synced lyrics + curved edge glow).
    var aodActive by rememberSaveable { mutableStateOf(false) }
    // Only line-synced lyrics or AOD need the 60 ms playhead.
    val lyricsOpen = expanded &&
        (currentTab == FullPlayerTab.LYRICS || (currentTab == FullPlayerTab.NOW_PLAYING && playerLyrics))
    val needsLivePlayhead = lyricsOpen || aodActive
    DisposableEffect(needsLivePlayhead) {
        com.lastwave.app.playback.PlaybackUiDemand.needsHighFrequency = needsLivePlayhead
        onDispose { com.lastwave.app.playback.PlaybackUiDemand.needsHighFrequency = false }
    }
    val lyricsState by viewModel.lyricsState.collectAsStateWithLifecycle()
    val undoQueueSwitch by viewModel.undoQueueSwitch.collectAsStateWithLifecycle()
    // Smart-Previous ask: a played user-queued track is waiting on a choice.
    var previousChoice by remember { mutableStateOf<MusicPlayer.PreviousChoice?>(null) }
    LaunchedEffect(viewModel) {
        viewModel.player.previousChoiceEvents.collect { previousChoice = it }
    }
    previousChoice?.let { choice ->
        AlertDialog(
            onDismissRequest = { previousChoice = null },
            title = { Text(stringResource(R.string.previous_choice_title)) },
            text = { Text(stringResource(R.string.previous_choice_message)) },
            confirmButton = {
                TextButton(onClick = {
                    previousChoice = null
                    viewModel.player.previousChooseQueued()
                }) { Text(stringResource(R.string.previous_choice_queued)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    previousChoice = null
                    viewModel.player.previousChooseContext()
                }) { Text(stringResource(R.string.previous_choice_context)) }
            },
        )
    }
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val settingsReady by viewModel.settingsReady.collectAsStateWithLifecycle()
    // Single source of truth for which now-playing chrome is shown. The mini
    // player card and the draggable floating button are mutually exclusive:
    // exactly one of them can ever be on screen.
    val floatingNowPlayingMode = settingsReady && (settings.buttonNowPlayingEnabled || miniCollapsed)
    val keepLyricsAwake = lyricsOpen && settings.keepLyricsScreenAwake
    // Single centralized keepScreenOn + immersive full-screen lock guard while AOD is active.
    val keepScreenAwake = aodActive || keepLyricsAwake
    val currentView = androidx.compose.ui.platform.LocalView.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // Search and other text fields must not keep focus/IME alive under the
    // full player. Besides the keyboard covering the artwork, a focused search
    // pill still accepted taps through the sheet's empty areas.
    LaunchedEffect(expanded, state.current?.videoId, state.current?.title) {
        if (expanded && state.current != null) {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }
    DisposableEffect(keepScreenAwake) {
        currentView.keepScreenOn = keepScreenAwake
        val activityWindow = (context as? android.app.Activity)?.window
        if (keepScreenAwake) {
            activityWindow?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activityWindow?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            currentView.keepScreenOn = false
            activityWindow?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    // In AOD, enter full sticky immersive mode so system bars hide and stray edge swipes don't
    // accidentally switch apps until the user performs a strict quick double-tap to exit.
    DisposableEffect(aodActive, currentView) {
        val window = (context as? android.app.Activity)?.window
        if (aodActive && window != null) {
            val controller = androidx.core.view.WindowInsetsControllerCompat(window, currentView)
            controller.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (aodActive && window != null) {
                val controller = androidx.core.view.WindowInsetsControllerCompat(window, currentView)
                controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    val requestAddToPlaylist = remember(viewModel) {
        { track: PlayableTrack ->
            viewModel.prepareCustomPlaylists()
            playlistTrack = track
        }
    }
    val trackKey = state.current?.let { it.videoId ?: "${it.artist}|${it.title}" }
    LaunchedEffect(trackKey) {
        if (trackKey == null) {
            expanded = false
            currentTab = FullPlayerTab.NOW_PLAYING
        }
    }
    LaunchedEffect(expanded, state.isPlaying, trackKey) {
        if (expanded || state.isPlaying) nowPlayingButtonTucked = false
    }
    LaunchedEffect(expanded) {
        if (!expanded) {
            currentTab = FullPlayerTab.NOW_PLAYING
            playerLyrics = false
        }
    }
    LaunchedEffect(Unit) {
        viewModel.navEvents.collect {
            expanded = false
            currentTab = FullPlayerTab.NOW_PLAYING
        }
    }
    LaunchedEffect(Unit) {
        viewModel.mixLauncher.requests.collect {
            expanded = false
            currentTab = FullPlayerTab.NOW_PLAYING
        }
    }
    LaunchedEffect(Unit) {
        viewModel.genreExplorer.pendingGenre.collect { genre ->
            if (genre != null) {
                expanded = false
                currentTab = FullPlayerTab.NOW_PLAYING
            }
        }
    }
    LaunchedEffect(Unit) {
        com.lastwave.app.widget.wave.WaveWidgetNavigation.requests.collect { requestId ->
            if (requestId <= 0L) return@collect
            val hasTrack = viewModel.player.state.value.current != null ||
                withTimeoutOrNull(2_000L) {
                    viewModel.player.state.first { it.current != null }
                    true
                } == true
            if (hasTrack && com.lastwave.app.widget.wave.WaveWidgetNavigation.consume(requestId)) {
                currentTab = FullPlayerTab.NOW_PLAYING
                expanded = true
            }
        }
    }
    val miniPlayerVisible = state.current != null && !expanded && !floatingNowPlayingMode && !hideMiniPlayer

    // Sibling pattern: ONE backdrop capturing feed content,
    // consumed by the sibling MiniPlayer. Unconditional remember keeps composition stable.
    val miniBackdropColor = MaterialTheme.colorScheme.background
    val miniBackdrop = rememberLayerBackdrop {
        drawRect(miniBackdropColor)
        drawContent()
    }
    val miniGlass = LocalLiquidGlass.current && isLiquidGlassBackdropSupported() && !webContentScreen &&
        com.lastwave.app.data.local.GlassSurface.MINI_PLAYER.id in
        com.lastwave.app.ui.theme.LocalGlassSurfaces.current

    // Player presentation (open / close): driven by sheet expansion progress (0..1).
    // The player slides smoothly from the bottom over the content like a native
    // sheet with spring physics (matching PixelMusic), while the page behind
    // receives a clean dimming scrim without blur or zoom distortions.
    val playerExpansion = remember { Animatable(if (expanded && state.current != null) 1f else 0f) }
    val expansionTarget = if (expanded && state.current != null) 1f else 0f
    // The full player is heavy to compose. Mount it (invisible, expansion still 0) and let it
    // finish its first composition/measure before the spring starts, so that cost lands before
    // the animation instead of inside its first frames (the open stutter/freeze).
    var playerMounted by remember { mutableStateOf(expanded && state.current != null) }
    LaunchedEffect(expansionTarget) {
        if (expansionTarget == 1f) {
            if (!playerMounted) {
                playerMounted = true
                withFrameNanos { }
                withFrameNanos { }
            }
        }
        playerExpansion.animateTo(
            targetValue = expansionTarget,
            animationSpec = if (expansionTarget == 1f) PlayerSheetOpenSpec else PlayerSheetCloseSpec,
        )
        if (expansionTarget == 0f) playerMounted = false
    }

    var isPlayerDragging by remember { mutableStateOf(false) }
    val playerLayerShown by remember { derivedStateOf { playerExpansion.value > 0f } }
    val contentCovered by remember { derivedStateOf { playerExpansion.value >= 1f && !isPlayerDragging } }
    val isExpandSettled by remember { derivedStateOf { playerExpansion.value >= 0.96f && !isPlayerDragging } }
    val showMiniPlayer by remember { derivedStateOf { playerExpansion.value < 0.45f } }
    val showBottomNav by remember { derivedStateOf { state.current == null || playerExpansion.value < 0.625f } }
    // Mini player rides above the growing card for the first half of the morph.
    val miniOnTop by remember { derivedStateOf { playerExpansion.value > 0f && playerExpansion.value < 0.5f } }
    // Skip capturing the shell backdrop once the player card is opening so we don't blur
    // the background feed simultaneously with FullPlayer's own backdrop/shaders.
    val captureMiniBackdrop by remember { derivedStateOf { miniGlass && playerExpansion.value < 0.25f } }

    // Container-transform morph: the full player grows out of the mini player card
    // (PixelMusic-style). Bounds are captured only while the player is at rest so
    // the mini player's own follow-the-card translation can't feed back into them.
    var hostOrigin by remember { mutableStateOf(Offset.Zero) }
    var miniCardBounds by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    val morphCardColor = MaterialTheme.colorScheme.surfaceContainerHigh

    val bottomNavSlot = remember { mutableStateOf<BottomNavigationContent>({ _ -> }) }
    // Off: progress stays at 0, which is the classic full bar + full mini player layout.
    val chromeCollapse = rememberChromeCollapseState(enabled = hasBottomNavigation && settings.collapsingNavBar)
    // While docking, the card slides down over the fading bar, not under it.
    val chromeDocking by remember { derivedStateOf { chromeCollapse.progress() > 0f } }
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) {
        var activeToast: android.widget.Toast? = null
        var lastMsg: String? = null
        var lastAtMs = 0L
        viewModel.toastMessage.collect { msg ->
            val now = android.os.SystemClock.elapsedRealtime()
            if (msg == lastMsg && now - lastAtMs < 1_200L) return@collect
            lastMsg = msg
            lastAtMs = now
            activeToast?.cancel()
            activeToast = android.widget.Toast.makeText(context.applicationContext, msg, android.widget.Toast.LENGTH_SHORT).also {
                it.show()
            }
        }
    }
    // "Pause on zero volume" blocks Play while the media stream is at 0 — the
    // 16:48 phone log showed four dead taps in a row with no visible feedback.
    // Surface the observer's message so the tap never looks ignored.
    LaunchedEffect(viewModel) {
        viewModel.player.zeroVolumePlaybackObserver.snackbarEvent.collect { msg ->
            android.widget.Toast.makeText(context.applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(playbackState.playlistEnded, playbackState.current?.videoId, playbackState.current?.title) {
        if (playbackState.playlistEnded && !playbackState.isPlaying) {
            android.widget.Toast.makeText(
                context.applicationContext,
                "Playlist ended · press play to start again",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }
    LaunchedEffect(viewModel) {
        viewModel.snackbarEvent.collect { msg ->
            snackbarHostState.showSnackbar(
                message = msg,
                duration = androidx.compose.material3.SnackbarDuration.Short,
            )
        }
    }
    CompositionLocalProvider(
        LocalMusicPlayer provides viewModel.player,
        LocalFullPlayerVisible provides (expanded && state.current != null),
        LocalAddToPlaylist provides requestAddToPlaylist,
        LocalMiniPlayerScrollClearance provides if (state.current != null && !floatingNowPlayingMode && !hideMiniPlayer) 98.dp else 0.dp,
        LocalMiniPlayerSnackbarClearance provides if (miniPlayerVisible) {
            // Keep snackbars clear of the tray: its bottom lift plus its ~80dp card.
            (if (hasBottomNavigation) {
                if (material3NavigationEnabled) 84.dp else 80.dp
            } else {
                14.dp
            }) + 80.dp
        } else {
            0.dp
        },
        LocalBottomNavSlot provides bottomNavSlot,
        LocalChromeCollapse provides chromeCollapse,
        LocalLiquidGlassBackdrop provides (if (miniGlass) miniBackdrop else null),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { hostOrigin = it.boundsInRoot().topLeft },
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        // Under the opaque full player the shell is invisible, but drawing it anyway
                        // re-rendered the whole feed (and its path clip, masked on the CPU) every frame.
                        if (contentCovered) return@drawWithContent
                        drawContent()
                        val p = playerExpansion.value.coerceIn(0f, 1f)
                        if (p > 0f) {
                            drawRect(Color.Black.copy(alpha = 0.45f * p))
                        }
                    },
            ) {
                Box(Modifier.fillMaxSize().liquidGlassSource(if (captureMiniBackdrop) miniBackdrop else null)) {
                    // Never expose miniBackdrop inside its own capture subtree — any screen
                    // inside content() that invokes liquidGlassChrome would otherwise trigger
                    // a fatal Kyant drawBackdrop recursive self-capture crash.
                    CompositionLocalProvider(LocalLiquidGlassBackdrop provides null) {
                        com.lastwave.app.ui.common.AmbientAnimationsGate(visible = { !contentCovered }) {
                            content()
                        }
                    }
                }
            }
            // Bottom-chrome tap shield: absorbs stray taps in the gaps/margins around the
            // floating bottom nav bar and mini player so accidental misses never click songs
            // scrolled behind the bar, while vertical scrolling still passes through.
            if (!expanded && (hasBottomNavigation || miniPlayerVisible)) {
                val shieldHeight = when {
                    hasBottomNavigation && miniPlayerVisible -> 158.dp
                    hasBottomNavigation -> 86.dp
                    else -> 88.dp
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                        .height(shieldHeight)
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                var dragged = false
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) {
                                        if (!dragged) change.consume()
                                        break
                                    }
                                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                        dragged = true
                                        break
                                    }
                                }
                            }
                        },
                )
            }
            // Small "Queue switched · Undo" notice for the first couple of songs after
            // a sudden switch (e.g. Play on a song outside the current queue). It is
            // deliberately a notice chip — NOT a song-title bar — so it can never be
            // mistaken for a second now-playing bar showing a different song.
            AnimatedVisibility(
                visible = !expanded && undoQueueSwitch != null && !hideMiniPlayer,
                enter = slideInVertically { it / 2 } + fadeIn(),
                exit = slideOutVertically { it / 2 } + fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(2f)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .padding(
                        bottom = (if (hasBottomNavigation) 84.dp else 14.dp) +
                            if (miniPlayerVisible || floatingNowPlayingMode) 82.dp else 10.dp,
                        start = 16.dp,
                        end = 16.dp,
                    ),
            ) {
                val snap = undoQueueSwitch
                if (snap != null) {
                    val noticeText = if (snap.displayLabel == "previous queue") {
                        "Queue switched \u00b7 Undo restores your previous queue"
                    } else {
                        "Queue switched \u00b7 Undo goes back to ${snap.displayLabel}"
                    }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.96f),
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                        shadowElevation = 8.dp,
                        tonalElevation = 4.dp,
                        modifier = Modifier.widthIn(max = 520.dp).wrapContentWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.History,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.inversePrimary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = noticeText,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            TextButton(
                                onClick = viewModel::undoQueueSwitch,
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.inversePrimary,
                                ),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) {
                                Text("Undo", fontWeight = FontWeight.Bold)
                            }
                            IconButton(
                                onClick = viewModel::dismissQueueSwitchUndo,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = "Dismiss",
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }
            }
            if (state.current != null && !floatingNowPlayingMode && !hideMiniPlayer && showMiniPlayer) {
                val miniBottomPadding = if (hasBottomNavigation) {
                    if (material3NavigationEnabled) 84.dp else 80.dp
                } else {
                    14.dp
                }
                MiniPlayer(
                    state = state,
                    progressState = viewModel.miniProgressState,
                    onExpand = { expanded = true },
                    onToggle = viewModel.player::togglePlayPause,
                    onPrevious = viewModel.player::previous,
                    onNext = viewModel.player::next,
                    onClose = { miniCollapsed = true },
                    bottomPadding = miniBottomPadding,
                    edgeToEdge = !hasBottomNavigation,
                    backdrop = if (miniGlass) miniBackdrop else null,
                    onCardBounds = { rootBounds ->
                        if (playerExpansion.value == 0f) {
                            miniCardBounds = rootBounds.translate(-hostOrigin)
                        }
                    },
                    compactProgress = chromeCollapse.progress,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .zIndex(if (miniOnTop || chromeDocking) 1f else 0f)
                        .graphicsLayer {
                            val p = playerExpansion.value.coerceIn(0f, 1f)
                            alpha = (1f - p * 2.2f).coerceIn(0f, 1f)
                            // Follow the morphing card's top edge as it rises.
                            translationY = -(miniCardBounds?.top ?: 0f) * p
                        }
                        .dockBesidePill(miniBottomPadding, chromeCollapse.progress),
                )
            }

            var showOverlaySleepTimerDialog by remember { mutableStateOf(false) }
            // Sleep Timer Overlay Button (shown whenever timer is active, regardless of mini-player or button mode)
            if (!expanded && (playbackState.sleepTimerRemainingMs != null || playbackState.sleepTimerEndOfQueue)) {
                DraggableSleepTimerOverlay(
                    sleepTimerRemainingMs = playbackState.sleepTimerRemainingMs,
                    onCycleTimer = { showOverlaySleepTimerDialog = true },
                    onCloseTimer = { viewModel.player.setSleepTimerMinutes(0) },
                    sleepTimerEndOfQueue = playbackState.sleepTimerEndOfQueue,
                )
            }
            if (showOverlaySleepTimerDialog) {
                SleepTimerDialog(
                    musicPlayer = viewModel.player,
                    onDismiss = { showOverlaySleepTimerDialog = false },
                )
            }
            val currentTrack = state.current
            if (currentTrack != null && !expanded && floatingNowPlayingMode && !nowPlayingButtonTucked) {
                DraggableNowPlayingButton(
                    track = currentTrack,
                    progressState = viewModel.miniProgressState,
                    isPlaying = state.isPlaying,
                    onExpand = { expanded = true },
                    onClose = {
                        // Long-hold tucks the floating button away and pauses.
                        // It must never wipe the queue/session (it used to call
                        // stopAndClear(), which destroyed the whole queue).
                        viewModel.player.pause()
                        nowPlayingButtonTucked = true
                    },
                )
            }
            var downloadOverlayHidden by rememberSaveable { mutableStateOf(false) }
            LaunchedEffect(activeDownloads.isEmpty()) {
                if (activeDownloads.isEmpty()) downloadOverlayHidden = false
            }
            if (activeDownloads.isNotEmpty() && !expanded && !downloadOverlayHidden) {
                val latestProgress = activeDownloads.firstOrNull()?.progressPercent ?: 0
                com.lastwave.app.ui.download.DraggableDownloadOverlay(
                    activeDownloadsCount = activeDownloads.size,
                    latestProgressPercent = latestProgress,
                    onOpenDownloads = { viewModel.navigateToDownloads() },
                    onHide = {
                        downloadOverlayHidden = true
                        android.widget.Toast.makeText(
                            context.applicationContext,
                            "Download bubble hidden • Downloads continue in background",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
            }
            // The full player is opaque, but a sheet without a pointer handler
            // can let taps in its blank areas fall through to the screen below
            // (most visibly the search field). This invisible shield is below
            // the player layer, so real controls still win the hit test, while
            // everything underneath is unreachable.
            if (expanded && state.current != null) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false).consume()
                                while (true) {
                                    val event = awaitPointerEvent()
                                    event.changes.forEach { it.consume() }
                                    if (event.changes.none { it.pressed }) break
                                }
                            }
                        },
                )
            }
            if ((playerLayerShown || playerMounted) && state.current != null) {
                val sheetDensity = LocalDensity.current
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val p = playerExpansion.value.coerceIn(0f, 1f)
                            // Start rect = mini player card; fallback (button mode / no mini)
                            // = zero-height strip at the bottom, i.e. a reveal from below.
                            val start = miniCardBounds
                                ?: androidx.compose.ui.geometry.Rect(0f, size.height, size.width, size.height)
                            val left = androidx.compose.ui.util.lerp(start.left, 0f, p)
                            val right = androidx.compose.ui.util.lerp(start.right, size.width, p)
                            val top = androidx.compose.ui.util.lerp(start.top, 0f, p)
                            val bottom = androidx.compose.ui.util.lerp(start.bottom, size.height, p)
                            val startRadius = minOf(start.height / 2f, PLAYER_SHEET_CORNER_RADIUS.toPx() + 8.dp.toPx())
                            // Content is anchored to the card's top edge and clipped to the card.
                            translationY = top
                            // Pre-mount frames (p == 0): composed and measured, but not drawn over the mini player.
                            alpha = if (p == 0f) 0f else 1f
                            shape = PlayerMorphShape(left, right, bottom - top, androidx.compose.ui.util.lerp(startRadius, 0f, p))
                            clip = p < 1f
                        }
                        .drawBehind {
                            // Solid card surface visible until the full player fades in.
                            if (playerExpansion.value < 1f) drawRect(morphCardColor)
                        },
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val p = playerExpansion.value.coerceIn(0f, 1f)
                                // Full player: invisible until 25% expanded, opaque at 100%,
                                // with a 24dp upward settle (PixelMusic FullPlayerVisualState).
                                val contentAlpha = ((p - 0.25f) / 0.75f).coerceIn(0f, 1f)
                                alpha = contentAlpha
                                val settlePx = with(sheetDensity) { 24.dp.toPx() }
                                translationY = androidx.compose.ui.util.lerp(settlePx, 0f, contentAlpha)
                            },
                    ) {
                        PredictiveBackScreen(
                            enabled = expanded && state.current != null && currentTab == FullPlayerTab.NOW_PLAYING,
                            // The player's only back handler: leave Player Lyrics first, then close.
                            onBack = { if (playerLyrics) playerLyrics = false else expanded = false },
                        ) {
                            ExpandedPlayer(
                                viewModel = viewModel,
                                currentTab = currentTab,
                                onTabChange = { currentTab = it },
                                playerLyrics = playerLyrics,
                                onPlayerLyricsChange = { playerLyrics = it },
                                onRetryLyrics = viewModel::retryLyrics,
                                onCollapse = { expanded = false },
                                onOpenArtist = { artist ->
                                    expanded = false
                                    viewModel.openArtist(artist)
                                },
                                onDragStatusChange = { isPlayerDragging = it },
                                isOpen = expanded,
                                isExpandSettled = isExpandSettled,
                                onEnterAod = { aodActive = true },
                            )
                        }
                    }
                }
            }

            if (hasBottomNavigation && showBottomNav) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val p = if (state.current == null) 1f else (1f - playerExpansion.value * 1.6f).coerceIn(0f, 1f)
                            val e = if (state.current == null) 0f else playerExpansion.value.coerceIn(0f, 1f)
                            alpha = p
                            // Nav bar sinks off the bottom as the player card grows.
                            translationY = e * 96.dp.toPx()
                        },
                ) {
                    CompositionLocalProvider(LocalMd3NavBar provides material3NavigationEnabled) {
                        bottomNavSlot.value(material3NavigationEnabled)
                    }
                }
            }
            
            if (aodActive) {
                val aodLyrics = lyricsState
                val aodProgress by viewModel.progressState.collectAsStateWithLifecycle()
                val aodTrack = playbackState.current ?: state.current
                val aodPrimary = MaterialTheme.colorScheme.primary
                val aodSecondary = MaterialTheme.colorScheme.secondary
                val aodTertiary = MaterialTheme.colorScheme.tertiary
                AlwaysOnDisplayOverlay(
                    track = aodTrack,
                    isPlaying = playbackState.isPlaying,
                    showLyrics = settings.aodShowLyrics,
                    lines = (aodLyrics as? LyricsUiState.Success)?.lines.orEmpty(),
                    isSynced = (aodLyrics as? LyricsUiState.Success)?.isSynced == true,
                    plainLyrics = (aodLyrics as? LyricsUiState.Success)?.plainLyrics,
                    positionMs = aodProgress.positionMs,
                    durationMs = aodProgress.durationMs,
                    lyricsOffsetMs = settings.lyricsOffsetMs,
                    glow = EdgeGlowConfig(
                        enabled = true,
                        mode = settings.edgeGlowMode,
                        motion = settings.edgeGlowMotion,
                        style = settings.aodVisualizerMode,
                        edgeMask = settings.edgeGlowEdges,
                        intensity = settings.edgeGlowIntensity,
                        thickness = settings.edgeGlowThickness,
                        color1 = parseHexColor(settings.edgeGlowColor1, aodPrimary),
                        color2 = parseHexColor(settings.edgeGlowColor2, aodSecondary),
                        color3 = aodTertiary,
                    ),
                    onExit = { aodActive = false },
                    onPlayPause = viewModel.player::togglePlayPause,
                    onPrevious = viewModel.player::previous,
                    onNext = viewModel.player::next,
                    // Hidden pills keep AOD locked to the saved lyrics/animation defaults.
                    onChangeVisualizerMode = viewModel::setAodVisualizerMode.takeIf { settings.aodShowQuickToggles },
                    onToggleShowLyrics = viewModel::setAodShowLyrics.takeIf { settings.aodShowQuickToggles },
                    visualizerMode = settings.aodVisualizerMode,
                    showControls = settings.aodShowControls,
                    showArtwork = settings.aodShowArtwork,
                    modifier = Modifier.zIndex(20f),
                )
                // Consume Back presses while AOD is active so accidental back gestures never
                // dismiss AOD or switch apps — only a strict quick double-tap exits AOD.
                androidx.activity.compose.BackHandler(enabled = true) { /* locked until quick double-tap */ }
            }

            playlistTrack?.let { track ->
                AddToPlaylistDialogHost(
                    viewModel = viewModel,
                    track = track,
                    onDismiss = { playlistTrack = null },
                    onAdd = { playlistIds, duplicatePlaylistIds ->
                        viewModel.addToPlaylists(playlistIds, duplicatePlaylistIds, track)
                        playlistTrack = null
                    },
                    onFindDuplicates = { playlistIds ->
                        viewModel.findDuplicatePlaylistIds(playlistIds, track)
                    },
                    onFindCachedDuplicates = { playlistIds ->
                        viewModel.findCachedDuplicatePlaylistIds(playlistIds, track)
                    },
                    onCreate = { title ->
                        viewModel.createPlaylistAndAdd(title, track)
                        playlistTrack = null
                    },
                )
            }

            MiniPlayerAwareSnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(100f),
            )
        }
    }
}

@Composable
internal fun ExpandedPlayer(
    viewModel: PlayerViewModel,
    currentTab: FullPlayerTab,
    onTabChange: (FullPlayerTab) -> Unit,
    playerLyrics: Boolean,
    onPlayerLyricsChange: (Boolean) -> Unit,
    onRetryLyrics: () -> Unit,
    onCollapse: () -> Unit,
    onOpenArtist: (String) -> Unit,
    onDragStatusChange: (Boolean) -> Unit = {},
    isOpen: Boolean = true,
    isExpandSettled: Boolean = true,
    onEnterAod: (() -> Unit)? = null,
) {
    val state by viewModel.fullPlayerState.collectAsStateWithLifecycle()
    val lyricsState by viewModel.lyricsState.collectAsStateWithLifecycle()
    val lyricsProviderStatuses by viewModel.lyricsProviderStatuses.collectAsStateWithLifecycle()
    val canvas by viewModel.canvasState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val trackOverrides by viewModel.trackOverrides.collectAsStateWithLifecycle()
    val albumOverrides by viewModel.albumOverrides.collectAsStateWithLifecycle()
    val playlistOverrides by viewModel.playlistOverrides.collectAsStateWithLifecycle()
    val playlistTrackOverrides by viewModel.playlistTrackOverrides.collectAsStateWithLifecycle()
    val overridePriority by viewModel.overridePriority.collectAsStateWithLifecycle()
    val likedTrackKeys by viewModel.likedTrackKeys.collectAsStateWithLifecycle()
    val currentTrack = state.current
    val currentOverride = currentTrack?.let {
        trackOverrides[
            com.lastwave.app.data.local.trackOverrideKey(it.title, it.artist, it.videoId)
        ]
    }
    // Effective override = song vs playlist layer (per OverridePriority), then
    // any per-song override scoped to the playlist that is currently playing.
    val currentPlaylistId = state.sourcePlaylistId?.takeIf { it.isNotBlank() }
    val currentEffectiveOverride = currentTrack?.let { track ->
        val key = com.lastwave.app.data.local.trackOverrideKey(track.title, track.artist, track.videoId)
        com.lastwave.app.data.local.resolveEffectiveOverride(
            track = currentOverride,
            playlist = currentPlaylistId?.let { playlistOverrides[it] },
            playlistTrack = currentPlaylistId?.let { pid ->
                playlistTrackOverrides[com.lastwave.app.data.local.playlistTrackOverrideId(pid, key)]?.track
            },
            priority = overridePriority,
        )
    }
    val currentAlbumOverride = currentTrack?.album?.takeIf { it.isNotBlank() }?.let { albumName ->
        albumOverrides[com.lastwave.app.data.local.albumOverrideKey(albumName, currentTrack.artist)]
            ?: albumOverrides[com.lastwave.app.data.local.albumOverrideKey(albumName)]
            ?: albumOverrides.values.firstOrNull { it.album.equals(albumName, ignoreCase = true) }
    }
    val effectivePlayMode = currentEffectiveOverride?.defaultPlayMode
        ?.takeIf { it != com.lastwave.app.data.local.DefaultPlayerMode.FOLLOW_GLOBAL }
        ?: currentAlbumOverride?.defaultPlayMode
        ?: com.lastwave.app.data.local.DefaultPlayerMode.FOLLOW_GLOBAL
    val effectiveVideoDisabled = (currentEffectiveOverride?.videoDisabled == true) ||
        (currentAlbumOverride?.videoDisabled == true) ||
        effectivePlayMode == com.lastwave.app.data.local.DefaultPlayerMode.NONE
    val effectiveCanvasDisabled = (currentEffectiveOverride?.canvasDisabled == true) ||
        (currentAlbumOverride?.canvasDisabled == true) ||
        effectivePlayMode == com.lastwave.app.data.local.DefaultPlayerMode.NONE
    val effectiveAnimationsDisabled = (currentEffectiveOverride?.animationsDisabled == true) ||
        (currentAlbumOverride?.animationsDisabled == true) ||
        effectivePlayMode == com.lastwave.app.data.local.DefaultPlayerMode.NONE
    val effectiveFullBleed = when (effectivePlayMode) {
        com.lastwave.app.data.local.DefaultPlayerMode.FULLSCREEN_ARTWORK -> true
        com.lastwave.app.data.local.DefaultPlayerMode.NONE -> false
        else -> settings.canvasFullBleed
    }
    val effectiveLiveBackground = when (effectivePlayMode) {
        com.lastwave.app.data.local.DefaultPlayerMode.LIVE_BACKGROUND -> true
        com.lastwave.app.data.local.DefaultPlayerMode.NONE -> false
        else -> settings.rotatingBackgroundEnabled && !effectiveAnimationsDisabled
    }

    // Apply per-album / per-track default playing mode whenever the active track changes.
    val overrideTrackKey = currentTrack?.let { it.videoId ?: "${it.artist}|${it.title}" }
    LaunchedEffect(overrideTrackKey, effectivePlayMode) {
        if (overrideTrackKey == null) return@LaunchedEffect
        when (effectivePlayMode) {
            com.lastwave.app.data.local.DefaultPlayerMode.LYRICS -> onTabChange(FullPlayerTab.LYRICS)
            com.lastwave.app.data.local.DefaultPlayerMode.FULLSCREEN_ARTWORK,
            com.lastwave.app.data.local.DefaultPlayerMode.LIVE_BACKGROUND,
            com.lastwave.app.data.local.DefaultPlayerMode.VIDEO,
            com.lastwave.app.data.local.DefaultPlayerMode.NONE -> {
                onPlayerLyricsChange(false)
                onTabChange(FullPlayerTab.NOW_PLAYING)
            }
            com.lastwave.app.data.local.DefaultPlayerMode.FOLLOW_GLOBAL -> Unit
        }
    }
    // Same unified cross-service check (Onyx + Spotify + YT Music + Local).
    val isLiked = currentTrack != null &&
        viewModel.isTrackLiked(currentTrack, likedTrackKeys)
    val youTubeLiked by viewModel.youTubeLiked.collectAsStateWithLifecycle()
    val lyricsOffsetMs by viewModel.liveLyricsOffsetMs.collectAsStateWithLifecycle()
    // Theme fallbacks captured outside remember{}: its calculation is not composable.
    val themePrimary = MaterialTheme.colorScheme.primary
    val themeSecondary = MaterialTheme.colorScheme.secondary
    val previewQueues by viewModel.previewQueues.collectAsStateWithLifecycle()
    val externalHandoffSessions by viewModel.externalHandoffSessions.collectAsStateWithLifecycle()
    val continuingExternalId by viewModel.continuingExternalId.collectAsStateWithLifecycle()
    val autoMixEnabled by viewModel.autoMixEnabled.collectAsStateWithLifecycle()
    val undoQueueSwitch by viewModel.undoQueueSwitch.collectAsStateWithLifecycle()
    FullPlayer(
        state = state,
        progressState = viewModel.progressState,
        player = viewModel.player,
        lyricsState = lyricsState,
        lyricsProviderStatuses = lyricsProviderStatuses,
        onProbeLyricsProviders = viewModel::probeLyricsProviders,
        lyricsStyle = settings.lyricsStyle,
        onSetLyricsStyle = viewModel::setLyricsStyle,
        seekbarStyle = settings.seekbarStyle,
        wavySeekbarEnabled = settings.wavySeekbarEnabled,
        rotatingBackgroundEnabled = effectiveLiveBackground,
        lyricsRotatingBackgroundEnabled = settings.lyricsRotatingBackgroundEnabled && !effectiveAnimationsDisabled,
        playerBackdropStyle = settings.playerBackdropStyle,
        flowSensitivity = settings.flowSensitivity,
        flowBass = settings.flowBass,
        flowMids = settings.flowMids,
        flowTreble = settings.flowTreble,
        fluidBeatSyncEnabled = (settings.fluidBeatSyncEnabled || effectivePlayMode == com.lastwave.app.data.local.DefaultPlayerMode.LIVE_BACKGROUND) && !effectiveAnimationsDisabled,
        lyricsOffsetMs = lyricsOffsetMs,
        onSetLyricsOffsetMs = viewModel::setLyricsOffsetMs,
        lyricsFontScale = settings.lyricsFontScale,
        onSetLyricsFontScale = viewModel::setLyricsFontScale,
        lyricsCentered = settings.lyricsCentered,
        onSetLyricsCentered = viewModel::setLyricsCentered,
        lyricsButtonsAutoHideSeconds = settings.lyricsButtonsAutoHideSeconds,
        translationLanguage = settings.translationLanguage,
        canvas = if (effectiveCanvasDisabled) null else canvas,
        canvasEnabled = (settings.canvasEnabled || effectivePlayMode == com.lastwave.app.data.local.DefaultPlayerMode.LIVE_BACKGROUND) && !effectiveCanvasDisabled,
        canvasFullBleedEnabled = effectiveFullBleed,
        canvasGradientBlurEnabled = settings.canvasGradientBlurEnabled,
        musicVideoEnabled = (settings.musicVideoEnabled || effectivePlayMode == com.lastwave.app.data.local.DefaultPlayerMode.VIDEO) && !effectiveVideoDisabled,
        musicVideoNowPlayingButtonEnabled = (settings.musicVideoNowPlayingButtonEnabled || effectivePlayMode == com.lastwave.app.data.local.DefaultPlayerMode.VIDEO) && !effectiveVideoDisabled,
        preferVideoAutoStart = effectivePlayMode == com.lastwave.app.data.local.DefaultPlayerMode.VIDEO && !effectiveVideoDisabled,
        swipeToChangeTrack = settings.swipeToChangeTrack,
        showAutoEqInVolumePanel = settings.showAutoEqInVolumePanel,
        currentTab = currentTab,
        onTabChange = onTabChange,
        playerLyrics = playerLyrics,
        onPlayerLyricsChange = onPlayerLyricsChange,
        onRetryLyrics = onRetryLyrics,
        onCollapse = onCollapse,
        onOpenArtist = onOpenArtist,
        isLiked = isLiked,
        // One saved state drives the heart and YouTube sync.
        onToggleLiked = { currentTrack?.let(viewModel::toggleLiked) },
        onDoubleTapLike = { currentTrack?.let(viewModel::like) },
        youTubeLiked = youTubeLiked,
        onToggleYouTubeLike = { currentTrack?.let(viewModel::toggleYouTubeLike) },
        onDragStatusChange = onDragStatusChange,
        isOpen = isOpen,
        isExpandSettled = isExpandSettled,
        onSelectLyricsProvider = viewModel::selectLyricsProvider,
        onTryAnotherLyricsSource = viewModel::tryAnotherLyricsSource,
        previewQueues = previewQueues,
        onPlayPreviewQueue = viewModel::playPreviewQueue,
        onSaveRecentQueue = viewModel::savePreviewQueueAsPlaylist,
        onSaveCurrentQueue = viewModel::saveCurrentQueueAsPlaylist,
        externalHandoffSessions = externalHandoffSessions,
        continuingExternalId = continuingExternalId,
        onContinueExternalSession = viewModel::continueExternalSession,
        onRefreshExternalSessions = { viewModel.refreshExternalSessions(force = true) },
        autoMixEnabled = autoMixEnabled,
        onToggleQueueTransitions = viewModel::toggleQueueTransitions,
        onDisableBitPerfectForTransitions = viewModel::disableBitPerfectForTransitions,
        undoQueueSwitch = undoQueueSwitch,
        onUndoQueueSwitch = viewModel::undoQueueSwitch,
        onDismissUndoQueueSwitch = viewModel::dismissQueueSwitchUndo,
        edgeGlow = remember(
            settings.edgeGlowEnabled,
            settings.edgeGlowMode,
            settings.edgeGlowMotion,
            settings.edgeGlowStyle,
            settings.edgeGlowEdges,
            settings.edgeGlowIntensity,
            settings.edgeGlowThickness,
            settings.edgeGlowColor1,
            settings.edgeGlowColor2,
            themePrimary,
            themeSecondary,
        ) {
            EdgeGlowConfig(
                enabled = settings.edgeGlowEnabled,
                mode = settings.edgeGlowMode,
                motion = settings.edgeGlowMotion,
                style = settings.edgeGlowStyle,
                edgeMask = settings.edgeGlowEdges,
                intensity = settings.edgeGlowIntensity,
                thickness = settings.edgeGlowThickness,
                color1 = parseHexColor(settings.edgeGlowColor1, themePrimary),
                color2 = parseHexColor(settings.edgeGlowColor2, themeSecondary),
                color3 = androidx.compose.ui.graphics.lerp(
                    parseHexColor(settings.edgeGlowColor1, themePrimary),
                    parseHexColor(settings.edgeGlowColor2, themeSecondary),
                    0.5f,
                ),
            )
        },
        seekbarColorsOverride = remember(
            settings.seekbarMatchTrackColors,
            settings.seekbarCustomColor1,
            settings.seekbarCustomColor2,
            themePrimary,
            themeSecondary,
        ) {
            if (settings.seekbarMatchTrackColors) {
                null
            } else {
                val first = parseHexColor(settings.seekbarCustomColor1, themePrimary)
                val second = parseHexColor(settings.seekbarCustomColor2, themeSecondary)
                Triple(first, second, androidx.compose.ui.graphics.lerp(first, second, 0.5f))
            }
        },
        onEnterAod = onEnterAod,
    )
}

@Composable
internal fun PlayerArtwork(
    track: PlayableTrack,
    modifier: Modifier,
    corner: androidx.compose.ui.unit.Dp,
    decodeSizePx: Int? = null,
    canvas: com.lastwave.app.data.canvas.CanvasArtwork? = null,
    isPlaying: Boolean = false,
    pausedForTransition: Boolean = false,
    transformations: List<coil.transform.Transformation> = emptyList(),
    onAspectRatioChanged: (Float) -> Unit = {},
) {
    // The sleeve cover and its canvas are stacked in the same bounds: the
    // cover is the placeholder while the video loads, then hands the pixels
    // over as the canvas's own alpha climbs. Without this the static art
    // stays at full opacity underneath the video and shows through wherever
    // the canvas is transparent.
    var sleeveCover by remember(canvas) { mutableFloatStateOf(0f) }
    Box(modifier.clip(RoundedCornerShape(corner)).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
        ArtworkImage(
            name = track.title,
            artist = track.artist,
            embeddedUrl = track.artworkUrl,
            fallbackIcon = Icons.Filled.MusicNote,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    alpha =
                        if (sleeveCover >= 0.95f) 0f else (1f - sleeveCover).coerceIn(0f, 1f)
                },
            decodeSizePx = decodeSizePx,
            transformations = transformations,
        )
        if (canvas != null) {
            CanvasArtworkPlayer(
                canvas = canvas,
                isPlaying = isPlaying,
                pausedForTransition = pausedForTransition,
                onAspectRatioChanged = onAspectRatioChanged,
                onCoverChanged = { sleeveCover = it },
                contentMode = CanvasContentMode.CROP,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** True for files copied by the Local songs importer (app-private storage). */
internal fun PlayableTrack.isImportedLocalFile(): Boolean =
    com.lastwave.app.data.generate.LocalAudioFormats.importedPathOrNull(playbackUrl) != null

// -- Player open/close presentation (crisp, zero-stutter spring) ---

internal val PlayerSheetOpenSpec = spring<Float>(
    dampingRatio = 0.90f,
    stiffness = 340f,
    visibilityThreshold = 0.002f,
)
internal val PlayerSheetCloseSpec = spring<Float>(
    dampingRatio = 0.94f,
    stiffness = 320f,
    visibilityThreshold = 0.002f,
)

/** Top corner radius of the sliding sheet in collapsed/transit state. */
internal val PLAYER_SHEET_CORNER_RADIUS = 28.dp

/**
 * Outline for the morphing player card: a rounded rect spanning [left]..[right]
 * horizontally and 0..[height] vertically (layer is already translated to the card top).
 */
internal data class PlayerMorphShape(
    val left: Float,
    val right: Float,
    val height: Float,
    val radius: Float,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        density: androidx.compose.ui.unit.Density,
    ): Outline {
        val rect = androidx.compose.ui.geometry.Rect(left, 0f, right, height.coerceAtLeast(0f))
        val r = radius.coerceIn(0f, rect.minDimension / 2f)
        return if (r <= 0.5f) {
            Outline.Rectangle(rect)
        } else {
            Outline.Rounded(androidx.compose.ui.geometry.RoundRect(rect, CornerRadius(r, r)))
        }
    }
}
