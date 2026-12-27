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
