package com.example.engine

import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * User-editable post-translation Arabic correction rule (`wrong = right`).
 * Applied strictly AFTER ML Kit translation and Arabic refinement on unprotected dialogue text.
 */
@Serializable
data class PostCorrectionRule(
    val id: String = UUID.randomUUID().toString(),
    val wrongText: String,
    val rightText: String,
    val enabled: Boolean = true
)

data class ParseRulesResult(
    val rules: List<PostCorrectionRule>,
    val skippedLines: Int,
    val conflicts: List<String>
)

/**
 * Safe single-pass post-translation rule engine:
 * - Format: `wrong = right` (lines starting with `#` or `//` are comments)
 * - Longest-first matching so shorter rules never break longer phrases
 * - Whole-word / whole-phrase boundary check safe for Arabic & Latin scripts
 * - Single-pass execution prevents chaining (`A = B` followed by `B = C` won't double-replace)
 * - Never modifies RPG Maker control codes, `\{...\}` blocks, metadata tags, URLs, or filenames
 */
object PostCorrectionRules {

    private val PROTECTED_SPAN_REGEX = Regex(
        "\\\\\\{[^\\}]*\\\\\\}" +
            "|" + EscapeCodeMasker.SEGMENT_CONTROL_CODE_PATTERN +
            "|<[^>\\n]{1,120}>" +
            "|https?://\\S+" +
            "|\\b[a-zA-Z0-9_-]+\\.(?:png|jpe?g|ogg|m4a|wav|json|txt|js)\\b",
        RegexOption.IGNORE_CASE
    )

    private val LATIN_LETTER_REGEX = Regex("[A-Za-z]")
    private val LATIN_WORD_REGEX = Regex("[A-Za-z]+(?:['’][A-Za-z]+)?")
    private val ARABIC_LETTER_REGEX = Regex("[\\u0600-\\u06FF]")
    private val PLACEHOLDER_OR_CODE_REGEX = Regex(
        "QX\\d+XQ|@@\\d+@@" +
            "|\\\\\\{[^\\}]*\\\\\\}" +
            "|" + EscapeCodeMasker.SEGMENT_CONTROL_CODE_PATTERN +
            "|https?://\\S+" +
            "|\\b[a-zA-Z0-9_-]+\\.(?:png|jpe?g|ogg|m4a|wav|json|txt|js)\\b",
        RegexOption.IGNORE_CASE
    )
    private val ELLIPSIS_BEFORE_LATIN_REGEX = Regex("(\\.{3,}|…)([A-Za-z])")
    private val LATIN_BEFORE_ELLIPSIS_REGEX = Regex("([A-Za-z])(\\.{3,}|…)")
    private val SPACE_BEFORE_ELLIPSIS_REGEX = Regex("\\s+(\\.{3,}|…)")
    private val ELLIPSIS_SPACE_PUNCT_REGEX = Regex("(\\.{3,}|…)\\s+([.!?,;:؟،])")

    /**
     * Opt-in RPG Maker machine-translation correction presets users can add in one tap.
     */
    val RPG_MT_PRESETS: List<PostCorrectionRule> = listOf(
        PostCorrectionRule(
            id = "preset_vice_president_semen",
            wrongText = "نائب الرئيس",
            rightText = "المني",
            enabled = true
        ),
        PostCorrectionRule(
            id = "preset_oman_refinery_orc",
            wrongText = "شركة مصفاة نفط عمان",
            rightText = "الأورك",
            enabled = true
        ),
        PostCorrectionRule(
            id = "preset_oman_refinery_short_orc",
            wrongText = "مصفاة نفط عمان",
            rightText = "الأورك",
            enabled = true
        ),
        PostCorrectionRule(
            id = "preset_exp_point_order",
            wrongText = "الخبرة نقطة",
            rightText = "نقطة خبرة",
            enabled = true
        ),
        PostCorrectionRule(
            id = "preset_level_up_order",
            wrongText = "مستوى الأعلى",
            rightText = "ارتفاع المستوى",
            enabled = true
        ),
        PostCorrectionRule(
            id = "preset_hp_point_order",
            wrongText = "صحة نقطة",
            rightText = "نقاط الصحة",
            enabled = true
        ),
        PostCorrectionRule(
            id = "preset_mp_point_order",
            wrongText = "السحر نقطة",
            rightText = "نقاط السحر",
            enabled = true
        )
    )

