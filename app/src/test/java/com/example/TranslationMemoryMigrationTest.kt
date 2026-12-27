package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.LocalQualityRepository
import com.example.data.TmOrigin
import com.example.data.TranslationMemoryEntity
import com.example.data.TranslatorDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TranslationMemoryMigrationTest {

    private var db: TranslatorDatabase? = null

    @After
    fun tearDown() {
        db?.close()
    }

    @Test
    fun migration2To3_preservesExistingSessionDataAndCreatesTmTable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_test_v2_v3.db"
        context.deleteDatabase(dbName)

        // Create a real v2 schema database with existing session_meta and files rows
        val rawDb = context.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        rawDb.execSQL(
            """
            CREATE TABLE `session_meta` (
                `id` INTEGER NOT NULL,
                `targetLanguage` TEXT NOT NULL,
                `autoDownload` INTEGER NOT NULL,
                `outputTreeUri` TEXT,
                `updatedAt` INTEGER NOT NULL,
                `totalFiles` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            """
            CREATE TABLE `files` (
                `filePath` TEXT NOT NULL,
                `fileName` TEXT NOT NULL,
                `sortOrder` INTEGER NOT NULL,
                `isJson` INTEGER NOT NULL,
                `status` TEXT NOT NULL,
                `errorMessage` TEXT,
                `totalEntries` INTEGER NOT NULL,
                `completedEntries` INTEGER NOT NULL,
                `warningCount` INTEGER NOT NULL,
                `originalFileRef` TEXT NOT NULL,
                `translatedFileRef` TEXT,
                `checkpointFileRef` TEXT,
                `isSelected` INTEGER NOT NULL DEFAULT 1,
                PRIMARY KEY(`filePath`)
            )
            """.trimIndent()
        )
        rawDb.execSQL(
            "INSERT INTO `session_meta` VALUES (1, 'ar', 1, NULL, 123456789, 1)"
        )
        rawDb.execSQL(
            "INSERT INTO `files` VALUES ('data/Map001.json', 'Map001.json', 0, 1, 'completed', NULL, 10, 10, 0, 'abc.orig', 'abc.json', 'abc.ckpt', 1)"
        )
        rawDb.version = 2
        rawDb.close()

        // Open with Room v3 and MIGRATION_2_3
        val migrated = Room.databaseBuilder(context, TranslatorDatabase::class.java, dbName)
            .addMigrations(TranslatorDatabase.MIGRATION_1_2, TranslatorDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        db = migrated

        runBlocking {
            val meta = migrated.translatorDao().getSessionMeta()
            assertNotNull(meta)
            assertEquals("ar", meta!!.targetLanguage)
            val files = migrated.translatorDao().getAllFiles()
            assertEquals(1, files.size)
            assertEquals("Map001.json", files[0].fileName)
            assertEquals(0, migrated.translationMemoryDao().getCount())
        }
        migrated.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun translationMemory_userEditedIsNeverOverwrittenAndD6ImportRespected() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, TranslatorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db = database

        val dao = database.translationMemoryDao()
        val repo = LocalQualityRepository(context, dao)

        // Save USER_EDITED entry
        val savedUser = repo.saveTmEntry("en", "ar", "Hello Hero", "أهلاً أيها البطل", TmOrigin.USER_EDITED)
        assertTrue(savedUser)

        // Attempt overwrite by AUTO_MLKIT and GLOSSARY -> MUST be rejected
        assertFalse(repo.saveTmEntry("en", "ar", "Hello Hero", "مرحبا بطل", TmOrigin.AUTO_MLKIT))
        assertFalse(repo.saveTmEntry("en", "ar", "Hello Hero", "تحية", TmOrigin.GLOSSARY))

        val stored = repo.lookupTm("en", "ar", "  \u200FHello Hero  ")
        assertNotNull(stored)
        assertEquals("أهلاً أيها البطل", stored!!.translation)
        assertEquals(TmOrigin.USER_EDITED.rawValue, stored.origin)

        // Export & import honoring D6 (keep USER_EDITED by default)
        val tsvToImport = "Hello Hero\tترجمة مستوردة\tAUTO_MLKIT\nNew Line\tسطر جديد\tAUTO_MLKIT\n"
        val keepResult = repo.importTmFromTsvTxt(tsvToImport, "en", "ar", replaceUserEdited = false)
        assertEquals(1, keepResult.importedCount)
        assertEquals(1, keepResult.skippedUserEditedCount)
        assertEquals("أهلاً أيها البطل", repo.lookupTm("en", "ar", "Hello Hero")!!.translation)

        // Explicit replaceUserEdited = true overwrites when user chooses
        val replaceResult = repo.importTmFromTsvTxt(tsvToImport, "en", "ar", replaceUserEdited = true)
        assertEquals(2, replaceResult.importedCount)
        assertEquals("ترجمة مستوردة", repo.lookupTm("en", "ar", "Hello Hero")!!.translation)

        // Verify raw export contains escaped TSV columns
        val exported = repo.exportTmToTsvTxt()
        assertTrue(exported.contains("New Line\tسطر جديد\tAUTO_MLKIT"))
    }
}
