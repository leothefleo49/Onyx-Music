package com.lastwave.app.ui.player

import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.lastwave.app.data.artwork.ArtworkNormalizer
import com.lastwave.app.data.local.EdgeGlowMode
import com.lastwave.app.data.lyrics.LyricLine
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.ui.common.ArtworkImage
import com.lastwave.app.ui.common.scrollMarquee
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val AOD_QUICK_DOUBLE_TAP_MIN_MS = 35L
internal const val AOD_QUICK_DOUBLE_TAP_MAX_MS = 250L

/**
 * Pure quick double-tap validator for exiting Always-On Display.
 * Rejects slow double taps (> 250ms) and stray taps far apart on the screen.
 */
internal fun isQuickDoubleTap(
    firstTapElapsedMs: Long,
    secondTapElapsedMs: Long,
    dxPx: Float,
    dyPx: Float,
    maxGapMs: Long = AOD_QUICK_DOUBLE_TAP_MAX_MS,
    maxDistancePx: Float = 160f,
): Boolean {
    if (firstTapElapsedMs <= 0L) return false
    val gap = secondTapElapsedMs - firstTapElapsedMs
    if (gap !in AOD_QUICK_DOUBLE_TAP_MIN_MS..maxGapMs) return false
    val dist = hypot(dxPx.toDouble(), dyPx.toDouble()).toFloat()
    return dist <= maxDistancePx
}

internal data class AodLyricWindow(
    val previous: String? = null,
    val current: String? = null,
    val next: String? = null,
) {
    val hasAny: Boolean get() = !previous.isNullOrBlank() || !current.isNullOrBlank() || !next.isNullOrBlank()
}

internal fun resolveAodLyricWindow(
    showLyrics: Boolean,
    lines: List<LyricLine>,
    isSynced: Boolean,
    plainLyrics: String?,
    positionMs: Long,
    lyricsOffsetMs: Long,
): AodLyricWindow {
    if (!showLyrics) return AodLyricWindow()
    if (isSynced && lines.isNotEmpty()) {
        val t = positionMs + lyricsOffsetMs
        val currentIdx = lines.indexOfLast { it.timeMs <= t }
        return if (currentIdx >= 0) {
            val prev = (currentIdx - 1 downTo 0)
                .firstOrNull { lines[it].text.isNotBlank() }
                ?.let { lines[it].text }
            val curr = lines[currentIdx].text.takeIf { it.isNotBlank() }
            val next = ((currentIdx + 1) until lines.size)
                .firstOrNull { lines[it].text.isNotBlank() }
                ?.let { lines[it].text }
            AodLyricWindow(previous = prev, current = curr, next = next)
        } else {
            val upcoming = lines.firstOrNull { it.text.isNotBlank() }?.text
            AodLyricWindow(next = upcoming)
        }
    }
    val nonBlank = plainLyrics?.lineSequence()
        ?.map { it.trim() }
        ?.filter { it.isNotBlank() }
        ?.take(3)
        ?.toList()
        .orEmpty()
    return AodLyricWindow(
        current = nonBlank.getOrNull(0),
        next = nonBlank.getOrNull(1),
    )
}

private fun formatAodTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val m = totalSec / 60L
    val s = totalSec % 60L
    return "$m:${"%02d".format(s)}"
}

/**
 * Ensures cover-art palette swatches remain luminous on a true-black OLED AOD canvas
 * (where [AmbientEdgeGlow] composites using `BlendMode.Screen`). Dark navy/maroon/black
 * covers otherwise evaluate near-zero luminance and make AOD look unresponsive.
 * Pure Kotlin (no Android ColorUtils dependency) so JVM unit tests can verify it directly.
 */