    /**
     * Separates ellipses (`...` / `…`) from adjacent Latin letters with a space before sending
     * text to free MT engines so constructs like `Fine...I` or `Wait...it` translate properly
     * instead of echoing untranslated pronouns (`حسناً...I`).
     */
    fun prepareEllipsisForMt(text: String): String {
        if (!text.contains("...") && !text.contains('…')) return text
        val sb = StringBuilder(text.length + 8)
        var cursor = 0
        for (protected in PLACEHOLDER_OR_CODE_REGEX.findAll(text)) {
            if (protected.range.first > cursor) {
                sb.append(separateEllipsisSegment(text.substring(cursor, protected.range.first)))
            }
            sb.append(protected.value)
            cursor = protected.range.last + 1
        }
        if (cursor < text.length) {
            sb.append(separateEllipsisSegment(text.substring(cursor)))
        }
        return sb.toString()
    }

    /**
     * Collapses extra spacing inserted before ellipses (or between ellipses and closing
     * punctuation) after free MT returns translated text.
     */
    fun restoreEllipsisAfterMt(text: String): String {
        if (!text.contains("...") && !text.contains('…')) return text
        var result = SPACE_BEFORE_ELLIPSIS_REGEX.replace(text, "$1")
        result = ELLIPSIS_SPACE_PUNCT_REGEX.replace(result, "$1$2")
        return result
    }

    private fun separateEllipsisSegment(segment: String): String {
        var s = LATIN_BEFORE_ELLIPSIS_REGEX.replace(segment, "$1 $2")
        s = ELLIPSIS_BEFORE_LATIN_REGEX.replace(s, "$1 $2")
        return s
    }

    fun parseTxt(
        rawText: String,
        existingRules: List<PostCorrectionRule> = emptyList()
    ): ParseRulesResult {
        val parsed = mutableListOf<PostCorrectionRule>()
        val seenWrong = linkedMapOf<String, String>()
        val conflicts = mutableListOf<String>()
        var skipped = 0

        for (existing in existingRules) {
            seenWrong[existing.wrongText.trim()] = existing.rightText.trim()
        }

        for (rawLine in rawText.lines()) {
            val line = rawLine.trim().removePrefix("\uFEFF")
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue

            val eqIdx = line.indexOf('=')
            if (eqIdx <= 0) {
                skipped++
                continue
            }

            val wrong = line.substring(0, eqIdx).trim()
            val right = line.substring(eqIdx + 1).trim()
            if (wrong.isEmpty() || right.isEmpty() || wrong == right) {
                skipped++
                continue
            }

            val prev = seenWrong[wrong]
            if (prev != null && prev != right) {
                conflicts.add("تعارض لنفس العبارة «$wrong»: ($prev) مقابل ($right)")
            }

            // Detect chaining conflicts where another rule transforms this rule's output
            if (seenWrong.containsKey(right)) {
                conflicts.add("تعارض متسلسل: «$wrong = $right» ثم «$right = ${seenWrong[right]}» (سيُطبَّق مرة واحدة فقط)")
            }
            for ((otherWrong, otherRight) in seenWrong) {
                if (otherRight == wrong && otherWrong != wrong) {
                    conflicts.add("تعارض متسلسل: «$otherWrong = $otherRight» ثم «$wrong = $right» (سيُطبَّق مرة واحدة فقط)")
                }
            }

            seenWrong[wrong] = right
            parsed.add(
                PostCorrectionRule(
                    id = "rule_${wrong.hashCode()}_${right.hashCode()}_${parsed.size}",
                    wrongText = wrong,
                    rightText = right,
                    enabled = true
                )
            )
        }

        // Deduplicate by wrongText keeping latest definition
        val deduped = linkedMapOf<String, PostCorrectionRule>()
        for (rule in parsed) {
            deduped[rule.wrongText] = rule
        }

        return ParseRulesResult(
            rules = deduped.values.toList(),
            skippedLines = skipped,
            conflicts = conflicts.distinct().take(12)
        )
    }

