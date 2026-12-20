package com.lastwave.app.playback.resolve

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Probes up to [limit] distinct candidate URLs concurrently with a tight
 * [perProbeTimeoutMs] budget per probe.
 *
 * Callers must pick the method that matches their ranking:
 *  - [selectBestPlayable]: candidates are ordered best-first (e.g. highest
 *    bitrate audio first). All candidates are probed in parallel, but the
 *    highest-ranked playable one wins; rank 0 returns immediately. Use this
 *    for stream formats, where taking whichever probe answers first used to
 *    select a 49 kbps rendition over a 130 kbps one just because the smaller
 *    file responded faster.
 *  - [selectFirstPlayable]: first probe to succeed wins. Use this only where
 *    any healthy URL is equally good (e.g. a mirror/redirect race).
 */
object ParallelProbe {
    const val DEFAULT_PER_PROBE_TIMEOUT_MS = 2_200L
    const val DEFAULT_LIMIT = 4

    private fun <T> uniqueCandidates(
        candidates: List<T>,
        urlOf: (T) -> String,
        limit: Int,
    ): List<T> {
        if (candidates.isEmpty() || limit <= 0) return emptyList()
        val unique = ArrayList<T>(minOf(limit, candidates.size))
        val seenUrls = HashSet<String>()
        for (candidate in candidates) {
            val url = urlOf(candidate)
            if (url.isBlank() || !seenUrls.add(url)) continue
            unique.add(candidate)
            if (unique.size >= limit) break
        }
        return unique
    }

    suspend fun <T> selectFirstPlayable(
        candidates: List<T>,
        urlOf: (T) -> String,
        probe: suspend (T) -> Boolean,
        limit: Int = DEFAULT_LIMIT,
        perProbeTimeoutMs: Long = DEFAULT_PER_PROBE_TIMEOUT_MS,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): T? {
        val unique = uniqueCandidates(candidates, urlOf, limit)
        if (unique.isEmpty()) return null
        if (unique.size == 1) {
            val single = unique[0]
            val ok = runBoundedProbe(single, probe, perProbeTimeoutMs)
            return if (ok) single else null
        }

        val probeScope = CoroutineScope(
            currentCoroutineContext().minusKey(Job) + SupervisorJob() + dispatcher,
        )
        val winners = Channel<T>(capacity = unique.size)
        val remaining = AtomicInteger(unique.size)
        try {
            for (candidate in unique) {
                probeScope.launch {
                    val ok = runBoundedProbe(candidate, probe, perProbeTimeoutMs)
                    if (ok) {
                        winners.trySend(candidate)
                    }
                }.invokeOnCompletion {
                    if (remaining.decrementAndGet() == 0) {
                        winners.close()
                    }
                }
            }
            return winners.receiveCatching().getOrNull()
        } finally {
            winners.close()
            probeScope.cancel()
        }
    }

    /**
     * Probes up to [limit] best-ranked candidates concurrently and returns the
     * highest-ranked one that proved playable. Rank 0 returns as soon as its
     * own probe succeeds; otherwise lower ranks are awaited in preference
     * order while already-started probes run in parallel, so a fast low-quality
     * probe can never beat a slower high-quality one.
     */
    suspend fun <T> selectBestPlayable(
        candidates: List<T>,
        urlOf: (T) -> String,
        probe: suspend (T) -> Boolean,
        limit: Int = DEFAULT_LIMIT,
        perProbeTimeoutMs: Long = DEFAULT_PER_PROBE_TIMEOUT_MS,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): T? {
        val unique = uniqueCandidates(candidates, urlOf, limit)
        if (unique.isEmpty()) return null
        if (unique.size == 1) {
            val single = unique[0]
            val ok = runBoundedProbe(single, probe, perProbeTimeoutMs)
            return if (ok) single else null
        }

        val probeScope = CoroutineScope(
            currentCoroutineContext().minusKey(Job) + SupervisorJob() + dispatcher,
        )
        try {
            val probes = unique.map { candidate ->
                probeScope.async {
                    if (runBoundedProbe(candidate, probe, perProbeTimeoutMs)) candidate else null
                }
            }
            for (probeResult in probes) {
                val winner = probeResult.await()
                if (winner != null) return winner
            }
            return null
        } finally {
            probeScope.cancel()
        }
    }

    private suspend fun <T> runBoundedProbe(
        candidate: T,
        probe: suspend (T) -> Boolean,
        perProbeTimeoutMs: Long,
    ): Boolean {
        return try {
            if (perProbeTimeoutMs > 0L) {
                withTimeoutOrNull(perProbeTimeoutMs) { probe(candidate) } == true
            } else {
                probe(candidate)
            }
        } catch (cancellation: CancellationException) {
            currentCoroutineContext().ensureActive()
            false
        } catch (_: Throwable) {
            false
        }
    }
}
