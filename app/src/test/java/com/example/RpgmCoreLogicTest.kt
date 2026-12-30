package com.example

import com.example.data.AiProvider
import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.GlossaryGender
import com.example.data.ParseResult
import com.example.data.TargetLanguage
import com.example.engine.BuiltInRpgGlossary
import com.example.engine.EscapeCodeMasker
import com.example.engine.EscapeCodeValidator
import com.example.engine.FatalTranslationException
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.GlossaryScanPayload
import com.example.engine.GlossaryTxtParser
import com.example.engine.LocalTranslatorEngine
import com.example.engine.OpenAiTranslatorEngine
import com.example.engine.PlainTextParser
import com.example.engine.RpgmJsonParser
import com.example.engine.SafZipManager
import com.example.engine.StandardTranslatorEngine
import com.example.engine.TranslationPromptHelper
import com.google.mlkit.nl.translate.TranslateLanguage
import com.example.ui.formatArabicEntriesCount
import com.example.ui.formatArabicFileProgress
import com.example.ui.formatArabicFilesCount
import com.example.ui.formatArabicSupportedFilesCount
import com.example.ui.formatArabicWarningsCount
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RpgmCoreLogicTest {

    @Test
    fun skipList_ignoresAnimationsTilesetsAndNonJson() {
        assertTrue(RpgmJsonParser.shouldSkipFile("Animations.json"))
        assertTrue(RpgmJsonParser.shouldSkipFile("Tilesets.json"))
        assertTrue(RpgmJsonParser.shouldSkipFile("readme.txt"))
        assertFalse(RpgmJsonParser.shouldSkipFile("Actors.json"))
        assertFalse(RpgmJsonParser.shouldSkipFile("Map001.json"))
    }

    @Test
    fun actorsJson_extractsOnlySafeFieldsAndPreservesNoteAndNulls() {
        val raw = """
            [
              null,
              {
                "id": 1,
                "name": "Harold",
                "nickname": "Brave",
                "profile": "A knight.",
                "note": "<notetag:123>",
                "faceName": "Actor1",
                "characterName": "Actor1"
              }
            ]
        """.trimIndent()

        val entries = RpgmJsonParser.extractEntries("Actors.json", raw)
        assertEquals(listOf("Harold", "Brave", "A knight."), entries.map { it.text })

        val injected = RpgmJsonParser.injectTranslations(
            originalJson = raw,
            entries = entries,
            translatedMap = mapOf(0 to "هارولد", 1 to "الشجاع", 2 to "فارس.")
        )
        val arr = JSONArray(injected)
        assertTrue(arr.isNull(0))
        val actor = arr.getJSONObject(1)
        assertEquals("هارولد", actor.getString("name"))
        assertEquals("الشجاع", actor.getString("nickname"))
        assertEquals("فارس.", actor.getString("profile"))
        assertEquals("<notetag:123>", actor.getString("note"))
        assertEquals("Actor1", actor.getString("faceName"))
    }

    @Test
    fun systemJson_ignoresSwitchesAndVariables() {
        val raw = """
            {
              "gameTitle": "Dark Quest",
              "currencyUnit": "G",
              "switches": ["", "DoorOpen"],
              "variables": ["", "Score"],
              "elements": ["", "Fire"],
              "terms": {
                "basic": ["Level"],
                "commands": ["Fight"],
                "params": ["Max HP"],
                "messages": { "alwaysDash": "Always Dash" }
              }
            }
        """.trimIndent()

        val entries = RpgmJsonParser.extractEntries("System.json", raw)
        val texts = entries.map { it.text }
        assertTrue(texts.contains("Dark Quest"))
        assertTrue(texts.contains("Fire"))
        assertTrue(texts.contains("Always Dash"))
        assertFalse(texts.contains("DoorOpen"))
        assertFalse(texts.contains("Score"))
    }

    @Test
    fun mapJson_mergesConsecutive401LinesAndInjectsShorterAndLongerSafely() {
        val raw = """
            {
              "displayName": "Town",
              "events": [
                null,
                {
                  "id": 1,
                  "pages": [
                    {
                      "list": [
                        { "code": 401, "indent": 1, "parameters": ["First line,"] },
                        { "code": 401, "indent": 1, "parameters": ["second line."] },
                        { "code": 401, "indent": 1, "parameters": ["Third line!"] },
                        { "code": 355, "indent": 1, "parameters": ["console.log('keep')"] },
                        { "code": 401, "indent": 0, "parameters": ["Short box"] },
                        { "code": 405, "indent": 0, "parameters": ["Scroll line"] },
                        { "code": 102, "indent": 0, "parameters": [["Yes", "No"], 1] },
                        { "code": 356, "indent": 0, "parameters": ["PluginCmd arg"] },
                        { "code": 108, "indent": 0, "parameters": ["Developer comment"] }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val entries = RpgmJsonParser.extractEntries("Map001.json", raw)
        assertEquals(
            listOf(
                "Town",
                "First line,\nsecond line.\nThird line!",
                "Short box",
                "Scroll line",
                "Yes",
                "No"
            ),
            entries.map { it.text }
        )

        // Shorter translation pads ""; longer translation appends extra code=401 keeping indent
        val injected = RpgmJsonParser.injectTranslations(
            originalJson = raw,
            entries = entries,
            translatedMap = mapOf(
                0 to "المدينة",
                1 to "السطر الأول،\nالسطر الثاني.", // 2 lines into 3 slots -> pad ""
                2 to "سطر قصير\nسطر إضافي", // 2 lines into 1 slot -> append extra 401
                3 to "تمرير",
                4 to "نعم",
                5 to "لا"
            )
        )

        val root = JSONObject(injected)
        assertEquals("المدينة", root.getString("displayName"))
        val list = root.getJSONArray("events")
            .getJSONObject(1)
            .getJSONArray("pages")
            .getJSONObject(0)
            .getJSONArray("list")

        assertEquals(10, list.length()) // 9 original + 1 appended extra 401
        assertEquals("السطر الأول،", list.getJSONObject(0).getJSONArray("parameters").getString(0))
        assertEquals("السطر الثاني.", list.getJSONObject(1).getJSONArray("parameters").getString(0))
        assertEquals("", list.getJSONObject(2).getJSONArray("parameters").getString(0))
        assertEquals(355, list.getJSONObject(3).getInt("code"))
        assertEquals("سطر قصير", list.getJSONObject(4).getJSONArray("parameters").getString(0))
        assertEquals(401, list.getJSONObject(5).getInt("code"))
        assertEquals(0, list.getJSONObject(5).getInt("indent"))
        assertEquals("سطر إضافي", list.getJSONObject(5).getJSONArray("parameters").getString(0))
        assertEquals("تمرير", list.getJSONObject(6).getJSONArray("parameters").getString(0))
        val choices = list.getJSONObject(7).getJSONArray("parameters").getJSONArray(0)
        assertEquals("نعم", choices.getString(0))
        assertEquals("لا", choices.getString(1))
    }

    @Test
    fun sanitizeArchivePath_blocksTraversal() {
        assertNull(SafZipManager.sanitizeArchivePath("../evil.json"))
        assertNull(SafZipManager.sanitizeArchivePath("data/../../etc/passwd"))
        assertNull(SafZipManager.sanitizeArchivePath("/abs/path.json"))
        assertNull(SafZipManager.sanitizeArchivePath("bad\u0000.json"))
        assertEquals("data/Map001.json", SafZipManager.sanitizeArchivePath("data\\Map001.json"))
    }

    @Test
    fun modelDiscovery_selectsFastestStableFlashLiteAndExcludesUnstableOrMediaModels() {
        val sampleModelsJson = """
            {
              "models": [
                { "name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"] },
                { "name": "models/gemini-2.0-flash", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-2.5-flash", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-2.5-flash-lite", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.0-flash-exp", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-2.5-flash-image-preview", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-2.5-flash-native-audio-dialog", "supportedGenerationMethods": ["generateContent"] }
              ]
            }
        """.trimIndent()

        val engine = GeminiTranslatorEngine()
        assertEquals("gemini-2.5-flash-lite", engine.selectBestFlashModel(sampleModelsJson))
    }

    @Test
    fun parseRetryAfterMs_parsesSecondsAndClampsSafely() {
        val engine = GeminiTranslatorEngine()
        assertEquals(5_000L, engine.parseRetryAfterMs("5"))
        assertEquals(1_000L, engine.parseRetryAfterMs("0"))
        assertEquals(60_000L, engine.parseRetryAfterMs("999"))
        assertNull(engine.parseRetryAfterMs(null))
        assertNull(engine.parseRetryAfterMs("not-a-date"))
    }

    @Test
    fun geminiPayload_includesAllFiveBlockNoneSafetySettings() {
        val engine = GeminiTranslatorEngine()
        val payload = JSONObject(
            engine.buildRequestPayload(
                targetLanguage = TargetLanguage.ARABIC,
                items = listOf(ExtractedEntry(0, "Hello", emptyList()))
            )
        )
        val settings = payload.getJSONArray("safetySettings")
        assertEquals(5, settings.length())
        val categories = mutableSetOf<String>()
        for (i in 0 until settings.length()) {
            val item = settings.getJSONObject(i)
            assertEquals("BLOCK_NONE", item.getString("threshold"))
            categories.add(item.getString("category"))
        }
        assertEquals(GeminiTranslatorEngine.SAFETY_CATEGORIES.toSet(), categories)
    }

    @Test
    fun gemini429Retry_honorsRetryAfterAndSucceeds() = runTest {
        val attempts = AtomicInteger(0)
        val waited = mutableListOf<Long>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val count = attempts.incrementAndGet()
                if (count == 1) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .addHeader("Retry-After", "1")
                        .body("""{"error":{"message":"Quota exceeded"}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    val outArr = JSONArray().put(
                        JSONObject().put("id", 0).put("text", "مرحباً")
                    )
                    val okJson = JSONObject().put(
                        "candidates",
                        JSONArray().put(
                            JSONObject()
                                .put("finishReason", "STOP")
                                .put(
                                    "content",
                                    JSONObject().put(
                                        "parts",
                                        JSONArray().put(JSONObject().put("text", outArr.toString()))
                                    )
                                )
                        )
                    ).toString()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(okJson.toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            .build()

        val engine = GeminiTranslatorEngine(mockClient)
        val result = engine.translateBatchWithFallback(
            apiKey = "test-key",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(0, "Hello", emptyList())),
            onRateLimitWaitSeconds = { waited.add(it) }
        )

        assertEquals(2, attempts.get())
        assertEquals(listOf(1L), waited)
        assertEquals("مرحباً", result.translated[0])
    }

    @Test
    fun geminiBatchSplitting_isolatesBlockedSingleLineAndContinues() = runTest {
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val bodyBuf = okio.Buffer()
                chain.request().body?.writeTo(bodyBuf)
                val reqText = bodyBuf.readUtf8()

                val responseJson = if (reqText.contains("FORBIDDEN_LINE")) {
                    """{"promptFeedback":{"blockReason":"PROHIBITED_CONTENT"}}"""
                } else {
                    val reqJson = JSONObject(reqText)
                    val userText = reqJson.getJSONArray("contents")
                        .getJSONObject(0)
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .getString("text")
                    val arrStart = userText.indexOf('[')
                    val inputArr = JSONArray(userText.substring(arrStart))
                    val outArr = JSONArray()
                    for (i in 0 until inputArr.length()) {
                        val item = inputArr.getJSONObject(i)
                        outArr.put(
                            JSONObject()
                                .put("id", item.getInt("id"))
                                .put("text", "AR:${item.getString("text")}")
                        )
                    }
                    JSONObject().put(
                        "candidates",
                        JSONArray().put(
                            JSONObject()
                                .put("finishReason", "STOP")
                                .put(
                                    "content",
                                    JSONObject().put(
                                        "parts",
                                        JSONArray().put(JSONObject().put("text", outArr.toString()))
                                    )
                                )
                        )
                    ).toString()
                }

                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(responseJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = GeminiTranslatorEngine(mockClient)
        val batch = listOf(
            ExtractedEntry(0, "Line 0", emptyList()),
            ExtractedEntry(1, "FORBIDDEN_LINE", emptyList()),
            ExtractedEntry(2, "Line 2", emptyList())
        )

        val result = engine.translateBatchWithFallback(
            apiKey = "test-key",
            targetLanguage = TargetLanguage.ARABIC,
            batch = batch
        )

        assertTrue(result.hadSplitFallback)
        assertEquals("AR:Line 0", result.translated[0])
        assertEquals("FORBIDDEN_LINE", result.translated[1])
        assertEquals("AR:Line 2", result.translated[2])
        assertEquals(setOf(1), result.keptOriginalIds)
    }

    @Test
    fun mapJson_extractsSpeaker101_grouped405_andActorChange320_324_325() {
        val raw = """
            {
              "displayName": "",
              "events": [
                {
                  "id": 1,
                  "pages": [
                    {
                      "list": [
                        { "code": 101, "indent": 0, "parameters": ["Actor1", 0, 0, 2, "Elena"] },
                        { "code": 401, "indent": 0, "parameters": ["Hello traveler!"] },
                        { "code": 405, "indent": 0, "parameters": ["Line A"] },
                        { "code": 405, "indent": 0, "parameters": ["Line B"] },
                        { "code": 320, "indent": 0, "parameters": [1, "New Hero"] },
                        { "code": 324, "indent": 0, "parameters": [1, "The Swift"] },
                        { "code": 325, "indent": 0, "parameters": [1, "Updated bio."] },
                        { "code": 357, "indent": 0, "parameters": ["Plugin", "Cmd", "desc", {}] },
                        { "code": 655, "indent": 0, "parameters": ["var x = 1;"] }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val entries = RpgmJsonParser.extractEntries("Map002.json", raw)
        assertEquals(
            listOf(
                "Elena",
                "Hello traveler!",
                "Line A\nLine B",
                "New Hero",
                "The Swift",
                "Updated bio."
            ),
            entries.map { it.text }
        )

        val injected = RpgmJsonParser.injectTranslations(
            originalJson = raw,
            entries = entries,
            translatedMap = mapOf(
                0 to "إلينا",
                1 to "مرحباً أيها المسافر!",
                2 to "سطر أ\nسطر ب\nسطر ج", // Extra line must keep code=405
                3 to "بطل جديد",
                4 to "السريع",
                5 to "سيرة محدثة."
            )
        )

        val list = JSONObject(injected)
            .getJSONArray("events")
            .getJSONObject(0)
            .getJSONArray("pages")
            .getJSONObject(0)
            .getJSONArray("list")

        assertEquals(10, list.length()) // 9 original + 1 extra 405
        assertEquals("إلينا", list.getJSONObject(0).getJSONArray("parameters").getString(4))
        assertEquals("مرحباً أيها المسافر!", list.getJSONObject(1).getJSONArray("parameters").getString(0))
        assertEquals(405, list.getJSONObject(2).getInt("code"))
        assertEquals("سطر أ", list.getJSONObject(2).getJSONArray("parameters").getString(0))
        assertEquals(405, list.getJSONObject(3).getInt("code"))
        assertEquals("سطر ب", list.getJSONObject(3).getJSONArray("parameters").getString(0))
        assertEquals(405, list.getJSONObject(4).getInt("code"))
        assertEquals("سطر ج", list.getJSONObject(4).getJSONArray("parameters").getString(0))
        assertEquals("بطل جديد", list.getJSONObject(5).getJSONArray("parameters").getString(1))
        assertEquals("السريع", list.getJSONObject(6).getJSONArray("parameters").getString(1))
        assertEquals("سيرة محدثة.", list.getJSONObject(7).getJSONArray("parameters").getString(1))
        assertEquals(357, list.getJSONObject(8).getInt("code"))
        assertEquals(655, list.getJSONObject(9).getInt("code"))
    }

    @Test
    fun modelDiscovery_returnsRankedStableFlashChain() {
        val sampleModelsJson = """
            {
              "models": [
                { "name": "models/gemini-2.0-flash", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-2.5-flash", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-2.5-flash-lite", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-2.0-flash-lite", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-2.5-flash-preview", "supportedGenerationMethods": ["generateContent"] }
              ]
            }
        """.trimIndent()

        val engine = GeminiTranslatorEngine()
        assertEquals(
            listOf(
                "gemini-2.5-flash-lite",
                "gemini-2.5-flash",
                "gemini-2.0-flash-lite",
                "gemini-2.0-flash"
            ),
            engine.selectRankedFlashModels(sampleModelsJson)
        )
    }

    @Test
    fun gemini503HighDemand_automaticallyFailsOverToNextFlashModel() = runTest {
        val requestedUrls = mutableListOf<String>()
        val switchedModels = mutableListOf<String>()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                requestedUrls.add(url)
                if (url.contains("gemini-2.5-flash-lite")) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body(
                            """{"error":{"message":"This model is currently experiencing high demand."}}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                } else {
                    val outArr = JSONArray().put(
                        JSONObject().put("id", 0).put("text", "أهلاً")
                    )
                    val okJson = JSONObject().put(
                        "candidates",
                        JSONArray().put(
                            JSONObject()
                                .put("finishReason", "STOP")
                                .put(
                                    "content",
                                    JSONObject().put(
                                        "parts",
                                        JSONArray().put(JSONObject().put("text", outArr.toString()))
                                    )
                                )
                        )
                    ).toString()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(okJson.toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            .build()

        val engine = GeminiTranslatorEngine(mockClient)
        val result = engine.translateBatchWithFallback(
            apiKey = "test-key",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(0, "Hi", emptyList())),
            modelId = "gemini-2.5-flash-lite",
            fallbackModels = listOf("gemini-2.5-flash"),
            onModelSwitched = { switchedModels.add(it) }
        )

        assertEquals("أهلاً", result.translated[0])
        assertEquals(listOf("gemini-2.5-flash"), switchedModels)
        assertTrue(requestedUrls.any { it.contains("gemini-2.5-flash-lite") })
        assertTrue(requestedUrls.any { it.contains("gemini-2.5-flash:") })
    }

    @Test
    fun mapJson_extractsMousePluginHoverLabelsAndPreservesOtherComments() {
        val raw = """
            {
              "displayName": "",
              "events": [
                {
                  "id": 1,
                  "pages": [
                    {
                      "list": [
                        { "code": 108, "indent": 0, "parameters": ["<mouse talk 0 2 Townswoman>"] },
                        { "code": 108, "indent": 0, "parameters": ["<mouse exit Travel to Summeredge>"] },
                        { "code": 108, "indent": 0, "parameters": ["<mouse touch Records>"] },
                        { "code": 108, "indent": 0, "parameters": ["MOUSE NAME Sibling"] },
                        { "code": 108, "indent": 0, "parameters": ["<mouse exit>"] },
                        { "code": 108, "indent": 0, "parameters": ["<mouse fight>"] },
                        { "code": 108, "indent": 0, "parameters": ["<Compass Icon: 975>"] },
                        { "code": 108, "indent": 0, "parameters": ["<mmDisplay>"] },
                        { "code": 108, "indent": 0, "parameters": ["<collider:box,48,48,0,0>"] },
                        { "code": 108, "indent": 0, "parameters": ["MOUSE ICON 48"] },
                        { "code": 108, "indent": 0, "parameters": ["MOUSE START"] },
                        { "code": 108, "indent": 0, "parameters": ["<mouse talk 0 2>"] }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val entries = RpgmJsonParser.extractEntries("Map002.json", raw)
        assertEquals(
            listOf("Townswoman", "Travel to Summeredge", "Records", "Sibling"),
            entries.map { it.text }
        )

        val injected = RpgmJsonParser.injectTranslations(
            originalJson = raw,
            entries = entries,
            translatedMap = mapOf(
                0 to "سيدة البلدة",
                1 to "السفر إلى سامر إيدج",
                2 to "السجلات",
                3 to "الشقيق"
            )
        )

        val list = JSONObject(injected)
            .getJSONArray("events")
            .getJSONObject(0)
            .getJSONArray("pages")
            .getJSONObject(0)
            .getJSONArray("list")

        assertEquals("<mouse talk 0 2 سيدة البلدة>", list.getJSONObject(0).getJSONArray("parameters").getString(0))
        assertEquals("<mouse exit السفر إلى سامر إيدج>", list.getJSONObject(1).getJSONArray("parameters").getString(0))
        assertEquals("<mouse touch السجلات>", list.getJSONObject(2).getJSONArray("parameters").getString(0))
        assertEquals("MOUSE NAME الشقيق", list.getJSONObject(3).getJSONArray("parameters").getString(0))
        // Untouched technical comments
        assertEquals("<mouse exit>", list.getJSONObject(4).getJSONArray("parameters").getString(0))
        assertEquals("<mouse fight>", list.getJSONObject(5).getJSONArray("parameters").getString(0))
        assertEquals("<Compass Icon: 975>", list.getJSONObject(6).getJSONArray("parameters").getString(0))
        assertEquals("<mmDisplay>", list.getJSONObject(7).getJSONArray("parameters").getString(0))
        assertEquals("<collider:box,48,48,0,0>", list.getJSONObject(8).getJSONArray("parameters").getString(0))
        assertEquals("MOUSE ICON 48", list.getJSONObject(9).getJSONArray("parameters").getString(0))
        assertEquals("MOUSE START", list.getJSONObject(10).getJSONArray("parameters").getString(0))
        assertEquals("<mouse talk 0 2>", list.getJSONObject(11).getJSONArray("parameters").getString(0))
    }

    @Test
    fun chunkEntriesForTranslation_splitsLongParagraphsByCharBudget() {
        val entries = listOf(
            ExtractedEntry(0, "a".repeat(1_800), emptyList()),
            ExtractedEntry(1, "b".repeat(1_800), emptyList()),
            ExtractedEntry(2, "c".repeat(4_200), emptyList()),
            ExtractedEntry(3, "short", emptyList())
        )

        val chunks = GeminiTranslatorEngine.chunkEntriesForTranslation(
            entries = entries,
            maxItems = 25,
            maxChars = 3_500
        )

        assertEquals(listOf(listOf(0), listOf(1), listOf(2), listOf(3)), chunks.map { c -> c.map { it.id } })
    }

    @Test
    fun geminiPayload_systemInstructionPreservesPluginControlCodes() {
        val engine = GeminiTranslatorEngine()
        val payload = JSONObject(
            engine.buildRequestPayload(
                targetLanguage = TargetLanguage.ARABIC,
                items = listOf(ExtractedEntry(0, "\\auto \\msgevent[33]Hello", emptyList()))
            )
        )
        val instructionText = payload
            .getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")

        assertTrue(instructionText.contains("\\auto"))
        assertTrue(instructionText.contains("\\msgevent[n]"))
    }

    @Test
    fun mapJson_extractsNotifyPluginCommandsAndIgnoresOtherPluginCommands() {
        val raw = """
            {
              "displayName": "\\*\\n[7]\\n's House",
              "events": [
                {
                  "id": 1,
                  "pages": [
                    {
                      "list": [
                        { "code": 356, "indent": 0, "parameters": ["Notify: \\c[18]You don't know how to use the lockpick."] },
                        { "code": 356, "indent": 0, "parameters": ["Notify: \\c[11]\\i[1392]\\n[3]'s affection increases!"] },
                        { "code": 356, "indent": 0, "parameters": ["Notify: 12345"] },
                        { "code": 356, "indent": 0, "parameters": ["CallEvent 80, Map 36, Page 1"] },
                        { "code": 356, "indent": 0, "parameters": ["Quest 4 Fail Objective 1"] },
                        { "code": 356, "indent": 0, "parameters": ["BUST LEFT FALSE"] },
                        { "code": 356, "indent": 0, "parameters": ["HideChoice 3"] },
                        { "code": 356, "indent": 0, "parameters": ["DisableChoice 1"] },
                        { "code": 356, "indent": 0, "parameters": ["PopUp Icon -1 116 XP 80 1"] }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val entries = RpgmJsonParser.extractEntries("Map006.json", raw)
        assertEquals(
            listOf(
                "\\*\\n[7]\\n's House",
                "\\c[18]You don't know how to use the lockpick.",
                "\\c[11]\\i[1392]\\n[3]'s affection increases!",
                "XP"
            ),
            entries.map { it.text }
        )

        val injected = RpgmJsonParser.injectTranslations(
            originalJson = raw,
            entries = entries,
            translatedMap = mapOf(
                0 to "منزل \\*\\n[7]\\n",
                1 to "\\c[18]لا تعرف كيف تستخدم\nأداة فتح الأقفال.",
                2 to "\\c[11]\\i[1392]ازدادت مودة \\n[3]!",
                3 to "نقاط خبرة"
            )
        )

        val root = JSONObject(injected)
        assertEquals("منزل \\*\\n[7]\\n", root.getString("displayName"))
        val list = root.getJSONArray("events")
            .getJSONObject(0)
            .getJSONArray("pages")
            .getJSONObject(0)
            .getJSONArray("list")

        assertEquals(
            "Notify: \\c[18]لا تعرف كيف تستخدم أداة فتح الأقفال.",
            list.getJSONObject(0).getJSONArray("parameters").getString(0)
        )
        assertEquals(
            "Notify: \\c[11]\\i[1392]ازدادت مودة \\n[3]!",
            list.getJSONObject(1).getJSONArray("parameters").getString(0)
        )
        // Untouched plugin commands
        assertEquals("Notify: 12345", list.getJSONObject(2).getJSONArray("parameters").getString(0))
        assertEquals("CallEvent 80, Map 36, Page 1", list.getJSONObject(3).getJSONArray("parameters").getString(0))
        assertEquals("Quest 4 Fail Objective 1", list.getJSONObject(4).getJSONArray("parameters").getString(0))
        assertEquals("BUST LEFT FALSE", list.getJSONObject(5).getJSONArray("parameters").getString(0))
        assertEquals("HideChoice 3", list.getJSONObject(6).getJSONArray("parameters").getString(0))
        assertEquals("DisableChoice 1", list.getJSONObject(7).getJSONArray("parameters").getString(0))
        // PopUp Icon keeps exact leading & trailing numeric params and spacing
        assertEquals("PopUp Icon -1 116 نقاط خبرة 80 1", list.getJSONObject(8).getJSONArray("parameters").getString(0))
    }

    @Test
    fun geminiPayload_systemInstructionCoversNameBoxesAndNewGameControlCodes() {
        val engine = GeminiTranslatorEngine()
        val payload = JSONObject(
            engine.buildRequestPayload(
                targetLanguage = TargetLanguage.ARABIC,
                items = listOf(ExtractedEntry(0, "\\n<Mercenary>\\fiHello\\c \\ii[120]", emptyList()))
            )
        )
        val instructionText = payload
            .getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")

        assertTrue(instructionText.contains("\\n<...>"))
        assertTrue(instructionText.contains("\\nd<...>"))
        assertTrue(instructionText.contains("\\nt<...>"))
        assertTrue(instructionText.contains("\\ii[n]"))
        assertTrue(instructionText.contains("\\ia[n]"))
        assertTrue(instructionText.contains("\\is[n]"))
        assertTrue(instructionText.contains("\\m[n]"))
        assertTrue(instructionText.contains("\\fi"))
        assertTrue(instructionText.contains("\\fb"))
        assertTrue(instructionText.contains("\\BST[n,name]"))
        assertTrue(instructionText.contains("\\*"))
    }

    @Test
    fun deduplicateEntries_groupsIdenticalTextsAndMapsAllIds() {
        val entries = listOf(
            ExtractedEntry(0, "Leave", emptyList()),
            ExtractedEntry(1, "Hello", emptyList()),
            ExtractedEntry(2, "Leave", emptyList()),
            ExtractedEntry(3, "Continue", emptyList()),
            ExtractedEntry(4, "Leave", emptyList()),
            ExtractedEntry(5, "Hello", emptyList())
        )

        val deduped = GeminiTranslatorEngine.deduplicateEntries(entries)
        assertEquals(listOf(0, 1, 3), deduped.representatives.map { it.id })
        assertEquals(listOf(0, 2, 4), deduped.idsByText["Leave"])
        assertEquals(listOf(1, 5), deduped.idsByText["Hello"])
        assertEquals(listOf(3), deduped.idsByText["Continue"])
    }

    @Test
    fun parseEntries_supportsSuffixedFilenamesAndStripsUtf8Bom() {
        val mapWithBom = "\uFEFF" + """
            {
              "displayName": "Harbor",
              "events": [
                null,
                {
                  "id": 1,
                  "pages": [
                    {
                      "list": [
                        { "code": 401, "indent": 0, "parameters": ["Welcome aboard!"] }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val actorsWithBom = "\uFEFF" + """
            [
              null,
              { "id": 1, "name": "Alden", "nickname": "", "profile": "A sailor." }
            ]
        """.trimIndent()

        val systemWithBom = "\uFEFF" + """
            {
              "gameTitle": "Sea Tale",
              "currencyUnit": "G"
            }
        """.trimIndent()

        assertFalse(RpgmJsonParser.shouldSkipFile("Map001-En.json"))
        assertFalse(RpgmJsonParser.shouldSkipFile("Actors_EN.json"))
        assertFalse(RpgmJsonParser.shouldSkipFile("System-ja.json"))

        val mapRes = RpgmJsonParser.parseEntries("Map001-En.json", mapWithBom)
        assertTrue(mapRes is ParseResult.Success)
        assertEquals(listOf("Harbor", "Welcome aboard!"), (mapRes as ParseResult.Success).entries.map { it.text })

        val actorsRes = RpgmJsonParser.parseEntries("Actors_EN.json", actorsWithBom)
        assertTrue(actorsRes is ParseResult.Success)
        assertEquals(listOf("Alden", "A sailor."), (actorsRes as ParseResult.Success).entries.map { it.text })

        val systemRes = RpgmJsonParser.parseEntries("System-ja.json", systemWithBom)
        assertTrue(systemRes is ParseResult.Success)
        assertEquals(listOf("Sea Tale", "G"), (systemRes as ParseResult.Success).entries.map { it.text })
    }

    @Test
    fun parseEntries_returnsExplicitErrorForMalformedJsonAndNoTextForEmptyValidFiles() {
        val malformed = RpgmJsonParser.parseEntries("Map001-En.json", "{ \"displayName\": \"Broken\"")
        assertTrue(malformed is ParseResult.Error)
        assertTrue((malformed as ParseResult.Error).reason.isNotBlank())

        val wrongRoot = RpgmJsonParser.parseEntries("Actors.json", """{ "not": "an array" }""")
        assertTrue(wrongRoot is ParseResult.Error)

        val blankFile = RpgmJsonParser.parseEntries("Map002.json", "   \n  ")
        assertTrue(blankFile is ParseResult.Error)

        val validEmptyMap = RpgmJsonParser.parseEntries("Map003.json", """{ "displayName": "", "events": [] }""")
        assertEquals(ParseResult.NoText, validEmptyMap)

        val skippedAnim = RpgmJsonParser.parseEntries("Animations.json", "[]")
        assertEquals(ParseResult.NoText, skippedAnim)
    }

    @Test
    fun mapJson_syncs402ChoiceBranchMirrorsWithTranslated102() {
        val raw = """
            {
              "displayName": "",
              "events": [
                {
                  "id": 1,
                  "pages": [
                    {
                      "list": [
                        { "code": 102, "indent": 0, "parameters": [["Yes", "No"], 1] },
                        { "code": 402, "indent": 0, "parameters": [0, "Yes"] },
                        { "code": 402, "indent": 0, "parameters": [1, "No"] },
                        { "code": 402, "indent": 0, "parameters": [2, "DifferentLabel"] }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val entries = RpgmJsonParser.extractEntries("Map005.json", raw)
        assertEquals(listOf("Yes", "No"), entries.map { it.text })

        val injected = RpgmJsonParser.injectTranslations(
            originalJson = raw,
            entries = entries,
            translatedMap = mapOf(0 to "نعم", 1 to "لا")
        )
        val list = JSONObject(injected)
            .getJSONArray("events")
            .getJSONObject(0)
            .getJSONArray("pages")
            .getJSONObject(0)
            .getJSONArray("list")

        val choices = list.getJSONObject(0).getJSONArray("parameters").getJSONArray(0)
        assertEquals("نعم", choices.getString(0))
        assertEquals("لا", choices.getString(1))
        assertEquals("نعم", list.getJSONObject(1).getJSONArray("parameters").getString(1))
        assertEquals("لا", list.getJSONObject(2).getJSONArray("parameters").getString(1))
        assertEquals("DifferentLabel", list.getJSONObject(3).getJSONArray("parameters").getString(1))
    }

    @Test
    fun mapJson_optionalScriptSetNameToggleExtractsAndEscapesSafely() {
        val raw = """
            {
              "displayName": "",
              "events": [
                {
                  "id": 1,
                  "pages": [
                    {
                      "list": [
                        { "code": 355, "indent": 0, "parameters": ["${'$'}gameActors.actor(1).setName(\"Knight\")"] },
                        { "code": 655, "indent": 0, "parameters": ["${'$'}gameActors.actor(2).setName(\"Mage\")"] },
                        { "code": 355, "indent": 0, "parameters": ["var x = 1 + 2;"] }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val offEntries = RpgmJsonParser.extractEntries("Map006.json", raw, includeScriptSetNames = false)
        assertTrue(offEntries.isEmpty())

        val onEntries = RpgmJsonParser.extractEntries("Map006.json", raw, includeScriptSetNames = true)
        assertEquals(listOf("Knight", "Mage"), onEntries.map { it.text })
        assertTrue(onEntries.all { it.isScriptLiteral })

        val injected = RpgmJsonParser.injectTranslations(
            originalJson = raw,
            entries = onEntries,
            translatedMap = mapOf(0 to "الفارس \"الأول\"", 1 to "الساحرة")
        )
        val list = JSONObject(injected)
            .getJSONArray("events")
            .getJSONObject(0)
            .getJSONArray("pages")
            .getJSONObject(0)
            .getJSONArray("list")

        assertEquals(
            "${'$'}gameActors.actor(1).setName(\"الفارس \\\"الأول\\\"\")",
            list.getJSONObject(0).getJSONArray("parameters").getString(0)
        )
        assertEquals(
            "${'$'}gameActors.actor(2).setName(\"الساحرة\")",
            list.getJSONObject(1).getJSONArray("parameters").getString(0)
        )
        assertEquals("var x = 1 + 2;", list.getJSONObject(2).getJSONArray("parameters").getString(0))
    }

    @Test
    fun escapeCodeValidator_validatesNameBoxesAndFlagsMismatchedCodes() {
        val valid = EscapeCodeValidator.validate(
            source = "\\n<Mercenary>\\fiHello \\n[3]! \\c[2]Take \\ii[12]\\c",
            translated = "\\n<مرتزق>\\fiأهلاً \\n[3]! \\c[2]خذ \\ii[12]\\c"
        )
        assertTrue(valid.isValid)

        val validNested = EscapeCodeValidator.validate(
            source = "\\n<King \\n[37]>Welcome.",
            translated = "\\n<الملك \\n[37]>مرحباً."
        )
        assertTrue(validNested.isValid)

        val missingCodes = EscapeCodeValidator.validate(
            source = "\\n[3] found \\i[10] and \\c[2]gold\\c \\fi\\fb",
            translated = "وجد \\i[10] وذهباً \\c[0] \\fi"
        )
        assertFalse(missingCodes.isValid)
        assertTrue(missingCodes.missingCodes.containsKey("\\n[3]"))
        assertTrue(missingCodes.missingCodes.containsKey("\\c[2]"))
        assertTrue(missingCodes.missingCodes.containsKey("\\c"))
        assertTrue(missingCodes.missingCodes.containsKey("\\fb"))
        assertTrue(missingCodes.extraCodes.containsKey("\\c[0]"))

        val missingNestedVar = EscapeCodeValidator.validate(
            source = "\\n<King \\n[37]>Hello",
            translated = "\\n<الملك>أهلاً"
        )
        assertFalse(missingNestedVar.isValid)
        assertTrue(missingNestedVar.missingCodes.containsKey("\\n[37]"))
    }

    @Test
    fun geminiPayload_includesUpgradedArabicRulesAndInjectedGlossary() {
        val engine = GeminiTranslatorEngine()
        val glossary = listOf(
            GlossaryEntry(
                key = "\\n[3]",
                originalName = "Mayor",
                arabicName = "العمدة",
                gender = GlossaryGender.MALE,
                hasAl = true
            ),
            GlossaryEntry(
                key = "Tavern",
                originalName = "Tavern",
                arabicName = "الحانة",
                gender = GlossaryGender.UNKNOWN,
                hasAl = true
            )
        )
        val payload = JSONObject(
            engine.buildRequestPayload(
                targetLanguage = TargetLanguage.ARABIC,
                items = listOf(
                    ExtractedEntry(
                        id = 0,
                        text = "Hey! \\n[3] went to the Tavern.",
                        path = emptyList(),
                        speakerContext = "Guard",
                        contextTag = "map.dialogue"
                    )
                ),
                glossary = glossary
            )
        )

        val instruction = payload
            .getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")

        assertTrue(instruction.contains("فصحى حوارية"))
        assertTrue(instruction.contains("hasAl"))
        assertTrue(instruction.contains("مساءً"))
        assertTrue(instruction.contains("..."))
        assertTrue(instruction.contains("منتصف الليل"))
        assertTrue(instruction.contains("Hey"))
        assertTrue(instruction.contains("هي"))

        val userText = payload
            .getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")

        assertTrue(userText.contains("AUTO-GLOSSARY"))
        assertTrue(userText.contains("\\n[3]"))
        assertTrue(userText.contains("العمدة"))
        assertTrue(userText.contains("hasAl=true"))
        assertTrue(userText.contains("gender=male"))
        assertTrue(userText.contains("Guard"))
    }

    @Test
    fun parseGlossaryResponse_andCollectGlossarySamples_workProperly() {
        val actorsJson = """
            [
              null,
              { "id": 3, "name": "Elena", "profile": "She is a skilled mage." }
            ]
        """.trimIndent()
        val mapInfosJson = """
            [
              null,
              { "id": 1, "name": "Drunken Fox Tavern" }
            ]
        """.trimIndent()
        val mapJson = """
            {
              "displayName": "Town Square",
              "events": [
                {
                  "id": 1,
                  "pages": [
                    {
                      "list": [
                        { "code": 101, "indent": 0, "parameters": ["Actor1", 0, 0, 2, "Mayor"] },
                        { "code": 401, "indent": 0, "parameters": ["\\n<Mercenary>She told \\n[3] to hurry."] }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val scan = RpgmJsonParser.collectGlossarySamples(
            listOf(
                "Actors-En.json" to actorsJson,
                "MapInfos.json" to mapInfosJson,
                "Map001-En.json" to mapJson
            )
        )
        assertFalse(scan.isEmpty())
        assertEquals(1, scan.actorHints.size)
        assertEquals("Elena", scan.actorHints[0].name)
        assertTrue(scan.placeNames.contains("Drunken Fox Tavern"))
        assertTrue(scan.placeNames.contains("Town Square"))
        assertTrue(scan.speakerTags.contains("Mayor"))
        assertTrue(scan.speakerTags.any { it.contains("Mercenary") })
        assertTrue(scan.contextSnippets.any { it.contains("\\n[3]") })

        val glossaryArr = JSONArray()
            .put(
                JSONObject()
                    .put("key", "\\n[3]")
                    .put("originalName", "Elena")
                    .put("arabicName", "إلينا")
                    .put("gender", "female")
                    .put("hasAl", false)
            )
            .put(
                JSONObject()
                    .put("key", "Mayor")
                    .put("originalName", "Mayor")
                    .put("arabicName", "العمدة")
                    .put("gender", "male")
                    .put("hasAl", true)
            )
        val body = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", glossaryArr.toString()))
                    )
                )
            )
        ).toString()

        val parsed = GeminiTranslatorEngine().parseGlossaryResponse(body)
        assertEquals(2, parsed.size)
        assertEquals(GlossaryGender.FEMALE, parsed[0].gender)
        assertFalse(parsed[0].hasAl)
        assertEquals("العمدة", parsed[1].arabicName)
        assertEquals(GlossaryGender.MALE, parsed[1].gender)
        assertTrue(parsed[1].hasAl)
    }

    @Test
    fun arabicPluralizationHelpers_formatCountsAccurately() {
        assertEquals("0 ملفات JSON", formatArabicFilesCount(0))
        assertEquals("ملف JSON واحد", formatArabicFilesCount(1))
        assertEquals("ملفا JSON", formatArabicFilesCount(2))
        assertEquals("10 ملفات JSON", formatArabicFilesCount(10))
        assertEquals("11 ملفاً JSON", formatArabicFilesCount(11))

        assertEquals("0 نصوص", formatArabicEntriesCount(0))
        assertEquals("نص واحد", formatArabicEntriesCount(1))
        assertEquals("نصان", formatArabicEntriesCount(2))
        assertEquals("7 نصوص", formatArabicEntriesCount(7))
        assertEquals("169 نصاً", formatArabicEntriesCount(169))

        assertEquals("سطر واحد أُبقي أصلياً", formatArabicWarningsCount(1))
        assertEquals("سطران أُبقيا أصليين", formatArabicWarningsCount(2))
        assertEquals("5 أسطر أُبقيت أصلية", formatArabicWarningsCount(5))
        assertEquals("12 سطراً أُبقي أصلياً", formatArabicWarningsCount(12))

        assertEquals("12 / 169 نصاً", formatArabicFileProgress(12, 169))

        assertEquals("3 ملفات TXT", formatArabicSupportedFilesCount(3, hasJson = false, hasTxt = true))
        assertEquals("ملفا JSON", formatArabicSupportedFilesCount(2, hasJson = true, hasTxt = false))
        assertEquals("5 ملفات", formatArabicSupportedFilesCount(5, hasJson = true, hasTxt = true))
    }

    @Test
    fun plainTextParser_stripsBomPreservesLineEndingsIndentationAndSeparators() {
        val raw = "\uFEFF  Hello world!  \r\n\r\n---\r\nHero: Welcome \\n[1].\r\n12345\r\n"
        val res = PlainTextParser.parseEntries("story.txt", raw)
        assertTrue(res is ParseResult.Success)
        val entries = (res as ParseResult.Success).entries
        assertEquals(listOf("Hello world!", "Hero: Welcome \\n[1]."), entries.map { it.text })
        assertEquals("Hero", entries[1].speakerContext)

        val injected = PlainTextParser.injectTranslations(
            originalText = raw,
            entries = entries,
            translatedMap = mapOf(
                0 to "مرحباً بالعالم!",
                1 to "البطل: أهلاً \\n[1].\nسطر إضافي"
            )
        )
        assertEquals(
            "  مرحباً بالعالم!  \r\n\r\n---\r\nالبطل: أهلاً \\n[1]. سطر إضافي\r\n12345\r\n",
            injected
        )
    }

    @Test
    fun plainTextParser_handlesEmptyNoTextAndGlossarySamples() {
        assertTrue(PlainTextParser.parseEntries("empty.txt", "   \n  ") is ParseResult.Error)
        assertEquals(ParseResult.NoText, PlainTextParser.parseEntries("lines.txt", "---\n===\n12345\n"))
        assertEquals(ParseResult.NoText, PlainTextParser.parseEntries("Map001.json", "{}"))

        val scan = PlainTextParser.collectGlossarySamples(
            listOf(
                "dialogue.txt" to "Elena: She told \\n[3] to wait.\n\\n<Guard>Stop right there!"
            )
        )
        assertFalse(scan.isEmpty())
        assertTrue(scan.speakerTags.contains("Elena"))
        assertTrue(scan.speakerTags.any { it.contains("Guard") })
        assertTrue(scan.contextSnippets.any { it.contains("\\n[3]") })
    }

    @Test
    fun aiProvider_fromRaw_parsesAllProvidersAndDefaultsToLocal() {
        assertEquals(AiProvider.LOCAL, AiProvider.fromRaw("local"))
        assertEquals(AiProvider.LOCAL, AiProvider.fromRaw("LOCAL"))
        assertEquals(AiProvider.STANDARD, AiProvider.fromRaw("standard"))
        assertEquals(AiProvider.OPENAI, AiProvider.fromRaw("openai"))
        assertEquals(AiProvider.OPENAI, AiProvider.fromRaw("OPENAI"))
        assertEquals(AiProvider.GEMINI, AiProvider.fromRaw("gemini"))
        assertEquals(AiProvider.LOCAL, AiProvider.fromRaw("unknown"))
        assertEquals(AiProvider.LOCAL, AiProvider.fromRaw(null))
        assertFalse(AiProvider.LOCAL.requiresApiKey)
        assertFalse(AiProvider.STANDARD.requiresApiKey)
        assertTrue(AiProvider.GEMINI.requiresApiKey)
        assertTrue(AiProvider.OPENAI.requiresApiKey)
    }

    @Test
    fun openAiModelDiscovery_filtersNonChatModelsAndRanksPreferredOnesFirst() {
        val sampleModelsJson = """
            {
              "data": [
                { "id": "whisper-1" },
                { "id": "tts-1-hd" },
                { "id": "dall-e-3" },
                { "id": "text-embedding-3-large" },
                { "id": "gpt-image-1" },
                { "id": "gpt-4o-audio-preview" },
                { "id": "gpt-4o-realtime-preview" },
                { "id": "gpt-3.5-turbo" },
                { "id": "gpt-4o-mini-2024-07-18" },
                { "id": "gpt-4o-mini" },
                { "id": "gpt-4.1-mini" },
                { "id": "gpt-4o" }
              ]
            }
        """.trimIndent()

        val ranked = OpenAiTranslatorEngine().selectRankedOpenAiModels(sampleModelsJson)
        assertEquals(
            listOf(
                "gpt-4.1-mini",
                "gpt-4o-mini",
                "gpt-4o",
                "gpt-4o-mini-2024-07-18",
                "gpt-3.5-turbo"
            ),
            ranked
        )
    }

    @Test
    fun openAiBuildChatPayload_usesStrictObjectSchemaAndSkipsTemperatureOnReasoningModels() {
        val engine = OpenAiTranslatorEngine()
        val items = listOf(ExtractedEntry(0, "Hello \\n[1]", emptyList()))

        val miniPayload = JSONObject(engine.buildChatPayload("gpt-4o-mini", TargetLanguage.ARABIC, items))
        assertEquals(0.2, miniPayload.getDouble("temperature"), 0.001)
        val responseFormat = miniPayload.getJSONObject("response_format")
        assertEquals("json_schema", responseFormat.getString("type"))
        val jsonSchema = responseFormat.getJSONObject("json_schema")
        assertTrue(jsonSchema.getBoolean("strict"))
        val rootSchema = jsonSchema.getJSONObject("schema")
        assertEquals("object", rootSchema.getString("type"))
        assertFalse(rootSchema.getBoolean("additionalProperties"))
        assertTrue(rootSchema.getJSONObject("properties").has("items"))

        val gpt5Payload = JSONObject(engine.buildChatPayload("gpt-5-mini", TargetLanguage.ARABIC, items))
        assertFalse(gpt5Payload.has("temperature"))

        val o3Payload = JSONObject(engine.buildChatPayload("o3-mini", TargetLanguage.ARABIC, items))
        assertFalse(o3Payload.has("temperature"))
    }

    @Test
    fun openAiParseChatResponse_handlesWrappedItemsContentFilterAndRefusal() {
        val engine = OpenAiTranslatorEngine()
        val items = listOf(ExtractedEntry(0, "Hi", emptyList()))

        val okBody = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject()
                    .put("finish_reason", "stop")
                    .put(
                        "message",
                        JSONObject().put(
                            "content",
                            """{"items":[{"id":0,"text":"مرحباً"}]}"""
                        )
                    )
            )
        ).toString()
        val okOutcome = engine.parseChatResponse(okBody, items)
        assertTrue(okOutcome is OpenAiTranslatorEngine.ApiCallOutcome.Parsed)
        assertEquals("مرحباً", (okOutcome as OpenAiTranslatorEngine.ApiCallOutcome.Parsed).map[0])

        val filteredBody = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject()
                    .put("finish_reason", "content_filter")
                    .put("message", JSONObject().put("content", ""))
            )
        ).toString()
        assertTrue(engine.parseChatResponse(filteredBody, items) is OpenAiTranslatorEngine.ApiCallOutcome.RetryableBatchSplit)

        val refusalBody = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject()
                    .put("finish_reason", "stop")
                    .put("message", JSONObject().put("refusal", "Cannot comply"))
            )
        ).toString()
        assertTrue(engine.parseChatResponse(refusalBody, items) is OpenAiTranslatorEngine.ApiCallOutcome.RetryableBatchSplit)
    }

    @Test
    fun openAiTranslateBatch_sendsBearerAuthRetries429AndSplitsContentFilteredEntry() = runTest {
        val authHeaders = mutableListOf<String?>()
        val attemptCounter = AtomicInteger(0)

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                authHeaders.add(req.header("Authorization"))
                val bodyStr = okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()
                val attempt = attemptCounter.incrementAndGet()

                if (attempt == 1) {
                    return@addInterceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .header("Retry-After", "0")
                        .body("""{"error":{"code":"rate_limit_exceeded","message":"Rate limit hit"}}"""
                            .toResponseBody("application/json".toMediaType()))
                        .build()
                }

                val hasBlocked = bodyStr.contains("BLOCKED_LINE")
                val hasSafe = bodyStr.contains("SAFE_LINE")

                val responseJson = if (hasBlocked) {
                    JSONObject().put(
                        "choices",
                        JSONArray().put(
                            JSONObject()
                                .put("finish_reason", "content_filter")
                                .put("message", JSONObject().put("content", ""))
                        )
                    ).toString()
                } else if (hasSafe) {
                    JSONObject().put(
                        "choices",
                        JSONArray().put(
                            JSONObject()
                                .put("finish_reason", "stop")
                                .put(
                                    "message",
                                    JSONObject().put(
                                        "content",
                                        """{"items":[{"id":0,"text":"سطر آمن"}]}"""
                                    )
                                )
                        )
                    ).toString()
                } else {
                    error("Unexpected request body: $bodyStr")
                }

                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(responseJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = OpenAiTranslatorEngine(mockClient)
        val batch = listOf(
            ExtractedEntry(0, "SAFE_LINE", emptyList()),
            ExtractedEntry(1, "BLOCKED_LINE", emptyList())
        )
        val result = engine.translateBatchWithFallback(
            apiKey = "sk-test-123",
            targetLanguage = TargetLanguage.ARABIC,
            batch = batch,
            modelId = "gpt-4o-mini",
            fallbackModels = emptyList()
        )

        assertTrue(authHeaders.all { it == "Bearer sk-test-123" })
        assertTrue(attemptCounter.get() >= 4)
        assertEquals("سطر آمن", result.translated[0])
        assertEquals("BLOCKED_LINE", result.translated[1])
        assertTrue(result.keptOriginalIds.contains(1))
    }

    @Test
    fun openAiParseGlossaryResponse_parsesWrappedItemsArray() {
        val body = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject()
                    .put("finish_reason", "stop")
                    .put(
                        "message",
                        JSONObject().put(
                            "content",
                            """{"items":[{"key":"\\n[3]","originalName":"Elena","arabicName":"إلينا","gender":"female","hasAl":false},{"key":"Mayor","originalName":"Mayor","arabicName":"العمدة","gender":"male","hasAl":true}]}"""
                        )
                    )
            )
        ).toString()

        val parsed = OpenAiTranslatorEngine().parseGlossaryResponse(body)
        assertEquals(2, parsed.size)
        assertEquals("إلينا", parsed[0].arabicName)
        assertEquals(GlossaryGender.FEMALE, parsed[0].gender)
        assertFalse(parsed[0].hasAl)
        assertEquals("العمدة", parsed[1].arabicName)
        assertEquals(GlossaryGender.MALE, parsed[1].gender)
        assertTrue(parsed[1].hasAl)
    }

    @Test
    fun quotaExhaustionHelpers_detectBillingAndZeroLimitWithoutFlaggingPerMinute() {
        assertTrue(
            TranslationPromptHelper.isOpenAiBillingExhausted(
                errCode = "",
                detail = "You have no credits remaining. Add credits to continue using the API at https://platform.openai.com/settings/organization/billing"
            )
        )
        assertTrue(
            TranslationPromptHelper.isOpenAiBillingExhausted(
                errCode = "insufficient_quota",
                detail = "You exceeded your current quota"
            )
        )
        assertFalse(
            TranslationPromptHelper.isOpenAiBillingExhausted(
                errCode = "rate_limit_exceeded",
                detail = "Rate limit reached for requests per min."
            )
        )
        assertTrue(
            TranslationPromptHelper.isGeminiQuotaExhausted(
                status = "RESOURCE_EXHAUSTED",
                detail = "Quota exceeded for metric: generate_content_free_tier_requests, limit: 0"
            )
        )
        assertFalse(
            TranslationPromptHelper.isGeminiQuotaExhausted(
                status = "RESOURCE_EXHAUSTED",
                detail = "Quota exceeded for metric: generate_content_requests_per_minute"
            )
        )
    }

    @Test
    fun openAiGenerateAutoGlossary_failsFastInOneRequestWhenNoCreditsRemaining() = runTest {
        val calls = AtomicInteger(0)
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                calls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(429)
                    .message("Too Many Requests")
                    .body(
                        """{"error":{"message":"You have no credits remaining. Add credits to continue using the API at https://platform.openai.com/settings/organization/billing","type":"insufficient_quota"}}"""
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()

        val engine = OpenAiTranslatorEngine(mockClient)
        var caughtFatal: FatalTranslationException? = null
        try {
            engine.generateAutoGlossary(
                apiKey = "sk-test",
                targetLanguage = TargetLanguage.ARABIC,
                scanPayload = GlossaryScanPayload(
                    actorHints = emptyList(),
                    placeNames = listOf("Town"),
                    speakerTags = listOf("Hero"),
                    contextSnippets = listOf("Hello!")
                ),
                modelChain = listOf("gpt-4.1-mini", "gpt-4o-mini", "gpt-4o")
            )
        } catch (e: FatalTranslationException) {
            caughtFatal = e
        }

        assertEquals(1, calls.get())
        assertTrue(caughtFatal != null)
        assertTrue(caughtFatal!!.message.orEmpty().contains("OpenAI"))
    }

    @Test
    fun escapeCodeMasker_masksAndRestoresRpgmCodesEvenWhenSpacesAdded() {
        val original = "\\n<Mercenary>\\c[18]Hello \\n[3]!\\i[120] Gain %1 XP.\\fi"
        val masked = EscapeCodeMasker.mask(original)
        assertFalse(masked.text.contains("\\n[3]"))
        assertFalse(masked.text.contains("\\c[18]"))
        assertFalse(masked.text.contains("\\n<Mercenary>"))
        assertEquals(6, masked.tokens.size)

        // Simulate translator adding Arabic text and whitespace inside placeholder markers
        val simulatedMt = "@@ 0 @@ @@ 1 @@ مرحباً @ @ 2 @ @! @@3@@ اكسب @@4@@ خبرة. @@5@@"
        val restored = EscapeCodeMasker.unmask(simulatedMt, masked.tokens)
        assertEquals("\\n<Mercenary> \\c[18] مرحباً \\n[3]! \\i[120] اكسب %1 خبرة. \\fi", restored)
        assertTrue(EscapeCodeValidator.validate(original, restored).isValid)
    }

    @Test
    fun aiProvider_standard_requiresNoApiKeyAndParses() {
        assertEquals(AiProvider.STANDARD, AiProvider.fromRaw("standard"))
        assertFalse(AiProvider.STANDARD.requiresApiKey)
        assertTrue(AiProvider.GEMINI.requiresApiKey)
        assertTrue(AiProvider.OPENAI.requiresApiKey)
    }

    @Test
    fun standardEngine_googleBatchAndEscapeMaskingWorkEndToEnd() = runTest {
        val googleCalls = AtomicInteger(0)
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                googleCalls.incrementAndGet()
                val body = JSONArray().put(
                    JSONArray()
                        .put(JSONArray().put("مرحباً @@0@@\n~~~RG1~~~\nوداعاً"))
                ).toString()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = StandardTranslatorEngine(mockClient)
        val batch = listOf(
            ExtractedEntry(0, "Hello \\n[1]", emptyList()),
            ExtractedEntry(1, "Goodbye", emptyList())
        )
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = batch,
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = emptyList()
        )
        assertEquals(1, googleCalls.get())
        assertEquals("مرحباً \\n[1]", result.translated[0])
        assertEquals("وداعاً", result.translated[1])
        assertTrue(result.keptOriginalIds.isEmpty())
    }

    @Test
    fun standardEngine_failsOverFromGoogle429ToBingSuccessfully() = runTest {
        val switchedTo = mutableListOf<String>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.contains("translate.googleapis.com") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()

                    url.contains("edge.microsoft.com/translate/auth") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("mock-bing-jwt".toResponseBody("text/plain".toMediaType()))
                        .build()

                    url.contains("api-edge.cognitive.microsofttranslator.com") -> {
                        val json = """[{"translations":[{"text":"أهلاً @@0@@"}]},{"translations":[{"text":"انطلق"}]}]"""
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(json.toResponseBody("application/json".toMediaType()))
                            .build()
                    }

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val engine = StandardTranslatorEngine(mockClient)
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(
                ExtractedEntry(0, "Hi \\n[2]", emptyList()),
                ExtractedEntry(1, "Go", emptyList())
            ),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = listOf(StandardTranslatorEngine.ENGINE_BING),
            onModelSwitched = { switchedTo.add(it) }
        )

        assertEquals(listOf(StandardTranslatorEngine.ENGINE_BING), switchedTo)
        assertEquals("أهلاً \\n[2]", result.translated[0])
        assertEquals("انطلق", result.translated[1])
    }

    @Test
    fun standardEngine_parsesMyMemoryAndLingvaResponses() {
        val engine = StandardTranslatorEngine()
        assertEquals(
            "مرحباً بالعالم",
            engine.parseMyMemoryResponse("""{"responseStatus":200,"responseData":{"translatedText":"مرحباً بالعالم"}}""")
        )
        assertNull(
            engine.parseMyMemoryResponse("""{"responseStatus":429,"responseData":{"translatedText":"MYMEMORY WARNING"}}""")
        )
        assertEquals(
            "ابدأ اللعبة",
            engine.parseLingvaResponse("""{"translation":"ابدأ اللعبة"}""")
        )
        assertEquals(
            listOf("السطر الأول", "السطر الثاني"),
            engine.splitDelimitedBatch("السطر الأول\n~~~ RG 1 ~~~\nالسطر الثاني", 2)?.map { it.trim() }
        )
    }

    @Test
    fun glossaryTxtParser_parsesMultipleFormatsStripsBomAndMergesOverrides() {
        val raw = "\uFEFF" + """
            # Comment line
            // Another comment

            Knight = فارس
            Fire Sword => سيف النار
            Healing Potion -> جرعة شفاء
            Alden : ألدن | male
            Castle	قلعة
            Dragon, تنين
            knight = محارب مدرع
        """.trimIndent()

        val parsed = GlossaryTxtParser.parse(raw)
        assertEquals(6, parsed.size)
        val byKey = parsed.associateBy { it.key.lowercase() }
        assertEquals("محارب مدرع", byKey["knight"]?.arabicName)
        assertEquals("سيف النار", byKey["fire sword"]?.arabicName)
        assertEquals("جرعة شفاء", byKey["healing potion"]?.arabicName)
        assertEquals(GlossaryGender.MALE, byKey["alden"]?.gender)
        assertEquals("قلعة", byKey["castle"]?.arabicName)
        assertEquals("تنين", byKey["dragon"]?.arabicName)

        val existing = listOf(
            GlossaryEntry("Potion", "Potion", "دواء"),
            GlossaryEntry("Shield", "Shield", "درع")
        )
        val merged = GlossaryTxtParser.merge(existing, listOf(GlossaryEntry("potion", "potion", "جرعة")))
        assertEquals(2, merged.size)
        assertEquals("درع", merged.first { it.key == "Shield" }.arabicName)
        assertEquals("جرعة", merged.first { it.key.equals("potion", ignoreCase = true) }.arabicName)
    }

    @Test
    fun escapeCodeMasker_maskWithGlossary_obeysLongestMatchWordBoundariesAndEscapeCodes() {
        val glossary = listOf(
            GlossaryEntry("Sword", "Sword", "نصل"),
            GlossaryEntry("Fire Sword", "Fire Sword", "سيف النار"),
            GlossaryEntry("cat", "cat", "قط"),
            GlossaryEntry("\\n[1]", "Hero", "البطل")
        )
        val input = "\\c[18]\\n[1] found a Fire Sword and education about a CAT!"
        val masked = EscapeCodeMasker.maskWithGlossary(input, glossary)

        assertFalse(masked.text.contains("Fire Sword"))
        assertFalse(masked.text.contains("CAT"))
        assertTrue(masked.text.contains("education")) // word-boundary safe!

        val simulatedTranslation = "@@0@@@@1@@ وجد @@ 2 @@ وتعليم حول @@3@@!"
        val restored = EscapeCodeMasker.unmask(simulatedTranslation, masked.tokens)
        assertEquals("\\c[18]\\n[1] وجد سيف النار وتعليم حول قط!", restored)
        assertTrue(EscapeCodeValidator.validate(input, restored).isValid)
    }

    @Test
    fun standardEngine_usesCustomGlossaryTermsVerbatimInTranslation() = runTest {
        var sentText = ""
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val buffer = okio.Buffer()
                chain.request().body?.writeTo(buffer)
                sentText = java.net.URLDecoder.decode(buffer.readUtf8(), "UTF-8")
                val body = JSONArray().put(
                    JSONArray().put(JSONArray().put("أخذ @@0@@ إلى @@1@@"))
                ).toString()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = StandardTranslatorEngine(mockClient)
        val glossary = listOf(
            GlossaryEntry("Relic", "Relic", "الأثر المقدس"),
            GlossaryEntry("Town", "Town", "البلدة القديمة")
        )
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(0, "Take the Relic to Town", emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = emptyList(),
            glossary = glossary
        )

        assertFalse(sentText.contains("Relic"))
        assertFalse(sentText.contains("Town"))
        assertEquals("أخذ الأثر المقدس إلى البلدة القديمة", result.translated[0])
    }

    @Test
    fun formatGlossaryPromptBlock_filtersLargeGlossariesToCurrentBatchMatches() {
        val largeGlossary = (1..150).map { i ->
            GlossaryEntry("Term$i", "Term$i", "مصطلح$i")
        } + GlossaryEntry("SpecialKey", "SpecialKey", "مفتاح خاص")

        val batch = listOf(ExtractedEntry(0, "Use the SpecialKey with Term140.", emptyList()))
        val block = TranslationPromptHelper.formatGlossaryPromptBlock(largeGlossary, batch)

        assertTrue(block.contains("SpecialKey => مفتاح خاص"))
        assertTrue(block.contains("Term140 => مصطلح140"))
        assertFalse(block.contains("Term1 => مصطلح1"))
    }

    @Test
    fun builtInRpgGlossary_userEntriesOverrideBuiltInAndToggleWorks() {
        assertTrue(BuiltInRpgGlossary.entries.size >= 180)
        val userEntries = listOf(
            GlossaryEntry("knight", "knight", "فارس الظلام"),
            GlossaryEntry("Custom Relic", "Custom Relic", "الأثر الفريد")
        )
        val merged = BuiltInRpgGlossary.mergeWithUser(userEntries, includeBuiltIn = true)
        val byKeyLower = merged.associateBy { it.key.lowercase() }
        assertEquals("فارس الظلام", byKeyLower["knight"]?.arabicName)
        assertEquals("الأثر الفريد", byKeyLower["custom relic"]?.arabicName)
        assertEquals("جرعة", byKeyLower["potion"]?.arabicName)
        assertEquals(1, merged.count { it.key.equals("knight", ignoreCase = true) })

        val userOnly = BuiltInRpgGlossary.mergeWithUser(userEntries, includeBuiltIn = false)
        assertEquals(2, userOnly.size)
        assertNull(userOnly.firstOrNull { it.key.equals("potion", ignoreCase = true) })
    }

    @Test
    fun localTranslatorEngine_dictOnlyMode_translatesTermsPreservesEscapeCodesZeroNetwork() = runTest {
        val engine = LocalTranslatorEngine(
            sourceLangProvider = { "en" },
            builtInGlossaryEnabledProvider = { true }
        )
        val userGlossary = listOf(
            GlossaryEntry("Fire Sword", "Fire Sword", "نصل اللهب")
        )
        val batch = listOf(
            ExtractedEntry(0, "New Game", emptyList()),
            ExtractedEntry(1, "\\c[18]\\n[1] Fire Sword", emptyList()),
            ExtractedEntry(2, "Potion!", emptyList()),
            ExtractedEntry(3, "UnlistedPhraseXYZ", emptyList())
        )
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = batch,
            modelId = LocalTranslatorEngine.MODE_DICT_ONLY,
            glossary = userGlossary
        )

        assertEquals("لعبة جديدة", result.translated[0])
        assertEquals("\\c[18]\\n[1] نصل اللهب", result.translated[1])
        assertEquals("جرعة!", result.translated[2])
        assertEquals("UnlistedPhraseXYZ", result.translated[3])
        assertTrue(result.keptOriginalIds.contains(3))
        assertTrue(result.escapeMismatchIds.isEmpty())
    }

    @Test
    fun localTranslatorEngine_polishArabicTextAndLanguageMappingWorkCleanly() {
        assertEquals(
            "مرحباً يا \\n[1]!\nكيف حالك؟...",
            LocalTranslatorEngine.polishArabicText("مرحباً   يا  \\n[1] !\nكيف  حالك ؟..")
        )
        assertEquals(TranslateLanguage.ARABIC, LocalTranslatorEngine.mapLanguageCode("ar"))
        assertEquals(TranslateLanguage.ENGLISH, LocalTranslatorEngine.mapLanguageCode("en"))
        assertEquals(TranslateLanguage.SPANISH, LocalTranslatorEngine.mapLanguageCode("es"))
        assertEquals(TranslateLanguage.FRENCH, LocalTranslatorEngine.mapLanguageCode("fr"))
        assertEquals(TranslateLanguage.GERMAN, LocalTranslatorEngine.mapLanguageCode("de"))
        assertEquals(TranslateLanguage.RUSSIAN, LocalTranslatorEngine.mapLanguageCode("ru"))
        assertEquals(TranslateLanguage.TURKISH, LocalTranslatorEngine.mapLanguageCode("tr"))
        assertEquals(TranslateLanguage.JAPANESE, LocalTranslatorEngine.mapLanguageCode("ja"))
        assertEquals(TranslateLanguage.KOREAN, LocalTranslatorEngine.mapLanguageCode("ko"))
        assertEquals(TranslateLanguage.CHINESE, LocalTranslatorEngine.mapLanguageCode("zh"))
        assertEquals(TranslateLanguage.ENGLISH, LocalTranslatorEngine.mapLanguageCode("unknown"))
        TargetLanguage.entries.forEach { lang ->
            assertTrue(LocalTranslatorEngine.mapLanguageCode(lang.code).isNotBlank())
        }
    }

    @Test
    fun localTranslatorEngine_mlkitMode_neverMasksBuiltInWordsInsideSentences() = runTest {
        val engine = LocalTranslatorEngine(
            sourceLangProvider = { "en" },
            builtInGlossaryEnabledProvider = { true }
        )
        val seenInputs = mutableListOf<String>()

        val goLine = engine.translateSingleLineForMlKit(
            original = "Go upstairs and help the others!",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = emptyList(),
            includeBuiltInExact = true,
            validateEscapeCodes = true,
            translateFn = { input ->
                seenInputs.add(input)
                "اصعد إلى الطابق العلوي وساعد الآخرين!"
            }
        )
        assertEquals(listOf("Go upstairs and help the others!"), seenInputs)
        assertTrue(goLine is LocalTranslatorEngine.NeuralLineOutcome.Translated)
        assertEquals(
            "اصعد إلى الطابق العلوي وساعد الآخرين!",
            (goLine as LocalTranslatorEngine.NeuralLineOutcome.Translated).text
        )

        seenInputs.clear()
        val yesLine = engine.translateSingleLineForMlKit(
            original = "No... Wait... is that blood on the ground?!",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = emptyList(),
            includeBuiltInExact = true,
            validateEscapeCodes = true,
            translateFn = { input ->
                seenInputs.add(input)
                "لا... انتظر... هل هذا دم على الأرض؟!"
            }
        )
        assertEquals(listOf("No... Wait... is that blood on the ground?!"), seenInputs)
        assertTrue(yesLine is LocalTranslatorEngine.NeuralLineOutcome.Translated)

        // Built-in glossary still applies ONLY for exact whole-line UI matches
        seenInputs.clear()
        val exactUi = engine.translateSingleLineForMlKit(
            original = "New Game",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = emptyList(),
            includeBuiltInExact = true,
            validateEscapeCodes = true,
            translateFn = { input ->
                seenInputs.add(input)
                "should not be called"
            }
        )
        assertTrue(seenInputs.isEmpty())
        assertEquals("لعبة جديدة", (exactUi as LocalTranslatorEngine.NeuralLineOutcome.Translated).text)
    }

    @Test
    fun localTranslatorEngine_mlkitMode_usesSafeTokensAndFallsBackWithoutLeakingGarbage() = runTest {
        val engine = LocalTranslatorEngine()
        val userGlossary = listOf(
            GlossaryEntry("Fire Sword", "Fire Sword", "نصل اللهب")
        )

        // 1. Safe alphanumeric token restored cleanly even with injected spaces/lowercase
        var sentToMt = ""
        val cleanOk = engine.translateSingleLineForMlKit(
            original = "Take the Fire Sword now!",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = userGlossary,
            includeBuiltInExact = true,
            validateEscapeCodes = true,
            translateFn = { input ->
                sentToMt = input
                assertFalse(input.contains("@@"))
                assertTrue(input.contains("QX0XQ"))
                "خذ q x 0 x q الآن!"
            }
        )
        assertFalse(sentToMt.contains("Fire Sword"))
        assertEquals("خذ نصل اللهب الآن!", (cleanOk as LocalTranslatorEngine.NeuralLineOutcome.Translated).text)

        // 2. If ML Kit corrupts token into bare "0", discard corrupted output and retry cleanly
        val calls = mutableListOf<String>()
        val recovered = engine.translateSingleLineForMlKit(
            original = "\\c[18]Take the Fire Sword!",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = userGlossary,
            includeBuiltInExact = true,
            validateEscapeCodes = true,
            translateFn = { input ->
                calls.add(input)
                if (input.contains("QX0XQ")) {
                    "0 خذ 1!"
                } else {
                    "خذ سيف النار!"
                }
            }
        )
        assertEquals(listOf("Take the QX0XQ!", "Take the Fire Sword!"), calls)
        val recoveredText = (recovered as LocalTranslatorEngine.NeuralLineOutcome.Translated).text
        assertEquals("\\c[18]خذ سيف النار!", recoveredText)
        assertFalse(EscapeCodeMasker.hasUnrestoredSafeTokens(recoveredText))
        assertTrue(EscapeCodeValidator.validate("\\c[18]Take the Fire Sword!", recoveredText).isValid)
    }

    @Test
    fun escapeCodeMasker_splitAroundControlCodes_andSafeUnmaskChecksLeakage() {
        val segments = EscapeCodeMasker.splitAroundControlCodes("\\c[18]Hello \\n[1]!")
        assertEquals(
            listOf(
                EscapeCodeMasker.Segment.Code("\\c[18]"),
                EscapeCodeMasker.Segment.Text("Hello "),
                EscapeCodeMasker.Segment.Code("\\n[1]"),
                EscapeCodeMasker.Segment.Text("!")
            ),
            segments
        )

        val leaked = EscapeCodeMasker.unmaskSafeTokensChecked("مرحباً 0!", listOf("\\n[1]"))
        assertFalse(leaked.allRestored)
        assertFalse(leaked.isClean)

        val leftover = EscapeCodeMasker.unmaskSafeTokensChecked("مرحباً \\n[1] @@0@@", listOf("\\n[1]"))
        assertTrue(leftover.hasLeftovers)
        assertFalse(leftover.isClean)
    }

    @Test
    fun plainTextParser_skipsPluginMetadataTagsAndPreservesThemByteForByte() {
        val raw = listOf(
            "---------0",
            "<Sprite Offset Y: -10>",
            "<Sprite Offset X: +25>",
            "<Mini Label Range: 5>",
            "<Compass Icon: 975>",
            "<mmDisplay>",
            "<collider:box,48,48,0,0>",
            "Go upstairs and help the others!",
            "\\n<Mercenary>Stay sharp."
        ).joinToString("\n")

        val parsed = PlainTextParser.parseEntries("for_translate.txt", raw)
        assertTrue(parsed is ParseResult.Success)
        val entries = (parsed as ParseResult.Success).entries
        assertEquals(
            listOf(
                "Go upstairs and help the others!",
                "\\n<Mercenary>Stay sharp."
            ),
            entries.map { it.text }
        )

        val injected = PlainTextParser.injectTranslations(
            originalText = raw,
            entries = entries,
            translatedMap = mapOf(
                0 to "اصعد إلى الطابق العلوي وساعد الآخرين!",
                1 to "\\n<مرتزق>ابقَ متيقظاً."
            )
        )
        assertTrue(injected.contains("<Sprite Offset Y: -10>"))
        assertTrue(injected.contains("<Sprite Offset X: +25>"))
        assertTrue(injected.contains("<Mini Label Range: 5>"))
        assertTrue(injected.contains("<Compass Icon: 975>"))
        assertTrue(injected.contains("<mmDisplay>"))
        assertTrue(injected.contains("<collider:box,48,48,0,0>"))
        assertTrue(injected.contains("اصعد إلى الطابق العلوي وساعد الآخرين!"))
        assertTrue(injected.contains("\\n<مرتزق>ابقَ متيقظاً."))
    }
}