    /**
     * Merges newly imported rules with existing ones; matching `wrongText` is updated
     * while preserving distinct rules.
     */
    fun mergeRules(
        existing: List<PostCorrectionRule>,
        incoming: List<PostCorrectionRule>
    ): List<PostCorrectionRule> {
        val merged = linkedMapOf<String, PostCorrectionRule>()
        for (r in existing) merged[r.wrongText.trim()] = r
        for (r in incoming) merged[r.wrongText.trim()] = r
        return merged.values.toList()
    }

    /**
     * Applies enabled rules in a single longest-first pass outside protected spans.
     */
    fun apply(text: String, rules: List<PostCorrectionRule>): String {
        if (text.isBlank() || PlainTextParser.isMetadataTagLine(text.trim())) {
            return text
        }
        val spaced = EscapeCodeMasker.ensureSpaceAfterActorVarBeforeArabic(text)
        if (rules.isEmpty()) return spaced
        val activeRules = rules
            .filter { it.enabled && it.wrongText.isNotBlank() && it.wrongText != it.rightText }
            .sortedByDescending { it.wrongText.length }
        if (activeRules.isEmpty()) return spaced

        val replacementByExact = HashMap<String, String>(activeRules.size)
        val patterns = ArrayList<String>(activeRules.size)
        for (rule in activeRules) {
            val key = rule.wrongText.trim()
            if (replacementByExact.putIfAbsent(key, rule.rightText.trim()) == null) {
                patterns.add(buildBoundaryPattern(key))
            }
        }
        if (patterns.isEmpty()) return spaced

        val combinedRegex = Regex(patterns.joinToString("|"))

        val sb = StringBuilder(spaced.length + 8)
        var cursor = 0
        for (protected in PROTECTED_SPAN_REGEX.findAll(spaced)) {
            if (protected.range.first > cursor) {
                val seg = spaced.substring(cursor, protected.range.first)
                sb.append(replaceInSegment(seg, combinedRegex, replacementByExact))
            }
            sb.append(protected.value)
            cursor = protected.range.last + 1
        }
        if (cursor < spaced.length) {
            sb.append(replaceInSegment(spaced.substring(cursor), combinedRegex, replacementByExact))
        }
        return EscapeCodeMasker.ensureSpaceAfterActorVarBeforeArabic(sb.toString())
    }

    /**
     * Counts how many entries in [entries] would change if [rules] were applied.
     */
    fun countAffectedEntries(entries: List<String>, rules: List<PostCorrectionRule>): Int {
        if (entries.isEmpty() || rules.isEmpty()) return 0
        var count = 0
        for (entry in entries) {
            if (apply(entry, rules) != entry) count++
        }
        return count
    }

    /**
     * Heuristic used by the Review & Edit "مشكوك فيه" filter chip to surface lines
     * that look untouched/literal or suspiciously distorted in length.
     */
    fun isSuspiciousLiteral(source: String, translation: String): Boolean {
        val src = source.trim()
        val dst = translation.trim()
        if (src.isEmpty() || dst.isEmpty()) return false
        if (PlainTextParser.isMetadataTagLine(src)) return false

        val srcWithoutCodes = EscapeCodeMasker.splitAroundControlCodes(src)
            .filterIsInstance<EscapeCodeMasker.Segment.Text>()
            .joinToString(" ") { it.value }
            .trim()
        val srcLatinCount = LATIN_LETTER_REGEX.findAll(srcWithoutCodes).count()
        if (srcLatinCount < 4) return false

        val dstWithoutCodes = EscapeCodeMasker.splitAroundControlCodes(dst)
            .filterIsInstance<EscapeCodeMasker.Segment.Text>()
            .joinToString(" ") { it.value }
            .trim()
        val dstLatinCount = LATIN_LETTER_REGEX.findAll(dstWithoutCodes).count()
        val dstArabicCount = ARABIC_LETTER_REGEX.findAll(dstWithoutCodes).count()

        // Mostly untranslated Latin letters still remaining
        if (dstArabicCount == 0 && dstLatinCount >= 4) return true
        if (hasPartialUntranslatedEnglish(src, dst)) return true
        if (dstLatinCount > dstArabicCount && dstLatinCount >= 6) return true

        // Extreme length drift for longer dialogue lines
        if (srcWithoutCodes.length >= 25) {
            val ratio = dstWithoutCodes.length.toFloat() / srcWithoutCodes.length.toFloat()
            if (ratio < 0.25f || ratio > 3.2f) return true
        }
        return false
    }

