package com.example.engine

/**
 * Reversibly masks RPG Maker MV/MZ escape codes, name-box tags, and printf placeholders
 * before sending text to non-AI machine translators (Google Translate, Bing, MyMemory, Lingva)
 * so control sequences are never translated or corrupted.
 */
object EscapeCodeMasker {

    data class MaskedText(
        val text: String,
        val tokens: List<String>
    )

    // Ordered from most specific (multi-character tags) to simplest symbol codes
    private val CONTROL_CODE_REGEX = Regex(
        """\\[nN](?:[dDtTaAgGpP])?<[^>]*>""" +
            """|\\[a-zA-Z]+\[[^\]]*]""" +
            """|\\(?:fi|fb|fr|fn|fs|auto|nw|nc)(?![a-zA-Z])""" +
            """|\\[{}.!|<>^$*#\\]""" +
            """|%[0-9]+"""
    )

    // Tolerates whitespace/casing artifacts that non-AI translators occasionally inject
    private val RESTORE_TOKEN_REGEX = Regex("""@\s*@\s*(\d+)\s*@\s*@""")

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

    fun unmask(translated: String, tokens: List<String>): String {
        if (tokens.isEmpty() || translated.isEmpty()) return translated
        return RESTORE_TOKEN_REGEX.replace(translated) { match ->
            val idx = match.groupValues[1].toIntOrNull()
            if (idx != null && idx in tokens.indices) {
                tokens[idx]
            } else {
                match.value
            }
        }
    }
}
