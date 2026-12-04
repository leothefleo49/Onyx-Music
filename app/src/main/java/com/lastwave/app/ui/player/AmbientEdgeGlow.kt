package com.lastwave.app.ui.player

import android.graphics.Path as AndroidPath
import android.graphics.PathMeasure as AndroidPathMeasure
import android.graphics.RectF
import android.os.Build
import android.view.RoundedCorner
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.lastwave.app.data.local.EdgeGlowEdgeMask
import com.lastwave.app.data.local.EdgeGlowMode
import com.lastwave.app.data.local.EdgeGlowMotion
import com.lastwave.app.playback.rhythm.FluidRhythmEngine
import com.lastwave.app.ui.common.LocalAmbientAnimationsActive
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Exact per-corner physical display radii in pixels (from Android 12+ WindowInsets.getRoundedCorner). */
internal data class DisplayCornerRadii(
    val topLeft: Float = 0f,
    val topRight: Float = 0f,
    val bottomRight: Float = 0f,
    val bottomLeft: Float = 0f,
) {
    fun clampedFor(width: Float, height: Float): DisplayCornerRadii {
        val cap = (min(width, height) * 0.45f).coerceAtLeast(0f)
        return DisplayCornerRadii(
            topLeft = topLeft.coerceIn(0f, cap),
            topRight = topRight.coerceIn(0f, cap),
            bottomRight = bottomRight.coerceIn(0f, cap),
            bottomLeft = bottomLeft.coerceIn(0f, cap),
        )
    }

    fun insetBy(insetPx: Float): DisplayCornerRadii = DisplayCornerRadii(
        topLeft = (topLeft - insetPx).coerceAtLeast(0f),
        topRight = (topRight - insetPx).coerceAtLeast(0f),
        bottomRight = (bottomRight - insetPx).coerceAtLeast(0f),
        bottomLeft = (bottomLeft - insetPx).coerceAtLeast(0f),
    )

    companion object {
        fun uniform(radiusPx: Float): DisplayCornerRadii =
            DisplayCornerRadii(radiusPx, radiusPx, radiusPx, radiusPx)
    }
}

/**
 * Pure geometry helper: given a perimeter point `(px, py)`, unit tangent `(tx, ty)`, and
 * screen center `(cx, cy)`, returns a guaranteed inward-pointing unit normal `(nx, ny)`.
 */
internal fun computeInwardNormal(
    px: Float,
    py: Float,
    tx: Float,
    ty: Float,
    cx: Float,
    cy: Float,
): Pair<Float, Float> {
    var nx = -ty
    var ny = tx
    val len = hypot(nx.toDouble(), ny.toDouble()).toFloat()
    if (len > 1e-5f) {
        nx /= len
        ny /= len
    }
    val toCenterX = cx - px
    val toCenterY = cy - py
    if (nx * toCenterX + ny * toCenterY < 0f) {
        nx = -nx
        ny = -ny
    }
    return nx to ny
}

/**
 * Pure geometry helper: caps inward bar length when consecutive perimeter bars curve
 * around a tight corner so converging inner tips never cross or overlap each other.
 */
internal fun nonOverlappingBarLength(
    desiredLen: Float,
    spacingPx: Float,
    normalDotWithNeighbor: Float,
    minBarLen: Float,
): Float {
    val clampedDot = normalDotWithNeighbor.coerceIn(-1f, 1f)
    // Angle between adjacent inward normals: sin(theta/2) = sqrt((1 - dot)/2).
    // Two bars spaced by `spacingPx` meet at distance R = spacingPx / (2 * sin(theta/2)).
    val halfSin = kotlin.math.sqrt(((1f - clampedDot) * 0.5f).coerceAtLeast(0f))
    if (halfSin < 0.02f) return desiredLen
    val safeRadius = (spacingPx / (2f * halfSin)) * 0.68f
    return min(desiredLen, max(minBarLen, safeRadius))
}

/** Reads physical display corner radii on Android 12+ (API 31+), falling back cleanly on older OS versions. */
internal fun resolveHardwareCornerRadii(view: View?, fallbackPx: Float): DisplayCornerRadii {
    if (view != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val insets = view.rootWindowInsets
        if (insets != null) {
            val tl = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat()
            val tr = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius?.toFloat()
            val br = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius?.toFloat()
            val bl = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius?.toFloat()
            if (tl != null || tr != null || br != null || bl != null) {
                return DisplayCornerRadii(
                    topLeft = tl ?: 0f,
                    topRight = tr ?: 0f,
                    bottomRight = br ?: 0f,
                    bottomLeft = bl ?: 0f,
                )
            }
        }
    }
    return DisplayCornerRadii.uniform(fallbackPx.coerceAtLeast(0f))
}

/** Everything the Lumn-style ambient edge glow & visualizers need, resolved from settings + artwork. */
internal data class EdgeGlowConfig(
    val enabled: Boolean = false,
    val mode: EdgeGlowMode = EdgeGlowMode.ART,
    val motion: EdgeGlowMotion = EdgeGlowMotion.BEAT,
    /** Visual style: "glow" (Lumn Glow), "wave" (Smooth Edge Curve), "bars" (Edge EQ Bars), "aurora" (Aurora Silk), "off". */
    val style: String = "glow",
    /** Bitmask of active edges ([EdgeGlowEdgeMask]: TOP=1, BOTTOM=2, LEFT=4, RIGHT=8). */
    val edgeMask: Int = EdgeGlowEdgeMask.ALL,
    /** 0.2 .. 2.0 */
    val intensity: Float = 1f,
    /** 0.05 .. 1.0 */
    val thickness: Float = 0.42f,
    val color1: Color = Color(0xFF8B5CF6),
    val color2: Color = Color(0xFF22D3EE),
    val color3: Color = Color(0xFFEC4899),
)

