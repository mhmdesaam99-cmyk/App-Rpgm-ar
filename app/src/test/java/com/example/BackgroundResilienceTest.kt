package com.example

import com.example.data.ExtractedEntry
import com.example.data.ExtractionFilterConfig
import com.example.data.HideTagInlinePattern
import com.example.data.TargetLanguage
import com.example.engine.FatalTranslationException
import com.example.engine.StandardTranslatorEngine
import com.example.service.TranslationForegroundService
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackgroundResilienceTest {

    @Test
    fun transientErrorClassifier_distinguishesNetworkGlitchesFromFatalConfigErrors() {
        assertTrue(TranslationForegroundService.isTransientNetworkOrServerError(UnknownHostException("Unable to resolve host")))
        assertTrue(TranslationForegroundService.isTransientNetworkOrServerError(SocketTimeoutException("timeout")))
        assertTrue(TranslationForegroundService.isTransientNetworkOrServerError(ConnectException("Failed to connect")))
        assertTrue(TranslationForegroundService.isTransientNetworkOrServerError(IOException("Google Translate: تجاوز مؤقت للطلبات (HTTP 429)")))
        assertTrue(TranslationForegroundService.isTransientNetworkOrServerError(FatalTranslationException("تعذر الاتصال بجميع محركات الترجمة المجانية", UnknownHostException("no dns"))))
        assertTrue(TranslationForegroundService.isTransientNetworkOrServerError(FatalTranslationException("تعذر إتمام الطلب (HTTP 503)")))

        assertFalse(TranslationForegroundService.isTransientNetworkOrServerError(FatalTranslationException("مفتاح Gemini API غير صحيح. يرجى التحقق من المفتاح.")))
        assertFalse(TranslationForegroundService.isTransientNetworkOrServerError(FatalTranslationException("تعذر إتمام الطلب (HTTP 401)")))
        assertFalse(TranslationForegroundService.isTransientNetworkOrServerError(FatalTranslationException("طلب غير صالح من الخادم (HTTP 400)")))
        assertFalse(TranslationForegroundService.isTransientNetworkOrServerError(FatalTranslationException("النموذج المدمج غير محمّل في الذاكرة.")))
        assertFalse(TranslationForegroundService.isTransientNetworkOrServerError(IOException("HTTP 403 Forbidden")))
    }

    @Test
    fun transientBackoff_escalatesAndCapsAt60Seconds() {
        assertEquals(5_000L, TranslationForegroundService.transientBackoffMs(0))
        assertEquals(10_000L, TranslationForegroundService.transientBackoffMs(1))
        assertEquals(20_000L, TranslationForegroundService.transientBackoffMs(2))
        assertEquals(30_000L, TranslationForegroundService.transientBackoffMs(3))
        assertEquals(45_000L, TranslationForegroundService.transientBackoffMs(4))
        assertEquals(60_000L, TranslationForegroundService.transientBackoffMs(5))
        assertEquals(60_000L, TranslationForegroundService.transientBackoffMs(10))
    }

    @Test
    fun standardEngine_skipsSegmentedRetryStormWhenLineHasTooManySegments() = runBlocking {
        var calls = 0
        val interceptor = Interceptor { chain ->
            calls++
            val req = chain.request()
            val buf = okio.Buffer()
            req.body?.writeTo(buf)
            val query = java.net.URLDecoder.decode(buf.readUtf8(), "UTF-8").removePrefix("q=")
            // Deliberately drop all placeholders so recovery would be attempted
            val reply = "نص بلا رموز"
            val body = JSONArray().put(JSONArray().put(JSONArray().put(reply).put(query))).toString()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        val engine = StandardTranslatorEngine(
            httpClient = OkHttpClient.Builder().addInterceptor(interceptor).build(),
            extractionFilterProvider = {
                ExtractionFilterConfig(
                    hideTags = true,
                    inlinePattern = HideTagInlinePattern.SAFE_QX,
                    hideNewlineEscapes = true
                )
            }
        )
        val manySegments = (1..10).joinToString("") { "word$it\\c[1]" }
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(id = 0, text = manySegments, path = emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = emptyList(),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )

        // Should NOT fire 10 extra per-segment HTTP requests
        assertEquals(1, calls)
        assertTrue(result.keptOriginalIds.contains(0))
    }
}
