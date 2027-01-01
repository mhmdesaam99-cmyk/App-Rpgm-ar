package com.example.engine

import com.example.data.GlossaryEntry

/**
 * Reversibly masks RPG Maker MV/MZ escape codes, name-box tags, printf placeholders,
 * and optional user glossary terms before sending text to non-AI machine translators
 * (Google Translate, Bing, MyMemory, Lingva) so control sequences and custom dictionary
 * terms are never literally mistranslated or corrupted.
 */
object EscapeCodeMasker {

    data class MaskedText(
        val text: String,
        val tokens: List<String>,
        val fixedPrefix: String = "",
        val fixedSuffix: String = "",
        val paddedBefore: List<Boolean> = emptyList(),
        val paddedAfter: List<Boolean> = emptyList()
    )

    data class SplitText(
        val prefix: String,
        val body: String,
        val suffix: String
    ) {
        val hasProtectedEdges: Boolean get() = prefix.isNotEmpty() || suffix.isNotEmpty()
    }

    sealed interface Segment {
        data class Text(val value: String) : Segment
        data class Code(val value: String) : Segment
    }

    data class SafeUnmaskResult(
        val text: String,
        val allRestored: Boolean,
        val hasLeftovers: Boolean
    ) {
        val isClean: Boolean get() = allRestored && !hasLeftovers
    }

    // Strict 7-priority descending order matching real RPG Maker MV/MZ game scans:
    // 1. Speaker name tags (including nested \n<\n[50]> and mixed \n<Queen \n[122]>)
    // 2. Bracket codes (\ii[45], \ia[20], \iw[5], \is[11], \nt[15], \n[1], \c[18], \v[14], \i[250], \m[2], etc.)
    // 3. Font style toggles that may glue directly onto words (\fiyou've, \figift\fr, \BST)
    // 4. Standalone \c and \v resets (no bracket or following letter)
    // 5. Single control chars (\{, \}, \., \|, \!, \>, \<, \^, \$, \*, \\) and \G
    // 6. System/battle % placeholders (%1, %2, %3, %10)
    // 7. Literal \n line breaks (even when glued to words like \nShe, \nState, \nher)
    internal const val SEGMENT_CONTROL_CODE_PATTERN =
        """\\[nN][dDtT]?<(?:\\[nN]\[\d+]|[^>])*>|\\[A-Za-z_]+<[^>]*>""" +
            """|\\[A-Za-z_]+\[(?:\\[A-Za-z_]+\[[^\]]*]|[^\[\]])*]""" +
            """|\\(?i:ii|ia|iw|is|nt|[nNcCvViImM])\[\d+]|\\[A-Za-z_]+\[[^\]]*]""" +
            """|\\(?i:fi|fb|fr|BST)|\\(?:fn|fs|auto|nw|nc)(?![a-zA-Z])""" +
            """|\\[cCvV](?!\[|[A-Za-z])""" +
            """|\\(?:[{}.|!><^$*#\\]|G(?![A-Za-z]))""" +
            """|%\d+|%[a-zA-Z]""" +
            """|\\n(?![dDtT]?<|\[\d+])"""

    private val CONTROL_CODE_REGEX = Regex(SEGMENT_CONTROL_CODE_PATTERN)
    // Match Arabic letters only (exclude punctuation like ، ؛ ؟ so we never emit "\n[68] ،")
    private val ACTOR_VAR_BEFORE_ARABIC_REGEX = Regex("""(\\[nN]\[\d+])([\u0621-\u064A\u0671-\u06D3])""")

    /**
     * Inserts a single space when `\n[x]` or `\N[x]` is immediately followed by an Arabic letter
     * (e.g. `\n[68]قبل` -> `\n[68] قبل`). Leaves `\n<\n[68]>`, English text, and punctuation intact.
     */
    fun ensureSpaceAfterActorVarBeforeArabic(text: String): String {
        if (text.isEmpty() || !text.contains(']')) return text
        return ACTOR_VAR_BEFORE_ARABIC_REGEX.replace(text, "$1 $2")
    }

    // Tolerates whitespace/casing artifacts that non-AI translators occasionally inject
    private val RESTORE_TOKEN_REGEX = Regex("""@\s*@\s*(\d+)\s*@\s*@""")

