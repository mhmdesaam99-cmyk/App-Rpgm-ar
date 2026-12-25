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

data class RankedModelsResult(
    val models: List<String>,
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
 * - Auto-discovers a ranked chain of stable Flash-tier models via GET /v1beta/models.
 * - Automatically fails over to the next Flash model when HTTP 503 ("high demand"),
 *   429 quota spikes, 404, or 504 errors occur.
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
     * Queries GET /v1beta/models and returns all qualifying stable Flash-tier models
     * sorted fastest/newest first so requests can fail over automatically on 503/429 spikes.
     */
    suspend fun fetchRankedFlashModels(apiKey: String): RankedModelsResult = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return@withContext RankedModelsResult(DEFAULT_MODEL_CHAIN, isFallback = true)
        }
        try {
            val request = Request.Builder()
                .url(MODELS_ENDPOINT)
                .addHeader("x-goog-api-key", trimmedKey)
                .get()
                .build()
            val (code, body, _) = awaitCall(httpClient.newCall(request))
            if (code !in 200..299) {
                Log.w(TAG, "Model discovery returned HTTP $code; using fallback chain")
                return@withContext RankedModelsResult(DEFAULT_MODEL_CHAIN, isFallback = true)
            }
            val ranked = selectRankedFlashModels(body)
            if (ranked.isNotEmpty()) {
                RankedModelsResult(ranked, isFallback = false)
            } else {
                RankedModelsResult(DEFAULT_MODEL_CHAIN, isFallback = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Model discovery failed; using fallback chain", e)
            RankedModelsResult(DEFAULT_MODEL_CHAIN, isFallback = true)
        }
    }

    suspend fun fetchBestFlashModel(apiKey: String): ModelLookupResult {
        val result = fetchRankedFlashModels(apiKey)
        return ModelLookupResult(
            modelId = result.models.firstOrNull() ?: SecureApiKeyStore.DEFAULT_MODEL,
            isFallback = result.isFallback
        )
    }

    internal fun selectBestFlashModel(modelsResponseJson: String): String? =
        selectRankedFlashModels(modelsResponseJson).firstOrNull()

    internal fun selectRankedFlashModels(modelsResponseJson: String): List<String> {
        return try {
            val root = JSONObject(modelsResponseJson)
            val models = root.optJSONArray("models") ?: return emptyList()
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

            candidates.sortedWith(
                compareByDescending<CandidateModel> { it.major }
                    .thenByDescending { it.minor }
                    .thenByDescending { it.tierPriority }
                    .thenBy { it.id.length }
            ).map { it.id }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun translateBatchWithFallback(
        apiKey: String,
        targetLanguage: TargetLanguage,
        batch: List<ExtractedEntry>,
        modelId: String = SecureApiKeyStore.DEFAULT_MODEL,
        fallbackModels: List<String> = emptyList(),
        onSplittingStatus: (Boolean) -> Unit = {},
        onRateLimitWaitSeconds: (Long) -> Unit = {},
        onModelSwitched: (String) -> Unit = {}
    ): BatchTranslationResult {
        if (batch.isEmpty()) return BatchTranslationResult(emptyMap(), emptySet())
        val modelChain = (listOf(modelId) + fallbackModels)
            .map { it.trim().removePrefix("models/") }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { DEFAULT_MODEL_CHAIN }

        var currentModelIndex = 0
        val translated = linkedMapOf<Int, String>()
        val keptOriginal = linkedSetOf<Int>()
        var didSplit = false

        suspend fun processRecursive(items: List<ExtractedEntry>, depth: Int) {
            if (items.isEmpty()) return
            if (depth > 0) {
                didSplit = true
                onSplittingStatus(true)
            }

            val (outcome, nextModelIdx) = executeAcrossModelChain(
                apiKey = apiKey,
                targetLanguage = targetLanguage,
                items = items,
                modelChain = modelChain,
                startModelIndex = currentModelIndex,
                onRateLimitWaitSeconds = onRateLimitWaitSeconds,
                onModelSwitched = onModelSwitched
            )
            currentModelIndex = nextModelIdx

            when (outcome) {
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

    private suspend fun executeAcrossModelChain(
        apiKey: String,
        targetLanguage: TargetLanguage,
        items: List<ExtractedEntry>,
        modelChain: List<String>,
        startModelIndex: Int,
        onRateLimitWaitSeconds: (Long) -> Unit,
        onModelSwitched: (String) -> Unit
    ): Pair<ApiCallOutcome, Int> {
        val requestBodyJson = buildRequestPayload(targetLanguage, items)
        var lastError: Exception? = null

        for (modelIdx in startModelIndex until modelChain.size) {
            val activeModel = modelChain[modelIdx]
            val hasNextModel = modelIdx < modelChain.lastIndex
            if (modelIdx > startModelIndex) {
                Log.w(TAG, "Switching to fallback model: $activeModel")
                onModelSwitched(activeModel)
            }

            var rateLimitAttempts = 0
            var transientAttempts = 0

            while (true) {
                try {
                    val outcome = sendSingleRequest(apiKey, requestBodyJson, items, activeModel)
                    return outcome to modelIdx
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ModelUnavailableException) {
                    lastError = e
                    if (hasNextModel) {
                        Log.w(TAG, "Model $activeModel unavailable (404); trying next fallback")
                        break
                    }
                    throw FatalTranslationException(
                        message = "النموذج ($activeModel) غير متاح حالياً. اضغط تحديث النموذج في إعدادات مفتاح API.",
                        cause = e
                    )
                } catch (e: FatalTranslationException) {
                    throw e
                } catch (e: RateLimitHttpException) {
                    lastError = e
                    val maxRetriesHere = if (hasNextModel) 2 else MAX_429_RETRIES
                    if (rateLimitAttempts >= maxRetriesHere) {
                        if (hasNextModel) {
                            Log.w(TAG, "Model $activeModel rate-limited (429); trying next fallback")
                            break
                        }
                        throw FatalTranslationException(
                            message = "تم تجاوز حد الطلبات (HTTP 429).\nيرجى زيادة الفاصل بين الدفعات أو المحاولة لاحقاً.",
                            cause = e
                        )
                    }
                    val computedBackoff = (BASE_429_BACKOFF_MS * (1L shl rateLimitAttempts))
                        .coerceAtMost(MAX_BACKOFF_MS)
                    val waitMs = (e.retryAfterMs ?: computedBackoff)
                        .coerceIn(MIN_RETRY_AFTER_MS, MAX_BACKOFF_MS)
                    rateLimitAttempts++
                    val waitSeconds = ((waitMs + 999L) / 1000L).coerceAtLeast(1L)
                    Log.w(TAG, "HTTP 429 on $activeModel; retry $rateLimitAttempts/$maxRetriesHere in ${waitSeconds}s")
                    onRateLimitWaitSeconds(waitSeconds)
                    delay(waitMs)
                } catch (e: TransientHttpException) {
                    lastError = e
                    val maxRetriesHere = if (hasNextModel) 1 else MAX_TRANSIENT_RETRIES
                    if (transientAttempts >= maxRetriesHere) {
                        if (hasNextModel) {
                            Log.w(TAG, "Model $activeModel overloaded (${e.message}); trying next fallback")
                            break
                        }
                        break
                    }
                    val waitMs = (BASE_BACKOFF_MS * (1L shl transientAttempts))
                        .coerceAtMost(MAX_BACKOFF_MS)
                    transientAttempts++
                    delay(waitMs)
                } catch (e: IOException) {
                    lastError = e
                    if (transientAttempts >= MAX_TRANSIENT_RETRIES) {
                        throw FatalTranslationException(
                            message = "تعذر الاتصال بخادم Gemini. تحقق من اتصال الإنترنت وحاول مجدداً." +
                                (e.message?.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: ""),
                            cause = e
                        )
                    }
                    val waitMs = (BASE_BACKOFF_MS * (1L shl transientAttempts))
                        .coerceAtMost(MAX_BACKOFF_MS)
                    transientAttempts++
                    delay(waitMs)
                }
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
                message = "تجاوز حد الطلبات (HTTP 429)${if (detail.isNotBlank()) "\n$detail" else ""}",
                retryAfterMs = parseRetryAfterMs(retryAfterHeader)
            )
        }

        if (code in 500..599) {
            val detail = extractApiErrorMessage(bodyText)
            throw TransientHttpException(
                "خادم Gemini مزدحم مؤقتاً (HTTP $code)${if (detail.isNotBlank()) "\n$detail" else ""}"
            )
        }

        if (code in 401..403) {
            val detail = extractApiErrorMessage(bodyText)
            throw FatalTranslationException(
                "مفتاح Gemini API غير صالح أو لا يملك صلاحية الوصول (HTTP $code)${if (detail.isNotBlank()) "\n$detail" else ""}"
            )
        }

        if (code == 404) {
            val detail = extractApiErrorMessage(bodyText)
            throw ModelUnavailableException(
                "النموذج ($safeModel) غير متاح حالياً (HTTP 404)${if (detail.isNotBlank()) "\n$detail" else ""}"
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
3. SPEAKER NAME BOX TAGS (\n<...>, \nd<...>, \nt<...>):
   - Preserve the exact tag wrapper (\n<, \nd<, \nt<, >) and any nested control codes (such as \n[n]) unchanged.
   - Leave pure tag/symbol speakers (e.g., \n<\n[1]>, \nd<\n[4]>, \n<???>) completely unchanged.
   - When a name box contains plain words/titles (e.g., \n<Mercenary>, \nd<Drunken Soldier>, \n<King \n[37]>), keep the wrapper and \n[n] intact and translate only the plain words inside.
4. PRESERVE ALL RPG MAKER MV AND PLUGIN CONTROL CODES AND PLACEHOLDERS EXACTLY AS-IS (case-sensitive) without translating, altering, reordering, expanding, or breaking them:
   \V[n]/\v[n], \N[n]/\n[n], \P[n]/\p[n], \G/\g, \C[n]/\c[n], standalone closing \c/\C (never change \c to \c[0]), \I[n]/\i[n], \ii[n], \ia[n], \is[n], \m[n], \fi, \fb, \BST[n,name], \*, standalone \n inside display names (e.g., \*\n[7]\n's House), \auto, \msgevent[n], any other \word, \word[n], or \word[a,b] tag, \{, \}, \$, \., \|, \!, \>, \<, \^, \\, %1, %2, %3, <...>
5. Preserve original line breaks (\n) faithfully so multi-line dialogue blocks map cleanly back into game message boxes.
6. Keep UI terms, notifications, item names, skills, commands, and menu labels concise so they fit neatly inside game dialog/menu boxes.
7. Return ONLY the structured JSON array matching the exact input id values and count. Do not add notes, explanations, or extra keys.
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

    private class ModelUnavailableException(message: String) : IOException(message)

    private class RateLimitHttpException(
        message: String,
        val retryAfterMs: Long?
    ) : IOException(message)

    companion object {
        private const val TAG = "GeminiTranslatorEngine"
        private const val MODELS_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models"
        const val BATCH_SIZE = 25
        const val MAX_BATCH_CHARS = 3_500
        private const val MAX_429_RETRIES = 5
        private const val MAX_TRANSIENT_RETRIES = 3
        private const val BASE_BACKOFF_MS = 1_500L
        private const val BASE_429_BACKOFF_MS = 2_000L
        private const val MIN_RETRY_AFTER_MS = 1_000L
        private const val MAX_BACKOFF_MS = 60_000L

        /**
         * Splits entries by both item count and total character budget so files containing
         * long narrative/adult paragraphs stay within safe request/response sizes.
         */
        fun chunkEntriesForTranslation(
            entries: List<ExtractedEntry>,
            maxItems: Int = BATCH_SIZE,
            maxChars: Int = MAX_BATCH_CHARS
        ): List<List<ExtractedEntry>> {
            if (entries.isEmpty()) return emptyList()
            val safeMaxItems = maxItems.coerceAtLeast(1)
            val safeMaxChars = maxChars.coerceAtLeast(1)
            val chunks = mutableListOf<List<ExtractedEntry>>()
            var current = mutableListOf<ExtractedEntry>()
            var currentChars = 0

            for (entry in entries) {
                val entryLen = entry.text.length
                if (current.isNotEmpty() &&
                    (current.size >= safeMaxItems || currentChars + entryLen > safeMaxChars)
                ) {
                    chunks.add(current)
                    current = mutableListOf()
                    currentChars = 0
                }
                current.add(entry)
                currentChars += entryLen
            }
            if (current.isNotEmpty()) {
                chunks.add(current)
            }
            return chunks
        }

        /**
         * Groups duplicate texts so each unique string is sent to Gemini once per file
         * and fanned back out to every matching entry ID.
         */
        data class DeduplicatedEntries(
            val representatives: List<ExtractedEntry>,
            val idsByText: Map<String, List<Int>>
        )

        fun deduplicateEntries(entries: List<ExtractedEntry>): DeduplicatedEntries {
            val reps = mutableListOf<ExtractedEntry>()
            val idsByText = linkedMapOf<String, MutableList<Int>>()
            for (entry in entries) {
                val bucket = idsByText[entry.text]
                if (bucket == null) {
                    idsByText[entry.text] = mutableListOf(entry.id)
                    reps.add(entry)
                } else {
                    bucket.add(entry.id)
                }
            }
            return DeduplicatedEntries(representatives = reps, idsByText = idsByText)
        }

        val DEFAULT_MODEL_CHAIN = listOf(
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash",
            "gemini-2.0-flash-lite",
            "gemini-2.0-flash"
        )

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
