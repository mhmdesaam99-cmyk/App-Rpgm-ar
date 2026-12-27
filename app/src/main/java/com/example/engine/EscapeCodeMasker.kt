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

    /**
     * Masks RPG Maker escape codes first, then substitutes matching custom glossary terms
     * (longest-first, case-insensitive, whole-word safe on ASCII/Latin edges) with
     * protected tokens that unmask directly to the user's preferred translation.
     */
    fun maskWithGlossary(input: String, glossary: List<GlossaryEntry>): MaskedText {
        if (input.isEmpty() || glossary.isEmpty()) return mask(input)

        val base = mask(input)
        val usableTerms = glossary
            .mapNotNull { entry ->
                val term = entry.originalName.ifBlank { entry.key }.trim()
                val replacement = entry.arabicName.trim()
                if (term.isEmpty() || replacement.isEmpty()) return@mapNotNull null
                // Do not treat RPG Maker escape codes (e.g. \n[3]) as plain-word replacements
                if (term.startsWith("\\")) return@mapNotNull null
                if (term.length < 2 && term.all { it.code < 128 }) return@mapNotNull null
                term to replacement
            }
            .distinctBy { it.first.lowercase() }
            .sortedByDescending { it.first.length }

        if (usableTerms.isEmpty()) return base

        val tokens = base.tokens.toMutableList()
        var current = base.text

        // Single-pass combined regex avoids replacing inside previously inserted @@n@@ tokens
        val lookup = usableTerms.associate { it.first.lowercase() to it.second }
        val patternParts = buildList {
            // Preserve existing @@digits@@ tokens untouched as first alternation branch
            add("""@@\d+@@""")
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
            if (value.startsWith("@@") && value.endsWith("@@")) {
                value
            } else {
                val target = lookup[value.lowercase()] ?: return@replace value
                val idx = tokens.size
                tokens.add(target)
                "@@${idx}@@"
            }
        }

        return MaskedText(current, tokens)
    }

    private fun isWordChar(ch: Char): Boolean =
        ch.isLetterOrDigit() && ch.code < 128 || ch == '_'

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
