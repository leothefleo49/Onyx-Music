package com.lastwave.app.data.ytmusic

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.StoredTrack
import com.lastwave.app.data.generate.distinctSongs
import com.lastwave.app.data.generate.isLocalFile
import com.lastwave.app.data.generate.sameSongAs
import com.lastwave.app.data.generate.toGenerated
import com.lastwave.app.data.generate.toStored
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import com.lastwave.app.data.local.readSafely
import com.lastwave.app.data.local.recoverPreferences
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.playlist.likedMarkers
import com.lastwave.app.data.playlist.isLikedIn
import com.lastwave.app.util.AppVisibility
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class PendingYouTubeLike(
    val track: StoredTrack,
    val liked: Boolean,
    val account: String,
    val revision: Long,
    val attempts: Int = 0,
    val lastAttemptAtMs: Long = 0L,
    val submittedCount: Int = 0,
)

@Serializable
internal data class LikeSyncJournal(
    val localTracks: List<StoredTrack>? = null,
    val pending: List<PendingYouTubeLike> = emptyList(),
    val revision: Long = 0,
) {
    fun withIntent(track: GeneratedTrack, liked: Boolean, account: String): LikeSyncJournal =
        withIntents(listOf(track to liked), account)

    private fun withIntents(intents: List<Pair<GeneratedTrack, Boolean>>, account: String): LikeSyncJournal {
        val existing = pending.filter { it.account == account }
            .flatMap { change -> change.track.toGenerated().likedMarkers().map { it to change } }.toMap()
        val changes = intents.filterNot { it.first.isLocalFile() }.mapIndexed { index, (track, liked) ->
            val previous = track.likedMarkers().firstNotNullOfOrNull(existing::get)?.track?.toGenerated()
            val resolved = if (track.youtubeVideoIdOrNull() == null && previous?.youtubeVideoIdOrNull() != null) {
                track.copy(url = previous.url)
            } else track
            PendingYouTubeLike(resolved.toStored(), liked, account, revision + index + 1)
        }
        val replaced = changes.flatMapTo(mutableSetOf()) { it.track.toGenerated().likedMarkers() }
        return copy(
            pending = pending.filterNot { it.account == account && it.track.toGenerated().isLikedIn(replaced) } + changes,
            revision = revision + changes.size,
        )
    }

    fun capture(tracks: List<GeneratedTrack>, account: String): LikeSyncJournal {
        val previous = localTracks.orEmpty().map { it.toGenerated() }
        val previousMarkers = previous.flatMapTo(mutableSetOf()) { it.likedMarkers() }
        val currentMarkers = tracks.flatMapTo(mutableSetOf()) { it.likedMarkers() }
        val unpinnedKeys = previous.filter { it.youtubeVideoIdOrNull() == null }.mapTo(mutableSetOf()) { it.key }
        val removed = previous.filterNot { it.isLikedIn(currentMarkers) }.map { it to false }
        val added = tracks.filter {
            !it.isLikedIn(previousMarkers) || (it.youtubeVideoIdOrNull() != null && it.key in unpinnedKeys)
        }.map { it to true }
        return withIntents(removed + added, account).copy(localTracks = tracks.map { it.toStored() })
    }

    fun adoptGuest(account: String): LikeSyncJournal = copy(pending = pending.filterNot { it.account == GUEST_LIKES })
        .withIntents(pending.filter { it.account == GUEST_LIKES }.map { it.track.toGenerated() to it.liked }, account)

}

private const val GUEST_LIKES = "guest"

internal fun YtConnection.likeAccountKey(): String? {
    if (!isConnected || (channelHandle.isNullOrBlank() && accountName == "Google account")) return null
    val identity = channelHandle?.takeIf { it.isNotBlank() } ?: accountName
    return listOf(identity, pageId, onBehalfOfUser.orEmpty(), authUserIndex?.toString().orEmpty()).joinToString("|")
}

internal fun reconcileLikedTracks(
    local: List<GeneratedTrack>,
    remote: List<GeneratedTrack>,
    pending: List<PendingYouTubeLike>,
): List<GeneratedTrack> {
    val replaced = pending.flatMapTo(mutableSetOf()) { it.track.toGenerated().likedMarkers() }
    // The same recording can be reported under a different YouTube upload
    // (official video vs. album upload, region variant, re-upload). Comparing
    // only video ids made the local heart look "removed" on every remote pull.
    // Keep a local row when the remote snapshot contains the same song under
    // another id; a genuinely absent song still propagates its removal.
    val preservedLocal = local.filter { localTrack ->
        localTrack.youtubeVideoIdOrNull() == null ||
            !localTrack.spotifyId.isNullOrBlank() ||
            remote.any { it.sameSongAs(localTrack) }
    }
    return ((preservedLocal + remote).filterNot { it.isLikedIn(replaced) } +
        pending.filter { it.liked }.map { it.track.toGenerated() }).distinctSongs()
}