    // Alphanumeric sentinel used for ML Kit / Free MT (avoids '@' punctuation splitting/garbling)
    private val SAFE_TOKEN_REGEX = Regex("""q\s*x\s*(\d+)\s*x\s*q""", RegexOption.IGNORE_CASE)
    // Bracket sentinel used for Cloud AI (Gemini / OpenAI) per legacy spec
    private val BRACKET_C_TOKEN_REGEX = Regex("""\[\[\s*C(\d+)\s*]]""", RegexOption.IGNORE_CASE)
    // Flexible numeric bracket sentinel ([[0]], [[ 0 ]], [ [ 0 ] ]) for SaveEditOnline-style Hide Tags
    private val BRACKET_NUM_TOKEN_REGEX = Regex("""\[\s*\[\s*(\d+)\s*]\s*]""")
    private val LEFTOVER_TOKEN_REGEX = Regex(
        """(?:\[\s*\[\s*C?\d+\s*]\s*]|q\s*x\s*\d+\s*x\s*q|@\s*@\s*\d+\s*@\s*@|\bqx\d+\b|\b\d+xq\b)""",
        RegexOption.IGNORE_CASE
    )

    fun hasControlCodes(input: String): Boolean =
        input.isNotEmpty() && CONTROL_CODE_REGEX.containsMatchIn(input)

    /**
     * Splits text into alternating plain-text and verbatim RPG Maker control-code segments
     * so lines can be translated segment-by-segment with zero placeholders when needed.
     */
    fun splitAroundControlCodes(
        input: String,
        controlCodeRegex: Regex = CONTROL_CODE_REGEX
    ): List<Segment> {
        if (input.isEmpty()) return emptyList()
        val segments = mutableListOf<Segment>()
        var cursor = 0
        for (match in controlCodeRegex.findAll(input)) {
            if (match.range.first > cursor) {
                segments.add(Segment.Text(input.substring(cursor, match.range.first)))
            }
            segments.add(Segment.Code(match.value))
            cursor = match.range.last + 1
        }
        if (cursor < input.length) {
            segments.add(Segment.Text(input.substring(cursor)))
        }
        return segments
    }

    fun mask(input: String): MaskedText {
        if (input.isEmpty()) return MaskedText(input, emptyList())
        val tokens = mutableListOf<String>()
        val masked = CONTROL_CODE_REGEX.replace(input) { match ->
            val index = tokens.size
            tokens.add(match.value)
            "@@${index}@@"
        }
        return MaskedText(masked, tokens)
    }

    /**
     * Masks RPG Maker escape codes first, then substitutes matching custom glossary terms
     * (longest-first, case-insensitive, whole-word safe on ASCII/Latin edges) with
     * protected tokens that unmask directly to the user's preferred translation.
     */
    fun maskWithGlossary(input: String, glossary: List<GlossaryEntry>): MaskedText =
        maskInternal(input, glossary, tokenFormat = { "@@${it}@@" }, existingTokenBranch = """@@\d+@@""", isExistingToken = { it.startsWith("@@") && it.endsWith("@@") })

    /**
     * Variant for on-device neural translators (ML Kit) using alphanumeric sentinels (`QX0XQ`)
     * that are less prone to punctuation splitting than `@@0@@`.
     */
    fun maskWithSafeTokens(input: String, glossary: List<GlossaryEntry>): MaskedText =
        maskInternal(
            input = input,
            glossary = glossary,
            tokenFormat = { "QX${it}XQ" },
            existingTokenBranch = """QX\d+XQ""",
            isExistingToken = { it.length >= 5 && it.startsWith("QX", ignoreCase = true) && it.endsWith("XQ", ignoreCase = true) }
        )

