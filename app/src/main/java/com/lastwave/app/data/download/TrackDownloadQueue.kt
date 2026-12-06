package com.lastwave.app.data.download

import kotlinx.serialization.Serializable

/**
 * A download the user asked for that may not have reached a terminal state yet.
 * Persisted so a process kill, an OEM background sweep or a reboot cannot lose
 * the request: the next app launch resumes it instead of leaving the song
 * silently undownloaded.
 */
@Serializable
internal data class PendingDownloadRequest(
    val key: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val artworkUrl: String? = null,
    val year: String? = null,
    val videoId: String? = null,
    val durationMs: Long? = null,
    val enqueuedAtMs: Long = System.currentTimeMillis(),
)

/** A download that exhausted its automatic retries; surfaced with a Retry action. */
@Serializable
internal data class FailedDownloadRequest(
    val request: PendingDownloadRequest,
    val error: String,
    val failedAtMs: Long = System.currentTimeMillis(),
)
