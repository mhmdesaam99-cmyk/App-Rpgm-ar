package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.io.File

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

enum class TmOrigin(val rawValue: String, val priority: Int) {
    USER_EDITED("USER_EDITED", 3),
    GLOSSARY("GLOSSARY", 2),
    AUTO_MLKIT("AUTO_MLKIT", 1);

    companion object {
        fun fromRaw(value: String?): TmOrigin =
            entries.firstOrNull { it.rawValue.equals(value?.trim(), ignoreCase = true) } ?: AUTO_MLKIT
    }
}

@Entity(
    tableName = "translation_memory",
    primaryKeys = ["sourceLang", "targetLang", "normalizedSource"],
    indices = [Index(value = ["normalizedSource"])]
)
data class TranslationMemoryEntity(
    val sourceLang: String,
    val targetLang: String,
    val normalizedSource: String,
    val originalSource: String,
    val translation: String,
    val origin: String,
    val useCount: Int = 1,
    val updatedAt: Long = System.currentTimeMillis()
)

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

@Dao
interface TranslationMemoryDao {
    @Query("SELECT COUNT(*) FROM translation_memory")
    fun observeCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM translation_memory")
    suspend fun getCount(): Int

    @Query(
        "SELECT * FROM translation_memory " +
            "WHERE sourceLang = :sourceLang AND targetLang = :targetLang AND normalizedSource = :normalizedSource " +
            "LIMIT 1"
    )
    suspend fun lookup(
        sourceLang: String,
        targetLang: String,
        normalizedSource: String
    ): TranslationMemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRaw(entry: TranslationMemoryEntity)

    @Query(
        "UPDATE translation_memory SET useCount = useCount + 1, updatedAt = :updatedAt " +
            "WHERE sourceLang = :sourceLang AND targetLang = :targetLang AND normalizedSource = :normalizedSource"
    )
    suspend fun incrementUseCount(
        sourceLang: String,
        targetLang: String,
        normalizedSource: String,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Transaction
    suspend fun upsertRespectingPriority(
        entry: TranslationMemoryEntity,
        allowOverwriteUserEdited: Boolean = false
    ): Boolean {
        val existing = lookup(entry.sourceLang, entry.targetLang, entry.normalizedSource)
        if (existing != null) {
            val existingOrigin = TmOrigin.fromRaw(existing.origin)
            val incomingOrigin = TmOrigin.fromRaw(entry.origin)
            if (existingOrigin == TmOrigin.USER_EDITED && !allowOverwriteUserEdited && incomingOrigin != TmOrigin.USER_EDITED) {
                return false
            }
            if (incomingOrigin.priority < existingOrigin.priority && !allowOverwriteUserEdited) {
                return false
            }
            upsertRaw(entry.copy(useCount = existing.useCount + 1))
            return true
        }
        upsertRaw(entry)
        return true
    }

    @Query("SELECT * FROM translation_memory ORDER BY updatedAt DESC")
    suspend fun getAll(): List<TranslationMemoryEntity>

    @Query(
        "SELECT * FROM translation_memory " +
            "WHERE targetLang = :targetLang AND origin = :origin " +
            "ORDER BY updatedAt ASC"
    )
    suspend fun getByTargetLangAndOrigin(
        targetLang: String,
        origin: String
    ): List<TranslationMemoryEntity>

    @Query(
        "DELETE FROM translation_memory " +
            "WHERE sourceLang = :sourceLang AND targetLang = :targetLang AND normalizedSource = :normalizedSource " +
            "AND origin = :expectedOrigin"
    )
    suspend fun deleteByKeyAndOrigin(
        sourceLang: String,
        targetLang: String,
        normalizedSource: String,
        expectedOrigin: String
    )

    @Query("DELETE FROM translation_memory")
    suspend fun clearAll()
}

@Database(
    entities = [SessionMetaEntity::class, FileQueueEntity::class, TranslationMemoryEntity::class],
    version = 3,
    exportSchema = false
)
abstract class TranslatorDatabase : RoomDatabase() {
    abstract fun translatorDao(): TranslatorDao
    abstract fun translationMemoryDao(): TranslationMemoryDao

    companion object {
        const val DATABASE_NAME = "rpgm_mv_translator_db"
        const val TM_WARNING_THRESHOLD = 100_000

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE files ADD COLUMN isSelected INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `translation_memory` (
                        `sourceLang` TEXT NOT NULL,
                        `targetLang` TEXT NOT NULL,
                        `normalizedSource` TEXT NOT NULL,
                        `originalSource` TEXT NOT NULL,
                        `translation` TEXT NOT NULL,
                        `origin` TEXT NOT NULL,
                        `useCount` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`sourceLang`, `targetLang`, `normalizedSource`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_translation_memory_normalizedSource` " +
                        "ON `translation_memory` (`normalizedSource`)"
                )
            }
        }

        @Volatile
        private var instance: TranslatorDatabase? = null

        fun getInstance(context: Context): TranslatorDatabase {
            return instance ?: synchronized(this) {
                val appCtx = context.applicationContext
                backupBeforeMigrationIfNeeded(appCtx)
                instance ?: Room.databaseBuilder(
                    appCtx,
                    TranslatorDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { instance = it }
            }
        }

        private fun backupBeforeMigrationIfNeeded(context: Context) {
            try {
                val dbFile = context.getDatabasePath(DATABASE_NAME)
                if (!dbFile.exists() || dbFile.length() == 0L) return
                val backupDir = File(context.filesDir, "db_backups")
                val backupFile = File(backupDir, "${DATABASE_NAME}_v2.bak")
                if (backupFile.exists()) return
                val readDb = android.database.sqlite.SQLiteDatabase.openDatabase(
                    dbFile.path,
                    null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                )
                val currentVersion = try {
                    readDb.version
                } finally {
                    readDb.close()
                }
                if (currentVersion in 1..2) {
                    backupDir.mkdirs()
                    dbFile.copyTo(backupFile, overwrite = false)
                }
            } catch (_: Exception) {
                // Backup is best-effort and must never prevent database startup.
            }
        }
    }
}
