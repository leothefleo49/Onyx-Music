package com.lastwave.app.data.playlist

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import com.lastwave.app.data.local.db.SavedPlaylistDao
import com.lastwave.app.data.local.db.SavedPlaylistEntity
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.isLocalFile
import com.lastwave.app.data.generate.StoredTrack
import com.lastwave.app.data.generate.pinnedWithVideoIdsPreserving
import com.lastwave.app.data.generate.sameSongAs
import com.lastwave.app.data.generate.toGenerated
import com.lastwave.app.data.generate.toStored
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.util.FileExportHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.atomic.AtomicBoolean

/** Port of playlist.js's `lw_playlists` model: id, title, subtitle, mode,
 *  tracks, date. [id] doubles as the creation timestamp (matches the
 *  original's `Date.now()`-based id). */
@Immutable
data class SavedPlaylist(
    val id: Long,
    val title: String,
    val subtitle: String,
    val mode: String,
    val tracks: List<GeneratedTrack>,
    val createdAtMillis: Long,
    val discoverSignature: String? = null,
    val customCoverUri: String? = null,
    val isPinned: Boolean = false,
    /** Non-null only for a connected-account playlist that has not been made local. */
    val remotePlaylistId: String? = null,
    val remoteArtworkUrl: String? = null,
    val remoteTrackCount: Int? = null,
)

val SavedPlaylist.isYouTubeOnly: Boolean
    get() = remotePlaylistId != null

private const val MAX_SAVED_PLAYLISTS = 20
private const val STARTUP_SYNC_WAIT_MS = 2_000L
private const val TAG = "PlaylistRepository"

const val LIKED_SONGS_MODE = "liked"

/**
 * This app's own liked list.
 *
 * Named apart from YouTube Music's "Liked Music" so the two are never confused: they
 * hold the same songs, and each of them can be switched off on its own.
 */
const val LIKED_SONGS_TITLE = "Liked Songs"

/** YouTube Music's own liked list. */
const val LIKED_YT_SONGS_TITLE = "Liked Yt Song"

/** What this app's liked list was called before it was renamed. */
const val LEGACY_LIKED_SONGS_TITLE = "Liked Local Song"

/** Built-in playlist holding audio files imported from the device. */
const val LOCAL_SONGS_MODE = "local"
const val LOCAL_SONGS_TITLE = "Local songs"

/** Dedicated playlist for songs identified via Song Detection (Mic / Screen / Lyrics) that the user confirmed or liked. */
const val DETECTED_SONGS_MODE = "detected"
const val DETECTED_SONGS_TITLE = "Detected Songs"

