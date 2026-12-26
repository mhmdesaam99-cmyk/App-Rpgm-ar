package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "session_meta")
data class SessionMetaEntity(
    @PrimaryKey val id: Int = 1,
    val targetLanguage: String = TargetLanguage.ARABIC.code,
    val autoDownload: Boolean = true,
    val outputTreeUri: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val totalFiles: Int = 0
)

@Entity(tableName = "files")
data class FileQueueEntity(
    @PrimaryKey val filePath: String,
    val fileName: String,
    val sortOrder: Int,
    val isJson: Boolean,
    val status: String,
    val errorMessage: String? = null,
    val totalEntries: Int = 0,
    val completedEntries: Int = 0,
    val warningCount: Int = 0,
    val originalFileRef: String,
    val translatedFileRef: String? = null,
    val checkpointFileRef: String? = null,
    val isSelected: Boolean = true
) {
    val isTxt: Boolean
        get() = com.example.engine.PlainTextParser.isTxtFile(fileName)

    val isSupported: Boolean
        get() = isJson || isTxt
}

@Dao
interface TranslatorDao {
    @Query("SELECT * FROM session_meta WHERE id = 1 LIMIT 1")
    fun observeSessionMeta(): Flow<SessionMetaEntity?>

    @Query("SELECT * FROM session_meta WHERE id = 1 LIMIT 1")
    suspend fun getSessionMeta(): SessionMetaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSessionMeta(meta: SessionMetaEntity)

    @Query("UPDATE session_meta SET updatedAt = :updatedAt WHERE id = 1")
    suspend fun touchSessionUpdatedAt(updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE session_meta SET targetLanguage = :languageCode, updatedAt = :updatedAt WHERE id = 1")
    suspend fun updateTargetLanguage(languageCode: String, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE session_meta SET autoDownload = :enabled, updatedAt = :updatedAt WHERE id = 1")
    suspend fun updateAutoDownload(enabled: Boolean, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE session_meta SET outputTreeUri = :treeUri, updatedAt = :updatedAt WHERE id = 1")
    suspend fun updateOutputTreeUri(treeUri: String?, updatedAt: Long = System.currentTimeMillis())

    @Query("SELECT * FROM files ORDER BY sortOrder ASC, fileName ASC")
    fun observeAllFiles(): Flow<List<FileQueueEntity>>

    @Query("SELECT * FROM files ORDER BY sortOrder ASC, fileName ASC")
    suspend fun getAllFiles(): List<FileQueueEntity>

    @Query("SELECT * FROM files WHERE filePath = :filePath LIMIT 1")
    suspend fun getFileByPath(filePath: String): FileQueueEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFiles(files: List<FileQueueEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFile(file: FileQueueEntity)

    @Query(
        "UPDATE files SET status = :status, errorMessage = :errorMessage, " +
            "completedEntries = :completedEntries, warningCount = :warningCount, " +
            "translatedFileRef = :translatedFileRef, checkpointFileRef = :checkpointFileRef " +
            "WHERE filePath = :filePath"
    )
    suspend fun updateFileState(
        filePath: String,
        status: String,
        errorMessage: String?,
        completedEntries: Int,
        warningCount: Int,
        translatedFileRef: String?,
        checkpointFileRef: String?
    )

    @Query(
        "UPDATE files SET status = :status, errorMessage = :errorMessage, " +
            "totalEntries = :totalEntries, completedEntries = :completedEntries, " +
            "warningCount = :warningCount WHERE filePath = :filePath"
    )
    suspend fun updateFileRescan(
        filePath: String,
        status: String,
        errorMessage: String?,
        totalEntries: Int,
        completedEntries: Int,
        warningCount: Int
    )

    @Query("UPDATE files SET isSelected = :isSelected WHERE filePath = :filePath")
    suspend fun updateFileSelection(filePath: String, isSelected: Boolean)

    @Query("UPDATE files SET isSelected = :isSelected")
    suspend fun updateAllFilesSelection(isSelected: Boolean)

    @Query("UPDATE files SET status = 'pending' WHERE status = 'translating'")
    suspend fun resetTranslatingToPending()

    @Query("DELETE FROM files")
    suspend fun clearAllFiles()

    @Query("DELETE FROM session_meta")
    suspend fun clearSessionMeta()
}

@Database(
    entities = [SessionMetaEntity::class, FileQueueEntity::class],
    version = 2,
    exportSchema = false
)
abstract class TranslatorDatabase : RoomDatabase() {
    abstract fun translatorDao(): TranslatorDao

    companion object {
        const val DATABASE_NAME = "rpgm_mv_translator_db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE files ADD COLUMN isSelected INTEGER NOT NULL DEFAULT 1")
            }
        }

        @Volatile
        private var instance: TranslatorDatabase? = null

        fun getInstance(context: Context): TranslatorDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    TranslatorDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