internal val VIBE_STYLE_MODES = listOf("glow", "wave", "bars", "aurora", "off")

internal fun vibeStyleLabel(style: String): String = when (style) {
    "glow" -> "Lumn Glow"
    "wave" -> "Smooth Curve"
    "bars" -> "Edge EQ"
    "aurora" -> "Aurora Silk"
    else -> "Off"
}

/** Precomputed continuous hardware-matched rounded-rectangle perimeter cache (rebuilt only on resize). */
private class PerimeterGeometryCache {
    private var cachedW = -1f
    private var cachedH = -1f
    private var cachedInset = -1f
    private var cachedRadii: DisplayCornerRadii? = null

    val outerClipPath = Path()
    val strokePath = Path()
    val ribbonPath = Path()
    val crestPath = Path()

    private val androidPerimeter = AndroidPath()
    private val pathMeasure = AndroidPathMeasure()
    var perimeterLength: Float = 0f
        private set

    // Pre-sampled perimeter points for zero-allocation per-frame rendering
    var sampleCount: Int = 0
        private set
    var xs = FloatArray(0)
        private set
    var ys = FloatArray(0)
        private set
    var nxs = FloatArray(0)
        private set
    var nys = FloatArray(0)
        private set
    var normalDots = FloatArray(0)
        private set

    private val posBuf = FloatArray(2)
    private val tanBuf = FloatArray(2)

    fun ensureBuilt(width: Float, height: Float, insetPx: Float, rawRadii: DisplayCornerRadii, desiredSamples: Int) {
        val radii = rawRadii.clampedFor(width, height)
        if (width == cachedW && height == cachedH && insetPx == cachedInset &&
            radii == cachedRadii && sampleCount == desiredSamples
        ) {
            return
        }
        cachedW = width
        cachedH = height
        cachedInset = insetPx
        cachedRadii = radii

        outerClipPath.reset()
        outerClipPath.addRoundRect(
            RoundRect(
                left = 0f,
                top = 0f,
                right = width,
                bottom = height,
                topLeftCornerRadius = CornerRadius(radii.topLeft, radii.topLeft),
                topRightCornerRadius = CornerRadius(radii.topRight, radii.topRight),
                bottomRightCornerRadius = CornerRadius(radii.bottomRight, radii.bottomRight),
                bottomLeftCornerRadius = CornerRadius(radii.bottomLeft, radii.bottomLeft),
            ),
        )

        val innerRadii = radii.insetBy(insetPx)
        val left = insetPx
        val top = insetPx
        val right = (width - insetPx).coerceAtLeast(left + 1f)
        val bottom = (height - insetPx).coerceAtLeast(top + 1f)

        androidPerimeter.reset()
        androidPerimeter.addRoundRect(
            RectF(left, top, right, bottom),
            floatArrayOf(
                innerRadii.topLeft, innerRadii.topLeft,
                innerRadii.topRight, innerRadii.topRight,
                innerRadii.bottomRight, innerRadii.bottomRight,
                innerRadii.bottomLeft, innerRadii.bottomLeft,
            ),
            AndroidPath.Direction.CW,
        )
        pathMeasure.setPath(androidPerimeter, true)
        perimeterLength = pathMeasure.length.coerceAtLeast(1f)

        sampleCount = desiredSamples.coerceAtLeast(16)
        if (xs.size != sampleCount) {
            xs = FloatArray(sampleCount)
            ys = FloatArray(sampleCount)
            nxs = FloatArray(sampleCount)
            nys = FloatArray(sampleCount)
            normalDots = FloatArray(sampleCount)
        }
        val cx = width * 0.5f
        val cy = height * 0.5f
        for (i in 0 until sampleCount) {
            val dist = (i.toFloat() / sampleCount) * perimeterLength
            pathMeasure.getPosTan(dist, posBuf, tanBuf)
            val px = posBuf[0]
            val py = posBuf[1]
            val (nx, ny) = computeInwardNormal(px, py, tanBuf[0], tanBuf[1], cx, cy)
            xs[i] = px
            ys[i] = py
            nxs[i] = nx
            nys[i] = ny
        }
        for (i in 0 until sampleCount) {
            val prev = (i - 1 + sampleCount) % sampleCount
            val next = (i + 1) % sampleCount
            val dotPrev = nxs[i] * nxs[prev] + nys[i] * nys[prev]
            val dotNext = nxs[i] * nxs[next] + nys[i] * nys[next]
            normalDots[i] = min(dotPrev, dotNext)
        }
    }

    fun sampleAtFraction(frac: Float, outPos: FloatArray) {
        val wrapped = ((frac % 1f) + 1f) % 1f
        pathMeasure.getPosTan(wrapped * perimeterLength, outPos, tanBuf)
    }

