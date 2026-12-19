package com.example.drivesyncfix

import androidx.room.*

@Entity(tableName = "automatic_upload_queue")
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
    val completedAt: Long? = null
)

@Dao
interface AutomaticUploadQueueDao {
    @Query("SELECT * FROM automatic_upload_queue WHERE identityKey = :identityKey LIMIT 1")
    fun findByIdentity(identityKey: String): AutomaticUploadQueueEntry?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(entry: AutomaticUploadQueueEntry): Long

    @Update
    fun update(entry: AutomaticUploadQueueEntry)

    @Query("SELECT * FROM automatic_upload_queue WHERE status IN ('pending','retry','uploading') ORDER BY createdAt")
    fun getPending(): List<AutomaticUploadQueueEntry>

    @Query("UPDATE automatic_upload_queue SET status = 'pending' WHERE status = 'uploading'")
    fun resetInterruptedUploads()

    @Query("SELECT * FROM automatic_upload_queue WHERE status = 'uploading' ORDER BY createdAt LIMIT 1")
    fun getUploading(): AutomaticUploadQueueEntry?

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status IN ('pending','retry','uploading')")
    fun pendingCount(): Int

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status = 'completed'")
    fun completedCount(): Int

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status = 'failed'")
    fun failedCount(): Int

    @Query("SELECT COUNT(*) FROM automatic_upload_queue WHERE status = 'paused_source_removed'")
    fun pausedRemovedCount(): Int

    @Query("SELECT * FROM automatic_upload_queue")
    fun getAll(): List<AutomaticUploadQueueEntry>

    @Query("SELECT * FROM automatic_upload_queue ORDER BY completedAt DESC LIMIT 1")
    fun lastFinished(): AutomaticUploadQueueEntry?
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

@Database(
    entities = [SyncedFile::class, SyncPair::class, SyncLog::class, AutomaticUploadQueueEntry::class],
    version = 5,
    exportSchema = false
)
abstract class SyncDatabase : RoomDatabase() {
    abstract fun syncedFileDao(): SyncedFileDao
    abstract fun syncPairDao(): SyncPairDao
    abstract fun syncLogDao(): SyncLogDao
    abstract fun automaticUploadQueueDao(): AutomaticUploadQueueDao

    companion object {
        @Volatile private var INSTANCE: SyncDatabase? = null

        fun getInstance(context: android.content.Context): SyncDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SyncDatabase::class.java,
                    "drivesyncfix.db"
                )
                    .addMigrations(object : androidx.room.migration.Migration(4, 5) {
                        override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
                            database.execSQL(
                                "CREATE TABLE IF NOT EXISTS `automatic_upload_queue` (" +
                                    "`identityKey` TEXT NOT NULL, `sourceFolder` TEXT NOT NULL, `sourceUri` TEXT, `sourcePath` TEXT, " +
                                    "`fileName` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `size` INTEGER NOT NULL, `lastModified` INTEGER NOT NULL, " +
                                    "`targetFolderId` TEXT NOT NULL, `status` TEXT NOT NULL, `retryCount` INTEGER NOT NULL, `errorDetails` TEXT, " +
                                    "`createdAt` INTEGER NOT NULL, `completedAt` INTEGER, PRIMARY KEY(`identityKey`))"
                            )
                        }
                    })
                    .fallbackToDestructiveMigration()
                    .build().also { INSTANCE = it }
            }
    }
}