    /**
     * Returns true when an Arabic translation output is still effectively untranslated
     * Latin/English text (zero Arabic letters and at least 4 Latin letters after stripping
     * RPG Maker control codes and metadata lines).
     */
    fun isUntranslatedLatinEcho(source: String, translation: String): Boolean {
        val src = source.trim()
        val dst = translation.trim()
        if (src.isEmpty() || dst.isEmpty()) return false
        if (PlainTextParser.isMetadataTagLine(src)) return false
        if (src.length >= 3 && src.first() == '<' && src.last() == '>' && !src.contains('\n')) return false

        val srcWithoutCodes = EscapeCodeMasker.splitAroundControlCodes(src)
            .filterIsInstance<EscapeCodeMasker.Segment.Text>()
            .joinToString(" ") { it.value }
            .trim()
        if (LATIN_LETTER_REGEX.findAll(srcWithoutCodes).count() < 4) return false

        val dstWithoutCodes = EscapeCodeMasker.splitAroundControlCodes(dst)
            .filterIsInstance<EscapeCodeMasker.Segment.Text>()
            .joinToString(" ") { it.value }
            .trim()
        val dstArabicCount = ARABIC_LETTER_REGEX.findAll(dstWithoutCodes).count()
        val dstLatinCount = LATIN_LETTER_REGEX.findAll(dstWithoutCodes).count()
        return dstArabicCount == 0 && dstLatinCount >= 4
    }

    /**
     * Stricter check used before spending an extra AI API retry call: only triggers when
     * the returned text is still effectively identical to the source English line.
     */
    fun isExactUntranslatedLatinEcho(source: String, translation: String): Boolean {
        if (!isUntranslatedLatinEcho(source, translation)) return false
        val normSrc = LocalSentenceSplitter.normalizeKey(source).lowercase()
        val normDst = LocalSentenceSplitter.normalizeKey(translation).lowercase()
        return normSrc == normDst
    }