    fun buildRingPath(width: Float, height: Float, insetPx: Float, radii: DisplayCornerRadii): Path {
        val r = radii.clampedFor(width, height).insetBy(insetPx)
        val left = insetPx
        val top = insetPx
        val right = (width - insetPx).coerceAtLeast(left + 1f)
        val bottom = (height - insetPx).coerceAtLeast(top + 1f)
        strokePath.reset()
        strokePath.addRoundRect(
            RoundRect(
                left = left,
                top = top,
                right = right,
                bottom = bottom,
                topLeftCornerRadius = CornerRadius(r.topLeft, r.topLeft),
                topRightCornerRadius = CornerRadius(r.topRight, r.topRight),
                bottomRightCornerRadius = CornerRadius(r.bottomRight, r.bottomRight),
                bottomLeftCornerRadius = CornerRadius(r.bottomLeft, r.bottomLeft),
            ),
        )
        return strokePath
    }
}

/**
 * Computes `[0f..1f]` visibility weight for a perimeter point `(x, y)` based on which
 * edges are selected in [edges]. When all 4 edges are enabled returns `1f` everywhere.
 */
private fun edgeVisibilityWeight(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    radii: DisplayCornerRadii,
    edges: Int,
): Float {
    if ((edges and EdgeGlowEdgeMask.ALL) == EdgeGlowEdgeMask.ALL) return 1f
    val topZone = max(radii.topLeft, radii.topRight) + 12f
    val bottomZone = max(radii.bottomLeft, radii.bottomRight) + 12f
    val leftZone = max(radii.topLeft, radii.bottomLeft) + 12f
    val rightZone = max(radii.topRight, radii.bottomRight) + 12f

    val nearTop = y <= topZone
    val nearBottom = y >= h - bottomZone
    val nearLeft = x <= leftZone
    val nearRight = x >= w - rightZone

    var active = 0f
    var total = 0f
    if (nearTop) {
        total += 1f
        if ((edges and EdgeGlowEdgeMask.TOP) != 0) active += 1f
    }
    if (nearBottom) {
        total += 1f
        if ((edges and EdgeGlowEdgeMask.BOTTOM) != 0) active += 1f
    }
    if (nearLeft) {
        total += 1f
        if ((edges and EdgeGlowEdgeMask.LEFT) != 0) active += 1f
    }
    if (nearRight) {
        total += 1f
        if ((edges and EdgeGlowEdgeMask.RIGHT) != 0) active += 1f
    }
    return if (total <= 0f) 0f else (active / total).coerceIn(0f, 1f)
}

/**
 * Hardware-matched ambient screen-border lighting & audio-reactive bezel visualizer.
 *
 * Uses Android 12+ physical [RoundedCorner] radii (`WindowInsets.getRoundedCorner`) and a
 * single continuous rounded-rectangle perimeter (`PathMeasure`) so:
 *  - Every glow, wave, aurora, and beat-bar pattern follows your exact screen glass curve
 *    with zero visible seam or mismatched corner radius.
 *  - Corners never double-blend or collide (`EvenOdd` continuous silk ribbon, concentric
 *    parallel-offset glow rings, and curved normal-projected beat bars with convergence cap).
 *  - All frame reads happen strictly inside the [Canvas] draw phase (zero Compose recomposition).
 */
