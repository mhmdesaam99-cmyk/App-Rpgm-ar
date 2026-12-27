package com.example.engine

/**
 * Splits long dialogue lines into natural sentences before sending them to ML Kit,
 * while strictly protecting RPG Maker control codes, decimals (3.5), ellipses (...),
 * and common English abbreviations (Mr., Dr., etc.).
 *
 * Also owns the canonical Translation Memory key normalization (strips outer whitespace
 * and invisible bidi/RTL marks while preserving letter casing).
 */
object LocalSentenceSplitter {

    const val DEFAULT_MAX_CHARS = 120

    data class SplitChunk(
        val index: Int,
        val text: String,
        val separatorAfter: String
    )

    data class SplitPlan(
        val original: String,
        val leadingWhitespace: String,
        val trailingWhitespace: String,
        val chunks: List<SplitChunk>,
        val wasSplit: Boolean
    )

    data class ReassembleResult(
        val text: String,
        val integrityOk: Boolean,
        val warning: String? = null
    )

    private val INVISIBLE_MARKS_REGEX = Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]")
    private val HORIZONTAL_SPACES_REGEX = Regex("[ \\t]+")

    private val KNOWN_ABBREVIATIONS = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "mt", "gen", "capt", "lt",
        "sgt", "col", "rev", "vs", "etc", "e.g", "i.e", "no", "lv", "lvl", "hp", "mp", "tp",
        "atk", "def", "str", "agi", "luk", "fig", "vol", "ch", "sec", "min", "max"
    )

    private val PROTECTED_SPAN_REGEX = Regex(
        EscapeCodeMasker.SEGMENT_CONTROL_CODE_PATTERN +
            "|https?://\\S+" +
            "|\\b\\w+\\.(?:png|jpe?g|ogg|m4a|wav|json|txt|js)\\b",
        RegexOption.IGNORE_CASE
    )

    /**
     * Normalizes a line into a stable Translation Memory lookup key.
     * Strips extra outer whitespace and invisible RTL/LTR bidi markers while
     * preserving letter casing so "Hello" and "hello" remain distinct when needed.
     */
    fun normalizeKey(text: String): String {
        val cleaned = INVISIBLE_MARKS_REGEX.replace(text, "")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        return cleaned.lines()
            .joinToString("\n") { line ->
                HORIZONTAL_SPACES_REGEX.replace(line.trim(), " ")
            }
            .trim()
    }

    /**
     * Splits [text] along natural sentence boundaries if its trimmed length exceeds [maxChars].
     * Returns a single-chunk plan ([SplitPlan.wasSplit] == false) for short lines or lines
     * without safe split boundaries.
     */
    fun splitIfLong(text: String, maxChars: Int = DEFAULT_MAX_CHARS): SplitPlan {
        val leadingWs = text.takeWhile { it.isWhitespace() }
        val trailingWs = text.takeLastWhile { it.isWhitespace() }
        val core = text.trim()

        if (core.isEmpty() || core.length <= maxChars || PlainTextParser.isMetadataTagLine(core)) {
            return SplitPlan(
                original = text,
                leadingWhitespace = leadingWs,
                trailingWhitespace = trailingWs,
                chunks = listOf(SplitChunk(index = 0, text = core, separatorAfter = "")),
                wasSplit = false
            )
        }

        val protectedRanges = computeProtectedRanges(core)
        val sentenceChunks = splitByBoundaries(core, protectedRanges, clauseMode = false)

        val finalChunks = if (sentenceChunks.size > 1) {
            val refined = mutableListOf<SplitChunk>()
            var idx = 0
            for (chunk in sentenceChunks) {
                if (chunk.text.length > maxChars) {
                    val subProtected = computeProtectedRanges(chunk.text)
                    val subChunks = splitByBoundaries(chunk.text, subProtected, clauseMode = true)
                    if (subChunks.size > 1) {
                        for (i in subChunks.indices) {
                            val sep = if (i == subChunks.lastIndex) chunk.separatorAfter else subChunks[i].separatorAfter
                            refined.add(SplitChunk(idx++, subChunks[i].text, sep))
                        }
                        continue
                    }
                }
                refined.add(chunk.copy(index = idx++))
            }
            refined
        } else {
            // Single long sentence: attempt safe clause splitting (, / ; / : / —)
            splitByBoundaries(core, protectedRanges, clauseMode = true)
        }

        if (finalChunks.size <= 1) {
            return SplitPlan(
                original = text,
                leadingWhitespace = leadingWs,
                trailingWhitespace = trailingWs,
                chunks = listOf(SplitChunk(index = 0, text = core, separatorAfter = "")),
                wasSplit = false
            )
        }

        return SplitPlan(
            original = text,
            leadingWhitespace = leadingWs,
            trailingWhitespace = trailingWs,
            chunks = finalChunks,
            wasSplit = true
        )
    }

    /**
     * Reassembles translated chunks using the exact original separators and checks
     * structural completeness (count match + no unexpectedly blanked chunk).
     */
    fun reassemble(translatedParts: List<String>, plan: SplitPlan): ReassembleResult {
        if (translatedParts.size != plan.chunks.size) {
            return ReassembleResult(
                text = plan.original,
                integrityOk = false,
                warning = "عدم تطابق عدد أجزاء الجملة المقسّمة (${translatedParts.size}/${plan.chunks.size})"
            )
        }

        val sb = StringBuilder(plan.leadingWhitespace.length + plan.trailingWhitespace.length + plan.original.length + 16)
        sb.append(plan.leadingWhitespace)
        for (i in plan.chunks.indices) {
            val chunk = plan.chunks[i]
            val part = translatedParts[i]
            if (part.isBlank() && chunk.text.any { it.isLetterOrDigit() }) {
                return ReassembleResult(
                    text = plan.original,
                    integrityOk = false,
                    warning = "فقدان جزء أثناء إعادة تجميع الجملة المقسّمة"
                )
            }
            sb.append(part.trim())
            sb.append(chunk.separatorAfter)
        }
        sb.append(plan.trailingWhitespace)
        return ReassembleResult(text = sb.toString(), integrityOk = true)
    }

    private fun computeProtectedRanges(text: String): List<IntRange> {
        return PROTECTED_SPAN_REGEX.findAll(text).map { it.range }.toList()
    }

    private fun isInsideProtected(index: Int, ranges: List<IntRange>): Boolean {
        for (r in ranges) {
            if (index in r) return true
            if (r.first > index) return false
        }
        return false
    }

    private fun splitByBoundaries(
        text: String,
        protectedRanges: List<IntRange>,
        clauseMode: Boolean
    ): List<SplitChunk> {
        val result = mutableListOf<SplitChunk>()
        var start = 0
        var i = 0
        val len = text.length

        while (i < len) {
            val ch = text[i]
            if (isInsideProtected(i, protectedRanges)) {
                i++
                continue
            }

            val isBoundary = if (!clauseMode) {
                isSentenceEnd(text, i)
            } else {
                isClauseEnd(text, i)
            }

            if (isBoundary) {
                // Consume consecutive sentence terminators (e.g., "...","?!", "!!")
                var endPunct = i
                while (endPunct + 1 < len &&
                    !isInsideProtected(endPunct + 1, protectedRanges) &&
                    text[endPunct + 1] in charArrayOf('.', '!', '?', '…', '؟', '"', '\'', '”', '’', ')')
                ) {
                    endPunct++
                }

                val wsStart = endPunct + 1
                var wsEnd = wsStart
                while (wsEnd < len && text[wsEnd].isWhitespace()) {
                    wsEnd++
                }

                // Only split when followed by whitespace and remaining text exists
                if (wsEnd > wsStart && wsEnd < len) {
                    val partText = text.substring(start, wsStart).trim()
                    val separator = text.substring(wsStart, wsEnd)
                    if (partText.isNotEmpty()) {
                        result.add(SplitChunk(result.size, partText, separator))
                        start = wsEnd
                        i = wsEnd
                        continue
                    }
                }
                i = endPunct + 1
                continue
            }
            i++
        }

        if (start < len) {
            val tail = text.substring(start).trim()
            if (tail.isNotEmpty()) {
                result.add(SplitChunk(result.size, tail, ""))
            }
        }

        return result
    }

    private fun isSentenceEnd(text: String, index: Int): Boolean {
        val ch = text[index]
        if (ch == '!' || ch == '?' || ch == '…' || ch == '؟') return true
        if (ch != '.') return false

        // Keep decimals intact (e.g., 3.5)
        val prev = if (index > 0) text[index - 1] else null
        val next = if (index + 1 < text.length) text[index + 1] else null
        if (prev?.isDigit() == true && next?.isDigit() == true) return false

        // Keep ellipsis together until the end of the dot run
        if (next == '.') return false

        // Ignore known abbreviations immediately preceding '.'
        if (prev != null && prev.isLetter()) {
            var wordStart = index - 1
            while (wordStart > 0 && (text[wordStart - 1].isLetter() || text[wordStart - 1] == '.')) {
                wordStart--
            }
            val token = text.substring(wordStart, index).lowercase()
            if (token in KNOWN_ABBREVIATIONS) return false
            // Single capital initial (e.g., "J. Smith")
            if (token.length == 1 && text[wordStart].isUpperCase()) return false
        }

        // Only treat '.' as boundary when followed by whitespace or quote+whitespace
        return next == null || next.isWhitespace() || next in charArrayOf('"', '\'', '”', '’', ')')
    }

    private fun isClauseEnd(text: String, index: Int): Boolean {
        val ch = text[index]
        val prev = if (index > 0) text[index - 1] else null
        val next = if (index + 1 < text.length) text[index + 1] else null

        // Do not split thousands separators like 1,000 or time like 12:30
        if ((ch == ',' || ch == ':') && prev?.isDigit() == true && next?.isDigit() == true) {
            return false
        }
        return when (ch) {
            ';', '—', '–' -> next?.isWhitespace() == true
            ',', ':' -> next?.isWhitespace() == true && (index >= 24)
            else -> false
        }
    }
}
