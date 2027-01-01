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

    @Test
    fun hasPartialUntranslatedEnglish_detectsRealCommonEventsFailuresWithoutFalsePositives() {
        // Real partial failures from CommonEventsAr.json (#604, #641, #1725, and (28,166..168))
        val block604Orig = "\\nd<\\n[16]>\\c[27]Damn, he's got a nice looking cock...\nWhat am I thinking?!\nI have to kill that bastard!"
        val block604Ar = "\\nd<\\n[16]>\\c[27]Damn, he's got a nice looking cock...\nماذا أفكر؟!\nI have to kill that bastard!"
        assertTrue(PostCorrectionRules.hasPartialUntranslatedEnglish(block604Orig, block604Ar))
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry(block604Orig, block604Ar))
        assertTrue(PostCorrectionRules.isSuspiciousLiteral(block604Orig, block604Ar))

        val block641Orig = "\\nd<\\n[3]>When we kiss... I can forget all this...madness...\nJust for a moment..."
        val block641Ar = "\\nd<\\n[3]>When we kiss... I can forget all this... madness...\nفقط للحظة..."
        assertTrue(PostCorrectionRules.hasPartialUntranslatedEnglish(block641Orig, block641Ar))
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry(block641Orig, block641Ar))

        val block1725Orig = "\\n<\\n[11]>Yes. I guess we can use most of the old roof to build a new one...\nBut for the second floor, we need wood for the support beams."
        val block1725Ar = "\\n<\\n[11]>نعم. I guess we can use most of the old roof to build a new one...\nBut for the second floor, we need wood for the support beams."
        assertTrue(PostCorrectionRules.hasPartialUntranslatedEnglish(block1725Orig, block1725Ar))
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry(block1725Orig, block1725Ar))
        // Single-line mixed case (line 0 alone) must also trigger
        assertTrue(
            PostCorrectionRules.hasPartialUntranslatedEnglish(
                "\\n<\\n[11]>Yes. I guess we can use most of the old roof to build a new one...",
                "\\n<\\n[11]>نعم. I guess we can use most of the old roof to build a new one..."
            )
        )

        val block28_166Orig = "\\nd<\\n[16]>\\c[27]Hopefully \\n[1] will never know...\nBut it's the only way...\nWhen it's done, I can be with \\n[1]... But my revenge comes first!"
        val block28_166Ar = "\\nd<\\n[16]>\\c[27]Hopefully \\n[1] will never know...\nBut it's the only way...\nعندما أنتهي، يمكنني أن أكون مع \\n[1]... لكن إنتقامي يأتي أولاً!"
        assertTrue(PostCorrectionRules.hasPartialUntranslatedEnglish(block28_166Orig, block28_166Ar))
        assertTrue(PostCorrectionRules.isUntranslatedEnglishForRetry(block28_166Orig, block28_166Ar))

        // Real clean Arabic translations containing proper nouns, names, or acronyms must NOT trigger
        val cleanCases = listOf(
            "When you push \\c[10]ESC\\c, you will open your menu." to "عندما تضغط على \\c[10]ESC\\c، ستفتح القائمة الخاصة بك.",
            "Only Elderwood will work for that." to "فقط Elderwood سوف يعمل من أجل ذلك.",
            "But the orcs and elves worshiped Alaira and Gromthul." to "لكن العفاريت والجان يعبدون ألايرا وGromthul.",
            "If the people here knew... *NGHhhh* \\i[84]." to "لو كان الناس هنا يعلمون... *NGHhhh* \\i[84].",
            "\\n<\\n[11]>You can make up for it with some drinks at The Fox!" to "\\n<\\n[11]>يمكنك تعويض ذلك ببعض المشروبات في The Fox!",
            "\\nd<\\n[69]>I think this is near the entrance to the Darkwood." to "\\nd<\\n[69]>أعتقد أن هذا بالقرب من مدخل Darkwood.",
            "\\nd<\\n[1]>\\n[69] found out that this must be at the entrance of the Darkwood." to "\\nd<\\n[1]>\\n[69] اكتشفت أن هذا يجب أن يكون عند مدخل Darkwood.",
            "Welcome to Summeredge" to "أهلاً بك في Summeredge",
            "Press OK to continue" to "اضغط OK للمتابعة",
            "Welcome to The Golden Dragon Inn" to "أهلاً بكم في The Golden Dragon Inn"
        )
        for ((src, dst) in cleanCases) {
            assertFalse("Unexpected partial flag for: $dst", PostCorrectionRules.hasPartialUntranslatedEnglish(src, dst))
            assertFalse("Unexpected retry flag for: $dst", PostCorrectionRules.isUntranslatedEnglishForRetry(src, dst))
        }
    }

    @Test
    fun standardEngine_usesSlEnForAsciiEnglishAndSlAutoForNonAscii() = runBlocking {
        val capturedSourceLangs = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val sl = req.url.queryParameter("sl").orEmpty()
                capturedSourceLangs.add(sl)
                val bodyJson = if (req.url.host.contains("clients5")) {
                    """["ترجمة احتياطية"]"""
                } else {
                    JSONArray().put(
                        JSONArray().put(JSONArray().put("مرحباً بك").put("src"))
                    ).toString()
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            })
            .build()

        val engine = StandardTranslatorEngine(httpClient = client)
        assertEquals("en", engine.detectGoogleSourceLang("Hello [[0]]\n~~~RG1~~~\nHow are you? QX1XQ @@2@@"))
        assertEquals("auto", engine.detectGoogleSourceLang("こんにちは [[0]]"))
        assertEquals("auto", engine.detectGoogleSourceLang("Café résumé"))

        engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(id = 1, text = "\\n<\\n[1]>Hello there!", path = emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = emptyList(),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )
        assertEquals("en", capturedSourceLangs.last())

        engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(id = 2, text = "こんにちは", path = emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = emptyList(),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )
        assertEquals("auto", capturedSourceLangs.last())
    }

    @Test
    fun standardEngine_recoversCleanCommonEventsBlock1725And28_166LineByLine() = runBlocking {
        // Load clean original blocks directly from CommonEvents.json (NOT corrupted CommonEventsArB.json)
        val jsonFile = listOf(
            java.io.File("../public/assets/aistudio/CommonEvents_ae18d56c.json"),
            java.io.File("public/assets/aistudio/CommonEvents_ae18d56c.json")
        ).firstOrNull { it.exists() }
        assertTrue("Expected clean CommonEvents_ae18d56c.json to exist", jsonFile != null)
        val root = JSONArray(jsonFile!!.readText(Charsets.UTF_8))

        val ev28List = root.getJSONObject(28).getJSONArray("list")
        val block28_166 = (166..168).joinToString("\n") {
            ev28List.getJSONObject(it).getJSONArray("parameters").getString(0)
        }
        val ev70List = root.getJSONObject(70).getJSONArray("list")
        val block1725 = (834..835).joinToString("\n") {
            ev70List.getJSONObject(it).getJSONArray("parameters").getString(0)
        }
        // Sanity check: clean block #1725 MUST include its second sentence
        assertTrue(block1725.contains("But for the second floor, we need wood for the support beams."))

        val requests = mutableListOf<Pair<String, String>>() // (sl, decoded q)
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val sl = req.url.queryParameter("sl").orEmpty()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val rawBody = buf.readUtf8()
                val q = runCatching {
                    java.net.URLDecoder.decode(rawBody.removePrefix("q="), "UTF-8")
                }.getOrDefault(rawBody)
                requests.add(sl to q)

                val out = when {
                    // Initial batched request reproduces Google's real partial-echo bug
                    q.contains("~~~RG1~~~") -> buildString {
                        append("Hopefully @@0@@ will never know...\n")
                        append("But it's the only way...\n")
                        append("عندما أنتهي، يمكنني أن أكون مع @@1@@... لكن إنتقامي يأتي أولاً!\n")
                        append("~~~RG1~~~\n")
                        append("نعم. I guess we can use most of the old roof to build a new one...\n")
                        append("But for the second floor, we need wood for the support beams.")
                    }
                    q.startsWith("Hopefully") -> "آمل ألا يعرف @@0@@ أبداً..."
                    q.startsWith("But it's the only way") -> "لكنها الطريقة الوحيدة..."
                    q.startsWith("Yes. I guess we can use most of the old roof") ->
                        "نعم. أعتقد أنه يمكننا استخدام معظم السقف القديم لبناء سقف جديد..."
                    q.startsWith("But for the second floor, we need wood for the support beams") ->
                        "لكن بالنسبة للطابق الثاني، نحتاج إلى الخشب لعوارض الدعم."
                    else -> q
                }
                val bodyJson = JSONArray().put(
                    JSONArray().put(JSONArray().put(out).put("src"))
                ).toString()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            })
            .build()

        val engine = StandardTranslatorEngine(httpClient = client)
        val res = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(
                ExtractedEntry(id = 100, text = block28_166, path = emptyList()),
                ExtractedEntry(id = 1725, text = block1725, path = emptyList())
            ),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = listOf(StandardTranslatorEngine.ENGINE_BING),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )

        assertTrue("Expected zero warnings/keptOriginal, got ${res.keptOriginalIds}", res.keptOriginalIds.isEmpty())
        assertTrue("Every Google request for English blocks should send sl=en", requests.all { it.first == "en" })

        val fixed28 = res.translated[100]!!.split('\n')
        assertEquals(3, fixed28.size)
        assertEquals("\\nd<\\n[16]>\\c[27]آمل ألا يعرف \\n[1] أبداً...", fixed28[0])
        assertEquals("لكنها الطريقة الوحيدة...", fixed28[1])
        assertEquals("عندما أنتهي، يمكنني أن أكون مع \\n[1]... لكن إنتقامي يأتي أولاً!", fixed28[2])
        // Already-good line 3 of (28,166..168) must be reused without extra retry call
        assertFalse(requests.any { it.second.startsWith("When it's done") && !it.second.contains("~~~RG1~~~") })

        val fixed1725 = res.translated[1725]!!.split('\n')
        assertEquals(2, fixed1725.size)
        assertEquals("\\n<\\n[11]>نعم. أعتقد أنه يمكننا استخدام معظم السقف القديم لبناء سقف جديد...", fixed1725[0])
        assertFalse("Must not duplicate نعم", fixed1725[0].contains("نعمنعم"))
        assertEquals("لكن بالنسبة للطابق الثاني، نحتاج إلى الخشب لعوارض الدعم.", fixed1725[1])
        assertFalse(PostCorrectionRules.hasPartialUntranslatedEnglish(block1725, res.translated[1725]!!))
        assertFalse(PostCorrectionRules.hasPartialUntranslatedEnglish(block28_166, res.translated[100]!!))
    }

    @Test
    fun finalPolishRules_spacingAfterActorVar_maleProtagonistPrompt_andIsolatedNotify() {
        // 1. Single space inserted after \n[x] or \N[x] when immediately followed by an Arabic letter
        assertEquals("\\n[68] قبل", com.example.engine.EscapeCodeMasker.ensureSpaceAfterActorVarBeforeArabic("\\n[68]قبل"))
        assertEquals("\\N[1] مرحباً", com.example.engine.EscapeCodeMasker.ensureSpaceAfterActorVarBeforeArabic("\\N[1]مرحباً"))
        assertEquals("\\n[68] قبل", PostCorrectionRules.apply("\\n[68]قبل", emptyList()))
        assertEquals("\\n[68] قبل", com.example.engine.EscapeCodeMasker.unmask("@@0@@قبل", listOf("\\n[68]")))
        // Must NOT touch already-spaced text, Arabic punctuation, or speaker tags
        assertEquals("\\n[68] قبل", com.example.engine.EscapeCodeMasker.ensureSpaceAfterActorVarBeforeArabic("\\n[68] قبل"))
        assertEquals("\\n[68]، مرحباً", com.example.engine.EscapeCodeMasker.ensureSpaceAfterActorVarBeforeArabic("\\n[68]، مرحباً"))
        assertEquals("\\n<\\n[68]>قبل", com.example.engine.EscapeCodeMasker.ensureSpaceAfterActorVarBeforeArabic("\\n<\\n[68]>قبل"))

        // 2. Gemini & OpenAI shared system + proofread prompts explicitly lock protagonist \n[1] as male
        val msaPrompt = com.example.engine.TranslationPromptHelper.buildSystemInstruction(
            TargetLanguage.ARABIC, com.example.data.ArabicDialect.MSA
        )
        val iraqiPrompt = com.example.engine.TranslationPromptHelper.buildSystemInstruction(
            TargetLanguage.ARABIC, com.example.data.ArabicDialect.IRAQI
        )
        val proofreadPrompt = com.example.engine.TranslationPromptHelper.buildProofreadSystemPrompt(
            com.example.data.ArabicDialect.MSA
        )
        assertTrue(msaPrompt.contains("\\n[1]") && msaPrompt.contains("ALWAYS male"))
        assertTrue(iraqiPrompt.contains("\\n[1]") && iraqiPrompt.contains("ALWAYS male"))
        assertTrue(proofreadPrompt.contains("\\n[1]") && proofreadPrompt.contains("ALWAYS male"))

        // 3. Notify: (code 356) entries are isolated into standalone size-1 batches without displayName or speaker leakage
        val displayName = ExtractedEntry(id = 0, text = "Town Harbor", path = emptyList(), contextTag = "map.displayName")
        val dialogue = ExtractedEntry(id = 1, text = "Hello!", path = emptyList(), contextTag = "dialogue.401")
        val notify = ExtractedEntry(
            id = 2,
            text = "Quest updated!",
            path = emptyList(),
            contextTag = "notify.356",
            speakerContext = "Guard",
            speakerGender = "female",
            listenerGender = "male"
        )
        val trailing = ExtractedEntry(id = 3, text = "Bye!", path = emptyList(), contextTag = "dialogue.401")
        val chunks = com.example.engine.GeminiTranslatorEngine.chunkEntriesForTranslation(
            entries = listOf(displayName, dialogue, notify, trailing),
            maxItems = 20
        )
        assertEquals(3, chunks.size)
        assertEquals(listOf(0, 1), chunks[0].map { it.id })
        assertEquals(listOf(2), chunks[1].map { it.id })
        assertEquals(listOf(3), chunks[2].map { it.id })

        val geminiPayload = com.example.engine.GeminiTranslatorEngine().buildRequestPayload(
            targetLanguage = TargetLanguage.ARABIC,
            items = listOf(notify),
            sourceFileName = "Map001.json"
        )
        val openAiPayload = com.example.engine.OpenAiTranslatorEngine().buildChatPayload(
            modelId = "gpt-4.1-mini",
            targetLanguage = TargetLanguage.ARABIC,
            items = listOf(notify),
            sourceFileName = "Map001.json"
        )
        assertTrue(geminiPayload.contains("isolated Notify: toast notification"))
        assertTrue(openAiPayload.contains("isolated Notify: toast notification"))
        assertFalse(geminiPayload.contains("\"speaker\":\"Guard\""))
        assertFalse(openAiPayload.contains("\"speaker\":\"Guard\""))
        assertFalse(geminiPayload.contains("\"speakerGender\""))
        assertFalse(openAiPayload.contains("\"speakerGender\""))
    }
}
