package com.example.engine

import android.util.Log
import com.example.data.ExtractedEntry
import com.example.data.Grouped401Block
import com.example.data.JsonPathSegment
import org.json.JSONArray
import org.json.JSONObject

/**
 * Strict, deterministic RPG Maker MV JSON extractor and injector.
 * Only touches known safe player-visible text fields and event dialogue/choice commands.
 * Consecutive code=401 (Show Text) lines with the same indent are merged into one
 * multi-line block so Arabic sentences keep natural flow, then safely split back.
 * Preserves notetags, plugin commands, script calls, comments, filenames, IDs, and nulls.
 */
object RpgmJsonParser {

    private const val TAG = "RpgmJsonParser"
    private val SKIPPED_FILES = setOf("animations.json", "tilesets.json")

    private val DATABASE_FILES = setOf(
        "actors.json",
        "classes.json",
        "skills.json",
        "items.json",
        "weapons.json",
        "armors.json",
        "enemies.json",
        "states.json"
    )

    private val DATABASE_SAFE_FIELDS = listOf(
        "name",
        "description",
        "nickname",
        "profile",
        "message1",
        "message2",
        "message3",
        "message4"
    )

    private val SYSTEM_STRING_ARRAY_FIELDS = listOf(
        "elements",
        "skillTypes",
        "weaponTypes",
        "armorTypes",
        "equipTypes"
    )

    private val SYSTEM_TERMS_SECTIONS = listOf("basic", "commands", "params")

    private val MAP_FILE_REGEX = Regex("^map\\d+\\.json$", RegexOption.IGNORE_CASE)

    // Player-visible hover labels inside common RPG Maker MV mouse cursor plugin comments.
    private val MOUSE_TAG_LABEL_REGEX = Regex(
        "^(\\s*<mouse\\s+(?:talk|touch|exit)\\s+(?:\\d+\\s+\\d+\\s+)?)([^<>]+?)(\\s*>\\s*)$",
        RegexOption.IGNORE_CASE
    )
    private val MOUSE_NAME_LABEL_REGEX = Regex(
        "^(\\s*MOUSE\\s+NAME\\s+)(.+?)(\\s*)$",
        RegexOption.IGNORE_CASE
    )

    // Player-visible toast notifications inside Notify: plugin commands (code=356).
    private val NOTIFY_PLUGIN_CMD_REGEX = Regex(
        "^(\\s*Notify:\\s*)(.+?)(\\s*)$",
        RegexOption.IGNORE_CASE
    )

    fun shouldSkipFile(fileName: String): Boolean {
        val lower = fileName.lowercase()
        if (!lower.endsWith(".json")) return true
        return lower in SKIPPED_FILES
    }

