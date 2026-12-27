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
        val mergedGlossary = withContext(Dispatchers.Default) {
            BuiltInRpgGlossary.mergeWithUser(glossary, includeBuiltIn)
        }

        val normalizedMode = modelId.trim().lowercase()
        if (normalizedMode == MODE_DICT_ONLY) {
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
            if (original.isBlank()) {
                translated[entry.id] = original
                continue
            }

            // Fast exact-phrase shortcut for RPG Maker UI commands & exact user glossary entries
            val exactHit = if (targetLanguage == TargetLanguage.ARABIC) {
                BuiltInRpgGlossary.translateExactPhrase(original, mergedGlossary)
            } else {
                null
            }
            if (exactHit != null) {
                val polished = polishArabicText(exactHit)
                if (!validateEscapeCodes || EscapeCodeValidator.validate(original, polished).isValid) {
                    translated[entry.id] = polished
                    continue
                }
            }

            val glossaryMasked = if (targetLanguage == TargetLanguage.ARABIC) {
                EscapeCodeMasker.maskWithGlossary(original, mergedGlossary)
            } else {
                EscapeCodeMasker.mask(original)
            }

            try {
                var rawTranslated = awaitTask(translator.translate(glossaryMasked.text))
                var candidate = EscapeCodeMasker.unmask(rawTranslated, glossaryMasked.tokens)
                if (targetLanguage == TargetLanguage.ARABIC) {
                    candidate = polishArabicText(candidate)
                }

                // If glossary masking caused an escape code mismatch, retry once masking only escape codes
                if (validateEscapeCodes && !EscapeCodeValidator.validate(original, candidate).isValid) {
                    val escapeOnly = EscapeCodeMasker.mask(original)
                    rawTranslated = awaitTask(translator.translate(escapeOnly.text))
                    candidate = EscapeCodeMasker.unmask(rawTranslated, escapeOnly.tokens)
                    if (targetLanguage == TargetLanguage.ARABIC) {
                        candidate = polishArabicText(candidate)
                    }
                }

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
                    val core = line.substring(leading.length, line.length - trailing.length)
                        .replace(TWO_DOT_ELLIPSIS_REGEX, "...")
                        .replace(SPACE_BEFORE_PUNCT_REGEX, "$1")
                        .replace(MULTI_HORIZONTAL_SPACE_REGEX, " ")
                    "$leading$core$trailing"
                }
            }
        }
    }
}
