package com.example.drivesyncfix

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object QueueStatus {
    const val PENDING = "pending"
    const val RETRY = "retry"
    const val UPLOADING = "uploading"
    const val COMPLETED = "completed"
    const val FAILED = "failed"
    const val PAUSED_SOURCE_REMOVED = "paused_source_removed"
    const val SUPPRESSED_DUPLICATE = "suppressed_duplicate"

    val ACTIVE_SET = setOf(PENDING, RETRY, UPLOADING)
    val CLAIMABLE_SET = setOf(PENDING, RETRY)
}

@Entity(
    tableName = "automatic_upload_queue",
    indices = [
        Index(value = ["sourceFolder", "sourcePath"]),
        Index(value = ["status"]),
        Index(value = ["logicalSourceKey"]),
        Index(value = ["backupIdentityHash"])
    ]
)
data class AutomaticUploadQueueEntry(
    @PrimaryKey val identityKey: String,
    val sourceFolder: String,
    val sourceUri: String?,
    val sourcePath: String?,
    val fileName: String,
    val mimeType: String,
    val size: Long,
    val lastModified: Long,
    val targetFolderId: String,
    val status: String,
    val retryCount: Int = 0,
    val errorDetails: String? = null,
    val createdAt: Long,
    val completedAt: Long? = null,
    val logicalSourceKey: String = "",
    val contentHash: String? = null,
    val driveFileId: String? = null,
    val backupIdentityHash: String? = null,
    val revisionKey: String? = null,
    val uploadSessionUri: String? = null,
    val claimToken: String? = null,
    val claimedAt: Long? = null,
    val lastAttemptAt: Long? = null,
    val suppressedIntoKey: String? = null
)

@Dao
interface AutomaticUploadQueueDao {
    @Query("SELECT * FROM automatic_upload_queue WHERE identityKey = :identityKey LIMIT 1")
    fun findByIdentity(identityKey: String): AutomaticUploadQueueEntry?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(entry: AutomaticUploadQueueEntry): Long

    @Update
    fun update(entry: AutomaticUploadQueueEntry)

    @Query("SELECT * FROM automatic_upload_queue WHERE status IN ('pending','retry','uploading') ORDER BY createdAt ASC")
    fun getPending(): List<AutomaticUploadQueueEntry>

    @Query("SELECT * FROM automatic_upload_queue WHERE status IN ('pending','retry') ORDER BY createdAt ASC")
    fun getClaimable(): List<AutomaticUploadQueueEntry>

    @Query("SELECT * FROM automatic_upload_queue WHERE status = 'retry' ORDER BY lastAttemptAt ASC, createdAt ASC")
    fun getRetryEntries(): List<AutomaticUploadQueueEntry>

    @Query("SELECT * FROM automatic_upload_queue WHERE status = 'paused_source_removed'")
    fun getPausedRemoved(): List<AutomaticUploadQueueEntry>

    @Query("SELECT * FROM automatic_upload_queue WHERE logicalSourceKey = :logicalSourceKey ORDER BY createdAt ASC")
    fun findByLogicalSource(logicalSourceKey: String): List<AutomaticUploadQueueEntry>

    @Query(
        "SELECT * FROM automatic_upload_queue " +
            "WHERE logicalSourceKey = :logicalSourceKey AND status IN ('pending','retry','uploading') " +
            "ORDER BY createdAt ASC"
    )
    fun findActiveByLogicalSource(logicalSourceKey: String): List<AutomaticUploadQueueEntry>

    @Query(
        "SELECT * FROM automatic_upload_queue " +
            "WHERE logicalSourceKey = :logicalSourceKey AND status = 'completed' " +
            "ORDER BY completedAt DESC"
    )
    fun findCompletedByLogicalSource(logicalSourceKey: String): List<AutomaticUploadQueueEntry>

    /**
     * Atomically claims a single queue entry for exclusive upload by [claimToken].
     * Returns 1 if this worker won the claim, 0 if another worker claimed or changed it first.
     */
    @Query(
        "UPDATE automatic_upload_queue " +
            "SET status = 'uploading', claimToken = :claimToken, claimedAt = :now, lastAttemptAt = :now " +
            "WHERE identityKey = :identityKey AND status IN ('pending', 'retry')"
    )
    fun claimEntryAtomic(identityKey: String, claimToken: String, now: Long): Int

