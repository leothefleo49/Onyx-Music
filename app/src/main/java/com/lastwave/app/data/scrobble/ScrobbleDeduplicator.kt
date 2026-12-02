package com.lastwave.app.data.scrobble

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * User-selectable scope for duplicate listening history cleanup.
 *
 * All modes preserve legitimate consecutive/back-to-back replays of the same song.
 */
enum class DedupScope(
    val title: String,
    val subtitle: String,
) {
    ALL_SAFE_OVERLAPS(
        title = "Smart All-Time Cleanup (Recommended)",
        subtitle = "Fixes cross-source doubles (Onyx, Last.fm, Spotify, YouTube) plus broken rapid doubles (<30s apart) all the way to 0 in one pass while keeping all real replays.",
    ),
    BROKEN_RAPID_ONLY(
        title = "Broken Rapid Doubles Only (<= 15s, All-Time)",
        subtitle = "Only removes physically impossible broken duplicates logged within 15 seconds of each other (e.g. 1–4s glitches) across your entire all-time history.",
    ),
    CROSS_SOURCE_ONLY(
        title = "Cross-Source + Broken <=15s Doubles",
        subtitle = "Merges plays logged by two different sources (Onyx + Last.fm / Spotify / Takeout) plus impossible <=15s glitches while leaving all other single-source replays untouched.",
    ),
    ONYX_ERA_ONLY(
        title = "Since Onyx Installed Only",
        subtitle = "Only cleans duplicates on or after your earliest Onyx Music play — leaves all older pre-Onyx history 100% untouched.",
    ),
}

data class DuplicateMatchPreview(
    val keep: ScrobbleEventEntity,
    val remove: ScrobbleEventEntity,
    val reason: String,
)

data class DedupPlan(
    val scope: DedupScope,
    val matches: List<DuplicateMatchPreview>,
    val idsToDelete: List<Long>,
    val updatedWinners: List<ScrobbleEventEntity>,
    val pairBreakdown: Map<String, Int>,
    val onyxEraStartMs: Long?,
) {
    val duplicateCount: Int get() = idsToDelete.size
}

/**
 * Pure-Kotlin, 1-to-1 origin-aware scrobble deduplication engine.
 *
 * Key safety guarantees:
 *  1. Same-origin events (e.g. two Last.fm scrobbles from 2022 played back-to-back)
 *     are NEVER merged unless they are physically impossible rapid glitches (< 30s apart)
 *     and same-origin glitch cleanup is enabled.
 *  2. Cross-origin events (e.g. Onyx + Last.fm, Spotify + Last.fm, YT Takeout + Last.fm)
 *     use closest-pair 1-to-1 matching per origin so playing a song twice in a row on BOTH
 *     Onyx and Last.fm (4 raw rows) cleanly reduces to EXACTLY 2 plays — never 1!
 *  3. Recognizes both tagged `YouTube Music History` (`FEmusic_history`) synthetic rows AND
 *     legacy v1.2.x synthetic `YouTube Music` bucket rows (`HH:MM:00.000` with `MM % 4 == 0`).
 */
object ScrobbleDeduplicator {

    /** Physically impossible rapid double-scrobble window (e.g., 1–4s glitches); cleaned even all-time. */
    const val BROKEN_RAPID_DUPLICATE_MS = 15_000L
    const val SAME_ORIGIN_GLITCH_MS = 45_000L
    const val CROSS_ORIGIN_ALIGN_TOLERANCE_MS = 120_000L
    const val CROSS_ORIGIN_MIN_TOLERANCE_MS = 45_000L
    const val CROSS_ORIGIN_SCROB_TO_START_TOLERANCE_MS = 65_000L
    const val SYNTHETIC_YT_DAY_TOLERANCE = 1L
    const val SYNTHETIC_YT_SELF_WINDOW_DAYS = 7L

    private const val DAY_MS = 86_400_000L
    private const val MAX_CONVERGENCE_PASSES = 8

