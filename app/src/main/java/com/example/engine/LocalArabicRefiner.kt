package com.example.engine

/**
 * Dialogue-safe Arabic post-refiner for the independent local translator.
 *
 * When [localizePunctuation] is enabled, converts ASCII `,` `?` `;` to Arabic `،` `؟` `؛`
 * strictly inside natural dialogue text—never inside RPG Maker control codes, metadata tags,
 * URLs, file paths, or numbers like `1,000`.
 */
object LocalArabicRefiner {

    private val PROTECTED_REGEX = Regex(
        EscapeCodeMasker.SEGMENT_CONTROL_CODE_PATTERN +
            "|https?://\\S+" +
            "|\\b(?:[a-zA-Z0-9_-]+/)+[a-zA-Z0-9_.-]+\\b" +
            "|\\b[a-zA-Z0-9_-]+\\.(?:png|jpe?g|ogg|m4a|wav|json|txt|js)\\b" +
            "|\\d[\\d,.:]*\\d" +
            "|\\?{2,}",
        RegexOption.IGNORE_CASE
    )

    private val ARABIC_LETTER_REGEX = Regex("[\\u0600-\\u06FF]")
    private val DOUBLE_DOT_REGEX = Regex("(?<!\\.)\\.\\.(?!\\.)")
    private val SPACE_BEFORE_PUNCT_REGEX = Regex("[ \\t]+([،؟؛!.:,])")
    private val MULTI_HSPACE_REGEX = Regex("[ \\t]{2,}")
    private val CONTROL_CODE_STRIP_REGEX = Regex(EscapeCodeMasker.SEGMENT_CONTROL_CODE_PATTERN, RegexOption.IGNORE_CASE)
    private val PUNCT_INSIDE_PAREN_REGEX = Regex("\\(\\s*[^()\\n]+[.,،؛]\\s*\\)")
    private val BROKEN_GLYPH_CHARS = charArrayOf('\u25A2', '\uFFFD')
    private val MISSPELLED_ALIF_MAQSURA_REGEX = Regex(
        "(?:^|[^\\u0621-\\u064A\\u0671])(الي|إلي|والي|وإلي|فالي|فإلي|حتي|وحتي|فحتي|متي|ومتي|احدي|إحدي|واحدي|وإحدي|اخري|أخري|واخري|وأخري|صغري|كبري|عظمي|مستشفي|مصطفي|منتهي|مبتغي|اعلي|أعلي|ادني|أدني|ذكري)(?=$|[^\\u0621-\\u064A\\u0671])"
    )
    private val NUMBER_COUNTER_REGEX = Regex(
        "(?<![A-Za-z0-9_])[+-]?\\d+(?:[.,،]\\d+)?(?:\\s*/\\s*\\d+(?:[.,،]\\d+)?)?(?![A-Za-z0-9_])"
    )

    enum class QualityWarningType {
        UNBALANCED_BRACKETS,
        PUNCTUATION_INSIDE_PAREN,
        ALIF_MAQSURA_OR_GLYPH,
        NUMBER_COUNTER_MISMATCH
    }

    data class QualityWarning(
        val type: QualityWarningType,
        val message: String
    )

