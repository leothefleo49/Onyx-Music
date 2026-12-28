package com.lastwave.app.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.lastwave.app.playback.rhythm.FluidRhythmEngine
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.sin

/** Draws only the cover palette, so lettering and fragments of the cover never enter the flow. */
@Composable
internal fun ColorFlowBackground(
    colors: List<Color>,
    isPlaying: Boolean,
    beatSync: Boolean,
    sensitivity: Float,
    bass: Float,
    mids: Float,
    treble: Float,
    extraDim: Boolean,
    modifier: Modifier = Modifier,
) {
    val active = isPlaying && rememberPlayerWindowActive()
    DisposableEffect(active, beatSync) {
        if (active && beatSync) FluidRhythmEngine.acquire()
        onDispose { if (active && beatSync) FluidRhythmEngine.release() }
    }
    var phase by remember { mutableFloatStateOf(0f) }
    var pulse by remember { mutableFloatStateOf(0f) }
    var low by remember { mutableFloatStateOf(0f) }
    var mid by remember { mutableFloatStateOf(0f) }
    var high by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(active, beatSync, sensitivity, bass, mids, treble) {
        if (!active) {
            pulse = 0f
            low = 0f
            mid = 0f
            high = 0f
            return@LaunchedEffect
        }
        var last = withFrameNanos { it }
        while (true) {
            delay(32)
            val now = withFrameNanos { it }
            val dt = ((now - last) / 1_000_000_000f).coerceIn(0f, 0.1f)
            last = now
            phase = (phase + dt * 0.24f) % (2f * Math.PI.toFloat())
            if (beatSync) {
                FluidRhythmEngine.tick(dt.coerceAtLeast(0.001f), true)
                val bands = FluidRhythmEngine.currentSpectrum
                low = (bands.take(3).average().toFloat() * bass * sensitivity).coerceIn(0f, 1f)
                mid = (bands.slice(3..5).average().toFloat() * mids * sensitivity).coerceIn(0f, 1f)
                high = (bands.slice(6..7).average().toFloat() * treble * sensitivity).coerceIn(0f, 1f)
                pulse = maxOf(low, mid * 0.8f, high * 0.65f)
            } else {
                pulse = 0f
                low = 0f
                mid = 0f
                high = 0f
            }
        }
    }
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val radius = maxOf(w, h)
        drawRect(Color.Black)
        for (i in 0 until 3) {
            val t = phase + i * 2.0944f
            val energy = when (i) { 0 -> low; 1 -> mid; else -> high }
            val center = Offset(
                w * (0.5f + (0.34f + 0.10f * energy) * cos(t)),
                h * (0.5f + (0.36f + 0.08f * pulse) * sin(t)),
            )
            val color = colors.getOrElse(i) { Color.Gray }
            val opacity = (if (extraDim) 0.38f else 0.52f) * (1f + 0.22f * energy)
            drawRect(Brush.radialGradient(
                colors = listOf(color.copy(alpha = opacity), color.copy(alpha = opacity * 0.46f), Color.Transparent),
                center = center,
                radius = radius * (0.70f + 0.10f * energy),
            ))
        }
    }
}