internal fun liftColorForOledGlow(color: Color, fallback: Color): Color {
    val r = color.red.coerceIn(0f, 1f)
    val g = color.green.coerceIn(0f, 1f)
    val b = color.blue.coerceIn(0f, 1f)
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val l = (max + min) * 0.5f

    // Near-black artwork carries no usable chromatic hue; fall back to the vibrant theme accent.
    if (max < 0.08f) {
        return liftFallbackIfNeeded(fallback)
    }

    val s = if (delta <= 1e-5f) 0f else delta / (1f - kotlin.math.abs(2f * l - 1f)).coerceAtLeast(1e-5f)
    // Pure grayscale / very dark monochrome art: lift into a luminous tint blended gently with fallback.
    if (s < 0.10f) {
        val liftedMono = hslToComposeColor(h = 0f, s = 0f, l = l.coerceIn(0.60f, 0.80f))
        return lerp(liftedMono, liftFallbackIfNeeded(fallback), 0.35f)
    }

    val h = when {
        delta <= 1e-5f -> 0f
        max == r -> 60f * (((g - b) / delta) % 6f)
        max == g -> 60f * (((b - r) / delta) + 2f)
        else -> 60f * (((r - g) / delta) + 4f)
    }.let { if (it < 0f) it + 360f else it }

    val liftedS = s.coerceIn(0.50f, 0.96f)
    val liftedL = l.coerceIn(0.52f, 0.74f)
    return hslToComposeColor(h, liftedS, liftedL)
}

private fun liftFallbackIfNeeded(fallback: Color): Color {
    val max = maxOf(fallback.red, fallback.green, fallback.blue)
    return if (max < 0.40f) lerp(fallback, Color(0xFF7DD3FC), 0.65f) else fallback
}