@Composable
internal fun AmbientEdgeGlow(
    config: EdgeGlowConfig,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    cornerRadiiOverride: DisplayCornerRadii? = null,
    forceLiveAudio: Boolean = false,
) {
    if (!config.enabled || config.mode == EdgeGlowMode.OFF || config.style == "off") return
    val animActive = LocalAmbientAnimationsActive.current && (forceLiveAudio || rememberPlayerWindowActive())
    val needsLiveAudio = animActive && isPlaying && (
        forceLiveAudio ||
            config.motion == EdgeGlowMotion.BEAT ||
            config.style == "bars" ||
            config.style == "wave"
        )
    val needsFrameLoop = animActive && (forceLiveAudio || config.motion != EdgeGlowMotion.STATIC)

    DisposableEffect(needsLiveAudio) {
        if (needsLiveAudio) FluidRhythmEngine.acquire()
        onDispose { if (needsLiveAudio) FluidRhythmEngine.release() }
    }

    val view = LocalView.current
    val frameClockNanos = remember { mutableLongStateOf(0L) }
    val phaseState = remember { FloatArray(2) } // [fastPhase, slowPhase]
    val fallbackSpectrum = remember { FloatArray(FluidRhythmEngine.SPECTRUM_BAND_COUNT) }
    val geomCache = remember { PerimeterGeometryCache() }
    val orbPosBuf = remember { FloatArray(2) }

    LaunchedEffect(needsFrameLoop, needsLiveAudio, isPlaying, config.motion) {
        if (!needsFrameLoop) return@LaunchedEffect
        var lastNanos = 0L
        while (isActive) {
            withFrameNanos { now ->
                val dt = if (lastNanos == 0L) 0.016f else ((now - lastNanos) / 1e9f).coerceIn(0.001f, 0.1f)
                lastNanos = now
                val beat = if (needsLiveAudio) FluidRhythmEngine.tick(dt, isPlaying) else 0f
                val speedMult = when (config.motion) {
                    EdgeGlowMotion.BEAT -> if (isPlaying) 0.65f + beat * 1.15f else 0.22f
                    EdgeGlowMotion.FLOW -> if (isPlaying) 0.95f else 0.35f
                    EdgeGlowMotion.IDLE -> 0.38f
                    EdgeGlowMotion.STATIC -> 0f
                }
                phaseState[0] = (phaseState[0] + dt * 1.25f * speedMult) % (2f * PI.toFloat())
                phaseState[1] = (phaseState[1] + dt * 0.48f * max(0.35f, speedMult)) % (2f * PI.toFloat())
                frameClockNanos.longValue = now
            }
        }
    }

    Canvas(modifier = modifier) {
        @Suppress("UNUSED_VARIABLE")
        val tick = frameClockNanos.longValue
        val w = size.width
        val h = size.height
        if (w <= 1f || h <= 1f) return@Canvas

        val radii = (cornerRadiiOverride ?: resolveHardwareCornerRadii(view, fallbackPx = 28.dp.toPx()))
            .clampedFor(w, h)
        val phase = phaseState[0]
        val slowPhase = phaseState[1]
        val hasLivePcm = needsLiveAudio && isPlaying && FluidRhythmEngine.hasRecentLiveAudio()
        val beat = when {
            hasLivePcm -> FluidRhythmEngine.currentRhythmValue
            // Fallback harmonic pulse for Cast or compressed passthrough (Dolby Atmos/E-AC-3)
            // where no local PCM enters NativeProcessingAudioSink.
            needsLiveAudio && isPlaying -> (0.28f + 0.24f * (0.5f + 0.5f * sin(phase * 2.1f)) + 0.12f * (0.5f + 0.5f * sin(slowPhase * 3.7f))).coerceIn(0f, 1f)
            else -> 0f
        }
        val spectrum = if (hasLivePcm) {
            FluidRhythmEngine.currentSpectrum
        } else if (needsLiveAudio && isPlaying) {
            for (b in fallbackSpectrum.indices) {
                val wave = 0.5f + 0.5f * sin(phase * (1.7f + b * 0.35f) + b * 0.85f)
                fallbackSpectrum[b] = (0.18f + 0.48f * wave).coerceIn(0f, 1f)
            }
            fallbackSpectrum
        } else {
            FluidRhythmEngine.currentSpectrum
        }

        val pulse = when (config.motion) {
            EdgeGlowMotion.BEAT -> if (isPlaying) 0.48f + beat * 0.62f else 0.34f
            EdgeGlowMotion.FLOW -> if (isPlaying) 0.72f + 0.14f * sin(slowPhase) + beat * 0.20f else 0.45f
            EdgeGlowMotion.IDLE -> 0.56f + 0.26f * (0.5f + 0.5f * sin(slowPhase * 1.4f))
            EdgeGlowMotion.STATIC -> 0.78f
        }

        val c1 = config.color1
        val c2 = if (config.mode == EdgeGlowMode.CUSTOM) lerp(c1, Color.White, 0.28f) else config.color2
        val c3 = if (config.mode == EdgeGlowMode.CUSTOM) lerp(c1, c2, 0.5f) else config.color3
        val edges = if (config.edgeMask and EdgeGlowEdgeMask.ALL == 0) EdgeGlowEdgeMask.ALL else config.edgeMask

        val desiredSamples = when (config.style) {
            "bars" -> (((2f * (w + h)) / 13.dp.toPx()).roundToInt()).coerceIn(56, 112)
            "wave" -> 128
            else -> 96
        }
        val perimeterInset = if (config.style == "bars") 2.5.dp.toPx() else 0f
        geomCache.ensureBuilt(w, h, perimeterInset, radii, desiredSamples)

        // Clip strictly to the exact physical rounded-rectangle display boundary so glow/waves
        // never paint an artificial inner corner seam or bleed outside rounded corners.
        clipPath(geomCache.outerClipPath) {
            when (config.style) {
                "wave" -> drawSeamlessSmoothCurve(
                    c1 = c1, c2 = c2, c3 = c3,
                    edges = edges,
                    radii = radii,
                    geom = geomCache,
                    orbPosBuf = orbPosBuf,
                    intensity = config.intensity,
                    thickness = config.thickness,
                    pulse = pulse,
                    beat = beat,
                    spectrum = spectrum,
                    isPlaying = isPlaying,
                    phase = phase,
                    slowPhase = slowPhase,
                )
                "bars" -> drawCurvedPerimeterBars(
                    c1 = c1, c2 = c2, c3 = c3,
                    edges = edges,
                    radii = radii,
                    geom = geomCache,
                    orbPosBuf = orbPosBuf,
                    intensity = config.intensity,
                    thickness = config.thickness,
                    pulse = pulse,
                    spectrum = spectrum,
                    isPlaying = isPlaying,
                    phase = phase,
                    slowPhase = slowPhase,
                )
                "aurora" -> drawSeamlessAuroraSilk(
                    c1 = c1, c2 = c2, c3 = c3,
                    edges = edges,
                    radii = radii,
                    geom = geomCache,
                    orbPosBuf = orbPosBuf,
                    intensity = config.intensity,
                    thickness = config.thickness,
                    pulse = pulse,
                    beat = beat,
                    phase = phase,
                    slowPhase = slowPhase,
                )
                else -> drawSeamlessAmbientBorder(
                    c1 = c1, c2 = c2, c3 = c3,
                    edges = edges,
                    radii = radii,
                    geom = geomCache,
                    orbPosBuf = orbPosBuf,
                    intensity = config.intensity,
                    thickness = config.thickness,
                    pulse = pulse,
                    beat = beat,
                    spectrum = spectrum,
                    phase = phase,
                    slowPhase = slowPhase,
                )
            }
        }
    }
}

private fun blendPerimeterColor(c1: Color, c2: Color, c3: Color, frac: Float, slowPhase: Float): Color {
    val shifted = ((frac + slowPhase / (2f * PI.toFloat())) % 1f + 1f) % 1f
    return when {
        shifted < 1f / 3f -> lerp(c1, c2, shifted * 3f)
        shifted < 2f / 3f -> lerp(c2, c3, (shifted - 1f / 3f) * 3f)
        else -> lerp(c3, c1, (shifted - 2f / 3f) * 3f)
    }
}

