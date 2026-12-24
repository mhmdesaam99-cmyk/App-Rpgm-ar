package com.example

import com.example.data.ExtractedEntry
import com.example.data.TargetLanguage
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.RpgmJsonParser
import com.example.engine.SafZipManager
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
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
}
