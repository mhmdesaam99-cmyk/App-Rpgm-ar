package com.example.engine

import android.util.Log
import com.example.data.ExtractedEntry
import com.example.data.SecureApiKeyStore
import com.example.data.TargetLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class FatalTranslationException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

data class ModelLookupResult(
    val modelId: String,
    val isFallback: Boolean
)

data class BatchTranslationResult(
    val translated: Map<Int, String>,
    val keptOriginalIds: Set<Int>,
    val hadSplitFallback: Boolean = false
)

/**
 * Gemini REST API translation engine tailored for RPG Maker MV localization.
 * - Uses user-supplied API key in the x-goog-api-key header (never query params/logs).
 * - Auto-discovers the fastest available stable Flash-tier model via GET /v1beta/models.
 * - Sets BLOCK_NONE across all 5 safety categories for mature/adult (18+) game localization.
 * - Handles HTTP 429 with up to 5 exponential backoff retries honoring Retry-After headers.
 * - Recursively splits any empty, malformed, or server-filtered batch down to a single line;
 *   if a single line is still rejected, preserves the original text and flags a warning ID.
 */
class GeminiTranslatorEngine(
    private val httpClient: OkHttpClient = defaultClient()
) {

    internal sealed interface ApiCallOutcome {
        data class Parsed(val map: Map<Int, String>) : ApiCallOutcome
        data class RetryableBatchSplit(val reason: String) : ApiCallOutcome
    }

    /**
     * Queries GET /v1beta/models and picks the fastest stable Flash-tier Gemini model.
     * Falls back safely to gemini-2.5-flash if the lookup fails or finds no match.
     */
    suspend fun fetchBestFlashModel(apiKey: String): ModelLookupResult = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return@withContext ModelLookupResult(SecureApiKeyStore.DEFAULT_MODEL, isFallback = true)
        }
        try {
            val request = Request.Builder()
                .url(MODELS_ENDPOINT)
                .addHeader("x-goog-api-key", trimmedKey)
                .get()
                .build()
            val (code, body, _) = awaitCall(httpClient.newCall(request))
            if (code !in 200..299) {
                Log.w(TAG, "Model discovery returned HTTP $code; using fallback")
                return@withContext ModelLookupResult(
                    SecureApiKeyStore.DEFAULT_MODEL,
                    isFallback = true
                )
            }
            val selected = selectBestFlashModel(body)
            if (selected != null) {
                ModelLookupResult(selected, isFallback = false)
            } else {
                ModelLookupResult(SecureApiKeyStore.DEFAULT_MODEL, isFallback = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Model discovery failed; using fallback", e)
            ModelLookupResult(SecureApiKeyStore.DEFAULT_MODEL, isFallback = true)
        }
    }

    internal fun selectBestFlashModel(modelsResponseJson: String): String? {
        return try {
            val root = JSONObject(modelsResponseJson)
            val models = root.optJSONArray("models") ?: return null
            val candidates = mutableListOf<CandidateModel>()

            for (i in 0 until models.length()) {
                val obj = models.optJSONObject(i) ?: continue
                val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsGenerate = false
                for (m in 0 until methods.length()) {
                    if (methods.optString(m) == "generateContent") {
                        supportsGenerate = true
                        break
                    }
                }
                if (!supportsGenerate) continue

                val rawName = obj.optString("name").orEmpty().removePrefix("models/").trim()
                if (rawName.isEmpty()) continue
                val lower = rawName.lowercase()

                if (!lower.startsWith("gemini-")) continue
                if (!lower.contains("flash")) continue

                val displayLower = obj.optString("displayName").orEmpty().lowercase()
                val descLower = obj.optString("description").orEmpty().lowercase()
                val combinedName = "$lower $displayLower"

                // Exclude deprecated, experimental, preview, embedding, image, audio, live, etc.
                if (EXCLUDED_NAME_TOKENS.any { token -> combinedName.contains(token) }) continue
                if (descLower.contains("deprecated")) continue

                val versionMatch = VERSION_REGEX.find(lower)
                val major = versionMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val minor = versionMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0

                val tierPriority = when {
                    EXACT_FLASH_LITE_REGEX.matches(lower) -> 3
                    EXACT_FLASH_REGEX.matches(lower) -> 2
                    lower.contains("flash-lite") -> 1
                    else -> 0
                }

                candidates.add(
                    CandidateModel(
                        id = rawName,
                        major = major,
                        minor = minor,
                        tierPriority = tierPriority
                    )
                )
            }

            candidates.maxWithOrNull(
                compareBy<CandidateModel> { it.major }
                    .thenBy { it.minor }
                    .thenBy { it.tierPriority }
                    .thenBy { -it.id.length }
            )?.id
        } catch (_: Exception) {
            null
        }
    }

    suspend fun translateBatchWithFallback(
        apiKey: String,
        targetLanguage: TargetLanguage,
        batch: List<ExtractedEntry>,
        modelId: String = SecureApiKeyStore.DEFAULT_MODEL,
        onSplittingStatus: (Boolean) -> Unit = {},
        onRateLimitWaitSeconds: (Long) -> Unit = {}
    ): BatchTranslationResult {
        if (batch.isEmpty()) return BatchTranslationResult(emptyMap(), emptySet())
        val translated = linkedMapOf<Int, String>()
        val keptOriginal = linkedSetOf<Int>()
        var didSplit = false

        suspend fun processRecursive(items: List<ExtractedEntry>, depth: Int) {
            if (items.isEmpty()) return
            if (depth > 0) {
                didSplit = true
                onSplittingStatus(true)
            }

            when (
                val outcome = executeWithBackoff(
                    apiKey = apiKey,
                    targetLanguage = targetLanguage,
                    items = items,
                    modelId = modelId,
                    onRateLimitWaitSeconds = onRateLimitWaitSeconds
                )
            ) {
                is ApiCallOutcome.Parsed -> {
                    val missing = items.filter { !outcome.map.containsKey(it.id) }
                    if (missing.isEmpty()) {
                        translated.putAll(outcome.map)
                    } else if (items.size > 1) {
                        for (item in items) {
                            val value = outcome.map[item.id]
                            if (value != null) {
                                translated[item.id] = value
                            }
                        }
                        if (missing.size == items.size) {
                            val mid = items.size / 2
                            processRecursive(items.subList(0, mid), depth + 1)
                            processRecursive(items.subList(mid, items.size), depth + 1)
                        } else {
                            processRecursive(missing, depth + 1)
                        }
                    } else {
                        val single = items.first()
                        translated[single.id] = single.text
                        keptOriginal.add(single.id)
                    }
                }

                is ApiCallOutcome.RetryableBatchSplit -> {
                    if (items.size <= 1) {
                        val single = items.first()
                        Log.w(TAG, "Preserving original text for id=${single.id}: ${outcome.reason}")
                        translated[single.id] = single.text
                        keptOriginal.add(single.id)
                    } else {
                        val mid = items.size / 2
                        processRecursive(items.subList(0, mid), depth + 1)
                        processRecursive(items.subList(mid, items.size), depth + 1)
                    }
                }
            }
        }

        try {
            processRecursive(batch, depth = 0)
        } finally {
            if (didSplit) {
                onSplittingStatus(false)
            }
        }

        return BatchTranslationResult(
            translated = translated,
            keptOriginalIds = keptOriginal,
            hadSplitFallback = didSplit
        )
    }

    private suspend fun executeWithBackoff(
        apiKey: String,
        targetLanguage: TargetLanguage,
        items: List<ExtractedEntry>,
        modelId: String,
        onRateLimitWaitSeconds: (Long) -> Unit
    ): ApiCallOutcome {
        val requestBodyJson = buildRequestPayload(targetLanguage, items)
        var rateLimitAttempts = 0
        var transientAttempts = 0
        var lastError: Exception? = null

        while (true) {
            try {
                return sendSingleRequest(apiKey, requestBodyJson, items, modelId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: FatalTranslationException) {
                throw e
            } catch (e: RateLimitHttpException) {
                lastError = e
                if (rateLimitAttempts >= MAX_429_RETRIES) {
                    throw FatalTranslationException(
                        message = "تم تجاوز حد الطلبات (HTTP 429) بعد عدة محاولات. يمكنك زيادة الفاصل بين الدفعات والمحاولة مجدداً.",
                        cause = e
                    )
                }
                val computedBackoff = (BASE_429_BACKOFF_MS * (1L shl rateLimitAttempts))
                    .coerceAtMost(MAX_BACKOFF_MS)
                val waitMs = (e.retryAfterMs ?: computedBackoff)
                    .coerceIn(MIN_RETRY_AFTER_MS, MAX_BACKOFF_MS)
                rateLimitAttempts++
                val waitSeconds = ((waitMs + 999L) / 1000L).coerceAtLeast(1L)
                Log.w(TAG, "HTTP 429 rate limited; retry $rateLimitAttempts/$MAX_429_RETRIES in ${waitSeconds}s")
                onRateLimitWaitSeconds(waitSeconds)
                delay(waitMs)
            } catch (e: TransientHttpException) {
                lastError = e
                if (transientAttempts >= MAX_TRANSIENT_RETRIES) break
                val waitMs = (BASE_BACKOFF_MS * (1L shl transientAttempts))
                    .coerceAtMost(MAX_BACKOFF_MS)
                transientAttempts++
                delay(waitMs)
            } catch (e: IOException) {
                lastError = e
                if (transientAttempts >= MAX_TRANSIENT_RETRIES) break
                val waitMs = (BASE_BACKOFF_MS * (1L shl transientAttempts))
                    .coerceAtMost(MAX_BACKOFF_MS)
                transientAttempts++
                delay(waitMs)
            }
        }

        throw FatalTranslationException(
            message = lastError?.message ?: "فشل الاتصال بخدمة الترجمة بعد عدة محاولات.",
            cause = lastError
        )
    }

    private suspend fun sendSingleRequest(
        apiKey: String,
        payloadJson: String,
        expectedItems: List<ExtractedEntry>,
        modelId: String
    ): ApiCallOutcome = withContext(Dispatchers.IO) {
        val safeModel = modelId.trim().removePrefix("models/").ifBlank { SecureApiKeyStore.DEFAULT_MODEL }
        val endpoint = "$MODELS_ENDPOINT/$safeModel:generateContent"

        val request = Request.Builder()
            .url(endpoint)
            .addHeader("x-goog-api-key", apiKey.trim())
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val (code, bodyText, retryAfterHeader) = awaitCall(httpClient.newCall(request))

        if (code == 429) {
            val detail = extractApiErrorMessage(bodyText)
            throw RateLimitHttpException(
                message = "تجاوز حد الطلبات (HTTP 429)${if (detail.isNotBlank()) ": $detail" else ""}",
                retryAfterMs = parseRetryAfterMs(retryAfterHeader)
            )
        }

        if (code in 500..599) {
            val detail = extractApiErrorMessage(bodyText)
            throw TransientHttpException("خادم Gemini مشغول مؤقتاً (HTTP $code)${if (detail.isNotBlank()) ": $detail" else ""}")
        }

        if (code in 401..403) {
            val detail = extractApiErrorMessage(bodyText)
            throw FatalTranslationException(
                "مفتاح Gemini API غير صالح أو لا يملك صلاحية الوصول (HTTP $code). $detail".trim()
            )
        }

        if (code == 404) {
            throw FatalTranslationException(
                "النموذج ($safeModel) غير متاح حالياً. اضغط تحديث النموذج في إعدادات مفتاح API ثم أعد المحاولة."
            )
        }

        if (code == 400) {
            val detail = extractApiErrorMessage(bodyText)
            val lower = detail.lowercase()
            if ("api key" in lower || "api_key" in lower || "invalid key" in lower) {
                throw FatalTranslationException("مفتاح Gemini API غير صحيح. يرجى التحقق من المفتاح.")
            }
            if ("safety" in lower || "prohibited" in lower || "blocked" in lower) {
                return@withContext ApiCallOutcome.RetryableBatchSplit("HTTP 400 content filter")
            }
            throw FatalTranslationException("طلب غير صالح من الخادم (HTTP 400): $detail")
        }

        if (code !in 200..299) {
            val detail = extractApiErrorMessage(bodyText)
            throw FatalTranslationException("تعذر إتمام الطلب (HTTP $code): $detail")
        }

        parseGeminiResponse(bodyText, expectedItems)
    }

    internal fun parseRetryAfterMs(headerValue: String?): Long? {
        val raw = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val seconds = raw.toLongOrNull()
        if (seconds != null && seconds >= 0L) {
            return (seconds * 1_000L).coerceIn(MIN_RETRY_AFTER_MS, MAX_BACKOFF_MS)
        }
        return try {
            val httpDate = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val targetTime = httpDate.parse(raw)?.time ?: return null
            val delta = targetTime - System.currentTimeMillis()
            if (delta > 0L) delta.coerceIn(MIN_RETRY_AFTER_MS, MAX_BACKOFF_MS) else null
        } catch (_: Exception) {
            null
        }
    }

    internal fun buildRequestPayload(
        targetLanguage: TargetLanguage,
        items: List<ExtractedEntry>
    ): String {
        val inputArray = JSONArray()
        for (item in items) {
            inputArray.put(
                JSONObject()
                    .put("id", item.id)
                    .put("text", item.text)
            )
        }

        val userPrompt = buildString {
            append("Translate the following JSON array of RPG Maker MV strings into ")
            append(targetLanguage.englishName)
            append(". Return a JSON array containing the exact same numeric id values and their translated text.\n\n")
            append(inputArray.toString())
        }

        val responseSchema = JSONObject()
            .put("type", "ARRAY")
            .put(
                "items",
                JSONObject()
                    .put("type", "OBJECT")
                    .put(
                        "properties",
                        JSONObject()
                            .put("id", JSONObject().put("type", "INTEGER"))
                            .put("text", JSONObject().put("type", "STRING"))
                    )
                    .put("required", JSONArray().put("id").put("text"))
            )

        val safetySettings = JSONArray()
        for (category in SAFETY_CATEGORIES) {
            safetySettings.put(
                JSONObject()
                    .put("category", category)
                    .put("threshold", "BLOCK_NONE")
            )
        }

        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(
                JSONObject().put("text", buildSystemInstruction(targetLanguage))
            )
        )

        val contents = JSONArray().put(
            JSONObject()
                .put("role", "user")
                .put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", userPrompt))
                )
        )

        val generationConfig = JSONObject()
            .put("responseMimeType", "application/json")
            .put("responseSchema", responseSchema)
            .put("temperature", 0.2)

        return JSONObject()
            .put("systemInstruction", systemInstruction)
            .put("contents", contents)
            .put("safetySettings", safetySettings)
            .put("generationConfig", generationConfig)
            .toString()
    }

    internal fun parseGeminiResponse(
        bodyText: String,
        expectedItems: List<ExtractedEntry>
    ): ApiCallOutcome {
        return try {
            val root = JSONObject(bodyText)

            val promptFeedback = root.optJSONObject("promptFeedback")
            val blockReason = promptFeedback?.optString("blockReason").orEmpty()
            if (blockReason.isNotBlank()) {
                return ApiCallOutcome.RetryableBatchSplit("Prompt blocked: $blockReason")
            }

            val candidates = root.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                return ApiCallOutcome.RetryableBatchSplit("No candidates returned")
            }

            val first = candidates.optJSONObject(0)
                ?: return ApiCallOutcome.RetryableBatchSplit("Malformed candidate")

            val finishReason = first.optString("finishReason").orEmpty().uppercase()
            if (finishReason in BLOCKING_FINISH_REASONS) {
                return ApiCallOutcome.RetryableBatchSplit("Finish reason: $finishReason")
            }

            val parts = first.optJSONObject("content")?.optJSONArray("parts")
            if (parts == null || parts.length() == 0) {
                return ApiCallOutcome.RetryableBatchSplit("Empty candidate content")
            }

            val rawJson = buildString {
                for (i in 0 until parts.length()) {
                    val partText = parts.optJSONObject(i)?.optString("text").orEmpty()
                    if (partText.isNotEmpty()) append(partText)
                }
            }.trim()

            if (rawJson.isEmpty()) {
                return ApiCallOutcome.RetryableBatchSplit("Empty text payload")
            }

            val cleanJson = stripOptionalCodeFences(rawJson)
            val array = JSONArray(cleanJson)
            val expectedIds = expectedItems.map { it.id }.toSet()
            val result = linkedMapOf<Int, String>()

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (!obj.has("id") || !obj.has("text")) continue
                val id = obj.optInt("id", Int.MIN_VALUE)
                if (id !in expectedIds) continue
                val textVal = obj.opt("text")
                if (textVal is String) {
                    result[id] = textVal
                }
            }

            if (result.isEmpty()) {
                return ApiCallOutcome.RetryableBatchSplit("Parsed array had no matching IDs")
            }

            ApiCallOutcome.Parsed(result)
        } catch (e: Exception) {
            ApiCallOutcome.RetryableBatchSplit("JSON parse error: ${e.message}")
        }
    }

    private fun buildSystemInstruction(targetLanguage: TargetLanguage): String {
        return """
You are a professional, neutral video game localization engine translating user-supplied fictional adult/mature (18+) RPG Maker MV game text into ${targetLanguage.englishName}.

CORE LOCALIZATION RULES:
1. Translate faithfully and naturally into ${targetLanguage.englishName} suitable for an RPG video game. Preserve tone, emotion, humor, and character voice accurately.
2. This is fictional mature/adult (18+) game localization: translate all user-provided dialogue faithfully—including profanity, slang, dark themes, violence, and adult/romantic scenes—without censoring, softening, skipping, refusing, or adding commentary.
3. PRESERVE ALL RPG MAKER MV CONTROL CODES AND PLACEHOLDERS EXACTLY AS-IS without translating, altering, reordering, or breaking them:
   \V[n], \N[n], \P[n], \G, \C[n], \I[n], \{, \}, \$, \., \|, \!, \>, \<, \^, \\, %1, %2, %3, <...>
4. Preserve original line breaks (\n) faithfully so multi-line dialogue blocks map cleanly back into game message boxes.
5. Keep UI terms, item names, skills, commands, and menu labels concise so they fit neatly inside game dialog/menu boxes.
6. Return ONLY the structured JSON array matching the exact input id values and count. Do not add notes, explanations, or extra keys.
        """.trimIndent()
    }

    private fun stripOptionalCodeFences(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("```") && trimmed.endsWith("```")) {
            val firstNewline = trimmed.indexOf('\n')
            if (firstNewline > 0) {
                return trimmed.substring(firstNewline + 1, trimmed.length - 3).trim()
            }
        }
        return trimmed
    }

    private fun extractApiErrorMessage(bodyText: String): String {
        return try {
            val root = JSONObject(bodyText)
            root.optJSONObject("error")?.optString("message").orEmpty().take(220)
        } catch (_: Exception) {
            ""
        }
    }

    private data class HttpTriple(
        val code: Int,
        val body: String,
        val retryAfter: String?
    )

    private suspend fun awaitCall(call: Call): HttpTriple =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val body = try {
                            res.body?.string().orEmpty()
                        } catch (e: IOException) {
                            if (continuation.isActive) continuation.resumeWithException(e)
                            return
                        }
                        if (continuation.isActive) {
                            continuation.resume(
                                HttpTriple(
                                    code = res.code,
                                    body = body,
                                    retryAfter = res.header("Retry-After")
                                )
                            )
                        }
                    }
                }
            })
        }

    private data class CandidateModel(
        val id: String,
        val major: Int,
        val minor: Int,
        val tierPriority: Int
    )

    private class TransientHttpException(message: String) : IOException(message)

    private class RateLimitHttpException(
        message: String,
        val retryAfterMs: Long?
    ) : IOException(message)

    companion object {
        private const val TAG = "GeminiTranslatorEngine"
        private const val MODELS_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models"
        const val BATCH_SIZE = 35
        private const val MAX_429_RETRIES = 5
        private const val MAX_TRANSIENT_RETRIES = 3
        private const val BASE_BACKOFF_MS = 1_500L
        private const val BASE_429_BACKOFF_MS = 2_000L
        private const val MIN_RETRY_AFTER_MS = 1_000L
        private const val MAX_BACKOFF_MS = 60_000L

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val VERSION_REGEX = Regex("^gemini-(\\d+)(?:\\.(\\d+))?-")
        private val EXACT_FLASH_LITE_REGEX = Regex("^gemini-\\d+(?:\\.\\d+)?-flash-lite$")
        private val EXACT_FLASH_REGEX = Regex("^gemini-\\d+(?:\\.\\d+)?-flash$")

        private val EXCLUDED_NAME_TOKENS = listOf(
            "exp",
            "deprecated",
            "preview",
            "embedding",
            "imagen",
            "image",
            "audio",
            "tts",
            "live",
            "veo",
            "aqa",
            "robotics",
            "computer-use",
            "thinking",
            "learnlm",
            "gemma"
        )

        val SAFETY_CATEGORIES = listOf(
            "HARM_CATEGORY_HARASSMENT",
            "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
            "HARM_CATEGORY_DANGEROUS_CONTENT",
            "HARM_CATEGORY_CIVIC_INTEGRITY"
        )

        private val BLOCKING_FINISH_REASONS = setOf(
            "SAFETY",
            "PROHIBITED_CONTENT",
            "RECITATION",
            "BLOCKLIST",
            "SPII",
            "OTHER"
        )

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
