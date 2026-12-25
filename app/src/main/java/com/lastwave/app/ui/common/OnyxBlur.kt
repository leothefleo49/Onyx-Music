package com.lastwave.app.ui.common

import android.os.Build
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.unit.Dp

/**
 * Android 16+ (SDK 36/37) renders HWUI through the vendor Vulkan driver
 * (`vulkan.samsung.so`). The phone's native RenderThread crashes
 * (`GrVkPipelineState::setAndBindTextures`, 22 Dec 10:10 on 1.6.41 and again
 * 23 Dec 09:31 on 1.6.42 even after Coil switched to software bitmaps) kept
 * happening while playing music with blurred offscreen layers on screen.
 * RenderEffect / Modifier.blur passes allocate extra offscreen render targets
 * and texture bindings in that driver, so they are skipped from SDK 36 on;
 * callers fall back to a small CPU-blurred bitmap (Coil BlurTransformation) or
 * plain translucent scrims instead.
 */
val hwuiBlurSafe: Boolean get() = Build.VERSION.SDK_INT < 36

fun Modifier.safeBlur(radius: Dp): Modifier = if (hwuiBlurSafe) this.blur(radius) else this