private fun hslToComposeColor(h: Float, s: Float, l: Float): Color {
    val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
    val x = c * (1f - kotlin.math.abs(((h / 60f) % 2f) - 1f))
    val m = l - c * 0.5f
    val (r1, g1, b1) = when {
        h < 60f -> Triple(c, x, 0f)
        h < 120f -> Triple(x, c, 0f)
        h < 180f -> Triple(0f, c, x)
        h < 240f -> Triple(0f, x, c)
        h < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color(
        red = (r1 + m).coerceIn(0f, 1f),
        green = (g1 + m).coerceIn(0f, 1f),
        blue = (b1 + m).coerceIn(0f, 1f),
        alpha = 1f,
    )
}

/**
 * Unified Always-On Display (AOD):
 *  - True OLED black canvas framed by hardware-matched [AmbientEdgeGlow] (zero corner overlap,
 *    curved perimeter beat bars, exact screen corner radii).
 *  - Shows seamlessly right on top of the open music player popup, keeps the screen awake in
 *    immersive full-screen mode, blocks Back/accidental touches, and ONLY exits on a strict
 *    quick double-tap (<= 250ms, within 56dp).
 *  - Polished 3-line synced lyrics window, subtle accent progress bar, OLED burn-in drift,
 *    generously spaced playback controls, and quick Visualizer + Lyrics toggle pills.
 */
@Composable
internal fun AlwaysOnDisplayOverlay(
    track: PlayableTrack?,
    isPlaying: Boolean,
    showLyrics: Boolean,
    lines: List<LyricLine>,
    isSynced: Boolean,
    plainLyrics: String?,
    positionMs: Long,
    durationMs: Long,
    lyricsOffsetMs: Long,
    glow: EdgeGlowConfig,
    onExit: () -> Unit,
    onPlayPause: (() -> Unit)? = null,
    onPrevious: (() -> Unit)? = null,
    onNext: (() -> Unit)? = null,
    onChangeVisualizerMode: ((String) -> Unit)? = null,
    onToggleShowLyrics: ((Boolean) -> Unit)? = null,
    visualizerMode: String = "glow",
    showControls: Boolean = true,
    showArtwork: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val maxDoubleTapDistPx = remember(density) { with(density) { 56.dp.toPx() } }
    val touchSlopPx = remember(density) { with(density) { 20.dp.toPx() } }
    val currentOnExit by rememberUpdatedState(onExit)

    val effectiveMode = if (glow.mode == EdgeGlowMode.OFF) EdgeGlowMode.ART else glow.mode
    val artworkViewModel = com.lastwave.app.ui.common.LocalArtworkViewModel.current
    val resolvedArtworkMap = artworkViewModel?.resolved?.value
    val fallbackResolvedUrl = remember(track?.title, track?.artist, resolvedArtworkMap) {
        if (track == null || resolvedArtworkMap == null) null
        else resolvedArtworkMap["${track.title.trim().lowercase()}|${track.artist.trim().lowercase()}"]
    }
    val rawArtUrl = track?.artworkUrl?.takeIf { it.isNotBlank() && !it.contains("2a96cbd8b46e442fc41c2b86b821562f") }
        ?: fallbackResolvedUrl?.takeIf { it.isNotBlank() }

    // Extract 3 luminous cover-art colors when ART mode is active.
    // Key remember strictly on (rawArtUrl, effectiveMode) matching LaunchedEffect so consecutive
    // tracks on the same album never wipe extracted art colors to null!
    var artPrimary by remember(rawArtUrl, effectiveMode) { mutableStateOf<Color?>(null) }
    var artSecondary by remember(rawArtUrl, effectiveMode) { mutableStateOf<Color?>(null) }
    var artTertiary by remember(rawArtUrl, effectiveMode) { mutableStateOf<Color?>(null) }
    LaunchedEffect(rawArtUrl, effectiveMode) {
        if (effectiveMode != EdgeGlowMode.ART) return@LaunchedEffect
        val baseUrl = rawArtUrl?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val upscaledUrl = ArtworkNormalizer.upscaleYoutubeArtwork(baseUrl)?.takeIf { it.isNotBlank() } ?: baseUrl
        val candidates = listOf(upscaledUrl, baseUrl).distinct()
        withContext(Dispatchers.Default) {
            var bitmap: android.graphics.Bitmap? = null
            for (candidateUrl in candidates) {
                bitmap = runCatching {
                    val request = ImageRequest.Builder(context)
                        .data(candidateUrl)
                        .memoryCacheKey("$candidateUrl#aod_palette_128")
                        .allowHardware(false)
                        .size(128)
                        .build()
                    ((context.imageLoader.execute(request) as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap
                }.getOrNull()
                if (bitmap != null) break
            }
            val bmp = bitmap ?: return@withContext
            runCatching {
                val palette = Palette.from(bmp).generate()
                val rawPalette = Palette.from(bmp).clearFilters().generate()
                val p = palette.vibrantSwatch ?: palette.lightVibrantSwatch ?: palette.dominantSwatch
                    ?: rawPalette.vibrantSwatch ?: rawPalette.dominantSwatch
                val s = palette.lightVibrantSwatch?.takeIf { it != p }
                    ?: palette.darkVibrantSwatch?.takeIf { it != p }
                    ?: palette.mutedSwatch
                    ?: rawPalette.lightVibrantSwatch?.takeIf { it != p }
                    ?: rawPalette.mutedSwatch
                    ?: p
                val t = palette.darkVibrantSwatch?.takeIf { it != p && it != s }
                    ?: palette.mutedSwatch?.takeIf { it != p && it != s }
                    ?: palette.lightMutedSwatch
                    ?: rawPalette.lightMutedSwatch
                    ?: s
                // Lift dark/monochrome album art so BlendMode.Screen on Color.Black is NEVER invisible!
                artPrimary = p?.let { liftColorForOledGlow(Color(it.rgb), fallback = glow.color1) }
                artSecondary = s?.let { liftColorForOledGlow(Color(it.rgb), fallback = glow.color2) }
                artTertiary = t?.let { liftColorForOledGlow(Color(it.rgb), fallback = lerp(glow.color1, glow.color2, 0.5f)) }
            }
        }
    }

    val targetColor1 = when (effectiveMode) {
        EdgeGlowMode.ART -> artPrimary ?: glow.color1
        else -> glow.color1
    }
    val targetColor2 = when (effectiveMode) {
        EdgeGlowMode.ART -> artSecondary ?: glow.color2
        EdgeGlowMode.CUSTOM -> lerp(glow.color1, Color.White, 0.30f)
        else -> glow.color2
    }
    val targetColor3 = when (effectiveMode) {
        EdgeGlowMode.ART -> artTertiary ?: lerp(targetColor1, targetColor2, 0.5f)
        EdgeGlowMode.CUSTOM -> lerp(glow.color1, targetColor2, 0.5f)
        else -> lerp(glow.color1, glow.color2, 0.5f)
    }
    val resolvedColor1 by animateColorAsState(targetColor1, tween(800), label = "aodColor1")
    val resolvedColor2 by animateColorAsState(targetColor2, tween(800), label = "aodColor2")
    val resolvedColor3 by animateColorAsState(targetColor3, tween(800), label = "aodColor3")

    val resolvedGlow = remember(glow, resolvedColor1, resolvedColor2, resolvedColor3, visualizerMode, effectiveMode) {
        glow.copy(
            enabled = visualizerMode != "off",
            mode = effectiveMode,
            motion = com.lastwave.app.data.local.EdgeGlowMotion.BEAT,
            style = visualizerMode,
            intensity = (glow.intensity * 1.10f).coerceIn(0.45f, 2.2f),
            color1 = resolvedColor1,
            color2 = resolvedColor2,
            color3 = resolvedColor3,
        )
    }

    // Subtle OLED burn-in drift: shifts content gently by +-5px every 45 seconds.
    var shiftStep by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(45_000L)
            shiftStep = (shiftStep + 1) % 8
        }
    }
    val driftOffset = remember(shiftStep) {
        val angle = shiftStep * (PI / 4.0)
        IntOffset((cos(angle) * 5.0).roundToInt(), (sin(angle) * 5.0).roundToInt())
    }

    // Strict quick double-tap hint feedback (flashes briefly on a single or too-slow tap).
    var hintHighlightNonce by remember { mutableLongStateOf(0L) }
    var hintHighlighted by remember { mutableStateOf(false) }
    LaunchedEffect(hintHighlightNonce) {
        if (hintHighlightNonce == 0L) return@LaunchedEffect
        hintHighlighted = true
        delay(1_400L)
        hintHighlighted = false
    }

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    val timeText = remember(now) { SimpleDateFormat("h:mm", Locale.getDefault()).format(Date(now)) }
    val dateText = remember(now) {
        SimpleDateFormat("EEEE, MMMM d", Locale.getDefault()).format(Date(now))
    }

    val lyricWindow = remember(showLyrics, lines, isSynced, plainLyrics, positionMs, lyricsOffsetMs) {
        resolveAodLyricWindow(showLyrics, lines, isSynced, plainLyrics, positionMs, lyricsOffsetMs)
    }

    val effectiveDurationMs = durationMs.takeIf { it > 0L } ?: track?.durationMs?.coerceAtLeast(0L) ?: 0L
    val progressFrac = if (effectiveDurationMs > 0L) {
        (positionMs.toFloat() / effectiveDurationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(maxDoubleTapDistPx, touchSlopPx) {
                var lastTapTimeMs = 0L
                var lastTapPos = Offset.Zero
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val downPos = down.position
                    var moved = false
                    var upPos = downPos
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            upPos = change.position
                            change.consume()
                            break
                        }
                        if ((change.position - downPos).getDistance() > touchSlopPx) {
                            moved = true
                        }
                        // Consume drags so accidental swipes never reach the player sheet below.
                        change.consume()
                    }
                    if (!moved) {
                        val tapTime = SystemClock.elapsedRealtime()
                        val dx = upPos.x - lastTapPos.x
                        val dy = upPos.y - lastTapPos.y
                        if (isQuickDoubleTap(lastTapTimeMs, tapTime, dx, dy, AOD_QUICK_DOUBLE_TAP_MAX_MS, maxDoubleTapDistPx)) {
                            lastTapTimeMs = 0L
                            currentOnExit()
                        } else {
                            lastTapTimeMs = tapTime
                            lastTapPos = upPos
                            hintHighlightNonce++
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // 1. Hardware-matched ambient bezel glow / curved beat bars (zero corner overlap).
        AmbientEdgeGlow(
            config = resolvedGlow,
            isPlaying = isPlaying,
            forceLiveAudio = true,
            modifier = Modifier.fillMaxSize(),
        )

        // 2. Balanced OLED-shifted main layout with generous spacing for clock, art, lyrics, and controls.
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .offset { driftOffset }
                .padding(start = 30.dp, end = 30.dp, top = 28.dp, bottom = 112.dp),
        ) {
            Text(
                text = timeText,
                fontSize = 80.sp,
                fontWeight = FontWeight.ExtraLight,
                color = Color.White.copy(alpha = 0.96f),
                letterSpacing = 2.sp,
                maxLines = 1,
            )
            Text(
                text = dateText.uppercase(Locale.getDefault()),
                fontSize = 12.sp,
                letterSpacing = 3.5.sp,
                color = Color.White.copy(alpha = 0.48f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(22.dp))

            if (showArtwork && track != null) {
                Box(contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .size(196.dp)
                            .background(
                                Brush.radialGradient(
                                    0f to resolvedColor1.copy(alpha = if (isPlaying) 0.34f else 0.14f),
                                    0.55f to resolvedColor2.copy(alpha = if (isPlaying) 0.14f else 0.05f),
                                    1f to Color.Transparent,
                                ),
                                CircleShape,
                            ),
                    )
                    ArtworkImage(
                        name = track.title,
                        artist = track.artist,
                        embeddedUrl = ArtworkNormalizer.upscaleYoutubeArtwork(track.artworkUrl),
                        fallbackIcon = Icons.Filled.MusicNote,
                        decodeSizePx = 512,
                        modifier = Modifier
                            .size(148.dp)
                            .clip(RoundedCornerShape(24.dp))
                            .border(
                                width = 1.dp,
                                brush = Brush.linearGradient(
                                    listOf(
                                        resolvedColor1.copy(alpha = 0.55f),
                                        resolvedColor2.copy(alpha = 0.35f),
                                    ),
                                ),
                                shape = RoundedCornerShape(24.dp),
                            ),
                    )
                }
                Spacer(Modifier.height(14.dp))
            }

            Text(
                text = track?.title ?: "Nothing playing",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White.copy(alpha = 0.96f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 520.dp).scrollMarquee(),
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = track?.artist.orEmpty(),
                fontSize = 14.sp,
                color = lerp(Color.White, resolvedColor1, 0.28f).copy(alpha = 0.74f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 520.dp).scrollMarquee(),
            )

            // Subtle accent playback progress bar so users see track progress at a glance.
            if (effectiveDurationMs > 0L) {
                Spacer(Modifier.height(14.dp))
                Column(
                    modifier = Modifier.widthIn(max = 280.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.14f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progressFrac)
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(resolvedColor1.copy(alpha = 0.92f), resolvedColor2.copy(alpha = 0.92f)),
                                    ),
                                ),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = formatAodTime(positionMs),
                            fontSize = 10.sp,
                            color = Color.White.copy(alpha = 0.42f),
                        )
                        Text(
                            text = formatAodTime(effectiveDurationMs),
                            fontSize = 10.sp,
                            color = Color.White.copy(alpha = 0.42f),
                        )
                    }
                }
            }

            if (showLyrics && lyricWindow.hasAny) {
                Spacer(Modifier.height(18.dp))
                AnimatedContent(
                    targetState = lyricWindow,
                    transitionSpec = {
                        (fadeIn(tween(300)) + slideInVertically(tween(300)) { it / 5 }) togetherWith
                            (fadeOut(tween(240)) + slideOutVertically(tween(240)) { -it / 5 })
                    },
                    label = "aodLyric",
                ) { win ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .widthIn(max = 560.dp)
                            .heightIn(min = 96.dp, max = 128.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
                    ) {
                        if (!win.previous.isNullOrBlank()) {
                            Text(
                                text = win.previous,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Normal,
                                textAlign = TextAlign.Center,
                                color = Color.White.copy(alpha = 0.24f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (!win.current.isNullOrBlank()) {
                            Text(
                                text = win.current,
                                fontSize = 19.sp,
                                lineHeight = 25.sp,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center,
                                color = Color.White.copy(alpha = 0.96f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (!win.next.isNullOrBlank()) {
                            Text(
                                text = win.next,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Normal,
                                textAlign = TextAlign.Center,
                                color = lerp(Color.White, resolvedColor1, 0.18f).copy(alpha = 0.46f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (showControls && onPlayPause != null) {
                Spacer(Modifier.height(22.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(32.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onPrevious != null) {
                        IconButton(
                            onClick = onPrevious,
                            modifier = Modifier.size(50.dp),
                        ) {
                            Icon(
                                Icons.Filled.SkipPrevious,
                                contentDescription = "Previous",
                                tint = Color.White.copy(alpha = 0.86f),
                                modifier = Modifier.size(32.dp),
                            )
                        }
                    }
                    Surface(
                        onClick = onPlayPause,
                        shape = CircleShape,
                        color = resolvedColor1.copy(alpha = 0.24f),
                        modifier = Modifier
                            .size(64.dp)
                            .border(1.2.dp, resolvedColor1.copy(alpha = 0.56f), CircleShape),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (isPlaying) "Pause" else "Play",
                                tint = Color.White.copy(alpha = 0.98f),
                                modifier = Modifier.size(34.dp),
                            )
                        }
                    }
                    if (onNext != null) {
                        IconButton(
                            onClick = onNext,
                            modifier = Modifier.size(50.dp),
                        ) {
                            Icon(
                                Icons.Filled.SkipNext,
                                contentDescription = "Next",
                                tint = Color.White.copy(alpha = 0.86f),
                                modifier = Modifier.size(32.dp),
                            )
                        }
                    }
                }
            }
        }

        // 3. Bottom controls: Visualizer style cycler + Lyrics toggle + Quick double-tap hint
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(bottom = 22.dp, start = 20.dp, end = 20.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onChangeVisualizerMode != null) {
                    Surface(
                        onClick = {
                            val idx = VIBE_STYLE_MODES.indexOf(visualizerMode)
                            val next = VIBE_STYLE_MODES[(idx + 1) % VIBE_STYLE_MODES.size]
                            onChangeVisualizerMode(next)
                        },
                        shape = CircleShape,
                        color = Color.White.copy(alpha = 0.08f),
                        modifier = Modifier.border(
                            1.dp,
                            resolvedColor1.copy(alpha = if (visualizerMode == "off") 0.16f else 0.45f),
                            CircleShape,
                        ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AutoAwesome,
                                contentDescription = null,
                                tint = resolvedColor1.copy(alpha = 0.92f),
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(7.dp))
                            Text(
                                text = vibeStyleLabel(visualizerMode),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color.White.copy(alpha = 0.86f),
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (onToggleShowLyrics != null) {
                    Surface(
                        onClick = { onToggleShowLyrics(!showLyrics) },
                        shape = CircleShape,
                        color = if (showLyrics) resolvedColor1.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.06f),
                        modifier = Modifier.border(
                            1.dp,
                            if (showLyrics) resolvedColor1.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.18f),
                            CircleShape,
                        ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Lyrics,
                                contentDescription = null,
                                tint = if (showLyrics) resolvedColor1.copy(alpha = 0.94f) else Color.White.copy(alpha = 0.56f),
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(7.dp))
                            Text(
                                text = if (showLyrics) "Lyrics On" else "Lyrics Off",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color.White.copy(alpha = if (showLyrics) 0.90f else 0.62f),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            Text(
                text = "QUICK DOUBLE-TAP TO EXIT",
                fontSize = 10.sp,
                letterSpacing = 2.2.sp,
                color = Color.White.copy(alpha = if (hintHighlighted) 0.86f else 0.30f),
            )
        }
    }
}
