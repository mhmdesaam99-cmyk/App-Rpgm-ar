package com.example.engine

/**
 * Silent, always-on internal pre-translation filter and post-translation validator
 * implementing the RPG Maker MV Arabic translation specification.
 */
object InternalTranslationFilter {

    /**
     * Control-code regex ordered strictly so angle-bracket speaker tags (`\n<\n[1]>`,
     * `\nd<\n[16]>`, `\nt<\n[16]>`) are ALWAYS matched BEFORE bracket tags (`\n[ID]`,
     * `\c[ID]`, `\i[ID]`, `\ii[ID]`, `\iw[ID]`, `\ia[ID]`, `\is[ID]`, `\m[ID]`,
     * `\v[ID]`, `\BST[id,face]`, `\nt[ID]`, `\nf[ID]`), single-char codes, and `%` args.
     */
    const val CONTROL_CODE_PATTERN =
        """\\[nN][dDtT]?<(?:\\[nN]\[\d+]|[^>])*>|\\[A-Za-z_]+<[^>]*>""" +
            """|\\(?i:ii|ia|iw|is|nt|[nNcCvViImM])\[\d+]|\\[A-Za-z_]+\[[^\]]*]""" +
            """|\\(?i:fi|fb|fr|BST)|\\(?:fn|fs|auto|nw|nc)(?![a-zA-Z])""" +
            """|\\[cCvV](?!\[|[A-Za-z])""" +
            """|\\(?:[{}.|!><^$*#\\]|G(?![A-Za-z]))""" +
            """|%\d+|%[a-zA-Z]""" +
            """|\\n(?![dDtT]?<|\[\d+])"""

    val CONTROL_CODE_REGEX = Regex(CONTROL_CODE_PATTERN)

    val SKIP_EXACT_SET: Set<String> = setOf(
        "HP", "MP", "EN", "TP", "EXP", "XP", "LVL", "Lvl", "ESC", "d10",
        "(I)", "10TP", "1B2D", "2B1D", "Craft", "EndDialogue",
        "ErasePictures", "ResetEnemy", "nobody", "blocked", "Intro"
    )

    val FORBIDDEN_PLUGIN_PREFIXES: Set<String> = setOf(
        "CallEvent", "HideChoice", "DisableChoice", "TALENT", "BUST", "clear_all_weathers",
        "TurnFollower", "clear_aex", "StealthMode", "weather", "AllowEventMovement",
        "ForceAdvantage", "erase_bgs", "MoveFollower", "StopEventMovement",
        "AddCommonEventMenu", "KeepMoving", "Follower", "Wait", "HEALTH",
        "hide_treasure_popup", "show_treasure_popup", "MC", "SetActiveQuest",
        "Chyos_NotifyArrow", "KultistenProduktion", "KultistenVerschieben",
        "KultistenPassivProduktion", "KultistenSammeln", "ChoiceRowMax", "Overlay",
        "AUTOSAVE", "OpenSynthesis", "HideMiniLabel", "StopPlayerMovement", "CAM",
        "SwapPartyMembers", "Quest"
    )

    private val FORBIDDEN_PLUGIN_PREFIXES_LOWER: Set<String> =
        FORBIDDEN_PLUGIN_PREFIXES.map { it.lowercase() }.toSet()

    private val ARABIC_RE = Regex("""[\u0600-\u06FF]""")
    private val LATIN_RE = Regex("""[A-Za-z]""")
    private val LATIN_3_PLUS_RE = Regex("""[A-Za-z]{3,}""")
    private val SHAPED_ARABIC_RE = Regex("""[\uFE70-\uFEFF]""")
    private val HTML_OR_ANGLE_TAG_RE = Regex("""<[^>]+>""")
    private val ONLY_SYMBOLS_OR_NUMS_RE = Regex("""^[\d\s.,!?;:\-–—'"()\[\]{}<>/\\|+*&%$#@=~`^]+$""")
    private val CAMEL_CASE_IDENT_RE = Regex("""^[a-z]+[A-Z][A-Za-z0-9_]*$""")

    fun shouldSkipInternally(rawText: String?): Boolean {
        if (rawText.isNullOrBlank()) return true
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return true

        // 1. Exact glossary / technical token skip
        if (trimmed in SKIP_EXACT_SET) return true

        // 2. Remove RPG Maker control codes and inline XML/notetag wrappers
        val stripped = trimmed
            .replace(CONTROL_CODE_REGEX, "")
            .replace(HTML_OR_ANGLE_TAG_RE, "")
            .trim()

        // 3. Empty after stripping codes
        if (stripped.isEmpty()) return true

        // 4. Exact match after stripping codes (e.g. "\c[2]HP\c[0]")
        if (stripped in SKIP_EXACT_SET) return true

        // 5. Only numbers or punctuation/symbols
        if (ONLY_SYMBOLS_OR_NUMS_RE.test(stripped)) return true

        // 6. Contains no Latin letters at all
        if (!LATIN_RE.containsMatchIn(stripped)) return true

        // 7. Already translated to Arabic (unless >=3 Latin letters still remain)
        if (ARABIC_RE.containsMatchIn(stripped) && !LATIN_3_PLUS_RE.containsMatchIn(stripped)) {
            return true
        }

        // 8. Single-token camelCase JS/internal identifier
        if (' ' !in stripped && CAMEL_CASE_IDENT_RE.matches(stripped)) return true

        return false
    }

    fun isForbiddenPluginPrefix(command: String): Boolean {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return true
        val firstToken = trimmed.substringBefore(' ').substringBefore(':').trim()
        if (firstToken.isEmpty()) return true
        return firstToken in FORBIDDEN_PLUGIN_PREFIXES ||
            firstToken.lowercase() in FORBIDDEN_PLUGIN_PREFIXES_LOWER
    }

    fun hasShapedArabic(text: String): Boolean =
        text.isNotEmpty() && SHAPED_ARABIC_RE.containsMatchIn(text)

    fun stripShapedArabic(text: String): String =
        if (hasShapedArabic(text)) SHAPED_ARABIC_RE.replace(text, "") else text

    /**
     * Verifies that every RPG Maker control code in [orig] is preserved verbatim in [restored]
     * with matching counts.
     */
    fun verifyAllTokensRestored(orig: String, restored: String): Boolean {
        val origCodes = CONTROL_CODE_REGEX.findAll(orig).map { it.value }.toList()
        val restCodes = CONTROL_CODE_REGEX.findAll(restored).map { it.value }.toList()
        if (origCodes.size != restCodes.size) return false
        if (origCodes.isEmpty()) return true

        val counts = mutableMapOf<String, Int>()
        for (code in origCodes) {
            counts[code] = (counts[code] ?: 0) + 1
        }
        for (code in restCodes) {
            val left = counts[code] ?: return false
            if (left <= 1) counts.remove(code) else counts[code] = left - 1
        }
        return counts.isEmpty()
    }

    private fun Regex.test(input: String): Boolean = this.matches(input)
}
