package com.example.engine

import com.example.data.ExtractedEntry
import com.example.data.JsonPathSegment
import com.example.data.ParseResult

/**
 * Deterministic line-based extractor and injector for plain text (.txt) files.
 * - Strips UTF-8 BOM before processing and preserves the file's original line endings (CRLF/LF/CR)
 *   and trailing newline state on export.
 * - Preserves blank lines, indentation (leading/trailing whitespace), and non-text separator lines
 *   (e.g., "---", "===", pure numbers) byte-for-byte.
 * - Assigns one ExtractedEntry per translatable non-blank line so identical repeated lines are
 *   deduplicated automatically and line count/structure never shifts.
 */
object PlainTextParser {

    private val SPEAKER_LINE_REGEX = Regex("^\\s*([^:\\n\\r]{1,28})\\s*:\\s*(.+)$")
    private val GENDER_CUE_REGEX = Regex(
        "\\b(?:he|him|his|himself|she|her|hers|herself|sir|madam|lord|lady|king|queen|brother|sister|father|mother|boy|girl|man|woman|mr|mrs|ms)\\b",
        RegexOption.IGNORE_CASE
    )
    private val NAME_BOX_REGEX = Regex("\\\\n[dt]?<([^>]+)>", RegexOption.IGNORE_CASE)
    private val ACTOR_VAR_REGEX = Regex("\\\\n\\[\\d+]", RegexOption.IGNORE_CASE)
    // Pure RPG Maker plugin/sprite notetag lines (e.g., <Sprite Offset Y: -10>, <Mini Label Range: 5>, <mmDisplay>)
    private val METADATA_TAG_NUMERIC_REGEX = Regex(
        """^<(?=[A-Za-z])[A-Za-z0-9 _.-]+:\s*[+-]?\d[\d.,\s+-]*>$"""
    )
    private val METADATA_TAG_KNOWN_PLUGIN_REGEX = Regex(
        """^<(?:Sprite\s+Offset|Mini\s+Label|Compass\s+Icon|mmDisplay|collider|Region(?:\s+Id)?|Event\s+Offset|Character\s+Offset|Shadow|Animation|Balloon|Footstep|Light|Glow|Opacity|Scale|Zoom|Tone|Blend|Z\s*Index|Layer|Switch|Variable|Self\s*Switch|No\s*Shadow|No\s*Collision|Through|Passable|Priority)\b[^<>]*>$""",
        RegexOption.IGNORE_CASE
    )
    private val METADATA_TAG_KV_NO_SPACE_REGEX = Regex(
        """^<[A-Za-z][A-Za-z0-9_-]*:[^<>\s]+>$"""
    )

    fun isMetadataTagLine(trimmed: String): Boolean {
        if (trimmed.length < 3 || trimmed.first() != '<' || trimmed.last() != '>') return false
        return METADATA_TAG_NUMERIC_REGEX.matches(trimmed) ||
            METADATA_TAG_KNOWN_PLUGIN_REGEX.matches(trimmed) ||
            METADATA_TAG_KV_NO_SPACE_REGEX.matches(trimmed)
    }

    fun isTxtFile(fileName: String): Boolean =
        fileName.substringAfterLast('/').substringAfterLast('\\').trim().lowercase().endsWith(".txt")

    fun isJsonFile(fileName: String): Boolean =
        fileName.substringAfterLast('/').substringAfterLast('\\').trim().lowercase().endsWith(".json")

    fun isSupportedFile(fileName: String): Boolean =
        isJsonFile(fileName) || isTxtFile(fileName)

    fun stripBom(text: String): String =
        if (text.startsWith("\uFEFF")) text.substring(1) else text

    fun parseEntries(fileName: String, rawText: String): ParseResult {
        if (!isTxtFile(fileName)) return ParseResult.NoText

        val cleanText = stripBom(rawText)
        if (cleanText.isBlank()) {
            return ParseResult.Error("الملف النصي فارغ (0 نصوص)")
        }

        val lines = splitPreservingLines(cleanText).lines
        val entries = mutableListOf<ExtractedEntry>()

        for ((index, line) in lines.withIndex()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            // Skip pure separator lines, numbers, or symbol-only lines (e.g., "---", "===", "123")
            if (trimmed.none { it.isLetter() }) continue
            // Skip pure RPG Maker plugin/sprite notetag lines (preserved byte-for-byte)
            if (isMetadataTagLine(trimmed)) continue

            val leadingLen = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val trailingStart = (line.indexOfLast { !it.isWhitespace() } + 1).coerceAtLeast(leadingLen)
            val prefix = line.substring(0, leadingLen)
            val core = line.substring(leadingLen, trailingStart)
            val suffix = line.substring(trailingStart)

            val speakerHint = SPEAKER_LINE_REGEX.matchEntire(core)?.groupValues?.getOrNull(1)
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !it.contains("http", ignoreCase = true) }

            entries.add(
                ExtractedEntry(
                    id = entries.size,
                    text = core,
                    path = listOf(JsonPathSegment.Index(index)),
                    wrapPrefix = prefix,
                    wrapSuffix = suffix,
                    speakerContext = speakerHint,
                    contextTag = "txt.line"
                )
            )
        }