    /**
     * Recovers stale CLAIMED/UPLOADING rows left behind after process death.
     * Moves them to 'retry' (never deletes them) so the next run reconciles Drive before uploading.
     */
    @Query(
        "UPDATE automatic_upload_queue " +
            "SET status = 'retry', claimToken = NULL, claimedAt = NULL, " +
            "errorDetails = COALESCE(errorDetails, 'Recovered interrupted upload; will check Drive before retry') " +
            "WHERE status = 'uploading' AND (claimedAt IS NULL OR claimedAt < :staleBeforeMs)"
    )
    fun recoverStaleClaims(staleBeforeMs: Long): Int

    /**
     * Kept for backward compatibility; moves interrupted uploading rows to 'retry'
     * so Drive reconciliation runs before another upload attempt.
     */
    @Query("UPDATE automatic_upload_queue SET status = 'retry', claimToken = NULL, claimedAt = NULL WHERE status = 'uploading'")
    fun resetInterruptedUploads()

    @Query(
        "UPDATE automatic_upload_queue " +
            "SET status = 'completed', driveFileId = :driveFileId, contentHash = COALESCE(:contentHash, contentHash), " +
            "errorDetails = NULL, completedAt = :now, claimToken = NULL, claimedAt = NULL, uploadSessionUri = NULL " +
            "WHERE identityKey = :identityKey"
    )
    fun markCompleted(identityKey: String, driveFileId: String?, contentHash: String?, now: Long)

    @Query(
        "UPDATE automatic_upload_queue " +
            "SET uploadSessionUri = :sessionUri " +
            "WHERE identityKey = :identityKey"
    )
    fun updateUploadSessionUri(identityKey: String, sessionUri: String?)

    @Query(
        "UPDATE automatic_upload_queue " +
            "SET contentHash = :contentHash, revisionKey = :revisionKey " +
            "WHERE identityKey = :identityKey"
    )
    fun updateContentHash(identityKey: String, contentHash: String, revisionKey: String)

    @Query(
        "UPDATE automatic_upload_queue " +
            "SET status = 'paused_source_removed', errorDetails = :reason, claimToken = NULL, claimedAt = NULL " +
            "WHERE identityKey = :identityKey AND status IN ('pending', 'retry', 'uploading')"
    )
    fun pauseEntry(identityKey: String, reason: String)

    @Query(
        "UPDATE automatic_upload_queue " +
            "SET status = 'suppressed_duplicate', suppressedIntoKey = :keptKey, errorDetails = :reason, " +
            "claimToken = NULL, claimedAt = NULL " +
            "WHERE identityKey = :duplicateKey AND status != 'completed'"
    )
    fun suppressDuplicate(duplicateKey: String, keptKey: String, reason: String)

    @Query(
        "SELECT * FROM automatic_upload_queue " +
            "WHERE status = 'uploading' AND claimedAt IS NOT NULL AND claimedAt >= :activeSinceMs " +
            "ORDER BY claimedAt DESC LIMIT 1"
    )
    fun getActivelyUploading(activeSinceMs: Long): AutomaticUploadQueueEntry?

    @Query("SELECT * FROM automatic_upload_queue WHERE status = 'uploading' ORDER BY createdAt LIMIT 1")
    fun getUploading(): AutomaticUploadQueueEntry?

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status = 'uploading' AND claimedAt IS NOT NULL AND claimedAt >= :activeSinceMs")
    fun activeUploadingCount(activeSinceMs: Long): Int

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status IN ('pending','retry','uploading')")
    fun pendingCount(): Int

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status = 'retry'")
    fun retryCount(): Int

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status = 'completed'")
    fun completedCount(): Int

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status = 'failed'")
    fun failedCount(): Int

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status = 'paused_source_removed'")
    fun pausedRemovedCount(): Int

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status = 'suppressed_duplicate'")
    fun suppressedDuplicateCount(): Int

    @Query(
        "SELECT * FROM automatic_upload_queue " +
            "WHERE status IN ('failed', 'retry') AND errorDetails IS NOT NULL AND errorDetails != '' " +
            "ORDER BY COALESCE(lastAttemptAt, completedAt, createdAt) DESC LIMIT 1"
    )
    fun lastErrorEntry(): AutomaticUploadQueueEntry?

