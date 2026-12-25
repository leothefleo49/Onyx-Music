package com.lastwave.app.data.local.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Lightweight projection used to derive "all songs downloaded" highlights without loading lyrics blobs. */
data class DownloadedTrackIdentity(
    val trackKey: String,
    val title: String,
    val artist: String,
)

/** Identity + on-disk references, so "all downloaded" highlights can verify the file still exists. */
data class DownloadedTrackFileIdentity(
    val trackKey: String,
    val title: String,
    val artist: String,
    val filePath: String,
    val mediaStoreUri: String?,
)

@Dao
interface DownloadedTrackDao {

    @Query("SELECT * FROM downloaded_tracks ORDER BY downloadedAtMillis DESC")
    fun getAll(): Flow<List<DownloadedTrackEntity>>

    @Query("SELECT trackKey, title, artist FROM downloaded_tracks")
    fun getAllIdentities(): Flow<List<DownloadedTrackIdentity>>

    @Query("SELECT trackKey, title, artist, filePath, mediaStoreUri FROM downloaded_tracks")
    fun getAllFileIdentities(): Flow<List<DownloadedTrackFileIdentity>>

    @Query("SELECT * FROM downloaded_tracks ORDER BY downloadedAtMillis DESC")
    suspend fun getAllList(): List<DownloadedTrackEntity>

    @Query("SELECT * FROM downloaded_tracks WHERE hasLyrics = 1")
    suspend fun getTracksWithLyrics(): List<DownloadedTrackEntity>

    @Query("SELECT * FROM downloaded_tracks WHERE LOWER(title) = LOWER(:title) AND LOWER(artist) = LOWER(:artist) LIMIT 1")
    suspend fun findByTitleAndArtist(title: String, artist: String): DownloadedTrackEntity?

    @Query("SELECT * FROM downloaded_tracks WHERE trackKey = :trackKey LIMIT 1")
    suspend fun findByTrackKey(trackKey: String): DownloadedTrackEntity?

    @Query("SELECT * FROM downloaded_tracks WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): DownloadedTrackEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(track: DownloadedTrackEntity): Long

    @Query("DELETE FROM downloaded_tracks WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Delete
    suspend fun delete(track: DownloadedTrackEntity)

    @Query("DELETE FROM downloaded_tracks")
    suspend fun clearAll()

    @Query("SELECT trackKey FROM downloaded_tracks")
    suspend fun getAllTrackKeys(): List<String>

    @Query("SELECT COUNT(*) FROM downloaded_tracks")
    fun count(): Flow<Int>

    @Query("SELECT SUM(fileSizeBytes) FROM downloaded_tracks")
    fun totalBytes(): Flow<Long?>
}