    private fun maskInternal(
        input: String,
        glossary: List<GlossaryEntry>,
        tokenFormat: (Int) -> String,
        existingTokenBranch: String,
        isExistingToken: (String) -> Boolean
    ): MaskedText {
        if (input.isEmpty()) return MaskedText(input, emptyList())

        val tokens = mutableListOf<String>()
        var current = CONTROL_CODE_REGEX.replace(input) { match ->
            val index = tokens.size
            tokens.add(match.value)
            tokenFormat(index)
        }

        if (glossary.isEmpty()) return MaskedText(current, tokens)

        val usableTerms = glossary
            .mapNotNull { entry ->
                val term = entry.originalName.ifBlank { entry.key }.trim()
                val replacement = GlossaryTxtParser.sanitizeTargetTerm(entry.arabicName)
                if (term.isEmpty() || replacement.isEmpty()) return@mapNotNull null
                // Do not treat RPG Maker escape codes (e.g. \n[3]) as plain-word replacements
                if (term.startsWith("\\")) return@mapNotNull null
                if (term.length < 2 && term.all { it.code < 128 }) return@mapNotNull null
                term to replacement
            }
            .distinctBy { it.first.lowercase() }
            .sortedByDescending { it.first.length }

        if (usableTerms.isEmpty()) return MaskedText(current, tokens)

        // Single-pass combined regex avoids replacing inside previously inserted tokens
        val lookup = usableTerms.associate { it.first.lowercase() to it.second }
        val patternParts = buildList {
            add(existingTokenBranch)
            for ((term, _) in usableTerms) {
                val escaped = Regex.escape(term)
                val prefix = if (isWordChar(term.first())) """(?<![a-zA-Z0-9_])""" else ""
                val suffix = if (isWordChar(term.last())) """(?![a-zA-Z0-9_])""" else ""
                add("$prefix$escaped$suffix")
            }
        }
        val combinedRegex = Regex(patternParts.joinToString("|"), RegexOption.IGNORE_CASE)

        current = combinedRegex.replace(current) { match ->
            val value = match.value
            if (isExistingToken(value)) {
                value
            } else {
                val target = lookup[value.lowercase()] ?: return@replace value
                val idx = tokens.size
                tokens.add(target)
                tokenFormat(idx)
            }
        }

        return MaskedText(current, tokens)
    }

    private fun isWordChar(ch: Char): Boolean =
        ch.isLetterOrDigit() && ch.code < 128 || ch == '_'

    fun unmask(translated: String, tokens: List<String>): String {
        if (tokens.isEmpty() || translated.isEmpty()) return translated
        val restored = RESTORE_TOKEN_REGEX.replace(translated) { match ->
            val idx = match.groupValues[1].toIntOrNull()
            if (idx != null && idx in tokens.indices) {
                tokens[idx]
            } else {
                match.value
            }
        }
        return ensureSpaceAfterActorVarBeforeArabic(restored)
    }

    /**
     * Restores `QXnXQ` safe tokens and verifies that every expected index was restored
     * and zero corrupted placeholder fragments remain.
     */
    fun unmaskSafeTokensChecked(translated: String, tokens: List<String>): SafeUnmaskResult {
        if (tokens.isEmpty()) {
            return SafeUnmaskResult(
                text = translated,
                allRestored = true,
                hasLeftovers = hasUnrestoredSafeTokens(translated)
            )
        }
        if (translated.isEmpty()) {
            return SafeUnmaskResult(text = "", allRestored = false, hasLeftovers = false)
        }

        val restoredIndices = mutableSetOf<Int>()
        val restored = SAFE_TOKEN_REGEX.replace(translated) { match ->
            val idx = match.groupValues[1].toIntOrNull()
            if (idx != null && idx in tokens.indices) {
                restoredIndices.add(idx)
                tokens[idx]
            } else {
                match.value
            }
        }
        val allRestored = restoredIndices.size == tokens.size
        val hasLeftovers = hasUnrestoredSafeTokens(restored)
        return SafeUnmaskResult(
            text = ensureSpaceAfterActorVarBeforeArabic(restored),
            allRestored = allRestored,
            hasLeftovers = hasLeftovers
        )
    }

    fun hasUnrestoredSafeTokens(text: String): Boolean =
        text.isNotEmpty() && LEFTOVER_TOKEN_REGEX.containsMatchIn(text)

    fun verifyAllTokensRestored(orig: String, restored: String): Boolean =
        InternalTranslationFilter.verifyAllTokensRestored(orig, restored)

    /**
     * Masks ONLY the RPG Maker tag categories enabled in [filter] using [filter.inlinePattern].
     */
    fun maskWithFilter(
        input: String,
        filter: com.example.data.ExtractionFilterConfig
    ): MaskedText = maskWithFilterAndGlossary(input, filter, emptyList())

