package com.example.data

enum class HideTagInlinePattern(
    val rawValue: String,
    val label: String,
    val exampleToken: String
) {
    SAFE_QX("safe_qx", "آمن للمترجم الآلي (QX0XQ)", "QX0XQ"),
    COMPACT_AT("compact_at", "مضغوط بالرموز (@@0@@)", "@@0@@"),
    BRACKET_C("bracket_c", "رموز AI ([[C0]])", "[[C0]]"),
    BRACKET_NUM("bracket_num", "رموز رقمية ([[0]])", "[[0]]");

    fun formatToken(index: Int): String = when (this) {
        SAFE_QX -> "QX${index}XQ"
        COMPACT_AT -> "@@${index}@@"
        BRACKET_C -> "[[C${index}]]"
        BRACKET_NUM -> "[[${index}]]"
    }

    fun tokenBranchRegex(): String = when (this) {
        SAFE_QX -> """QX\d+XQ"""
        COMPACT_AT -> """@@\d+@@"""
        BRACKET_C -> """\[\[\s*C\d+\s*]]"""
        BRACKET_NUM -> """\[\s*\[\s*\d+\s*]\s*]"""
    }

    fun isToken(value: String): Boolean = when (this) {
        SAFE_QX -> value.length >= 5 &&
            value.startsWith("QX", ignoreCase = true) &&
            value.endsWith("XQ", ignoreCase = true) &&
            value.substring(2, value.length - 2).all { it.isDigit() }
        COMPACT_AT -> value.length >= 5 &&
            value.startsWith("@@") &&
            value.endsWith("@@") &&
            value.substring(2, value.length - 2).all { it.isDigit() }
        BRACKET_C -> {
            val trimmed = value.trim()
            trimmed.length >= 6 &&
                trimmed.startsWith("[[") &&
                trimmed.endsWith("]]") &&
                trimmed.substring(2, trimmed.length - 2).trim().let { inner ->
                    inner.length >= 2 &&
                        (inner[0] == 'C' || inner[0] == 'c') &&
                        inner.substring(1).all { it.isDigit() }
                }
        }
        BRACKET_NUM -> BRACKET_NUM_EXACT_REGEX.matches(value.trim())
    }

    companion object {
        private val BRACKET_NUM_EXACT_REGEX = Regex("""\[\s*\[\s*\d+\s*]\s*]""")

        fun fromRaw(raw: String?): HideTagInlinePattern =
            entries.firstOrNull { it.rawValue.equals(raw, ignoreCase = true) } ?: BRACKET_NUM
    }
}

/**
 * User-configurable text extraction & tag hiding filter shown before picking the `data` JSON folder.
 *
 * Hiding tags masks selected RPG Maker escape codes before sending text to a translator and
 * restores them verbatim afterwards so the game files never break.
 */
