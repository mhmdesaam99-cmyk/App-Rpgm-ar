package com.example.engine

/**
 * Validates that RPG Maker MV/MZ control and escape codes survive translation intact
 * in both count and syntax. Allows plain localized text inside \n<...>, \nd<...>, \nt<...>
 * speaker name boxes while still requiring matching wrapper tags and any nested \n[x] tags.
 */
object EscapeCodeValidator {

    data class ValidationResult(
        val isValid: Boolean,
        val missingCodes: Map<String, Int>,
        val extraCodes: Map<String, Int>,
        val corruptedTokens: List<String> = emptyList()
    ) {
        fun formatMismatchSummary(): String = buildString {
            if (missingCodes.isNotEmpty()) {
                append("رموز مفقودة: ")
                append(missingCodes.entries.joinToString(", ") { (k, v) -> if (v > 1) "$k (×$v)" else k })
            }
            if (extraCodes.isNotEmpty()) {
                if (isNotEmpty()) append(" | ")
                append("رموز زائدة: ")
                append(extraCodes.entries.joinToString(", ") { (k, v) -> if (v > 1) "$k (×$v)" else k })
            }
            if (corruptedTokens.isNotEmpty()) {
                if (isNotEmpty()) append(" | ")
                append("رموز تالفة أو متبقية: ")
                append(corruptedTokens.distinct().take(5).joinToString(", "))
            }
        }
    }

    // Matches speaker name box openers like \n<, \nd<, \nt<
    private val NAME_BOX_OPENER_REGEX = Regex("\\\\n[dt]?<", RegexOption.IGNORE_CASE)
    private val NAME_BOX_FULL_REGEX = Regex("(\\\\n[dt]?<)([^>]*)(>)", RegexOption.IGNORE_CASE)

    // Matches structured escape codes (case-preserved so \C[1] vs \c[1] and standalone \c stay exact)
    private val STRUCTURED_CODE_REGEX = Regex(
        "\\\\(?:[vVnNpPcCiImM]|(?i:ii|iw|ia|is|nt|nf|msgevent|bst))\\[(?:\\\\[A-Za-z_]+\\[[^\\]\\r\\n]*\\]|[^\\[\\]\\\\\\r\\n])+\\]" +
            "|\\\\(?i:fi|fb|fr|BST)" +
            "|\\\\(?:auto|fn|fs|nw|nc)(?![a-zA-Z])" +
            "|\\\\[cCvV](?!\\[|[A-Za-z])" +
            "|\\\\G(?![A-Za-z])" +
            "|\\\\\\*" +
            "|\\\\[\\{\\}\\$\\.\\|\\!\\>\\<\\^\\\\]" +
            "|%\\d+|%[a-zA-Z]" +
            "|\\\\n(?![dDtT]?<|\\[\\d+\\])"
    )

    // Detects leftover placeholder tokens (e.g. [[0]], [ [ 0 ] ], [[C0]], QX0XQ, @@0@@) and broken tags missing backslash
    // (e.g. n[1], c[18], /n</n[31]>) in translated output.
    private val LEFTOVER_PLACEHOLDER_REGEX = Regex(
        """(?:\[\s*\[\s*C?\d+\s*]\s*]|q\s*x\s*\d+\s*x\s*q|@\s*@\s*\d+\s*@\s*@|\bqx\d+\b|\b\d+xq\b)""",
        RegexOption.IGNORE_CASE
    )
    private val BROKEN_TAG_REGEX = Regex(
        """(?:</?[nN][dDtT]?<[^>]*>?|/[nN]\[?\d+\]?>?|(?<![\\/\w])[nNvVpPcCiI]\[\d+\])"""
    )

    fun detectCorruptedTokens(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val found = mutableListOf<String>()
        for (m in LEFTOVER_PLACEHOLDER_REGEX.findAll(text)) {
            found.add(m.value)
        }
        for (m in BROKEN_TAG_REGEX.findAll(text)) {
            found.add(m.value)
        }
        return found.distinct()
    }

    fun extractTokenCounts(text: String, ignoreCase: Boolean = false): Map<String, Int> {
        val counts = linkedMapOf<String, Int>()
        fun bump(token: String) {
            val normalized = if (ignoreCase) token.lowercase() else token
            counts[normalized] = (counts[normalized] ?: 0) + 1
        }

        // Track name-box wrappers separately so plain role names inside \n<Mercenary> can translate
        val withoutNameBoxShells = NAME_BOX_FULL_REGEX.replace(text) { match ->
            val opener = if (ignoreCase) match.groupValues[1].lowercase() else match.groupValues[1]
            bump("$opener>")
            // Keep inner contents (e.g. \n[1]) so they are still validated strictly
            " " + match.groupValues[2] + " "
        }

        // Catch any dangling unclosed \n< opener as well
        for (m in NAME_BOX_OPENER_REGEX.findAll(withoutNameBoxShells)) {
            bump(if (ignoreCase) m.value.lowercase() else m.value)
        }

        // Validate all structured control codes & placeholders
        for (m in STRUCTURED_CODE_REGEX.findAll(withoutNameBoxShells)) {
            bump(m.value)
        }

        return counts
    }

    fun validate(source: String, translated: String, ignoreCase: Boolean = false): ValidationResult {
        val srcCounts = extractTokenCounts(source, ignoreCase)
        val outCounts = extractTokenCounts(translated, ignoreCase)

        val missing = linkedMapOf<String, Int>()
        val extra = linkedMapOf<String, Int>()

        for ((token, expected) in srcCounts) {
            val actual = outCounts[token] ?: 0
            if (actual < expected) {
                missing[token] = expected - actual
            }
        }

        for ((token, actual) in outCounts) {
            val expected = srcCounts[token] ?: 0
            if (actual > expected) {
                extra[token] = actual - expected
            }
        }

        val srcBroken = BROKEN_TAG_REGEX.findAll(source).map { it.value }.toSet()
        val corrupted = buildList {
            for (m in LEFTOVER_PLACEHOLDER_REGEX.findAll(translated)) add(m.value)
            for (m in BROKEN_TAG_REGEX.findAll(translated)) {
                if (m.value !in srcBroken) add(m.value)
            }
        }.distinct()

        return ValidationResult(
            isValid = missing.isEmpty() && extra.isEmpty() && corrupted.isEmpty(),
            missingCodes = missing,
            extraCodes = extra,
            corruptedTokens = corrupted
        )
    }
}
