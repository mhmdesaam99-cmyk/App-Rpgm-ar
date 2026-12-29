package com.example.engine

import android.util.Log
import com.example.data.AiProvider
import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.GlossaryGender
import com.example.data.LogLevel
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
    val hadSplitFallback: Boolean = false,
    val escapeMismatchIds: Set<Int> = emptySet()
)

/**
 * Gemini REST API localization engine tailored for RPG Maker MV/MZ projects.
 * - Uses user-supplied API key in the x-goog-api-key header (never query params/logs).
 * - Supports automatic ranked Flash model discovery with failover on 503/429/404 spikes.
 * - Generates a unified Auto-Glossary (with gender and hasAl metadata) before map translation.
 * - Validates RPG Maker escape codes on every returned string and retries mismatches automatically.
 * - Supports an optional second-pass Arabic proofreading pass.
 */
class GeminiTranslatorEngine(
    private val httpClient: OkHttpClient = defaultClient()
) : TranslatorApiEngine {

    override val provider: AiProvider = AiProvider.GEMINI
    override val defaultModelChain: List<String> = DEFAULT_MODEL_CHAIN

    override suspend fun fetchRankedModels(apiKey: String): RankedModelsResult =
        fetchRankedFlashModels(apiKey)

    internal sealed interface ApiCallOutcome {
        data class Parsed(val map: Map<Int, String>) : ApiCallOutcome
        data class RetryableBatchSplit(val reason: String) : ApiCallOutcome
    }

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

    /**
     * Runs a fast, zero-manual-input pre-pass to generate a unified glossary with
     * consistent Arabic names, inferred gender, and definite-article (hasAl) flags.
     */
    override suspend fun generateAutoGlossary(
        apiKey: String,
        targetLanguage: TargetLanguage,
        scanPayload: GlossaryScanPayload,
        modelChain: List<String>,
        onLog: (LogLevel, String) -> Unit
    ): List<GlossaryEntry> = withContext(Dispatchers.IO) {
        if (scanPayload.isEmpty()) return@withContext emptyList()
        val safeChain = modelChain
            .map { it.trim().removePrefix("models/") }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { DEFAULT_MODEL_CHAIN }
            .take(TranslationPromptHelper.MAX_AUXILIARY_MODELS)

        val payloadJson = buildGlossaryRequestPayload(targetLanguage, scanPayload)
        for ((idx, modelId) in safeChain.withIndex()) {
            val hasNext = idx < safeChain.lastIndex
            try {
                val endpoint = "$MODELS_ENDPOINT/$modelId:generateContent"
                val request = Request.Builder()
                    .url(endpoint)
                    .addHeader("x-goog-api-key", apiKey.trim())
                    .addHeader("Content-Type", "application/json; charset=utf-8")
                    .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                val (code, body, _) = awaitCall(httpClient.newCall(request))
                if (code !in 200..299) {
                    val status = TranslationPromptHelper.extractApiErrorStatus(body)
                    val detail = extractApiErrorMessage(body)
                    if (code in 401..403) {
                        throw FatalTranslationException("مفتاح Gemini API غير صالح أو لا يملك صلاحية الوصول (HTTP $code): $detail")
                    }
                    if (code == 429 && TranslationPromptHelper.isGeminiQuotaExhausted(status, detail)) {
                        throw FatalTranslationException(
                            "تم استنفاد حصة Gemini API لهذا النموذج/الحساب (HTTP 429). تحقق من الحصة أو الفوترة في Google AI Studio، أو اختر نموذجاً آخر."
                        )
                    }
                    onLog(LogLevel.WARN, "فشل بناء القاموس عبر $modelId (HTTP $code): $detail")
                    if (code == 429) {
                        return@withContext emptyList()
                    }
                    if (hasNext) continue
                    return@withContext emptyList()
                }
                val parsed = parseGlossaryResponse(body)
                if (parsed.isNotEmpty()) {
                    onLog(LogLevel.INFO, "تم إنشاء القاموس التلقائي بنجاح (${parsed.size} مصطلح) عبر $modelId.")
                    return@withContext parsed
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FatalTranslationException) {
                throw e
            } catch (e: Exception) {
                onLog(LogLevel.WARN, "تعذر إنشاء القاموس التلقائي عبر $modelId: ${e.message}")
                if (!hasNext) return@withContext emptyList()
            }
        }
        emptyList()
    }

    /**
     * Optional second-pass proofreading step refining Arabic grammar, gender agreement,
     * hasAl dynamic-variable phrasing, tanween consistency, ellipses, and time formatting.
     */
    override suspend fun proofreadBatch(
        apiKey: String,
        targetLanguage: TargetLanguage,
        items: List<ExtractedEntry>,
        draftTranslations: Map<Int, String>,
        glossary: List<GlossaryEntry>,
        modelChain: List<String>,
        onLog: (LogLevel, String) -> Unit
    ): Map<Int, String> = withContext(Dispatchers.IO) {
        if (items.isEmpty() || targetLanguage != TargetLanguage.ARABIC) return@withContext draftTranslations
        val safeChain = modelChain
            .map { it.trim().removePrefix("models/") }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { DEFAULT_MODEL_CHAIN }
            .take(TranslationPromptHelper.MAX_AUXILIARY_MODELS)

        val payloadJson = buildProofreadPayload(items, draftTranslations, glossary)
        for (modelId in safeChain) {
            try {
                val endpoint = "$MODELS_ENDPOINT/$modelId:generateContent"
                val request = Request.Builder()
                    .url(endpoint)
                    .addHeader("x-goog-api-key", apiKey.trim())
                    .addHeader("Content-Type", "application/json; charset=utf-8")
                    .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                val (code, body, _) = awaitCall(httpClient.newCall(request))
                if (code !in 200..299) {
                    val status = TranslationPromptHelper.extractApiErrorStatus(body)
                    val detail = extractApiErrorMessage(body)
                    if (code in 401..403 || (code == 429 && TranslationPromptHelper.isGeminiQuotaExhausted(status, detail))) {
                        onLog(LogLevel.WARN, "توقف التدقيق اللغوي عبر Gemini بسبب المفتاح أو استنفاد الحصة (HTTP $code).")
                        return@withContext draftTranslations
                    }
                    onLog(LogLevel.WARN, "تعذر التدقيق اللغوي عبر $modelId (HTTP $code)؛ الإبقاء على المسودة.")
                    continue
                }
                when (val outcome = parseGeminiResponse(body, items)) {
                    is ApiCallOutcome.Parsed -> {
                        val merged = draftTranslations.toMutableMap()
                        for (item in items) {
                            val candidate = outcome.map[item.id] ?: continue
                            val validation = EscapeCodeValidator.validate(item.text, candidate)
                            if (validation.isValid) {
                                merged[item.id] = candidate
                            } else {
                                onLog(
                                    LogLevel.WARN,
                                    "التدقيق غيّر رموز التحكم للسطر #${item.id} (${validation.formatMismatchSummary()})؛ الإبقاء على الترجمة السابقة."
                                )
                            }
                        }
                        return@withContext merged
                    }

                    is ApiCallOutcome.RetryableBatchSplit -> {
                        onLog(LogLevel.WARN, "تخطي التدقيق للدفعة الحالية: ${outcome.reason}")
                        return@withContext draftTranslations
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onLog(LogLevel.WARN, "فشل التدقيق اللغوي عبر $modelId: ${e.message}")
            }
        }
        draftTranslations
    }

    override suspend fun translateBatchWithFallback(
        apiKey: String,
        targetLanguage: TargetLanguage,
        batch: List<ExtractedEntry>,
        modelId: String,
        fallbackModels: List<String>,
        glossary: List<GlossaryEntry>,
        validateEscapeCodes: Boolean,
        onSplittingStatus: (Boolean) -> Unit,
        onRateLimitWaitSeconds: (Long) -> Unit,
        onModelSwitched: (String) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ): BatchTranslationResult {
        if (batch.isEmpty()) return BatchTranslationResult(emptyMap(), emptySet())
        val modelChain = (listOf(modelId) + fallbackModels)
            .map { it.trim().removePrefix("models/") }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { DEFAULT_MODEL_CHAIN }
            .take(TranslationPromptHelper.MAX_TRANSLATION_MODELS)

        var currentModelIndex = 0
        val translated = linkedMapOf<Int, String>()
        val keptOriginal = linkedSetOf<Int>()
        val escapeMismatchIds = linkedSetOf<Int>()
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
                glossary = glossary,
                repairHint = null,
                onRateLimitWaitSeconds = onRateLimitWaitSeconds,
                onModelSwitched = onModelSwitched,
                onLog = onLog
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
                        onLog(
                            LogLevel.WARN,
                            "استجابة ناقصة (${missing.size}/${items.size} نص مفقود) — جاري تقسيم الدفعة وإعادة الإرسال."
                        )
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
                        onLog(LogLevel.WARN, "أُبقي النص الأصلي للسطر #${single.id} (لم يُرجع الخادم ترجمة).")
                    }
                }

                is ApiCallOutcome.RetryableBatchSplit -> {
                    if (items.size <= 1) {
                        val single = items.first()
                        Log.w(TAG, "Preserving original text for id=${single.id}: ${outcome.reason}")
                        onLog(LogLevel.WARN, "أُبقي السطر #${single.id} أصلياً: ${outcome.reason}")
                        translated[single.id] = single.text
                        keptOriginal.add(single.id)
                    } else {
                        onLog(LogLevel.WARN, "تقسيم دفعة (${items.size} نصوص): ${outcome.reason}")
                        val mid = items.size / 2
                        processRecursive(items.subList(0, mid), depth + 1)
                        processRecursive(items.subList(mid, items.size), depth + 1)
                    }
                }
            }
        }

        try {
            processRecursive(batch, depth = 0)

            // Automated Escape Code Validation with automatic single-item repair retry
            if (validateEscapeCodes) {
                for (entry in batch) {
                    if (entry.id in keptOriginal) continue
                    val currentText = translated[entry.id] ?: continue
                    val firstCheck = EscapeCodeValidator.validate(entry.text, currentText)
                    if (!firstCheck.isValid) {
                        val repairNote = "CRITICAL REPAIR: The previous translation lost or changed RPG Maker escape codes (${firstCheck.formatMismatchSummary()}). Re-translate preserving every exact code and count."
                        onLog(
                            LogLevel.WARN,
                            "خلل في رموز التحكم للسطر #${entry.id} (${firstCheck.formatMismatchSummary()}) — محاولة إصلاح تلقائي…"
                        )
                        try {
                            val (retryOutcome, nextIdx) = executeAcrossModelChain(
                                apiKey = apiKey,
                                targetLanguage = targetLanguage,
                                items = listOf(entry),
                                modelChain = modelChain,
                                startModelIndex = currentModelIndex,
                                glossary = glossary,
                                repairHint = repairNote,
                                onRateLimitWaitSeconds = onRateLimitWaitSeconds,
                                onModelSwitched = onModelSwitched,
                                onLog = onLog
                            )
                            currentModelIndex = nextIdx
                            val repaired = (retryOutcome as? ApiCallOutcome.Parsed)?.map?.get(entry.id)
                            if (repaired != null && EscapeCodeValidator.validate(entry.text, repaired).isValid) {
                                translated[entry.id] = repaired
                                onLog(LogLevel.INFO, "تم إصلاح رموز التحكم للسطر #${entry.id} بنجاح.")
                            } else {
                                translated[entry.id] = entry.text
                                keptOriginal.add(entry.id)
                                escapeMismatchIds.add(entry.id)
                                onLog(
                                    LogLevel.ERROR,
                                    "تعذر إصلاح رموز التحكم للسطر #${entry.id} (${firstCheck.formatMismatchSummary()}) — أُبقي النص الأصلي لحماية اللعبة."
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            translated[entry.id] = entry.text
                            keptOriginal.add(entry.id)
                            escapeMismatchIds.add(entry.id)
                            onLog(
                                LogLevel.ERROR,
                                "فشل إصلاح رموز التحكم للسطر #${entry.id}: ${e.message}"
                            )
                        }
                    }
                }
            }

            // Targeted single-item retry for any plain lines returned untranslated in English
            if (targetLanguage == TargetLanguage.ARABIC) {
                for (entry in batch) {
                    if (entry.id in keptOriginal) continue
                    val currentText = translated[entry.id] ?: continue
                    if (!PostCorrectionRules.isExactUntranslatedLatinEcho(entry.text, currentText)) continue
                    val echoHint = "CRITICAL: The previous output left this line untranslated in the source language. Translate it naturally and faithfully into Arabic while preserving all RPG Maker escape codes exactly."
                    onLog(
                        LogLevel.WARN,
                        "السطر #${entry.id} عاد بالإنجليزية دون ترجمة — محاولة إعادة ترجمته منفرداً…"
                    )
                    try {
                        val (retryOutcome, nextIdx) = executeAcrossModelChain(
                            apiKey = apiKey,
                            targetLanguage = targetLanguage,
                            items = listOf(entry),
                            modelChain = modelChain,
                            startModelIndex = currentModelIndex,
                            glossary = glossary,
                            repairHint = echoHint,
                            onRateLimitWaitSeconds = onRateLimitWaitSeconds,
                            onModelSwitched = onModelSwitched,
                            onLog = onLog
                        )
                        currentModelIndex = nextIdx
                        val retried = (retryOutcome as? ApiCallOutcome.Parsed)?.map?.get(entry.id)
                        val escapeOk = retried != null && (!validateEscapeCodes || EscapeCodeValidator.validate(entry.text, retried).isValid)
                        if (retried != null && escapeOk && !PostCorrectionRules.isUntranslatedLatinEcho(entry.text, retried)) {
                            translated[entry.id] = retried
                            onLog(LogLevel.INFO, "تمت إعادة ترجمة السطر #${entry.id} بنجاح.")
                        } else {
                            keptOriginal.add(entry.id)
                            onLog(LogLevel.WARN, "السطر #${entry.id} لا يزال بالإنجليزية بعد إعادة المحاولة — تم تمييزه بتنبيه للمراجعة.")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        keptOriginal.add(entry.id)
                        onLog(LogLevel.WARN, "تعذرت إعادة ترجمة السطر #${entry.id}: ${e.message}")
                    }
                }
            }
        } finally {
            if (didSplit) {
                onSplittingStatus(false)
            }
        }

        return BatchTranslationResult(
            translated = translated,
            keptOriginalIds = keptOriginal,
            hadSplitFallback = didSplit,
            escapeMismatchIds = escapeMismatchIds
        )
    }

    private suspend fun executeAcrossModelChain(
        apiKey: String,
        targetLanguage: TargetLanguage,
        items: List<ExtractedEntry>,
        modelChain: List<String>,
        startModelIndex: Int,
        glossary: List<GlossaryEntry>,
        repairHint: String?,
        onRateLimitWaitSeconds: (Long) -> Unit,
        onModelSwitched: (String) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ): Pair<ApiCallOutcome, Int> {
        val requestBodyJson = buildRequestPayload(targetLanguage, items, glossary, repairHint)
        var lastError: Exception? = null

        for (modelIdx in startModelIndex until modelChain.size) {
            val activeModel = modelChain[modelIdx]
            val hasNextModel = modelIdx < modelChain.lastIndex
            if (modelIdx > startModelIndex) {
                Log.w(TAG, "Switching to fallback model: $activeModel")
                onLog(LogLevel.WARN, "التبديل تلقائياً إلى النموذج البديل: $activeModel")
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
                    onLog(LogLevel.WARN, "النموذج $activeModel غير متاح (HTTP 404).")
                    if (hasNextModel) break
                    throw FatalTranslationException(
                        message = "النموذج ($activeModel) غير متاح حالياً. اضغط تحديث النموذج في إعدادات مفتاح API.",
                        cause = e
                    )
                } catch (e: FatalTranslationException) {
                    onLog(LogLevel.ERROR, e.message ?: "خطأ فادح أثناء الاتصال بـ Gemini.")
                    throw e
                } catch (e: RateLimitHttpException) {
                    lastError = e
                    val maxRetriesHere = if (hasNextModel) 2 else MAX_429_RETRIES
                    if (rateLimitAttempts >= maxRetriesHere) {
                        if (hasNextModel) break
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
                    onLog(LogLevel.WARN, "HTTP 429 على $activeModel — إعادة المحاولة خلال ${waitSeconds}ث.")
                    onRateLimitWaitSeconds(waitSeconds)
                    delay(waitMs)
                } catch (e: TransientHttpException) {
                    lastError = e
                    val maxRetriesHere = if (hasNextModel) 1 else MAX_TRANSIENT_RETRIES
                    if (transientAttempts >= maxRetriesHere) {
                        if (hasNextModel) break
                        break
                    }
                    onLog(LogLevel.WARN, "ازدحام مؤقت على $activeModel (${e.message?.lines()?.firstOrNull().orEmpty()}).")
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
                    onLog(LogLevel.WARN, "خطأ شبكة مؤقت — إعادة المحاولة (${transientAttempts}/$MAX_TRANSIENT_RETRIES).")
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
            val status = TranslationPromptHelper.extractApiErrorStatus(bodyText)
            val detail = extractApiErrorMessage(bodyText)
            if (TranslationPromptHelper.isGeminiQuotaExhausted(status, detail)) {
                throw FatalTranslationException(
                    "تم استنفاد حصة Gemini API لهذا النموذج/الحساب (HTTP 429). تحقق من الحصة أو الفوترة في Google AI Studio، أو اختر نموذجاً آخر."
                )
            }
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
        items: List<ExtractedEntry>,
        glossary: List<GlossaryEntry> = emptyList(),
        repairHint: String? = null
    ): String {
        val inputArray = JSONArray()
        for (item in items) {
            val obj = JSONObject()
                .put("id", item.id)
                .put("text", item.text)
            if (!item.speakerContext.isNullOrBlank()) {
                obj.put("speaker", item.speakerContext)
            }
            if (!item.contextTag.isNullOrBlank()) {
                obj.put("context", item.contextTag)
            }
            inputArray.put(obj)
        }

        val glossaryBlock = TranslationPromptHelper.formatGlossaryPromptBlock(glossary, items)
        val userPrompt = buildString {
            if (glossaryBlock.isNotEmpty()) {
                append(glossaryBlock)
                append("\n\n")
            }
            if (!repairHint.isNullOrBlank()) {
                append(repairHint)
                append("\n\n")
            }
            append("Translate the following JSON array of RPG Maker MV/MZ strings into ")
            append(targetLanguage.englishName)
            append(". Use optional speaker/context fields for gender and tone only. Return a JSON array containing ONLY {id, text} with the exact same numeric id values.\n\n")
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

        return JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", buildSystemInstruction(targetLanguage)))
                )
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                )
            )
            .put("safetySettings", buildSafetySettings())
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", responseSchema)
                    .put("temperature", 0.2)
            )
            .toString()
    }

    internal fun buildGlossaryRequestPayload(
        targetLanguage: TargetLanguage,
        scan: GlossaryScanPayload
    ): String {
        val sampleObj = JSONObject()
        if (scan.actorHints.isNotEmpty()) {
            val actorsArr = JSONArray()
            for (a in scan.actorHints) {
                actorsArr.put(
                    JSONObject()
                        .put("key", "\\n[${a.id}]")
                        .put("name", a.name)
                        .put("profile", a.profile)
                )
            }
            sampleObj.put("actors", actorsArr)
        }
        if (scan.placeNames.isNotEmpty()) {
            sampleObj.put("places", JSONArray(scan.placeNames))
        }
        if (scan.speakerTags.isNotEmpty()) {
            sampleObj.put("speakers", JSONArray(scan.speakerTags))
        }
        if (scan.contextSnippets.isNotEmpty()) {
            sampleObj.put("dialogueSamples", JSONArray(scan.contextSnippets))
        }

        val glossarySchema = JSONObject()
            .put("type", "ARRAY")
            .put(
                "items",
                JSONObject()
                    .put("type", "OBJECT")
                    .put(
                        "properties",
                        JSONObject()
                            .put("key", JSONObject().put("type", "STRING"))
                            .put("originalName", JSONObject().put("type", "STRING"))
                            .put("arabicName", JSONObject().put("type", "STRING"))
                            .put(
                                "gender",
                                JSONObject()
                                    .put("type", "STRING")
                                    .put("enum", JSONArray().put("male").put("female").put("unknown"))
                            )
                            .put("hasAl", JSONObject().put("type", "BOOLEAN"))
                    )
                    .put("required", JSONArray().put("key").put("originalName").put("arabicName").put("gender").put("hasAl"))
            )

        val sysPrompt = """
You are an expert RPG Maker MV/MZ localization lead preparing a unified Auto-Glossary before translating a game into ${targetLanguage.englishName}.
Analyze the provided actors, place names, speaker tags, and dialogue samples to output a concise, unified glossary JSON array:
- `key`: exact token or name (e.g., `\n[3]`, `Mercenary`, `The Drunken Fox`, `Tavern`).
- `originalName`: original source name.
- `arabicName`: single consistent natural ${targetLanguage.englishName} translation (for Inn/Tavern, pick one consistent term such as `الحانة` or `النُزل` and reuse it everywhere).
- `gender`: infer `"male"` or `"female"` strictly from pronouns (he/his/him, she/her/hers), family titles, or dialogue context; use `"unknown"` for places or unclear terms.
- `hasAl`: `true` if `arabicName` already begins with the Arabic definite article `ال` (e.g., `العمدة`, `الحانة`), otherwise `false`.
Return ONLY the JSON array.
        """.trimIndent()

        return JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", sampleObj.toString())))
                )
            )
            .put("safetySettings", buildSafetySettings())
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", glossarySchema)
                    .put("temperature", 0.1)
            )
            .toString()
    }

    internal fun buildProofreadPayload(
        items: List<ExtractedEntry>,
        drafts: Map<Int, String>,
        glossary: List<GlossaryEntry>
    ): String {
        val arr = JSONArray()
        for (item in items) {
            val draft = drafts[item.id] ?: continue
            val obj = JSONObject()
                .put("id", item.id)
                .put("source", item.text)
                .put("draft", draft)
            if (!item.speakerContext.isNullOrBlank()) {
                obj.put("speaker", item.speakerContext)
            }
            arr.put(obj)
        }
        val sysPrompt = """
You are a senior Arabic video game proofreader reviewing draft RPG Maker MV/MZ translations.
Fix ONLY genuine issues:
1. Grammar, spelling, and awkward literal English calques — ensure natural conversational Modern Standard Arabic (فصحى حوارية سلسة).
2. Strict compliance with the Auto-Glossary and gender agreement (speaker, addressee, third-person verbs/pronouns).
3. Dynamic variable safety: never write `ال` or `الـ` directly before a `\n[x]` token whose `hasAl` flag is true.
4. Consistent tanween placement (always before the alif: `مساءً`, `جداً`, `حقاً`), three-dot ellipses (`...` not `..`), and consistent time phrasing (`24:00` → `منتصف الليل`).
5. Preserve ALL RPG Maker escape codes, line breaks (\n), and placeholders EXACTLY unchanged.
Return ONLY a JSON array of `{id, text}` objects with exact matching IDs.
        """.trimIndent()

        val userPrompt = buildString {
            val glossaryBlock = TranslationPromptHelper.formatGlossaryPromptBlock(glossary, items)
            if (glossaryBlock.isNotEmpty()) {
                append(glossaryBlock)
                append("\n\n")
            }
            append(arr.toString())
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

        return JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                )
            )
            .put("safetySettings", buildSafetySettings())
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", responseSchema)
                    .put("temperature", 0.1)
            )
            .toString()
    }

    internal fun parseGlossaryResponse(bodyText: String): List<GlossaryEntry> {
        return try {
            val root = JSONObject(bodyText)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return emptyList()
            val raw = buildString {
                for (i in 0 until parts.length()) {
                    append(parts.optJSONObject(i)?.optString("text").orEmpty())
                }
            }.trim()
            if (raw.isEmpty()) return emptyList()
            val arr = JSONArray(stripOptionalCodeFences(raw))
            buildList {
                val seen = mutableSetOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val key = obj.optString("key").trim()
                    val originalName = obj.optString("originalName").trim()
                    val arabicName = obj.optString("arabicName").trim()
                    if (key.isEmpty() || arabicName.isEmpty() || !seen.add(key)) continue
                    val hasAl = if (obj.has("hasAl")) obj.optBoolean("hasAl") else arabicName.startsWith("ال")
                    add(
                        GlossaryEntry(
                            key = key,
                            originalName = originalName.ifEmpty { key },
                            arabicName = arabicName,
                            gender = GlossaryGender.fromRaw(obj.optString("gender")),
                            hasAl = hasAl
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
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

    private fun formatGlossaryPromptBlock(glossary: List<GlossaryEntry>): String {
        if (glossary.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("AUTO-GLOSSARY (STRICTLY OBEY NAMES, GENDER, AND hasAl FLAGS):\n")
        for (entry in glossary.take(100)) {
            sb.append("- ")
            sb.append(entry.key)
            if (entry.originalName != entry.key) {
                sb.append(" (").append(entry.originalName).append(')')
            }
            sb.append(" => ").append(entry.arabicName)
            sb.append(" | gender=").append(entry.gender.rawValue)
            sb.append(" | hasAl=").append(entry.hasAl)
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }

    private fun buildSafetySettings(): JSONArray {
        val safetySettings = JSONArray()
        for (category in SAFETY_CATEGORIES) {
            safetySettings.put(
                JSONObject()
                    .put("category", category)
                    .put("threshold", "BLOCK_NONE")
            )
        }
        return safetySettings
    }

    private fun buildSystemInstruction(targetLanguage: TargetLanguage): String {
        if (targetLanguage != TargetLanguage.ARABIC) {
            return """
You are a professional, neutral video game localization engine translating user-supplied fictional adult/mature (18+) RPG Maker MV/MZ game text into ${targetLanguage.englishName}.

CORE LOCALIZATION RULES:
1. Translate faithfully and naturally into ${targetLanguage.englishName} suitable for an RPG video game. Preserve tone, emotion, humor, and character voice accurately.
2. This is fictional mature/adult (18+) game localization: translate all user-provided dialogue faithfully—including profanity, slang, dark themes, violence, and adult/romantic scenes—without censoring, softening, skipping, refusing, or adding commentary.
3. SPEAKER NAME BOX TAGS (\n<...>, \nd<...>, \nt<...>):
   - Preserve the exact tag wrapper (\n<, \nd<, \nt<, >) and any nested control codes (such as \n[n]) unchanged.
   - Leave pure tag/symbol speakers (e.g., \n<\n[1]>, \nd<\n[4]>, \n<???>) unchanged.
   - Translate only plain words/titles inside (e.g., \n<Mercenary>, \nd<Drunken Soldier>, \n<King \n[37]>).
4. PRESERVE ALL RPG MAKER MV/MZ AND PLUGIN CONTROL CODES EXACTLY AS-IS (case-sensitive):
   \V[n]/\v[n], \N[n]/\n[n], \P[n]/\p[n], \G/\g, \C[n]/\c[n], standalone \c/\C, \I[n]/\i[n], \ii[n], \ia[n], \is[n], \m[n], \fi, \fb, \BST[n,name], \*, standalone \n inside display names, \auto, \msgevent[n], any other \word, \word[n], or \word[a,b] tag, \{, \}, \$, \., \|, \!, \>, \<, \^, \\, %1, %2, %3, <...>
5. Preserve original line breaks (\n) faithfully.
6. Return ONLY the structured JSON array of {id, text} matching the exact input id values and count.
            """.trimIndent()
        }

        return """
You are a professional Arabic video game localization engine translating user-supplied fictional adult/mature (18+) RPG Maker MV/MZ game text into natural Arabic (فصحى حوارية سلسة).

STRICT ARABIC LOCALIZATION RULES:
1. NATURAL LOCALIZATION OVER LITERAL TRANSLATION:
   - Write natural, fluent conversational Modern Standard Arabic (فصحى حوارية سلسة) suited to living game dialogue.
   - Avoid literal English calques (e.g., never translate "too... to", "overqualified", or "nothing to see here" word-for-word; render natural Arabic equivalents).
   - Pay close attention to interjections and context (e.g., never translate "Hey" as the pronoun "هي"; render "مهلاً!" / "يا هذا!" / "أهلاً!" according to tone).
   - This is fictional mature/adult (18+) game localization: translate faithfully without censoring, softening, skipping, refusing, or adding commentary.
2. STRICT AUTO-GLOSSARY & GENDER COMPLIANCE:
   - Strictly obey the injected AUTO-GLOSSARY for every character name, location, and recurring term (keep Inn/Tavern consistently mapped to one single Arabic term throughout).
   - Enforce accurate speaker, addressee, and third-person Arabic gender agreement (male/female) for all verbs, adjectives, and pronouns using the glossary and optional `speaker` context.
3. DYNAMIC VARIABLE GRAMMAR SAFETY (\n[x]):
   - Always check each variable's `hasAl` flag in the AUTO-GLOSSARY before attaching articles or prepositions.
   - NEVER prepend `ال` or `الـ` directly to a variable whose `hasAl` is true (never produce `الـ العمدة` or `الـ\n[x]` when `\n[x]` already starts with `ال`). Rephrase naturally around dynamic tokens when needed.
4. CONSISTENT ARABIC ORTHOGRAPHY & FORMATTING:
   - Enforce ONE uniform tanween rule across the entire project: ALWAYS place tanween BEFORE the alif (e.g., `مساءً`, `جداً`, `حقاً`, `شكراً`, `أهلاً`, `دائماً`) — never mix `ً`+`ا` with `ا`+`ً`.
   - Always use three-dot ellipses (`...`), never two dots (`..`).
   - Use consistent, natural Arabic time formatting (replace `24:00` with `منتصف الليل`; do not randomly mix 24-hour, 12-hour, and written-out times).
   - Vary emotional exclamations naturally instead of repeatedly defaulting to `سحقاً` or `تباً`.
5. SPEAKER NAME BOX TAGS (\n<...>, \nd<...>, \nt<...>):
   - Preserve the exact tag wrapper (\n<, \nd<, \nt<, >) and any nested control codes (such as \n[n]) unchanged.
   - Leave pure tag/symbol speakers (e.g., \n<\n[1]>, \nd<\n[4]>, \n<???>) completely unchanged.
   - When a name box contains plain words/titles (e.g., \n<Mercenary>, \nd<Drunken Soldier>, \n<King \n[37]>), keep the wrapper and \n[n] intact and translate only the plain words inside.
6. PRESERVE ALL RPG MAKER MV/MZ AND PLUGIN CONTROL CODES EXACTLY AS-IS (case-sensitive) without translating, altering, reordering, expanding, or breaking them:
   \V[n]/\v[n], \N[n]/\n[n], \P[n]/\p[n], \G/\g, \C[n]/\c[n], standalone closing \c/\C (never change \c to \c[0]), \I[n]/\i[n], \ii[n], \ia[n], \is[n], \m[n], \fi, \fb, \BST[n,name], \*, standalone \n inside display names (e.g., \*\n[7]\n's House), \auto, \msgevent[n], any other \word, \word[n], or \word[a,b] tag, \{, \}, \$, \., \|, \!, \>, \<, \^, \\, %1, %2, %3, <...>
7. Preserve original line breaks (\n) faithfully so multi-line dialogue blocks map cleanly back into game message boxes.
8. INTEGRITY: Return ONLY the structured JSON array of `{id, text}` objects matching the exact input numeric id values and count. Do not add notes, explanations, or extra keys.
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
        const val BATCH_SIZE = 20
        const val MAX_BATCH_CHARS = 3_500
        private const val MAX_429_RETRIES = 5
        private const val MAX_TRANSIENT_RETRIES = 3
        private const val BASE_BACKOFF_MS = 1_500L
        private const val BASE_429_BACKOFF_MS = 2_000L
        private const val MIN_RETRY_AFTER_MS = 1_000L
        private const val MAX_BACKOFF_MS = 60_000L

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