    /**
     * Runs lightweight Arabic quality checks comparing [source] and [translated].
     * Returns mild review warnings without blocking user edits or touching valid `؟` / `?`.
     */
    fun inspectQuality(source: String, translated: String): List<QualityWarning> {
        if (translated.isBlank()) return emptyList()

        val warnings = mutableListOf<QualityWarning>()

        // 1. Broken replacement glyphs (▢ or U+FFFD) — always check, never touching valid Arabic ؟ or ASCII ?
        val foundBrokenGlyphs = BROKEN_GLYPH_CHARS.filter { it in translated }
        if (foundBrokenGlyphs.isNotEmpty()) {
            warnings.add(
                QualityWarning(
                    type = QualityWarningType.ALIF_MAQSURA_OR_GLYPH,
                    message = "وُجدت محارف مكسورة أو مستبدلة (${foundBrokenGlyphs.joinToString(" ")}) يُرجى مراجعتها."
                )
            )
        }

        val isUnchanged = source.trim() == translated.trim()
        if (isUnchanged) {
            return warnings
        }

        val srcNoCodes = stripControlCodes(source)
        val dstNoCodes = stripControlCodes(translated)

        // 2. Balanced brackets check (only flag types that were balanced in source and became unbalanced)
        val brokenBrackets = mutableListOf<String>()
        for ((open, close, label) in listOf(
            Triple('(', ')', "()"),
            Triple('[', ']', "[]"),
            Triple('{', '}', "{}")
        )) {
            if (isPairBalanced(srcNoCodes, open, close) && !isPairBalanced(dstNoCodes, open, close)) {
                brokenBrackets.add(label)
            }
        }
        if (brokenBrackets.isNotEmpty()) {
            warnings.add(
                QualityWarning(
                    type = QualityWarningType.UNBALANCED_BRACKETS,
                    message = "أقواس غير متوازنة في الترجمة (${brokenBrackets.joinToString(" ")}) لم تكن مكسورة في الأصل."
                )
            )
        }

        // 3. Punctuation mistakenly moved inside closing parenthesis, e.g. "(5 / 5.)" instead of "(5 / 5)."
        val srcParenPunct = PUNCT_INSIDE_PAREN_REGEX.findAll(srcNoCodes).map { it.value.trim() }.toSet()
        val dstBadParen = PUNCT_INSIDE_PAREN_REGEX.findAll(dstNoCodes)
            .map { it.value.trim() }
            .firstOrNull { it !in srcParenPunct }
        if (dstBadParen != null) {
            warnings.add(
                QualityWarning(
                    type = QualityWarningType.PUNCTUATION_INSIDE_PAREN,
                    message = "يبدو أن علامة ترقيم دخلت داخل القوس خطأً: $dstBadParen"
                )
            )
        }

        // 4. Common Arabic words misspelled with ي instead of ى (alif maqsura)
        if (ARABIC_LETTER_REGEX.containsMatchIn(dstNoCodes)) {
            val badWords = MISSPELLED_ALIF_MAQSURA_REGEX.findAll(dstNoCodes)
                .map { it.groupValues[1] }
                .distinct()
                .take(4)
                .toList()
            if (badWords.isNotEmpty()) {
                warnings.add(
                    QualityWarning(
                        type = QualityWarningType.ALIF_MAQSURA_OR_GLYPH,
                        message = "كلمات قد تحتاج ألفاً مقصورة (ى) بدل الياء: ${badWords.joinToString("، ")}"
                    )
                )
            }
        }

        // 5. Standalone numbers and counters integrity (ratios like 5/5, signed counters like +1, values like 30)
        val hasMidnightRule = srcNoCodes.contains("24:00") && dstNoCodes.contains("منتصف الليل")
        val srcTokens = extractNormalizedCounters(srcNoCodes)
            .filterNot { hasMidnightRule && (it == "24" || it == "00") }
        if (srcTokens.isNotEmpty()) {
            val dstNormalized = normalizeDigits(dstNoCodes)
            val dstTokens = extractNormalizedCounters(dstNoCodes).toMutableList()
            val missing = mutableListOf<String>()
            for (token in srcTokens) {
                val exactIdx = dstTokens.indexOf(token)
                if (exactIdx >= 0) {
                    dstTokens.removeAt(exactIdx)
                    continue
                }
                val compactToken = token.replace(",", "")
                val altIdx = dstTokens.indexOfFirst { it.replace(",", "") == compactToken }
                if (altIdx >= 0) {
                    dstTokens.removeAt(altIdx)
                    continue
                }
                // Check raw normalized presence as a fallback for attached counters (e.g. Arabic prefix)
                if (!dstNormalized.replace(" ", "").contains(compactToken.replace(" ", ""))) {
                    missing.add(token)
                }
            }
            val uniqueMissing = missing.distinct().take(4)
            if (uniqueMissing.isNotEmpty()) {
                warnings.add(
                    QualityWarning(
                        type = QualityWarningType.NUMBER_COUNTER_MISMATCH,
                        message = "أرقام أو عدادات من الأصل مفقودة أو تغيّرت قيمتها: ${uniqueMissing.joinToString("، ")}"
                    )
                )
            }
        }

        return warnings
    }

    private fun stripControlCodes(text: String): String =
        CONTROL_CODE_STRIP_REGEX.replace(text, " ")