@Singleton
class PlaylistRepository @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val dao: SavedPlaylistDao,
    private val fileExportHelper: FileExportHelper,
    private val exportEvents: PlaylistExportEvents,
    private val publicMirror: PlaylistPublicMirror,
    private val innerTube: InnerTubeMusicApi,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val changes = _changes.asSharedFlow()
    private val likedSongsMutex = Mutex()
    private val saveMutex = Mutex()
    private val decodedTracksCacheLock = Any()
    private val decodedTracksCache = object : LinkedHashMap<Long, Triple<Int, Int, List<GeneratedTrack>>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Triple<Int, Int, List<GeneratedTrack>>>?): Boolean =
            size > 32
    }

    // Short-lived domain cache for the canonical liked/local/detected rows so
    // hot callers (search personalisation, heart refresh, like-sync capture)
    // don't copy and decode the ~1 MB Liked Songs JSON from SQLite each time.
    private val newestModeCacheLock = Any()
    private val newestModeCache = HashMap<String, SavedPlaylist>()

    /** Drops cached decoded playlist track lists under Android low-memory pressure. */
    fun trimMemoryCache() {
        synchronized(decodedTracksCacheLock) {
            decodedTracksCache.clear()
        }
        invalidatePlaylistCaches()
    }

    /** Must be called after any write that bypasses this repository (e.g. Hub sync). */
    fun invalidatePlaylistCaches() {
        synchronized(newestModeCacheLock) {
            newestModeCache.clear()
        }
    }

    /** Hub sync writes rows directly through the DAO; publish the change after. */
    fun notifyExternalPlaylistChange() {
        notifyChanged()
    }

    val playlists: Flow<List<SavedPlaylist>> = flow {
        try {
            emit(getAll())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Initial playlist read failed", error)
            emit(emptyList())
        }
        changes.collect {
            // A failed re-read must not tear down every collector (the UI plus
            // the YT library projection collect this flow): keep serving the
            // last good list until the next change event.
            val updated = try {
                getAll()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Playlist re-read failed", error)
                null
            }
            if (updated != null) emit(updated)
        }
    }

    // Fire-and-forget scope for the public Downloads export copy — outlives
    // any single screen's viewModelScope (it's a Singleton), and its own
    // failure must never fail or delay save() itself.
    private val exportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startupSync = exportScope.async {
        runCatching { publicMirror.restoreIfDatabaseEmpty() }
            .onSuccess { restored ->
                if (restored > 0) _changes.tryEmit(Unit)
            }
            .onFailure { error ->
                Log.e(TAG, "Playlist JSON startup sync failed; continuing with Room", error)
            }
    }
    @Volatile private var startupSyncTimedOut = false

    private suspend fun awaitStartupSync() {
        if (startupSyncTimedOut) return
        if (withTimeoutOrNull(STARTUP_SYNC_WAIT_MS) { startupSync.await() } == null) {
            startupSyncTimedOut = true
        }
    }

    private suspend fun filterPlayable(tracks: List<GeneratedTrack>): List<GeneratedTrack> =
        tracks.pinnedWithVideoIdsPreserving(innerTube)

    private val videoIdBackfillOnce = AtomicBoolean(false)

    private fun GeneratedTrack.needsVideoIdBackfill(): Boolean =
        !isLocalFile() && youtubeVideoIdOrNull() == null && name.isNotBlank()

    /** One-shot per process: pins ids for rows saved before list-time pinning
     *  existed, then persists them so the work never repeats. Fire-and-forget
     *  on [exportScope]; playback never waits on it. Strictly preserves all tracks. */
    private fun backfillMissingVideoIdsOnce(loaded: List<SavedPlaylist>) {
        if (loaded.none { playlist ->
            playlist.tracks.any { it.needsVideoIdBackfill() }
        }) return
        if (!videoIdBackfillOnce.compareAndSet(false, true)) return
        exportScope.launch {
            @Suppress("UNUSED_VARIABLE") var changed = false
            try {
                // Defer background videoId backfill past startup & first-screen navigation so it
                // never competes with initial Feed/Library/playback loading or spikes heap early.
                kotlinx.coroutines.delay(20_000L)
                // Never sweep the network in the background: the user just locked the
                // phone or switched apps. Try again on the next foreground launch.
                if (!com.lastwave.app.util.AppVisibility.isVisible) {
                    videoIdBackfillOnce.set(false)
                    return@launch
                }
                val rt = Runtime.getRuntime()
                if (((rt.totalMemory() - rt.freeMemory()) * 100L / rt.maxMemory().coerceAtLeast(1L)) >= 75L) {
                    videoIdBackfillOnce.set(false)
                    return@launch
                }
                // Bounded + paced. Previously every launch searched YouTube for every
                // unpinned track (507 searches in 70s on a single measured launch),
                // pinning none of the genuinely unmatchable ones and repeating forever.
                var pinnedCount = 0
                var attemptedPlaylists = 0
                val startedAt = android.os.SystemClock.elapsedRealtime()
                for (entity in dao.getAll()) {
                    val domain = runCatching { entity.toDomain() }.getOrNull() ?: continue
                    if (domain.tracks.none { it.needsVideoIdBackfill() }) continue
                    if (attemptedPlaylists >= MAX_BACKFILL_PLAYLISTS_PER_LAUNCH) break
                    attemptedPlaylists++
                    val pinned = domain.tracks.pinnedWithVideoIdsPreserving(
                        innerTube = innerTube,
                        concurrency = 2,
                        maxLookups = MAX_BACKFILL_LOOKUPS_PER_LAUNCH - pinnedCount,
                        betweenLookupsMs = 150L,
                    )
                    val newPins = pinned.zip(domain.tracks).count { (newTrack, oldTrack) -> newTrack.url != oldTrack.url }
                    if (newPins <= 0) continue
                    pinnedCount += newPins
                    // Compare-and-swap: resolving ids takes seconds to minutes, and a
                    // blind upsert of this old snapshot wiped likes and adds made
                    // meanwhile. A row that changed is skipped (retried next launch).
                    if (dao.updateTracksIfUnchanged(entity.id, entity.tracksJson, entity.withTracks(pinned).tracksJson) > 0) {
                        changed = true
                        invalidatePlaylistCaches()
                    }
                    if (pinnedCount >= MAX_BACKFILL_LOOKUPS_PER_LAUNCH) break
                }
                com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                    category = com.lastwave.app.diagnostics.FlightRecorder.CAT_BACKGROUND,
                    action = "playlist.videoIdBackfill",
                    expected = "pin at most $MAX_BACKFILL_LOOKUPS_PER_LAUNCH missing videoIds (paced)",
                    actual = "pinned=$pinnedCount playlists=$attemptedPlaylists in ${android.os.SystemClock.elapsedRealtime() - startedAt}ms",
                    result = if (pinnedCount > 0) "ok:$pinnedCount" else "none",
                )
                if (changed) _changes.tryEmit(Unit)
            } catch (error: CancellationException) {
                throw error
            } catch (e: Exception) {
                Log.e(TAG, "VideoId backfill failed; will retry next launch", e)
                videoIdBackfillOnce.set(false)
            }
        }
    }

    private companion object {
        const val MAX_BACKFILL_LOOKUPS_PER_LAUNCH = 12
        const val MAX_BACKFILL_PLAYLISTS_PER_LAUNCH = 6
        // Covers the two newest 20-track playlists in one foreground session so
        // freshly poisoned songs heal on the first launch after updating.
        const val MAX_REPAIR_CHECKS_PER_LAUNCH = 40
        const val REPAIR_PREFS_NAME = "playlist_video_repair"
        const val REPAIR_PREFS_KEY = "verified_pinned_v3"
    }

    private val videoIdRepairOnce = AtomicBoolean(false)
    private val verifiedPinnedLock = Any()
    private var verifiedPinnedLoaded = false
    private var verifiedPinnedDirty = false
    private val verifiedPinnedKeys = HashSet<String>()
    private val repairPrefs by lazy(LazyThreadSafetyMode.PUBLICATION) {
        runCatching { appContext.getSharedPreferences(REPAIR_PREFS_NAME, Context.MODE_PRIVATE) }.getOrNull()
    }

    private fun GeneratedTrack.mayNeedPinnedVideoRepair(): Boolean =
        !isLocalFile() && name.isNotBlank() && youtubeVideoIdOrNull() != null

    private fun pinnedVerifyKey(videoId: String, track: GeneratedTrack): String {
        val titleArtist = "${track.name.trim().lowercase()}|${track.artist.trim().lowercase()}"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(titleArtist.toByteArray(Charsets.UTF_8))
        return videoId + ":" + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun isPinnedVerified(key: String): Boolean = synchronized(verifiedPinnedLock) {
        if (!verifiedPinnedLoaded) {
            verifiedPinnedLoaded = true
            val stored = runCatching { repairPrefs?.getStringSet(REPAIR_PREFS_KEY, emptySet()) }
                .getOrNull()
                .orEmpty()
            verifiedPinnedKeys.clear()
            verifiedPinnedKeys.addAll(stored)
        }
        key in verifiedPinnedKeys
    }

    private fun markPinnedVerified(key: String) = synchronized(verifiedPinnedLock) {
        if (verifiedPinnedKeys.add(key)) verifiedPinnedDirty = true
    }

    private fun flushVerifiedPinned() = synchronized(verifiedPinnedLock) {
        if (!verifiedPinnedDirty) return@synchronized
        val copy = HashSet(verifiedPinnedKeys)
        runCatching {
            repairPrefs?.edit()?.putStringSet(REPAIR_PREFS_KEY, copy)?.apply()
        }
        verifiedPinnedDirty = false
    }

    /**
     * Self-heals pinned videoIds that were learned/imported by older matching
     * gates (e.g. "MONTAGEM SANTA FÈ" pinned for "MONTAGEM SANTA FE 2").
     * Runs after startup on the newest playlists first, strictly bounded,
     * verifies stored metadata against the current strict catalog gate, and
     * replaces proven mismatches across every playlist holding the song.
     * Playback also validates stored ids on demand, so older rows heal even
     * before this rolling background pass reaches them.
     */
    private fun repairMismatchedVideoIdsOnce(loaded: List<SavedPlaylist>) {
        if (loaded.none { playlist -> playlist.tracks.any { it.mayNeedPinnedVideoRepair() } }) return
        if (!videoIdRepairOnce.compareAndSet(false, true)) return
        exportScope.launch {
            try {
                kotlinx.coroutines.delay(22_000L)
                if (!com.lastwave.app.util.AppVisibility.isVisible) {
                    videoIdRepairOnce.set(false)
                    return@launch
                }
                val rt = Runtime.getRuntime()
                if (((rt.totalMemory() - rt.freeMemory()) * 100L / rt.maxMemory().coerceAtLeast(1L)) >= 75L) {
                    videoIdRepairOnce.set(false)
                    return@launch
                }
                var checked = 0
                var fixed = 0
                var unresolved = 0
                var consecutiveUnavailable = 0
                val budget = MAX_REPAIR_CHECKS_PER_LAUNCH
                outer@ for (playlist in loaded.sortedByDescending { it.createdAtMillis }) {
                    for (track in playlist.tracks) {
                        if (checked >= budget) break@outer
                        if (!track.mayNeedPinnedVideoRepair()) continue
                        if (!com.lastwave.app.util.AppVisibility.isVisible) break@outer
                        val pinnedId = track.youtubeVideoIdOrNull() ?: continue
                        val verifyKey = pinnedVerifyKey(pinnedId, track)
                        if (isPinnedVerified(verifyKey)) continue
                        checked++
                        val expectedMs = track.durationMs?.takeIf { it > 0L }
                        val candidate = runCatching {
                            kotlinx.coroutines.withTimeoutOrNull(5_500L) { innerTube.fetchSongDetails(pinnedId) }
                        }.getOrNull()
                        if (candidate == null) {
                            // Metadata unavailable (offline/timeout/blocked player client):
                            // retry on a later launch. Three misses in a row means the
                            // player isn't answering at all right now — stop instead of
                            // grinding through the rest of the budget.
                            unresolved++
                            consecutiveUnavailable++
                            if (consecutiveUnavailable >= 3) break@outer
                            kotlinx.coroutines.delay(120L)
                            continue
                        }
                        consecutiveUnavailable = 0
                        val matches = TextMatch.isCatalogCandidate(
                            candidate = candidate,
                            title = track.name,
                            artist = track.artist,
                            expectedDurationMs = expectedMs,
                            allowLabelRuntimeOverride = true,
                        )
                        if (matches) {
                            markPinnedVerified(verifyKey)
                            kotlinx.coroutines.delay(120L)
                            continue
                        }
                        val replacement = runCatching {
                            kotlinx.coroutines.withTimeoutOrNull(6_000L) {
                                innerTube.findBestMatchOrNull(
                                    title = track.name,
                                    artist = track.artist,
                                    prefetchStreams = false,
                                    expectedDurationMs = expectedMs,
                                )
                            }
                        }.getOrNull()
                        val replacementValid = replacement != null &&
                            replacement.videoId.isNotBlank() &&
                            replacement.videoId != pinnedId &&
                            TextMatch.isCatalogCandidate(
                                candidate = replacement,
                                title = track.name,
                                artist = track.artist,
                                expectedDurationMs = expectedMs,
                                allowLabelRuntimeOverride = true,
                            )
                        if (replacementValid && replacement != null) {
                            val changed = pinVideoIdForSong(track, replacement.videoId, replaceVideoId = pinnedId)
                            if (changed > 0) {
                                fixed++
                                markPinnedVerified(pinnedVerifyKey(replacement.videoId, track))
                                _changes.tryEmit(Unit)
                                com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                                    category = com.lastwave.app.diagnostics.FlightRecorder.CAT_BACKGROUND,
                                    action = "playlist.videoIdRepair",
                                    expected = "pinned id for '${track.name}' matches its metadata",
                                    actual = "replaced $pinnedId ('${candidate.title}', ${candidate.durationSeconds}s) " +
                                        "with ${replacement.videoId}",
                                    target = playlist.title,
                                    result = "fixed",
                                )
                            } else {
                                unresolved++
                            }
                        } else {
                            unresolved++
                            com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                                category = com.lastwave.app.diagnostics.FlightRecorder.CAT_BACKGROUND,
                                action = "playlist.videoIdRepair",
                                expected = "pinned id for '${track.name}' matches its metadata",
                                actual = "mismatch $pinnedId ('${candidate.title}', ${candidate.durationSeconds}s); " +
                                    "no strict replacement found",
                                target = playlist.title,
                                result = "unresolved",
                            )
                        }
                        flushVerifiedPinned()
                        kotlinx.coroutines.delay(150L)
                    }
                }
                flushVerifiedPinned()
                com.lastwave.app.diagnostics.FlightRecorder.recordOutcome(
                    category = com.lastwave.app.diagnostics.FlightRecorder.CAT_BACKGROUND,
                    action = "playlist.videoIdRepair",
                    expected = "verify up to $budget pinned ids",
                    actual = "checked=$checked fixed=$fixed unresolved=$unresolved",
                    result = if (fixed > 0) "ok:$fixed" else "checked:$checked",
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Log.e(TAG, "Pinned videoId repair failed; will retry next launch", e)
                videoIdRepairOnce.set(false)
            }
        }
    }


    /** Newest first — matches _plRenderSaved()'s display order (the
     *  original reverses its append-ordered array before rendering). */
    suspend fun getAll(): List<SavedPlaylist> {
        return try {
            dao.getAll().toDomainSorted()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Failed to read playlists from Room DAO", error)
            // Transient failure (e.g. a sync write holding the database lock,
            // a settling migration): retry the live read once before giving
            // up on it.
            readAllOrNull("Playlist read retry failed")?.let { return it.toDomainSorted() }
            // Only a genuinely empty database may be repopulated from the
            // public mirror — that is exactly what restoreIfDatabaseEmpty()
            // checks. A non-empty database means the read itself failed.
            val restored = orNull("Public mirror restore check failed") { publicMirror.restoreIfDatabaseEmpty() } ?: 0
            if (restored > 0) {
                readAllOrNull("Playlist read after mirror restore failed")?.let { return it.toDomainSorted() }
            }
            // Never substitute the public mirror snapshot for a failed read.
            // That file lags behind Room, and callers treat this list as
            // authoritative: the YouTube sync's orphan sweep deletes the
            // user's remote mirrors for every playlist merely missing from a
            // stale snapshot, the Liked Songs bootstrap stacks a duplicate
            // row, and save()'s dedupe stacks same-title siblings. Surface
            // the failure instead so each caller skips the operation —
            // display callers already catch a throwing read.
            throw error
        }
    }

    /** Runs [block]; a failure (never a cancellation) is logged as [failureLog] and becomes null. */
    private inline fun <T> orNull(failureLog: String, block: () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w(TAG, failureLog, error)
        null
    }

    private suspend fun readAllOrNull(failureLog: String): List<SavedPlaylistEntity>? =
        orNull(failureLog) { dao.getAll() }

    private val localUrlRepairDone = AtomicBoolean(false)

    /**
     * One-time self-heal for playlist rows whose track URLs were saved as percent-encoded
     * local paths by older builds (`Uri.fromFile().path` -> `/Music/Onyx%20Music/...`).
     * Decoding them lets the downloaded file be found on disk again; without it every
     * such track failed with ERROR_CODE_IO_FILE_NOT_FOUND and was skipped during playback.
     */
    private suspend fun repairEncodedLocalTrackUrlsOnce(entities: List<SavedPlaylistEntity>): List<SavedPlaylistEntity> {
        if (!localUrlRepairDone.compareAndSet(false, true)) return entities
        var changedAny = false
        var updated: MutableList<SavedPlaylistEntity>? = null
        for ((index, entity) in entities.withIndex()) {
            if (!entity.tracksJson.contains("\"/") || !entity.tracksJson.contains("%")) continue
            val stored = runCatching { json.decodeFromString<List<StoredTrack>>(entity.tracksJson) }.getOrNull() ?: continue
            var changed = false
            val repaired = stored.map { track ->
                val rawUrl = track.url.orEmpty()
                if (rawUrl.startsWith("/") && '%' in rawUrl) {
                    val fixedUrl = com.lastwave.app.data.generate.LocalAudioFormats.repairStoredLocalUrl(rawUrl)
                    if (fixedUrl != rawUrl) {
                        changed = true
                        return@map track.copy(url = fixedUrl)
                    }
                }
                track
            }
            if (!changed) continue
            val fixedEntity = entity.copy(tracksJson = json.encodeToString(repaired))
            val ok = runCatching { dao.upsert(fixedEntity) }.isSuccess
            if (ok) {
                synchronized(decodedTracksCacheLock) { decodedTracksCache.remove(entity.id) }
                if (updated == null) updated = entities.toMutableList()
                updated!![index] = fixedEntity
                changedAny = true
                Log.i(TAG, "Repaired percent-encoded local track paths in playlist ${entity.id}")
            }
        }
        if (changedAny) _changes.tryEmit(Unit)
        return updated ?: entities
    }

    // Room resumes on the caller's dispatcher, which for screens is Main: decoding
    // every playlist's track JSON there dropped frames on large libraries.
    private suspend fun List<SavedPlaylistEntity>.toDomainSorted(): List<SavedPlaylist> =
        withContext(Dispatchers.Default) {
            val repairedEntities = repairEncodedLocalTrackUrlsOnce(this@toDomainSorted)
            repairedEntities.mapNotNull { entity ->
                runCatching { entity.toDomain() }.getOrNull()
            }
                .sortedByDescending { it.createdAtMillis }
                .also {
                    backfillMissingVideoIdsOnce(it)
                    repairMismatchedVideoIdsOnce(it)
                }
        }

    suspend fun getById(id: Long): SavedPlaylist? {
        return try {
            val entity = dao.getById(id)
            if (entity != null) {
                withContext(Dispatchers.Default) { entity.toDomain() }
            } else {
                getAll().firstOrNull { it.id == id }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get playlist $id from Room DAO", e)
            try {
                getAll().firstOrNull { it.id == id }
            } catch (fallbackError: CancellationException) {
                throw fallbackError
            } catch (fallbackError: Exception) {
                Log.e(TAG, "Fallback playlist lookup failed for $id", fallbackError)
                null
            }
        }
    }

    /**
     * Saves a new playlist. Guards against accidental double-saves the same
     * way the original's savePlaylist() does: skips saving only when an existing
     * playlist has the same title and complete ordered track identity.
     * Returns the saved playlist, or the pre-existing duplicate if skipped.
     */
    suspend fun save(title: String, subtitle: String, mode: String, tracks: List<GeneratedTrack>, discoverSignature: String? = null): SavedPlaylist = saveMutex.withLock {
        val existing = getAll()
        val rawTracks = if (mode == LIKED_SONGS_MODE) {
            val seen = mutableListOf<GeneratedTrack>()
            tracks.forEach { t -> if (seen.none { it.sameSongAs(t) }) seen.add(t) }
            seen
        } else tracks
        val playableTracks = if (mode == "custom" && tracks.isEmpty()) emptyList() else filterPlayable(rawTracks)
        existing.firstOrNull {
            it.mode == mode &&
                it.title.equals(title, ignoreCase = true) &&
                (sameOrderedTrackIdentity(it.tracks, playableTracks) || playableTracks.isEmpty())
        }
            ?.let { return@withLock it }

        // Same title+mode but different content (double-tap generate race,
        // re-import, progressive album save): suffix instead of stacking an
        // identical-titled sibling that reads as a duplication bug.
        var finalTitle = title
        var counter = 2
        while (existing.any { it.mode == mode && it.title.equals(finalTitle, ignoreCase = true) }) {
            finalTitle = "$title ${counter++}"
        }

        val entity = SavedPlaylistEntity(
            id = maxOf(System.currentTimeMillis(), (existing.maxOfOrNull { it.id } ?: 0L) + 1L),
            title = finalTitle,
            subtitle = subtitle,
            mode = mode,
            tracksJson = json.encodeToString(playableTracks.map { it.toStored() }),
            createdAtMillis = System.currentTimeMillis(),
            discoverSignature = discoverSignature,
        )
        try {
            dao.upsert(entity)
            dao.trimGeneratedToNewest(MAX_SAVED_PLAYLISTS)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to upsert playlist entity in Room", e)
        }
        invalidatePlaylistCaches()
        val saved = entity.toDomain()
        syncPublicMirrorInBackground()
        _changes.tryEmit(Unit)

        // No automatic copy to public Downloads: files there are only
        // created by an explicit export (see exportPublicMirror).
        saved
    }

    private fun sameOrderedTrackIdentity(
        existing: List<GeneratedTrack>,
        incoming: List<GeneratedTrack>,
    ): Boolean = existing.size == incoming.size && existing.zip(incoming).all { (left, right) ->
        left.sameSongAs(right)
    }

    /**
     * Newest playlist with this title in the given mode (custom album saves
     * included), or null. Lets callers detect an already-saved album without
     * creating a same-title duplicate.
     */
    suspend fun findByTitle(title: String, mode: String = "custom"): SavedPlaylist? {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank() || cleanTitle.equals(LIKED_SONGS_TITLE, ignoreCase = true)) return null
        return runCatching { getAll() }.getOrDefault(emptyList())
            .firstOrNull { it.mode == mode && it.title.equals(cleanTitle, ignoreCase = true) }
    }

    suspend fun createCustom(title: String): SavedPlaylist {
        val cleanTitle = title.trim()
        if (cleanTitle.equals(LIKED_SONGS_TITLE, ignoreCase = true)) return ensureLikedSongs()
        runCatching { getAll() }.getOrDefault(emptyList()).firstOrNull {
            it.mode == "custom" && it.title.equals(cleanTitle, ignoreCase = true)
        }
            ?.let { return it }
        return save(
            title = cleanTitle,
            subtitle = "Custom playlist",
            mode = "custom",
            tracks = emptyList(),
        )
    }

    suspend fun rename(id: Long, title: String): SavedPlaylist? {
        awaitStartupSync()
        val entity = dao.getById(id) ?: return null
        val cleanTitle = title.trim()
        if (entity.mode == LIKED_SONGS_MODE || cleanTitle.equals(LIKED_SONGS_TITLE, ignoreCase = true)) {
            return entity.toDomain()
        }
        if (cleanTitle.isBlank()) return entity.toDomain()
        return persist(entity.copy(title = cleanTitle))
    }

    suspend fun setCustomCover(id: Long, uri: String?): SavedPlaylist? {
        awaitStartupSync()
        val entity = dao.getById(id) ?: return null
        val cleanUri = uri?.trim()?.takeIf { it.isNotBlank() }
        return persist(entity.copy(customCoverUri = cleanUri))
    }

    suspend fun setPinned(id: Long, pinned: Boolean): SavedPlaylist? {
        awaitStartupSync()
        val entity = dao.getById(id) ?: return null
        if (entity.isPinned == pinned) return entity.toDomain()
        return persist(entity.copy(isPinned = pinned))
    }

    /**
     * Appends a track, serialized through [saveMutex] like [moveTrack]: the
     * duplicate check reads the just-written row, so a double-tap (or a
     * confirm dialog tapped twice) can never stack the same track twice.
     */
    suspend fun addTrack(
        id: Long,
        track: GeneratedTrack,
        allowDuplicate: Boolean = false,
    ): SavedPlaylist? {
        awaitStartupSync()
        return saveMutex.withLock {
            val entity = dao.getById(id) ?: return@withLock null
            val playlist = entity.toDomain()
            if (playlist.mode != "custom" && playlist.mode != LIKED_SONGS_MODE && playlist.mode != DETECTED_SONGS_MODE) {
                return@withLock playlist
            }
            if ((playlist.mode == LIKED_SONGS_MODE || playlist.mode == DETECTED_SONGS_MODE || !allowDuplicate) &&
                playlist.tracks.any { it.sameSongAs(track) }
            ) return@withLock playlist
            // An imported file is playable by definition (it is on disk). If unpinned, try to resolve YouTube ID, but always keep the track.
            val trackToAdd = if (!track.isLocalFile() && track.youtubeVideoIdOrNull() == null) {
                runCatching {
                    innerTube.findBestMatchOrNull(track.name, track.artist, prefetchStreams = false)?.let { match ->
                        track.copy(
                            name = track.name.ifBlank { match.title },
                            artist = track.artist.ifBlank { match.artist },
                            album = track.album ?: match.album,
                            artworkUrl = track.artworkUrl ?: match.artworkUrl,
                            url = "https://music.youtube.com/watch?v=${match.videoId}",
                        )
                    }
                }.getOrNull() ?: track
            } else {
                track
            }
            persist(entity.withTracks(playlist.tracks + trackToAdd))
        }
    }

    suspend fun removeTrack(id: Long, index: Int): SavedPlaylist? {
        awaitStartupSync()
        return saveMutex.withLock {
            val entity = dao.getById(id) ?: return@withLock null
            val playlist = entity.toDomain()
            if (index !in playlist.tracks.indices) return@withLock playlist
            persist(entity.withTracks(playlist.tracks.toMutableList().apply { removeAt(index) }))
        }
    }

    /**
     * Permanently moves a track within a local playlist and persists the new
     * order to Room (source of truth). No-op for out-of-range indices.
     * Serialized through [saveMutex]: a drag fires one persist per crossed
     * row, and concurrent read-modify-writes would otherwise lose moves so
     * the order snaps back instead of sticking.
     */
    suspend fun moveTrack(id: Long, fromIndex: Int, toIndex: Int): SavedPlaylist? {
        if (fromIndex == toIndex) return getById(id)
        awaitStartupSync()
        return saveMutex.withLock {
            val entity = dao.getById(id) ?: return@withLock null
            val playlist = entity.toDomain()
            if (fromIndex !in playlist.tracks.indices || toIndex !in playlist.tracks.indices) return@withLock playlist
            persist(entity.withTracks(playlist.tracks.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }))
        }
    }

    suspend fun getLocalSongs(): SavedPlaylist? = newestOfMode(LOCAL_SONGS_MODE)

    /** Creates the built-in "Local songs" playlist (pinned) when absent. */
    suspend fun ensureLocalSongs(): SavedPlaylist = likedSongsMutex.withLock {
        getLocalSongs()?.let { return@withLock it }
        val created = save(
            title = LOCAL_SONGS_TITLE,
            subtitle = "Audio files imported from this device",
            mode = LOCAL_SONGS_MODE,
            tracks = emptyList(),
        )
        setPinned(created.id, true) ?: created.copy(isPinned = true)
    }

    /**
     * Merges an import pass into "Local songs" under [saveMutex], so a
     * removal made in the UI while a scan runs is never overwritten. Rows
     * whose file path is in [updates] get the fresh metadata; [additions]
     * not already present (by path) are appended in order.
     * Automatically deduplicates rows so songs are never present twice.
     */
    suspend fun mergeLocalSongs(
        updates: Map<String, GeneratedTrack>,
        additions: List<GeneratedTrack>,
        removals: Set<String> = emptySet(),
    ): SavedPlaylist? {
        val target = ensureLocalSongs()
        return saveMutex.withLock {
            val entity = dao.getById(target.id) ?: return@withLock null
            val current = entity.toDomain().tracks
            val keptExisting = if (removals.isEmpty()) current else current.filterNot { it.url in removals }
            val rawMerged = keptExisting.map { updates[it.url] ?: it } + additions

            val seenUrls = mutableSetOf<String>()
            val seenKeys = mutableSetOf<String>()
            val merged = mutableListOf<GeneratedTrack>()
            for (track in rawMerged) {
                val url = track.url.trim()
                val key = "${track.name.trim().lowercase()}|${track.artist.trim().lowercase()}"
                val isNewByUrl = url.isNotBlank() && seenUrls.add(url)
                val isNewByKey = (url.isBlank() || isNewByUrl) && seenKeys.add(key)
                if (isNewByUrl || (url.isBlank() && isNewByKey)) {
                    merged.add(track)
                }
            }

            if (merged == current) return@withLock entity.toDomain()
            persist(entity.withTracks(merged))
        }
    }

    suspend fun getLikedSongs(): SavedPlaylist? = newestOfMode(LIKED_SONGS_MODE)

    /** Every like and local import looks this up: read the one row instead of
     *  decoding the whole library. A failed read takes the full path, which retries. */
    private suspend fun newestOfMode(mode: String): SavedPlaylist? = try {
        synchronized(newestModeCacheLock) { newestModeCache[mode] }?.let { return it }
        val entity = dao.getNewestByMode(mode)
        val domain = if (entity != null) withContext(Dispatchers.Default) { entity.toDomain() } else null
        if (domain != null) {
            synchronized(newestModeCacheLock) { newestModeCache[mode] = domain }
        }
        domain
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w(TAG, "Direct $mode playlist read failed", error)
        getAll().firstOrNull { it.mode == mode }
    }

    /** Creates the built-in local playlist only when it is genuinely absent. */
    suspend fun ensureLikedSongs(): SavedPlaylist = likedSongsMutex.withLock {
        getLikedSongs()?.let { existing ->
            // The list was renamed so it cannot be mistaken for YouTube Music's. An older
            // build called it "Liked Songs": rename that one in place rather than
            // leaving a second list behind.
            if (existing.title.equals(LIKED_SONGS_TITLE, ignoreCase = true)) return@withLock existing
            val entity = dao.getById(existing.id)
            if (entity != null) return@withLock persist(entity.copy(title = LIKED_SONGS_TITLE))
            return@withLock existing
        }
        getAll().firstOrNull { it.title.equals(LEGACY_LIKED_SONGS_TITLE, ignoreCase = true) }?.let { legacy ->
            val entity = dao.getById(legacy.id)
            if (entity != null) {
                return@withLock persist(
                    entity.copy(
                        title = LIKED_SONGS_TITLE,
                        subtitle = "Songs you like in Onyx Music",
                        mode = LIKED_SONGS_MODE,
                        isPinned = true,
                    ),
                )
            }
        }
        val created = save(
            title = LIKED_SONGS_TITLE,
            subtitle = "Songs you like in Onyx Music",
            mode = LIKED_SONGS_MODE,
            tracks = emptyList(),
        )
        setPinned(created.id, true) ?: created.copy(isPinned = true)
    }

    /** Internal sync write: unlike normal editing, this also updates generated/imported playlists. */
    suspend fun replaceTracksForSync(
        id: Long,
        tracks: List<GeneratedTrack>,
        expectedTracks: List<GeneratedTrack>? = null,
    ): SavedPlaylist? {
        awaitStartupSync()
        val entity = dao.getById(id) ?: return null
        if (expectedTracks != null && entity.toDomain().tracks != expectedTracks) return null
        val updated = entity.withTracks(tracks)
        if (dao.updateTracksIfUnchanged(id, entity.tracksJson, updated.tracksJson) == 0) return null
        notifyChanged()
        return updated.toDomain()
    }

    /**
     * Persists a YouTube videoId learned at playback time onto stored rows
     * holding the same song (Liked Songs, saved playlists). Blank-id rows
     * always take the id; rows pinned to [replaceVideoId] take it only when
     * that is exactly the dead id being replaced. Other existing ids are
     * never overwritten, and the queue is never reordered or dropped.
     * Serialized through [saveMutex]; best-effort — returns rows updated.
     */
    suspend fun pinVideoIdForSong(
        song: GeneratedTrack,
        videoId: String,
        replaceVideoId: String? = null,
    ): Int {
        if (videoId.isBlank() || song.name.isBlank()) return 0
        awaitStartupSync()
        return saveMutex.withLock {
            var changed = 0
            for (entity in dao.getAll()) {
                val domain = runCatching { entity.toDomain() }.getOrNull() ?: continue
                val pinned = domain.tracks.map { track ->
                    val existingId = track.youtubeVideoIdOrNull()
                    val eligible = !track.isLocalFile() && track.sameSongAs(song) &&
                        (existingId == null || (replaceVideoId != null && existingId == replaceVideoId))
                    if (eligible) {
                        track.copy(url = "https://music.youtube.com/watch?v=$videoId")
                    } else {
                        track
                    }
                }
                if (pinned == domain.tracks) continue
                if (replaceTracksForSync(entity.id, pinned, domain.tracks) != null) changed++
            }
            changed
        }
    }

    suspend fun delete(id: Long) {
        awaitStartupSync()
        dao.deleteById(id)
        notifyChanged()
    }

    suspend fun clearAll() {
        awaitStartupSync()
        dao.clear()
        notifyChanged()
    }

    /**
     * Atomically replaces all Room playlists with an exact snapshot (preserving exact IDs,
     * titles, modes, covers, timestamps, pinned flags, and ordered tracks). Used by
     * Full Backup Restore and Quick Fix Undo.
     */
    suspend fun restoreExactSnapshot(playlists: List<SavedPlaylist>) {
        awaitStartupSync()
        saveMutex.withLock {
            val entities = playlists.map { pl ->
                SavedPlaylistEntity(
                    id = pl.id,
                    title = pl.title,
                    subtitle = pl.subtitle,
                    mode = pl.mode,
                    tracksJson = json.encodeToString(pl.tracks.map { it.toStored() }),
                    createdAtMillis = pl.createdAtMillis,
                    discoverSignature = pl.discoverSignature,
                    customCoverUri = pl.customCoverUri,
                    isPinned = pl.isPinned,
                )
            }
            dao.replaceAll(entities)
            notifyChanged()
        }
    }

    /**
     * Ensures the dedicated "Detected Songs" playlist exists and prepends [track] (deduped via
     * [sameSongAs], newest first) ONLY when the user confirms or likes a detected song.
     */
    suspend fun addDetectedSong(track: GeneratedTrack): SavedPlaylist {
        awaitStartupSync()
        val ensured = likedSongsMutex.withLock {
            dao.getNewestByMode(DETECTED_SONGS_MODE)?.toDomain() ?: save(
                title = DETECTED_SONGS_TITLE,
                subtitle = "Confirmed & liked song detections",
                mode = DETECTED_SONGS_MODE,
                tracks = emptyList(),
            )
        }
        return saveMutex.withLock {
            val entity = dao.getById(ensured.id) ?: return@withLock ensured
            val current = entity.toDomain()
            val resolvedTrack = if (!track.isLocalFile() && track.youtubeVideoIdOrNull() == null) {
                runCatching {
                    innerTube.findBestMatchOrNull(track.name, track.artist, prefetchStreams = false)?.let { match ->
                        track.copy(
                            name = track.name.ifBlank { match.title },
                            artist = track.artist.ifBlank { match.artist },
                            album = track.album ?: match.album,
                            artworkUrl = track.artworkUrl ?: match.artworkUrl,
                            url = "https://music.youtube.com/watch?v=${match.videoId}",
                        )
                    }
                }.getOrNull() ?: track
            } else {
                track
            }
            val deduped = listOf(resolvedTrack) + current.tracks.filterNot { it.sameSongAs(resolvedTrack) }
            persist(entity.withTracks(deduped))
        }
    }

    fun publicMirrorPlaylistCount(content: String): Int? = publicMirror.playlistCount(content)

    suspend fun importPublicMirror(content: String): Result<Int> {
        awaitStartupSync()
        return publicMirror.importAndMerge(content).onSuccess { _changes.tryEmit(Unit) }
    }

    suspend fun titles(): List<String> = getAll().map { it.title }

    /** Order-preserving signature of a Discover feed's visible tracks — port
     *  of _discTrackSignature(): used to detect "this exact feed is already
     *  saved" before creating a duplicate. */
    fun discoverSignature(tracks: List<GeneratedTrack>): String =
        tracks.joinToString("|") { it.key }

    suspend fun findByDiscoverSignature(signature: String): SavedPlaylist? =
        getAll().firstOrNull { it.discoverSignature == signature }

    /** Writes [updated] and publishes it (JSON mirror + change event). */
    private suspend fun persist(updated: SavedPlaylistEntity): SavedPlaylist {
        dao.upsert(updated)
        notifyChanged()
        return updated.toDomain()
    }

    private fun notifyChanged() {
        invalidatePlaylistCaches()
        // Emit first so the UI refreshes at once (remove/delete used to wait on
        // the mirror file write); the private mirror is refreshed in background.
        _changes.tryEmit(Unit)
        syncPublicMirrorInBackground()
    }

    /** Explicit export only: writes the playlist JSON to Download/LastWave. */
    suspend fun exportPublicMirror(): Result<Unit> = publicMirror.exportToDownloads()

    private fun SavedPlaylistEntity.withTracks(tracks: List<GeneratedTrack>): SavedPlaylistEntity =
        copy(tracksJson = json.encodeToString(tracks.map { it.toStored() }))

    private suspend fun syncPublicMirror() {
        publicMirror.writeFromDatabase().onFailure { e ->
            Log.e(TAG, "Public playlist JSON sync failed", e)
        }
    }

    // Conflated: a burst of edits (bulk likes, an import) queued one full-library
    // write each. Every write re-reads Room, so one pass after the current one
    // still lands the newest state.
    private val mirrorRequests = Channel<Unit>(Channel.CONFLATED).also { requests ->
        exportScope.launch {
            for (request in requests) {
                // A failed pass (Room read) must not end the writer for the session.
                try {
                    syncPublicMirror()
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    Log.e(TAG, "Public playlist JSON sync failed", error)
                }
            }
        }
    }

    private fun syncPublicMirrorInBackground() {
        mirrorRequests.trySend(Unit)
    }

    private fun SavedPlaylistEntity.toDomain(): SavedPlaylist {
        val jsonLen = tracksJson.length
        val jsonHash = tracksJson.hashCode()
        val cached = synchronized(decodedTracksCacheLock) {
            decodedTracksCache[id]?.takeIf { it.first == jsonLen && it.second == jsonHash }?.third
        }
        val tracks = cached ?: try {
            json.decodeFromString<List<StoredTrack>>(tracksJson).map { it.toGenerated() }
        } catch (e: Exception) {
            Log.w(TAG, "Standard decode failed for playlist $id tracks, trying resilient element decode", e)
            try {
                val element = json.parseToJsonElement(tracksJson)
                if (element is JsonArray) {
                    element.mapNotNull { trackElement ->
                        runCatching {
                            json.decodeFromJsonElement(StoredTrack.serializer(), trackElement).toGenerated()
                        }.getOrNull()
                    }
                } else {
                    emptyList()
                }
            } catch (fallbackError: Exception) {
                Log.e(TAG, "Resilient decode failed for playlist $id tracks", fallbackError)
                emptyList()
            }
        }.also { decoded ->
            synchronized(decodedTracksCacheLock) {
                decodedTracksCache[id] = Triple(jsonLen, jsonHash, decoded)
            }
        }
        return SavedPlaylist(
            id = id,
            title = title,
            subtitle = subtitle,
            mode = mode,
            tracks = tracks,
            createdAtMillis = createdAtMillis,
            discoverSignature = discoverSignature,
            customCoverUri = customCoverUri,
            isPinned = isPinned,
        )
    }
}
