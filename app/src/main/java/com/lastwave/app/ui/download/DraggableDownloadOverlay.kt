package com.lastwave.app.ui.download

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * A draggable, movable floating download icon that remains visible on-screen
 * whenever downloads are active. Clicking it navigates directly to the downloads page;
 * tapping its close badge or dragging it into the bottom hide target hides it while
 * downloads continue uninterrupted in the background.
 */
@Composable
fun DraggableDownloadOverlay(
    activeDownloadsCount: Int,
    latestProgressPercent: Int,
    modifier: Modifier = Modifier,
    onOpenDownloads: () -> Unit,
    onHide: () -> Unit = {},
) {
    AnimatedVisibility(
        visible = activeDownloadsCount > 0,
        enter = fadeIn(tween(250)) + scaleIn(tween(250)),
        exit = fadeOut(tween(250)) + scaleOut(tween(250)),
        modifier = modifier.fillMaxSize(),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            val haptic = LocalHapticFeedback.current

            val iconSizeDp = 58.dp
            val iconSizePx = with(density) { iconSizeDp.toPx() }
            val screenWidthPx = with(density) { maxWidth.toPx() }
            val screenHeightPx = with(density) { maxHeight.toPx() }

            val minMarginX = with(density) { 12.dp.toPx() }
            val maxMarginX = (screenWidthPx - iconSizePx - minMarginX).coerceAtLeast(minMarginX)
            val minMarginY = with(density) { 60.dp.toPx() }
            val maxMarginY = (screenHeightPx - iconSizePx - with(density) { 110.dp.toPx() }).coerceAtLeast(minMarginY)

            // Initial position: top-right area
            var offsetX by remember { mutableFloatStateOf(maxMarginX) }
            var offsetY by remember { mutableFloatStateOf(with(density) { 140.dp.toPx() }) }
            var isDragging by remember { mutableStateOf(false) }
            val hideZoneCenterX = screenWidthPx / 2f
            val hideZoneCenterY = screenHeightPx - with(density) { 112.dp.toPx() }
            val hideZoneRadiusPx = with(density) { 68.dp.toPx() }
            val bubbleCenterX = offsetX + iconSizePx / 2f
            val bubbleCenterY = offsetY + iconSizePx / 2f
            val overHideZone = isDragging &&
                kotlin.math.hypot(bubbleCenterX - hideZoneCenterX, bubbleCenterY - hideZoneCenterY) <= hideZoneRadiusPx
            LaunchedEffect(minMarginX, maxMarginX, minMarginY, maxMarginY) {
                offsetX = offsetX.coerceIn(minMarginX, maxMarginX)
                offsetY = offsetY.coerceIn(minMarginY, maxMarginY)
            }
            var dragDistance by remember { mutableFloatStateOf(0f) }

            val infiniteTransition = rememberInfiniteTransition(label = "download_pulse")
            val pulseScale by infiniteTransition.animateFloat(
                initialValue = 1.0f,
                targetValue = 1.08f,
                animationSpec = infiniteRepeatable(
                    animation = tween(900, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "scale_pulse",
            )
            val arrowTranslation by infiniteTransition.animateFloat(
                initialValue = -2f,
                targetValue = 3f,
                animationSpec = infiniteRepeatable(
                    animation = tween(700, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "arrow_bounce",
            )

            Box(
                modifier = Modifier
                    .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
                    .size(iconSizeDp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onOpenDownloads
                    )
                    .pointerInput(minMarginX, maxMarginX, minMarginY, maxMarginY) {
                        detectDragGestures(
                            onDragStart = {
                                isDragging = true
                                dragDistance = 0f
                            },
                            onDragEnd = {
                                val droppedInHideZone = kotlin.math.hypot(
                                    (offsetX + iconSizePx / 2f) - hideZoneCenterX,
                                    (offsetY + iconSizePx / 2f) - hideZoneCenterY,
                                ) <= hideZoneRadiusPx
                                isDragging = false
                                if (droppedInHideZone) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onHide()
                                } else if (dragDistance < 15f) {
                                    haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    onOpenDownloads()
                                }
                            },
                            onDragCancel = {
                                isDragging = false
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragDistance += kotlin.math.hypot(dragAmount.x, dragAmount.y)
                                offsetX = (offsetX + dragAmount.x).coerceIn(minMarginX, maxMarginX)
                                offsetY = (offsetY + dragAmount.y).coerceIn(minMarginY, maxMarginY)
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                // Background bubble with glow & border
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceColorAtElevation(8.dp).copy(alpha = 0.92f),
                    shadowElevation = if (isDragging) 12.dp else 8.dp,
                    modifier = Modifier
                        .size(iconSizeDp)
                        .clip(CircleShape)
                        .border(
                            width = 1.5.dp,
                            brush = Brush.linearGradient(
                                colors = listOf(
                                    MaterialTheme.colorScheme.primary,
                                    MaterialTheme.colorScheme.tertiary,
                                ),
                            ),
                            shape = CircleShape,
                        ),
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        // Circular progress indicator
                        if (latestProgressPercent in 1..99) {
                            CircularProgressIndicator(
                                progress = { latestProgressPercent / 100f },
                                modifier = Modifier
                                    .size(iconSizeDp)
                                    .padding(3.dp),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                strokeWidth = 3.dp,
                            )
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .size(iconSizeDp)
                                    .padding(3.dp),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                strokeWidth = 2.5.dp,
                            )
                        }

                        // Animated Download Icon
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = "Downloads in progress",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .size(24.dp)
                                .graphicsLayer {
                                    translationY = arrowTranslation
                                    scaleX = if (isDragging) 1.15f else pulseScale
                                    scaleY = if (isDragging) 1.15f else pulseScale
                                },
                        )
                    }
                }

                // Quick Hide button on top-left corner so users can dismiss the floating circle
                // with one tap while downloads keep running in the background.
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .offset(x = (-4).dp, y = (-4).dp)
                        .size(22.dp)
                        .shadow(4.dp, CircleShape)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                            onHide()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Hide download indicator",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(13.dp),
                    )
                }

                // Badge showing count of remaining songs
                if (activeDownloadsCount > 0) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 2.dp, y = (-2).dp)
                            .size(20.dp)
                            .shadow(4.dp, CircleShape)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                            .border(1.dp, MaterialTheme.colorScheme.surface, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (activeDownloadsCount > 99) "99+" else activeDownloadsCount.toString(),
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }

            // Bottom drag-to-hide target shown while dragging the floating download bubble
            AnimatedVisibility(
                visible = isDragging,
                enter = fadeIn(tween(150)) + scaleIn(tween(150)),
                exit = fadeOut(tween(150)) + scaleOut(tween(150)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 84.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (overHideZone) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.94f)
                    },
                    shadowElevation = if (overHideZone) 10.dp else 6.dp,
                    modifier = Modifier
                        .size(if (overHideZone) 64.dp else 54.dp)
                        .border(
                            width = 1.5.dp,
                            color = if (overHideZone) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant,
                            shape = CircleShape,
                        ),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.VisibilityOff,
                            contentDescription = "Drop here to hide download indicator",
                            tint = if (overHideZone) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}