    /**
     * Returns true when an Arabic translation contains BOTH Arabic text and a significant
     * untranslated English sentence or line (e.g., Google Translate skipping one line or sentence
     * in a multi-line block while translating the rest), while ignoring proper nouns, character
     * names, and short acronyms like `Summeredge`, `Darkwood`, `The Fox`, `ESC`, `HP`, or `OK`.
     */
    fun hasPartialUntranslatedEnglish(source: String, translation: String): Boolean {
        val src = source.trim()
        val dst = translation.trim()
        if (src.isEmpty() || dst.isEmpty()) return false
        if (PlainTextParser.isMetadataTagLine(src)) return false
        if (src.length >= 3 && src.first() == '<' && src.last() == '>' && !src.contains('\n')) return false

        val srcWithoutCodes = stripControlCodes(src)
        if (LATIN_LETTER_REGEX.findAll(srcWithoutCodes).count() < 6) return false

        val dstLines = dst.replace("\r\n", "\n").replace("\r", "\n").split('\n')
        val isMultiLineBlock = dstLines.size > 1 || src.contains('\n')

        for (rawLine in dstLines) {
            val cleanLine = stripControlCodes(rawLine).trim()
            if (cleanLine.isEmpty()) continue
            val lineArabic = ARABIC_LETTER_REGEX.findAll(cleanLine).count()
            val lineLatin = LATIN_LETTER_REGEX.findAll(cleanLine).count()
            if (lineLatin < 6) continue

            // Rule A: Inside a multi-line block, an entire line remained pure untranslated English
            // (at least 2 words and 6 Latin letters, avoiding standalone character names/tags).
            if (isMultiLineBlock && lineArabic == 0) {
                val words = LATIN_WORD_REGEX.findAll(cleanLine).count()
                if (words >= 2) return true
            }

            // Rule B: Single or multi-line mixed Arabic + untranslated English sentence clause
            // (split by Arabic characters so proper nouns surrounded by Arabic are evaluated alone).
            if (lineArabic > 0) {
                val clauses = cleanLine.split(ARABIC_LETTER_REGEX)
                for (clause in clauses) {
                    val wordMatches = LATIN_WORD_REGEX.findAll(clause).map { it.value }.toList()
                    if (wordMatches.size < 3) continue
                    val clauseLatin = wordMatches.sumOf { it.count { ch -> ch in 'A'..'Z' || ch in 'a'..'z' } }
                    if (clauseLatin < 12) continue
                    val lowercaseStartWords = wordMatches.count { it.first().isLowerCase() }
                    val isAllUpperSentence = wordMatches.size >= 4 &&
                        wordMatches.all { w -> w.all { ch -> !ch.isLetter() || ch.isUpperCase() } }
                    val longClause = wordMatches.size >= 4 && clauseLatin >= 12 &&
                        (lowercaseStartWords >= 1 || isAllUpperSentence)
                    val dominantShortClause = wordMatches.size >= 3 && clauseLatin >= 15 &&
                        clauseLatin > lineArabic && (lowercaseStartWords >= 1 || isAllUpperSentence)
                    if (longClause || dominantShortClause) {
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Combined detector for Arabic targets: true if the translation is either a full
     * untranslated English echo or contains a partially untranslated English sentence/line.
     */
    fun hasArabicTranslationGap(source: String, translation: String): Boolean =
        isUntranslatedLatinEcho(source, translation) || hasPartialUntranslatedEnglish(source, translation)

    private fun stripControlCodes(text: String): String =
        EscapeCodeMasker.splitAroundControlCodes(text)
            .filterIsInstance<EscapeCodeMasker.Segment.Text>()
            .joinToString(" ") { it.value }

    /**
     * Predicate used by the explicit "Re-translate missing" action to detect English lines
     * that were missed, left blank, echoed back, or only partially translated (mixed Arabic +
     * untranslated English sentence/line) — including short 2–3 letter words like "Yes"/"Run" —
     * while still skipping technical tokens, metadata tags, control-code-only lines, and clean
     * Arabic translations containing proper nouns or acronyms.
     */
    fun isUntranslatedEnglishForRetry(source: String, translation: String): Boolean {
        val src = source.trim()
        if (src.isEmpty()) return false
        if (InternalTranslationFilter.shouldSkipInternally(src)) return false
        if (PlainTextParser.isMetadataTagLine(src)) return false
        if (src.length >= 3 && src.first() == '<' && src.last() == '>' && !src.contains('\n')) return false

        val dst = translation.trim()
        if (dst.isEmpty()) return true
        if (isUntranslatedLatinEcho(src, dst)) return true
        if (hasPartialUntranslatedEnglish(src, dst)) return true

        val srcWithoutCodes = stripControlCodes(src).trim()
        val dstWithoutCodes = stripControlCodes(dst).trim()
        val dstArabicCount = ARABIC_LETTER_REGEX.findAll(dstWithoutCodes).count()
        if (dstArabicCount > 0) return false
        val srcLatinCount = LATIN_LETTER_REGEX.findAll(srcWithoutCodes).count()
        val dstLatinCount = LATIN_LETTER_REGEX.findAll(dstWithoutCodes).count()
        return srcLatinCount >= 2 && dstLatinCount >= 2
    }

    private fun replaceInSegment(
        segment: String,
        combinedRegex: Regex,
        replacementByExact: Map<String, String>
    ): String {
        return combinedRegex.replace(segment) { match ->
            replacementByExact[match.value] ?: match.value
        }
    }

    /**
     * Builds a word-boundary regex safe for both Arabic and Latin text.
     * Prevents matching inside a larger Arabic word (e.g., matching "قال" inside "مقالة").
     */
    private fun buildBoundaryPattern(phrase: String): String {
        val wordChar = "[\\p{L}\\p{N}_\\u064B-\\u065F]"
        val escaped = Regex.escape(phrase)
        return "(?<!$wordChar)$escaped(?!$wordChar)"
    }
}