    fun extractEntries(fileName: String, rawJson: String): List<ExtractedEntry> {
        if (shouldSkipFile(fileName)) return emptyList()
        val cleanJson = stripBom(rawJson).trim()
        if (cleanJson.isEmpty()) return emptyList()

        val lower = fileName.lowercase()
        val entries = mutableListOf<ExtractedEntry>()

        fun addEntry(
            text: String,
            path: List<JsonPathSegment>,
            grouped401: Grouped401Block? = null,
            wrapPrefix: String = "",
            wrapSuffix: String = ""
        ) {
            entries.add(
                ExtractedEntry(
                    id = entries.size,
                    text = text,
                    path = path,
                    grouped401 = grouped401,
                    wrapPrefix = wrapPrefix,
                    wrapSuffix = wrapSuffix
                )
            )
        }

        try {
            when {
                lower in DATABASE_FILES -> {
                    val root = JSONArray(cleanJson)
                    for (i in 0 until root.length()) {
                        val obj = root.optJSONObject(i) ?: continue
                        val basePath = listOf(JsonPathSegment.Index(i))
                        for (field in DATABASE_SAFE_FIELDS) {
                            val value = obj.opt(field)
                            if (value is String && value.isNotBlank()) {
                                addEntry(value, basePath + JsonPathSegment.Key(field), null)
                            }
                        }
                    }
                }

                lower == "system.json" -> {
                    val root = JSONObject(cleanJson)
                    for (field in listOf("gameTitle", "currencyUnit")) {
                        val value = root.opt(field)
                        if (value is String && value.isNotBlank()) {
                            addEntry(value, listOf(JsonPathSegment.Key(field)), null)
                        }
                    }
                    for (arrayField in SYSTEM_STRING_ARRAY_FIELDS) {
                        val arr = root.optJSONArray(arrayField) ?: continue
                        extractStringArray(arr, listOf(JsonPathSegment.Key(arrayField)), ::addEntry)
                    }
                    val terms = root.optJSONObject("terms")
                    if (terms != null) {
                        val termsPath = listOf(JsonPathSegment.Key("terms"))
                        for (section in SYSTEM_TERMS_SECTIONS) {
                            val arr = terms.optJSONArray(section) ?: continue
                            extractStringArray(
                                arr,
                                termsPath + JsonPathSegment.Key(section),
                                ::addEntry
                            )
                        }
                        val messages = terms.optJSONObject("messages")
                        if (messages != null) {
                            val msgPath = termsPath + JsonPathSegment.Key("messages")
                            val keys = messages.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                val value = messages.opt(key)
                                if (value is String && value.isNotBlank()) {
                                    addEntry(value, msgPath + JsonPathSegment.Key(key), null)
                                }
                            }
                        }
                    }
                }

                lower == "mapinfos.json" -> {
                    val root = JSONArray(cleanJson)
                    for (i in 0 until root.length()) {
                        val obj = root.optJSONObject(i) ?: continue
                        val name = obj.opt("name")
                        if (name is String && name.isNotBlank()) {
                            addEntry(
                                name,
                                listOf(JsonPathSegment.Index(i), JsonPathSegment.Key("name")),
                                null
                            )
                        }
                    }
                }

                MAP_FILE_REGEX.matches(lower) -> {
                    val root = JSONObject(cleanJson)
                    val displayName = root.opt("displayName")
                    if (displayName is String && displayName.isNotBlank()) {
                        addEntry(displayName, listOf(JsonPathSegment.Key("displayName")), null)
                    }
                    val events = root.optJSONArray("events") ?: return entries
                    for (eIdx in 0 until events.length()) {
                        val eventObj = events.optJSONObject(eIdx) ?: continue
                        val pages = eventObj.optJSONArray("pages") ?: continue
                        for (pIdx in 0 until pages.length()) {
                            val pageObj = pages.optJSONObject(pIdx) ?: continue
                            val list = pageObj.optJSONArray("list") ?: continue
                            val listPath = listOf(
                                JsonPathSegment.Key("events"),
                                JsonPathSegment.Index(eIdx),
                                JsonPathSegment.Key("pages"),
                                JsonPathSegment.Index(pIdx),
                                JsonPathSegment.Key("list")
                            )
                            extractEventCommandList(list, listPath, entries)
                        }
                    }
                }

                lower == "commonevents.json" -> {
                    val root = JSONArray(cleanJson)
                    for (i in 0 until root.length()) {
                        val eventObj = root.optJSONObject(i) ?: continue
                        val list = eventObj.optJSONArray("list") ?: continue
                        val listPath = listOf(
                            JsonPathSegment.Index(i),
                            JsonPathSegment.Key("list")
                        )
                        extractEventCommandList(list, listPath, entries)
                    }
                }

                lower == "troops.json" -> {
                    val root = JSONArray(cleanJson)
                    for (tIdx in 0 until root.length()) {
                        val troopObj = root.optJSONObject(tIdx) ?: continue
                        val pages = troopObj.optJSONArray("pages") ?: continue
                        for (pIdx in 0 until pages.length()) {
                            val pageObj = pages.optJSONObject(pIdx) ?: continue
                            val list = pageObj.optJSONArray("list") ?: continue
                            val listPath = listOf(
                                JsonPathSegment.Index(tIdx),
                                JsonPathSegment.Key("pages"),
                                JsonPathSegment.Index(pIdx),
                                JsonPathSegment.Key("list")
                            )
                            extractEventCommandList(list, listPath, entries)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse $fileName", e)
            return emptyList()
        }

        return entries
    }

    /**
     * Re-injects translated strings into a fresh parse (deep clone) of the original JSON.
     * For grouped code=401 blocks, splits multi-line translations back into original slots
     * (padding with "" when shorter or appending extra code=401 commands when longer).
     */
    fun injectTranslations(
        originalJson: String,
        entries: List<ExtractedEntry>,
        translatedMap: Map<Int, String>
    ): String {
        val cleanJson = stripBom(originalJson)
        val trimmed = cleanJson.trim()
        if (trimmed.isEmpty() || entries.isEmpty()) return cleanJson

        val root: Any = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> JSONObject(trimmed)
            else -> return cleanJson
        }

        // 1. Apply non-grouped entries directly (re-wrapping plugin label delimiters when present)
        for (entry in entries) {
            if (entry.grouped401 != null) continue
            val translated = translatedMap[entry.id] ?: continue
            val finalValue = if (entry.wrapPrefix.isNotEmpty() || entry.wrapSuffix.isNotEmpty()) {
                val cleaned = if (entry.wrapPrefix.trimStart().startsWith("<")) {
                    translated.replace('\r', ' ').replace('\n', ' ')
                        .replace('<', ' ').replace('>', ' ').trim()
                } else {
                    translated.replace('\r', ' ').replace('\n', ' ').trim()
                }
                val safeLabel = cleaned.ifEmpty { entry.text }
                "${entry.wrapPrefix}$safeLabel${entry.wrapSuffix}"
            } else {
                translated
            }
            setValueAtPath(root, entry.path, finalValue)
        }

        // 2. Rebuild any command lists containing grouped 401/405 blocks cleanly in one pass
        val groupedByList = entries
            .filter { it.grouped401 != null && translatedMap.containsKey(it.id) }
            .groupBy { it.grouped401!!.listPath }

        for ((listPath, blockEntries) in groupedByList) {
            val originalList = getNodeAtPath(root, listPath) as? JSONArray ?: continue
            val blocksByStart = blockEntries.associateBy { it.grouped401!!.startIndex }
            val rebuilt = JSONArray()
            var idx = 0
            while (idx < originalList.length()) {
                val entry = blocksByStart[idx]
                if (entry == null) {
                    rebuilt.put(originalList.opt(idx))
                    idx++
                } else {
                    val block = entry.grouped401!!
                    val cmdCode = originalList.optJSONObject(idx)?.optInt("code", 401) ?: 401
                    val translatedRaw = translatedMap[entry.id] ?: ""
                    val lines = translatedRaw.replace("\r\n", "\n").replace("\r", "\n").split('\n')

                    // Fill original slots (pad with empty string if translation has fewer lines)
                    for (slot in 0 until block.count) {
                        val originalCmd = originalList.optJSONObject(idx + slot)
                        val lineText = lines.getOrNull(slot) ?: ""
                        if (originalCmd != null) {
                            val params = originalCmd.optJSONArray("parameters") ?: JSONArray()
                            params.put(0, lineText)
                            originalCmd.put("parameters", params)
                            rebuilt.put(originalCmd)
                        } else {
                            rebuilt.put(createTextCommand(cmdCode, block.indent, lineText))
                        }
                    }

                    // Safely append extra commands if translation has more lines than original
                    if (lines.size > block.count) {
                        for (extra in block.count until lines.size) {
                            rebuilt.put(createTextCommand(cmdCode, block.indent, lines[extra]))
                        }
                    }

                    idx += block.count
                }
            }
            setValueAtPath(root, listPath, rebuilt)
        }

        return when (root) {
            is JSONArray -> root.toString()
            is JSONObject -> root.toString()
            else -> cleanJson
        }
    }

    private fun createTextCommand(code: Int, indent: Int, text: String): JSONObject {
        return JSONObject()
            .put("code", code)
            .put("indent", indent)
            .put("parameters", JSONArray().put(text))
    }

    private fun extractStringArray(
        arr: JSONArray,
        basePath: List<JsonPathSegment>,
        addEntry: (String, List<JsonPathSegment>, Grouped401Block?) -> Unit
    ) {
        for (i in 0 until arr.length()) {
            val value = arr.opt(i)
            if (value is String && value.isNotBlank()) {
                addEntry(value, basePath + JsonPathSegment.Index(i), null)
            }
        }
    }

    private fun extractEventCommandList(
        list: JSONArray,
        listPath: List<JsonPathSegment>,
        entries: MutableList<ExtractedEntry>
    ) {
        fun addEntry(
            text: String,
            path: List<JsonPathSegment>,
            grouped401: Grouped401Block? = null,
            wrapPrefix: String = "",
            wrapSuffix: String = ""
        ) {
            entries.add(
                ExtractedEntry(
                    id = entries.size,
                    text = text,
                    path = path,
                    grouped401 = grouped401,
                    wrapPrefix = wrapPrefix,
                    wrapSuffix = wrapSuffix
                )
            )
        }

        var cmdIdx = 0
        while (cmdIdx < list.length()) {
            val cmdObj = list.optJSONObject(cmdIdx)
            if (cmdObj == null) {
                cmdIdx++
                continue
            }
            val code = cmdObj.optInt("code", -1)
            val params = cmdObj.optJSONArray("parameters")
            if (params == null) {
                cmdIdx++
                continue
            }

            when (code) {
                101 -> {
                    // Show Text header: in MZ or MV speaker-name extensions, parameters[4] holds the speaker name
                    if (params.length() > 4) {
                        val speaker = params.opt(4)
                        if (speaker is String && speaker.isNotBlank()) {
                            val path = listPath + listOf(
                                JsonPathSegment.Index(cmdIdx),
                                JsonPathSegment.Key("parameters"),
                                JsonPathSegment.Index(4)
                            )
                            addEntry(speaker, path, null)
                        }
                    }
                    cmdIdx++
                }

                401, 405 -> {
                    // Merge contiguous code=401 (Show Text) or code=405 (Scrolling Text) sharing indent
                    val blockIndent = cmdObj.optInt("indent", 0)
                    val startIdx = cmdIdx
                    val lines = mutableListOf<String>()

                    while (cmdIdx < list.length()) {
                        val candidate = list.optJSONObject(cmdIdx) ?: break
                        if (candidate.optInt("code", -1) != code) break
                        if (candidate.optInt("indent", 0) != blockIndent) break
                        val cParams = candidate.optJSONArray("parameters") ?: break
                        val lineText = cParams.opt(0) as? String ?: break
                        lines.add(lineText)
                        cmdIdx++
                    }

                    if (lines.isNotEmpty()) {
                        val merged = lines.joinToString("\n")
                        if (merged.isNotBlank()) {
                            val block = Grouped401Block(
                                listPath = listPath,
                                startIndex = startIdx,
                                count = lines.size,
                                indent = blockIndent
                            )
                            val firstPath = listPath + listOf(
                                JsonPathSegment.Index(startIdx),
                                JsonPathSegment.Key("parameters"),
                                JsonPathSegment.Index(0)
                            )
                            addEntry(merged, firstPath, block)
                        }
                    } else {
                        cmdIdx++
                    }
                }

                102 -> {
                    // Show Choices: parameters[0] is array of choice strings
                    val choices = params.optJSONArray(0)
                    if (choices != null) {
                        val choicesPath = listPath + listOf(
                            JsonPathSegment.Index(cmdIdx),
                            JsonPathSegment.Key("parameters"),
                            JsonPathSegment.Index(0)
                        )
                        for (cIdx in 0 until choices.length()) {
                            val choiceText = choices.opt(cIdx)
                            if (choiceText is String && choiceText.isNotBlank()) {
                                addEntry(choiceText, choicesPath + JsonPathSegment.Index(cIdx), null)
                            }
                        }
                    }
                    cmdIdx++
                }

                320, 324, 325 -> {
                    // Change Actor Name (320), Nickname (324), Profile (325): parameters[1] is player-visible string
                    if (params.length() > 1) {
                        val value = params.opt(1)
                        if (value is String && value.isNotBlank()) {
                            val path = listPath + listOf(
                                JsonPathSegment.Index(cmdIdx),
                                JsonPathSegment.Key("parameters"),
                                JsonPathSegment.Index(1)
                            )
                            addEntry(value, path, null)
                        }
                    }
                    cmdIdx++
                }

                108 -> {
                    // Only extract player-visible hover labels from mouse-cursor plugin comments
                    val comment = params.opt(0) as? String
                    if (comment != null) {
                        val match = extractMousePluginLabel(comment)
                        if (match != null) {
                            val path = listPath + listOf(
                                JsonPathSegment.Index(cmdIdx),
                                JsonPathSegment.Key("parameters"),
                                JsonPathSegment.Index(0)
                            )
                            addEntry(
                                text = match.label,
                                path = path,
                                grouped401 = null,
                                wrapPrefix = match.prefix,
                                wrapSuffix = match.suffix
                            )
                        }
                    }
                    cmdIdx++
                }

                356 -> {
                    // Only extract player-visible toast messages from Notify: plugin commands
                    val pluginCmd = params.opt(0) as? String
                    if (pluginCmd != null) {
                        val match = extractNotifyPluginMessage(pluginCmd)
                        if (match != null) {
                            val path = listPath + listOf(
                                JsonPathSegment.Index(cmdIdx),
                                JsonPathSegment.Key("parameters"),
                                JsonPathSegment.Index(0)
                            )
                            addEntry(
                                text = match.label,
                                path = path,
                                grouped401 = null,
                                wrapPrefix = match.prefix,
                                wrapSuffix = match.suffix
                            )
                        }
                    }
                    cmdIdx++
                }

                else -> {
                    // Strictly ignore 355/655 (scripts), non-Notify 356/357 (plugin commands), 408 (comment continuations), 402 (choice branch mirror), etc.
                    cmdIdx++
                }
            }
        }
    }

    private data class WrappedLabelMatch(
        val prefix: String,
        val label: String,
        val suffix: String
    )

    private fun extractMousePluginLabel(comment: String): WrappedLabelMatch? {
        val m = MOUSE_TAG_LABEL_REGEX.matchEntire(comment)
            ?: MOUSE_NAME_LABEL_REGEX.matchEntire(comment)
            ?: return null
        return buildWrappedMatch(m)
    }

    private fun extractNotifyPluginMessage(pluginCmd: String): WrappedLabelMatch? {
        val m = NOTIFY_PLUGIN_CMD_REGEX.matchEntire(pluginCmd) ?: return null
        return buildWrappedMatch(m)
    }

    private fun buildWrappedMatch(match: MatchResult): WrappedLabelMatch? {
        val prefixRaw = match.groupValues[1]
        val labelRaw = match.groupValues[2]
        val suffixRaw = match.groupValues[3]
        val trimmedLabel = labelRaw.trim()
        if (trimmedLabel.isEmpty() || trimmedLabel.none { it.isLetter() }) return null
        val leadingWs = labelRaw.takeWhile { it.isWhitespace() }
        val trailingWs = labelRaw.takeLastWhile { it.isWhitespace() }
        return WrappedLabelMatch(
            prefix = prefixRaw + leadingWs,
            label = trimmedLabel,
            suffix = trailingWs + suffixRaw
        )
    }

    private fun getNodeAtPath(root: Any, path: List<JsonPathSegment>): Any? {
        var current: Any? = root
        for (seg in path) {
            current = when (seg) {
                is JsonPathSegment.Key -> (current as? JSONObject)?.opt(seg.name)
                is JsonPathSegment.Index -> (current as? JSONArray)?.opt(seg.index)
            }
            if (current == null) return null
        }
        return current
    }

    private fun setValueAtPath(root: Any, path: List<JsonPathSegment>, value: Any) {
        if (path.isEmpty()) return
        var current: Any? = root
        for (i in 0 until path.lastIndex) {
            val seg = path[i]
            current = when (seg) {
                is JsonPathSegment.Key -> (current as? JSONObject)?.opt(seg.name)
                is JsonPathSegment.Index -> (current as? JSONArray)?.opt(seg.index)
            }
            if (current == null) return
        }
        when (val last = path.last()) {
            is JsonPathSegment.Key -> (current as? JSONObject)?.put(last.name, value)
            is JsonPathSegment.Index -> (current as? JSONArray)?.put(last.index, value)
        }
    }

    private fun stripBom(text: String): String =
        if (text.startsWith("\uFEFF")) text.substring(1) else text
}