data class ExtractionFilterConfig(
    val hideTags: Boolean = true,
    val inlinePattern: HideTagInlinePattern = HideTagInlinePattern.BRACKET_NUM,
    val hideDuplicates: Boolean = true,
    val includeScripts: Boolean = false,
    val skipPureTagLines: Boolean = true,
    val skipAlreadyArabic: Boolean = true,
    val fixLineFormatting: Boolean = true,
    val hideNamesAndVars: Boolean = true,
    val hideColorsAndStyles: Boolean = true,
    val hideFlowAndWait: Boolean = true,
    val hideSpeakerTags: Boolean = true,
    val hidePluginAndPlaceholders: Boolean = true,
    val hideNewlineEscapes: Boolean = false
) {
    fun enabledCategoryCount(): Int = listOf(
        hideNamesAndVars,
        hideColorsAndStyles,
        hideFlowAndWait,
        hideSpeakerTags,
        hidePluginAndPlaceholders,
        hideNewlineEscapes
    ).count { it }

    fun hasAnyTagCategoryEnabled(): Boolean = enabledCategoryCount() > 0

    /**
     * Builds a single non-overlapping regex ordered from most specific (multi-char tags)
     * to simplest symbols, containing ONLY the tag categories enabled by the user.
     */
    fun buildActiveTagRegex(): Regex? {
        if (!hideTags) return null
        val branches = buildList {
            if (hideSpeakerTags) {
                add("""\\[nN][dDtT]?<(?:\\[nN]\[\d+]|[^>])*>""")
                add("""\\[A-Za-z_]+<[^>]*>""")
            }
            if (hideNamesAndVars) {
                add("""\\[nNvVpP]\[(?:\\[nNvVpPcCiI]\[\d+\]|[^\[\]])*\]""")
                add("""\\[nNvVpP]\[\d+\]""")
                add("""\\[gG](?![a-zA-Z])""")
            }
            if (hideColorsAndStyles) {
                add("""\\[cCiI]\[(?:\\[nNvVpPcCiI]\[\d+\]|[^\[\]])*\]""")
                add("""\\[cCiI]\[\d+\]""")
                add("""\\(?i:ii|iw|ia|is|m|nt|nf)\[(?:\\[A-Za-z_]+\[[^\]]*]|[^\[\]])*]""")
                add("""\\(?i:fi|fb|fr)""")
                add("""\\(?:fn|fs)(?![a-zA-Z])""")
                add("""\\[cC](?![a-zA-Z\[<])""")
                add("""\\[{}]""")
            }
            if (hidePluginAndPlaceholders) {
                // Exclude bracket & angle tags owned by other toggleable categories so unchecking
                // those chips actually keeps them visible.
                add("""\\(?!(?:[nNvVpPcCiI]|(?i:ii|iw|ia|is|m|nt|nf))\[)[a-zA-Z_]+\[(?:\\[A-Za-z_]+\[[^\]]*]|[^\[\]])*]""")
                add("""\\(?i:BST)(?!\[)""")
                add("""(?<!\\[nN])(?<!\\[nN][dDtTaAgGpP])<[^>\r\n]+>""")
                add("""%\d+""")
                add("""%[a-zA-Z]""")
            }
            if (hideFlowAndWait) {
                add("""\\(?:auto|nw|nc)(?![a-zA-Z])""")
                add("""\\[.!|<>^$*#\\]""")
                add("""\\[vV](?![a-zA-Z\[<])""")
            }
            if (hideNewlineEscapes) {
                add("""\\n(?![dDtT]?<|\[\d+])""")
            }
        }
        if (branches.isEmpty()) return null
        return Regex(branches.joinToString("|"))
    }

    /**
     * Returns true when removing all active tags/codes leaves zero translatable letters.
     */
    fun isPureTagOnly(text: String): Boolean {
        if (text.isBlank()) return true
        val regex = buildActiveTagRegex() ?: Regex(FULL_TAG_FALLBACK_PATTERN)
        val stripped = regex.replace(text, " ")
        return stripped.none { it.isLetter() }
    }

    /**
     * Returns true when [text] is already translated into Arabic (ignoring RPG Maker tags/codes).
     * Mixed lines where English still dominates (e.g. "اه، FUUUUCK!") return false so they get
     * extracted and translated when resuming a partially translated file.
     */
    fun isAlreadyTranslatedArabic(text: String): Boolean {
        if (text.isBlank()) return false
        val regex = buildActiveTagRegex() ?: Regex(FULL_TAG_FALLBACK_PATTERN)
        val stripped = regex.replace(text, " ")
        val arabicCount = ARABIC_LETTER_REGEX.findAll(stripped).count()
        if (arabicCount == 0) return false
        val latinCount = LATIN_LETTER_REGEX.findAll(stripped).count()
        return latinCount == 0 || (arabicCount >= latinCount * 2 && latinCount <= 6)
    }

    /**
     * Normalizes spacing and double-dot ellipses around preserved line breaks without touching tags.
     */
    fun formatTextSafely(text: String): String {
        if (!fixLineFormatting || text.isEmpty()) return text
        return text.lines().joinToString("\n") { line ->
            val leading = line.takeWhile { it == ' ' || it == '\t' }
            val trailing = line.takeLastWhile { it == ' ' || it == '\t' }
            if (leading.length == line.length) {
                line
            } else {
                val core = line.substring(leading.length, line.length - trailing.length)
                    .replace(TWO_DOT_ELLIPSIS_REGEX, "...")
                    .replace(MULTI_SPACE_REGEX, " ")
                    .replace(SPACE_BEFORE_PUNCT_REGEX, "$1")
                "$leading$core$trailing"
            }
        }
    }

    companion object {
        const val SAMPLE_PREVIEW_INPUT = "\\c[18]\\n<Guard>\\n[1] Wait..\\! \nNext line %1"

        private const val FULL_TAG_FALLBACK_PATTERN =
            """\\[nN][dDtT]?<(?:\\[nN]\[\d+]|[^>])*>|\\[A-Za-z_]+<[^>]*>|\\[A-Za-z_]+\[(?:\\[A-Za-z_]+\[[^\]]*]|[^\[\]])*]|\\(?i:ii|ia|iw|is|nt|[nNcCvViImM])\[\d+]|\\[A-Za-z_]+\[[^\]]*]|<[^>\r\n]+>|\\(?i:fi|fb|fr|BST)|\\(?:fn|fs|auto|nw|nc)(?![a-zA-Z])|\\[cCvV](?!\[|[A-Za-z])|\\(?:[{}.|!><^$*#\\]|G(?![a-zA-Z]))|%\d+|%[a-zA-Z]|\r?\n|\\n(?![dDtT]?<|\[\d+])"""

        private val ARABIC_LETTER_REGEX = Regex("""[\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF]""")
        private val LATIN_LETTER_REGEX = Regex("""[A-Za-z]""")
        private val TWO_DOT_ELLIPSIS_REGEX = Regex("""(?<!\.)\.\.(?!\.)""")
        private val MULTI_SPACE_REGEX = Regex("""[ \t]{2,}""")
        private val SPACE_BEFORE_PUNCT_REGEX = Regex("""[ \t]+([،؛؟.!,:])""")
    }
}