    private fun isPairBalanced(text: String, open: Char, close: Char): Boolean {
        var depth = 0
        for (ch in text) {
            when (ch) {
                open -> depth++
                close -> {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return depth == 0
    }

    private fun normalizeDigits(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                in '\u0660'..'\u0669' -> sb.append('0' + (ch - '\u0660'))
                in '\u06F0'..'\u06F9' -> sb.append('0' + (ch - '\u06F0'))
                '،' -> sb.append(',')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun extractNormalizedCounters(text: String): List<String> {
        val normalized = normalizeDigits(text)
        return NUMBER_COUNTER_REGEX.findAll(normalized)
            .map { match ->
                match.value.replace(Regex("\\s*/\\s*"), "/")
            }
            .toList()
    }

    /**
     * Refines Arabic dialogue output without touching metadata tags, escape codes, URLs, paths,
     * or numeric formatting.
     */
    fun refine(text: String, localizePunctuation: Boolean): String {
        if (text.isBlank() || PlainTextParser.isMetadataTagLine(text.trim())) {
            return text
        }

        val leadingWs = text.takeWhile { it.isWhitespace() }
        val trailingWs = text.takeLastWhile { it.isWhitespace() }
        val core = text.trim()
        if (core.isEmpty()) return text

        val hasArabic = ARABIC_LETTER_REGEX.containsMatchIn(core)

        val sb = StringBuilder(core.length + 8)
        var cursor = 0
        for (match in PROTECTED_REGEX.findAll(core)) {
            if (match.range.first > cursor) {
                val dialoguePart = core.substring(cursor, match.range.first)
                sb.append(
                    refineDialogueSegment(
                        segment = dialoguePart,
                        localizePunctuation = localizePunctuation && hasArabic,
                        isAtEndOfText = false,
                        nextChar = core.getOrNull(match.range.first)
                    )
                )
            }
            sb.append(match.value)
            cursor = match.range.last + 1
        }
        if (cursor < core.length) {
            val tail = core.substring(cursor)
            sb.append(
                refineDialogueSegment(
                    segment = tail,
                    localizePunctuation = localizePunctuation && hasArabic,
                    isAtEndOfText = true,
                    nextChar = null
                )
            )
        }

        val refined = sb.toString()
            .replace(DOUBLE_DOT_REGEX, "...")
            .lines()
            .joinToString("\n") { line ->
                val lead = line.takeWhile { it == ' ' || it == '\t' }
                val trail = line.takeLastWhile { it == ' ' || it == '\t' }
                val mid = line.trim(' ', '\t')
                if (mid.isEmpty()) {
                    line
                } else {
                    val spaced = SPACE_BEFORE_PUNCT_REGEX.replace(mid, "$1")
                    lead + MULTI_HSPACE_REGEX.replace(spaced, " ") + trail
                }
            }

        return "$leadingWs$refined$trailingWs"
    }

    private fun refineDialogueSegment(
        segment: String,
        localizePunctuation: Boolean,
        isAtEndOfText: Boolean,
        nextChar: Char?
    ): String {
        if (!localizePunctuation || segment.isEmpty()) return segment

        val out = StringBuilder(segment.length)
        for (i in segment.indices) {
            val ch = segment[i]
            val prev = if (i > 0) segment[i - 1] else null
            val next = if (i + 1 < segment.length) segment[i + 1] else nextChar

            when (ch) {
                ',' -> {
                    val isNumberComma = prev?.isDigit() == true && next?.isDigit() == true
                    out.append(if (isNumberComma) ',' else '،')
                }
                ';' -> out.append('؛')
                '?' -> {
                    // Convert '?' only at sentence/clause boundary or end of dialogue—never inside URLs/expressions
                    val atBoundary = next == null ||
                        next.isWhitespace() ||
                        next in charArrayOf('"', '\'', '”', '’', ')', ']', '!', '.', '؟', '…', '\\') ||
                        (isAtEndOfText && i == segment.lastIndex)
                    val afterExpressionToken = prev != null && prev in charArrayOf('=', '&', '<', '>', '{', '(')
                    out.append(if (atBoundary && !afterExpressionToken) '؟' else '?')
                }
                else -> out.append(ch)
            }
        }
        return out.toString()
    }
}
