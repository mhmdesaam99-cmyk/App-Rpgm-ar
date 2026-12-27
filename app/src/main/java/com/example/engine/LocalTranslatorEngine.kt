package com.example.engine

import android.util.Log
import com.example.data.AiProvider
import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.LogLevel
import com.example.data.TargetLanguage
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
 * Fully independent on-device translator engine built inside the app.
 *
 * - Primary mode (`local_mlkit`): Google ML Kit On-Device Translation (~30 MB model downloaded once).
 *   Runs 100% locally after download with zero API keys, zero credits, and zero rate limits.
 * - Instant fallback mode (`local_dict_only`): Zero-download offline dictionary translator combining
 *   the user's imported `.txt` glossary (highest priority) with the built-in RPG Maker glossary.
 */
class LocalTranslatorEngine(
    private val sourceLangProvider: () -> String = { "en" },
    private val builtInGlossaryEnabledProvider: () -> Boolean = { true }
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
            // No Wi-Fi-only restriction so mobile-data users can download seamlessly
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

        val sourceCode = sourceLangProvider()
        val includeBuiltIn = builtInGlossaryEnabledProvider()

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
                onLog = onLog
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
                awaitTask(translator.downloadModelIfNeeded(conditions))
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
                    translateFn = { text -> awaitTask(translator.translate(text)) }
                )
                when (outcome) {
                    is NeuralLineOutcome.Translated -> translated[entry.id] = outcome.text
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

    internal sealed interface NeuralLineOutcome {
        data class Translated(val text: String) : NeuralLineOutcome
        data class Skipped(val text: String) : NeuralLineOutcome
        data class MismatchFallback(val summary: String, val isEscapeMismatch: Boolean) : NeuralLineOutcome
    }

    /**
     * Core ML Kit line pipeline (extracted as internal helper for fast JVM unit tests):
     * - Skips blank lines and pure RPG Maker metadata tags byte-for-byte.
     * - Uses BuiltInRpgGlossary strictly for exact whole-line UI matches (never mid-sentence masking).
     * - Sends clean raw text directly when no control codes or user `.txt` glossary hits exist.
     * - Uses alphanumeric `QXnXQ` safe tokens (never `@@n@@`) with strict zero-leakage verification.
     * - Falls back to zero-placeholder control-code segment splitting if ML Kit drops/mangles any token.
     */
    internal suspend fun translateSingleLineForMlKit(
        original: String,
        targetLanguage: TargetLanguage,
        userGlossary: List<GlossaryEntry>,
        includeBuiltInExact: Boolean,
        validateEscapeCodes: Boolean,
        translateFn: suspend (String) -> String
    ): NeuralLineOutcome {
        if (original.isBlank()) return NeuralLineOutcome.Skipped(original)
        if (PlainTextParser.isMetadataTagLine(original.trim())) {
            return NeuralLineOutcome.Skipped(original)
        }

        // Exact whole-line shortcut: user glossary first, then built-in UI terms ONLY as full-line match
        if (targetLanguage == TargetLanguage.ARABIC) {
            val exactUser = BuiltInRpgGlossary.translateExactPhrase(original, userGlossary)
            val exactHit = exactUser ?: if (includeBuiltInExact) {
                BuiltInRpgGlossary.translateExactPhrase(original, BuiltInRpgGlossary.entries)
            } else {
                null
            }
            if (exactHit != null) {
                val polished = polishArabicText(exactHit)
                if (!validateEscapeCodes || EscapeCodeValidator.validate(original, polished).isValid) {
                    return NeuralLineOutcome.Translated(polished)
                }
            }
        }

        // Never pass BuiltInRpgGlossary into mid-sentence masking!
        val safeGlossary = if (targetLanguage == TargetLanguage.ARABIC) userGlossary else emptyList()
        val masked = EscapeCodeMasker.maskWithSafeTokens(original, safeGlossary)

        // Case A: Common case — zero control codes and zero user glossary matches → send raw clean text
        if (masked.tokens.isEmpty()) {
            val raw = translateFn(original)
            val candidate = if (targetLanguage == TargetLanguage.ARABIC) polishArabicText(raw) else raw
            if (EscapeCodeMasker.hasUnrestoredSafeTokens(candidate)) {
                return NeuralLineOutcome.MismatchFallback("بقايا مؤقتات غير متوقعة", isEscapeMismatch = false)
            }
            if (validateEscapeCodes) {
                val check = EscapeCodeValidator.validate(original, candidate)
                if (!check.isValid) {
                    return NeuralLineOutcome.MismatchFallback(check.formatMismatchSummary(), isEscapeMismatch = true)
                }
            }
            return NeuralLineOutcome.Translated(candidate)
        }

        // Case B: Has control codes and/or user glossary matches → use safe alphanumeric sentinels
        val rawMasked = translateFn(masked.text)
        val unmasked = EscapeCodeMasker.unmaskSafeTokensChecked(rawMasked, masked.tokens)
        val candidate = if (targetLanguage == TargetLanguage.ARABIC) {
            polishArabicText(unmasked.text)
        } else {
            unmasked.text
        }
        val escapeValid = !validateEscapeCodes || EscapeCodeValidator.validate(original, candidate).isValid
        if (unmasked.isClean && escapeValid) {
            return NeuralLineOutcome.Translated(candidate)
        }

        // Fallback #1: Translate cleanly with ZERO placeholders by splitting around control codes
        val fallbackCandidate = if (EscapeCodeMasker.hasControlCodes(original)) {
            translateSegmentsWithoutPlaceholders(original, targetLanguage, translateFn)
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
        return NeuralLineOutcome.Translated(fallbackCandidate)
    }

    private suspend fun translateSegmentsWithoutPlaceholders(
        original: String,
        targetLanguage: TargetLanguage,
        translateFn: suspend (String) -> String
    ): String {
        val segments = EscapeCodeMasker.splitAroundControlCodes(original)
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
        onLog: (LogLevel, String) -> Unit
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

            val exactHit = BuiltInRpgGlossary.translateExactPhrase(original, mergedGlossary)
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