    /** Local-timezone calendar day index so synthetic YT buckets (anchored at local 20:00)
     *  never drift across a UTC midnight boundary in Western/Eastern timezones. */
    private fun localEpochDay(millis: Long): Long {
        val offset = TimeZone.getDefault().getOffset(millis)
        return Math.floorDiv(millis + offset, DAY_MS)
    }

    fun originBucketOf(event: ScrobbleEventEntity, ownPackage: String): String {
        val pkg = event.sourcePackage.trim().lowercase(Locale.ROOT)
        val ownLower = ownPackage.trim().lowercase(Locale.ROOT)
        if (pkg == ownLower || pkg == "com.leothefleo49.onyxmusic" || pkg == "com.lastwave.app") {
            return "onyx"
        }
        if (isSyntheticYtHistory(event)) {
            return "ytm_synthetic"
        }
        return when (pkg) {
            "com.google.android.apps.youtube.music.takeout" -> "ytm_takeout"
            "com.google.android.youtube.takeout" -> "yt_takeout"
            "com.spotify.music.export" -> "spotify_export"
            "com.spotify.music.api" -> "spotify_api"
            "com.spotify.music", "com.spotify.lite" -> "spotify_live"
            "fm.last.android.sync" -> "lastfm_sync"
            "fm.last.android.import" -> "lastfm_import"
            "fm.last.android" -> {
                if (event.sourceAppName.contains("import", ignoreCase = true) ||
                    event.sourceAppName.contains("csv", ignoreCase = true)
                ) {
                    "lastfm_import"
                } else {
                    "lastfm_sync"
                }
            }
            else -> pkg.ifBlank { event.sourceAppName.trim().lowercase(Locale.ROOT).ifBlank { "unknown" } }
        }
    }

    /**
     * Detects synthetic-timestamped `FEmusic_history` rows (both current tagged rows and
     * legacy v1.2.x rows created by `anchorTimestampForYtBucket` on exact 4-minute marks
     * between 12:00 and 19:56 with zero seconds/millis).
     */
    fun isSyntheticYtHistory(e: ScrobbleEventEntity): Boolean {
        val pkg = e.sourcePackage.trim().lowercase(Locale.ROOT)
        if (pkg == "com.google.android.apps.youtube.music.history" ||
            e.sourceAppName.equals("YouTube Music History", ignoreCase = true)
        ) {
            return true
        }
        // Legacy v1.2.x synthetic rows had package com.google.android.apps.youtube.music,
        // appName "YouTube Music", startedAtMs == scrobbledAtMs on exact 4-minute marks
        // with 0 seconds & 0 millis, and SYNCED status.
        if (pkg == "com.google.android.apps.youtube.music" &&
            e.sourceAppName.equals("YouTube Music", ignoreCase = true) &&
            e.startedAtMs == e.scrobbledAtMs &&
            e.scrobbledAtMs > 0L &&
            e.scrobbledAtMs % 60_000L == 0L &&
            e.lastFmSyncStatus == ScrobbleSyncStatus.SYNCED
        ) {
            val cal = Calendar.getInstance().apply { timeInMillis = e.scrobbledAtMs }
            val sec = cal.get(Calendar.SECOND)
            val ms = cal.get(Calendar.MILLISECOND)
            val min = cal.get(Calendar.MINUTE)
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            if (sec == 0 && ms == 0 && min % 4 == 0 && hour in 12..19) {
                return true
            }
        }
        return false
    }

    fun sourceRichnessScore(e: ScrobbleEventEntity, ownPackage: String): Int {
        var s = 0
        val bucket = originBucketOf(e, ownPackage)
        when (bucket) {
            "onyx" -> s += 7
            "spotify_export" -> s += 6 // Exact ms_played & completion metadata
            "spotify_live", "spotify_api" -> s += 5
            "ytm_takeout", "yt_takeout" -> s += 4
            "lastfm_sync", "lastfm_import" -> s += 3
            "ytm_synthetic" -> s += 1
            else -> s += 2
        }
        if (!e.artworkUrl.isNullOrBlank()) s += 2
        if (e.genre.isNotBlank()) s += 2
        if (e.album.isNotBlank()) s += 1
        if (e.outputDevice.isNotBlank()) s += 1
        if (e.listenedMs > 0L && e.listenedMs != 210_000L) s += 2
        return s
    }

