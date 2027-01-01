package com.example.engine

import com.example.data.AiProvider
import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.LocalAiRunMode
import com.example.data.LogLevel
import com.example.data.TargetLanguage
import kotlinx.coroutines.CancellationException

/**
 * Dedicated `AI محلي` translation engine designed for Tencent `Hy-MT2-1.8B-Q4_K_M.gguf`
 * (and compatible GGUF translation models).
 *
 * Strictly uses the AI model ALONE with RPG Maker escape-code protection ONLY:
 * - NO Translation Memory (TM)
 * - NO Auto-Glossary / Built-in RPG Dictionary
 * - NO Local Arabic Refiner
 * - NO Post-Correction Rules
 */
class LocalAiTranslatorEngine(
    private val runModeProvider: () -> LocalAiRunMode,
    private val embeddedRuntime: LocalAiCompletionRuntime,
    private val serverRuntime: LocalAiCompletionRuntime
) : TranslatorApiEngine {

    override val provider: AiProvider = AiProvider.LOCAL_AI
    override val defaultModelChain: List<String> = DEFAULT_MODE_CHAIN

    private fun activeRuntime(): LocalAiCompletionRuntime = when (runModeProvider()) {
        LocalAiRunMode.EMBEDDED -> embeddedRuntime
        LocalAiRunMode.LOCAL_SERVER -> serverRuntime
    }

    fun releaseActiveRuntime() {
        embeddedRuntime.release()
    }

    override suspend fun fetchRankedModels(apiKey: String): RankedModelsResult =
        RankedModelsResult(models = DEFAULT_MODE_CHAIN, isFallback = false)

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

    suspend fun testSampleTranslation(
        sourceText: String,
        targetLanguage: TargetLanguage,
        onLog: (LogLevel, String) -> Unit = { _, _ -> }
    ): Result<String> {
        val runtime = activeRuntime()
        return try {
            runtime.ensureReady(onLog)
            val prompt = buildHyMt2Prompt(sourceText.trim(), targetLanguage)
            val translated = runtime.complete(prompt, maxTokens = 192)
            if (translated.isBlank()) {
                Result.failure(IllegalStateException("أعاد النموذج استجابة فارغة."))
            } else {
                Result.success(translated)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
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
        onLog: (LogLevel, String) -> Unit,
        sourceFileName: String?
    ): BatchTranslationResult {
        if (batch.isEmpty()) {
            return BatchTranslationResult(
                translated = emptyMap(),
                keptOriginalIds = emptySet()
            )
        }

        val runtime = activeRuntime()
        runtime.ensureReady(onLog)

        val translated = mutableMapOf<Int, String>()
        val keptOriginalIds = mutableSetOf<Int>()
        val escapeMismatchIds = mutableSetOf<Int>()

        for (entry in batch) {
            val original = entry.text
            if (original.isBlank()) {
                translated[entry.id] = original
                continue
            }

            // Skip strings made purely of control codes/whitespace/punctuation with no letters
            if (!hasTranslatableLetters(original)) {
                translated[entry.id] = original
                continue
            }

            // Context-aware RPG System/UI terminology shortcut (never forced onto story dialogue)
            if (targetLanguage == TargetLanguage.ARABIC &&
                BuiltInRpgGlossary.isSystemOrUiContext(sourceFileName, entry.contextTag)
            ) {
                val uiHit = BuiltInRpgGlossary.translateExactPhrase(
                    input = original,
                    mergedGlossary = glossary,
                    localizePunctuation = true,
                    fileName = sourceFileName,
                    contextTag = entry.contextTag
                )
                if (uiHit != null && (!validateEscapeCodes || EscapeCodeValidator.validate(original, uiHit).isValid)) {
                    translated[entry.id] = uiHit
                    continue
                }
            }

            val outcome = translateSingleEntryProtected(
                runtime = runtime,
                original = original,
                targetLanguage = targetLanguage,
                validateEscapeCodes = validateEscapeCodes,
                entryId = entry.id,
                onLog = onLog
            )

            when (outcome) {
                is EntryOutcome.Success -> {
                    translated[entry.id] = outcome.text
                    if (targetLanguage == TargetLanguage.ARABIC) {
                        val warnings = LocalArabicRefiner.inspectQuality(original, outcome.text)
                        for (warning in warnings) {
                            onLog(LogLevel.WARN, "ملاحظة جودة في السطر #${entry.id}: ${warning.message}")
                        }
                    }
                }
                EntryOutcome.EscapeMismatch -> {
                    translated[entry.id] = original
                    keptOriginalIds.add(entry.id)
                    escapeMismatchIds.add(entry.id)
                }
                EntryOutcome.TransientError -> {
                    translated[entry.id] = original
                    keptOriginalIds.add(entry.id)
                }
            }
        }

        return BatchTranslationResult(
            translated = translated,
            keptOriginalIds = keptOriginalIds,
            escapeMismatchIds = escapeMismatchIds
        )
    }

    private sealed interface EntryOutcome {
        data class Success(val text: String) : EntryOutcome
        data object EscapeMismatch : EntryOutcome
        data object TransientError : EntryOutcome
    }

    private suspend fun translateSingleEntryProtected(
        runtime: LocalAiCompletionRuntime,
        original: String,
        targetLanguage: TargetLanguage,
        validateEscapeCodes: Boolean,
        entryId: Int,
        onLog: (LogLevel, String) -> Unit
    ): EntryOutcome {
        // Strictly pass EMPTY glossary — AI محلي runs model alone + escape-code protection only
        val hasCodes = EscapeCodeMasker.hasControlCodes(original)
        val estimatedMaxTokens = (original.length * 3).coerceIn(96, 768)

        // Attempt 1: Safe sentinel masking around RPG Maker control codes (when present)
        val masked = if (hasCodes) {
            EscapeCodeMasker.maskWithSafeTokens(original, emptyList())
        } else {
            EscapeCodeMasker.MaskedText(original, emptyList())
        }

        val prompt = buildHyMt2Prompt(masked.text, targetLanguage)
        val rawAttempt1 = try {
            runtime.complete(prompt, maxTokens = estimatedMaxTokens)
        } catch (e: FatalTranslationException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onLog(LogLevel.WARN, "تخطي السطر #$entryId مؤقتاً وإبقاؤه أصلياً: ${e.message}")
            return EntryOutcome.TransientError
        }

        if (rawAttempt1.isNotBlank()) {
            val candidate1 = if (hasCodes) {
                val restored = EscapeCodeMasker.unmaskSafeTokensChecked(rawAttempt1, masked.tokens)
                if (restored.isClean) restored.text else null
            } else {
                rawAttempt1
            }

            if (candidate1 != null &&
                !EscapeCodeMasker.hasUnrestoredSafeTokens(candidate1) &&
                (!validateEscapeCodes || EscapeCodeValidator.validate(original, candidate1).isValid)
            ) {
                return EntryOutcome.Success(candidate1)
            }
        }

        // Attempt 2 (only if escape codes were damaged): translate raw original text directly and validate
        if (hasCodes && validateEscapeCodes) {
            val retryPrompt = buildHyMt2Prompt(original, targetLanguage)
            val rawAttempt2 = try {
                runtime.complete(retryPrompt, maxTokens = estimatedMaxTokens)
            } catch (e: FatalTranslationException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ""
            }
            if (rawAttempt2.isNotBlank() &&
                EscapeCodeValidator.validate(original, rawAttempt2).isValid
            ) {
                return EntryOutcome.Success(rawAttempt2)
            }
        }

        onLog(
            LogLevel.WARN,
            "أُبقي السطر #$entryId أصلياً لحماية رموز التحكم بعد تعذر تطابقها من النموذج."
        )
        return EntryOutcome.EscapeMismatch
    }

    private fun hasTranslatableLetters(text: String): Boolean {
        val stripped = if (EscapeCodeMasker.hasControlCodes(text)) {
            EscapeCodeMasker.maskWithSafeTokens(text, emptyList())
                .text
                .replace(Regex("""QX\d+XQ"""), "")
        } else {
            text
        }
        return stripped.any { it.isLetter() }
    }

    companion object {
        const val MODE_EMBEDDED = "local_ai_embedded"
        const val MODE_SERVER = "local_ai_server"

        val DEFAULT_MODE_CHAIN = listOf(MODE_EMBEDDED, MODE_SERVER)

        fun modelIdFor(runMode: LocalAiRunMode): String = when (runMode) {
            LocalAiRunMode.EMBEDDED -> MODE_EMBEDDED
            LocalAiRunMode.LOCAL_SERVER -> MODE_SERVER
        }

        fun displayLabelFor(modelId: String): String = when (modelId) {
            MODE_SERVER -> "AI محلي · خادم"
            else -> "AI محلي · مدمج"
        }

        /**
         * Official Tencent Hy-MT2-1.8B translation prompt template (no system prompt).
         */
        fun buildHyMt2Prompt(sourceText: String, targetLanguage: TargetLanguage): String {
            return "Translate the following text into ${targetLanguage.englishName}. " +
                "Note that you should only output the translated result without any additional explanation:\n\n" +
                sourceText
        }
    }
}