    /**
     * Single-pass, collision-free masking combining [filter]'s selected RPG Maker tag categories
     * and optional user [glossary] terms using [filter.inlinePattern].
     *
     * Key protections:
     * 1. Pure leading/trailing active-tag runs (e.g. `\n<\n[1]>\c[1]` or trailing `\|`) are
     *    held aside in [MaskedText.fixedPrefix] / [MaskedText.fixedSuffix] and never sent to the
     *    translator at all.
     * 2. Mid-sentence tokens immediately adjacent to words, apostrophes, or other tokens get a
     *    temporary padding space (tracked in [MaskedText.paddedBefore] / [MaskedText.paddedAfter])
     *    so translators never see garbled words like `QX0XQI'm` or `QX0XQQX1XQ`.
     *    Those synthetic spaces are removed verbatim during [unmaskWithFilter].
     */
    /**
     * Splits text into three clean parts matching `translate.saveeditonline.com` "Hide tags":
     * - [SplitText.prefix]: consecutive leading whitespace + `Notify: `, speaker tags (`\n<...>`,
     *   `\nd<...>`, `\nt<...>` including nested `\n[x]`), bracket codes, `\fi`/`\fb`/`\fr`/`\BST`,
     *   standalone `\c`/`\v`, single control symbols (`\{`, `\}`, `\.`, `\|`, `\!`, `\*`, `\G`, etc.),
     *   and trailing whitespace right after the last leading tag.
     * - [SplitText.suffix]: consecutive trailing RPG Maker control codes, trailing literal `\n`,
     *   and trailing whitespace (scanned right-to-left to avoid catastrophic regex backtracking).
     * - [SplitText.body]: clean middle text sent to the translator.
     */
    fun splitPrefixSuffix(
        input: String,
        filter: com.example.data.ExtractionFilterConfig = ALL_TAGS_SPLIT_FILTER
    ): SplitText {
        if (input.isEmpty() || !filter.hideTags) return SplitText("", input, "")

        val activePrefixRegex = buildPrefixTokenRegex(filter)
        var start = 0
        var matchedAnyPrefixTag = false
        if (activePrefixRegex != null) {
            while (start < input.length) {
                var wsEnd = start
                while (wsEnd < input.length && input[wsEnd].isWhitespace()) wsEnd++
                val m = activePrefixRegex.matchAt(input, wsEnd) ?: break
                start = m.range.last + 1
                matchedAnyPrefixTag = true
            }
            if (matchedAnyPrefixTag) {
                while (start < input.length && (input[start] == ' ' || input[start] == '\t')) {
                    start++
                }
            }
        }
        val fixedPrefix = input.substring(0, start)

        val suffixTokenRegex = buildSuffixTokenRegex(filter)
        var end = input.length
        while (end > start) {
            val ch = input[end - 1]
            if (ch.isWhitespace()) {
                end--
                continue
            }
            // Always hold trailing literal "\n" escapes (e.g. "\*House \n[68]\n") in suffix
            if (end - start >= 2 && input[end - 2] == '\\' && input[end - 1] == 'n') {
                end -= 2
                continue
            }
            val matchedStart = findTrailingTagStart(input, start, end, suffixTokenRegex)
            if (matchedStart != null) {
                end = matchedStart
            } else {
                break
            }
        }
        val fixedSuffix = input.substring(end)
        val body = input.substring(start, end)
        return SplitText(prefix = fixedPrefix, body = body, suffix = fixedSuffix)
    }

    private fun findTrailingTagStart(
        input: String,
        minStart: Int,
        end: Int,
        suffixRegex: Regex?
    ): Int? {
        if (suffixRegex == null || end <= minStart) return null
        // Bound the right-hand scan window so huge dialogue lines remain O(1).
        val windowStart = (end - 48).coerceAtLeast(minStart)
        val window = input.substring(windowStart, end)
        val lastMatch = suffixRegex.findAll(window).lastOrNull { it.range.last + 1 == window.length }
            ?: return null
        val candidateStart = windowStart + lastMatch.range.first
        // Guard against matching "\n" inside "\n[68]" or "\c" inside "\c[1]" or escaped backslashes
        val value = lastMatch.value
        if (value.equals("\\n", ignoreCase = true) && candidateStart > minStart && input[candidateStart - 1] == '\\') {
            return null
        }
        return candidateStart
    }