/**
 * Seamless Lumn Ambient Border:
 *  - Draws concentric parallel-offset rounded-rectangle strokes following the EXACT hardware
 *    [DisplayCornerRadii] (zero corner double-blending, zero mismatched corner edge line!).
 *  - Glides 6 luminous additive plumes smoothly along the true rounded perimeter path.
 */
private fun DrawScope.drawSeamlessAmbientBorder(
    c1: Color,
    c2: Color,
    c3: Color,
    edges: Int,
    radii: DisplayCornerRadii,
    geom: PerimeterGeometryCache,
    orbPosBuf: FloatArray,
    intensity: Float,
    thickness: Float,
    pulse: Float,
    beat: Float,
    spectrum: FloatArray,
    phase: Float,
    slowPhase: Float,
) {
    val w = size.width
    val h = size.height
    if (w <= 0f || h <= 0f) return

    val safeInt = intensity.coerceIn(0.2f, 2.2f)
    val safeThick = thickness.coerceIn(0.05f, 1f)
    val baseDepth = size.minDimension * (0.065f + safeThick * 0.175f) * (0.90f + beat * 0.24f)
    val peakAlpha = (0.44f * safeInt * pulse).coerceIn(0.08f, 0.80f)

    val mixA = 0.5f + 0.5f * sin(slowPhase)
    val mixB = 0.5f + 0.5f * cos(slowPhase * 0.85f + 1.2f)
    val topColor = lerp(c1, c2, mixA)
    val rightColor = lerp(c2, c3, mixB)
    val bottomColor = lerp(c3, c1, 1f - mixA)
    val leftColor = lerp(c1, c3, mixB)

    if (edges == EdgeGlowEdgeMask.ALL) {
        // 1. Concentric exponential-falloff rings following the exact hardware corner radii.
        // Because each ring is a single closed rounded-rect stroke, corners never overlap or
        // form bright square intersections.
        val ringCount = 10
        val stepDepth = baseDepth / ringCount
        val center = Offset(w * 0.5f, h * 0.5f)
        for (i in 0 until ringCount) {
            val t = i.toFloat() / ringCount
            val falloff = kotlin.math.exp(-t * 3.1f)
            val ringAlpha = (peakAlpha * falloff * 0.42f).coerceIn(0.008f, 0.55f)
            val inset = (i + 0.5f) * stepDepth
            val ringStroke = (stepDepth * 1.45f).coerceAtLeast(2.dp.toPx())
            val ringBrush = Brush.sweepGradient(
                colorStops = arrayOf(
                    0.00f to rightColor.copy(alpha = ringAlpha),
                    0.25f to bottomColor.copy(alpha = ringAlpha),
                    0.50f to leftColor.copy(alpha = ringAlpha),
                    0.75f to topColor.copy(alpha = ringAlpha),
                    1.00f to rightColor.copy(alpha = ringAlpha),
                ),
                center = center,
            )
            val path = geom.buildRingPath(w, h, inset, radii)
            drawPath(
                path = path,
                brush = ringBrush,
                style = Stroke(width = ringStroke, join = StrokeJoin.Round),
                blendMode = BlendMode.Screen,
            )
        }
    } else {
        // Subset of edges: draw soft non-overlapping plumes strictly along the selected edges.
        val count = 28
        val r = (baseDepth * 1.15f).coerceAtLeast(18f)
        for (i in 0 until count) {
            val frac = i.toFloat() / count
            geom.sampleAtFraction(frac, orbPosBuf)
            val ox = orbPosBuf[0]
            val oy = orbPosBuf[1]
            val weight = edgeVisibilityWeight(ox, oy, w, h, radii, edges)
            if (weight <= 0.02f) continue
            val col = blendPerimeterColor(c1, c2, c3, frac, slowPhase)
            val a = (peakAlpha * 0.45f * weight).coerceIn(0.02f, 0.58f)
            drawCircle(
                brush = Brush.radialGradient(
                    0.00f to col.copy(alpha = a),
                    0.45f to col.copy(alpha = a * 0.35f),
                    1.00f to Color.Transparent,
                    center = Offset(ox, oy),
                    radius = r,
                ),
                radius = r,
                center = Offset(ox, oy),
                blendMode = BlendMode.Screen,
            )
        }
    }

    // 2. Six orbiting luminous bezel plumes gliding smoothly along the true rounded perimeter.
    val orbColors = arrayOf(c1, c2, c3, lerp(c1, c2, 0.5f), lerp(c2, c3, 0.5f), lerp(c3, c1, 0.5f))
    val orbRadiusBase = baseDepth * 1.40f
    val orbAlphaBase = (0.38f * safeInt * pulse).coerceIn(0.06f, 0.72f)
    for (i in 0 until 6) {
        val bandEnergy = if (spectrum.size >= 8) spectrum[(i * 7) % 8] else beat
        val frac = ((slowPhase / (2f * PI.toFloat())) + i / 6f) % 1f
        geom.sampleAtFraction(frac, orbPosBuf)
        val ox = orbPosBuf[0]
        val oy = orbPosBuf[1]
        val weight = edgeVisibilityWeight(ox, oy, w, h, radii, edges)
        if (weight <= 0.02f) continue
        val radius = (orbRadiusBase * (0.85f + 0.45f * bandEnergy + 0.14f * sin(phase + i * 1.1f))).coerceAtLeast(18f)
        val alpha = (orbAlphaBase * weight * (0.72f + 0.42f * bandEnergy)).coerceIn(0.04f, 0.76f)
        val orbColor = orbColors[i]
        drawCircle(
            brush = Brush.radialGradient(
                colorStops = arrayOf(
                    0.00f to orbColor.copy(alpha = alpha),
                    0.35f to orbColor.copy(alpha = alpha * 0.42f),
                    0.70f to orbColor.copy(alpha = alpha * 0.10f),
                    1.00f to Color.Transparent,
                ),
                center = Offset(ox, oy),
                radius = radius,
            ),
            radius = radius,
            center = Offset(ox, oy),
            blendMode = BlendMode.Screen,
        )
    }

    // 3. Hardware-matched crisp bezel rim sitting flush on the physical rounded glass edge.
    if (edges == EdgeGlowEdgeMask.ALL) {
        val rimAlpha = (0.34f * safeInt * pulse).coerceIn(0.08f, 0.70f)
        val rimWidth = (1.5f + safeThick * 2.4f).dp.toPx()
        val rimPath = geom.buildRingPath(w, h, rimWidth * 0.5f, radii)
        drawPath(
            path = rimPath,
            brush = Brush.sweepGradient(
                colorStops = arrayOf(
                    0.00f to rightColor.copy(alpha = rimAlpha),
                    0.25f to bottomColor.copy(alpha = rimAlpha),
                    0.50f to leftColor.copy(alpha = rimAlpha),
                    0.75f to topColor.copy(alpha = rimAlpha),
                    1.00f to rightColor.copy(alpha = rimAlpha),
                ),
                center = Offset(w * 0.5f, h * 0.5f),
            ),
            style = Stroke(width = rimWidth, join = StrokeJoin.Round),
            blendMode = BlendMode.Screen,
        )
    }
}