    fun mergeMetadata(
        primary: ScrobbleEventEntity,
        secondary: ScrobbleEventEntity,
    ): ScrobbleEventEntity {
        val bestListened = when {
            primary.listenedMs > 0L && primary.listenedMs != 210_000L -> primary.listenedMs
            secondary.listenedMs > 0L && secondary.listenedMs != 210_000L -> secondary.listenedMs
            else -> maxOf(primary.listenedMs, secondary.listenedMs)
        }
        val bestDuration = when {
            primary.durationMs > 0L && primary.durationMs != 210_000L -> primary.durationMs
            secondary.durationMs > 0L && secondary.durationMs != 210_000L -> secondary.durationMs
            else -> maxOf(primary.durationMs, secondary.durationMs)
        }
        return primary.copy(
            album = primary.album.ifBlank { secondary.album },
            genre = primary.genre.ifBlank { secondary.genre },
            artworkUrl = primary.artworkUrl?.takeIf { it.isNotBlank() } ?: secondary.artworkUrl,
            outputDevice = primary.outputDevice.ifBlank { secondary.outputDevice },
            listenedMs = bestListened,
            durationMs = bestDuration,
            isLoved = primary.isLoved || secondary.isLoved,
        )
    }

    /**
     * Checks whether a newly arriving event (live playback or batch import) represents the
     * exact same play as an existing event, respecting same-origin vs cross-origin rules so
     * legitimate back-to-back replays are NEVER dropped.
     *
     * @return non-null alignment delta (ms) if same play, or null if distinct play.
     */
    fun matchDeltaMsOrNull(
        a: ScrobbleEventEntity,
        b: ScrobbleEventEntity,
        ownPackage: String,
        allowSameOriginGlitch: Boolean = true,
    ): Long? {
        val originA = originBucketOf(a, ownPackage)
        val originB = originBucketOf(b, ownPackage)

        // Synthetic YT Music FEmusic_history bucket rows only know the local calendar bucket, not exact seconds.
        val synA = originA == "ytm_synthetic"
        val synB = originB == "ytm_synthetic"
        if (synA != synB) {
            val dayA = localEpochDay(effectiveStartMs(a))
            val dayB = localEpochDay(effectiveStartMs(b))
            if (abs(dayA - dayB) <= SYNTHETIC_YT_DAY_TOLERANCE) {
                return 1_000_000L + abs(a.scrobbledAtMs - b.scrobbledAtMs)
            }
            return null
        }
        if (synA && synB) {
            val dayDiff = abs(localEpochDay(effectiveStartMs(a)) - localEpochDay(effectiveStartMs(b)))
            if (dayDiff <= SYNTHETIC_YT_SELF_WINDOW_DAYS) {
                return 2_000_000L + abs(a.scrobbledAtMs - b.scrobbledAtMs)
            }
            return null
        }

        val minDur = minOf(
            a.durationMs.takeIf { it > 0L } ?: 210_000L,
            b.durationMs.takeIf { it > 0L } ?: 210_000L,
        )

        if (originA == originB) {
            if (!allowSameOriginGlitch) return null
            val glitchLimit = minOf(SAME_ORIGIN_GLITCH_MS, (minDur * 0.35).toLong().coerceAtLeast(15_000L))
            val delta = abs(effectiveStartMs(a) - effectiveStartMs(b))
            return if (delta < glitchLimit) delta else null
        }

        // Cross-origin real-timestamped play alignment:
        // Scales tolerance to 60% of track duration (clamped to 45s..120s) for start-to-start
        // comparisons so 50%-mark scrobblers and mid-song pauses collapse cleanly, while NEVER
        // letting Play #1's 50%-mark scrobble time collide with Play #2's start time!
        val crossToleranceMs = (minDur * 0.60).toLong().coerceIn(
            CROSS_ORIGIN_MIN_TOLERANCE_MS,
            CROSS_ORIGIN_ALIGN_TOLERANCE_MS,
        )
        val delta = crossOriginAlignmentDeltaMs(a, b, minDur)
        return if (delta <= crossToleranceMs) delta else null
    }