    private fun buildPrefixTokenRegex(filter: com.example.data.ExtractionFilterConfig): Regex? {
        val branches = buildList {
            if (filter.hidePluginAndPlaceholders) {
                add("""(?i:Notify:)\s*""")
            }
            if (filter.hideSpeakerTags) {
                add("""\\[nN][dDtT]?<(?:\\[nN]\[\d+]|[^>])*>""")
                add("""\\[A-Za-z_]+<[^>]*>""")
            }
            if (filter.hideNamesAndVars) {
                add("""\\[nNvVpP]\[(?:\\[nNvVpPcCiI]\[\d+]|[^\[\]])*]""")
                add("""\\[nNvVpP]\[\d+]""")
            }
            if (filter.hideColorsAndStyles) {
                val alt = listOf("ii", "ia", "iw", "is", "nt", "nf", "[cCiImM]").joinToString("|")
                add("""\\(?i:$alt)\[(?:\\[A-Za-z_]+\[[^\]]*]|[^\[\]])*]""")
                add("""\\(?i:$alt)\[\d+]""")
            }
            if (filter.hidePluginAndPlaceholders) {
                add("""\\(?!(?:[nNvVpPcCiI]|(?i:ii|ia|iw|is|m|nt|nf))\[)[a-zA-Z_]+\[(?:\\[A-Za-z_]+\[[^\]]*]|[^\[\]])*]""")
            }
            if (filter.hideColorsAndStyles) {
                add("""\\(?i:fi|fb|fr)""")
                add("""\\(?:fn|fs)(?![a-zA-Z])""")
                add("""\\[cC](?!\[|[A-Za-z])""")
                add("""\\[{}]""")
            }
            if (filter.hidePluginAndPlaceholders) {
                add("""\\(?i:BST)(?!\[)""")
            }
            if (filter.hideFlowAndWait) {
                add("""\\(?:auto|nw|nc)(?![a-zA-Z])""")
                add("""\\[vV](?!\[|[A-Za-z])""")
                add("""\\[.!|><^$*#\\]""")
            }
            if (filter.hideNamesAndVars) {
                add("""\\[gG](?![a-zA-Z])""")
            }
            if (filter.hideNewlineEscapes) {
                add("""\\n(?![dDtT]?<|\[\d+])""")
            }
        }
        if (branches.isEmpty()) return null
        return Regex(branches.joinToString("|"))
    }

    private fun buildSuffixTokenRegex(filter: com.example.data.ExtractionFilterConfig): Regex? {
        val branches = buildList {
            if (filter.hideNamesAndVars) {
                add("""\\[nNvVpP]\[(?:\\[nNvVpPcCiI]\[\d+]|[^\[\]])*]""")
                add("""\\[nNvVpP]\[\d+]""")
            }
            if (filter.hideColorsAndStyles) {
                val alt = listOf("ii", "ia", "iw", "is", "nt", "nf", "[cCiImM]").joinToString("|")
                add("""\\(?i:$alt)\[(?:\\[A-Za-z_]+\[[^\]]*]|[^\[\]])*]""")
                add("""\\(?i:$alt)\[\d+]""")
            }
            if (filter.hidePluginAndPlaceholders) {
                add("""\\(?!(?:[nNvVpPcCiI]|(?i:ii|ia|iw|is|m|nt|nf))\[)[a-zA-Z_]+\[(?:\\[A-Za-z_]+\[[^\]]*]|[^\[\]])*]""")
                add("""\\(?i:BST)(?!\[)""")
            }
            if (filter.hideColorsAndStyles) {
                add("""\\(?i:fi|fb|fr)""")
                add("""\\(?:fn|fs)(?![a-zA-Z])""")
                add("""\\[cC](?!\[|[A-Za-z])""")
                add("""\\[{}]""")
            }
            if (filter.hideFlowAndWait) {
                add("""\\(?:auto|nw|nc)(?![a-zA-Z])""")
                add("""\\[vV](?!\[|[A-Za-z])""")
                add("""\\[.!|><^$*#\\]""")
            }
            if (filter.hideNamesAndVars) {
                add("""\\[gG](?![a-zA-Z])""")
            }
        }
        if (branches.isEmpty()) return null
        return Regex(branches.joinToString("|"))
    }

    private val ALL_TAGS_SPLIT_FILTER = com.example.data.ExtractionFilterConfig(
        hideTags = true,
        inlinePattern = com.example.data.HideTagInlinePattern.BRACKET_NUM,
        hideNamesAndVars = true,
        hideColorsAndStyles = true,
        hideFlowAndWait = true,
        hideSpeakerTags = true,
        hidePluginAndPlaceholders = true,
        hideNewlineEscapes = true
    )