/**
 * Smooth Edge Curve: ONE continuous closed liquid-glow ribbon wrapping all 4 edges AND
 * smoothly curving through every rounded hardware corner with ZERO corner overlap!
 */
private fun DrawScope.drawSeamlessSmoothCurve(
    c1: Color,
    c2: Color,
    c3: Color,
    edges: Int,
    radii: DisplayCornerRadii,
    geom: PerimeterGeometryCache,
    orbPosBuf: FloatArray,
    intensity: Float,
    thickness: Float,
    pulse: Float,
    beat: Float,
    spectrum: FloatArray,
    isPlaying: Boolean,
    phase: Float,
    slowPhase: Float,
) {
    val w = size.width
    val h = size.height
    val count = geom.sampleCount
    if (w <= 0f || h <= 0f || count < 16) return

    // Soft backlit hardware-matched border underneath.
    drawSeamlessAmbientBorder(
        c1 = c1, c2 = c2, c3 = c3,
        edges = edges,
        radii = radii,
        geom = geom,
        orbPosBuf = orbPosBuf,
        intensity = intensity * 0.48f,
        thickness = thickness * 0.72f,
        pulse = pulse,
        beat = beat,
        spectrum = spectrum,
        phase = phase,
        slowPhase = slowPhase,
    )

    val safeInt = intensity.coerceIn(0.2f, 2.2f)
    val safeThick = thickness.coerceIn(0.05f, 1f)
    val maxReach = size.minDimension * (0.048f + safeThick * 0.115f) * (0.78f + pulse * 0.48f)
    val baseReach = 5.dp.toPx() + maxReach * 0.18f
    val spacingPx = geom.perimeterLength / count

    val xs = geom.xs
    val ys = geom.ys
    val nxs = geom.nxs
    val nys = geom.nys
    val dots = geom.normalDots

    val fillAlpha = (0.34f * safeInt * pulse).coerceIn(0.10f, 0.65f)
    val crestAlpha = (0.72f * safeInt * pulse).coerceIn(0.22f, 0.94f)
    val center = Offset(w * 0.5f, h * 0.5f)

    for (layer in 0..1) {
        val reachScale = if (layer == 0) 1.0f else 0.64f
        val hShift = layer * 2.15f
        val ribbon = geom.ribbonPath
        val crest = geom.crestPath
        ribbon.reset()
        crest.reset()
        ribbon.fillType = PathFillType.EvenOdd

        // Outer contour = exact hardware display rounded rect
        ribbon.addPath(geom.outerClipPath)

        // Inner contour = smooth closed quadratic-smoothed wave displaced along inward normals
        val innerX = FloatArray(count)
        val innerY = FloatArray(count)
        for (i in 0 until count) {
            val frac = i.toFloat() / count
            val weight = edgeVisibilityWeight(xs[i], ys[i], w, h, radii, edges)
            // 4 symmetric audio cycles around the perimeter so each edge feels balanced & alive
            val cycleFrac = (frac * 4f) % 1f
            val bandPos = abs(cycleFrac - 0.5f) * 2f
            val live = if (isPlaying && spectrum.size >= 8) {
                FluidRhythmEngine.sampleBand(bandPos)
            } else {
                0.20f
            }
            val organic = 0.5f + 0.5f * sin(frac * 2f * PI.toFloat() * 6f + phase + hShift) *
                cos(frac * 2f * PI.toFloat() * 4f - slowPhase)
            val energy = (live * 0.72f + organic * 0.28f).coerceIn(0f, 1.15f)
            val rawDist = (baseReach + energy * maxReach) * reachScale * weight
            // Cap penetration in tight corners so the inner wave never self-intersects!
            val safeDist = nonOverlappingBarLength(
                desiredLen = rawDist,
                spacingPx = spacingPx,
                normalDotWithNeighbor = dots[i],
                minBarLen = 2.dp.toPx() * weight,
            )
            innerX[i] = xs[i] + nxs[i] * safeDist
            innerY[i] = ys[i] + nys[i] * safeDist
        }

        val startMidX = (innerX[count - 1] + innerX[0]) * 0.5f
        val startMidY = (innerY[count - 1] + innerY[0]) * 0.5f
        ribbon.moveTo(startMidX, startMidY)
        crest.moveTo(startMidX, startMidY)
        for (i in 0 until count) {
            val next = (i + 1) % count
            val midX = (innerX[i] + innerX[next]) * 0.5f
            val midY = (innerY[i] + innerY[next]) * 0.5f
            ribbon.quadraticTo(innerX[i], innerY[i], midX, midY)
            crest.quadraticTo(innerX[i], innerY[i], midX, midY)
        }
        ribbon.close()
        crest.close()

        val layerColorA = if (layer == 0) c1 else c2
        val layerColorB = if (layer == 0) c2 else c3
        val layerColorC = if (layer == 0) c3 else c1
        val ribbonBrush = Brush.sweepGradient(
            colorStops = arrayOf(
                0.00f to layerColorA.copy(alpha = fillAlpha),
                0.33f to layerColorB.copy(alpha = fillAlpha),
                0.66f to layerColorC.copy(alpha = fillAlpha),
                1.00f to layerColorA.copy(alpha = fillAlpha),
            ),
            center = center,
        )
        drawPath(ribbon, brush = ribbonBrush, blendMode = BlendMode.Screen)

        if (layer == 1) {
            val highlight = lerp(c1, Color.White, 0.36f)
            val crestBrush = Brush.sweepGradient(
                colorStops = arrayOf(
                    0.00f to c1.copy(alpha = crestAlpha),
                    0.25f to highlight.copy(alpha = crestAlpha),
                    0.50f to c2.copy(alpha = crestAlpha),
                    0.75f to c3.copy(alpha = crestAlpha),
                    1.00f to c1.copy(alpha = crestAlpha),
                ),
                center = center,
            )
            drawPath(
                crest,
                brush = crestBrush,
                style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                alpha = 0.30f,
                blendMode = BlendMode.Screen,
            )
            drawPath(
                crest,
                brush = crestBrush,
                style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                alpha = 0.88f,
                blendMode = BlendMode.Screen,
            )
        }
    }
}

