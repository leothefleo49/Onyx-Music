package com.lastwave.app.ui.common

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Spotify-style swipe-right-to-queue wrapper for any bar-shaped track row.
 *
 * - Claims only rightward horizontal drags so leftward swipes still pass cleanly
 *   to horizontal pagers, carousels, or back gestures.
 * - Triggers after a natural thumb travel (~24% of row width, clamped to 64–96dp)
 *   with an immediate haptic tick when armed so starting from the middle of a row
 *   still reaches the threshold comfortably.
 * - Keeps the "Add to queue" backdrop invisible at rest so it never bleeds behind
 *   semi-transparent now-playing rows.
 */
@Composable
fun SwipeToQueueContainer(
    enabled: Boolean,
    onAddToQueue: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp),
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    val currentOnAddToQueue by rememberUpdatedState(onAddToQueue)
    var widthPx by remember { mutableIntStateOf(0) }
    val minTriggerPx = with(density) { 64.dp.toPx() }
    val maxTriggerPx = with(density) { 96.dp.toPx() }
    val triggerPx = (widthPx * 0.24f).coerceIn(minTriggerPx, maxTriggerPx)
    val maxDragPx = (triggerPx * 1.45f).coerceAtLeast(minTriggerPx)
    // Recomposes only when the thumb actually crosses the trigger, so the
    // label/colour flip is a clear "you've gone far enough" signal.
    val armed by remember(triggerPx) { derivedStateOf { offset.value >= triggerPx } }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .onSizeChanged { widthPx = it.width },
    ) {
        if (enabled) {
            Row(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        // Fade the backdrop in with drag distance and add a
                        // little snap glow once past the trigger.
                        alpha = (offset.value / triggerPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    }
                    .clip(shape)
                    .background(
                        if (armed) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.primaryContainer,
                    )
                    .padding(start = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val tint = if (armed) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onPrimaryContainer
                Icon(
                    if (armed) Icons.Filled.CheckCircle else Icons.AutoMirrored.Filled.PlaylistAdd,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.graphicsLayer {
                        val s = if (armed) 1.18f else 1f
                        scaleX = s
                        scaleY = s
                    },
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(
                        if (armed) com.lastwave.app.R.string.swipe_queue_release
                        else com.lastwave.app.R.string.swipe_queue_hint,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (armed) androidx.compose.ui.text.font.FontWeight.Bold
                    else androidx.compose.ui.text.font.FontWeight.Medium,
                    color = tint,
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationX = offset.value }
                .then(
                    if (enabled) {
                        Modifier.pointerInput(triggerPx, maxDragPx) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                var overSlop = 0f
                                val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                                    if (over > 0f) {
                                        change.consume()
                                        overSlop = over
                                    }
                                }
                                if (drag == null || overSlop <= 0f) return@awaitEachGesture

                                var currentOffset = overSlop.coerceIn(0f, maxDragPx)
                                var armed = currentOffset >= triggerPx
                                if (armed) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                scope.launch { offset.snapTo(currentOffset) }

                                val completed = horizontalDrag(drag.id) { change ->
                                    val dx = change.positionChange().x
                                    change.consume()
                                    val next = (currentOffset + dx).coerceIn(0f, maxDragPx)
                                    currentOffset = next
                                    val nowArmed = next >= triggerPx
                                    if (nowArmed != armed) {
                                        armed = nowArmed
                                        if (nowArmed) {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                    }
                                    scope.launch { offset.snapTo(next) }
                                }

                                if (completed && currentOffset >= triggerPx) {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    currentOnAddToQueue()
                                }
                                scope.launch {
                                    offset.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                                }
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            content()
        }
    }
}