    fun maskWithFilterAndGlossary(
        input: String,
        filter: com.example.data.ExtractionFilterConfig,
        glossary: List<GlossaryEntry>
    ): MaskedText {
        if (input.isEmpty()) return MaskedText(input, emptyList())
        val activeRegex = if (filter.hideTags) filter.buildActiveTagRegex() else null

        val split = if (activeRegex != null) {
            splitPrefixSuffix(input, filter)
        } else {
            SplitText("", input, "")
        }
        val fixedPrefix = split.prefix
        val fixedSuffix = split.suffix
        val body = split.body

        // If cleanBody is empty or contains zero letters after stripping edges, skip translation.
        if (body.isEmpty() || (activeRegex != null && activeRegex.replace(body, "").none { it.isLetter() })) {
            return MaskedText(
                text = "",
                tokens = emptyList(),
                fixedPrefix = fixedPrefix + body,
                fixedSuffix = fixedSuffix
            )
        }

        val tokens = mutableListOf<String>()
        val paddedBefore = mutableListOf<Boolean>()
        val paddedAfter = mutableListOf<Boolean>()
        val tokenFormat: (Int) -> String = { filter.inlinePattern.formatToken(it) }

        val afterTags = if (activeRegex != null) {
            val sb = StringBuilder(body.length + 16)
            var cursor = 0
            fun appendProtectedToken(rawTag: String, nextCharAfter: Char?) {
                val needBefore = sb.isNotEmpty() && needsTokenPadding(sb.last())
                val needAfter = nextCharAfter != null && needsTokenPadding(nextCharAfter)
                if (needBefore) sb.append(' ')
                val index = tokens.size
                tokens.add(rawTag)
                paddedBefore.add(needBefore)
                paddedAfter.add(needAfter)
                sb.append(tokenFormat(index))
                if (needAfter) sb.append(' ')
            }
            for (match in activeRegex.findAll(body)) {
                if (match.range.first > cursor) {
                    sb.append(body, cursor, match.range.first)
                }
                val nextChar = if (match.range.last + 1 < body.length) body[match.range.last + 1] else null
                appendProtectedToken(match.value, nextChar)
                cursor = match.range.last + 1
            }
            if (cursor < body.length) {
                sb.append(body, cursor, body.length)
            }
            sb.toString()
        } else {
            body
        }

        if (glossary.isEmpty()) {
            return MaskedText(
                text = afterTags,
                tokens = tokens,
                fixedPrefix = fixedPrefix,
                fixedSuffix = fixedSuffix,
                paddedBefore = paddedBefore,
                paddedAfter = paddedAfter
            )
        }

        val usableTerms = glossary
            .mapNotNull { entry ->
                val term = entry.originalName.ifBlank { entry.key }.trim()
                val replacement = GlossaryTxtParser.sanitizeTargetTerm(entry.arabicName)
                if (term.isEmpty() || replacement.isEmpty()) return@mapNotNull null
                if (term.startsWith("\\")) return@mapNotNull null
                if (term.length < 2 && term.all { it.code < 128 }) return@mapNotNull null
                term to replacement
            }
            .distinctBy { it.first.lowercase() }
            .sortedByDescending { it.first.length }

        if (usableTerms.isEmpty()) {
            return MaskedText(
                text = afterTags,
                tokens = tokens,
                fixedPrefix = fixedPrefix,
                fixedSuffix = fixedSuffix,
                paddedBefore = paddedBefore,
                paddedAfter = paddedAfter
            )
        }

        val lookup = usableTerms.associate { it.first.lowercase() to it.second }
        val patternParts = buildList {
            add(filter.inlinePattern.tokenBranchRegex())
            for ((term, _) in usableTerms) {
                val escaped = Regex.escape(term)
                val prefix = if (isWordChar(term.first())) """(?<![a-zA-Z0-9_])""" else ""
                val suffix = if (isWordChar(term.last())) """(?![a-zA-Z0-9_])""" else ""
                add("$prefix$escaped$suffix")
            }
        }
        val combinedRegex = Regex(patternParts.joinToString("|"), RegexOption.IGNORE_CASE)
        val current = combinedRegex.replace(afterTags) { match ->
            val value = match.value
            if (filter.inlinePattern.isToken(value)) {
                value
            } else {
                val target = lookup[value.lowercase()] ?: return@replace value
                val idx = tokens.size
                tokens.add(target)
                paddedBefore.add(false)
                paddedAfter.add(false)
                tokenFormat(idx)
            }
        }
        return MaskedText(
            text = current,
            tokens = tokens,
            fixedPrefix = fixedPrefix,
            fixedSuffix = fixedSuffix,
            paddedBefore = paddedBefore,
            paddedAfter = paddedAfter
        )
    }

    private val SPEAKER_TAG_PARTS_REGEX = Regex(
        """^(\\[nN](?:[dDtTaAgGpP])?<)([^>]*)(>)$"""
    )

    private val INNER_CODE_REGEX = Regex(
        """\\[A-Za-z_]+\[(?:\\[A-Za-z_]+\[[^\]]*]|[^\[\]])*]|\\(?i:ii|ia|iw|is|nt|[nNvVpPcCiImM])\[\d+]|\\[a-zA-Z_]+\[[^\]]*]|\\[gGcCvV](?![a-zA-Z\[<])|%\d+|%[a-zA-Z]"""
    )

