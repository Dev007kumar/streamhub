package com.example.downloader.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {

    @Query("SELECT * FROM downloads ORDER BY created_at_ms DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads ORDER BY created_at_ms DESC")
    suspend fun getAll(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE url = :url AND status != 'CANCELED' LIMIT 1")
    suspend fun findByUrl(url: String): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE status IN ('QUEUED', 'SCHEDULED') ORDER BY created_at_ms ASC")
    suspend fun getPendingQueue(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE status IN ('DOWNLOADING', 'PROBING', 'MERGING')")
    suspend fun getInterruptedActive(): List<DownloadEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: DownloadEntity): Long

    @Update
    suspend fun update(entity: DownloadEntity)

    @Query(
        "UPDATE downloads SET status = :status, error_message = :errorMessage, updated_at_ms = :updatedAtMs WHERE id = :id"
    )
    suspend fun updateStatus(
        id: Long,
        status: String,
        errorMessage: String? = null,
        updatedAtMs: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE downloads SET
            downloaded_bytes = :downloadedBytes,
            total_bytes = :totalBytes,
            avg_speed_bps = :avgSpeedBps,
            peak_speed_bps = :peakSpeedBps,
            completed_segments = :completedSegments,
            total_segments = :totalSegments,
            updated_at_ms = :updatedAtMs
        WHERE id = :id
        """
    )
    suspend fun updateProgress(
        id: Long,
        downloadedBytes: Long,
        totalBytes: Long,
        avgSpeedBps: Long,
        peakSpeedBps: Long,
        completedSegments: Int,
        totalSegments: Int,
        updatedAtMs: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE downloads SET
            final_url = :finalUrl,
            file_name = :fileName,
            file_path = :filePath,
            directory_path = :directoryPath,
            mime_type = :mimeType,
            category = :category,
            total_bytes = :totalBytes,
            supports_ranges = :supportsRanges,
            e_tag = :eTag,
            last_modified_header = :lastModifiedHeader,
            updated_at_ms = :updatedAtMs
        WHERE id = :id
        """
    )
    suspend fun updateMetadata(
        id: Long,
        finalUrl: String,
        fileName: String,
        filePath: String,
        directoryPath: String,
        mimeType: String?,
        category: String,
        totalBytes: Long,
        supportsRanges: Boolean,
        eTag: String?,
        lastModifiedHeader: String?,
        updatedAtMs: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE downloads SET
            status = 'COMPLETED',
            downloaded_bytes = :finalBytes,
            total_bytes = :finalBytes,
            file_path = :filePath,
            file_name = :fileName,
            actual_sha256 = :actualSha256,
            sha256_verified = :sha256Verified,
            error_message = NULL,
            completed_at_ms = :completedAtMs,
            updated_at_ms = :completedAtMs
        WHERE id = :id
        """
    )
    suspend fun markCompleted(
        id: Long,
        finalBytes: Long,
        filePath: String,
        fileName: String,
        actualSha256: String?,
        sha256Verified: Boolean?,
        completedAtMs: Long = System.currentTimeMillis()
    )

    @Query(
        "UPDATE downloads SET actual_sha256 = :sha256, sha256_verified = :verified, updated_at_ms = :updatedAtMs WHERE id = :id"
    )
    suspend fun updateIntegrity(
        id: Long,
        sha256: String?,
        verified: Boolean?,
        updatedAtMs: Long = System.currentTimeMillis()
    )

    @Query("DELETE FROM downloads WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM downloads WHERE status IN ('COMPLETED', 'FAILED', 'CANCELED')")
    suspend fun clearHistory()

    // Chunk persistence
    @Query("SELECT * FROM download_chunks WHERE download_id = :downloadId ORDER BY chunk_index ASC")
    suspend fun getChunksForDownload(downloadId: Long): List<DownloadChunkEntity>

    @Query("SELECT * FROM download_chunks")
    fun observeAllChunks(): Flow<List<DownloadChunkEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunks(chunks: List<DownloadChunkEntity>)

    @Query(
        "UPDATE download_chunks SET downloaded_bytes = :downloadedBytes, completed = :completed WHERE download_id = :downloadId AND chunk_index = :chunkIndex"
    )
    suspend fun updateChunkProgress(
        downloadId: Long,
        chunkIndex: Int,
        downloadedBytes: Long,
        completed: Boolean
    )

    @Query("DELETE FROM download_chunks WHERE download_id = :downloadId")
    suspend fun deleteChunksForDownload(downloadId: Long)

    // Detected video collection persistence
    @Query("SELECT * FROM detected_videos ORDER BY detected_at_ms DESC LIMIT 200")
    suspend fun getAllDetectedVideos(): List<DetectedVideoEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDetectedVideo(entity: DetectedVideoEntity)

    @Query("DELETE FROM detected_videos WHERE group_key = :groupKey")
    suspend fun deleteDetectedByGroupKey(groupKey: String)

    @Query("DELETE FROM detected_videos WHERE page_url = :pageUrl")
    suspend fun deleteDetectedForPage(pageUrl: String)

    @Query("DELETE FROM detected_videos")
    suspend fun clearAllDetectedVideos()
}

@Database(
    entities = [DownloadEntity::class, DownloadChunkEntity::class, DetectedVideoEntity::class],
    version = 2,
    exportSchema = false
)
abstract class DownloadDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao

    companion object {
        private const val DB_NAME = "sitehub_downloads.db"

        private val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `detected_videos` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `group_key` TEXT NOT NULL,
                        `page_url` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `thumbnail_url` TEXT,
                        `duration_ms` INTEGER NOT NULL,
                        `availability` TEXT NOT NULL,
                        `drm_reason` TEXT,
                        `variants_json` TEXT NOT NULL,
                        `source_kind` TEXT NOT NULL,
                        `detected_at_ms` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_detected_videos_group_key` ON `detected_videos` (`group_key`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_detected_videos_page_url` ON `detected_videos` (`page_url`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_detected_videos_detected_at_ms` ON `detected_videos` (`detected_at_ms`)")
            }
        }

        @Volatile
        private var INSTANCE: DownloadDatabase? = null

        fun getInstance(context: Context): DownloadDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    DownloadDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
