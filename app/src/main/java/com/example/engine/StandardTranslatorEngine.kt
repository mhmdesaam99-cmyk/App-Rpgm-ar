package com.example.engine

import android.util.Log
import com.example.data.AiProvider
import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.LogLevel
import com.example.data.TargetLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Free, zero-API-key, non-AI machine translation engine supporting:
 * - Google Translate (primary `translate.googleapis.com` gtx + automatic `clients5.google.com` backup)
 * - Microsoft / Bing Translate (Edge neural translator endpoint)
 * - MyMemory Translated API (free public REST API with length guard)
 * - Lingva Translate (multi-mirror open-source proxy chain)
 *
 * Automatically masks RPG Maker escape codes before translation and restores them afterwards,
 * with automatic failover across endpoints and engines when one rate-limits or fails.
 */
class StandardTranslatorEngine(
    private val httpClient: OkHttpClient = defaultStandardHttpClient(),
    private val extractionFilterProvider: () -> com.example.data.ExtractionFilterConfig = {
        com.example.data.ExtractionFilterConfig(
            inlinePattern = com.example.data.HideTagInlinePattern.COMPACT_AT
        )
    },
    private val postCorrectionRulesProvider: () -> List<PostCorrectionRule> = { emptyList() },
    private val myMemoryEmailProvider: () -> String = { "" }
) : TranslatorApiEngine {

    private val lingvaHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(LINGVA_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(LINGVA_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(LINGVA_WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(LINGVA_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    override val provider: AiProvider = AiProvider.STANDARD
    override val defaultModelChain: List<String> = DEFAULT_ENGINE_CHAIN

    @Volatile
    private var cachedBingToken: String? = null

    @Volatile
    private var cachedBingTokenExpiryMs: Long = 0L

    override suspend fun fetchRankedModels(apiKey: String): RankedModelsResult =
        RankedModelsResult(DEFAULT_ENGINE_CHAIN, isFallback = false)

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

        val engineChain = (listOf(modelId) + fallbackModels + DEFAULT_ENGINE_CHAIN)
            .map { it.trim().lowercase() }
            .filter { it in DEFAULT_ENGINE_CHAIN }
            .distinct()
            .ifEmpty { DEFAULT_ENGINE_CHAIN }

        val activeFilter = extractionFilterProvider()
        val postRules = if (targetLanguage == TargetLanguage.ARABIC) {
            postCorrectionRulesProvider()
        } else {
            emptyList()
        }
        val translated = linkedMapOf<Int, String>()
        val keptOriginal = linkedSetOf<Int>()
        val escapeMismatchIds = linkedSetOf<Int>()
        val entriesForMt = mutableListOf<ExtractedEntry>()
        for (entry in batch) {
            if (targetLanguage == TargetLanguage.ARABIC &&
                BuiltInRpgGlossary.isSystemOrUiContext(sourceFileName, entry.contextTag)
            ) {
                val uiHit = BuiltInRpgGlossary.translateExactPhrase(
                    input = entry.text,
                    mergedGlossary = glossary,
                    localizePunctuation = true,
                    fileName = sourceFileName,
                    contextTag = entry.contextTag
                )
                if (uiHit != null && (!validateEscapeCodes || EscapeCodeValidator.validate(entry.text, uiHit).isValid)) {
                    translated[entry.id] = finalizeTranslatedText(uiHit, targetLanguage, postRules)
                    continue
                }
            }
            entriesForMt.add(entry)
        }
        if (entriesForMt.isEmpty()) {
            return BatchTranslationResult(translated, keptOriginal)
        }
        val maskedItems = entriesForMt.map {
            it to EscapeCodeMasker.maskWithFilterAndGlossary(it.text, activeFilter, glossary)
        }
        val outboundItems = maskedItems
            .filter { it.second.text.isNotBlank() }
            .map { (entry, masked) ->
                entry to masked.copy(text = PostCorrectionRules.prepareEllipsisForMt(masked.text))
            }
        var lastError: Exception? = null

        if (outboundItems.isEmpty()) {
            for ((entry, masked) in maskedItems) {
                translated[entry.id] = masked.fixedPrefix + masked.fixedSuffix
            }
            return BatchTranslationResult(translated, keptOriginal)
        }

        for ((idx, engineId) in engineChain.withIndex()) {
            if (idx > 0) {
                val label = displayLabelFor(engineId)
                onLog(LogLevel.WARN, "التبديل تلقائياً إلى محرك الترجمة البديل: $label")
                onModelSwitched(engineId)
            }
            try {
                val rawMap = when (engineId) {
                    ENGINE_GOOGLE -> translateViaGoogle(targetLanguage, outboundItems, onLog)
                    ENGINE_BING -> translateViaBing(targetLanguage, outboundItems)
                    ENGINE_MYMEMORY -> translateViaMyMemory(targetLanguage, outboundItems)
                    ENGINE_LINGVA -> translateViaLingva(targetLanguage, outboundItems)
                    else -> continue
                }

                val echoCandidates = mutableListOf<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>()
                for ((entry, masked) in maskedItems) {
                    if (masked.text.isBlank()) {
                        translated[entry.id] = masked.fixedPrefix + masked.fixedSuffix
                        continue
                    }
                    val rawTranslated = rawMap[entry.id]
                    if (rawTranslated.isNullOrBlank()) {
                        translated[entry.id] = entry.text
                        keptOriginal.add(entry.id)
                        continue
                    }
                    val unmasked = EscapeCodeMasker.unmaskWithFilter(
                        translated = rawTranslated,
                        masked = masked,
                        pattern = activeFilter.inlinePattern
                    )
                    val restored = finalizeTranslatedText(unmasked.text, targetLanguage, postRules)
                    val hasEscapeMismatch = validateEscapeCodes && !EscapeCodeValidator.validate(entry.text, restored).isValid
                    if (!unmasked.isClean || hasEscapeMismatch) {
                        // Retry once by splitting around control codes with zero placeholders.
                        val segmentedRecovery = if (EscapeCodeMasker.hasControlCodes(entry.text)) {
                            if (engineId == ENGINE_GOOGLE) delay(GOOGLE_PER_LINE_PACE_MS)
                            translateSegmentedAroundCodes(
                                engineId = engineId,
                                targetLanguage = targetLanguage,
                                sourceText = entry.text,
                                glossary = glossary,
                                postRules = postRules
                            )
                        } else if (!unmasked.isClean && masked.tokens.isNotEmpty()) {
                            // No control codes means the corrupted placeholder came from a glossary term.
                            // Retry once without glossary placeholders instead of leaving the line in English.
                            if (engineId == ENGINE_GOOGLE) delay(GOOGLE_PER_LINE_PACE_MS)
                            val leading = entry.text.takeWhile { it.isWhitespace() }
                            val trailing = entry.text.takeLastWhile { it.isWhitespace() }
                            val core = entry.text.trim()
                            val plainRaw = if (core.isEmpty()) null else try {
                                singleSegmentRequest(
                                    engineId = engineId,
                                    targetLanguage = targetLanguage,
                                    plainText = PostCorrectionRules.prepareEllipsisForMt(core)
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            plainRaw?.takeIf { it.isNotBlank() }?.let { raw ->
                                val finalized = finalizeTranslatedText(raw.trim(), targetLanguage, postRules)
                                val candidate = "$leading$finalized$trailing"
                                val okNoLeftovers = !EscapeCodeMasker.hasUnrestoredSafeTokens(candidate)
                                val okEscape = !validateEscapeCodes || EscapeCodeValidator.validate(entry.text, candidate).isValid
                                val notEcho = targetLanguage != TargetLanguage.ARABIC ||
                                    !PostCorrectionRules.hasArabicTranslationGap(entry.text, candidate)
                                if (okNoLeftovers && okEscape && notEcho) candidate else null
                            }
                        } else {
                            null
                        }
                        if (segmentedRecovery != null) {
                            translated[entry.id] = segmentedRecovery
                        } else if (!unmasked.isClean) {
                            onLog(
                                LogLevel.WARN,
                                "تعذر استعادة أحد الرموز المخفية في السطر #${entry.id} عبر ${displayLabelFor(engineId)} — أُبقي النص الأصلي لحماية اللعبة."
                            )
                            translated[entry.id] = entry.text
                            keptOriginal.add(entry.id)
                            escapeMismatchIds.add(entry.id)
                        } else {
                            val check = EscapeCodeValidator.validate(entry.text, restored)
                            onLog(
                                LogLevel.WARN,
                                "تغيّر رمز تحكم في السطر #${entry.id} عبر ${displayLabelFor(engineId)} (${check.formatMismatchSummary()}) — أُبقي النص الأصلي لحماية اللعبة."
                            )
                            translated[entry.id] = entry.text
                            keptOriginal.add(entry.id)
                            escapeMismatchIds.add(entry.id)
                        }
                    } else if (targetLanguage == TargetLanguage.ARABIC &&
                        PostCorrectionRules.hasArabicTranslationGap(entry.text, restored)
                    ) {
                        translated[entry.id] = restored
                        echoCandidates.add(entry to masked)
                    } else {
                        translated[entry.id] = restored
                    }
                }

                // Attempt targeted recovery for any lines echoed unchanged or only partially translated.
                if (echoCandidates.isNotEmpty()) {
                    var unresolvedEchoes = echoCandidates.toList()

                    // First, recover multi-line blocks line-by-line (never dropping lines or merging slots).
                    if (unresolvedEchoes.any { it.first.text.contains('\n') }) {
                        val stillEcho = mutableListOf<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>()
                        for (pair in unresolvedEchoes) {
                            val (entry, _) = pair
                            if (!entry.text.contains('\n')) {
                                stillEcho.add(pair)
                                continue
                            }
                            val lineRecovery = translateLineByLineForEcho(
                                entry = entry,
                                currentRestored = translated[entry.id].orEmpty(),
                                engineChainFromCurrent = engineChain.drop(idx),
                                targetLanguage = targetLanguage,
                                activeFilter = activeFilter,
                                glossary = glossary,
                                validateEscapeCodes = validateEscapeCodes,
                                postRules = postRules
                            )
                            if (lineRecovery.text != null) {
                                translated[entry.id] = lineRecovery.text
                            }
                            if (!lineRecovery.fullyResolved) {
                                stillEcho.add(pair)
                            }
                        }
                        unresolvedEchoes = stillEcho
                    }

                    // Next, retry remaining single-line entries by splitting around control codes (zero placeholders).
                    if (unresolvedEchoes.any { EscapeCodeMasker.hasControlCodes(it.first.text) }) {
                        val stillEcho = mutableListOf<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>()
                        for ((i, pair) in unresolvedEchoes.withIndex()) {
                            val (entry, _) = pair
                            if (!EscapeCodeMasker.hasControlCodes(entry.text)) {
                                stillEcho.add(pair)
                                continue
                            }
                            if (i > 0 && engineId == ENGINE_GOOGLE) delay(GOOGLE_PER_LINE_PACE_MS)
                            val segmented = translateSegmentedAroundCodes(
                                engineId = engineId,
                                targetLanguage = targetLanguage,
                                sourceText = entry.text,
                                glossary = glossary,
                                postRules = postRules
                            )
                            if (segmented != null) {
                                translated[entry.id] = segmented
                            } else {
                                stillEcho.add(pair)
                            }
                        }
                        unresolvedEchoes = stillEcho
                    }

                    if (unresolvedEchoes.isNotEmpty() && engineId == ENGINE_GOOGLE && outboundItems.size > 1) {
                        val stillEcho = mutableListOf<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>()
                        for ((i, pair) in unresolvedEchoes.withIndex()) {
                            val (entry, masked) = pair
                            if (i > 0) delay(GOOGLE_PER_LINE_PACE_MS)
                            val singleRaw = try {
                                googleSingleRequest(
                                    targetLanguage.code,
                                    PostCorrectionRules.prepareEllipsisForMt(masked.text)
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            val singleRestored = singleRaw?.let {
                                val u = EscapeCodeMasker.unmaskWithFilter(it, masked, activeFilter.inlinePattern)
                                val finalized = finalizeTranslatedText(u.text, targetLanguage, postRules)
                                val okEscape = !validateEscapeCodes || EscapeCodeValidator.validate(entry.text, finalized).isValid
                                if (u.isClean && okEscape && !PostCorrectionRules.hasArabicTranslationGap(entry.text, finalized)) {
                                    finalized
                                } else null
                            }
                            if (singleRestored != null) {
                                translated[entry.id] = singleRestored
                            } else {
                                stillEcho.add(pair)
                            }
                        }
                        unresolvedEchoes = stillEcho
                    }

                    if (unresolvedEchoes.isNotEmpty()) {
                        for (fallbackId in engineChain.drop(idx + 1)) {
                            if (unresolvedEchoes.isEmpty()) break
                            val mtEchoes = unresolvedEchoes.map { (entry, masked) ->
                                entry to masked.copy(text = PostCorrectionRules.prepareEllipsisForMt(masked.text))
                            }
                            val fallbackMap = try {
                                when (fallbackId) {
                                    ENGINE_GOOGLE -> translateViaGoogle(targetLanguage, mtEchoes, onLog)
                                    ENGINE_BING -> translateViaBing(targetLanguage, mtEchoes)
                                    ENGINE_MYMEMORY -> translateViaMyMemory(targetLanguage, mtEchoes)
                                    ENGINE_LINGVA -> translateViaLingva(targetLanguage, mtEchoes)
                                    else -> emptyMap()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                emptyMap()
                            }
                            if (fallbackMap.isEmpty()) continue
                            val nextUnresolved = mutableListOf<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>()
                            for (pair in unresolvedEchoes) {
                                val (entry, masked) = pair
                                val raw = fallbackMap[entry.id]
                                val recovered = raw?.let {
                                    val u = EscapeCodeMasker.unmaskWithFilter(it, masked, activeFilter.inlinePattern)
                                    val finalized = finalizeTranslatedText(u.text, targetLanguage, postRules)
                                    val okEscape = !validateEscapeCodes || EscapeCodeValidator.validate(entry.text, finalized).isValid
                                    if (u.isClean && okEscape && !PostCorrectionRules.hasArabicTranslationGap(entry.text, finalized)) {
                                        finalized
                                    } else null
                                }
                                if (recovered != null) {
                                    translated[entry.id] = recovered
                                } else {
                                    nextUnresolved.add(pair)
                                }
                            }
                            unresolvedEchoes = nextUnresolved
                        }
                    }

                    for ((entry, _) in unresolvedEchoes) {
                        keptOriginal.add(entry.id)
                        val currentText = translated[entry.id].orEmpty()
                        val isPartial = PostCorrectionRules.hasPartialUntranslatedEnglish(entry.text, currentText)
                        val detailMsg = if (isPartial) {
                            "السطر #${entry.id} يحتوي على جزء إنجليزي لم يُترجم من جميع المحركات المتاحة — تم تمييزه بتنبيه للمراجعة."
                        } else {
                            "السطر #${entry.id} أُعيد بالإنجليزية دون ترجمة من جميع المحركات المتاحة — تم تمييزه بتنبيه للمراجعة."
                        }
                        onLog(LogLevel.WARN, detailMsg)
                    }
                }

                return BatchTranslationResult(
                    translated = translated,
                    keptOriginalIds = keptOriginal,
                    hadSplitFallback = false,
                    escapeMismatchIds = escapeMismatchIds
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                val reason = formatFailureReason(e)
                Log.w(TAG, "Non-AI engine $engineId failed: $reason")
                onLog(
                    LogLevel.WARN,
                    "تعذر الاتصال بمحرك ${displayLabelFor(engineId)}: $reason"
                )
                if (idx < engineChain.lastIndex) {
                    delay(FAILOVER_DELAY_MS)
                }
            }
        }

        val finalDetail = lastError?.let { formatFailureReason(it) }.orEmpty()
        throw FatalTranslationException(
            message = "تعذر الاتصال بجميع محركات الترجمة المجانية (Google / Bing / MyMemory / Lingva). تحقق من اتصال الإنترنت أو جرّب «محلي مستقل (ML Kit)»." +
                (finalDetail.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: ""),
            cause = lastError
        )
    }

    /**
     * Retries a single line by splitting it around every RPG Maker control code and translating
     * each plain-text segment separately with zero placeholders, then rejoining verbatim with the
     * original control codes and validating exact code preservation.
     */
    private suspend fun translateSegmentedAroundCodes(
        engineId: String,
        targetLanguage: TargetLanguage,
        sourceText: String,
        glossary: List<GlossaryEntry>,
        postRules: List<PostCorrectionRule>
    ): String? {
        val segments = EscapeCodeMasker.splitAroundControlCodes(sourceText)
        if (segments.isEmpty()) return null
        val translatableSegmentCount = segments.count {
            it is EscapeCodeMasker.Segment.Text && it.value.any(Char::isLetter)
        }
        if (translatableSegmentCount == 0 || translatableSegmentCount > MAX_SEGMENTED_RECOVERY_PARTS) {
            return null
        }

        val glossaryLookup = glossary.mapNotNull { entry ->
            val key = entry.originalName.ifBlank { entry.key }.trim().lowercase()
            val value = GlossaryTxtParser.sanitizeTargetTerm(entry.arabicName)
            if (key.isEmpty() || value.isEmpty() || key.startsWith("\\")) null else key to value
        }.toMap()

        val sb = StringBuilder(sourceText.length + 16)
        var translatedAnySegment = false

        for (segment in segments) {
            when (segment) {
                is EscapeCodeMasker.Segment.Code -> sb.append(segment.value)
                is EscapeCodeMasker.Segment.Text -> {
                    val raw = segment.value
                    if (raw.none { it.isLetter() }) {
                        sb.append(raw)
                        continue
                    }
                    val leadLen = raw.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) raw.length else it }
                    val trailStart = raw.indexOfLast { !it.isWhitespace() }.let { if (it < 0) leadLen else it + 1 }
                    val leading = raw.substring(0, leadLen)
                    val core = raw.substring(leadLen, trailStart)
                    val trailing = raw.substring(trailStart)

                    val directGlossary = glossaryLookup[core.lowercase()]
                    if (directGlossary != null) {
                        sb.append(leading).append(directGlossary).append(trailing)
                        translatedAnySegment = true
                        continue
                    }

                    val prepared = PostCorrectionRules.prepareEllipsisForMt(core)
                    if (translatedAnySegment && engineId == ENGINE_GOOGLE) {
                        delay(GOOGLE_PER_LINE_PACE_MS)
                    }
                    val translatedSeg = try {
                        singleSegmentRequest(engineId, targetLanguage, prepared)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        return null
                    }
                    if (translatedSeg.isNullOrBlank()) return null
                    val finalized = finalizeTranslatedText(translatedSeg.trim(), targetLanguage, postRules)
                    sb.append(leading).append(finalized).append(trailing)
                    translatedAnySegment = true
                }
            }
        }

        if (!translatedAnySegment) return null
        val rejoined = sb.toString()
        if (!EscapeCodeValidator.validate(sourceText, rejoined).isValid) return null
        if (targetLanguage == TargetLanguage.ARABIC && PostCorrectionRules.hasArabicTranslationGap(sourceText, rejoined)) {
            return null
        }
        return rejoined
    }

    private data class LineRecoveryOutcome(
        val text: String?,
        val fullyResolved: Boolean
    )

    /**
     * Recovers a multi-line block (e.g. grouped RPG Maker `401`/`405` dialogue) strictly
     * line-by-line so exact line count is preserved and no sentence is ever dropped.
     * Already-clean Arabic lines are reused; untranslated or mixed Arabic/English lines are
     * re-translated from the original source line alone across the engine chain.
     */
    private suspend fun translateLineByLineForEcho(
        entry: ExtractedEntry,
        currentRestored: String,
        engineChainFromCurrent: List<String>,
        targetLanguage: TargetLanguage,
        activeFilter: com.example.data.ExtractionFilterConfig,
        glossary: List<GlossaryEntry>,
        validateEscapeCodes: Boolean,
        postRules: List<PostCorrectionRule>
    ): LineRecoveryOutcome {
        val sourceLines = entry.text.replace("\r\n", "\n").replace("\r", "\n").split('\n')
        if (sourceLines.size <= 1) return LineRecoveryOutcome(null, false)
        val existingLines = currentRestored.replace("\r\n", "\n").replace("\r", "\n").split('\n')
        val canReuseExisting = existingLines.size == sourceLines.size

        val recoveredLines = ArrayList<String>(sourceLines.size)
        var allResolved = true
        var madeNetworkCall = false

        for ((lineIdx, srcLine) in sourceLines.withIndex()) {
            val lineMasked = EscapeCodeMasker.maskWithFilterAndGlossary(srcLine, activeFilter, glossary)
            if (lineMasked.text.isBlank()) {
                recoveredLines.add(srcLine)
                continue
            }

            val existingLine = if (canReuseExisting) existingLines[lineIdx] else null
            val existingIsClean = existingLine != null &&
                existingLine.isNotBlank() &&
                (!validateEscapeCodes || EscapeCodeValidator.validate(srcLine, existingLine).isValid) &&
                (targetLanguage != TargetLanguage.ARABIC || !PostCorrectionRules.isUntranslatedEnglishForRetry(srcLine, existingLine))
            if (existingIsClean) {
                recoveredLines.add(existingLine)
                continue
            }

            val preparedText = PostCorrectionRules.prepareEllipsisForMt(lineMasked.text)
            var resolvedLine: String? = null
            for (candidateEngine in engineChainFromCurrent) {
                if (madeNetworkCall && candidateEngine == ENGINE_GOOGLE) {
                    delay(GOOGLE_PER_LINE_PACE_MS)
                }
                madeNetworkCall = true

                val rawLine = try {
                    singleSegmentRequest(candidateEngine, targetLanguage, preparedText)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val directCandidate = rawLine?.takeIf { it.isNotBlank() }?.let { raw ->
                    val unmasked = EscapeCodeMasker.unmaskWithFilter(raw.trim(), lineMasked, activeFilter.inlinePattern)
                    val finalized = finalizeTranslatedText(unmasked.text, targetLanguage, postRules)
                    val okEscape = !validateEscapeCodes || EscapeCodeValidator.validate(srcLine, finalized).isValid
                    val okArabic = targetLanguage != TargetLanguage.ARABIC ||
                        !PostCorrectionRules.hasArabicTranslationGap(srcLine, finalized)
                    if (unmasked.isClean && okEscape && okArabic) finalized else null
                }
                if (directCandidate != null) {
                    resolvedLine = directCandidate
                    break
                }

                if (EscapeCodeMasker.hasControlCodes(srcLine)) {
                    val segmented = translateSegmentedAroundCodes(
                        engineId = candidateEngine,
                        targetLanguage = targetLanguage,
                        sourceText = srcLine,
                        glossary = glossary,
                        postRules = postRules
                    )
                    if (segmented != null &&
                        (!validateEscapeCodes || EscapeCodeValidator.validate(srcLine, segmented).isValid) &&
                        (targetLanguage != TargetLanguage.ARABIC || !PostCorrectionRules.hasArabicTranslationGap(srcLine, segmented))
                    ) {
                        resolvedLine = segmented
                        break
                    }
                }
            }

            if (resolvedLine != null) {
                recoveredLines.add(resolvedLine)
            } else {
                allResolved = false
                val fallbackLine = if (existingLine != null &&
                    (!validateEscapeCodes || EscapeCodeValidator.validate(srcLine, existingLine).isValid)
                ) {
                    existingLine
                } else {
                    srcLine
                }
                recoveredLines.add(fallbackLine)
            }
        }

        val rejoined = recoveredLines.joinToString("\n")
        val okEscape = !validateEscapeCodes || EscapeCodeValidator.validate(entry.text, rejoined).isValid
        if (!okEscape) return LineRecoveryOutcome(null, false)
        val finalResolved = allResolved &&
            (targetLanguage != TargetLanguage.ARABIC || !PostCorrectionRules.hasArabicTranslationGap(entry.text, rejoined))
        return LineRecoveryOutcome(text = rejoined, fullyResolved = finalResolved)
    }

    private suspend fun singleSegmentRequest(
        engineId: String,
        targetLanguage: TargetLanguage,
        plainText: String
    ): String? {
        val dummyEntry = ExtractedEntry(id = -1, text = plainText, path = emptyList())
        val dummyMasked = EscapeCodeMasker.MaskedText(text = plainText, tokens = emptyList())
        return when (engineId) {
            ENGINE_GOOGLE -> googleSingleRequest(targetLanguage.code, plainText)
            ENGINE_BING -> translateViaBing(targetLanguage, listOf(dummyEntry to dummyMasked))[-1]
            ENGINE_MYMEMORY -> translateViaMyMemory(targetLanguage, listOf(dummyEntry to dummyMasked))[-1]
            ENGINE_LINGVA -> translateViaLingva(targetLanguage, listOf(dummyEntry to dummyMasked))[-1]
            else -> null
        }
    }

    private fun finalizeTranslatedText(
        raw: String,
        targetLanguage: TargetLanguage,
        postRules: List<PostCorrectionRule>
    ): String {
        val ellipsisRestored = PostCorrectionRules.restoreEllipsisAfterMt(raw)
        return if (targetLanguage == TargetLanguage.ARABIC) {
            val ruled = if (postRules.isNotEmpty()) {
                PostCorrectionRules.apply(ellipsisRestored, postRules)
            } else {
                ellipsisRestored
            }
            EscapeCodeMasker.ensureSpaceAfterActorVarBeforeArabic(ruled)
        } else {
            ellipsisRestored
        }
    }

    internal suspend fun translateViaGoogle(
        targetLanguage: TargetLanguage,
        items: List<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>,
        onLog: (LogLevel, String) -> Unit
    ): Map<Int, String> = withContext(Dispatchers.IO) {
        if (items.size == 1) {
            val (entry, masked) = items.first()
            return@withContext mapOf(entry.id to googleSingleRequest(targetLanguage.code, masked.text))
        }

        // Safe batch join with unique numeric markers to avoid per-line HTTP spam
        val totalChars = items.sumOf { it.second.text.length + 18 }
        if (totalChars <= GOOGLE_BATCH_MAX_CHARS) {
            val combined = buildString {
                items.forEachIndexed { idx, (_, masked) ->
                    if (idx > 0) append('\n').append(BATCH_DELIMITER_PREFIX).append(idx).append(BATCH_DELIMITER_SUFFIX).append('\n')
                    append(masked.text)
                }
            }
            val combinedOut = googleSingleRequest(targetLanguage.code, combined)
            val splitResult = splitDelimitedBatch(combinedOut, items.size)
            if (splitResult != null) {
                return@withContext items.mapIndexed { idx, (entry, _) ->
                    entry.id to splitResult[idx].trim()
                }.toMap()
            }
            onLog(LogLevel.INFO, "Google Translate: إعادة ترجمة هذه الدفعة سطراً بسطر للحفاظ على تطابق الأسطر.")
        }

        val map = linkedMapOf<Int, String>()
        for ((idx, pair) in items.withIndex()) {
            val (entry, masked) = pair
            if (idx > 0) delay(GOOGLE_PER_LINE_PACE_MS)
            map[entry.id] = googleSingleRequest(targetLanguage.code, masked.text)
        }
        map
    }

    private suspend fun googleSingleRequest(targetCode: String, text: String): String {
        val mappedTarget = mapGoogleTargetCode(targetCode)
        val sourceLang = detectGoogleSourceLang(text)
        var primaryError: IOException? = null

        // Primary: translate.googleapis.com (client=gtx)
        try {
            return googleGtxRequest(sourceLang, mappedTarget, text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            primaryError = e
            Log.w(TAG, "Google gtx endpoint failed (${e.message}); trying clients5 backup")
        }

        // Backup: clients5.google.com (client=dict-chrome-ex)
        return try {
            googleClients5Request(sourceLang, mappedTarget, text)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            throw primaryError
        }
    }

    private suspend fun googleGtxRequest(sourceLang: String, mappedTarget: String, text: String): String {
        val url = GOOGLE_TRANSLATE_ENDPOINT.toHttpUrlOrNull()!!
            .newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", sourceLang)
            .addQueryParameter("tl", mappedTarget)
            .addQueryParameter("dt", "t")
            .build()
        val formBody = FormBody.Builder()
            .add("q", text)
            .build()
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", DEFAULT_USER_AGENT)
            .addHeader("Accept", "application/json, text/plain, */*")
            .addHeader("Accept-Language", "en-US,en;q=0.9,ar;q=0.8")
            .post(formBody)
            .build()

        val (code, body, _) = TranslationPromptHelper.awaitCall(httpClient.newCall(request))
        if (code == 429) {
            throw IOException("Google Translate: تجاوز مؤقت للطلبات (HTTP 429)")
        }
        if (code !in 200..299) {
            throw IOException("Google Translate HTTP $code")
        }
        return parseGoogleGtxResponse(body)
            ?: throw IOException("Google Translate: استجابة غير متوقعة")
    }

    private suspend fun googleClients5Request(sourceLang: String, mappedTarget: String, text: String): String {
        val url = GOOGLE_CLIENTS5_ENDPOINT.toHttpUrlOrNull()!!
            .newBuilder()
            .addQueryParameter("client", "dict-chrome-ex")
            .addQueryParameter("sl", sourceLang)
            .addQueryParameter("tl", mappedTarget)
            .build()
        val formBody = FormBody.Builder()
            .add("q", text)
            .build()
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", DEFAULT_USER_AGENT)
            .addHeader("Accept", "application/json, text/plain, */*")
            .post(formBody)
            .build()

        val (code, body, _) = TranslationPromptHelper.awaitCall(httpClient.newCall(request))
        if (code == 429) {
            throw IOException("Google Translate (backup): تجاوز مؤقت للطلبات (HTTP 429)")
        }
        if (code !in 200..299) {
            throw IOException("Google Translate (backup) HTTP $code")
        }
        return parseGoogleClients5Response(body)
            ?: parseGoogleGtxResponse(body)
            ?: throw IOException("Google Translate (backup): استجابة غير متوقعة")
    }

    internal suspend fun translateViaBing(
        targetLanguage: TargetLanguage,
        items: List<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>
    ): Map<Int, String> = withContext(Dispatchers.IO) {
        val (token, fetchedFresh) = getOrFetchBingAuthToken()
        val bingLang = mapBingTargetCode(targetLanguage.code)
        val url = BING_TRANSLATE_ENDPOINT.toHttpUrlOrNull()!!
            .newBuilder()
            .addQueryParameter("to", bingLang)
            .addQueryParameter("api-version", "3.0")
            .build()

        val arr = JSONArray()
        for ((_, masked) in items) {
            arr.put(JSONObject().put("Text", masked.text))
        }
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .addHeader("Accept", "application/json")
            .addHeader("Origin", "https://www.bing.com")
            .addHeader("Referer", "https://www.bing.com/")
            .addHeader("User-Agent", DEFAULT_USER_AGENT)
            .post(arr.toString().toRequestBody(TranslationPromptHelper.JSON_MEDIA_TYPE))
            .build()

        var (code, body, _) = TranslationPromptHelper.awaitCall(httpClient.newCall(request))
        if ((code == 401 || code == 403) && !fetchedFresh) {
            // Only retry once when an older cached token may have expired; never loop when a fresh token is blocked.
            cachedBingToken = null
            cachedBingTokenExpiryMs = 0L
            val (freshToken, _) = getOrFetchBingAuthToken()
            val retryReq = request.newBuilder()
                .header("Authorization", "Bearer $freshToken")
                .build()
            val retryTriple = TranslationPromptHelper.awaitCall(httpClient.newCall(retryReq))
            code = retryTriple.code
            body = retryTriple.body
        }
        if (code !in 200..299) {
            if (code == 401 || code == 403) {
                cachedBingToken = null
                cachedBingTokenExpiryMs = 0L
            }
            throw IOException(formatBingHttpError("الترجمة", code))
        }
        val parsed = parseBingResponse(body)
            ?: throw IOException("Microsoft Bing: استجابة غير متوقعة — سيتم التحويل تلقائياً إلى المحرك العامل (Google).")
        if (parsed.size != items.size) {
            throw IOException("Microsoft Bing: عدد النصوص المُرجعة غير مطابق (${parsed.size}/${items.size})")
        }
        items.mapIndexed { idx, (entry, _) -> entry.id to parsed[idx] }.toMap()
    }

    private suspend fun getOrFetchBingAuthToken(): Pair<String, Boolean> {
        val existing = cachedBingToken
        if (!existing.isNullOrBlank() && System.currentTimeMillis() < cachedBingTokenExpiryMs) {
            return existing to false
        }
        val request = Request.Builder()
            .url(BING_AUTH_ENDPOINT)
            .addHeader("User-Agent", DEFAULT_USER_AGENT)
            .addHeader("Accept", "*/*")
            .addHeader("Origin", "https://www.bing.com")
            .addHeader("Referer", "https://www.bing.com/")
            .get()
            .build()
        val (code, body, _) = TranslationPromptHelper.awaitCall(httpClient.newCall(request))
        val token = body.trim()
        if (code !in 200..299) {
            throw IOException(formatBingHttpError("المصادقة", code))
        }
        if (token.isBlank() || token.startsWith("<") || token.startsWith("{")) {
            throw IOException("Microsoft Bing (المصادقة): استجابة غير صالحة (HTTP $code) — قد يكون خادم المصادقة المجاني محظوراً مؤقتاً على الشبكة؛ سيتم التحويل تلقائياً إلى المحرك العامل (Google).")
        }
        cachedBingToken = token
        cachedBingTokenExpiryMs = System.currentTimeMillis() + BING_TOKEN_TTL_MS
        return token to true
    }

    internal fun formatBingHttpError(stage: String, code: Int): String = when (code) {
        401, 403 -> "Microsoft Bing ($stage): تم رفض الوصول (HTTP $code) — قد يكون خادم المصادقة المجاني محظوراً مؤقتاً على الشبكة؛ سيتم التحويل تلقائياً إلى المحرك العامل (Google)."
        429 -> "Microsoft Bing ($stage): تجاوز حد الطلبات (HTTP 429) — قد يكون الخادم مزدحماً مؤقتاً؛ سيتم التحويل تلقائياً إلى المحرك العامل (Google)."
        503 -> "Microsoft Bing ($stage): الخدمة غير متاحة مؤقتاً (HTTP 503) — قد يكون الخادم محظوراً أو مزدحماً على الشبكة؛ سيتم التحويل تلقائياً إلى المحرك العامل (Google)."
        else -> "Microsoft Bing ($stage): خطأ HTTP $code — سيتم التحويل تلقائياً إلى المحرك العامل (Google)."
    }

    internal suspend fun translateViaMyMemory(
        targetLanguage: TargetLanguage,
        items: List<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>
    ): Map<Int, String> = withContext(Dispatchers.IO) {
        val map = linkedMapOf<Int, String>()
        val targetCode = mapMyMemoryTargetCode(targetLanguage.code)
        val optionalEmail = myMemoryEmailProvider().trim().takeIf { it.isNotEmpty() && it.contains('@') }

        // Pack short consecutive strings into UTF-8 byte-safe chunks (< 450 bytes) to reduce HTTP calls.
        val chunks = packMyMemoryChunks(items)
        var sentAnyRequest = false

        for (chunk in chunks) {
            if (chunk.size == 1) {
                val (entry, masked) = chunk.first()
                if (sentAnyRequest) delay(MYMEMORY_PER_REQUEST_DELAY_MS)
                sentAnyRequest = true
                map[entry.id] = myMemorySingleRequest(masked.text, targetCode, optionalEmail)
                continue
            }

            val combined = buildString {
                chunk.forEachIndexed { idx, (_, masked) ->
                    if (idx > 0) append('\n').append(BATCH_DELIMITER_PREFIX).append(idx).append(BATCH_DELIMITER_SUFFIX).append('\n')
                    append(masked.text)
                }
            }
            if (sentAnyRequest) delay(MYMEMORY_PER_REQUEST_DELAY_MS)
            sentAnyRequest = true
            val combinedOut = myMemorySingleRequest(combined, targetCode, optionalEmail)
            val split = splitDelimitedBatch(combinedOut, chunk.size)
            if (split != null) {
                chunk.forEachIndexed { idx, (entry, _) ->
                    map[entry.id] = split[idx].trim()
                }
            } else {
                // Fall back to paced single-line requests only for this chunk if delimiters got altered.
                for ((entry, masked) in chunk) {
                    delay(MYMEMORY_PER_REQUEST_DELAY_MS)
                    map[entry.id] = myMemorySingleRequest(masked.text, targetCode, optionalEmail)
                }
            }
        }
        map
    }

    internal fun packMyMemoryChunks(
        items: List<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>,
        maxBytes: Int = MYMEMORY_CHUNK_MAX_BYTES
    ): List<List<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>> {
        val chunks = mutableListOf<List<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>>()
        var current = mutableListOf<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>()
        var currentBytes = 0

        for (pair in items) {
            val textBytes = pair.second.text.toByteArray(Charsets.UTF_8).size
            if (textBytes > MYMEMORY_MAX_BYTES) {
                throw IOException("MyMemory: النص أطول من حد الطلب المجاني (500 بايت)")
            }
            val delimiterBytes = if (current.isEmpty()) 0 else {
                "\n$BATCH_DELIMITER_PREFIX${current.size}$BATCH_DELIMITER_SUFFIX\n".toByteArray(Charsets.UTF_8).size
            }
            if (current.isNotEmpty() && (textBytes > maxBytes || currentBytes + delimiterBytes + textBytes > maxBytes)) {
                chunks.add(current)
                current = mutableListOf()
                currentBytes = 0
            }
            val addDelim = if (current.isEmpty()) 0 else delimiterBytes
            current.add(pair)
            currentBytes += addDelim + textBytes
            if (textBytes >= maxBytes) {
                chunks.add(current)
                current = mutableListOf()
                currentBytes = 0
            }
        }
        if (current.isNotEmpty()) {
            chunks.add(current)
        }
        return chunks
    }

    private suspend fun myMemorySingleRequest(
        text: String,
        targetCode: String,
        optionalEmail: String?
    ): String {
        if (text.toByteArray(Charsets.UTF_8).size > MYMEMORY_MAX_BYTES) {
            throw IOException("MyMemory: النص أطول من حد الطلب المجاني (500 بايت)")
        }
        val sourceLang = if (detectGoogleSourceLang(text) == "en") "en" else "autodetect"
        val urlBuilder = MYMEMORY_ENDPOINT.toHttpUrlOrNull()!!
            .newBuilder()
            .addQueryParameter("q", text)
            .addQueryParameter("langpair", "$sourceLang|$targetCode")
        if (optionalEmail != null) {
            urlBuilder.addQueryParameter("de", optionalEmail)
        }
        val request = Request.Builder()
            .url(urlBuilder.build())
            .addHeader("User-Agent", DEFAULT_USER_AGENT)
            .addHeader("Accept", "application/json")
            .get()
            .build()
        val (code, body, _) = TranslationPromptHelper.awaitCall(httpClient.newCall(request))
        val quotaError = detectMyMemoryQuotaOrError(code, body)
        if (quotaError != null) {
            throw IOException(quotaError)
        }
        if (code !in 200..299) {
            throw IOException("MyMemory HTTP $code")
        }
        return parseMyMemoryResponse(body)
            ?: throw IOException("MyMemory: استجابة فارغة أو غير متوقعة")
    }

    internal fun detectMyMemoryQuotaOrError(httpCode: Int, body: String): String? {
        if (httpCode == 429) {
            return "استُهلكت حصة MyMemory اليومية لعنوان IP الشبكة (HTTP 429). استخدم Google Translate أو حاول لاحقاً."
        }
        val lower = body.lowercase()
        val hasQuotaWarning = lower.contains("mymemory warning") ||
            lower.contains("quota finished") ||
            lower.contains("you used all available free translations") ||
            lower.contains("daily limit")
        val hasLengthWarning = lower.contains("query length limit exceeded")
        val jsonStatus = runCatching { JSONObject(body).optInt("responseStatus", 200) }.getOrDefault(200)
        return when {
            hasLengthWarning -> "MyMemory: النص أطول من حد الطلب المجاني (500 بايت)."
            jsonStatus == 429 || hasQuotaWarning ->
                "استُهلكت حصة MyMemory اليومية لعنوان IP الشبكة (حد الاستخدام المجاني). استخدم Google Translate أو حاول لاحقاً."
            jsonStatus >= 400 ->
                "MyMemory: خطأ من الخادم (HTTP $jsonStatus)."
            else -> null
        }
    }

    internal suspend fun translateViaLingva(
        targetLanguage: TargetLanguage,
        items: List<Pair<ExtractedEntry, EscapeCodeMasker.MaskedText>>
    ): Map<Int, String> = withContext(Dispatchers.IO) {
        val map = linkedMapOf<Int, String>()
        val targetCode = mapGoogleTargetCode(targetLanguage.code)
        var sentAnyRequest = false
        for ((entry, masked) in items) {
            if (masked.text.length > LINGVA_MAX_CHARS) {
                throw IOException("Lingva: النص أطول من حد الرابط المدعوم")
            }
            if (sentAnyRequest) delay(LINGVA_PER_REQUEST_DELAY_MS)
            sentAnyRequest = true

            val sourceLang = detectGoogleSourceLang(masked.text)
            val sanitized = masked.text.replace("/", "／")
            val encoded = URLEncoder.encode(sanitized, "UTF-8").replace("+", "%20")
            var translatedLine: String? = null
            var lastMirrorError: IOException? = null
            for (mirror in LINGVA_MIRRORS) {
                try {
                    val url = "$mirror/$sourceLang/$targetCode/$encoded"
                    val request = Request.Builder()
                        .url(url)
                        .addHeader("User-Agent", DEFAULT_USER_AGENT)
                        .addHeader("Accept", "application/json")
                        .get()
                        .build()
                    val (code, body, _) = TranslationPromptHelper.awaitCall(lingvaHttpClient.newCall(request))
                    if (code !in 200..299) {
                        lastMirrorError = IOException("Lingva HTTP $code ($mirror)")
                        continue
                    }
                    val parsed = parseLingvaResponse(body)
                    if (parsed != null) {
                        translatedLine = if (masked.text.contains('/')) parsed.replace("／", "/") else parsed
                        break
                    }
                    lastMirrorError = IOException("Lingva: استجابة غير متوقعة ($mirror)")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    lastMirrorError = e
                }
            }
            map[entry.id] = translatedLine
                ?: throw lastMirrorError
                ?: IOException("Lingva: تعذر الوصول إلى جميع الخوادم البديلة")
        }
        map
    }

    internal fun parseGoogleGtxResponse(body: String): String? {
        return try {
            val root = JSONArray(body)
            val sentences = root.optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until sentences.length()) {
                val seg = sentences.optJSONArray(i) ?: continue
                val chunk = seg.optString(0)
                if (chunk.isNotEmpty() && chunk != "null") {
                    sb.append(chunk)
                }
            }
            sb.toString().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseGoogleClients5Response(body: String): String? {
        return try {
            val trimmed = body.trim()
            if (!trimmed.startsWith("[")) return null
            val root = JSONArray(trimmed)
            if (root.length() == 0) return null
            val first = root.opt(0)
            when (first) {
                is String -> first.takeIf { it.isNotEmpty() }
                is JSONArray -> first.optString(0).takeIf { it.isNotEmpty() && it != "null" }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseBingResponse(body: String): List<String>? {
        return try {
            val arr = JSONArray(body)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: return null
                    val translations = obj.optJSONArray("translations") ?: return null
                    val first = translations.optJSONObject(0) ?: return null
                    add(first.optString("text"))
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseMyMemoryResponse(body: String): String? {
        return try {
            val root = JSONObject(body)
            val status = root.optInt("responseStatus", 200)
            if (status == 429 || status >= 400) return null
            val data = root.optJSONObject("responseData") ?: return null
            val translated = data.optString("translatedText").trim()
            if (translated.isEmpty() ||
                translated.contains("MYMEMORY WARNING", ignoreCase = true) ||
                translated.contains("QUERY LENGTH LIMIT EXCEEDED", ignoreCase = true)
            ) {
                null
            } else {
                translated
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseLingvaResponse(body: String): String? {
        return try {
            JSONObject(body).optString("translation").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    internal fun splitDelimitedBatch(combinedText: String, expectedCount: Int): List<String>? {
        if (expectedCount <= 1) return listOf(combinedText)
        val parts = mutableListOf<String>()
        var cursor = 0
        for (i in 1 until expectedCount) {
            val markerRegex = Regex("""\s*~\s*~\s*~\s*RG\s*$i\s*~\s*~\s*~\s*""", RegexOption.IGNORE_CASE)
            val match = markerRegex.find(combinedText, startIndex = cursor) ?: return null
            parts.add(combinedText.substring(cursor, match.range.first))
            cursor = match.range.last + 1
        }
        parts.add(combinedText.substring(cursor))
        return if (parts.size == expectedCount) parts else null
    }

    internal fun detectGoogleSourceLang(text: String): String {
        if (text.isBlank()) return "auto"
        val stripped = GOOGLE_NOISE_TOKEN_REGEX.replace(text, " ")
        return if (looksMostlyAsciiEnglish(stripped)) "en" else "auto"
    }

    private fun looksMostlyAsciiEnglish(text: String): Boolean {
        var asciiLetters = 0
        var totalLetters = 0
        for (ch in text) {
            if (ch.isLetter()) {
                totalLetters++
                if (ch in 'A'..'Z' || ch in 'a'..'z') {
                    asciiLetters++
                } else {
                    // Any accented Latin/non-Latin character means language could be ES/FR/DE/TR/JA/etc.
                    return false
                }
            }
        }
        return totalLetters > 0 && asciiLetters == totalLetters
    }

    private fun formatFailureReason(e: Exception): String = when (e) {
        is UnknownHostException -> "تعذر الوصول إلى الخادم (تحقق من اتصال الإنترنت أو DNS)."
        is SocketTimeoutException -> "انتهت مهلة الاتصال بالخادم."
        else -> e.message?.take(160)?.takeIf { it.isNotBlank() } ?: "خطأ غير معروف"
    }

    private fun mapGoogleTargetCode(code: String): String = when (code) {
        "zh" -> "zh-CN"
        else -> code
    }

    private fun mapBingTargetCode(code: String): String = when (code) {
        "zh" -> "zh-Hans"
        else -> code
    }

    private fun mapMyMemoryTargetCode(code: String): String = when (code) {
        "zh" -> "zh-CN"
        else -> code
    }

    companion object {
        private const val TAG = "StandardTranslator"
        const val ENGINE_GOOGLE = "google_translate"
        const val ENGINE_BING = "bing_translate"
        const val ENGINE_MYMEMORY = "mymemory"
        const val ENGINE_LINGVA = "lingva"

        val DEFAULT_ENGINE_CHAIN = listOf(
            ENGINE_GOOGLE,
            ENGINE_BING,
            ENGINE_MYMEMORY,
            ENGINE_LINGVA
        )

        private const val GOOGLE_TRANSLATE_ENDPOINT = "https://translate.googleapis.com/translate_a/single"
        private const val GOOGLE_CLIENTS5_ENDPOINT = "https://clients5.google.com/translate_a/t"
        private const val BING_AUTH_ENDPOINT = "https://edge.microsoft.com/translate/auth"
        private const val BING_TRANSLATE_ENDPOINT = "https://api-edge.cognitive.microsofttranslator.com/translate"
        private const val MYMEMORY_ENDPOINT = "https://api.mymemory.translated.net/get"
        private val LINGVA_MIRRORS = listOf(
            "https://translate.plausibility.cloud/api/v1",
            "https://lingva.lunar.icu/api/v1",
            "https://lingva.ml/api/v1"
        )

        private const val GOOGLE_BATCH_MAX_CHARS = 3_800
        private const val GOOGLE_PER_LINE_PACE_MS = 120L
        private const val MYMEMORY_MAX_BYTES = 480
        private const val MYMEMORY_CHUNK_MAX_BYTES = 450
        private const val MYMEMORY_PER_REQUEST_DELAY_MS = 400L
        private const val LINGVA_PER_REQUEST_DELAY_MS = 250L
        private const val LINGVA_CONNECT_TIMEOUT_SEC = 5L
        private const val LINGVA_READ_TIMEOUT_SEC = 8L
        private const val LINGVA_WRITE_TIMEOUT_SEC = 6L
        private const val LINGVA_CALL_TIMEOUT_SEC = 10L
        private const val LINGVA_MAX_CHARS = 900
        private const val BING_TOKEN_TTL_MS = 8 * 60 * 1000L
        private const val BATCH_DELIMITER_PREFIX = "~~~RG"
        private const val BATCH_DELIMITER_SUFFIX = "~~~"
        private val GOOGLE_NOISE_TOKEN_REGEX = Regex(
            """~{2,}\s*RG\s*\d+\s*~{2,}|\[\[\s*C?\d+\s*]]|QX\d+XQ|@@\d+@@""",
            RegexOption.IGNORE_CASE
        )
        private const val FAILOVER_DELAY_MS = 1_000L
        private const val MAX_SEGMENTED_RECOVERY_PARTS = 8
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        fun defaultStandardHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()

        fun displayLabelFor(engineId: String): String = when (engineId.lowercase()) {
            ENGINE_GOOGLE -> "Google Translate"
            ENGINE_BING -> "Microsoft Bing"
            ENGINE_MYMEMORY -> "MyMemory"
            ENGINE_LINGVA -> "Lingva"
            else -> engineId
        }
    }
}
