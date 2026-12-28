package com.example

import com.example.data.ExtractedEntry
import com.example.data.LocalAiRunMode
import com.example.data.LocalAiServerStatus
import com.example.data.LogLevel
import com.example.data.TargetLanguage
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
}
