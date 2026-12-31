package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.ExtractedEntry
import com.example.data.LocalQualityRepository
import com.example.data.LogLevel
import com.example.data.TargetLanguage
import com.example.data.TmOrigin
import com.example.data.TranslatorDatabase
import com.example.engine.LocalTranslatorEngine
import com.example.engine.PostCorrectionRules
import com.example.engine.StandardTranslatorEngine
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TranslationRetryAndEchoTest {

    private var db: TranslatorDatabase? = null

    @After
    fun tearDown() {
        db?.close()
    }

    @Test
    fun getUserEditedMapForTarget_returnsOnlyUserEditedAcrossSourceLanguages_andDeleteWorks() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, TranslatorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db = database
        val repo = LocalQualityRepository(context, database.translationMemoryDao())

        repo.saveTmEntry("en", "ar", "I will hold it together", "سأتماسك.", TmOrigin.USER_EDITED)
        repo.saveTmEntry("ja", "ar", "Uhh... Maybe...", "آه... ربما...", TmOrigin.USER_EDITED)
        repo.saveTmEntry("en", "ar", "Auto Only Line", "Auto Only Line", TmOrigin.AUTO_MLKIT)
        repo.saveTmEntry("en", "fr", "I will hold it together", "Je vais tenir bon", TmOrigin.USER_EDITED)

        val arMap = repo.getUserEditedMapForTarget("ar")
        assertEquals(2, arMap.size)
        assertEquals("سأتماسك.", arMap["I will hold it together"])
        assertEquals("آه... ربما...", arMap["Uhh... Maybe..."])
        assertNull(arMap["Auto Only Line"])

        // Deleting USER_EDITED entry only removes the matching user edit
        repo.deleteUserEditedTmEntry("en", "ar", "I will hold it together")
        val afterDelete = repo.getUserEditedMapForTarget("ar")
        assertEquals(1, afterDelete.size)
        assertNull(afterDelete["I will hold it together"])
        assertEquals("آه... ربما...", afterDelete["Uhh... Maybe..."])
    }

    @Test
    fun isUntranslatedLatinEcho_detectsPlainTxtUntranslatedLinesWithoutFalsePositives() {
        val untranslatedSamples = listOf(
            "Fine, then... but please, no wild sex orgies next to me!",
            "UGh...my head... You are probably right, Mom...",
            "Uhh... Maybe...",
            "I want this cock too!",
            "I will hold it together",
            "The spot on the other side is ideal for spying on the orcs.",
            "I will climb down near the waterfall and sneak past the guards."
        )
        for (line in untranslatedSamples) {
            assertTrue("Expected echo flag for: $line", PostCorrectionRules.isUntranslatedLatinEcho(line, line))
        }

        // Normal Arabic translations, short tags, and metadata lines must NOT trigger
        assertFalse(PostCorrectionRules.isUntranslatedLatinEcho("I will hold it together", "سأتماسك."))
        assertFalse(PostCorrectionRules.isUntranslatedLatinEcho("Hello \\n[1]", "مرحباً \\n[1]"))
        assertFalse(PostCorrectionRules.isUntranslatedLatinEcho("HP", "HP"))
        assertFalse(PostCorrectionRules.isUntranslatedLatinEcho("???", "???"))
        assertFalse(PostCorrectionRules.isUntranslatedLatinEcho("<BGM: Town1>", "<BGM: Town1>"))
    }

    @Test
    fun localPipeline_retriesNormalizedQuirkyEnglish_andNeverCachesUntranslatedEcho() = runBlocking {
        val engine = LocalTranslatorEngine()
        val saved = mutableListOf<Pair<String, TmOrigin>>()
        var warnings = 0

        // 1) Quirky capitalization/ellipsis echoes on raw input, succeeds on normalized retry
        val recovered = engine.translateSingleLineForMlKit(
            original = "UGh...my head... You are probably right, Mom...",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = emptyList(),
            includeBuiltInExact = false,
            validateEscapeCodes = true,
            tmSave = { orig, _, origin -> saved.add(orig to origin) },
            onStats = { _, _, _, w -> warnings += w },
            translateFn = { text ->
                if (text.contains("Ugh... my head...")) "آه... رأسي... ربما أنتِ محقة يا أمي..."
                else text
            }
        )
        assertTrue(recovered is LocalTranslatorEngine.NeuralLineOutcome.Translated)
        assertEquals("آه... رأسي... ربما أنتِ محقة يا أمي...", (recovered as LocalTranslatorEngine.NeuralLineOutcome.Translated).text)
        assertEquals(0, warnings)
        assertEquals(1, saved.size)

        // 2) Persistent English echo is flagged as warning and MUST NOT be saved to AUTO_MLKIT TM
        val savedBeforeEcho = saved.size
        val echoOutcome = engine.translateSingleLineForMlKit(
            original = "I will hold it together",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = emptyList(),
            includeBuiltInExact = false,
            validateEscapeCodes = true,
            tmSave = { orig, _, origin -> saved.add(orig to origin) },
            onStats = { _, _, _, w -> warnings += w },
            translateFn = { text -> text }
        )
        assertTrue(echoOutcome is LocalTranslatorEngine.NeuralLineOutcome.MismatchFallback)
        assertEquals(savedBeforeEcho, saved.size)
        assertEquals(1, warnings)
    }

    @Test
    fun standardEngine_retriesEchoedLineIndividually_andFlagsPersistentEcho() = runBlocking {
        var googleCalls = 0
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val bodyBuf = Buffer()
                req.body?.writeTo(bodyBuf)
                val rawBodyStr = bodyBuf.readUtf8()
                val bodyStr = runCatching {
                    java.net.URLDecoder.decode(rawBodyStr.removePrefix("q="), "UTF-8")
                }.getOrDefault(rawBodyStr)
                val jsonMedia = "application/json; charset=utf-8".toMediaType()

                val responseBody = when {
                    url.contains("translate.googleapis.com") -> {
                        googleCalls++
                        // First batched call returns line 1 translated and line 2 echoed in English
                        val translatedText = if (bodyStr.contains("~~~")) {
                            "مرحباً بك في القرية.\n~~~ RG 1 ~~~\nI will hold it together"
                        } else if (bodyStr.contains("hold it together")) {
                            "سأتماسك."
                        } else {
                            "The spot on the other side is ideal for spying on the orcs."
                        }
                        JSONArray().put(
                            JSONArray().put(JSONArray().put(translatedText).put("src"))
                        ).toString()
                    }
                    url.contains("edge.microsoft.com/translate/auth") -> "dummy-token"
                    url.contains("api-edge.cognitive.microsofttranslator.com") ->
                        """[{"translations":[{"text":"The spot on the other side is ideal for spying on the orcs."}]}]"""
                    else -> """{"responseData":{"translatedText":"The spot on the other side is ideal for spying on the orcs."}}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(responseBody.toResponseBody(jsonMedia))
                    .build()
            })
            .build()

        val engine = StandardTranslatorEngine(httpClient = client)
        val logs = mutableListOf<Pair<LogLevel, String>>()
        val batch = listOf(
            ExtractedEntry(id = 1, text = "Welcome to the village.", path = emptyList()),
            ExtractedEntry(id = 2, text = "I will hold it together", path = emptyList())
        )
        val res = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = batch,
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = listOf(StandardTranslatorEngine.ENGINE_BING),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { lvl, msg -> logs.add(lvl to msg) }
        )
        assertEquals("مرحباً بك في القرية.", res.translated[1])
        assertEquals("سأتماسك.", res.translated[2])
        assertTrue(res.keptOriginalIds.isEmpty())
        assertTrue("Expected individual retry call on Google", googleCalls >= 2)

        // Persistent echo across all free engines must be flagged in keptOriginalIds
        val persistentRes = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(
                ExtractedEntry(
                    id = 17565,
                    text = "The spot on the other side is ideal for spying on the orcs.",
                    path = emptyList()
                )
            ),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = listOf(StandardTranslatorEngine.ENGINE_BING),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { lvl, msg -> logs.add(lvl to msg) }
        )
        assertTrue(17565 in persistentRes.keptOriginalIds)
        assertTrue(logs.any { it.first == LogLevel.WARN && it.second.contains("#17565") })
    }

    @Test
    fun extractionFilter_isAlreadyTranslatedArabic_skipsArabicAndKeepsEnglishAndMixed() {
        val filter = com.example.data.ExtractionFilterConfig(skipAlreadyArabic = true)

        // Already translated Arabic lines (with or without RPG Maker tags / tiny acronyms)
        assertTrue(filter.isAlreadyTranslatedArabic("مرحباً بك في المملكة!"))
        assertTrue(filter.isAlreadyTranslatedArabic("\\c[18]مرحباً يا \\n[1]!\\c[0]"))
        assertTrue(filter.isAlreadyTranslatedArabic("اضغط OK للمتابعة"))
        assertTrue(filter.isAlreadyTranslatedArabic("اذهب إلى المعبد للحصول على HP"))

        // Untranslated English lines and half-translated mixed lines MUST be extracted
        assertFalse(filter.isAlreadyTranslatedArabic("Fine, then... but please, no wild sex orgies next to me!"))
        assertFalse(filter.isAlreadyTranslatedArabic("I will hold it together"))
        assertFalse(filter.isAlreadyTranslatedArabic("اه، FUUUUCK!"))
        assertFalse(filter.isAlreadyTranslatedArabic("هذا نص طويل مترجم ولكن بقيت جملة English sentence untouched"))
        assertFalse(filter.isAlreadyTranslatedArabic(""))
    }

    @Test
    fun saveImportedSession_preMarksArabicLinesAndLeavesOnlyEnglishPending() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, TranslatorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db = database
        val repo = com.example.data.SessionRepository(context, database.translatorDao())
        val filter = com.example.data.ExtractionFilterConfig(skipAlreadyArabic = true)

        val partialTxt = "مرحباً بك في اللعبة\nI will hold it together\nاضغط OK للمتابعة\nThe spot on the other side is ideal for spying on the orcs.\n"
        val partialOutcome = com.example.data.ImportedFileOutcome(
            payload = com.example.data.ImportedFilePayload(
                filePath = "partial.txt",
                fileName = "partial.txt",
                isJson = false,
                rawBytes = partialTxt.toByteArray(Charsets.UTF_8)
            ),
            parseResult = com.example.engine.PlainTextParser.parseEntries("partial.txt", partialTxt)
        )
        val fullArabicTxt = "مرحباً أيها البطل\nمعركة جديدة\n"
        val fullArabicOutcome = com.example.data.ImportedFileOutcome(
            payload = com.example.data.ImportedFilePayload(
                filePath = "done.txt",
                fileName = "done.txt",
                isJson = false,
                rawBytes = fullArabicTxt.toByteArray(Charsets.UTF_8)
            ),
            parseResult = com.example.engine.PlainTextParser.parseEntries("done.txt", fullArabicTxt)
        )
        val emptyJsonOutcome = com.example.data.ImportedFileOutcome(
            payload = com.example.data.ImportedFilePayload(
                filePath = "data/Animations.json",
                fileName = "Animations.json",
                isJson = true,
                rawBytes = "[]".toByteArray(Charsets.UTF_8)
            ),
            parseResult = com.example.data.ParseResult.NoText
        )

        repo.saveImportedSession(
            files = listOf(partialOutcome, fullArabicOutcome, emptyJsonOutcome),
            targetLanguage = TargetLanguage.ARABIC.code,
            autoDownload = false,
            skipAlreadyArabicFilter = filter
        )

        val allFiles = repo.getAllFiles()
        val partial = allFiles.first { it.fileName == "partial.txt" }
        assertEquals(com.example.data.FileStatus.PENDING.rawValue, partial.status)
        assertEquals(4, partial.totalEntries)
        assertEquals(2, partial.completedEntries)
        val ckpt = repo.readCheckpoint(partial.checkpointFileRef)
        assertEquals(2, ckpt.translatedMap.size)
        assertTrue(ckpt.translatedMap.values.contains("مرحباً بك في اللعبة"))
        assertTrue(ckpt.translatedMap.values.contains("اضغط OK للمتابعة"))

        val done = allFiles.first { it.fileName == "done.txt" }
        assertEquals(com.example.data.FileStatus.COMPLETED.rawValue, done.status)
        assertEquals(2, done.completedEntries)

        // Empty JSON files stay stored for ZIP export integrity, but hidden from visibleQueueFiles
        val uiState = com.example.ui.TranslatorUiState(files = allFiles)
        assertEquals(3, uiState.files.size)
        assertEquals(2, uiState.visibleQueueFiles.size)
        assertFalse(uiState.visibleQueueFiles.any { it.fileName == "Animations.json" })
    }

    @Test
    fun isUntranslatedEnglishForRetry_targetsMissedAndFailedEnglishOnly() {
        // Missed / blank translations of English lines must be retried
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry("Hello traveler!", ""))
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry("Yes", "   "))

        // Long and short 2–3 letter English echoes must be retried
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry("I will hold it together", "I will hold it together"))
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry("Yes", "Yes"))
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry("Run", "Run"))
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry("No", "No"))
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry("\\n<Guard>Halt!", "\\n<Guard>Halt!"))

        // Already-translated Arabic lines must NOT be retried
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("I will hold it together", "سأتماسك."))
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("Yes", "نعم"))
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("Hello \\n[1]", "مرحباً \\n[1]"))
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("Welcome to Summeredge", "أهلاً بك في Summeredge"))

        // Technical tokens, pure control codes, metadata, and angle tags must NOT be retried
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("HP", "HP"))
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("MP", "MP"))
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("EXP", ""))
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("\\c[1]\\n[2]", "\\c[1]\\n[2]"))
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("<BGM: Town1>", "<BGM: Town1>"))
        assertFalse(PostCorrectionRules.isUntranslatedEnglishForRetry("???", "???"))
    }
}