    @Query("SELECT * FROM automatic_upload_queue")
    fun getAll(): List<AutomaticUploadQueueEntry>

    /**
     * Returns only rows that actually need consolidation (active rows or legacy rows
     * missing logicalSourceKey/backupIdentityHash/revisionKey), avoiding scanning
     * thousands of untouched `paused_source_removed` historical rows on every trigger.
     */
    @Query(
        "SELECT * FROM automatic_upload_queue " +
            "WHERE status IN ('pending','retry','uploading') " +
            "OR logicalSourceKey = '' OR backupIdentityHash IS NULL OR revisionKey IS NULL"
    )
    fun getRowsNeedingConsolidation(): List<AutomaticUploadQueueEntry>

    @Query("SELECT * FROM automatic_upload_queue WHERE status = 'completed' ORDER BY completedAt DESC LIMIT 1")
    fun lastFinished(): AutomaticUploadQueueEntry?

    @Query("SELECT * FROM automatic_upload_queue WHERE status IN ('pending', 'retry', 'uploading', 'completed', 'failed') ORDER BY createdAt DESC")
    fun getAllActive(): List<AutomaticUploadQueueEntry>
}

@Entity(tableName = "synced_files", primaryKeys = ["localPath"])
data class SyncedFile(
    val localPath: String,
    val driveFileId: String,
    val driveFolderId: String,
    val size: Long,
    val lastModified: Long,
    val syncedAt: Long
)

@Dao
interface SyncedFileDao {
    @Query("SELECT * FROM synced_files WHERE localPath = :path LIMIT 1")
    fun findByPath(path: String): SyncedFile?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(record: SyncedFile)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertAll(records: List<SyncedFile>)

    @Query("SELECT * FROM synced_files")
    fun getAll(): List<SyncedFile>

    @Query("DELETE FROM synced_files WHERE localPath = :path")
    fun delete(path: String)
}

/** One "sync this device folder into this Drive folder" mapping, like the folder pairs in the old app. */
@Entity(tableName = "sync_pairs")
data class SyncPair(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val localPath: String,
    val localDisplayName: String,
    val driveFolderId: String,
    val driveFolderName: String
)

@Dao
interface SyncPairDao {
    @Query("SELECT * FROM sync_pairs ORDER BY id")
    fun getAll(): List<SyncPair>

    @Insert
    fun insert(pair: SyncPair): Long

    @Query("DELETE FROM sync_pairs WHERE id = :id")
    fun delete(id: Long)
}

@Entity(
    tableName = "folder_baseline_entries",
    indices = [
        Index(value = ["folderId"]),
        Index(value = ["logicalSourceKey"])
    ]
)
data class FolderBaselineEntry(
    @PrimaryKey val entryKey: String,
    val folderId: String,
    val logicalSourceKey: String,
    val size: Long,
    val lastModified: Long,
    val baselinedAt: Long
)

@Dao
interface FolderBaselineDao {
    @Query("SELECT * FROM folder_baseline_entries WHERE entryKey = :entryKey LIMIT 1")
    fun find(entryKey: String): FolderBaselineEntry?

    @Query(
        "SELECT * FROM folder_baseline_entries " +
            "WHERE folderId = :folderId AND logicalSourceKey = :logicalSourceKey LIMIT 1"
    )
    fun findByFolderAndSource(folderId: String, logicalSourceKey: String): FolderBaselineEntry?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(entry: FolderBaselineEntry): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAll(entries: List<FolderBaselineEntry>): List<Long>

    @Query("SELECT COUNT(*) FROM folder_baseline_entries WHERE folderId = :folderId")
    fun countForFolder(folderId: String): Int

    @Query("SELECT COUNT(DISTINCT folderId) FROM folder_baseline_entries")
    fun distinctFolderCount(): Int
}

@Database(
    entities = [
        SyncedFile::class,
        SyncPair::class,
        SyncLog::class,
        AutomaticUploadQueueEntry::class,
        FolderBaselineEntry::class
    ],
    version = 7,
    exportSchema = false
)
abstract class SyncDatabase : RoomDatabase() {
    abstract fun syncedFileDao(): SyncedFileDao
    abstract fun syncPairDao(): SyncPairDao
    abstract fun syncLogDao(): SyncLogDao
    abstract fun automaticUploadQueueDao(): AutomaticUploadQueueDao
    abstract fun folderBaselineDao(): FolderBaselineDao