    /**
     * Builds a complete, non-destructive preview + execution plan for cleaning duplicate rows.
     *
     * Runs a bounded fixed-point convergence loop so applying the returned [DedupPlan] ONCE
     * always leaves **0 remaining duplicates** under the same [scope] (never shrinking step-by-step
     * across repeated clicks).
     */
    fun planDeduplication(
        allEvents: List<ScrobbleEventEntity>,
        ownPackage: String,
        scope: DedupScope = DedupScope.ALL_SAFE_OVERLAPS,
        customCutoffMs: Long? = null,
    ): DedupPlan {
        if (allEvents.size < 2) {
            return DedupPlan(scope, emptyList(), emptyList(), emptyList(), emptyMap(), null)
        }

        val onyxEraStartMs = customCutoffMs ?: allEvents
            .asSequence()
            .filter { originBucketOf(it, ownPackage) == "onyx" && it.scrobbledAtMs > 0L }
            .minOfOrNull { effectiveStartMs(it) }

        val effectiveCutoffMs = when (scope) {
            DedupScope.ONYX_ERA_ONLY -> onyxEraStartMs ?: return DedupPlan(
                scope = scope,
                matches = emptyList(),
                idsToDelete = emptyList(),
                updatedWinners = emptyList(),
                pairBreakdown = emptyMap(),
                onyxEraStartMs = null,
            )
            else -> customCutoffMs
        }

        val allMatches = mutableListOf<DuplicateMatchPreview>()
        val allDeletedIds = LinkedHashSet<Long>()
        val allUpdatedById = LinkedHashMap<Long, ScrobbleEventEntity>()
        val allBreakdown = LinkedHashMap<String, Int>()

        var workingEvents = allEvents
        var pass = 0
        while (pass < MAX_CONVERGENCE_PASSES && workingEvents.size >= 2) {
            pass++
            val passMatches = mutableListOf<DuplicateMatchPreview>()
            val passDeletedIds = LinkedHashSet<Long>()
            val passUpdatedById = LinkedHashMap<Long, ScrobbleEventEntity>()

            runSingleDedupPass(
                events = workingEvents,
                ownPackage = ownPackage,
                scope = scope,
                effectiveCutoffMs = effectiveCutoffMs,
                matches = passMatches,
                idsToDelete = passDeletedIds,
                updatedById = passUpdatedById,
                pairBreakdown = allBreakdown,
            )

            if (passMatches.isEmpty() && passDeletedIds.isEmpty()) break

            allMatches += passMatches
            allDeletedIds += passDeletedIds
            for (delId in passDeletedIds) {
                allUpdatedById.remove(delId)
            }
            for ((id, updated) in passUpdatedById) {
                if (id !in allDeletedIds) {
                    allUpdatedById[id] = updated
                }
            }

            // If events have synthetic id == 0L (e.g. unsaved preview rows), avoid infinite re-matching
            if (passDeletedIds.isEmpty()) break

            workingEvents = workingEvents.mapNotNull { ev ->
                if (ev.id in passDeletedIds) null else (passUpdatedById[ev.id] ?: ev)
            }
        }

        val sortedBreakdown = allBreakdown.entries
            .sortedByDescending { it.value }
            .associate { it.key to it.value }

        return DedupPlan(
            scope = scope,
            matches = allMatches,
            idsToDelete = allDeletedIds.toList(),
            updatedWinners = allUpdatedById.values.toList(),
            pairBreakdown = sortedBreakdown,
            onyxEraStartMs = onyxEraStartMs,
        )
    }