/**
 * Curved Perimeter Beat Bars (Edge EQ):
 * Distributes evenly spaced glowing EQ bars continuously around ALL 4 sides AND smoothly
 * curving through all 4 hardware rounded corners along the exact inward surface normal,
 * automatically preventing corner bar collision or overlap!
 */
private fun DrawScope.drawCurvedPerimeterBars(
    c1: Color,
    c2: Color,
    c3: Color,
    edges: Int,
    radii: DisplayCornerRadii,
    geom: PerimeterGeometryCache,
    orbPosBuf: FloatArray,
    intensity: Float,
    thickness: Float,
    pulse: Float,
    spectrum: FloatArray,
    isPlaying: Boolean,
    phase: Float,
    slowPhase: Float,
) {
    val w = size.width
    val h = size.height
    val count = geom.sampleCount
    if (w <= 0f || h <= 0f || count < 16) return

    // Soft backlit hardware-matched bezel glow underneath the bars.
    drawSeamlessAmbientBorder(
        c1 = c1, c2 = c2, c3 = c3,
        edges = edges,
        radii = radii,
        geom = geom,
        orbPosBuf = orbPosBuf,
        intensity = intensity * 0.38f,
        thickness = thickness * 0.60f,
        pulse = pulse,
        beat = if (spectrum.isNotEmpty()) spectrum[0] else 0f,
        spectrum = spectrum,
        phase = phase,
        slowPhase = slowPhase,
    )

    val safeInt = intensity.coerceIn(0.2f, 2.2f)
    val safeThick = thickness.coerceIn(0.05f, 1f)
    val maxBarLen = size.minDimension * (0.050f + safeThick * 0.105f) * safeInt.coerceAtMost(1.50f)
    val minBarLen = 3.2.dp.toPx()
    val coreWidth = 3.2.dp.toPx()
    val haloWidth = 9.dp.toPx()
    val spacingPx = geom.perimeterLength / count

    val xs = geom.xs
    val ys = geom.ys
    val nxs = geom.nxs
    val nys = geom.nys
    val dots = geom.normalDots

    for (i in 0 until count) {
        val px = xs[i]
        val py = ys[i]
        val weight = edgeVisibilityWeight(px, py, w, h, radii, edges)
        if (weight <= 0.05f) continue

        val frac = i.toFloat() / count
        // 4 symmetric frequency arcs around the entire rounded perimeter (continuous through corners!)
        val cycleFrac = (frac * 4f) % 1f
        val bandPos = abs(cycleFrac - 0.5f) * 2f
        val live = if (isPlaying && spectrum.size >= 8) {
            FluidRhythmEngine.sampleBand(bandPos)
        } else {
            0.14f + 0.10f * (0.5f + 0.5f * sin(slowPhase + frac * 14f))
        }
        val shimmer = 0.88f + 0.12f * sin(phase * 1.4f + frac * 24f)
        val lvl = (live * shimmer).coerceIn(0.06f, 1.1f)

        val desiredLen = (minBarLen + maxBarLen * lvl) * weight
        val len = nonOverlappingBarLength(
            desiredLen = desiredLen,
            spacingPx = spacingPx,
            normalDotWithNeighbor = dots[i],
            minBarLen = minBarLen * weight,
        )
        val start = Offset(px, py)
        val end = Offset(px + nxs[i] * len, py + nys[i] * len)
        val color = blendPerimeterColor(c1, c2, c3, frac, slowPhase)
        val alpha = ((0.44f + 0.50f * lvl * safeInt.coerceAtMost(1.2f)) * weight).coerceIn(0.18f, 0.96f)

        drawLine(
            color = color.copy(alpha = alpha * 0.28f),
            start = start,
            end = end,
            strokeWidth = haloWidth,
            cap = StrokeCap.Round,
            blendMode = BlendMode.Screen,
        )
        drawLine(
            color = lerp(color, Color.White, 0.24f).copy(alpha = alpha),
            start = start,
            end = end,
            strokeWidth = coreWidth,
            cap = StrokeCap.Round,
            blendMode = BlendMode.Screen,
        )
    }
}