    companion object {
        @Volatile private var INSTANCE: SyncDatabase? = null

        /**
         * v4 -> v5: Added automatic_upload_queue table (exact match to Phase 6 baseline commit).
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `automatic_upload_queue` (" +
                        "`identityKey` TEXT NOT NULL, `sourceFolder` TEXT NOT NULL, `sourceUri` TEXT, `sourcePath` TEXT, " +
                        "`fileName` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `size` INTEGER NOT NULL, `lastModified` INTEGER NOT NULL, " +
                        "`targetFolderId` TEXT NOT NULL, `status` TEXT NOT NULL, `retryCount` INTEGER NOT NULL, `errorDetails` TEXT, " +
                        "`createdAt` INTEGER NOT NULL, `completedAt` INTEGER, PRIMARY KEY(`identityKey`))"
                )
            }
        }

        /**
         * v5 -> v6: Non-destructive additive migration adding logical identity, revision hash,
         * Drive file ID, resumable session URI, atomic claim fields, duplicate suppression link,
         * and query indices. NEVER deletes any queue rows or completed history.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                addColumnIfMissing(database, "automatic_upload_queue", "logicalSourceKey", "TEXT NOT NULL DEFAULT ''")
                addColumnIfMissing(database, "automatic_upload_queue", "contentHash", "TEXT")
                addColumnIfMissing(database, "automatic_upload_queue", "driveFileId", "TEXT")
                addColumnIfMissing(database, "automatic_upload_queue", "backupIdentityHash", "TEXT")
                addColumnIfMissing(database, "automatic_upload_queue", "revisionKey", "TEXT")
                addColumnIfMissing(database, "automatic_upload_queue", "uploadSessionUri", "TEXT")
                addColumnIfMissing(database, "automatic_upload_queue", "claimToken", "TEXT")
                addColumnIfMissing(database, "automatic_upload_queue", "claimedAt", "INTEGER")
                addColumnIfMissing(database, "automatic_upload_queue", "lastAttemptAt", "INTEGER")
                addColumnIfMissing(database, "automatic_upload_queue", "suppressedIntoKey", "TEXT")

                database.execSQL("CREATE INDEX IF NOT EXISTS `index_automatic_upload_queue_sourceFolder_sourcePath` ON `automatic_upload_queue` (`sourceFolder`, `sourcePath`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_automatic_upload_queue_status` ON `automatic_upload_queue` (`status`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_automatic_upload_queue_logicalSourceKey` ON `automatic_upload_queue` (`logicalSourceKey`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_automatic_upload_queue_backupIdentityHash` ON `automatic_upload_queue` (`backupIdentityHash`)")
            }
        }

        /**
         * v6 -> v7: Non-destructive additive migration creating `folder_baseline_entries`
         * for New Files Only baseline tracking. NEVER deletes or modifies existing queue rows.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `folder_baseline_entries` (" +
                        "`entryKey` TEXT NOT NULL, " +
                        "`folderId` TEXT NOT NULL, " +
                        "`logicalSourceKey` TEXT NOT NULL, " +
                        "`size` INTEGER NOT NULL, " +
                        "`lastModified` INTEGER NOT NULL, " +
                        "`baselinedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`entryKey`))"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_folder_baseline_entries_folderId` " +
                        "ON `folder_baseline_entries` (`folderId`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_folder_baseline_entries_logicalSourceKey` " +
                        "ON `folder_baseline_entries` (`logicalSourceKey`)"
                )
            }
        }

        private fun addColumnIfMissing(
            database: SupportSQLiteDatabase,
            table: String,
            column: String,
            definition: String
        ) {
            val existing = mutableSetOf<String>()
            database.query("PRAGMA table_info(`$table`)").use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIdx >= 0) existing.add(cursor.getString(nameIdx))
                }
            }
            if (column !in existing) {
                database.execSQL("ALTER TABLE `$table` ADD COLUMN `$column` $definition")
            }
        }

        fun getInstance(context: Context): SyncDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SyncDatabase::class.java,
                    "drivesyncfix.db"
                )
                    .addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                    .build().also { INSTANCE = it }
            }
    }
}
