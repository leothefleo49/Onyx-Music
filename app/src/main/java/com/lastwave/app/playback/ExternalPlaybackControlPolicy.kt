package com.lastwave.app.playback

/** How long an external Pause waits while the selected track is resolving. */
internal const val EXTERNAL_PAUSE_BURST_GRACE_MS = 350L

/** Same-direction skip commands within this window are one physical/AVRCP press. */
internal const val EXTERNAL_SKIP_DUPLICATE_WINDOW_MS = 350L

/**
 * External Play/Pause bursts (Tesla/Grok may send Play -> Pause -> Play faster
 * than a network resolve finishes) must not cancel and restart the resolve on
 * every flip. Deferring the Pause briefly lets a following Play cancel it.
 */
internal fun shouldDeferExternalPause(
    hasPendingPlayRequest: Boolean,
    isBuffering: Boolean,
): Boolean = hasPendingPlayRequest || isBuffering

/** Direction-aware duplicate filter: Next -> Previous is never treated as a duplicate. */
internal fun isDuplicateExternalSkip(
    lastSkipAtMs: Long,
    lastDirection: String,
    nowMs: Long,
    direction: String,
): Boolean = lastDirection == direction &&
    lastSkipAtMs > 0L &&
    nowMs - lastSkipAtMs in 0 until EXTERNAL_SKIP_DUPLICATE_WINDOW_MS