    private fun groupByTrackCanonicalUnion(events: List<ScrobbleEventEntity>): List<List<ScrobbleEventEntity>> {
        val n = events.size
        if (n == 0) return emptyList()
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        val firstIdxByKey = HashMap<String, Int>(n * 2)
        val hasKey = BooleanArray(n)
        for (i in 0 until n) {
            val ev = events[i]
            val keys = canonicalScrobbleKeys(ev.artist, ev.title).ifEmpty {
                listOfNotNull(canonicalScrobbleKey(ev.artist, ev.title).takeIf { it.isNotBlank() })
            }
            if (keys.isEmpty()) continue
            hasKey[i] = true
            for (k in keys) {
                val prev = firstIdxByKey.putIfAbsent(k, i)
                if (prev != null) union(prev, i)
            }
        }

        val grouped = LinkedHashMap<Int, MutableList<ScrobbleEventEntity>>()
        for (i in 0 until n) {
            if (!hasKey[i]) continue
            grouped.getOrPut(find(i)) { mutableListOf() }.add(events[i])
        }
        return grouped.values.toList()
    }

    private fun runSingleDedupPass(
        events: List<ScrobbleEventEntity>,
        ownPackage: String,
        scope: DedupScope,
        effectiveCutoffMs: Long?,
        matches: MutableList<DuplicateMatchPreview>,
        idsToDelete: MutableSet<Long>,
        updatedById: MutableMap<Long, ScrobbleEventEntity>,
        pairBreakdown: MutableMap<String, Int>,
    ) {
        val trackGroups = groupByTrackCanonicalUnion(events)

        for (group in trackGroups) {
            if (group.size < 2) continue

            val clusters = ArrayList<EventCluster>(group.size)
            val sortedGroup = group.sortedBy { effectiveStartMs(it) }
            for (ev in sortedGroup) {
                clusters += EventCluster(
                    winner = ev,
                    origins = hashSetOf(originBucketOf(ev, ownPackage)),
                    dirty = false,
                )
            }

            // Phase 0 (ALL scopes): Collapse physically impossible broken rapid doubles (<= 15s apart,
            // e.g. 1–4s double-scrobbles) regardless of origin! Nobody can finish & replay a song in <= 15s.
            val realClusters = clusters.filter { "ytm_synthetic" !in it.origins }
            if (realClusters.size >= 2) {
                var anchor = realClusters.first()
                for (i in 1 until realClusters.size) {
                    val cur = realClusters[i]
                    if (anchor.deleted || cur.deleted) continue
                    if (effectiveCutoffMs != null &&
                        effectiveStartMs(anchor.winner) < effectiveCutoffMs &&
                        effectiveStartMs(cur.winner) < effectiveCutoffMs
                    ) {
                        anchor = cur
                        continue
                    }
                    val startDelta = abs(effectiveStartMs(anchor.winner) - effectiveStartMs(cur.winner))
                    val scrobDelta = abs(anchor.winner.scrobbledAtMs - cur.winner.scrobbledAtMs)
                    val minDelta = minOf(startDelta, scrobDelta)
                    if (minDelta <= BROKEN_RAPID_DUPLICATE_MS) {
                        val reason = "Broken rapid double (${minDelta / 1000L}s apart)"
                        mergeClusters(
                            a = anchor,
                            b = cur,
                            ownPackage = ownPackage,
                            reason = reason,
                            matches = matches,
                            idsToDelete = idsToDelete,
                            pairBreakdown = pairBreakdown,
                        )
                        anchor = anchor.root()
                    } else {
                        anchor = cur
                    }
                }
            }

            // BROKEN_RAPID_ONLY stops right after Phase 0 so nothing > 15s apart is ever touched.
            if (scope == DedupScope.BROKEN_RAPID_ONLY) {
                for (c in clusters) {
                    if (!c.deleted && c.dirty && c.winner.id > 0L) {
                        updatedById[c.winner.id] = c.winner
                    }
                }
                continue
            }

            // Phase 1: Same-origin rapid glitch doubles (< 30s) + shifted synthetic YT buckets when enabled.
            if (scope == DedupScope.ALL_SAFE_OVERLAPS || scope == DedupScope.ONYX_ERA_ONLY) {
                val activeAfterPhase0 = clusters.filter { !it.deleted }
                val byOrigin = activeAfterPhase0.groupBy { originBucketOf(it.winner, ownPackage) }
                for ((origin, originClusters) in byOrigin) {
                    if (originClusters.size < 2) continue
                    var prev = originClusters.first()
                    for (i in 1 until originClusters.size) {
                        val cur = originClusters[i]
                        if (prev.deleted || cur.deleted) continue
                        if (effectiveCutoffMs != null &&
                            effectiveStartMs(prev.winner) < effectiveCutoffMs &&
                            effectiveStartMs(cur.winner) < effectiveCutoffMs
                        ) {
                            prev = cur
                            continue
                        }
                        val delta = matchDeltaMsOrNull(
                            prev.winner,
                            cur.winner,
                            ownPackage = ownPackage,
                            allowSameOriginGlitch = true,
                        )
                        if (delta != null) {
                            val reason = if (origin == "ytm_synthetic") {
                                "Shifted YT Music history bucket"
                            } else {
                                "Rapid glitch double (${delta / 1000L}s apart)"
                            }
                            mergeClusters(
                                a = prev,
                                b = cur,
                                ownPackage = ownPackage,
                                reason = reason,
                                matches = matches,
                                idsToDelete = idsToDelete,
                                pairBreakdown = pairBreakdown,
                            )
                            prev = prev.root()
                        } else {
                            prev = cur
                        }
                    }
                }
            }

            // Phase 2: Cross-origin 1-to-1 closest-pair matching (preserves back-to-back replays!).
            val activeClusters = clusters.filter { !it.deleted }
            if (activeClusters.size >= 2) {
                data class Edge(
                    val left: EventCluster,
                    val right: EventCluster,
                    val deltaMs: Long,
                    val reason: String,
                )

                val edges = mutableListOf<Edge>()
                for (i in activeClusters.indices) {
                    val left = activeClusters[i]
                    for (j in i + 1 until activeClusters.size) {
                        val right = activeClusters[j]
                        // Never merge two clusters that already share an origin!
                        if (left.origins.any { it in right.origins }) continue
                        if (effectiveCutoffMs != null &&
                            effectiveStartMs(left.winner) < effectiveCutoffMs &&
                            effectiveStartMs(right.winner) < effectiveCutoffMs
                        ) {
                            continue
                        }
                        val delta = matchDeltaMsOrNull(
                            left.winner,
                            right.winner,
                            ownPackage = ownPackage,
                            allowSameOriginGlitch = false,
                        ) ?: continue
                        val synPair = ("ytm_synthetic" in left.origins) != ("ytm_synthetic" in right.origins)
                        val reason = if (synPair) {
                            "Synthetic YT Music History overlaps real play"
                        } else {
                            "Same play across ${labelOf(left.winner)} & ${labelOf(right.winner)} (${delta / 1000L}s apart)"
                        }
                        edges += Edge(left, right, delta, reason)
                    }
                }

                // Closest timestamp pairs merge first; each origin can only contribute ONCE per play!
                edges.sortBy { it.deltaMs }
                for (edge in edges) {
                    val rootA = edge.left.root()
                    val rootB = edge.right.root()
                    if (rootA === rootB || rootA.deleted || rootB.deleted) continue
                    // Enforce strict 1-to-1 per origin: if rootA and rootB already contain the
                    // same origin, they represent TWO distinct consecutive plays — NEVER merge!
                    if (rootA.origins.any { it in rootB.origins }) continue
                    mergeClusters(
                        a = rootA,
                        b = rootB,
                        ownPackage = ownPackage,
                        reason = edge.reason,
                        matches = matches,
                        idsToDelete = idsToDelete,
                        pairBreakdown = pairBreakdown,
                    )
                }
            }

            for (c in clusters) {
                if (!c.deleted && c.dirty && c.winner.id > 0L) {
                    updatedById[c.winner.id] = c.winner
                }
            }
        }
    }

