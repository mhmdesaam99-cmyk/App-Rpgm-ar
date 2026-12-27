package com.example.engine

import com.example.data.GlossaryEntry
import com.example.data.GlossaryGender

/**
 * Parses user-supplied plain-text terminology dictionaries (.txt) so both AI and non-AI
 * translators strictly obey preferred translations instead of literal mistranslations.
 *
 * Supported line formats (one entry per line, UTF-8 BOM stripped, blank/#/`//` lines ignored):
 * - source = target
 * - source => target
 * - source -> target
 * - source : target
 * - source<TAB>target
 * - source, target
 *
 * Optional gender hint after `|`: e.g. `Elena = إلينا | female`
 */
object GlossaryTxtParser {

    private val ORDERED_SEPARATORS = listOf("=>", "->", "=", ":", "\t", ",")

    fun parse(rawContent: String): List<GlossaryEntry> {
        val cleaned = rawContent.removePrefix("\uFEFF")
        val map = linkedMapOf<String, GlossaryEntry>()

        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#") || line.startsWith("//")) continue

            val parsed = parseLine(line) ?: continue
            val dedupeKey = parsed.key.lowercase()
            // Keep latest definition when duplicates appear
            map.remove(dedupeKey)
            map[dedupeKey] = parsed
        }
        return map.values.toList()
    }

    private fun parseLine(line: String): GlossaryEntry? {
        val pipeParts = line.split('|', limit = 2)
        val mainPart = pipeParts[0].trim()
        val genderHint = pipeParts.getOrNull(1)?.trim().orEmpty()

        val separator = ORDERED_SEPARATORS.firstOrNull { sep ->
            mainPart.contains(sep)
        } ?: return null

        val sepIndex = mainPart.indexOf(separator)
        if (sepIndex <= 0) return null

        val source = mainPart.substring(0, sepIndex).trim().trim('"', '\'')
        val target = mainPart.substring(sepIndex + separator.length).trim().trim('"', '\'')
        if (source.isEmpty() || target.isEmpty()) return null

        val gender = if (genderHint.isNotEmpty()) {
            GlossaryGender.fromRaw(genderHint)
        } else {
            GlossaryGender.UNKNOWN
        }
        return GlossaryEntry(
            key = source,
            originalName = source,
            arabicName = target,
            gender = gender,
            hasAl = target.startsWith("ال")
        )
    }

    /**
     * Merges imported dictionary entries into an existing glossary; imported entries
     * override existing ones with the same case-insensitive key.
     */
    fun merge(existing: List<GlossaryEntry>, imported: List<GlossaryEntry>): List<GlossaryEntry> {
        val merged = linkedMapOf<String, GlossaryEntry>()
        for (entry in existing) {
            merged[entry.key.trim().lowercase()] = entry
        }
        for (entry in imported) {
            val k = entry.key.trim().lowercase()
            merged.remove(k)
            merged[k] = entry
        }
        return merged.values.toList()
    }
}