/**
 * A durable outbox for hearts, independent of optional playlist mirroring.
 * The saved local snapshot also detects a removal made from the playlist screen,
 * including a process death between the Room write and saving its pending change.
 */
@Singleton
class YtLikedSongsSync @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val playlists: PlaylistRepository,
    private val innerTube: InnerTubeMusicApi,
    private val auth: YtMusicAuthManager,
    private val applicationScope: CoroutineScope,
) {
    internal val mutationMutex = Mutex()
    private val syncMutex = Mutex()
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var started = false
    private val lastRemotePullAtMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val forceNextRemotePull = java.util.concurrent.atomic.AtomicBoolean(false)
    private val lastPulledAccountKey = java.util.concurrent.atomic.AtomicReference<String?>(null)

    @Synchronized
    fun start() {
        if (started) return
        started = true
        applicationScope.launch(Dispatchers.IO) {
            // Restore the remote-pull timestamp before serving requests: every
            // cold process start used to reset it to 0 and paginate the entire
            // Liked Music playlist (35 /browse pages for 3,500 songs) even when
            // it had just synced seconds earlier.
            loadLastRemotePull()
            for (ignored in requests) {
                delay(250)
                try {
                    syncNow(respectRemoteCooldown = true)
                } catch (error: CancellationException) {
                    currentCoroutineContext().ensureActive()
                } catch (error: Exception) {
                    android.util.Log.w("YtLikedSongsSync", "Like sync will retry", error)
                }
            }
        }
        applicationScope.launch {
            var seenKey: String? = null
            var firstEmission = true
            auth.connection.map { it.likeAccountKey() }.distinctUntilChanged().collect { key ->
                if (firstEmission) {
                    firstEmission = false
                    seenKey = key
                    // Cold start: only force a full pull when this is a different
                    // account than the one the persisted timestamp belongs to.
                    if (key != null && key != lastPulledAccountKey.get()) {
                        lastRemotePullAtMs.set(0L)
                        forceNextRemotePull.set(true)
                        requestSync()
                    }
                } else if (key != seenKey) {
                    seenKey = key
                    lastRemotePullAtMs.set(0L)
                    lastPulledAccountKey.set(null)
                    forceNextRemotePull.set(true)
                    requestSync()
                }
            }
        }
        applicationScope.launch { playlists.changes.collect { requestSync() } }
        applicationScope.launch {
            AppVisibility.visibilityFlow.collect { visible ->
                if (visible) {
                    val elapsed = System.currentTimeMillis() - lastRemotePullAtMs.get()
                    if (elapsed >= RESUME_PULL_COOLDOWN_MS) {
                        forceNextRemotePull.set(true)
                        requestSync()
                    }
                }
            }
        }
        applicationScope.launch {
            while (true) {
                delay(if (AppVisibility.isVisible) 30_000L else 120_000L)
                // Background work is needed only while a saved user action is due for retry;
                // foreground idle refresh is throttled to every 5 minutes to avoid VLLM browse storms.
                try {
                    val nowMs = System.currentTimeMillis()
                    val hasReadyPending = readJournal().pending.any { isRetryDue(it, nowMs) }
                    val elapsed = nowMs - lastRemotePullAtMs.get()
                    if (hasReadyPending || (AppVisibility.isVisible && elapsed >= FOREGROUND_PULL_MS)) {
                        requestSync()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    android.util.Log.w("YtLikedSongsSync", "Like retry deferred", error)
                }
            }
        }
        requestSync()
    }

    fun requestSync() { requests.trySend(Unit) }

    /** Caller holds [mutationMutex]. Return the account before any suspended Room write. */
    internal suspend fun captureLocalChanges(account: String? = null): String {
        val boundAccount = account ?: auth.awaitLoadedConnection().likeAccountKey() ?: GUEST_LIKES
        val tracks = playlists.getLikedSongs()?.tracks.orEmpty()
        val journal = readJournal()
        val next = journal.capture(tracks, boundAccount)
        if (next != journal) writeJournal(next)
        return boundAccount
    }

    /** Also records explicit unlikes made before the remote library has finished loading. */
    internal suspend fun recordIntent(
        track: GeneratedTrack,
        liked: Boolean,
        account: String,
        skipCapture: Boolean = false,
    ) {
        if (!skipCapture) captureLocalChanges(account)
        val currentTracks = playlists.getLikedSongs()?.tracks.orEmpty()
        writeJournal(
            readJournal()
                .withIntent(track, liked, account)
                .copy(localTracks = currentTracks.map { it.toStored() }),
        )
        requestSync()
    }

    /** A stale account import must not turn a queued unlike back into a local like. */
    internal suspend fun mergeYouTubeLikes(
        tracks: List<GeneratedTrack>,
        triggerSync: Boolean = true,
    ): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            mutationMutex.withLock {
                val account = captureLocalChanges()
                repeat(3) {
                    val journal = readJournal()
                    val blocked = journal.pending.filter { !it.liked && (it.account == account || it.account == GUEST_LIKES) }
                        .flatMapTo(mutableSetOf()) { it.track.toGenerated().likedMarkers() }
                    val local = playlists.getLikedSongs() ?: playlists.ensureLikedSongs()
                    val merged = (local.tracks + tracks.filterNot { it.isLikedIn(blocked) }).distinctSongs()
                    if (merged == local.tracks) return@withLock true
                    if (playlists.replaceTracksForSync(local.id, merged, local.tracks) != null) {
                        // Imported remote likes are a snapshot, not new user intents.
                        writeJournal(journal.copy(localTracks = merged.map { it.toStored() }))
                        if (triggerSync) requestSync()
                        return@withLock true
                    }
                    captureLocalChanges(account)
                }
                false
            }
        }

    internal suspend fun syncNow(respectRemoteCooldown: Boolean = false): Unit =
        InnerTubeMusicApi.withBackgroundSync {
            syncNowInternal(respectRemoteCooldown)
        }

    private suspend fun syncNowInternal(respectRemoteCooldown: Boolean) = withContext(Dispatchers.IO) {
        syncMutex.withLock sync@ {
            val connection = auth.awaitLoadedConnection()
            val account = connection.likeAccountKey()
            if (connection.isConnected && account == null) {
                // Login first publishes a placeholder name. Keep guest actions unassigned
                // until identity is known, and retry when account_menu was initially offline.
                val identity = runCatching { innerTube.fetchAccountInfo() }.getOrNull()
                if (identity != null && auth.connection.value == connection) {
                    auth.updateAccountIdentity(identity.accountName, identity.channelHandle, identity.photoUrl)
                    requestSync()
                } else if (auth.connection.value == connection) {
                    // Even if account_menu failed/returned no handle, still pull remote YTM
                    // Liked Music read-only (additively, never touching pending guest writes)
                    // so songs liked on YouTube Music show up as liked inside Onyx.
                    val result = runCatching { innerTube.fetchPlaylist("LM") }.getOrNull()
                    if (result != null && result.tracks.isNotEmpty() && auth.connection.value == connection) {
                        val remote = result.tracks.map { song ->
                            GeneratedTrack(
                                song.title,
                                song.artist,
                                song.artworkUrl,
                                "https://music.youtube.com/watch?v=${song.videoId}",
                                album = song.album,
                            )
                        }
                        mergeYouTubeLikes(remote)
                    }
                }
                return@sync
            }
            val initial = mutationMutex.withLock capture@ {
                if (auth.connection.value != connection) return@sync
                captureLocalChanges(account ?: GUEST_LIKES)
                if (auth.connection.value != connection) return@sync
                if (account == null) return@capture readJournal()
                readJournal().adoptGuest(account).also { writeJournal(it) }
            }
            if (account == null) return@sync
            val attemptNowMs = System.currentTimeMillis()
            val submitted = mutableSetOf<Long>()
            val attempted = mutableSetOf<Long>()
            val unmatched = mutableSetOf<Long>()
            val pendingForAccount = initial.pending.filter { it.account == account }
            val readyPending = if (respectRemoteCooldown) {
                pendingForAccount.filter { isRetryDue(it, attemptNowMs) }
            } else {
                pendingForAccount
            }
            // Cap likes pushed per pass so a large backlog never storms /like/like
            // or stalls the UI/network with 4,000-track DataStore rewrites on every item.
            val batchToSubmit = readyPending.take(20)
            val resolvedTrackUpdates = HashMap<Long, com.lastwave.app.data.generate.StoredTrack>()
            for (change in batchToSubmit) {
                if (auth.connection.value != connection) return@sync
                attempted += change.revision
                var track = change.track.toGenerated()
                var videoId = track.youtubeVideoIdOrNull()
                if (videoId == null) {
                    val match = innerTube.findBestMatchOrNull(track.name, track.artist, prefetchStreams = false)
                    if (match == null) {
                        unmatched += change.revision
                        continue
                    }
                    videoId = match.videoId
                    track = track.copy(url = "https://music.youtube.com/watch?v=$videoId")
                    resolvedTrackUpdates[change.revision] = track.toStored()
                }
                if (auth.connection.value != connection) continue
                try {
                    if (innerTube.setVideoLike(videoId, change.liked, connection)) submitted += change.revision
                } catch (error: CancellationException) {
                    currentCoroutineContext().ensureActive()
                } catch (error: Exception) {
                    android.util.Log.w("YtLikedSongsSync", "Pending like retained", error)
                }
                delay(250)
            }
            if ((resolvedTrackUpdates.isNotEmpty() || attempted.isNotEmpty()) && auth.connection.value == connection) {
                mutationMutex.withLock {
                    val journal = readJournal()
                    val updatedPending = journal.pending.mapNotNull { item ->
                        if (item.account != account) return@mapNotNull item
                        val updatedTrack = resolvedTrackUpdates[item.revision] ?: item.track
                        val wasAttempted = item.revision in attempted
                        if (!wasAttempted) return@mapNotNull item
                        val nextAttempts = item.attempts + 1
                        val nextSubmitted = item.submittedCount + if (item.revision in submitted) 1 else 0
                        // Drop entries that consistently cannot be matched on YouTube
                        // or have exhausted retries, so the outbox cannot loop 24/7.
                        if (item.revision in unmatched && nextAttempts >= MAX_UNMATCHED_ATTEMPTS) {
                            return@mapNotNull null
                        }
                        if (item.revision !in submitted && nextAttempts >= MAX_FAILED_WRITE_ATTEMPTS) {
                            return@mapNotNull null
                        }
                        item.copy(
                            track = updatedTrack,
                            attempts = nextAttempts,
                            lastAttemptAtMs = attemptNowMs,
                            submittedCount = nextSubmitted,
                        )
                    }
                    if (updatedPending != journal.pending) {
                        writeJournal(journal.copy(pending = updatedPending))
                    }
                }
            }
            val hasMoreReady = readyPending.size > batchToSubmit.size
            if (hasMoreReady && submitted.isNotEmpty()) {
                // Politely drain remaining pending likes on a follow-up pass without flooding.
                applicationScope.launch(Dispatchers.IO) {
                    delay(15_000L)
                    requestSync()
                }
            }
            if (auth.connection.value != connection) return@sync
            val nowMs = System.currentTimeMillis()
            val lastPull = lastRemotePullAtMs.get()
            val shouldPullRemote = !respectRemoteCooldown ||
                (submitted.isNotEmpty() && !hasMoreReady && (lastPull == 0L || nowMs - lastPull >= SUBMITTED_PULL_COOLDOWN_MS)) ||
                (lastPull == 0L && AppVisibility.isVisible) ||
                forceNextRemotePull.getAndSet(false) ||
                (AppVisibility.isVisible && nowMs - lastPull >= REMOTE_PULL_COOLDOWN_MS)
            if (!shouldPullRemote) return@sync
            lastRemotePullAtMs.set(nowMs)
            lastPulledAccountKey.set(account)
            persistLastRemotePull(account, nowMs)
            val result = innerTube.fetchPlaylist("LM") ?: return@sync
            if (auth.connection.value != connection) return@sync
            val remote = result.tracks.map { song ->
                GeneratedTrack(song.title, song.artist, song.artworkUrl,
                    "https://music.youtube.com/watch?v=${song.videoId}", album = song.album)
            }
            // A missing continuation page is never evidence of an unlike — still merge
            // what arrived additively so newly liked YTM songs appear right away!
            // Also retire entries that YouTube already accepted multiple times so a
            // truncated LM playlist can never pin them in an infinite re-submit loop.
            if (!result.isComplete) {
                if (remote.isNotEmpty()) mergeYouTubeLikes(remote, triggerSync = false)
                if (submitted.isNotEmpty() && auth.connection.value == connection) {
                    val partialRemoteIds = remote.mapNotNullTo(mutableSetOf()) { it.youtubeVideoIdOrNull() }
                    mutationMutex.withLock {
                        val journal = readJournal()
                        val pruned = journal.pending.filterNot { change ->
                            if (change.account != account || change.revision !in submitted) return@filterNot false
                            val id = change.track.toGenerated().youtubeVideoIdOrNull()
                            val echoed = id != null && change.liked && id in partialRemoteIds
                            echoed || change.submittedCount >= MAX_UNCONFIRMED_SUBMITS
                        }
                        if (pruned != journal.pending) {
                            writeJournal(journal.copy(pending = pruned))
                        }
                    }
                }
                return@sync
            }
            mutationMutex.withLock apply@ {
                if (auth.connection.value != connection) return@apply
                captureLocalChanges(account)
                if (auth.connection.value != connection) return@apply
                val journal = readJournal().adoptGuest(account)
                val pending = journal.pending.filter { it.account == account }
                val local = playlists.getLikedSongs() ?: playlists.ensureLikedSongs()
                val tracks = reconcileLikedTracks(local.tracks, remote, pending)
                if (tracks != local.tracks && playlists.replaceTracksForSync(local.id, tracks, local.tracks) == null) {
                    forceNextRemotePull.set(true)
                    requestSync()
                    return@apply
                }
                // Keep successful writes pending until an authoritative read confirms them;
                // YouTube's eventually-consistent LM response must not undo a fresh tap.
                // A newer opposite tap may happen to match this old snapshot; it still
                // needs its own write to supersede the already-accepted older request.
                // However, if YouTube accepted the write repeatedly and still does not
                // echo that exact videoId (aliased/capped/unavailable track), retire it
                // instead of looping /like/like + full LM pagination forever.
                val remoteIds = remote.mapNotNullTo(mutableSetOf()) { it.youtubeVideoIdOrNull() }
                val confirmed = pending.filter { change ->
                    val id = change.track.toGenerated().youtubeVideoIdOrNull()
                    val matchedRemote = id != null && (id in remoteIds) == change.liked
                    val exhaustedUnconfirmed = change.submittedCount >= MAX_UNCONFIRMED_SUBMITS
                    change.revision in submitted && (matchedRemote || exhaustedUnconfirmed)
                }.mapTo(mutableSetOf()) { it.revision }
                writeJournal(journal.copy(
                    localTracks = tracks.map { it.toStored() },
                    pending = journal.pending.filterNot { it.account == account && it.revision in confirmed },
                ))
            }
        }
    }

    private suspend fun readJournal(): LikeSyncJournal {
        val raw = dataStore.data.recoverPreferences("YtLikedSongsSync").first().readSafely(JOURNAL_KEY)
            ?: return LikeSyncJournal()
        return try {
            json.decodeFromString(raw)
        } catch (error: Exception) {
            android.util.Log.w("YtLikedSongsSync", "Rebuilding unreadable like journal from saved songs", error)
            LikeSyncJournal()
        }
    }

    private suspend fun writeJournal(journal: LikeSyncJournal) {
        dataStore.edit { it[JOURNAL_KEY] = json.encodeToString(journal) }
    }

    private suspend fun loadLastRemotePull() {
        runCatching {
            val raw = dataStore.data.recoverPreferences("YtLikedSongsSync").first()[LAST_PULL_KEY] ?: return
            val key = raw.substringBeforeLast('|', "")
            val ts = raw.substringAfterLast('|', "").toLongOrNull() ?: return
            if (key.isNotBlank() && ts > 0L) {
                lastPulledAccountKey.set(key)
                lastRemotePullAtMs.set(ts)
            }
        }
    }

    private suspend fun persistLastRemotePull(account: String, atMs: Long) {
        runCatching {
            dataStore.edit { it[LAST_PULL_KEY] = "$account|$atMs" }
        }
    }

    private fun isRetryDue(change: PendingYouTubeLike, nowMs: Long): Boolean {
        if (change.attempts <= 0 || change.lastAttemptAtMs <= 0L) return true
        val backoffMs = when (change.attempts) {
            1 -> 60_000L
            2 -> 5 * 60_000L
            3 -> 30 * 60_000L
            else -> 2 * 60 * 60_000L
        }
        return nowMs - change.lastAttemptAtMs >= backoffMs
    }

    private companion object {
        val JOURNAL_KEY = stringPreferencesKey("yt_liked_songs_journal_v1")
        // "onyx_" prefix keeps this device-local timestamp out of Hub settings sync.
        val LAST_PULL_KEY = stringPreferencesKey("onyx_yt_liked_last_pull_v1")
        // Fetching Liked Music pages through the whole account every 15-30s was
        // a continuous browse storm (38,000+ /browse calls in one day) and
        // competed with playback. Likes are still written immediately; remote
        // reconciliation and failed/unconfirmed retries are bounded and backed off.
        const val RESUME_PULL_COOLDOWN_MS = 60_000L
        const val SUBMITTED_PULL_COOLDOWN_MS = 45_000L
        const val REMOTE_PULL_COOLDOWN_MS = 180_000L
        const val FOREGROUND_PULL_MS = 300_000L
        const val MAX_UNMATCHED_ATTEMPTS = 3
        const val MAX_FAILED_WRITE_ATTEMPTS = 5
        const val MAX_UNCONFIRMED_SUBMITS = 2
    }
}