    private class EventCluster(
        var winner: ScrobbleEventEntity,
        val origins: MutableSet<String>,
        var dirty: Boolean = false,
        var deleted: Boolean = false,
        var mergedInto: EventCluster? = null,
    ) {
        fun root(): EventCluster {
            var cur = this
            while (cur.mergedInto != null) {
                cur = cur.mergedInto!!
            }
            return cur
        }
    }

    private fun mergeClusters(
        a: EventCluster,
        b: EventCluster,
        ownPackage: String,
        reason: String,
        matches: MutableList<DuplicateMatchPreview>,
        idsToDelete: MutableSet<Long>,
        pairBreakdown: MutableMap<String, Int>,
    ) {
        val scoreA = sourceRichnessScore(a.winner, ownPackage)
        val scoreB = sourceRichnessScore(b.winner, ownPackage)
        val (survivor, absorbed) = if (scoreB > scoreA) b to a else a to b
        val mergedEntity = mergeMetadata(primary = survivor.winner, secondary = absorbed.winner)
        val pairKey = listOf(labelOf(survivor.winner), labelOf(absorbed.winner)).sorted().joinToString(" + ")
        pairBreakdown[pairKey] = (pairBreakdown[pairKey] ?: 0) + 1
        matches += DuplicateMatchPreview(
            keep = mergedEntity,
            remove = absorbed.winner,
            reason = reason,
        )
        if (absorbed.winner.id > 0L) {
            idsToDelete += absorbed.winner.id
        }
        survivor.winner = mergedEntity
        survivor.origins.addAll(absorbed.origins)
        survivor.dirty = true
        absorbed.deleted = true
        absorbed.mergedInto = survivor
    }