    /**
     * Kept as an internal helper for speaker-role inspection (e.g., tests/diagnostics).
     * Automatic Hide Tags now strips all leading speaker boxes verbatim into `fixedPrefix`.
     */
    internal fun isTranslatableSpeakerTag(tag: String): Boolean {
        val m = SPEAKER_TAG_PARTS_REGEX.matchEntire(tag) ?: return false
        val inner = m.groupValues[2]
        val innerWithoutCodes = INNER_CODE_REGEX.replace(inner, " ")
        return innerWithoutCodes.any { it.isLetter() }
    }

    private fun needsTokenPadding(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '\'' || ch == '’' || ch == '\\' || ch == '<' || ch == '>' || ch == '@' || ch == '%'

    /**
     * Restores placeholders inside the translated body only (without re-attaching
     * [MaskedText.fixedPrefix] / [MaskedText.fixedSuffix]), removing any synthetic padding spaces
     * added during [maskWithFilterAndGlossary].
     */
    fun unmaskBodyWithFilter(
        translatedBody: String,
        masked: MaskedText,
        pattern: com.example.data.HideTagInlinePattern
    ): SafeUnmaskResult {
        val tokens = masked.tokens
        if (tokens.isEmpty()) {
            val leftovers = when (pattern) {
                com.example.data.HideTagInlinePattern.SAFE_QX -> hasUnrestoredSafeTokens(translatedBody)
                com.example.data.HideTagInlinePattern.COMPACT_AT -> RESTORE_TOKEN_REGEX.containsMatchIn(translatedBody)
                com.example.data.HideTagInlinePattern.BRACKET_C -> BRACKET_C_TOKEN_REGEX.containsMatchIn(translatedBody)
                com.example.data.HideTagInlinePattern.BRACKET_NUM -> BRACKET_NUM_TOKEN_REGEX.containsMatchIn(translatedBody)
            }
            return SafeUnmaskResult(text = translatedBody, allRestored = true, hasLeftovers = leftovers)
        }
        if (translatedBody.isEmpty()) {
            return SafeUnmaskResult(text = "", allRestored = false, hasLeftovers = false)
        }

        val tokenRegex = when (pattern) {
            com.example.data.HideTagInlinePattern.SAFE_QX -> SAFE_TOKEN_REGEX
            com.example.data.HideTagInlinePattern.COMPACT_AT -> RESTORE_TOKEN_REGEX
            com.example.data.HideTagInlinePattern.BRACKET_C -> BRACKET_C_TOKEN_REGEX
            com.example.data.HideTagInlinePattern.BRACKET_NUM -> BRACKET_NUM_TOKEN_REGEX
        }

        val restoredIndices = mutableSetOf<Int>()
        val sb = StringBuilder(translatedBody.length + 16)
        var cursor = 0
        for (match in tokenRegex.findAll(translatedBody)) {
            val idx = match.groupValues[1].toIntOrNull()
            if (idx != null && idx in tokens.indices) {
                val slice = translatedBody.substring(cursor, match.range.first)
                val padBefore = masked.paddedBefore.getOrNull(idx) == true
                if (padBefore && slice.endsWith(' ')) {
                    sb.append(slice, 0, slice.length - 1)
                } else {
                    sb.append(slice)
                }
                restoredIndices.add(idx)
                sb.append(tokens[idx])
                cursor = match.range.last + 1
                val padAfter = masked.paddedAfter.getOrNull(idx) == true
                if (padAfter && cursor < translatedBody.length && translatedBody[cursor] == ' ') {
                    cursor++
                }
            } else {
                sb.append(translatedBody, cursor, match.range.last + 1)
                cursor = match.range.last + 1
            }
        }
        if (cursor < translatedBody.length) {
            sb.append(translatedBody, cursor, translatedBody.length)
        }
        val restored = ensureSpaceAfterActorVarBeforeArabic(sb.toString())
        val hasLeftovers = when (pattern) {
            com.example.data.HideTagInlinePattern.SAFE_QX -> hasUnrestoredSafeTokens(restored)
            com.example.data.HideTagInlinePattern.COMPACT_AT -> RESTORE_TOKEN_REGEX.containsMatchIn(restored)
            com.example.data.HideTagInlinePattern.BRACKET_C -> BRACKET_C_TOKEN_REGEX.containsMatchIn(restored)
            com.example.data.HideTagInlinePattern.BRACKET_NUM -> BRACKET_NUM_TOKEN_REGEX.containsMatchIn(restored)
        }
        return SafeUnmaskResult(
            text = restored,
            allRestored = restoredIndices.size == tokens.size,
            hasLeftovers = hasLeftovers
        )
    }

    /**
     * Full restoration for [MaskedText]: restores body placeholders (stripping synthetic padding
     * spaces) and re-attaches [MaskedText.fixedPrefix] and [MaskedText.fixedSuffix] verbatim.
     */
    fun unmaskWithFilter(
        translated: String,
        masked: MaskedText,
        pattern: com.example.data.HideTagInlinePattern
    ): SafeUnmaskResult {
        val bodyResult = unmaskBodyWithFilter(translated, masked, pattern)
        return bodyResult.copy(
            text = ensureSpaceAfterActorVarBeforeArabic(
                masked.fixedPrefix + bodyResult.text + masked.fixedSuffix
            )
        )
    }

    /**
     * Restores placeholders inserted by [maskWithFilter] for `QX0XQ`, `@@0@@`, `[[C0]]`, or `[[0]]` patterns.
     */
    fun unmaskWithFilter(
        translated: String,
        tokens: List<String>,
        pattern: com.example.data.HideTagInlinePattern
    ): SafeUnmaskResult = when (pattern) {
        com.example.data.HideTagInlinePattern.SAFE_QX -> unmaskSafeTokensChecked(translated, tokens)
        com.example.data.HideTagInlinePattern.COMPACT_AT -> unmaskWithRegex(translated, tokens, RESTORE_TOKEN_REGEX)
        com.example.data.HideTagInlinePattern.BRACKET_C -> unmaskWithRegex(translated, tokens, BRACKET_C_TOKEN_REGEX)
        com.example.data.HideTagInlinePattern.BRACKET_NUM -> unmaskWithRegex(translated, tokens, BRACKET_NUM_TOKEN_REGEX)
    }

    private fun unmaskWithRegex(
        translated: String,
        tokens: List<String>,
        regex: Regex
    ): SafeUnmaskResult {
        if (tokens.isEmpty()) {
            return SafeUnmaskResult(
                text = translated,
                allRestored = true,
                hasLeftovers = regex.containsMatchIn(translated)
            )
        }
        if (translated.isEmpty()) {
            return SafeUnmaskResult(text = "", allRestored = false, hasLeftovers = false)
        }
        val restoredIndices = mutableSetOf<Int>()
        val restored = regex.replace(translated) { match ->
            val idx = match.groupValues[1].toIntOrNull()
            if (idx != null && idx in tokens.indices) {
                restoredIndices.add(idx)
                tokens[idx]
            } else {
                match.value
            }
        }
        return SafeUnmaskResult(
            text = ensureSpaceAfterActorVarBeforeArabic(restored),
            allRestored = restoredIndices.size == tokens.size,
            hasLeftovers = regex.containsMatchIn(restored)
        )
    }

    /**
     * Wraps every RPG Maker control code in Unicode Left-to-Right Isolate (`U+2066`..`U+2069`)
     * for display-only rendering inside RTL Arabic text so tags like `\n<\n[1]>\c[1]` never flip
     * backwards visually. NEVER call this on saved JSON or translator output.
     */
    fun isolateEscapeCodesLtr(text: String): String {
        if (text.isEmpty() || !hasControlCodes(text)) return text
        return CONTROL_CODE_REGEX.replace(text) { match ->
            "\u2066${match.value}\u2069"
        }
    }

    /**
     * Formats text strictly for read-only display in the Review & Edit card list:
     * - When [hideTags] is `true`, removes tags matched by [filter] (keeping real `\n` breaks
     *   intact so multi-line dialogue stays readable) and collapses accidental double spaces.
     * - When [hideTags] is `false`, wraps control codes in LTR isolates so RTL Arabic never
     *   scrambles tag display order.
     */
    fun formatForReviewDisplay(
        text: String,
        hideTags: Boolean,
        filter: com.example.data.ExtractionFilterConfig
    ): String {
        if (text.isEmpty()) return text
        if (!hideTags) return isolateEscapeCodesLtr(text)
        val displayFilter = filter.copy(hideTags = true, hideNewlineEscapes = false)
        val regex = displayFilter.buildActiveTagRegex() ?: return isolateEscapeCodesLtr(text)
        return regex.replace(text, " ")
            .lines()
            .joinToString("\n") { line ->
                line.replace(Regex("""[ \t]{2,}"""), " ").trim()
            }
            .trim()
            .ifEmpty { isolateEscapeCodesLtr(text) }
    }
}
