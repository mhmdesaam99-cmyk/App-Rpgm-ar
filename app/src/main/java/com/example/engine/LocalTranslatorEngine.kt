package com.example.engine

import android.util.Log
import com.example.data.AiProvider
import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.LogLevel
import com.example.data.TargetLanguage
import com.example.data.TmOrigin
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface LocalModelState {
    data object Unknown : LocalModelState
    data object NotDownloaded : LocalModelState
    data object Downloading : LocalModelState
    data object Downloaded : LocalModelState
    data class Error(val message: String) : LocalModelState
}

/**
 * Fully independent on-device translator engine built inside the app (Gen-2 pipeline):
 *
 * `TM -> Glossary (user + 420+ built-in exact) -> Smart Sentence Split -> ML Kit (QX safe + fallback)`
 * `-> Arabic Refiner -> Post-Correction Rules -> Escape Validation -> Save (never overwrites USER_EDITED)`
 */
class LocalTranslatorEngine(
    private val sourceLangProvider: () -> String = { "en" },
    private val builtInGlossaryEnabledProvider: () -> Boolean = { true },
    private val smartSplitEnabledProvider: () -> Boolean = { true },
    private val arabicRefinerEnabledProvider: () -> Boolean = { true },
    private val tmEnabledProvider: () -> Boolean = { true },
    private val tmLookupProvider: suspend (sourceLang: String, targetLang: String, original: String) -> String? = { _, _, _ -> null },
    private val tmSaveProvider: suspend (sourceLang: String, targetLang: String, original: String, translation: String, origin: TmOrigin) -> Unit = { _, _, _, _, _ -> },
    private val postCorrectionRulesProvider: () -> List<PostCorrectionRule> = { emptyList() },
    private val extractionFilterProvider: () -> com.example.data.ExtractionFilterConfig = { com.example.data.ExtractionFilterConfig() },
    private val onLocalStatsDelta: (tmDelta: Int, dictDelta: Int, engineDelta: Int, warningDelta: Int) -> Unit = { _, _, _, _ -> }
) : TranslatorApiEngine {

    override val provider: AiProvider = AiProvider.LOCAL
    override val defaultModelChain: List<String> = DEFAULT_MODE_CHAIN

    private val translatorLock = Any()
    private var cachedTranslatorPair: Pair<String, String>? = null
    private var cachedTranslator: Translator? = null

    override suspend fun fetchRankedModels(apiKey: String): RankedModelsResult =
        RankedModelsResult(DEFAULT_MODE_CHAIN, isFallback = false)

    override suspend fun generateAutoGlossary(
        apiKey: String,
        targetLanguage: TargetLanguage,
        scanPayload: GlossaryScanPayload,
        modelChain: List<String>,
        onLog: (LogLevel, String) -> Unit
    ): List<GlossaryEntry> = emptyList()

    override suspend fun proofreadBatch(
        apiKey: String,
        targetLanguage: TargetLanguage,
        items: List<ExtractedEntry>,
        draftTranslations: Map<Int, String>,
        glossary: List<GlossaryEntry>,
        modelChain: List<String>,
        onLog: (LogLevel, String) -> Unit
    ): Map<Int, String> = draftTranslations

    suspend fun isModelDownloaded(sourceCode: String, targetCode: String): Boolean {
        val src = mapLanguageCode(sourceCode)
        val dst = mapLanguageCode(targetCode)
        if (src == dst) return true
        return try {
            val manager = RemoteModelManager.getInstance()
            val needed = buildList {
                if (src != TranslateLanguage.ENGLISH) add(src)
                if (dst != TranslateLanguage.ENGLISH) add(dst)
                if (isEmpty()) add(dst)
            }
            for (lang in needed) {
                val model = TranslateRemoteModel.Builder(lang).build()
                if (!awaitTask(manager.isModelDownloaded(model))) {
                    return false
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed checking ML Kit model state for $src->$dst", e)
            false
        }
    }

    suspend fun downloadModel(sourceCode: String, targetCode: String): Result<Unit> {
        val src = mapLanguageCode(sourceCode)
        val dst = mapLanguageCode(targetCode)
        if (src == dst) return Result.success(Unit)
        return try {
            val translator = getOrCreateTranslator(src, dst)
            val conditions = DownloadConditions.Builder().build()
            awaitTask(translator.downloadModelIfNeeded(conditions))
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed downloading ML Kit model $src->$dst", e)
            Result.failure(e)
        }
    }

    suspend fun deleteModel(sourceCode: String, targetCode: String): Result<Unit> {
        val src = mapLanguageCode(sourceCode)
        val dst = mapLanguageCode(targetCode)
        val targetToDelete = when {
            dst != TranslateLanguage.ENGLISH -> dst
            src != TranslateLanguage.ENGLISH -> src
            else -> dst
        }
        return try {
            closeTranslator()
            val manager = RemoteModelManager.getInstance()
            val model = TranslateRemoteModel.Builder(targetToDelete).build()
            awaitTask(manager.deleteDownloadedModel(model))
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed deleting ML Kit model $targetToDelete", e)
            Result.failure(e)
        }
    }

    fun closeTranslator() {
        synchronized(translatorLock) {
            try {
                cachedTranslator?.close()
            } catch (_: Exception) {
            }
            cachedTranslator = null
            cachedTranslatorPair = null
        }
    }

    private fun getOrCreateTranslator(srcMlKit: String, dstMlKit: String): Translator {
        val pair = srcMlKit to dstMlKit
        synchronized(translatorLock) {
            val existing = cachedTranslator
            if (existing != null && cachedTranslatorPair == pair) {
                return existing
            }
            try {
                existing?.close()
            } catch (_: Exception) {
            }
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(srcMlKit)
                .setTargetLanguage(dstMlKit)
                .build()
            return Translation.getClient(options).also {
                cachedTranslator = it
                cachedTranslatorPair = pair
            }
        }
    }

    /**
     * Resilient ML Kit invocation with per-call timeout, single retry, and automatic
     * client re-initialization if the underlying translator closed or faulted.
     */
    private suspend fun callMlKitWithResilience(
        srcMlKit: String,
        dstMlKit: String,
        text: String
    ): String {
        var lastError: Exception? = null
        for (attempt in 0..1) {
            try {
                val client = getOrCreateTranslator(srcMlKit, dstMlKit)
                val result = withTimeoutOrNull(MLKIT_CALL_TIMEOUT_MS) {
                    awaitTask(client.translate(text))
                }
                if (result != null) return result
                lastError = IllegalStateException("انتهت مهلة استجابة المحرك المحلي")
                if (attempt == 0) {
                    closeTranslator()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt == 0) {
                    Log.w(TAG, "ML Kit call failed on attempt 1; reinitializing translator", e)
                    closeTranslator()
                }
            }
        }
        throw lastError ?: IllegalStateException("تعذرت الترجمة عبر المحرك المحلي")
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

        val sourceCode = sourceLangProvider()
        val includeBuiltIn = builtInGlossaryEnabledProvider()
        val smartSplitEnabled = smartSplitEnabledProvider()
        val arabicRefinerEnabled = arabicRefinerEnabledProvider()
        val tmEnabled = tmEnabledProvider()
        val postRules = postCorrectionRulesProvider()

        val normalizedMode = modelId.trim().lowercase()
        if (normalizedMode == MODE_DICT_ONLY) {
            val mergedGlossary = withContext(Dispatchers.Default) {
                BuiltInRpgGlossary.mergeWithUser(glossary, includeBuiltIn)
            }
            return translateWithDictionaryOnly(
                targetLanguage = targetLanguage,
                batch = batch,
                mergedGlossary = mergedGlossary,
                validateEscapeCodes = validateEscapeCodes,
                onLog = onLog,
                sourceFileName = sourceFileName
            )
        }

        // Primary ML Kit On-Device Neural Translation mode
        val srcMlKit = mapLanguageCode(sourceCode)
        val dstMlKit = mapLanguageCode(targetLanguage.code)
        if (srcMlKit == dstMlKit) {
            onLog(LogLevel.INFO, "لغة المصدر مطابقة للغة الهدف ($sourceCode) — تم الإبقاء على النصوص كما هي.")
            return BatchTranslationResult(
                translated = batch.associate { it.id to it.text },
                keptOriginalIds = emptySet()
            )
        }

        val translator = getOrCreateTranslator(srcMlKit, dstMlKit)
        val isReady = isModelDownloaded(sourceCode, targetLanguage.code)
        if (!isReady) {
            onLog(
                LogLevel.INFO,
                "حزمة اللغة المحلية (${sourceCode.uppercase()} ← ${targetLanguage.code.uppercase()}) غير محمّلة بعد — جاري محاولة تحميلها مرة واحدة…"
            )
            try {
                val conditions = DownloadConditions.Builder().build()
                val ok = withTimeoutOrNull(MLKIT_DOWNLOAD_TIMEOUT_MS) {
                    awaitTask(translator.downloadModelIfNeeded(conditions))
                    true
                } ?: false
                if (!ok) {
                    throw IllegalStateException("انتهت مهلة تحميل حزمة اللغة من خدمات Google Play")
                }
                onLog(LogLevel.INFO, "تم تحميل حزمة اللغة المحلية بنجاح — ستعمل الآن بدون إنترنت.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.localizedMessage?.take(140) ?: "لا يوجد اتصال بالإنترنت"
                throw FatalTranslationException(
                    "تعذر تحميل حزمة اللغة المحلية ($reason). اتصل بالإنترنت لتحميلها مرة واحدة (~30 ميجا) أو بدّل الوضع إلى «المعجم المحلي فقط»."
                )
            }
        }

        val translated = linkedMapOf<Int, String>()
        val keptOriginal = linkedSetOf<Int>()
        val escapeMismatchIds = linkedSetOf<Int>()

        for (entry in batch) {
            val original = entry.text
            try {
                val outcome = translateSingleLineForMlKit(
                    original = original,
                    targetLanguage = targetLanguage,
                    userGlossary = glossary,
                    includeBuiltInExact = includeBuiltIn,
                    validateEscapeCodes = validateEscapeCodes,
                    smartSplitEnabled = smartSplitEnabled,
                    localizePunctuation = arabicRefinerEnabled,
                    postRules = postRules,
                    tmLookup = if (tmEnabled) {
                        { line -> tmLookupProvider(sourceCode, targetLanguage.code, line) }
                    } else {
                        null
                    },
                    tmSave = if (tmEnabled) {
                        { line, resultText, origin ->
                            tmSaveProvider(sourceCode, targetLanguage.code, line, resultText, origin)
                        }
                    } else {
                        null
                    },
                    onStats = onLocalStatsDelta,
                    sourceFileName = sourceFileName,
                    contextTag = entry.contextTag,
                    translateFn = { text -> callMlKitWithResilience(srcMlKit, dstMlKit, text) }
                )
                when (outcome) {
                    is NeuralLineOutcome.Translated -> {
                        translated[entry.id] = outcome.text
                        if (targetLanguage == TargetLanguage.ARABIC) {
                            for (w in LocalArabicRefiner.inspectQuality(original, outcome.text)) {
                                onLog(LogLevel.WARN, "ملاحظة جودة في السطر #${entry.id}: ${w.message}")
                            }
                        }
                    }
                    is NeuralLineOutcome.Skipped -> translated[entry.id] = outcome.text
                    is NeuralLineOutcome.MismatchFallback -> {
                        onLog(
                            LogLevel.WARN,
                            "عدم تطابق رموز التحكم أو المؤقتات في السطر #${entry.id} (${outcome.summary}) — تم الاحتفاظ بالأصل."
                        )
                        translated[entry.id] = original
                        keptOriginal.add(entry.id)
                        if (outcome.isEscapeMismatch) {
                            escapeMismatchIds.add(entry.id)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onLog(
                    LogLevel.WARN,
                    "تعذر ترجمة السطر #${entry.id} محلياً: ${e.localizedMessage ?: "خطأ"} — تم الاحتفاظ بالأصل."
                )
                onLocalStatsDelta(0, 0, 0, 1)
                translated[entry.id] = original
                keptOriginal.add(entry.id)
            }
        }

        return BatchTranslationResult(
            translated = translated,
            keptOriginalIds = keptOriginal,
            hadSplitFallback = false,
            escapeMismatchIds = escapeMismatchIds
        )
    }

    internal enum class LineHitSource {
        SKIPPED,
        MEMORY,
        GLOSSARY,
        ENGINE
    }

    internal sealed interface NeuralLineOutcome {
        data class Translated(
            val text: String,
            val hitSource: LineHitSource = LineHitSource.ENGINE
        ) : NeuralLineOutcome

        data class Skipped(val text: String) : NeuralLineOutcome

        data class MismatchFallback(
            val summary: String,
            val isEscapeMismatch: Boolean
        ) : NeuralLineOutcome
    }

    /**
     * Core Gen-2 ML Kit line pipeline (extracted as internal helper for fast JVM unit tests):
     * 1. Skips blank lines and pure RPG Maker metadata tags byte-for-byte.
     * 2. Checks persistent Translation Memory (`USER_EDITED` > `GLOSSARY` > `AUTO_MLKIT`).
     * 3. Exact whole-line glossary shortcut (user glossary first, then 420+ built-in UI terms).
     * 4. Smart sentence splitting when line > 120 chars (with part integrity verification & fallback).
     * 5. `QXnXQ` safe-token masking + zero-placeholder control-code segment fallback.
     * 6. Dialogue-safe Arabic punctuation/whitespace refiner (`،` `؟` `؛`).
     * 7. Single-pass longest-first post-translation correction rules.
     * 8. Escape-code validation; warnings are NEVER auto-written to Translation Memory.
     */
    internal suspend fun translateSingleLineForMlKit(
        original: String,
        targetLanguage: TargetLanguage,
        userGlossary: List<GlossaryEntry>,
        includeBuiltInExact: Boolean,
        validateEscapeCodes: Boolean,
        smartSplitEnabled: Boolean = false,
        localizePunctuation: Boolean = true,
        postRules: List<PostCorrectionRule> = emptyList(),
        tmLookup: (suspend (String) -> String?)? = null,
        tmSave: (suspend (original: String, translation: String, origin: TmOrigin) -> Unit)? = null,
        onStats: (tmDelta: Int, dictDelta: Int, engineDelta: Int, warningDelta: Int) -> Unit = { _, _, _, _ -> },
        sourceFileName: String? = null,
        contextTag: String? = null,
        translateFn: suspend (String) -> String
    ): NeuralLineOutcome {
        if (original.isBlank()) return NeuralLineOutcome.Skipped(original)
        if (PlainTextParser.isMetadataTagLine(original.trim())) {
            return NeuralLineOutcome.Skipped(original)
        }

        // Step 2: Translation Memory lookup (highest priority)
        if (tmLookup != null) {
            val tmHit = tmLookup(original)
            if (!tmHit.isNullOrBlank()) {
                val leadingWs = original.takeWhile { it.isWhitespace() }
                val trailingWs = original.takeLastWhile { it.isWhitespace() }
                val restored = if (leadingWs.isNotEmpty() || trailingWs.isNotEmpty()) {
                    "$leadingWs${tmHit.trim()}$trailingWs"
                } else {
                    tmHit
                }
                val escapeOk = !validateEscapeCodes || EscapeCodeValidator.validate(original, restored).isValid
                if (escapeOk && !EscapeCodeMasker.hasUnrestoredSafeTokens(restored)) {
                    onStats(1, 0, 0, 0)
                    return NeuralLineOutcome.Translated(restored, LineHitSource.MEMORY)
                }
            }
        }

        // Step 3: Exact whole-line glossary shortcut (never mid-sentence built-in masking)
        if (targetLanguage == TargetLanguage.ARABIC) {
            val exactUser = BuiltInRpgGlossary.translateExactPhrase(
                input = original,
                mergedGlossary = userGlossary,
                localizePunctuation = localizePunctuation,
                fileName = sourceFileName,
                contextTag = contextTag
            )
            val exactHit = exactUser ?: if (includeBuiltInExact) {
                BuiltInRpgGlossary.translateExactPhrase(
                    input = original,
                    mergedGlossary = BuiltInRpgGlossary.entries,
                    localizePunctuation = localizePunctuation,
                    fileName = sourceFileName,
                    contextTag = contextTag
                )
            } else {
                null
            }
            if (exactHit != null) {
                val refined = applyPostPipeline(exactHit, targetLanguage, localizePunctuation, postRules)
                if (!validateEscapeCodes || EscapeCodeValidator.validate(original, refined).isValid) {
                    tmSave?.invoke(original, refined, TmOrigin.GLOSSARY)
                    onStats(0, 1, 0, 0)
                    return NeuralLineOutcome.Translated(refined, LineHitSource.GLOSSARY)
                }
            }
        }

        // Step 4 & 5: Optional smart sentence splitting for long lines (> 120 chars)
        val safeGlossary = if (targetLanguage == TargetLanguage.ARABIC) userGlossary else emptyList()
        var candidateText: String? = null
        if (smartSplitEnabled && original.trim().length > LocalSentenceSplitter.DEFAULT_MAX_CHARS) {
            val plan = LocalSentenceSplitter.splitIfLong(original, LocalSentenceSplitter.DEFAULT_MAX_CHARS)
            if (plan.wasSplit) {
                val translatedChunks = ArrayList<String>(plan.chunks.size)
                var allClean = true
                for (chunk in plan.chunks) {
                    when (val partOutcome = translateChunkWithSafeMasking(chunk.text, targetLanguage, safeGlossary, validateEscapeCodes, translateFn)) {
                        is NeuralLineOutcome.Translated -> translatedChunks.add(partOutcome.text)
                        is NeuralLineOutcome.Skipped -> translatedChunks.add(partOutcome.text)
                        is NeuralLineOutcome.MismatchFallback -> {
                            allClean = false
                            break
                        }
                    }
                }
                if (allClean) {
                    val reassembled = LocalSentenceSplitter.reassemble(translatedChunks, plan)
                    if (reassembled.integrityOk) {
                        candidateText = reassembled.text
                    }
                }
            }
        }

        // Fallback or non-split standard path: translate full line with QX safe masking
        val rawTranslated = candidateText ?: when (
            val singleOutcome = translateChunkWithSafeMasking(original, targetLanguage, safeGlossary, validateEscapeCodes, translateFn)
        ) {
            is NeuralLineOutcome.Translated -> singleOutcome.text
            is NeuralLineOutcome.Skipped -> return singleOutcome
            is NeuralLineOutcome.MismatchFallback -> {
                onStats(0, 0, 0, 1)
                return singleOutcome
            }
        }

        // Step 6 & 7: Arabic refiner + single-pass post-correction rules
        var finalCandidate = applyPostPipeline(rawTranslated, targetLanguage, localizePunctuation, postRules)

        // Step 7.5: If ML Kit echoed English back unchanged (common on quirky capitalization like
        // "UGh...my head..."), retry once with normalized spacing/casing, and never cache echoes!
        if (targetLanguage == TargetLanguage.ARABIC &&
            PostCorrectionRules.isUntranslatedLatinEcho(original, finalCandidate)
        ) {
            val normalizedForRetry = normalizeQuirkyEnglishForRetry(original)
            if (normalizedForRetry != original) {
                val retryOutcome = translateChunkWithSafeMasking(
                    normalizedForRetry,
                    targetLanguage,
                    safeGlossary,
                    validateEscapeCodes,
                    translateFn
                )
                if (retryOutcome is NeuralLineOutcome.Translated) {
                    val refinedRetry = applyPostPipeline(retryOutcome.text, targetLanguage, localizePunctuation, postRules)
                    if (!PostCorrectionRules.isUntranslatedLatinEcho(original, refinedRetry)) {
                        finalCandidate = refinedRetry
                    }
                }
            }
        }

        // Step 8: Final strict validation — never auto-save warnings or untranslated echoes into TM
        if (EscapeCodeMasker.hasUnrestoredSafeTokens(finalCandidate)) {
            onStats(0, 0, 0, 1)
            return NeuralLineOutcome.MismatchFallback("بقايا مؤقتات غير متوقعة", isEscapeMismatch = false)
        }
        if (validateEscapeCodes) {
            val check = EscapeCodeValidator.validate(original, finalCandidate)
            if (!check.isValid) {
                onStats(0, 0, 0, 1)
                return NeuralLineOutcome.MismatchFallback(check.formatMismatchSummary(), isEscapeMismatch = true)
            }
        }
        if (targetLanguage == TargetLanguage.ARABIC &&
            PostCorrectionRules.isUntranslatedLatinEcho(original, finalCandidate)
        ) {
            onStats(0, 0, 0, 1)
            return NeuralLineOutcome.MismatchFallback("أُعيد النص بالإنجليزية دون ترجمة", isEscapeMismatch = false)
        }

        tmSave?.invoke(original, finalCandidate, TmOrigin.AUTO_MLKIT)
        onStats(0, 0, 1, 0)
        return NeuralLineOutcome.Translated(finalCandidate, LineHitSource.ENGINE)
    }

    private fun normalizeQuirkyEnglishForRetry(input: String): String {
        val spacedEllipsis = input.replace(Regex("\\.{3,}(?=[A-Za-z])"), "... ")
        val fixedCase = spacedEllipsis.replace(Regex("\\b([A-Z]{2})([a-z]{1,})\\b")) { m ->
            m.groupValues[1].lowercase().replaceFirstChar { it.uppercase() } + m.groupValues[2]
        }
        return fixedCase.replace(Regex(" {2,}"), " ")
    }

    private fun applyPostPipeline(
        text: String,
        targetLanguage: TargetLanguage,
        localizePunctuation: Boolean,
        postRules: List<PostCorrectionRule>
    ): String {
        if (targetLanguage != TargetLanguage.ARABIC) return text
        val refined = LocalArabicRefiner.refine(text, localizePunctuation)
        val ruled = if (postRules.isNotEmpty()) PostCorrectionRules.apply(refined, postRules) else refined
        return polishArabicText(ruled)
    }

    private suspend fun translateChunkWithSafeMasking(
        original: String,
        targetLanguage: TargetLanguage,
        safeGlossary: List<GlossaryEntry>,
        validateEscapeCodes: Boolean,
        translateFn: suspend (String) -> String
    ): NeuralLineOutcome {
        if (original.isBlank()) return NeuralLineOutcome.Skipped(original)
        val activeFilter = extractionFilterProvider()
        val masked = EscapeCodeMasker.maskWithFilterAndGlossary(original, activeFilter, safeGlossary)

        // Pure tag line after holding aside leading/trailing active tags → return verbatim
        if (masked.text.isBlank()) {
            return NeuralLineOutcome.Skipped(masked.fixedPrefix + masked.fixedSuffix)
        }

        // Case A: zero inline tokens inside body (leading/trailing tags may still be held aside)
        if (masked.tokens.isEmpty()) {
            val raw = translateFn(masked.text)
            val bodyCandidate = if (targetLanguage == TargetLanguage.ARABIC) polishArabicText(raw) else raw
            if (EscapeCodeMasker.hasUnrestoredSafeTokens(bodyCandidate)) {
                return NeuralLineOutcome.MismatchFallback("بقايا مؤقتات غير متوقعة", isEscapeMismatch = false)
            }
            val candidate = masked.fixedPrefix + bodyCandidate + masked.fixedSuffix
            if (validateEscapeCodes) {
                val check = EscapeCodeValidator.validate(original, candidate)
                if (!check.isValid) {
                    return NeuralLineOutcome.MismatchFallback(check.formatMismatchSummary(), isEscapeMismatch = true)
                }
            }
            return NeuralLineOutcome.Translated(candidate, LineHitSource.ENGINE)
        }

        // Case B: inline control codes and/or user glossary matches → selected inline pattern tokens
        val rawMasked = translateFn(masked.text)
        val unmaskedBody = EscapeCodeMasker.unmaskBodyWithFilter(rawMasked, masked, activeFilter.inlinePattern)
        val polishedBody = if (targetLanguage == TargetLanguage.ARABIC) {
            polishArabicText(unmaskedBody.text)
        } else {
            unmaskedBody.text
        }
        val candidate = masked.fixedPrefix + polishedBody + masked.fixedSuffix
        val escapeValid = !validateEscapeCodes || EscapeCodeValidator.validate(original, candidate).isValid
        if (unmaskedBody.isClean && escapeValid) {
            return NeuralLineOutcome.Translated(candidate, LineHitSource.ENGINE)
        }

        // Fallback #1: Translate cleanly with ZERO placeholders by splitting around active filter codes
        val activeTagRegex = if (activeFilter.hideTags) activeFilter.buildActiveTagRegex() else null
        val fallbackCandidate = if (activeTagRegex != null && activeTagRegex.containsMatchIn(original)) {
            translateSegmentsWithoutPlaceholders(original, targetLanguage, activeTagRegex, translateFn)
        } else {
            val rawClean = translateFn(original)
            if (targetLanguage == TargetLanguage.ARABIC) polishArabicText(rawClean) else rawClean
        }

        if (EscapeCodeMasker.hasUnrestoredSafeTokens(fallbackCandidate)) {
            return NeuralLineOutcome.MismatchFallback("تعذر تنظيف المؤقتات", isEscapeMismatch = false)
        }
        if (validateEscapeCodes) {
            val check = EscapeCodeValidator.validate(original, fallbackCandidate)
            if (!check.isValid) {
                return NeuralLineOutcome.MismatchFallback(check.formatMismatchSummary(), isEscapeMismatch = true)
            }
        }
        return NeuralLineOutcome.Translated(fallbackCandidate, LineHitSource.ENGINE)
    }

    private suspend fun translateSegmentsWithoutPlaceholders(
        original: String,
        targetLanguage: TargetLanguage,
        controlCodeRegex: Regex,
        translateFn: suspend (String) -> String
    ): String {
        val segments = EscapeCodeMasker.splitAroundControlCodes(original, controlCodeRegex)
        return buildString {
            for (segment in segments) {
                when (segment) {
                    is EscapeCodeMasker.Segment.Code -> append(segment.value)
                    is EscapeCodeMasker.Segment.Text -> {
                        val rawSeg = segment.value
                        if (rawSeg.none { it.isLetter() }) {
                            append(rawSeg)
                        } else {
                            val leadingLen = rawSeg.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                            val trailingStart = (rawSeg.indexOfLast { !it.isWhitespace() } + 1).coerceAtLeast(leadingLen)
                            val leading = rawSeg.substring(0, leadingLen)
                            val core = rawSeg.substring(leadingLen, trailingStart)
                            val trailing = rawSeg.substring(trailingStart)
                            val translatedCore = translateFn(core)
                            val polished = if (targetLanguage == TargetLanguage.ARABIC) {
                                polishArabicText(translatedCore)
                            } else {
                                translatedCore
                            }
                            append(leading).append(polished).append(trailing)
                        }
                    }
                }
            }
        }
    }

    /**
     * Purely offline zero-download mode combining user `.txt` glossary and built-in RPG glossary.
     * Exposed as internal helper for fast JVM unit tests with zero ML Kit / network dependency.
     */
    internal fun translateWithDictionaryOnly(
        targetLanguage: TargetLanguage,
        batch: List<ExtractedEntry>,
        mergedGlossary: List<GlossaryEntry>,
        validateEscapeCodes: Boolean,
        onLog: (LogLevel, String) -> Unit,
        sourceFileName: String? = null
    ): BatchTranslationResult {
        val translated = linkedMapOf<Int, String>()
        val keptOriginal = linkedSetOf<Int>()
        val escapeMismatchIds = linkedSetOf<Int>()

        for (entry in batch) {
            val original = entry.text
            if (original.isBlank()) {
                translated[entry.id] = original
                continue
            }

            if (targetLanguage != TargetLanguage.ARABIC) {
                translated[entry.id] = original
                keptOriginal.add(entry.id)
                continue
            }

            val exactHit = BuiltInRpgGlossary.translateExactPhrase(
                input = original,
                mergedGlossary = mergedGlossary,
                localizePunctuation = true,
                fileName = sourceFileName,
                contextTag = entry.contextTag
            )
            val candidateRaw = if (exactHit != null) {
                exactHit
            } else {
                val masked = EscapeCodeMasker.maskWithGlossary(original, mergedGlossary)
                EscapeCodeMasker.unmask(masked.text, masked.tokens)
            }
            val candidate = polishArabicText(candidateRaw)

            if (validateEscapeCodes && !EscapeCodeValidator.validate(original, candidate).isValid) {
                val check = EscapeCodeValidator.validate(original, candidate)
                onLog(
                    LogLevel.WARN,
                    "عدم تطابق رموز التحكم في السطر #${entry.id} (${check.formatMismatchSummary()}) — تم الاحتفاظ بالأصل."
                )
                translated[entry.id] = original
                keptOriginal.add(entry.id)
                escapeMismatchIds.add(entry.id)
            } else {
                translated[entry.id] = candidate
                if (candidate == original && original.any { it.isLetter() && it.code < 128 }) {
                    keptOriginal.add(entry.id)
                }
            }
        }

        return BatchTranslationResult(
            translated = translated,
            keptOriginalIds = keptOriginal,
            hadSplitFallback = false,
            escapeMismatchIds = escapeMismatchIds
        )
    }

    private suspend fun <T> awaitTask(task: Task<T>): T =
        suspendCancellableCoroutine { continuation ->
            task
                .addOnSuccessListener { result ->
                    if (continuation.isActive) continuation.resume(result)
                }
                .addOnFailureListener { exc ->
                    if (continuation.isActive) continuation.resumeWithException(exc)
                }
                .addOnCanceledListener {
                    continuation.cancel()
                }
        }

    companion object {
        private const val TAG = "LocalTranslatorEngine"
        private const val MLKIT_CALL_TIMEOUT_MS = 12_000L
        private const val MLKIT_DOWNLOAD_TIMEOUT_MS = 90_000L

        const val MODE_MLKIT = "local_mlkit"
        const val MODE_DICT_ONLY = "local_dict_only"
        val DEFAULT_MODE_CHAIN = listOf(MODE_MLKIT, MODE_DICT_ONLY)

        data class SourceLanguageOption(val code: String, val arabicLabel: String)

        val SOURCE_LANGUAGE_OPTIONS: List<SourceLanguageOption> = listOf(
            SourceLanguageOption("en", "الإنجليزية (EN)"),
            SourceLanguageOption("ja", "اليابانية (JA)"),
            SourceLanguageOption("es", "الإسبانية (ES)"),
            SourceLanguageOption("fr", "الفرنسية (FR)"),
            SourceLanguageOption("de", "الألمانية (DE)"),
            SourceLanguageOption("ru", "الروسية (RU)"),
            SourceLanguageOption("tr", "التركية (TR)"),
            SourceLanguageOption("ko", "الكورية (KO)"),
            SourceLanguageOption("zh", "الصينية (ZH)")
        )

        fun sourceLanguageLabel(code: String): String =
            SOURCE_LANGUAGE_OPTIONS.firstOrNull { it.code.equals(code, ignoreCase = true) }?.arabicLabel
                ?: "الإنجليزية (EN)"

        fun displayLabelFor(modeId: String): String = when (modeId.trim().lowercase()) {
            MODE_MLKIT -> "محلي مستقل · ML Kit (بدون نت بعد التحميل)"
            MODE_DICT_ONLY -> "المعجم المحلي فقط (فوري · بدون تحميل)"
            else -> "محلي مستقل · ML Kit"
        }

        fun mapLanguageCode(code: String): String = when (code.trim().lowercase()) {
            "ar" -> TranslateLanguage.ARABIC
            "en" -> TranslateLanguage.ENGLISH
            "es" -> TranslateLanguage.SPANISH
            "fr" -> TranslateLanguage.FRENCH
            "de" -> TranslateLanguage.GERMAN
            "ru" -> TranslateLanguage.RUSSIAN
            "tr" -> TranslateLanguage.TURKISH
            "ja" -> TranslateLanguage.JAPANESE
            "ko" -> TranslateLanguage.KOREAN
            "zh", "zh-cn", "zh-hans" -> TranslateLanguage.CHINESE
            else -> TranslateLanguage.ENGLISH
        }

        private val SPACE_BEFORE_PUNCT_REGEX = Regex("""[ \t]+([،؛؟.!,:])""")
        private val MULTI_HORIZONTAL_SPACE_REGEX = Regex("""[ \t]{2,}""")
        private val TWO_DOT_ELLIPSIS_REGEX = Regex("""(?<!\.)\.\.(?!\.)""")

        /**
         * Light Arabic typography polish that preserves newlines and RPG Maker escape codes.
         */
        fun polishArabicText(text: String): String {
            if (text.isEmpty()) return text
            return text.lines().joinToString("\n") { line ->
                val leading = line.takeWhile { it == ' ' || it == '\t' }
                val trailing = line.takeLastWhile { it == ' ' || it == '\t' }
                if (leading.length == line.length) {
                    line
                } else {
                    val coreRaw = line.substring(leading.length, line.length - trailing.length)
                    if (PlainTextParser.isMetadataTagLine(coreRaw)) {
                        line
                    } else {
                        val core = coreRaw
                            .replace(TWO_DOT_ELLIPSIS_REGEX, "...")
                            .replace(SPACE_BEFORE_PUNCT_REGEX, "$1")
                            .replace(MULTI_HORIZONTAL_SPACE_REGEX, " ")
                        "$leading$core$trailing"
                    }
                }
            }
        }
    }
}