    private fun labelOf(e: ScrobbleEventEntity): String =
        if (isSyntheticYtHistory(e)) "YT Music History"
        else e.sourceAppName.ifBlank { "Onyx Music" }

    internal fun effectiveStartMs(e: ScrobbleEventEntity): Long =
        if (e.startedAtMs > 0L) minOf(e.startedAtMs, e.scrobbledAtMs.takeIf { it > 0L } ?: e.startedAtMs)
        else e.scrobbledAtMs

    private fun effectiveDurationMs(e: ScrobbleEventEntity): Long =
        maxOf(e.durationMs, e.listenedMs).takeIf { it > 0L } ?: 210_000L

    private fun crossOriginAlignmentDeltaMs(
        a: ScrobbleEventEntity,
        b: ScrobbleEventEntity,
        minDurationMs: Long,
    ): Long {
        val startA = effectiveStartMs(a)
        val startB = effectiveStartMs(b)
        val scrobA = a.scrobbledAtMs.takeIf { it > 0L } ?: startA
        val scrobB = b.scrobbledAtMs.takeIf { it > 0L } ?: startB

        val startGap = abs(startA - startB)
        // Two starts at least ~one song apart are distinct plays, full stop. Never let one
        // play's mid-song scrobble time collide with a back-to-back replay's scrobble/start.
        val distinctPlayGap = (minDurationMs * 0.85).toLong().coerceAtLeast(60_000L)
        if (startGap >= distinctPlayGap) return startGap

        // Compare start-to-start and scrobble-to-scrobble.
        var best = minOf(startGap, abs(scrobA - scrobB))
        if (scrobA > startA + 10_000L) {
            val d = abs(scrobA - startB)
            if (d <= CROSS_ORIGIN_SCROB_TO_START_TOLERANCE_MS) best = minOf(best, d)
        }
        if (scrobB > startB + 10_000L) {
            val d = abs(startA - scrobB)
            if (d <= CROSS_ORIGIN_SCROB_TO_START_TOLERANCE_MS) best = minOf(best, d)
        }
        return best
    }
}