/**
 * Aurora Silk: lush orbiting northern-lights curtains gliding smoothly around the hardware
 * rounded perimeter, clipped cleanly to the physical screen corners.
 */
private fun DrawScope.drawSeamlessAuroraSilk(
    c1: Color,
    c2: Color,
    c3: Color,
    edges: Int,
    radii: DisplayCornerRadii,
    geom: PerimeterGeometryCache,
    orbPosBuf: FloatArray,
    intensity: Float,
    thickness: Float,
    pulse: Float,
    beat: Float,
    phase: Float,
    slowPhase: Float,
) {
    val w = size.width
    val h = size.height
    if (w <= 0f || h <= 0f) return
    val safeInt = intensity.coerceIn(0.2f, 2.2f)
    val safeThick = thickness.coerceIn(0.05f, 1f)
    val radius = size.minDimension * (0.18f + safeThick * 0.15f) * (0.92f + beat * 0.24f)
    val baseAlpha = (0.48f * safeInt * pulse).coerceIn(0.12f, 0.80f)

    val plumeCount = 8
    for (i in 0 until plumeCount) {
        val baseFrac = i.toFloat() / plumeCount
        val drift = (slowPhase / (2f * PI.toFloat())) * (if (i % 2 == 0) 1f else -0.65f)
        val wobble = 0.04f * sin(phase * 0.7f + i * 1.3f)
        val frac = ((baseFrac + drift + wobble) % 1f + 1f) % 1f
        geom.sampleAtFraction(frac, orbPosBuf)
        val ox = orbPosBuf[0]
        val oy = orbPosBuf[1]
        val weight = edgeVisibilityWeight(ox, oy, w, h, radii, edges)
        if (weight <= 0.02f) continue

        val rScale = 0.90f + 0.25f * sin(slowPhase + i * 0.9f)
        val r = (radius * rScale).coerceAtLeast(24f)
        val color = blendPerimeterColor(c1, c2, c3, frac, slowPhase * 0.5f)
        val a = (baseAlpha * weight).coerceIn(0.05f, 0.82f)
        drawCircle(
            brush = Brush.radialGradient(
                colorStops = arrayOf(
                    0.00f to color.copy(alpha = a),
                    0.42f to color.copy(alpha = a * 0.42f),
                    0.78f to color.copy(alpha = a * 0.09f),
                    1.00f to Color.Transparent,
                ),
                center = Offset(ox, oy),
                radius = r,
            ),
            radius = r,
            center = Offset(ox, oy),
            blendMode = BlendMode.Screen,
        )
    }
}

/** Legacy compatibility wrapper kept in case any external preview calls drawEdgeGlow. */
internal fun DrawScope.drawEdgeGlow(
    color1: Color,
    color2: Color,
    intensity: Float,
    thickness: Float,
    pulse: Float,
) {
    val w = size.width
    val h = size.height
    if (w <= 1f || h <= 1f) return
    val radii = DisplayCornerRadii.uniform(28.dp.toPx()).clampedFor(w, h)
    val cache = PerimeterGeometryCache()
    cache.ensureBuilt(w, h, 0f, radii, 64)
    clipPath(cache.outerClipPath) {
        drawSeamlessAmbientBorder(
            c1 = color1,
            c2 = color2,
            c3 = lerp(color1, color2, 0.5f),
            edges = EdgeGlowEdgeMask.ALL,
            radii = radii,
            geom = cache,
            orbPosBuf = FloatArray(2),
            intensity = intensity,
            thickness = thickness,
            pulse = pulse,
            beat = (pulse - 0.45f).coerceIn(0f, 1f),
            spectrum = FluidRhythmEngine.currentSpectrum,
            phase = 0f,
            slowPhase = 0f,
        )
    }
}

/** Utility so callers can keep gradients from washing out black content. */
internal fun glowAlphaFor(beat: Float, base: Float = 0.28f): Float =
    (base + beat.coerceIn(0f, 1f) * 0.42f) * max(0.2f, 1f)

/** Parses a stored "#RRGGBB" colour, falling back when the string is invalid. */
internal fun parseHexColor(hex: String, fallback: Color): Color =
    runCatching { Color(android.graphics.Color.parseColor(hex.trim())) }.getOrDefault(fallback)
