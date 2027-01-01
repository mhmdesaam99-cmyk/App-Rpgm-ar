package com.example

import com.example.data.ExtractedEntry
import com.example.data.LocalAiRunMode
import com.example.data.LocalAiServerStatus
import com.example.data.LogLevel
import com.example.data.TargetLanguage
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.LocalAiCompletionRuntime
import com.example.engine.LocalAiTranslatorEngine
import com.example.engine.LocalServerLlamaRuntime
import com.example.engine.StandardTranslatorEngine
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EngineResilienceTest {

    @Test
    fun googleTranslate_fallsBackToClients5BackupBeforeSwitchingProvider() = runTest {
        val gtxCalls = AtomicInteger(0)
        val clients5Calls = AtomicInteger(0)
        val switchedTo = mutableListOf<String>()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.contains("translate.googleapis.com") -> {
                        gtxCalls.incrementAndGet()
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(429)
                            .message("Too Many Requests")
                            .body("".toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    url.contains("clients5.google.com") -> {
                        clients5Calls.incrementAndGet()
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("""["مرحباً بالبطل"]""".toResponseBody("application/json".toMediaType()))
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
            batch = listOf(ExtractedEntry(0, "Hello Hero", emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = listOf(StandardTranslatorEngine.ENGINE_BING),
            onModelSwitched = { switchedTo.add(it) }
        )

        assertEquals(1, gtxCalls.get())
        assertEquals(1, clients5Calls.get())
        assertTrue(switchedTo.isEmpty())
        assertEquals("مرحباً بالبطل", result.translated[0])
    }

    @Test
    fun googleClients5Parser_handlesStringAndNestedArrays() {
        val engine = StandardTranslatorEngine()
        assertEquals("مرحباً", engine.parseGoogleClients5Response("""["مرحباً"]"""))
        assertEquals("أهلاً", engine.parseGoogleClients5Response("""[["أهلاً","en"]]"""))
        assertNull(engine.parseGoogleClients5Response("""{"error":"blocked"}"""))
    }

    @Test
    fun bingAuth_rejectsHtmlErrorPageWithHttp200AndFailsOver() = runTest {
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.contains("edge.microsoft.com/translate/auth") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("<html><body>Blocked</body></html>".toResponseBody("text/html".toMediaType()))
                        .build()
                    url.contains("api.mymemory.translated.net") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"responseStatus":200,"responseData":{"translatedText":"ابدأ"}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val engine = StandardTranslatorEngine(mockClient)
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(0, "Start", emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_BING,
            fallbackModels = listOf(StandardTranslatorEngine.ENGINE_MYMEMORY)
        )
        assertEquals("ابدأ", result.translated[0])
    }

    @Test
    fun myMemory_rejectsQueryLengthExceededWarning() {
        val engine = StandardTranslatorEngine()
        assertNull(
            engine.parseMyMemoryResponse(
                """{"responseStatus":200,"responseData":{"translatedText":"QUERY LENGTH LIMIT EXCEEDED. MAX ALLOWED QUERY : 500 CHARS"}}"""
            )
        )
    }

    @Test
    fun lingva_fallsBackToSecondaryMirrorAndPreservesSlash() = runTest {
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.contains("lingva.ml") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(502)
                        .message("Bad Gateway")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                    url.contains("translate.plausibility.cloud") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"translation":"هجوم／دفاع"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val engine = StandardTranslatorEngine(mockClient)
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(0, "Attack/Defense", emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_LINGVA,
            fallbackModels = emptyList()
        )
        assertEquals("هجوم/دفاع", result.translated[0])
    }

    @Test
    fun localServerRuntime_reportsHttp503LoadingMessage() = runTest {
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(503)
                    .message("Service Unavailable")
                    .body("""{"error":{"message":"Loading model"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val runtime = LocalServerLlamaRuntime(
            serverUrlProvider = { "http://127.0.0.1:8080" },
            client = mockClient,
            healthClient = mockClient
        )
        val status = runtime.checkHealth()
        assertTrue(status is LocalAiServerStatus.Error)
        assertTrue((status as LocalAiServerStatus.Error).message.contains("503"))
    }

    @Test
    fun localAiEngine_separatesTransientErrorsFromEscapeMismatches() = runTest {
        val callCount = AtomicInteger(0)
        val fakeRuntime = object : LocalAiCompletionRuntime {
            override val runMode: LocalAiRunMode = LocalAiRunMode.EMBEDDED
            override suspend fun ensureReady(onLog: (LogLevel, String) -> Unit) = Unit
            override suspend fun complete(userPrompt: String, maxTokens: Int): String {
                return when (callCount.incrementAndGet()) {
                    1 -> throw IOException("simulated transient failure")
                    else -> "ترجمة بدون رمز" // breaks \n[1]
                }
            }
            override suspend fun checkHealth(): LocalAiServerStatus =
                LocalAiServerStatus.Connected("local", "test")
            override fun release() = Unit
        }

        val engine = LocalAiTranslatorEngine(
            runModeProvider = { LocalAiRunMode.EMBEDDED },
            embeddedRuntime = fakeRuntime,
            serverRuntime = fakeRuntime
        )
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(
                ExtractedEntry(0, "Plain text line", emptyList()),
                ExtractedEntry(1, "Hello \\n[1]", emptyList())
            )
        )
        assertEquals(setOf(0, 1), result.keptOriginalIds)
        assertEquals(setOf(1), result.escapeMismatchIds)
    }

    @Test
    fun myMemory_packsShortTextsUnder450BytesAndAddsOptionalEmailAndEnSource() = runTest {
        val capturedUrls = mutableListOf<String>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                capturedUrls.add(url)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"responseStatus":200,"responseData":{"translatedText":"ابدأ\n~~~RG1~~~\nخروج"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = StandardTranslatorEngine(
            httpClient = mockClient,
            myMemoryEmailProvider = { "translator@example.com" }
        )
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(
                ExtractedEntry(0, "Start", emptyList()),
                ExtractedEntry(1, "Exit", emptyList())
            ),
            modelId = StandardTranslatorEngine.ENGINE_MYMEMORY,
            fallbackModels = emptyList()
        )

        assertEquals(1, capturedUrls.size)
        val url = capturedUrls.single()
        assertTrue("Expected optional de email param in URL: $url", url.contains("de=translator%40example.com"))
        assertTrue("Expected en|ar langpair in URL: $url", url.contains("langpair=en%7Car"))
        assertEquals("ابدأ", result.translated[0])
        assertEquals("خروج", result.translated[1])
    }

    @Test
    fun myMemory_throwsClearArabicQuotaMessageOn429AndWarning() {
        val engine = StandardTranslatorEngine()
        val msg429 = engine.detectMyMemoryQuotaOrError(429, "{}")
        val msgWarning = engine.detectMyMemoryQuotaOrError(
            200,
            """{"responseStatus":200,"responseData":{"translatedText":"MYMEMORY WARNING: YOU USED ALL AVAILABLE FREE TRANSLATIONS FOR TODAY. QUOTA FINISHED"}}"""
        )
        assertTrue(msg429 != null && msg429.contains("حصة MyMemory اليومية") && msg429.contains("429"))
        assertTrue(msgWarning != null && msgWarning.contains("حصة MyMemory اليومية"))
    }

    @Test
    fun lingva_usesExactEnSourceLangAndStartsWithPlausibilityMirror() = runTest {
        val requestedUrls = mutableListOf<String>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                requestedUrls.add(url)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"translation":"مرحباً"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = StandardTranslatorEngine(mockClient)
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(0, "Hello", emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_LINGVA,
            fallbackModels = emptyList()
        )

        assertEquals(1, requestedUrls.size)
        assertTrue(
            "Expected plausibility mirror first with /en/ar/, got: ${requestedUrls.single()}",
            requestedUrls.single().startsWith("https://translate.plausibility.cloud/api/v1/en/ar/")
        )
        assertEquals("مرحباً", result.translated[0])
    }

    @Test
    fun bingAuth_reportsRealHttpCodeWithoutRedundantRetryAndFailsOverToGoogle() = runTest {
        val bingAuthCalls = AtomicInteger(0)
        val bingTranslateCalls = AtomicInteger(0)
        val logs = mutableListOf<String>()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.contains("edge.microsoft.com/translate/auth") -> {
                        bingAuthCalls.incrementAndGet()
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(403)
                            .message("Forbidden")
                            .body("Forbidden".toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    url.contains("api-edge.cognitive.microsofttranslator.com") -> {
                        bingTranslateCalls.incrementAndGet()
                        error("Should not call translate when auth returns 403")
                    }
                    url.contains("translate.googleapis.com") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""[[["مرحباً","Hello",null,null,10]]]""".toResponseBody("application/json".toMediaType()))
                        .build()
                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val engine = StandardTranslatorEngine(mockClient)
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(0, "Hello", emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_BING,
            fallbackModels = emptyList(),
            onLog = { _, msg -> logs.add(msg) }
        )

        assertEquals(1, bingAuthCalls.get())
        assertEquals(0, bingTranslateCalls.get())
        assertEquals("مرحباً", result.translated[0])
        assertTrue(logs.any { it.contains("403") && it.contains("Google") })
        assertTrue(engine.formatBingHttpError("الترجمة", 401).contains("401"))
        assertTrue(engine.formatBingHttpError("الترجمة", 429).contains("429"))
        assertTrue(engine.formatBingHttpError("الترجمة", 503).contains("503"))
    }

    @Test
    fun geminiBatchConstantsAndProhibitedContentSingleAttempt() = runTest {
        assertEquals(45, GeminiTranslatorEngine.BATCH_SIZE)
        assertEquals(8_000, GeminiTranslatorEngine.MAX_BATCH_CHARS)

        val geminiCalls = AtomicInteger(0)
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                geminiCalls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"promptFeedback":{"blockReason":"PROHIBITED_CONTENT"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = GeminiTranslatorEngine(mockClient)
        val result = engine.translateBatchWithFallback(
            apiKey = "test-key",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(7, "Sensitive line", emptyList())),
            modelId = "gemini-2.5-flash",
            fallbackModels = emptyList()
        )

        assertEquals(1, geminiCalls.get())
        assertEquals(setOf(7), result.safetyBlockedIds)
        assertEquals(setOf(7), result.keptOriginalIds)
    }
}
