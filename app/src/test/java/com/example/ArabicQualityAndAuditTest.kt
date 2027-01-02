package com.example

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.ExtractedEntry
import com.example.data.FileQueueEntity
import com.example.data.FileStatus
import com.example.data.GlossaryEntry
import com.example.data.GlossaryGender
import com.example.data.ImportedFileOutcome
import com.example.data.ImportedFilePayload
import com.example.data.ParseResult
import com.example.data.SessionRepository
import com.example.data.TargetLanguage
import com.example.data.TranslatorDatabase
import com.example.engine.BuiltInRpgGlossary
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.LocalArabicRefiner
import com.example.engine.LocalArabicRefiner.QualityWarningType
import com.example.engine.OpenAiTranslatorEngine
import com.example.engine.RpgmStructuralAuditor
import com.example.engine.SafZipManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ArabicQualityAndAuditTest {

    @Test
    fun inspectQuality_detectsUnbalancedBracketsOnlyWhenSourceWasBalanced() {
        val unbalanced = LocalArabicRefiner.inspectQuality(
            source = "Defeat (3) slimes [easy].",
            translated = "اهزم (3 وحوش [سهل]."
        )
        assertTrue(unbalanced.any { it.type == QualityWarningType.UNBALANCED_BRACKETS && "()" in it.message })

        val cleanWithControlCodes = LocalArabicRefiner.inspectQuality(
            source = "\\n[1] gained (3) potions!",
            translated = "\\n[1] حصل على (3) جرعات!"
        )
        assertTrue(cleanWithControlCodes.none { it.type == QualityWarningType.UNBALANCED_BRACKETS })

        val sourceAlreadyBroken = LocalArabicRefiner.inspectQuality(
            source = "Wait (what",
            translated = "انتظر (ماذا"
        )
        assertTrue(sourceAlreadyBroken.none { it.type == QualityWarningType.UNBALANCED_BRACKETS })
    }

    @Test
    fun inspectQuality_detectsPunctuationInsideClosingParen() {
        val warnings = LocalArabicRefiner.inspectQuality(
            source = "Collect stones (5 / 5).",
            translated = "اجمع الحجارة (5 / 5.)"
        )
        assertTrue(warnings.any { it.type == QualityWarningType.PUNCTUATION_INSIDE_PAREN })

        val clean = LocalArabicRefiner.inspectQuality(
            source = "Collect stones (5 / 5).",
            translated = "اجمع الحجارة (5 / 5)."
        )
        assertTrue(clean.none { it.type == QualityWarningType.PUNCTUATION_INSIDE_PAREN })
    }

    @Test
    fun inspectQuality_detectsMisspelledAlifMaqsuraAndBrokenGlyphsWithoutFlaggingQuestionMark() {
        val misspelled = LocalArabicRefiner.inspectQuality(
            source = "Go to the town until morning.",
            translated = "اذهب الي المدينة حتي الصباح؟"
        )
        assertTrue(misspelled.any { it.type == QualityWarningType.ALIF_MAQSURA_OR_GLYPH && "الي" in it.message && "حتي" in it.message })

        val brokenGlyph = LocalArabicRefiner.inspectQuality(
            source = "Go to the town.",
            translated = "اذهب إل\u25A2 المدينة \uFFFD"
        )
        assertTrue(brokenGlyph.any { it.type == QualityWarningType.ALIF_MAQSURA_OR_GLYPH })

        val validArabicQuestion = LocalArabicRefiner.inspectQuality(
            source = "Where are you going?",
            translated = "إلى أين أنت ذاهب؟"
        )
        assertTrue(validArabicQuestion.isEmpty())
    }

    @Test
    fun inspectQuality_checksNumbersAndCountersIgnoringControlCodesAndAcceptingArabicDigits() {
        val missing = LocalArabicRefiner.inspectQuality(
            source = "\\c[18]Progress 5/5, Bonus +1, Time 30\\c",
            translated = "\\c[18]التقدم 5/4، مكافأة إضافية\\c"
        )
        val numWarning = missing.firstOrNull { it.type == QualityWarningType.NUMBER_COUNTER_MISMATCH }
        assertTrue(numWarning != null)
        assertTrue("5/5" in numWarning!!.message)
        assertTrue("+1" in numWarning.message)
        assertTrue("30" in numWarning.message)

        val arabicDigitsMatch = LocalArabicRefiner.inspectQuality(
            source = "Progress 5/5, Bonus +1, Time 30",
            translated = "التقدم ٥/٥، مكافأة +١، الوقت ٣٠"
        )
        assertTrue(arabicDigitsMatch.none { it.type == QualityWarningType.NUMBER_COUNTER_MISMATCH })

        val midnightRule = LocalArabicRefiner.inspectQuality(
            source = "Meet me at 24:00.",
            translated = "قابلني عند منتصف الليل."
        )
        assertTrue(midnightRule.none { it.type == QualityWarningType.NUMBER_COUNTER_MISMATCH })
    }

    @Test
    fun builtInGlossary_disambiguatesSystemTermsWithoutHijackingDialogue() {
        val merged = BuiltInRpgGlossary.entries
        assertEquals("حفظ", BuiltInRpgGlossary.translateExactPhrase("Save", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("تحميل", BuiltInRpgGlossary.translateExactPhrase("Load", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("استئناف", BuiltInRpgGlossary.translateExactPhrase("Continue", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("استئناف", BuiltInRpgGlossary.translateExactPhrase("Resume", merged, fileName = "System.json", contextTag = "ui.button"))
        assertEquals("رجوع", BuiltInRpgGlossary.translateExactPhrase("Back", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("إغلاق", BuiltInRpgGlossary.translateExactPhrase("Close", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("تجهيز", BuiltInRpgGlossary.translateExactPhrase("Equip", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("عنصر", BuiltInRpgGlossary.translateExactPhrase("Item", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("مهارة", BuiltInRpgGlossary.translateExactPhrase("Skill", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("هروب", BuiltInRpgGlossary.translateExactPhrase("Escape", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("دفاع", BuiltInRpgGlossary.translateExactPhrase("Guard", merged, fileName = "System.json", contextTag = "system.terms.commands"))

        // Dialogue context must NOT force menu meaning on ambiguous words
        assertNull(BuiltInRpgGlossary.translateExactPhrase("Save", merged, fileName = "Map001.json", contextTag = "dialogue.401"))
        assertNull(BuiltInRpgGlossary.translateExactPhrase("Continue", merged, fileName = "Map001.json", contextTag = "dialogue.401"))
        assertEquals("أنقذني!", BuiltInRpgGlossary.translateExactPhrase("Save me!", merged, fileName = "Map001.json", contextTag = "dialogue.401"))

        // Explicit user override still wins even in dialogue
        val userOverride = listOf(GlossaryEntry("Save", "Save", "احفظ", GlossaryGender.UNKNOWN, false))
        assertEquals("احفظ", BuiltInRpgGlossary.translateExactPhrase("Save", userOverride, fileName = "Map001.json", contextTag = "dialogue.401"))
    }

    @Test
    fun aiPrompts_includeContextualDisambiguationGuidance() {
        val items = listOf(ExtractedEntry(1, "Save", emptyList(), contextTag = "system.terms.commands"))
        val geminiPayload = GeminiTranslatorEngine().buildRequestPayload(
            targetLanguage = TargetLanguage.ARABIC,
            items = items,
            sourceFileName = "System.json"
        ).replace("\\/", "/")
        assertTrue(geminiPayload.contains("Save = حفظ"))
        assertTrue(geminiPayload.contains("Continue/Resume = استئناف"))

        val openAiPayload = OpenAiTranslatorEngine().buildChatPayload(
            modelId = "gpt-4o-mini",
            targetLanguage = TargetLanguage.ARABIC,
            items = items,
            sourceFileName = "System.json"
        ).replace("\\/", "/")
        assertTrue(openAiPayload.contains("Save = حفظ"))
        assertTrue(openAiPayload.contains("Save me!"))
    }

    @Test
    fun structuralAuditor_validatesJsonParseabilityLengthsAndProtectedFields() {
        val origActors = """[null,{"id":1,"name":"Hero","note":"<tag:1>","characterName":"Actor1","faceName":"Actor1","battlerName":"Actor1_1"}]"""
        val validActors = """[null,{"id":1,"name":"البطل","note":"<tag:1>","characterName":"Actor1","faceName":"Actor1","battlerName":"Actor1_1"}]"""
        assertTrue(RpgmStructuralAuditor.auditJson("Actors.json", origActors, validActors) is RpgmStructuralAuditor.AuditResult.Valid)

        // Broken JSON
        assertTrue(RpgmStructuralAuditor.auditJson("Actors.json", origActors, "[broken") is RpgmStructuralAuditor.AuditResult.Invalid)

        // Root array length mismatch
        val shortActors = """[null]"""
        assertTrue(RpgmStructuralAuditor.auditJson("Actors.json", origActors, shortActors) is RpgmStructuralAuditor.AuditResult.Invalid)

        // Protected field modified (note / characterName / faceName / battlerName / id)
        for (badActors in listOf(
            origActors.replace("\"id\":1", "\"id\":2"),
            origActors.replace("<tag:1>", "<tag:2>"),
            origActors.replace("\"characterName\":\"Actor1\"", "\"characterName\":\"Hero\""),
            origActors.replace("\"faceName\":\"Actor1\"", "\"faceName\":\"Changed\""),
            origActors.replace("\"battlerName\":\"Actor1_1\"", "\"battlerName\":\"Changed\"")
        )) {
            val res = RpgmStructuralAuditor.auditJson("Actors.json", origActors, badActors)
            assertTrue("Expected invalid for $badActors", res is RpgmStructuralAuditor.AuditResult.Invalid)
        }

        // Map events length & command code/indent protection
        val origMap = """{"displayName":"Town","events":[null,{"id":1,"pages":[{"list":[{"code":401,"indent":0,"parameters":["Hello"]}]}]}]}"""
        val validMap = """{"displayName":"المدينة","events":[null,{"id":1,"pages":[{"list":[{"code":401,"indent":0,"parameters":["مرحباً"]}]}]}]}"""
        assertTrue(RpgmStructuralAuditor.auditJson("Map001.json", origMap, validMap) is RpgmStructuralAuditor.AuditResult.Valid)

        val badEventsLen = """{"displayName":"المدينة","events":[null]}"""
        assertTrue(RpgmStructuralAuditor.auditJson("Map001.json", origMap, badEventsLen) is RpgmStructuralAuditor.AuditResult.Invalid)

        val badCode = validMap.replace("\"code\":401", "\"code\":101")
        assertTrue(RpgmStructuralAuditor.auditJson("Map001.json", origMap, badCode) is RpgmStructuralAuditor.AuditResult.Invalid)

        val badIndent = validMap.replace("\"indent\":0", "\"indent\":1")
        assertTrue(RpgmStructuralAuditor.auditJson("Map001.json", origMap, badIndent) is RpgmStructuralAuditor.AuditResult.Invalid)

        // Non-JSON file is ignored
        assertFalse(RpgmStructuralAuditor.auditJson("dialogues.txt", "hello", "مرحباً") is RpgmStructuralAuditor.AuditResult.Invalid)
    }

    @Test
    fun safZipManager_writeBytesToUri_rejectsEmptyAndFallsBackFromWtToW(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val targetFile = File(context.cacheDir, "saf_fallback_test.json")
        if (targetFile.exists()) targetFile.delete()
        val authority = "com.example.test.safprovider"
        val modesSeen = mutableListOf<String>()

        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?
            ): Cursor? = null
            override fun getType(uri: Uri): String? = "application/json"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
                modesSeen.add(mode)
                if (mode == "wt") {
                    throw IllegalArgumentException("Provider rejects wt mode")
                }
                return ParcelFileDescriptor.open(
                    targetFile,
                    ParcelFileDescriptor.MODE_WRITE_ONLY or
                        ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE
                )
            }
        }
        provider.attachInfo(
            context,
            android.content.pm.ProviderInfo().apply {
                this.authority = authority
                this.exported = true
            }
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)

        val uri = Uri.parse("content://$authority/Actors.json")

        try {
            try {
                SafZipManager.writeBytesToUri(context, uri, ByteArray(0))
                fail("Expected IllegalStateException for empty bytes")
            } catch (_: IllegalStateException) {
                // Expected
            }
            assertTrue(modesSeen.isEmpty())

            val payload = """{"ok":true}""".toByteArray(Charsets.UTF_8)
            SafZipManager.writeBytesToUri(context, uri, payload)
            assertEquals(listOf("wt", "w"), modesSeen)
            assertEquals("""{"ok":true}""", targetFile.readText(Charsets.UTF_8))
        } finally {
            targetFile.delete()
        }
    }

    @Test
    fun safZipManager_saveFileToOutputTree_returnsFalseOnEmptyBytes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ATest")
        val saved = SafZipManager.saveFileToOutputTree(context, treeUri, "Actors.json", ByteArray(0))
        assertFalse(saved)
    }

    @Test
    fun sessionRepository_readTranslatedOrOriginalBytes_ignoresZeroByteCacheAndFallsBackToOriginal() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, TranslatorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = SessionRepository(context, db.translatorDao())
            val origJson = """[null,{"id":1,"name":"Hero"}]"""
            val parsed = ParseResult.Success(listOf(ExtractedEntry(1, "Hero", emptyList())))
            repo.saveImportedSession(
                files = listOf(
                    ImportedFileOutcome(
                        payload = ImportedFilePayload(
                            filePath = "Actors.json",
                            fileName = "Actors.json",
                            isJson = true,
                            rawBytes = origJson.toByteArray(Charsets.UTF_8)
                        ),
                        parseResult = parsed
                    )
                ),
                targetLanguage = TargetLanguage.ARABIC.code,
                autoDownload = false
            )
            val entity = repo.getFileByPath("Actors.json")!!
            val zeroByteRef = "corrupt_empty.json"
            val translatedDir = File(context.filesDir, "rpgm_session/translated")
            translatedDir.mkdirs()
            val zeroByteFile = File(translatedDir, zeroByteRef)
            zeroByteFile.writeBytes(ByteArray(0))

            db.translatorDao().updateFileState(
                filePath = entity.filePath,
                status = FileStatus.COMPLETED.rawValue,
                errorMessage = null,
                completedEntries = 1,
                warningCount = 0,
                translatedFileRef = zeroByteRef,
                checkpointFileRef = entity.checkpointFileRef
            )
            val updated = repo.getFileByPath("Actors.json")!!
            val bytes = repo.readTranslatedOrOriginalBytes(updated)
            assertEquals(origJson, bytes.toString(Charsets.UTF_8))

            repo.clearAllSessionData()
        } finally {
            db.close()
        }
    }

    @Test
    fun safZipManager_exportAllAsZip_skipsZeroByteEntriesAndExportsValidOnes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, TranslatorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val zipFile = File(context.cacheDir, "export_empty_guard_test.zip")
        if (zipFile.exists()) zipFile.delete()
        try {
            val repo = SessionRepository(context, db.translatorDao())
            val validJson = """[null,{"id":1,"name":"Hero"}]"""
            repo.saveImportedSession(
                files = listOf(
                    ImportedFileOutcome(
                        payload = ImportedFilePayload(
                            filePath = "Actors.json",
                            fileName = "Actors.json",
                            isJson = true,
                            rawBytes = validJson.toByteArray(Charsets.UTF_8)
                        ),
                        parseResult = ParseResult.Success(listOf(ExtractedEntry(1, "Hero", emptyList())))
                    ),
                    ImportedFileOutcome(
                        payload = ImportedFilePayload(
                            filePath = "Empty.txt",
                            fileName = "Empty.txt",
                            isJson = false,
                            rawBytes = ByteArray(0)
                        ),
                        parseResult = ParseResult.NoText
                    )
                ),
                targetLanguage = TargetLanguage.ARABIC.code,
                autoDownload = false
            )
            val files = repo.getAllFiles()
            val result = SafZipManager.exportAllAsZip(
                context = context,
                destZipUri = Uri.fromFile(zipFile),
                repository = repo,
                files = files
            )
            assertEquals(1, result.exportedCount)
            assertEquals(1, result.skippedFiles.size)
            assertEquals("Empty.txt", result.skippedFiles.first().first)

            val entries = mutableListOf<String>()
            ZipInputStream(zipFile.inputStream()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries.add(entry.name)
                    zis.closeEntry()
                }
            }
            assertEquals(listOf("Actors.json"), entries)
            repo.clearAllSessionData()
        } finally {
            zipFile.delete()
            db.close()
        }
    }

    @Test
    fun commonEvents_suffixedAndRenamedVariantsExtractAndReinjectProperly() {
        val sample = """
            [
              null,
              {
                "id": 1,
                "name": "Intro",
                "switchId": 1,
                "trigger": 0,
                "list": [
                  { "code": 101, "indent": 0, "parameters": ["Actor1", 0, 0, 2] },
                  { "code": 401, "indent": 0, "parameters": ["Hello traveler!"] },
                  { "code": 102, "indent": 0, "parameters": [["Yes", "No"], 1, 0, 2, 0] },
                  { "code": 0, "indent": 0, "parameters": [] }
                ]
              }
            ]
        """.trimIndent()

        for (fileName in listOf("CommonEvents.json", "CommonEventsAr.json", "CommonEventsArB.json", "CommonEvents2.json", "events_copy.json")) {
            val res = com.example.engine.RpgmJsonParser.parseEntries(fileName, sample)
            assertTrue("Expected Success for $fileName but got $res", res is ParseResult.Success)
            val entries = (res as ParseResult.Success).entries
            assertEquals("Unexpected extracted entries for $fileName", listOf("Hello traveler!", "Yes", "No"), entries.map { it.text })

            val injected = com.example.engine.RpgmJsonParser.injectTranslations(
                originalJson = sample,
                entries = entries,
                translatedMap = mapOf(0 to "مرحباً أيها المسافر!", 1 to "نعم", 2 to "لا")
            )
            assertTrue(injected.contains("مرحباً أيها المسافر!"))
            assertTrue(RpgmStructuralAuditor.auditJson(fileName, sample, injected) is RpgmStructuralAuditor.AuditResult.Valid)
        }
        assertEquals("commonevents", com.example.engine.RpgmJsonParser.normalizeBaseName("CommonEventsAr.json"))
        assertEquals("commonevents", com.example.engine.RpgmJsonParser.normalizeBaseName("CommonEventsArB.json"))
    }

    @Test
    fun commonEvents_auditAllowsExtra401And405ContinuationsButRejectsInvalidListMutations() {
        val sample = """
            [
              null,
              {
                "id": 1,
                "name": "Intro",
                "switchId": 1,
                "trigger": 0,
                "list": [
                  { "code": 101, "indent": 0, "parameters": ["Actor1", 0, 0, 2] },
                  { "code": 401, "indent": 0, "parameters": ["Line one"] },
                  { "code": 401, "indent": 0, "parameters": ["Line two"] },
                  { "code": 105, "indent": 1, "parameters": [2, false] },
                  { "code": 405, "indent": 1, "parameters": ["Scroll one"] },
                  { "code": 0, "indent": 0, "parameters": [] }
                ]
              }
            ]
        """.trimIndent()

        val res = com.example.engine.RpgmJsonParser.parseEntries("CommonEvents.json", sample)
        assertTrue(res is ParseResult.Success)
        val entries = (res as ParseResult.Success).entries
        assertEquals(2, entries.size)

        val injected = com.example.engine.RpgmJsonParser.injectTranslations(
            originalJson = sample,
            entries = entries,
            translatedMap = mapOf(
                0 to "السطر الأول\nالسطر الثاني\nالسطر الثالث الإضافي",
                1 to "سطر تمرير أول\nسطر تمرير ثانٍ"
            )
        )
        val auditValid = RpgmStructuralAuditor.auditJson("CommonEvents.json", sample, injected)
        assertTrue("Expected Valid audit result but got $auditValid", auditValid is RpgmStructuralAuditor.AuditResult.Valid)

        // Injecting an extra non-401/405 command must still be rejected
        val extraNonText = sample.replace(
            """{ "code": 0, "indent": 0, "parameters": [] }""",
            """{ "code": 101, "indent": 0, "parameters": ["Bad", 0, 0, 2] }, { "code": 0, "indent": 0, "parameters": [] }"""
        )
        assertTrue(RpgmStructuralAuditor.auditJson("CommonEvents.json", sample, extraNonText) is RpgmStructuralAuditor.AuditResult.Invalid)

        // Injecting an extra 401 command with mismatched indent must still be rejected
        val wrongIndent = sample.replace(
            """{ "code": 401, "indent": 0, "parameters": ["Line two"] },""",
            """{ "code": 401, "indent": 0, "parameters": ["Line two"] }, { "code": 401, "indent": 1, "parameters": ["Bad indent"] },"""
        )
        assertTrue(RpgmStructuralAuditor.auditJson("CommonEvents.json", sample, wrongIndent) is RpgmStructuralAuditor.AuditResult.Invalid)

        // Dropping a command (shorter list) must still be rejected
        val shorterList = sample.replace(
            """{ "code": 401, "indent": 0, "parameters": ["Line two"] },""",
            ""
        )
        assertTrue(RpgmStructuralAuditor.auditJson("CommonEvents.json", sample, shorterList) is RpgmStructuralAuditor.AuditResult.Invalid)
    }
}
