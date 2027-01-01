package com.example.engine

import android.util.Log
import com.example.data.AiProvider
import com.example.data.ArabicDialect
import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.LogLevel
import com.example.data.SecureApiKeyStore
import com.example.data.TargetLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * OpenAI Platform REST API localization engine (api.openai.com/v1).
 * - Uses user-supplied API key strictly in the Authorization: Bearer header (never logged).
 * - Discovers available chat models via /v1/models and ranks fast, high-quality translation models.
 * - Uses strict JSON Schema object wrappers ({ items: [...] }) for structured outputs.
 * - Skips custom temperature on reasoning/GPT-5 models that reject it.
 * - Shares identical Auto-Glossary, Arabic localization rules, EscapeCodeValidator repair retry,
 *   batch split fallback on content_filter/refusal, and optional proofreading with Gemini.
 */
class OpenAiTranslatorEngine(
    private val httpClient: OkHttpClient = TranslationPromptHelper.defaultHttpClient(),
    private val arabicDialectProvider: () -> ArabicDialect = { ArabicDialect.MSA }
) : TranslatorApiEngine {

    override val provider: AiProvider = AiProvider.OPENAI
    override val defaultModelChain: List<String> = DEFAULT_MODEL_CHAIN

    internal sealed interface ApiCallOutcome {
        data class Parsed(val map: Map<Int, String>) : ApiCallOutcome
        data class RetryableBatchSplit(val reason: String) : ApiCallOutcome
    }

    override suspend fun fetchRankedModels(apiKey: String): RankedModelsResult =
        withContext(Dispatchers.IO) {
            val trimmedKey = apiKey.trim()
            if (trimmedKey.isEmpty()) {
                return@withContext RankedModelsResult(DEFAULT_MODEL_CHAIN, isFallback = true)
            }
            try {
                val request = Request.Builder()
                    .url(MODELS_ENDPOINT)
                    .addHeader("Authorization", "Bearer $trimmedKey")
                    .get()
                    .build()
                val (code, body, _) = TranslationPromptHelper.awaitCall(httpClient.newCall(request))
                if (code !in 200..299) {
                    Log.w(TAG, "OpenAI model discovery returned HTTP $code; using fallback chain")
                    return@withContext RankedModelsResult(DEFAULT_MODEL_CHAIN, isFallback = true)
                }
                val ranked = selectRankedOpenAiModels(body)
                if (ranked.isNotEmpty()) {
                    RankedModelsResult(ranked, isFallback = false)
                } else {
                    RankedModelsResult(DEFAULT_MODEL_CHAIN, isFallback = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "OpenAI model discovery failed; using fallback chain", e)
                RankedModelsResult(DEFAULT_MODEL_CHAIN, isFallback = true)
            }
        }

    internal fun selectRankedOpenAiModels(modelsResponseJson: String): List<String> {
        return try {
            val root = JSONObject(modelsResponseJson)
            val data = root.optJSONArray("data") ?: return emptyList()
            val candidates = mutableListOf<String>()

            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isEmpty()) continue
                val lower = id.lowercase()

                val isChatFamily = lower.startsWith("gpt-4") ||
                    lower.startsWith("gpt-5") ||
                    lower.startsWith("gpt-3.5-turbo") ||
                    lower.startsWith("o3") ||
                    lower.startsWith("o4")
                if (!isChatFamily) continue
                if (EXCLUDED_NAME_TOKENS.any { token -> lower.contains(token) }) continue

                candidates.add(id)
            }

            candidates.distinct().sortedWith(
                compareByDescending<String> { scoreModelPriority(it) }
                    .thenBy { it.length }
                    .thenBy { it }
            )
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun scoreModelPriority(modelId: String): Int {
        val lower = modelId.lowercase()
        val isSnapshot = SNAPSHOT_DATE_REGEX.containsMatchIn(lower)
        val base = when {
            lower == "gpt-4.1-mini" -> 100
            lower == "gpt-4o-mini" -> 98
            lower == "gpt-4.1-nano" -> 95
            lower == "gpt-5-mini" -> 92
            lower == "gpt-5-nano" -> 90
            lower == "gpt-4.1" -> 86
            lower == "gpt-4o" -> 84
            lower == "gpt-5" -> 80
            lower.startsWith("gpt-4.1-mini") -> 75
            lower.startsWith("gpt-4o-mini") -> 74
            lower.startsWith("gpt-4.1-nano") -> 72
            lower.startsWith("gpt-5-mini") -> 70
            lower.startsWith("gpt-5-nano") -> 68
            lower.startsWith("gpt-4.1") -> 64
            lower.startsWith("gpt-4o") -> 62
            lower.startsWith("gpt-5") -> 58
            lower.startsWith("gpt-4-turbo") -> 50
            lower.startsWith("o4-mini") -> 45
            lower.startsWith("o3-mini") -> 42
            lower.startsWith("gpt-3.5-turbo") -> 30
            else -> 10
        }
        return if (isSnapshot) base - 25 else base
    }

    override suspend fun generateAutoGlossary(
        apiKey: String,
        targetLanguage: TargetLanguage,
        scanPayload: GlossaryScanPayload,
        modelChain: List<String>,
        onLog: (LogLevel, String) -> Unit
    ): List<GlossaryEntry> = withContext(Dispatchers.IO) {
        if (scanPayload.isEmpty()) return@withContext emptyList()
        val safeChain = modelChain
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { DEFAULT_MODEL_CHAIN }
            .take(TranslationPromptHelper.MAX_AUXILIARY_MODELS)

        for ((idx, modelId) in safeChain.withIndex()) {
            val hasNext = idx < safeChain.lastIndex
            try {
                val payloadJson = buildGlossaryPayload(modelId, targetLanguage, scanPayload)
                val request = Request.Builder()
                    .url(CHAT_COMPLETIONS_ENDPOINT)
                    .addHeader("Authorization", "Bearer ${apiKey.trim()}")
                    .addHeader("Content-Type", "application/json; charset=utf-8")
                    .post(payloadJson.toRequestBody(TranslationPromptHelper.JSON_MEDIA_TYPE))
                    .build()
                val (code, body, _) = TranslationPromptHelper.awaitCall(httpClient.newCall(request))
                if (code !in 200..299) {
                    val errCode = TranslationPromptHelper.extractApiErrorCode(body)
                    val detail = TranslationPromptHelper.extractApiErrorMessage(body)
                    if (code in 401..403) {
                        throw FatalTranslationException(
                            "مفتاح OpenAI API غير صالح أو لا يملك صلاحية الوصول (HTTP $code): $detail"
                        )
                    }
                    if (code == 429 && TranslationPromptHelper.isOpenAiBillingExhausted(errCode, detail)) {
                        throw FatalTranslationException(
                            "رصيد حساب OpenAI Platform غير كافٍ (لا يوجد رصيد متبقٍ في API). اشحن الرصيد في platform.openai.com/settings/organization/billing أو بدّل إلى مفتاح آخر."
                        )
                    }
                    onLog(LogLevel.WARN, "فشل بناء القاموس عبر OpenAI ($modelId, HTTP $code): $detail")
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
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { DEFAULT_MODEL_CHAIN }
            .take(TranslationPromptHelper.MAX_AUXILIARY_MODELS)

        for (modelId in safeChain) {
            try {
                val payloadJson = buildProofreadPayload(modelId, items, draftTranslations, glossary)
                val request = Request.Builder()
                    .url(CHAT_COMPLETIONS_ENDPOINT)
                    .addHeader("Authorization", "Bearer ${apiKey.trim()}")
                    .addHeader("Content-Type", "application/json; charset=utf-8")
                    .post(payloadJson.toRequestBody(TranslationPromptHelper.JSON_MEDIA_TYPE))
                    .build()
                val (code, body, _) = TranslationPromptHelper.awaitCall(httpClient.newCall(request))
                if (code !in 200..299) {
                    val errCode = TranslationPromptHelper.extractApiErrorCode(body)
                    val detail = TranslationPromptHelper.extractApiErrorMessage(body)
                    if (code in 401..403 || (code == 429 && TranslationPromptHelper.isOpenAiBillingExhausted(errCode, detail))) {
                        onLog(LogLevel.WARN, "توقف التدقيق اللغوي عبر OpenAI بسبب المفتاح أو نفاد الرصيد (HTTP $code).")
                        return@withContext draftTranslations
                    }
                    onLog(LogLevel.WARN, "تعذر التدقيق اللغوي عبر $modelId (HTTP $code) — الإبقاء على المسودة الحالية.")
                    continue
                }
                val parsed = parseChatResponse(body, items)
                if (parsed is ApiCallOutcome.Parsed && parsed.map.isNotEmpty()) {
                    val merged = draftTranslations.toMutableMap()
                    for (entry in items) {
                        val candidate = parsed.map[entry.id] ?: continue
                        if (EscapeCodeValidator.validate(entry.text, candidate).isValid) {
                            merged[entry.id] = candidate
                        }
                    }
                    return@withContext merged
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onLog(LogLevel.WARN, "تجاوز التدقيق اللغوي لهذه الدفعة عبر $modelId: ${e.message}")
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
        onLog: (LogLevel, String) -> Unit,
        sourceFileName: String?
    ): BatchTranslationResult {
        if (batch.isEmpty()) return BatchTranslationResult(emptyMap(), emptySet())
        val modelChain = (listOf(modelId) + fallbackModels)
            .map { it.trim() }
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
                onLog = onLog,
                sourceFileName = sourceFileName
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
                            "استجابة ناقصة من OpenAI (${missing.size}/${items.size} نص مفقود) — جاري تقسيم الدفعة."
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
                        onLog(LogLevel.WARN, "أُبقي النص الأصلي للسطر #${single.id} (لم يُرجع OpenAI ترجمة).")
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
                        onLog(LogLevel.WARN, "تقسيم دفعة OpenAI (${items.size} نصوص): ${outcome.reason}")
                        val mid = items.size / 2
                        processRecursive(items.subList(0, mid), depth + 1)
                        processRecursive(items.subList(mid, items.size), depth + 1)
                    }
                }
            }
        }

        try {
            processRecursive(batch, depth = 0)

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
                                onLog = onLog,
                                sourceFileName = sourceFileName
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

            if (targetLanguage == TargetLanguage.ARABIC) {
                for (entry in batch) {
                    if (entry.id in keptOriginal) continue
                    val currentText = translated[entry.id] ?: continue
                    if (!PostCorrectionRules.isExactUntranslatedLatinEcho(entry.text, currentText)) continue
                    val echoHint = "CRITICAL: The previous output left this line untranslated in the source language. Translate it naturally and faithfully into Arabic while preserving all RPG Maker escape codes exactly."
                    onLog(
                        LogLevel.WARN,
                        "السطر #${entry.id} عاد بالإنجليزية دون ترجمة من OpenAI — محاولة إعادة ترجمته منفرداً…"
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
        onLog: (LogLevel, String) -> Unit,
        sourceFileName: String? = null
    ): Pair<ApiCallOutcome, Int> {
        var lastError: Exception? = null

        for (modelIdx in startModelIndex until modelChain.size) {
            val activeModel = modelChain[modelIdx]
            val hasNextModel = modelIdx < modelChain.lastIndex
            if (modelIdx > startModelIndex) {
                Log.w(TAG, "Switching to fallback OpenAI model: $activeModel")
                onLog(LogLevel.WARN, "التبديل تلقائياً إلى نموذج OpenAI البديل: $activeModel")
                onModelSwitched(activeModel)
            }

            val requestBodyJson = buildChatPayload(activeModel, targetLanguage, items, glossary, repairHint, sourceFileName)
            var rateLimitAttempts = 0
            var transientAttempts = 0

            while (true) {
                try {
                    val outcome = sendSingleRequest(apiKey, requestBodyJson, items)
                    return outcome to modelIdx
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ModelUnavailableException) {
                    lastError = e
                    onLog(LogLevel.WARN, "نموذج OpenAI ($activeModel) غير متاح (HTTP 404).")
                    if (hasNextModel) break
                    throw FatalTranslationException(
                        message = "نموذج OpenAI ($activeModel) غير متاح حالياً لحسابك. حدّث القائمة أو اختر نموذجاً آخر.",
                        cause = e
                    )
                } catch (e: FatalTranslationException) {
                    onLog(LogLevel.ERROR, e.message ?: "خطأ فادح أثناء الاتصال بـ OpenAI.")
                    throw e
                } catch (e: RateLimitHttpException) {
                    lastError = e
                    val maxRetriesHere = if (hasNextModel) 2 else MAX_429_RETRIES
                    if (rateLimitAttempts >= maxRetriesHere) {
                        if (hasNextModel) break
                        throw FatalTranslationException(
                            message = "تم تجاوز حد الطلبات في OpenAI (HTTP 429).\nيرجى زيادة الفاصل بين الدفعات أو المحاولة لاحقاً.",
                            cause = e
                        )
                    }
                    val computedBackoff = (BASE_429_BACKOFF_MS * (1L shl rateLimitAttempts))
                        .coerceAtMost(TranslationPromptHelper.MAX_BACKOFF_MS)
                    val waitMs = (e.retryAfterMs ?: computedBackoff)
                        .coerceIn(TranslationPromptHelper.MIN_RETRY_AFTER_MS, TranslationPromptHelper.MAX_BACKOFF_MS)
                    rateLimitAttempts++
                    val waitSeconds = ((waitMs + 999L) / 1000L).coerceAtLeast(1L)
                    onLog(LogLevel.WARN, "HTTP 429 على $activeModel — إعادة المحاولة خلال ${waitSeconds}ث.")
                    onRateLimitWaitSeconds(waitSeconds)
                    delay(waitMs)
                } catch (e: TransientHttpException) {
                    lastError = e
                    val maxRetriesHere = if (hasNextModel) 1 else MAX_TRANSIENT_RETRIES
                    if (transientAttempts >= maxRetriesHere) {
                        break
                    }
                    onLog(LogLevel.WARN, "ازدحام مؤقت على OpenAI $activeModel (${e.message?.lines()?.firstOrNull().orEmpty()}).")
                    val waitMs = (BASE_BACKOFF_MS * (1L shl transientAttempts))
                        .coerceAtMost(TranslationPromptHelper.MAX_BACKOFF_MS)
                    transientAttempts++
                    delay(waitMs)
                } catch (e: IOException) {
                    lastError = e
                    if (transientAttempts >= MAX_TRANSIENT_RETRIES) {
                        throw FatalTranslationException(
                            message = "تعذر الاتصال بخادم OpenAI. تحقق من اتصال الإنترنت وحاول مجدداً." +
                                (e.message?.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: ""),
                            cause = e
                        )
                    }
                    val waitMs = (BASE_BACKOFF_MS * (1L shl transientAttempts))
                        .coerceAtMost(TranslationPromptHelper.MAX_BACKOFF_MS)
                    transientAttempts++
                    onLog(LogLevel.WARN, "خطأ شبكة مؤقت — إعادة المحاولة (${transientAttempts}/$MAX_TRANSIENT_RETRIES).")
                    delay(waitMs)
                }
            }
        }

        throw FatalTranslationException(
            message = lastError?.message ?: "فشل الاتصال بخدمة OpenAI بعد عدة محاولات.",
            cause = lastError
        )
    }

    private suspend fun sendSingleRequest(
        apiKey: String,
        payloadJson: String,
        expectedItems: List<ExtractedEntry>
    ): ApiCallOutcome = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(CHAT_COMPLETIONS_ENDPOINT)
            .addHeader("Authorization", "Bearer ${apiKey.trim()}")
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .post(payloadJson.toRequestBody(TranslationPromptHelper.JSON_MEDIA_TYPE))
            .build()

        val (code, bodyText, retryAfterHeader) = TranslationPromptHelper.awaitCall(httpClient.newCall(request))

        if (code == 429) {
            val errCode = TranslationPromptHelper.extractApiErrorCode(bodyText)
            val detail = TranslationPromptHelper.extractApiErrorMessage(bodyText)
            if (TranslationPromptHelper.isOpenAiBillingExhausted(errCode, detail)) {
                throw FatalTranslationException(
                    "رصيد حساب OpenAI Platform غير كافٍ (لا يوجد رصيد متبقٍ في API). اشحن الرصيد في platform.openai.com/settings/organization/billing أو بدّل إلى مفتاح آخر."
                )
            }
            throw RateLimitHttpException(
                message = "تجاوز حد الطلبات في OpenAI (HTTP 429)${if (detail.isNotBlank()) "\n$detail" else ""}",
                retryAfterMs = TranslationPromptHelper.parseRetryAfterMs(retryAfterHeader)
            )
        }

        if (code in 500..599) {
            val detail = TranslationPromptHelper.extractApiErrorMessage(bodyText)
            throw TransientHttpException(
                "خادم OpenAI مزدحم مؤقتاً (HTTP $code)${if (detail.isNotBlank()) "\n$detail" else ""}"
            )
        }

        if (code in 401..403) {
            val detail = TranslationPromptHelper.extractApiErrorMessage(bodyText)
            throw FatalTranslationException(
                "مفتاح OpenAI API غير صالح أو لا يملك صلاحية الوصول (HTTP $code)${if (detail.isNotBlank()) "\n$detail" else ""}"
            )
        }

        if (code == 404) {
            val detail = TranslationPromptHelper.extractApiErrorMessage(bodyText)
            throw ModelUnavailableException(
                "النموذج غير متاح في OpenAI (HTTP 404)${if (detail.isNotBlank()) "\n$detail" else ""}"
            )
        }

        if (code == 400) {
            val detail = TranslationPromptHelper.extractApiErrorMessage(bodyText)
            val errCode = TranslationPromptHelper.extractApiErrorCode(bodyText).lowercase()
            val lower = detail.lowercase()
            if ("api key" in lower || "api_key" in lower || errCode == "invalid_api_key") {
                throw FatalTranslationException("مفتاح OpenAI API غير صحيح. يرجى التحقق من المفتاح.")
            }
            if ("content_filter" in lower || "policy" in lower || "safety" in lower || "refusal" in lower) {
                return@withContext ApiCallOutcome.RetryableBatchSplit("HTTP 400 content filter")
            }
            throw FatalTranslationException("طلب غير صالح من خادم OpenAI (HTTP 400): $detail")
        }

        if (code !in 200..299) {
            val detail = TranslationPromptHelper.extractApiErrorMessage(bodyText)
            throw FatalTranslationException("تعذر إتمام طلب OpenAI (HTTP $code): $detail")
        }

        parseChatResponse(bodyText, expectedItems)
    }

    internal fun buildChatPayload(
        modelId: String,
        targetLanguage: TargetLanguage,
        items: List<ExtractedEntry>,
        glossary: List<GlossaryEntry> = emptyList(),
        repairHint: String? = null,
        sourceFileName: String? = null
    ): String {
        val inputArray = JSONArray()
        val isPureNotifyBatch = items.all { it.contextTag == "notify.356" }
        for (item in items) {
            val isNotify = item.contextTag == "notify.356"
            val obj = JSONObject()
                .put("id", item.id)
                .put("text", item.text)
            if (!isNotify) {
                if (!item.speakerContext.isNullOrBlank()) {
                    obj.put("speaker", item.speakerContext)
                }
                if (!item.speakerGender.isNullOrBlank() && item.speakerGender != "unknown") {
                    obj.put("speakerGender", item.speakerGender)
                }
                if (!item.listenerGender.isNullOrBlank() && item.listenerGender != "unknown") {
                    obj.put("listenerGender", item.listenerGender)
                }
            }
            if (!item.contextTag.isNullOrBlank()) {
                obj.put("context", item.contextTag)
            }
            inputArray.put(obj)
        }

        val glossaryBlock = TranslationPromptHelper.formatGlossaryPromptBlock(glossary, items)
        val disambiguationNote = if (targetLanguage == TargetLanguage.ARABIC && !isPureNotifyBatch) {
            BuiltInRpgGlossary.buildDisambiguationPromptNote(sourceFileName, items)
        } else ""
        val userPrompt = buildString {
            if (glossaryBlock.isNotEmpty()) {
                append(glossaryBlock)
                append("\n\n")
            }
            if (disambiguationNote.isNotEmpty()) {
                append(disambiguationNote)
                append("\n\n")
            }
            if (isPureNotifyBatch) {
                append("NOTE: This is an isolated Notify: toast notification (context = notify.356). Translate ONLY its own text cleanly with NO map/displayName words or surrounding dialogue context.\n\n")
            }
            if (!repairHint.isNullOrBlank()) {
                append(repairHint)
                append("\n\n")
            }
            append("Translate the following JSON array of strings into ")
            append(targetLanguage.englishName)
            append(". Use optional speaker/speakerGender/listenerGender/context fields strictly for Arabic gender agreement and tone. Return a JSON object {\"items\": [{\"id\": ..., \"text\": \"...\"}]} with the exact same numeric id values.\n\n")
            append(inputArray.toString())
        }

        val itemSchema = JSONObject()
            .put("type", "object")
            .put("additionalProperties", false)
            .put(
                "properties",
                JSONObject()
                    .put("id", JSONObject().put("type", "integer"))
                    .put("text", JSONObject().put("type", "string"))
            )
            .put("required", JSONArray().put("id").put("text"))

        val rootSchema = JSONObject()
            .put("type", "object")
            .put("additionalProperties", false)
            .put(
                "properties",
                JSONObject().put(
                    "items",
                    JSONObject()
                        .put("type", "array")
                        .put("items", itemSchema)
                )
            )
            .put("required", JSONArray().put("items"))

        val body = JSONObject()
            .put("model", modelId.trim().ifBlank { SecureApiKeyStore.DEFAULT_OPENAI_MODEL })
            .put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("role", "system")
                            .put("content", TranslationPromptHelper.buildSystemInstruction(targetLanguage, arabicDialectProvider()))
                    )
                    .put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", userPrompt)
                    )
            )
            .put(
                "response_format",
                JSONObject()
                    .put("type", "json_schema")
                    .put(
                        "json_schema",
                        JSONObject()
                            .put("name", "localized_entries")
                            .put("strict", true)
                            .put("schema", rootSchema)
                    )
            )

        if (supportsCustomTemperature(modelId)) {
            body.put("temperature", 0.2)
        }
        return body.toString()
    }

    internal fun buildGlossaryPayload(
        modelId: String,
        targetLanguage: TargetLanguage,
        scan: GlossaryScanPayload
    ): String {
        val sampleObj = TranslationPromptHelper.buildGlossarySampleObject(scan)
        val entrySchema = JSONObject()
            .put("type", "object")
            .put("additionalProperties", false)
            .put(
                "properties",
                JSONObject()
                    .put("key", JSONObject().put("type", "string"))
                    .put("originalName", JSONObject().put("type", "string"))
                    .put("arabicName", JSONObject().put("type", "string"))
                    .put(
                        "gender",
                        JSONObject()
                            .put("type", "string")
                            .put("enum", JSONArray().put("male").put("female").put("unknown"))
                    )
                    .put("hasAl", JSONObject().put("type", "boolean"))
            )
            .put("required", JSONArray().put("key").put("originalName").put("arabicName").put("gender").put("hasAl"))

        val rootSchema = JSONObject()
            .put("type", "object")
            .put("additionalProperties", false)
            .put(
                "properties",
                JSONObject().put(
                    "items",
                    JSONObject()
                        .put("type", "array")
                        .put("items", entrySchema)
                )
            )
            .put("required", JSONArray().put("items"))

        val body = JSONObject()
            .put("model", modelId.trim().ifBlank { SecureApiKeyStore.DEFAULT_OPENAI_MODEL })
            .put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("role", "system")
                            .put("content", TranslationPromptHelper.buildGlossarySystemPrompt(targetLanguage))
                    )
                    .put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", sampleObj.toString())
                    )
            )
            .put(
                "response_format",
                JSONObject()
                    .put("type", "json_schema")
                    .put(
                        "json_schema",
                        JSONObject()
                            .put("name", "auto_glossary")
                            .put("strict", true)
                            .put("schema", rootSchema)
                    )
            )

        if (supportsCustomTemperature(modelId)) {
            body.put("temperature", 0.1)
        }
        return body.toString()
    }

    internal fun buildProofreadPayload(
        modelId: String,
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
            if (!item.speakerContext.isNullOrBlank()) obj.put("speaker", item.speakerContext)
            if (!item.speakerGender.isNullOrBlank() && item.speakerGender != "unknown") obj.put("speakerGender", item.speakerGender)
            if (!item.listenerGender.isNullOrBlank() && item.listenerGender != "unknown") obj.put("listenerGender", item.listenerGender)
            arr.put(obj)
        }
        val glossaryBlock = TranslationPromptHelper.formatGlossaryPromptBlock(glossary, items)
        val userPrompt = buildString {
            if (glossaryBlock.isNotEmpty()) {
                append(glossaryBlock)
                append("\n\n")
            }
            append("Proofread these Arabic translations and return {\"items\": [{\"id\": ..., \"text\": \"...\"}]}.\n\n")
            append(arr.toString())
        }

        val itemSchema = JSONObject()
            .put("type", "object")
            .put("additionalProperties", false)
            .put(
                "properties",
                JSONObject()
                    .put("id", JSONObject().put("type", "integer"))
                    .put("text", JSONObject().put("type", "string"))
            )
            .put("required", JSONArray().put("id").put("text"))

        val rootSchema = JSONObject()
            .put("type", "object")
            .put("additionalProperties", false)
            .put(
                "properties",
                JSONObject().put(
                    "items",
                    JSONObject()
                        .put("type", "array")
                        .put("items", itemSchema)
                )
            )
            .put("required", JSONArray().put("items"))

        val body = JSONObject()
            .put("model", modelId.trim().ifBlank { SecureApiKeyStore.DEFAULT_OPENAI_MODEL })
            .put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("role", "system")
                            .put("content", TranslationPromptHelper.buildProofreadSystemPrompt(arabicDialectProvider()))
                    )
                    .put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", userPrompt)
                    )
            )
            .put(
                "response_format",
                JSONObject()
                    .put("type", "json_schema")
                    .put(
                        "json_schema",
                        JSONObject()
                            .put("name", "proofread_entries")
                            .put("strict", true)
                            .put("schema", rootSchema)
                    )
            )

        if (supportsCustomTemperature(modelId)) {
            body.put("temperature", 0.1)
        }
        return body.toString()
    }

    internal fun parseGlossaryResponse(bodyText: String): List<GlossaryEntry> {
        return try {
            val root = JSONObject(bodyText)
            val content = root.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
                .trim()
            if (content.isEmpty()) return emptyList()
            TranslationPromptHelper.parseGlossaryArray(content)
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun parseChatResponse(
        bodyText: String,
        expectedItems: List<ExtractedEntry>
    ): ApiCallOutcome {
        return try {
            val root = JSONObject(bodyText)
            val choices = root.optJSONArray("choices")
            if (choices == null || choices.length() == 0) {
                return ApiCallOutcome.RetryableBatchSplit("No choices returned")
            }
            val first = choices.optJSONObject(0)
                ?: return ApiCallOutcome.RetryableBatchSplit("Malformed choice")
            val finishReason = first.optString("finish_reason").orEmpty().lowercase()
            if (finishReason == "content_filter") {
                return ApiCallOutcome.RetryableBatchSplit("OpenAI content_filter")
            }

            val message = first.optJSONObject("message")
                ?: return ApiCallOutcome.RetryableBatchSplit("Missing message object")
            val refusal = message.opt("refusal")
            if (refusal is String && refusal.isNotBlank()) {
                return ApiCallOutcome.RetryableBatchSplit("Model refusal: ${refusal.take(80)}")
            }

            val rawContent = message.optString("content").orEmpty().trim()
            if (rawContent.isEmpty()) {
                return ApiCallOutcome.RetryableBatchSplit("Empty content payload")
            }

            val array = TranslationPromptHelper.extractJsonArrayFromRaw(rawContent)
                ?: return ApiCallOutcome.RetryableBatchSplit("Malformed JSON array in response")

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

    private fun supportsCustomTemperature(modelId: String): Boolean {
        val lower = modelId.trim().lowercase()
        return !(lower.startsWith("o1") ||
            lower.startsWith("o3") ||
            lower.startsWith("o4") ||
            lower.startsWith("gpt-5"))
    }

    private class TransientHttpException(message: String) : IOException(message)

    private class ModelUnavailableException(message: String) : IOException(message)

    private class RateLimitHttpException(
        message: String,
        val retryAfterMs: Long?
    ) : IOException(message)

    companion object {
        private const val TAG = "OpenAiTranslatorEngine"
        private const val MODELS_ENDPOINT = "https://api.openai.com/v1/models"
        private const val CHAT_COMPLETIONS_ENDPOINT = "https://api.openai.com/v1/chat/completions"
        private const val MAX_429_RETRIES = 5
        private const val MAX_TRANSIENT_RETRIES = 3
        private const val BASE_BACKOFF_MS = 1_500L
        private const val BASE_429_BACKOFF_MS = 2_000L

        val DEFAULT_MODEL_CHAIN = listOf(
            "gpt-4o-mini",
            "gpt-4.1-mini",
            "gpt-4.1-nano",
            "gpt-4o"
        )

        private val SNAPSHOT_DATE_REGEX = Regex("-\\d{4}-\\d{2}-\\d{2}$")

        private val EXCLUDED_NAME_TOKENS = listOf(
            "whisper",
            "tts",
            "dall-e",
            "image",
            "embedding",
            "moderation",
            "audio",
            "realtime",
            "transcribe",
            "sora",
            "codex",
            "search",
            "computer-use",
            "instruct",
            "babbage",
            "davinci",
            "vision-preview",
            "diarize"
        )
    }
}
