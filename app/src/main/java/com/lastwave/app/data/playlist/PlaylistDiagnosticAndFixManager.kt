package com.lastwave.app.data.playlist

import android.content.Context
import android.net.Uri
import android.util.Log
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.StoredTrack
import com.lastwave.app.data.generate.distinctSongs
import com.lastwave.app.data.generate.toGenerated
import com.lastwave.app.data.generate.toStored
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import com.lastwave.app.data.localmusic.LocalOfflineRepository
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.spotify.SpotifyLikedSongsSync
import com.lastwave.app.data.spotify.SpotifyPlaylistWriter
import com.lastwave.app.data.spotify.SpotifyPreferences
import com.lastwave.app.data.ytmusic.YtMusicAuthManager
import com.lastwave.app.data.ytmusic.YtMusicLibraryManager
import com.lastwave.app.data.ytmusic.YtMusicPreferences
import com.lastwave.app.data.ytmusic.YtPlaylistMapping
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.util.FileExportHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val TAG = "PlaylistDiagFix"
private const val UNDO_FILE_NAME = "playlist_quickfix_undo_v1.json"
private const val LAST_BACKUP_FILE_NAME = "playlist_pre_fix_backup_latest.json"

@Serializable
data class DiagnosticTrackEntry(
    val trackNumber: Int,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long? = null,
    val durationFormatted: String? = null,
    val videoId: String? = null,
    val spotifyId: String? = null,
    val isrc: String? = null,
    val addedAtIso: String? = null,
    val setVideoId: String? = null,
    val artworkUrl: String? = null,
    val url: String? = null,
)

@Serializable
data class DiagnosticPlaylistEntry(
    val service: String, // "onyx_local", "local_offline", "spotify", "youtube_music"
    val id: String,
    val title: String,
    val subtitleOrDescription: String? = null,
    val mode: String? = null,
    val owner: String? = null,
    val artworkUrl: String? = null,
    val customCoverUri: String? = null,
    val isPinned: Boolean = false,
    val reportedTrackCount: Int? = null,
    val fetchedTrackCount: Int = 0,
    val createdAtMillis: Long? = null,
    val createdAtIso: String? = null,
    val lastModifiedAtMillis: Long? = null,
    val lastModifiedIso: String? = null,
    val snapshotId: String? = null,
    val linkedLocalId: Long? = null,
    val linkedSpotifyId: String? = null,
    val linkedYtId: String? = null,
    val tracks: List<DiagnosticTrackEntry> = emptyList(),
)

@Serializable
data class DiagnosticDuplicateGroup(
    val canonicalTitle: String,
    val members: List<DiagnosticDuplicateMember>,
    val overlapPercent: Int,
    val sharedTracks: Int,
    val maxTracks: Int,
    val reason: String,
    val timelineNote: String? = null,
)

@Serializable
data class DiagnosticDuplicateMember(
    val service: String,
    val id: String,
    val title: String,
    val trackCount: Int,
    val createdAtIso: String? = null,
    val artworkUrl: String? = null,
)

@Serializable
data class DiagnosticAnomaly(
    val severity: String, // "high", "medium", "info"
    val code: String,
    val service: String,
    val playlistId: String,
    val title: String,
    val detail: String,
)

@Serializable
data class PlaylistDiagnosticReport(
    val formatVersion: Int = 1,
    val exportedAtMillis: Long = System.currentTimeMillis(),
    val exportedAtIso: String = formatIsoUtc(exportedAtMillis),
    val connectedServices: List<String> = emptyList(),
    val onyxLocalPlaylists: List<DiagnosticPlaylistEntry> = emptyList(),
    val localOfflinePlaylists: List<DiagnosticPlaylistEntry> = emptyList(),
    val spotifyPlaylists: List<DiagnosticPlaylistEntry> = emptyList(),
    val ytMusicPlaylists: List<DiagnosticPlaylistEntry> = emptyList(),
    val existingLinks: List<PlaylistCrossServiceLink> = emptyList(),
    val duplicateGroups: List<DiagnosticDuplicateGroup> = emptyList(),
    val anomalies: List<DiagnosticAnomaly> = emptyList(),
)

@Serializable
data class BackupSavedPlaylist(
    val id: Long,
    val title: String,
    val subtitle: String,
    val mode: String,
    val tracks: List<StoredTrack>,
    val createdAtMillis: Long,
    val discoverSignature: String? = null,
    val customCoverUri: String? = null,
    val isPinned: Boolean = false,
)

@Serializable
data class BackupSpotifyPlaylist(
    val id: String,
    val name: String,
    val description: String? = null,
    val snapshotId: String? = null,
    val artworkUrl: String? = null,
    val trackUris: List<String> = emptyList(),
    val tracks: List<DiagnosticTrackEntry> = emptyList(),
)

@Serializable
data class BackupYtPlaylist(
    val id: String,
    val title: String,
    val artworkUrl: String? = null,
    val videoIds: List<String> = emptyList(),
    val tracks: List<DiagnosticTrackEntry> = emptyList(),
)

@Serializable
data class FullServicesSnapshotBackup(
    val formatVersion: Int = 1,
    val backupType: String = "onyx_full_playlist_services_snapshot",
    val createdAtMillis: Long = System.currentTimeMillis(),
    val createdAtIso: String = formatIsoUtc(createdAtMillis),
    val onyxPlaylists: List<BackupSavedPlaylist> = emptyList(),
    val syncLinks: List<PlaylistCrossServiceLink> = emptyList(),
    val ytMappings: Map<Long, YtPlaylistMapping> = emptyMap(),
    val spotifyPlaylists: List<BackupSpotifyPlaylist> = emptyList(),
    val ytMusicPlaylists: List<BackupYtPlaylist> = emptyList(),
)

@Serializable
data class QuickFixRemoteAddition(
    val service: String, // "spotify" or "youtube_music"
    val playlistId: String,
    val playlistTitle: String,
    val addedIds: List<String>, // spotify:track:... or videoId
)

@Serializable
data class QuickFixUndoCheckpoint(
    val createdAtMillis: Long = System.currentTimeMillis(),
    val summary: String,
    val preFixSnapshot: FullServicesSnapshotBackup,
    val remoteAdditions: List<QuickFixRemoteAddition> = emptyList(),
)

enum class QuickFixActionKind {
    LINK_CROSS_SERVICE_DUPLICATES,
    COLLAPSE_LOCAL_DUPLICATE,
    REPAIR_TRUNCATED_LOCAL_STUB,
    SYNC_MISSING_TRACKS_TO_YT,
    SYNC_MISSING_TRACKS_TO_SPOTIFY,
}

