package com.lastwave.app.ui.common

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Spotify-style swipe-right-to-queue wrapper for any bar-shaped row.
 *
 * The action only fires after a deliberate horizontal drag (~45% of the row,
 * minimum 120dp), and the "Add to queue" layer is invisible at rest so it
 * cannot show through a semi-transparent row.
 */
@Composable
fun SwipeToQueueContainer(
    enabled: Boolean,
    onAddToQueue: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    var widthPx by remember { mutableIntStateOf(0) }
    val triggerPx = (widthPx * 0.45f)
        .coerceAtLeast(with(density) { 120.dp.toPx() })
    val maxDragPx = (widthPx * 0.9f).coerceAtLeast(1f)
    val backgroundShape = RoundedCornerShape(12.dp)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { widthPx = it.width },
    ) {
        if (enabled) {
            Row(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        alpha = (offset.value / triggerPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    }
                    .clip(backgroundShape)
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .padding(start = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.PlaylistAdd,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(com.lastwave.app.R.string.menu_add_queue),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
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
                            detectHorizontalDragGestures(
                                onHorizontalDrag = { change, dragAmount ->
                                    change.consume()
                                    scope.launch {
                                        offset.snapTo((offset.value + dragAmount).coerceIn(0f, maxDragPx))
                                    }
                                },
                                onDragEnd = {
                                    if (offset.value >= triggerPx) {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onAddToQueue()
                                    }
                                    scope.launch {
                                        offset.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                                    }
                                },
                                onDragCancel = {
                                    scope.launch { offset.animateTo(0f, spring()) }
                                },
                            )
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