        return if (entries.isEmpty()) ParseResult.NoText else ParseResult.Success(entries)
    }

    fun injectTranslations(
        originalText: String,
        entries: List<ExtractedEntry>,
        translatedMap: Map<Int, String>
    ): String {
        val cleanText = stripBom(originalText)
        if (cleanText.isEmpty() || entries.isEmpty()) return cleanText

        val split = splitPreservingLines(cleanText)
        val mutableLines = split.lines.toMutableList()

        for (entry in entries) {
            val translated = translatedMap[entry.id] ?: continue
            val lineIndex = (entry.path.firstOrNull() as? JsonPathSegment.Index)?.index ?: continue
            if (lineIndex !in mutableLines.indices) continue
            // Keep 1-to-1 line alignment in plain .txt files
            val singleLine = translated
                .replace("\r\n", " ")
                .replace('\r', ' ')
                .replace('\n', ' ')
                .trim()
                .ifEmpty { entry.text }
            mutableLines[lineIndex] = "${entry.wrapPrefix}$singleLine${entry.wrapSuffix}"
        }

        val joined = buildString {
            for (i in mutableLines.indices) {
                append(mutableLines[i])
                if (i < split.lineEndings.size) {
                    append(split.lineEndings[i])
                }
            }
        }
        return cleanupTxtSeparators(joined)
    }

    private val BLOCK_SEPARATOR_REGEX = Regex("""^-{9}\d+$""")
    private val REPEATED_DASHES_LINE_REGEX = Regex("""^-{2,}$""")
    private val LONE_DASH_LINE_REGEX = Regex("""^-$""")

    /**
     * Cleans `.txt` block separators for `translate.saveeditonline.com` compatibility:
     * - Strips blank lines or tab-only lines immediately before `---------N`.
     * - Replaces repeated dash lines (`---`) inside blocks with `=`.
     * - Replaces a lone `-` line with an em-dash `—`.
     */
    fun cleanupTxtSeparators(text: String): String {
        if (!text.contains("---------")) return text
        val split = splitPreservingLines(text)
        val outLines = mutableListOf<String>()
        val outEndings = mutableListOf<String>()

        for (i in split.lines.indices) {
            val line = split.lines[i]
            val trimmed = line.trim()
            val ending = split.lineEndings.getOrNull(i) ?: ""
            if (BLOCK_SEPARATOR_REGEX.matches(trimmed)) {
                // Drop blank / tab-only lines immediately before the separator
                while (outLines.isNotEmpty() && outLines.last().trim().isEmpty()) {
                    outLines.removeAt(outLines.lastIndex)
                    if (outEndings.isNotEmpty()) outEndings.removeAt(outEndings.lastIndex)
                }
                outLines.add(trimmed)
                outEndings.add(ending)
            } else if (REPEATED_DASHES_LINE_REGEX.matches(trimmed)) {
                outLines.add("=".repeat(trimmed.length))
                outEndings.add(ending)
            } else if (LONE_DASH_LINE_REGEX.matches(trimmed)) {
                outLines.add("—")
                outEndings.add(ending)
            } else {
                outLines.add(line)
                outEndings.add(ending)
            }
        }

        return buildString {
            for (i in outLines.indices) {
                append(outLines[i])
                if (i < outEndings.size) append(outEndings[i])
            }
        }
    }

    /**
     * Collects compact speaker tags and dialogue context snippets from plain .txt files
     * so the automatic pre-pass Auto-Glossary works even for .txt-only translation sessions.
     */
    fun collectGlossarySamples(files: List<Pair<String, String>>): GlossaryScanPayload {
        val speakerTags = linkedSetOf<String>()
        val contextSnippets = mutableListOf<String>()
        val maxTags = 40
        val maxSnippets = 65

        for ((fileName, rawText) in files) {
            if (!isTxtFile(fileName)) continue
            val clean = stripBom(rawText)
            if (clean.isBlank()) continue

            val lines = splitPreservingLines(clean).lines
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.none { it.isLetter() }) continue

                val tagMatch = NAME_BOX_REGEX.find(line)
                if (tagMatch != null && speakerTags.size < maxTags) {
                    val inner = tagMatch.groupValues[1].trim()
                    if (inner.any { it.isLetter() }) {
                        speakerTags.add(tagMatch.value)
                    }
                }

                val speakerMatch = SPEAKER_LINE_REGEX.matchEntire(line)
                val speaker = speakerMatch?.groupValues?.getOrNull(1)?.trim()
                if (!speaker.isNullOrEmpty() && !speaker.contains("http", ignoreCase = true) &&
                    speaker.length <= 24 && speakerTags.size < maxTags
                ) {
                    speakerTags.add(speaker)
                }

                if (contextSnippets.size < maxSnippets) {
                    val hasActorRef = ACTOR_VAR_REGEX.containsMatchIn(line)
                    val hasGenderCue = GENDER_CUE_REGEX.containsMatchIn(line)
                    if (hasActorRef || hasGenderCue || tagMatch != null || speakerMatch != null) {
                        contextSnippets.add(line.take(150))
                    }
                }

                if (contextSnippets.size >= maxSnippets && speakerTags.size >= maxTags) {
                    break
                }
            }
        }

        return GlossaryScanPayload(
            actorHints = emptyList(),
            placeNames = emptyList(),
            speakerTags = speakerTags.toList(),
            contextSnippets = contextSnippets
        )
    }

    private data class SplitText(
        val lines: List<String>,
        val lineEndings: List<String>
    )

    private fun splitPreservingLines(text: String): SplitText {
        val lines = mutableListOf<String>()
        val endings = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\r') {
                lines.add(text.substring(start, i))
                if (i + 1 < text.length && text[i + 1] == '\n') {
                    endings.add("\r\n")
                    i += 2
                } else {
                    endings.add("\r")
                    i++
                }
                start = i
            } else if (ch == '\n') {
                lines.add(text.substring(start, i))
                endings.add("\n")
                i++
                start = i
            } else {
                i++
            }
        }
        lines.add(text.substring(start))
        return SplitText(lines = lines, lineEndings = endings)
    }
}