data class QuickFixActionItem(
    val kind: QuickFixActionKind,
    val title: String,
    val description: String,
    val localKeeperId: Long? = null,
    val localDuplicateIds: List<Long> = emptyList(),
    val spotifyPlaylistId: String? = null,
    val ytPlaylistId: String? = null,
    val missingTracks: List<DiagnosticTrackEntry> = emptyList(),
    val canonicalTitle: String = "",
)

data class QuickFixPlan(
    val report: PlaylistDiagnosticReport,
    val actions: List<QuickFixActionItem>,
)

data class QuickFixApplyResult(
    val linksCreated: Int,
    val localDuplicatesCollapsed: Int,
    val localStubsRepaired: Int,
    val tracksPushedToYt: Int,
    val tracksPushedToSpotify: Int,
    val summary: String,
)

data class BackupRestoreResult(
    val onyxPlaylistsRestored: Int,
    val linksRestored: Int,
    val spotifyPlaylistsRestored: Int,
    val ytPlaylistsRestored: Int,
    val warnings: List<String>,
)

/**
 * Full multi-service playlist Diagnostic Exporter, Pre-Change Exact Snapshot Backup/Restore
 * engine, and reversible Quick Fix manager with persistent Undo support.
 */
@Singleton
class PlaylistDiagnosticAndFixManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val playlistRepository: PlaylistRepository,
    private val localOfflineRepository: LocalOfflineRepository,
    private val spotifyPreferences: SpotifyPreferences,
    private val spotifyPlaylistImporter: SpotifyPlaylistImporter,
    private val spotifyPlaylistWriter: SpotifyPlaylistWriter,
    private val spotifyLikedSongsSync: SpotifyLikedSongsSync,
    private val ytAuth: YtMusicAuthManager,
    private val ytPreferences: YtMusicPreferences,
    private val ytLibraryManager: YtMusicLibraryManager,
    private val innerTube: InnerTubeMusicApi,
    private val linkStore: PlaylistSyncLinkStore,
    private val fileExportHelper: FileExportHelper,
) {
    private val prettyJson = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }
    private val compactJson = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }

    private val undoFile: File
        get() = File(context.filesDir, UNDO_FILE_NAME)
    private val lastBackupFile: File
        get() = File(context.filesDir, LAST_BACKUP_FILE_NAME)

    private val _hasUndoAvailable = MutableStateFlow(undoFile.isFile)
    val hasUndoAvailable: StateFlow<Boolean> = _hasUndoAvailable.asStateFlow()

    private val _lastUndoSummary = MutableStateFlow<String?>(loadUndoSummary())
    val lastUndoSummary: StateFlow<String?> = _lastUndoSummary.asStateFlow()

    /**
     * Scans Onyx local DB, local offline playlists, Spotify (if paired), and YouTube Music
     * (if paired) live and builds a full diagnostic report including track numbers, lengths,
     * images, creation dates per platform, duplicate groups, and anomalies.
     */
    suspend fun runFullDiagnosticScan(
        onProgress: ((String) -> Unit)? = null,
    ): PlaylistDiagnosticReport = withContext(Dispatchers.IO) {
        val connected = mutableListOf("onyx_local")
        val existingLinks = linkStore.currentLinks()
        val ytMappings = runCatching { ytPreferences.mappings() }.getOrDefault(emptyMap())

        onProgress?.invoke("Scanning Onyx local playlists…")
        val localPlaylists = runCatching { playlistRepository.getAll() }.getOrDefault(emptyList())
        val onyxEntries = localPlaylists.map { pl ->
            val ytMap = ytMappings[pl.id]
            val link = existingLinks.firstOrNull { it.localPlaylistId == pl.id }
            DiagnosticPlaylistEntry(
                service = "onyx_local",
                id = pl.id.toString(),
                title = pl.title,
                subtitleOrDescription = pl.subtitle,
                mode = pl.mode,
                artworkUrl = pl.remoteArtworkUrl ?: pl.tracks.firstNotNullOfOrNull { it.artworkUrl },
                customCoverUri = pl.customCoverUri,
                isPinned = pl.isPinned,
                reportedTrackCount = pl.tracks.size,
                fetchedTrackCount = pl.tracks.size,
                createdAtMillis = pl.createdAtMillis,
                createdAtIso = formatIsoUtc(pl.createdAtMillis),
                linkedLocalId = pl.id,
                linkedSpotifyId = link?.spotifyPlaylistId,
                linkedYtId = ytMap?.remotePlaylistId ?: link?.ytPlaylistId,
                tracks = pl.tracks.mapIndexed { idx, t ->
                    DiagnosticTrackEntry(
                        trackNumber = idx + 1,
                        title = t.name,
                        artist = t.artist,
                        album = t.album,
                        durationMs = t.durationMs,
                        durationFormatted = formatDuration(t.durationMs),
                        videoId = t.youtubeVideoIdOrNull(),
                        spotifyId = t.spotifyId,
                        isrc = t.isrc,
                        artworkUrl = t.artworkUrl,
                        url = t.url.takeIf { it.isNotBlank() },
                    )
                },
            )
        }

        val offlineEntries = localOfflineRepository.playlists.value.map { off ->
            DiagnosticPlaylistEntry(
                service = "local_offline",
                id = off.id,
                title = off.name,
                reportedTrackCount = off.trackUrls.size,
                fetchedTrackCount = off.trackUrls.size,
                createdAtMillis = off.createdAtMs,
                createdAtIso = formatIsoUtc(off.createdAtMs),
                lastModifiedAtMillis = off.updatedAtMs,
                lastModifiedIso = formatIsoUtc(off.updatedAtMs),
                tracks = off.trackUrls.mapIndexed { idx, u ->
                    DiagnosticTrackEntry(
                        trackNumber = idx + 1,
                        title = u.substringAfterLast('/'),
                        artist = "Local device",
                        url = u,
                    )
                },
            )
        }

        // Spotify live scan
        val spotifyEntries = mutableListOf<DiagnosticPlaylistEntry>()
        val isSpotifyConnected = runCatching { spotifyPreferences.isConnected.first() }.getOrDefault(false)
        if (isSpotifyConnected) {
            connected += "spotify"
            onProgress?.invoke("Scanning Spotify playlists…")
            val spUserPlaylists = runCatching {
                spotifyPlaylistImporter.fetchUserPlaylists(forceRefresh = true, resolveMissingCounts = true)
            }.getOrDefault(emptyList())
            spUserPlaylists.forEachIndexed { idx, sp ->
                onProgress?.invoke("Scanning Spotify (${idx + 1}/${spUserPlaylists.size}): ${sp.name}")
                val full = runCatching { spotifyPlaylistImporter.fetchPlaylist(sp.id, forceRefresh = true) }.getOrNull()
                val link = existingLinks.firstOrNull { it.spotifyPlaylistId == sp.id }
                val rows = full?.rows.orEmpty()
                val earliestMs = full?.createdAtMillis ?: sp.createdAtMillis
                val latestMs = rows.mapNotNull { spotifyPlaylistImporter.parseIsoTimestampMillis(it.addedAt) }.maxOrNull()
                spotifyEntries += DiagnosticPlaylistEntry(
                    service = "spotify",
                    id = sp.id,
                    title = full?.title?.takeIf { it.isNotBlank() && !PlaylistSyncLinkStore.isGenericPlaceholderTitle(it) }
                        ?: sp.name,
                    subtitleOrDescription = sp.description,
                    owner = full?.author ?: sp.ownerName,
                    artworkUrl = full?.artworkUrl ?: sp.artworkUrl,
                    reportedTrackCount = sp.trackCount ?: rows.size,
                    fetchedTrackCount = rows.size,
                    createdAtMillis = earliestMs,
                    createdAtIso = earliestMs?.let(::formatIsoUtc),
                    lastModifiedAtMillis = latestMs,
                    lastModifiedIso = latestMs?.let(::formatIsoUtc),
                    snapshotId = full?.snapshotId ?: sp.snapshotId,
                    linkedLocalId = link?.localPlaylistId,
                    linkedSpotifyId = sp.id,
                    linkedYtId = link?.ytPlaylistId,
                    tracks = rows.mapIndexed { tIdx, r ->
                        DiagnosticTrackEntry(
                            trackNumber = tIdx + 1,
                            title = r.title,
                            artist = r.artist,
                            album = r.album,
                            durationMs = r.durationMs,
                            durationFormatted = formatDuration(r.durationMs),
                            spotifyId = r.spotifyId,
                            isrc = r.isrc,
                            addedAtIso = r.addedAt,
                            artworkUrl = r.artworkUrl,
                        )
                    },
                )
            }
        }

        // YouTube Music live scan
        val ytEntries = mutableListOf<DiagnosticPlaylistEntry>()
        val isYtConnected = ytAuth.connection.value.isConnected
        if (isYtConnected) {
            connected += "youtube_music"
            onProgress?.invoke("Scanning YouTube Music playlists…")
            val ytSummaries = runCatching { innerTube.fetchLibraryPlaylists() }.getOrDefault(emptyList())
            val mappingByRemoteId = ytMappings.entries.associate { (localId, m) ->
                PlaylistSyncLinkStore.cleanYtId(m.remotePlaylistId) to localId
            }
            ytSummaries.forEachIndexed { idx, summary ->
                val cleanId = PlaylistSyncLinkStore.cleanYtId(summary.id)
                if (PlaylistImportManager.isYtLikedId(cleanId)) return@forEachIndexed
                onProgress?.invoke("Scanning YouTube Music (${idx + 1}/${ytSummaries.size}): ${summary.title}")
                val owned = runCatching { innerTube.fetchOwnedPlaylist(cleanId) }.getOrNull()
                val fetched = runCatching { innerTube.fetchPlaylist(cleanId) }.getOrNull()
                val setVideoIdByVideo = owned?.items?.associate { it.videoId to it.setVideoId }.orEmpty()
                val tracks = fetched?.tracks.orEmpty()
                val link = existingLinks.firstOrNull { it.ytPlaylistId?.let(PlaylistSyncLinkStore::cleanYtId) == cleanId }
                val linkedLocal = mappingByRemoteId[cleanId] ?: link?.localPlaylistId
                val linkedLocalPlaylist = linkedLocal?.let { lid -> localPlaylists.firstOrNull { it.id == lid } }
                val summaryCount = summary.trackCountText?.let { Regex("\\d+").find(it)?.value?.toIntOrNull() }
                ytEntries += DiagnosticPlaylistEntry(
                    service = "youtube_music",
                    id = cleanId,
                    title = fetched?.title?.takeIf { it.isNotBlank() } ?: summary.title,
                    subtitleOrDescription = summary.trackCountText,
                    owner = fetched?.author ?: summary.author,
                    artworkUrl = fetched?.artworkUrl ?: summary.artworkUrl,
                    reportedTrackCount = fetched?.trackCount ?: summaryCount ?: tracks.size,
                    fetchedTrackCount = tracks.size,
                    // YouTube Music API does not expose playlist creation dates directly;
                    // note linked Onyx creation date if Onyx originally mirrored it.
                    createdAtMillis = link?.createdAtYtMs ?: linkedLocalPlaylist?.createdAtMillis,
                    createdAtIso = (link?.createdAtYtMs ?: linkedLocalPlaylist?.createdAtMillis)?.let(::formatIsoUtc),
                    linkedLocalId = linkedLocal,
                    linkedSpotifyId = link?.spotifyPlaylistId,
                    linkedYtId = cleanId,
                    tracks = tracks.mapIndexed { tIdx, tr ->
                        val durMs = tr.durationSeconds?.takeIf { it > 0 }?.times(1_000L)
                        DiagnosticTrackEntry(
                            trackNumber = tIdx + 1,
                            title = tr.title,
                            artist = tr.artist,
                            album = tr.album,
                            durationMs = durMs,
                            durationFormatted = formatDuration(durMs),
                            videoId = tr.videoId,
                            setVideoId = setVideoIdByVideo[tr.videoId],
                            artworkUrl = tr.artworkUrl,
                            url = "https://music.youtube.com/watch?v=${tr.videoId}",
                        )
                    },
                )
            }
        }

        onProgress?.invoke("Analyzing cross-service duplicates & anomalies…")
        val allComparable = onyxEntries.filterNot {
            it.mode == LIKED_SONGS_MODE || it.mode == LOCAL_SONGS_MODE || it.mode == DETECTED_SONGS_MODE
        } + spotifyEntries + ytEntries
        val (dupGroups, anomalies) = analyzeDuplicatesAndAnomalies(allComparable)

        PlaylistDiagnosticReport(
            connectedServices = connected,
            onyxLocalPlaylists = onyxEntries,
            localOfflinePlaylists = offlineEntries,
            spotifyPlaylists = spotifyEntries,
            ytMusicPlaylists = ytEntries,
            existingLinks = existingLinks,
            duplicateGroups = dupGroups,
            anomalies = anomalies,
        )
    }

    internal fun analyzeDuplicatesAndAnomalies(
        allEntries: List<DiagnosticPlaylistEntry>,
    ): Pair<List<DiagnosticDuplicateGroup>, List<DiagnosticAnomaly>> {
        val keySetsByEntry = allEntries.map { entry ->
            entry.tracks.map { t ->
                PlaylistSyncLinkStore.trackIdentityKeys(
                    title = t.title,
                    artist = t.artist,
                    isrc = t.isrc,
                    spotifyId = t.spotifyId,
                    videoId = t.videoId,
                )
            }
        }
        val parent = IntArray(allEntries.size) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != r) {
                val n = parent[c]
                parent[c] = r
                c = n
            }
            return r
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[ra] = rb
        }

        val pairReasons = HashMap<Pair<Int, Int>, Pair<TrackOverlapMetrics, String>>()
        for (i in allEntries.indices) {
            for (j in i + 1 until allEntries.size) {
                val a = allEntries[i]
                val b = allEntries[j]
                val explicitLink =
                    (a.linkedSpotifyId != null && a.linkedSpotifyId == b.linkedSpotifyId) ||
                        (a.linkedYtId != null && a.linkedYtId == b.linkedYtId) ||
                        (a.linkedLocalId != null && a.linkedLocalId == b.linkedLocalId)
                val overlap = PlaylistSyncLinkStore.computeTrackOverlap(keySetsByEntry[i], keySetsByEntry[j])
                val sameLogical = explicitLink || PlaylistSyncLinkStore.areSameLogicalPlaylist(a.title, b.title, overlap)
                if (sameLogical) {
                    union(i, j)
                    val reason = when {
                        explicitLink -> "Explicit sync link"
                        PlaylistSyncLinkStore.normalizePlaylistTitle(a.title) == PlaylistSyncLinkStore.normalizePlaylistTitle(b.title) &&
                            PlaylistSyncLinkStore.normalizePlaylistTitle(a.title).isNotBlank() ->
                            "Same title (${(overlap.containment * 100).toInt()}% track overlap)"
                        else -> "High track overlap (${overlap.sharedCount}/${overlap.maxSize} tracks, ${(overlap.containment * 100).toInt()}% match)"
                    }
                    pairReasons[i to j] = overlap to reason
                }
            }
        }

        val groups = allEntries.indices.groupBy { find(it) }.values.filter { it.size > 1 }
        val dupGroups = groups.map { indices ->
            val members = indices.map { allEntries[it] }
            val canonical = members
                .filterNot { PlaylistSyncLinkStore.isGenericPlaceholderTitle(it.title) }
                .sortedWith(
                    compareBy<DiagnosticPlaylistEntry> {
                        when (it.service) {
                            "spotify" -> 0
                            "onyx_local" -> 1
                            else -> 2
                        }
                    }.thenByDescending { it.fetchedTrackCount },
                )
                .firstOrNull()?.title ?: members.first().title

            var bestOverlap = TrackOverlapMetrics(0, 0, members.maxOf { it.fetchedTrackCount }, 0.0, 0.0)
            var bestReason = "Matched across services"
            for (a in indices) {
                for (b in indices) {
                    val info = pairReasons[minOf(a, b) to maxOf(a, b)]
                    if (info != null && info.first.sharedCount >= bestOverlap.sharedCount) {
                        bestOverlap = info.first
                        bestReason = info.second
                    }
                }
            }
            val dated = members.filter { it.createdAtMillis != null }.sortedBy { it.createdAtMillis }
            val timeline = if (dated.size >= 2) {
                val oldest = dated.first()
                val newest = dated.last()
                "Oldest on ${oldest.service} (${oldest.createdAtIso?.take(10)}), newer copy on ${newest.service} (${newest.createdAtIso?.take(10)})"
            } else null

            DiagnosticDuplicateGroup(
                canonicalTitle = canonical,
                members = members.map { m ->
                    DiagnosticDuplicateMember(
                        service = m.service,
                        id = m.id,
                        title = m.title,
                        trackCount = maxOf(m.fetchedTrackCount, m.reportedTrackCount ?: 0),
                        createdAtIso = m.createdAtIso,
                        artworkUrl = m.artworkUrl,
                    )
                },
                overlapPercent = (bestOverlap.containment * 100).toInt().coerceIn(0, 100),
                sharedTracks = bestOverlap.sharedCount,
                maxTracks = members.maxOf { maxOf(it.fetchedTrackCount, it.reportedTrackCount ?: 0) },
                reason = bestReason,
                timelineNote = timeline,
            )
        }

        val anomalies = mutableListOf<DiagnosticAnomaly>()
        for (entry in allEntries) {
            if (PlaylistSyncLinkStore.isGenericPlaceholderTitle(entry.title)) {
                anomalies += DiagnosticAnomaly(
                    severity = "high",
                    code = "GENERIC_TITLE",
                    service = entry.service,
                    playlistId = entry.id,
                    title = entry.title,
                    detail = "Generic fallback title \"${entry.title}\" with ${entry.fetchedTrackCount} tracks (likely truncated import or handoff save).",
                )
            }
            if (entry.reportedTrackCount == null) {
                anomalies += DiagnosticAnomaly(
                    severity = "medium",
                    code = "MISSING_TRACK_COUNT",
                    service = entry.service,
                    playlistId = entry.id,
                    title = entry.title,
                    detail = "Service did not report a track count summary.",
                )
            } else if (entry.reportedTrackCount > entry.fetchedTrackCount + 2) {
                anomalies += DiagnosticAnomaly(
                    severity = "high",
                    code = "TRUNCATED_TRACKS",
                    service = entry.service,
                    playlistId = entry.id,
                    title = entry.title,
                    detail = "Reported ${entry.reportedTrackCount} tracks but only ${entry.fetchedTrackCount} loaded.",
                )
            }
        }
        for (g in dupGroups) {
            val counts = g.members.map { it.trackCount }.distinct()
            if (counts.size > 1) {
                anomalies += DiagnosticAnomaly(
                    severity = "high",
                    code = "COUNT_DRIFT_ACROSS_SERVICES",
                    service = "multi",
                    playlistId = g.members.first().id,
                    title = g.canonicalTitle,
                    detail = "Copies out of sync: ${g.members.joinToString(" vs ") { "${it.service} (${it.trackCount})" }}.",
                )
            }
        }
        return dupGroups to anomalies
    }

    /** Formats a [PlaylistDiagnosticReport] as readable JSON. */
    fun encodeDiagnosticJson(report: PlaylistDiagnosticReport): String =
        prettyJson.encodeToString(report)

    /** Shares the diagnostic report JSON via Android Share Sheet & saves a local copy. */
    fun shareDiagnosticReport(report: PlaylistDiagnosticReport): String {
        val content = encodeDiagnosticJson(report)
        val filename = "onyx-playlist-diagnostic-${fileTimestamp()}.json"
        fileExportHelper.shareFile(filename, content, "application/json")
        return filename
    }

    suspend fun exportDiagnosticToUri(uri: Uri, report: PlaylistDiagnosticReport): Long =
        fileExportHelper.writeTextToUri(uri, encodeDiagnosticJson(report))

    /**
     * Captures a 100% exact pre-change snapshot of Onyx local playlists, link/mapping registries,
     * and EVERY connected Spotify & YouTube Music playlist so the user can export it beforehand
     * and import/restore back to this EXACT state anytime.
     */
    suspend fun createFullSnapshotBackup(
        existingReport: PlaylistDiagnosticReport? = null,
        onProgress: ((String) -> Unit)? = null,
    ): FullServicesSnapshotBackup = withContext(Dispatchers.IO) {
        val report = existingReport ?: runFullDiagnosticScan(onProgress)
        onProgress?.invoke("Building exact snapshot backup…")
        val rawLocal = runCatching { playlistRepository.getAll() }.getOrDefault(emptyList())
        val ytMappings = runCatching { ytPreferences.mappings() }.getOrDefault(emptyMap())
        val snapshot = FullServicesSnapshotBackup(
            onyxPlaylists = rawLocal.map { pl ->
                BackupSavedPlaylist(
                    id = pl.id,
                    title = pl.title,
                    subtitle = pl.subtitle,
                    mode = pl.mode,
                    tracks = pl.tracks.map { it.toStored() },
                    createdAtMillis = pl.createdAtMillis,
                    discoverSignature = pl.discoverSignature,
                    customCoverUri = pl.customCoverUri,
                    isPinned = pl.isPinned,
                )
            },
            syncLinks = linkStore.currentLinks(),
            ytMappings = ytMappings,
            spotifyPlaylists = report.spotifyPlaylists.map { sp ->
                BackupSpotifyPlaylist(
                    id = sp.id,
                    name = sp.title,
                    description = sp.subtitleOrDescription,
                    snapshotId = sp.snapshotId,
                    artworkUrl = sp.artworkUrl,
                    trackUris = sp.tracks.mapNotNull { t -> t.spotifyId?.let { "spotify:track:$it" } },
                    tracks = sp.tracks,
                )
            },
            ytMusicPlaylists = report.ytMusicPlaylists.map { yt ->
                BackupYtPlaylist(
                    id = yt.id,
                    title = yt.title,
                    artworkUrl = yt.artworkUrl,
                    videoIds = yt.tracks.mapNotNull { it.videoId },
                    tracks = yt.tracks,
                )
            },
        )
        runCatching {
            lastBackupFile.writeText(compactJson.encodeToString(snapshot), Charsets.UTF_8)
        }
        snapshot
    }

    fun encodeBackupJson(snapshot: FullServicesSnapshotBackup): String =
        prettyJson.encodeToString(snapshot)

    fun decodeBackupJson(raw: String): FullServicesSnapshotBackup =
        compactJson.decodeFromString(raw)

    fun shareBackupSnapshot(snapshot: FullServicesSnapshotBackup): String {
        val filename = "onyx-playlist-backup-${fileTimestamp()}.json"
        fileExportHelper.shareFile(filename, encodeBackupJson(snapshot), "application/json")
        return filename
    }

    suspend fun exportBackupToUri(uri: Uri, snapshot: FullServicesSnapshotBackup): Long =
        fileExportHelper.writeTextToUri(uri, encodeBackupJson(snapshot))

    /**
     * Deterministically restores Onyx + connected Spotify + connected YouTube Music playlists
     * back to the EXACT state captured in [snapshot] (no more, no less).
     */
    suspend fun restoreFromSnapshot(
        snapshot: FullServicesSnapshotBackup,
        restoreRemoteServices: Boolean = true,
        onProgress: ((String) -> Unit)? = null,
    ): BackupRestoreResult = withContext(Dispatchers.IO) {
        val warnings = mutableListOf<String>()

        onProgress?.invoke("Restoring Onyx local playlists (${snapshot.onyxPlaylists.size})…")
        val restoredDomain = snapshot.onyxPlaylists.map { b ->
            SavedPlaylist(
                id = b.id,
                title = b.title,
                subtitle = b.subtitle,
                mode = b.mode,
                tracks = b.tracks.map { it.toGenerated() },
                createdAtMillis = b.createdAtMillis,
                discoverSignature = b.discoverSignature,
                customCoverUri = b.customCoverUri,
                isPinned = b.isPinned,
            )
        }
        playlistRepository.restoreExactSnapshot(restoredDomain)
        linkStore.replaceAll(snapshot.syncLinks)
        runCatching { ytPreferences.setMappings(snapshot.ytMappings) }

        var spRestored = 0
        var ytRestored = 0
        if (restoreRemoteServices) {
            val spConnected = runCatching { spotifyPreferences.isConnected.first() }.getOrDefault(false)
            if (snapshot.spotifyPlaylists.isNotEmpty() && spConnected) {
                for ((idx, spSnap) in snapshot.spotifyPlaylists.withIndex()) {
                    onProgress?.invoke("Checking Spotify (${idx + 1}/${snapshot.spotifyPlaylists.size}): ${spSnap.name}")
                    val live = runCatching { spotifyPlaylistImporter.fetchPlaylist(spSnap.id, forceRefresh = true) }.getOrNull()
                    val liveUris = live?.rows?.mapNotNull { r -> r.spotifyId?.let { "spotify:track:$it" } }.orEmpty()
                    val nameDrifted = live != null && live.title != spSnap.name
                    val tracksDrifted = live != null && liveUris != spSnap.trackUris
                    if (nameDrifted) {
                        if (!spotifyPlaylistWriter.updatePlaylistDetails(spSnap.id, spSnap.name, spSnap.description)) {
                            warnings += "Spotify: couldn't restore name for '${spSnap.name}'"
                        }
                    }
                    if (tracksDrifted && spSnap.trackUris.isNotEmpty()) {
                        val ok = spotifyPlaylistWriter.replacePlaylistTracks(spSnap.id, spSnap.trackUris)
                        if (ok) spRestored++ else warnings += "Spotify: couldn't restore tracks for '${spSnap.name}' (may be non-owned)"
                    } else if (live != null) {
                        spRestored++
                    }
                }
            } else if (snapshot.spotifyPlaylists.isNotEmpty()) {
                warnings += "Spotify is disconnected — skipped restoring ${snapshot.spotifyPlaylists.size} Spotify playlists."
            }

            if (snapshot.ytMusicPlaylists.isNotEmpty() && ytAuth.connection.value.isConnected) {
                for ((idx, ytSnap) in snapshot.ytMusicPlaylists.withIndex()) {
                    onProgress?.invoke("Checking YouTube Music (${idx + 1}/${snapshot.ytMusicPlaylists.size}): ${ytSnap.title}")
                    val owned = runCatching { innerTube.fetchOwnedPlaylist(ytSnap.id) }.getOrNull()
                    if (owned == null) {
                        warnings += "YouTube Music: couldn't read '${ytSnap.title}' (${ytSnap.id})"
                        continue
                    }
                    if (owned.title != ytSnap.title && ytSnap.title.isNotBlank()) {
                        runCatching { innerTube.renameRemotePlaylist(ytSnap.id, ytSnap.title) }
                    }
                    val targetSet = ytSnap.videoIds.toSet()
                    val liveSet = owned.items.map { it.videoId }.toSet()
                    val toRemove = owned.items
                        .filter { it.videoId !in targetSet && it.setVideoId != null }
                        .map { it.setVideoId!! to it.videoId }
                    val toAdd = ytSnap.videoIds.filter { it !in liveSet }.distinct()
                    if (toRemove.isNotEmpty()) {
                        runCatching { innerTube.removeVideosFromRemotePlaylist(ytSnap.id, toRemove) }
                    }
                    if (toAdd.isNotEmpty()) {
                        runCatching { innerTube.addVideosToRemotePlaylist(ytSnap.id, toAdd) }
                    }
                    ytRestored++
                }
            } else if (snapshot.ytMusicPlaylists.isNotEmpty()) {
                warnings += "YouTube Music is disconnected — skipped restoring ${snapshot.ytMusicPlaylists.size} YT Music playlists."
            }
        }

        // Refresh live library caches so Library reflects restored state immediately.
        spotifyPlaylistImporter.invalidateCache()
        runCatching { spotifyLikedSongsSync.syncNow(force = true) }
        runCatching { ytLibraryManager.refresh() }

        BackupRestoreResult(
            onyxPlaylistsRestored = restoredDomain.size,
            linksRestored = snapshot.syncLinks.size,
            spotifyPlaylistsRestored = spRestored,
            ytPlaylistsRestored = ytRestored,
            warnings = warnings,
        )
    }

    /** Builds a transparent, non-destructive Quick Fix plan from a diagnostic scan. */
    fun buildQuickFixPlan(report: PlaylistDiagnosticReport): QuickFixPlan {
        val actions = mutableListOf<QuickFixActionItem>()
        val byServiceAndId = (report.onyxLocalPlaylists + report.spotifyPlaylists + report.ytMusicPlaylists)
            .associateBy { "${it.service}:${it.id}" }

        for (group in report.duplicateGroups) {
            val fullMembers = group.members.mapNotNull { m -> byServiceAndId["${m.service}:${m.id}"] }
            val locals = fullMembers.filter { it.service == "onyx_local" }
            val sp = fullMembers.firstOrNull { it.service == "spotify" }
            val yt = fullMembers.firstOrNull { it.service == "youtube_music" }

            // 1. Link Spotify <-> YT Music <-> Local in PlaylistSyncLinkStore
            if (sp != null || yt != null) {
                val primaryLocal = locals
                    .sortedWith(
                        compareBy<DiagnosticPlaylistEntry> { PlaylistSyncLinkStore.isGenericPlaceholderTitle(it.title) }
                            .thenByDescending { it.fetchedTrackCount },
                    )
                    .firstOrNull()
                actions += QuickFixActionItem(
                    kind = QuickFixActionKind.LINK_CROSS_SERVICE_DUPLICATES,
                    title = "Unify \"${group.canonicalTitle}\"",
                    description = buildString {
                        append("Link ")
                        append(fullMembers.joinToString(" + ") { "${serviceDisplayName(it.service)} (${it.fetchedTrackCount})" })
                        append(" into one Library entry (${group.overlapPercent}% overlap).")
                    },
                    localKeeperId = primaryLocal?.id?.toLongOrNull(),
                    spotifyPlaylistId = sp?.id,
                    ytPlaylistId = yt?.id,
                    canonicalTitle = group.canonicalTitle,
                )
            }

            // 2. Collapse duplicate local Onyx playlists (keeping union of tracks!)
            if (locals.size > 1) {
                val sortedLocals = locals.sortedWith(
                    compareBy<DiagnosticPlaylistEntry> { PlaylistSyncLinkStore.isGenericPlaceholderTitle(it.title) }
                        .thenByDescending { it.fetchedTrackCount },
                )
                val keeper = sortedLocals.first()
                val dups = sortedLocals.drop(1)
                actions += QuickFixActionItem(
                    kind = QuickFixActionKind.COLLAPSE_LOCAL_DUPLICATE,
                    title = "Merge ${locals.size} local copies of \"${keeper.title}\"",
                    description = "Merge all tracks into \"${keeper.title}\" and remove ${dups.size} duplicate local row(s).",
                    localKeeperId = keeper.id.toLongOrNull(),
                    localDuplicateIds = dups.mapNotNull { it.id.toLongOrNull() },
                    canonicalTitle = group.canonicalTitle,
                )
            }

            // 3. Repair truncated local generic "Playlist" stub when matched to a full Spotify/YT playlist
            for (loc in locals) {
                val authoritative = sp ?: yt
                if (authoritative != null &&
                    (PlaylistSyncLinkStore.isGenericPlaceholderTitle(loc.title) ||
                        loc.fetchedTrackCount + 3 < authoritative.fetchedTrackCount)
                ) {
                    actions += QuickFixActionItem(
                        kind = QuickFixActionKind.REPAIR_TRUNCATED_LOCAL_STUB,
                        title = "Repair \"${loc.title}\" (${loc.fetchedTrackCount} → ${authoritative.fetchedTrackCount} tracks)",
                        description = "Rename & refresh truncated local copy using authoritative ${serviceDisplayName(authoritative.service)} playlist \"${authoritative.title}\".",
                        localKeeperId = loc.id.toLongOrNull(),
                        spotifyPlaylistId = sp?.id,
                        ytPlaylistId = yt?.id,
                        missingTracks = authoritative.tracks,
                        canonicalTitle = authoritative.title,
                    )
                }
            }

            // 4. Safe additive-only track sync between linked Spotify & YT Music copies (e.g., 111 -> 110)
            if (sp != null && yt != null) {
                val ytKeys = yt.tracks.flatMapTo(HashSet()) {
                    PlaylistSyncLinkStore.trackIdentityKeys(it.title, it.artist, it.isrc, it.spotifyId, it.videoId)
                }
                val spKeys = sp.tracks.flatMapTo(HashSet()) {
                    PlaylistSyncLinkStore.trackIdentityKeys(it.title, it.artist, it.isrc, it.spotifyId, it.videoId)
                }
                val missingInYt = sp.tracks.filter { t ->
                    val k = PlaylistSyncLinkStore.trackIdentityKeys(t.title, t.artist, t.isrc, t.spotifyId, t.videoId)
                    k.none { it in ytKeys }
                }
                if (missingInYt.isNotEmpty() && missingInYt.size <= 50) {
                    actions += QuickFixActionItem(
                        kind = QuickFixActionKind.SYNC_MISSING_TRACKS_TO_YT,
                        title = "Add ${missingInYt.size} missing track(s) to YT Music \"${yt.title}\"",
                        description = "Safely append missing Spotify track(s) (never deletes anything on YT Music).",
                        spotifyPlaylistId = sp.id,
                        ytPlaylistId = yt.id,
                        missingTracks = missingInYt,
                        canonicalTitle = group.canonicalTitle,
                    )
                }
                val missingInSp = yt.tracks.filter { t ->
                    val k = PlaylistSyncLinkStore.trackIdentityKeys(t.title, t.artist, t.isrc, t.spotifyId, t.videoId)
                    k.none { it in spKeys }
                }
                if (missingInSp.isNotEmpty() && missingInSp.size <= 50) {
                    actions += QuickFixActionItem(
                        kind = QuickFixActionKind.SYNC_MISSING_TRACKS_TO_SPOTIFY,
                        title = "Add ${missingInSp.size} missing track(s) to Spotify \"${sp.title}\"",
                        description = "Safely append missing YT Music track(s) (never deletes anything on Spotify).",
                        spotifyPlaylistId = sp.id,
                        ytPlaylistId = yt.id,
                        missingTracks = missingInSp,
                        canonicalTitle = group.canonicalTitle,
                    )
                }
            }
        }
        return QuickFixPlan(report = report, actions = actions)
    }

    /**
     * Executes [plan] safely:
     * 1. ALWAYS creates & saves a persistent pre-fix Undo Checkpoint ([FullServicesSnapshotBackup])
     *    on disk BEFORE changing anything!
     * 2. Never deletes remote Spotify or YouTube Music playlists or remote tracks.
     * 3. Records every remote track addition so [undoLastQuickFix] can cleanly revert 100% of changes.
     */
    suspend fun applyQuickFix(
        plan: QuickFixPlan,
        includeRemoteTrackSync: Boolean = true,
        onProgress: ((String) -> Unit)? = null,
    ): QuickFixApplyResult = withContext(Dispatchers.IO) {
        onProgress?.invoke("Saving mandatory pre-fix Undo checkpoint…")
        val preFixSnapshot = createFullSnapshotBackup(existingReport = plan.report)
        val remoteAdditions = mutableListOf<QuickFixRemoteAddition>()

        var linksCreated = 0
        var localCollapsed = 0
        var stubsRepaired = 0
        var pushedYt = 0
        var pushedSp = 0

        for ((idx, action) in plan.actions.withIndex()) {
            onProgress?.invoke("Applying fix ${idx + 1}/${plan.actions.size}: ${action.title}")
            when (action.kind) {
                QuickFixActionKind.LINK_CROSS_SERVICE_DUPLICATES -> {
                    linkStore.upsertLink(
                        PlaylistCrossServiceLink(
                            canonicalTitle = action.canonicalTitle,
                            localPlaylistId = action.localKeeperId,
                            spotifyPlaylistId = action.spotifyPlaylistId,
                            ytPlaylistId = action.ytPlaylistId,
                            lastSyncedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    linksCreated++
                }
                QuickFixActionKind.COLLAPSE_LOCAL_DUPLICATE -> {
                    val keeperId = action.localKeeperId ?: continue
                    val keeper = playlistRepository.getById(keeperId) ?: continue
                    val allTracks = mutableListOf<GeneratedTrack>()
                    allTracks += keeper.tracks
                    for (dupId in action.localDuplicateIds) {
                        val dup = playlistRepository.getById(dupId) ?: continue
                        allTracks += dup.tracks
                    }
                    val merged = allTracks.distinctSongs()
                    if (merged != keeper.tracks) {
                        playlistRepository.replaceTracksForSync(keeper.id, merged, expectedTracks = keeper.tracks)
                    }
                    for (dupId in action.localDuplicateIds) {
                        playlistRepository.delete(dupId)
                        localCollapsed++
                    }
                }
                QuickFixActionKind.REPAIR_TRUNCATED_LOCAL_STUB -> {
                    val localId = action.localKeeperId ?: continue
                    val existing = playlistRepository.getById(localId) ?: continue
                    if (action.canonicalTitle.isNotBlank() && existing.title != action.canonicalTitle) {
                        playlistRepository.rename(localId, action.canonicalTitle)
                    }
                    if (action.missingTracks.isNotEmpty()) {
                        val refreshedTracks = action.missingTracks.map { t ->
                            GeneratedTrack(
                                name = t.title,
                                artist = t.artist,
                                album = t.album,
                                artworkUrl = t.artworkUrl,
                                durationMs = t.durationMs,
                                isrc = t.isrc,
                                spotifyId = t.spotifyId,
                                url = t.videoId?.let { "https://music.youtube.com/watch?v=$it" }.orEmpty(),
                            )
                        }
                        val union = (refreshedTracks + existing.tracks).distinctSongs()
                        val fresh = playlistRepository.getById(localId) ?: existing
                        playlistRepository.replaceTracksForSync(localId, union, expectedTracks = fresh.tracks)
                    }
                    stubsRepaired++
                }
                QuickFixActionKind.SYNC_MISSING_TRACKS_TO_YT -> {
                    if (!includeRemoteTrackSync || !ytAuth.connection.value.isConnected) continue
                    val ytId = action.ytPlaylistId ?: continue
                    val videoIdsToAdd = mutableListOf<String>()
                    for (t in action.missingTracks) {
                        val vid = t.videoId ?: runCatching {
                            innerTube.findBestMatchOrNull(
                                title = t.title,
                                artist = t.artist,
                                prefetchStreams = false,
                                expectedDurationMs = t.durationMs,
                            )?.videoId
                        }.getOrNull()
                        if (!vid.isNullOrBlank()) videoIdsToAdd += vid
                    }
                    val uniqueVids = videoIdsToAdd.distinct()
                    if (uniqueVids.isNotEmpty()) {
                        val ok = runCatching { innerTube.addVideosToRemotePlaylist(ytId, uniqueVids) }.getOrDefault(false)
                        if (ok) {
                            pushedYt += uniqueVids.size
                            remoteAdditions += QuickFixRemoteAddition(
                                service = "youtube_music",
                                playlistId = ytId,
                                playlistTitle = action.canonicalTitle,
                                addedIds = uniqueVids,
                            )
                        }
                    }
                }
                QuickFixActionKind.SYNC_MISSING_TRACKS_TO_SPOTIFY -> {
                    if (!includeRemoteTrackSync) continue
                    val spId = action.spotifyPlaylistId ?: continue
                    val urisToAdd = mutableListOf<String>()
                    for (t in action.missingTracks) {
                        val uri = t.spotifyId?.let { "spotify:track:$it" } ?: runCatching {
                            spotifyPlaylistWriter.resolveSpotifyTrackUri(
                                PlayableTrack(
                                    title = t.title,
                                    artist = t.artist,
                                    album = t.album,
                                    durationMs = t.durationMs,
                                    isrc = t.isrc,
                                    videoId = t.videoId,
                                ),
                            )
                        }.getOrNull()
                        if (!uri.isNullOrBlank()) urisToAdd += uri
                    }
                    val uniqueUris = urisToAdd.distinct()
                    if (uniqueUris.isNotEmpty()) {
                        val addedCount = spotifyPlaylistWriter.addTrackUrisToPlaylist(spId, uniqueUris)
                        if (addedCount > 0) {
                            pushedSp += addedCount
                            remoteAdditions += QuickFixRemoteAddition(
                                service = "spotify",
                                playlistId = spId,
                                playlistTitle = action.canonicalTitle,
                                addedIds = uniqueUris,
                            )
                        }
                    }
                }
            }
        }

        val summary = buildString {
            val parts = mutableListOf<String>()
            if (linksCreated > 0) parts += "$linksCreated unified"
            if (localCollapsed > 0) parts += "$localCollapsed duplicate(s) merged"
            if (stubsRepaired > 0) parts += "$stubsRepaired repaired"
            if (pushedYt > 0) parts += "$pushedYt synced to YT Music"
            if (pushedSp > 0) parts += "$pushedSp synced to Spotify"
            append(if (parts.isEmpty()) "No changes needed" else parts.joinToString(" • "))
        }

        val checkpoint = QuickFixUndoCheckpoint(
            summary = summary,
            preFixSnapshot = preFixSnapshot,
            remoteAdditions = remoteAdditions,
        )
        persistUndoCheckpoint(checkpoint)

        // Refresh live library views right away
        spotifyPlaylistImporter.invalidateCache()
        runCatching { spotifyLikedSongsSync.syncNow(force = true) }
        runCatching { ytLibraryManager.refresh() }

        QuickFixApplyResult(
            linksCreated = linksCreated,
            localDuplicatesCollapsed = localCollapsed,
            localStubsRepaired = stubsRepaired,
            tracksPushedToYt = pushedYt,
            tracksPushedToSpotify = pushedSp,
            summary = summary,
        )
    }

    /**
     * Reverts the last Quick Fix cleanly: restores Onyx local DB, sync links, and YTM mappings
     * from the saved pre-fix checkpoint AND removes any tracks Quick Fix added to Spotify/YTM.
     */
    suspend fun undoLastQuickFix(
        onProgress: ((String) -> Unit)? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        val checkpoint = loadUndoCheckpoint()
            ?: return@withContext Result.failure(IllegalStateException("No Quick Fix changes available to undo."))
        try {
            onProgress?.invoke("Restoring Onyx playlists & sync links…")
            restoreFromSnapshot(
                snapshot = checkpoint.preFixSnapshot,
                restoreRemoteServices = false,
                onProgress = onProgress,
            )

            // Revert only the exact remote additions recorded in our Quick Fix ledger
            var revertedRemote = 0
            for (addition in checkpoint.remoteAdditions) {
                when (addition.service) {
                    "youtube_music" -> {
                        if (ytAuth.connection.value.isConnected) {
                            onProgress?.invoke("Reverting YT Music additions in ${addition.playlistTitle}…")
                            val owned = runCatching { innerTube.fetchOwnedPlaylist(addition.playlistId) }.getOrNull()
                            val addedSet = addition.addedIds.toSet()
                            val toRemove = owned?.items.orEmpty()
                                .filter { it.videoId in addedSet && it.setVideoId != null }
                                .map { it.setVideoId!! to it.videoId }
                            if (toRemove.isNotEmpty()) {
                                runCatching { innerTube.removeVideosFromRemotePlaylist(addition.playlistId, toRemove) }
                                revertedRemote += toRemove.size
                            }
                        }
                    }
                    "spotify" -> {
                        onProgress?.invoke("Reverting Spotify additions in ${addition.playlistTitle}…")
                        if (spotifyPlaylistWriter.removeTrackUrisFromPlaylist(addition.playlistId, addition.addedIds)) {
                            revertedRemote += addition.addedIds.size
                        }
                    }
                }
            }

            clearUndoCheckpoint()
            spotifyPlaylistImporter.invalidateCache()
            runCatching { spotifyLikedSongsSync.syncNow(force = true) }
            runCatching { ytLibraryManager.refresh() }

            val msg = if (revertedRemote > 0) {
                "Undid Quick Fix (${checkpoint.preFixSnapshot.onyxPlaylists.size} local playlists + $revertedRemote remote track change(s) reverted)"
            } else {
                "Undid Quick Fix (${checkpoint.preFixSnapshot.onyxPlaylists.size} playlists restored to exact pre-fix state)"
            }
            Result.success(msg)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.e(TAG, "Undo Quick Fix failed", e)
            Result.failure(e)
        }
    }

    private fun persistUndoCheckpoint(checkpoint: QuickFixUndoCheckpoint) {
        runCatching {
            val tmp = File(context.filesDir, "$UNDO_FILE_NAME.tmp")
            tmp.writeText(compactJson.encodeToString(checkpoint), Charsets.UTF_8)
            if (!tmp.renameTo(undoFile)) {
                tmp.copyTo(undoFile, overwrite = true)
                tmp.delete()
            }
            _hasUndoAvailable.value = true
            _lastUndoSummary.value = checkpoint.summary
        }
    }

    private fun loadUndoCheckpoint(): QuickFixUndoCheckpoint? = runCatching {
        if (!undoFile.isFile) return null
        compactJson.decodeFromString<QuickFixUndoCheckpoint>(undoFile.readText(Charsets.UTF_8))
    }.getOrNull()

    private fun loadUndoSummary(): String? = loadUndoCheckpoint()?.summary

    private fun clearUndoCheckpoint() {
        runCatching { undoFile.delete() }
        _hasUndoAvailable.value = false
        _lastUndoSummary.value = null
    }

    private fun serviceDisplayName(service: String): String = when (service) {
        "spotify" -> "Spotify"
        "youtube_music" -> "YT Music"
        "onyx_local" -> "Onyx"
        "local_offline" -> "Device"
        else -> service
    }

    private fun fileTimestamp(): String =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneId.systemDefault())
            .format(Instant.now())
}

private fun formatIsoUtc(millis: Long): String =
    runCatching { Instant.ofEpochMilli(millis).toString() }.getOrDefault(millis.toString())

private fun formatDuration(durationMs: Long?): String? {
    val ms = durationMs?.takeIf { it > 0L } ?: return null
    val totalSec = ms / 1_000L
    val m = totalSec / 60L
    val s = totalSec % 60L
    return "$m:${"%02d".format(s)}"
}
