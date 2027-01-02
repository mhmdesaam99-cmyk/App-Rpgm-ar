package com.example.engine

import android.util.Log
import com.example.data.ExtractedEntry
import com.example.data.Grouped401Block
import com.example.data.JsonPathSegment
import com.example.data.ParseResult
import com.example.data.SyncTargetPath
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class GlossaryActorHint(
    val id: Int,
    val name: String,
    val profile: String
)

data class GlossaryScanPayload(
    val actorHints: List<GlossaryActorHint>,
    val placeNames: List<String>,
    val speakerTags: List<String>,
    val contextSnippets: List<String>
) {
    fun isEmpty(): Boolean =
        actorHints.isEmpty() && placeNames.isEmpty() && speakerTags.isEmpty() && contextSnippets.isEmpty()
}

/**
 * Strict, deterministic RPG Maker MV/MZ JSON extractor and injector.
 * - Strips UTF-8 BOM before parsing.
 * - Supports suffixed filenames such as Map001-En.json, Actors_EN.json, System-ja.json, etc.
 * - Never swallows JSON parse errors as "no text": returns explicit ParseResult.Error.
 * - Groups consecutive code=401/405 lines sharing indent with speaker context from code=101.
 * - Keeps code=402 choice branch labels synced with translated code=102 options where safe.
 * - Strictly preserves notetags, plugin commands (except Notify: toasts), and scripts (unless
 *   the user explicitly enables optional .setName("...") translation).
 */
object RpgmJsonParser {

    private const val TAG = "RpgmJsonParser"

    private val SKIPPED_BASE_NAMES = setOf(
        "animations",
        "battlehud",
        "dataex",
        "doodads",
        "maphud",
        "notes",
        "tilesets",
        "windows",
        "package"
    )

    private val HELP_DESCRIPTION_BASE_NAMES = setOf(
        "classes",
        "skills",
        "items",
        "weapons",
        "armors"
    )

    private val HELP_DESCRIPTION_TAG_REGEX = Regex(
        """(<Help\s+Description>\s*)([\s\S]*?)(\s*</Help\s+Description>)""",
        RegexOption.IGNORE_CASE
    )

    private val DATABASE_BASE_NAMES = setOf(
        "actors",
        "classes",
        "skills",
        "items",
        "weapons",
        "armors",
        "enemies",
        "states"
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

    // Flexible matching supporting suffixes like Map001-En.json, Map006_EN.json, Map001 (1).json
    private val MAP_FILE_REGEX = Regex("^map\\d+(?:[-_.\\s].*)?\\.json$", RegexOption.IGNORE_CASE)
    private val COMMON_EVENTS_FILE_REGEX = Regex(
        "^commonevents(?:[-_.\\s()a-z0-9].*)?\\.json$",
        RegexOption.IGNORE_CASE
    )
    private val KNOWN_BASE_REGEX = Regex(
        "^(actors|classes|skills|items|weapons|armors|enemies|states|system|mapinfos|commonevents|troops|animations|battlehud|dataex|doodads|maphud|notes|tilesets|windows|package)(?:[-_.\\s].*)?\\.json$",
        RegexOption.IGNORE_CASE
    )

    // Player-visible toast notifications inside Notify: / Notify:: plugin commands (code=356).
    private val NOTIFY_PLUGIN_CMD_REGEX = Regex(
        "^(\\s*Notify::?\\s*)(.+?)(\\s*)$",
        RegexOption.IGNORE_CASE
    )

    // Player-visible PopUp Icon plugin command labels (code=356).
    // Extracts ONLY the text word (e.g. "Reading" from "PopUp Icon -1 189 Reading+1 0 1" or "XP"
    // from "PopUp Icon -1 116 XP 80 1"), keeping all numbers, +1/-1 modifiers, and coordinates untouched.
    private val POPUP_ICON_CMD_REGEX = Regex(
        "^(\\s*PopUp\\s*Icon\\s+(?:(?:-?\\d+|true|false|\\\\v\\[\\d+])\\s+)+)([A-Za-z][A-Za-z _'-]*?)([+-]\\d+(?:\\s+.*)?|\\s+(?:-?\\d+|true|false|\\\\v\\[\\d+]).*|\\s*)$",
        RegexOption.IGNORE_CASE
    )

    // Optional whitelisted display-name / player-facing message calls inside script commands (code=355/655), OFF by default.
    private val SCRIPT_SET_NAME_REGEX = Regex(
        "(.*\\.setName\\(\\s*([\"']))([^\"'\\\\]*(?:\\\\.[^\"'\\\\]*)*)(\\2\\s*\\).*)"
    )
    private val SCRIPT_VAR_TEXT_REGEX = Regex(
        "(^\\s*(?:var|let|const)\\s+(?:text|msg|message)\\s*=\\s*([\"']))([^\"'\\\\]*(?:\\\\.[^\"'\\\\]*)*)(\\2\\s*;?\\s*$)"
    )
    private val SCRIPT_NOTIFICATION_ADD_REGEX = Regex(
        "(.*\\bNotification\\.add\\(\\s*([\"']))([^\"'\\\\]*(?:\\\\.[^\"'\\\\]*)*)(\\2\\s*(?:,.*)?\\).*)"
    )

    // Speaker tag at the start of dialogue lines (e.g. \n<\n[1]>, \nd<Soldier>, \nt<Mercenary>)
    private val NAME_BOX_REGEX = Regex("\\\\n[dt]?<([^>]+)>", RegexOption.IGNORE_CASE)
    private val ACTOR_VAR_REGEX = Regex("\\\\n\\[\\d+]", RegexOption.IGNORE_CASE)

    fun normalizeBaseName(fileName: String): String {
        val clean = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
        val match = KNOWN_BASE_REGEX.matchEntire(clean)
        if (match != null) return match.groupValues[1].lowercase()
        if (COMMON_EVENTS_FILE_REGEX.matches(clean)) return "commonevents"
        if (MAP_FILE_REGEX.matches(clean)) return "map"
        return clean.removeSuffix(".json").lowercase()
    }

    fun shouldSkipFile(fileName: String): Boolean {
        val clean = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
        val lower = clean.lowercase()
        if (!lower.endsWith(".json")) return true
        return normalizeBaseName(clean) in SKIPPED_BASE_NAMES
    }

    fun stripBom(text: String): String {
        var result = text
        if (result.startsWith("\uFEFF")) {
            result = result.substring(1)
        }
        return result
    }

    /**
     * Convenience extractor returning an empty list when skipped or on error.
     * Prefer [parseEntries] for diagnostics-aware flows.
     */
    fun extractEntries(
        fileName: String,
        rawJson: String,
        includeScriptSetNames: Boolean = false,
        genderRegistry: SpeakerGenderDetector.GenderRegistry = SpeakerGenderDetector.DEFAULT_REGISTRY
    ): List<ExtractedEntry> = when (
        val res = parseEntries(fileName, rawJson, includeScriptSetNames, genderRegistry)
    ) {
        is ParseResult.Success -> res.entries
        is ParseResult.NoText, is ParseResult.Error -> emptyList()
    }

    /**
     * Diagnostics-aware parser distinguishing valid empty/skipped files from real JSON or
     * structural errors.
     */
    fun parseEntries(
        fileName: String,
        rawJson: String,
        includeScriptSetNames: Boolean = false,
        genderRegistry: SpeakerGenderDetector.GenderRegistry = SpeakerGenderDetector.DEFAULT_REGISTRY
    ): ParseResult {
        val lower = fileName.substringAfterLast('/').substringAfterLast('\\').trim().lowercase()
        if (!lower.endsWith(".json")) return ParseResult.NoText
        val baseName = normalizeBaseName(fileName)
        if (baseName in SKIPPED_BASE_NAMES) return ParseResult.NoText

        val cleanJson = stripBom(rawJson).trim()
        if (cleanJson.isEmpty()) {
            return ParseResult.Error("الملف فارغ (0 بايت بعد إزالة المسافات)")
        }

        val entries = mutableListOf<ExtractedEntry>()

        fun addEntry(
            text: String,
            path: List<JsonPathSegment>,
            grouped401: Grouped401Block? = null,
            wrapPrefix: String = "",
            wrapSuffix: String = "",
            speakerContext: String? = null,
            contextTag: String? = null,
            syncPaths: List<SyncTargetPath> = emptyList(),
            isScriptLiteral: Boolean = false,
            speakerGender: String? = null,
            listenerGender: String? = null
        ) {
            entries.add(
                ExtractedEntry(
                    id = entries.size,
                    text = text,
                    path = path,
                    grouped401 = grouped401,
                    wrapPrefix = wrapPrefix,
                    wrapSuffix = wrapSuffix,
                    speakerContext = speakerContext,
                    contextTag = contextTag,
                    syncPaths = syncPaths,
                    isScriptLiteral = isScriptLiteral,
                    speakerGender = speakerGender,
                    listenerGender = listenerGender
                )
            )
        }

        try {
            when {
                baseName in DATABASE_BASE_NAMES -> {
                    if (!cleanJson.startsWith("[")) {
                        return ParseResult.Error("بنية غير متوقعة: يجب أن يبدأ ملف قاعدة البيانات بمصفوفة [ ]")
                    }
                    val root = JSONArray(cleanJson)
                    for (i in 0 until root.length()) {
                        val obj = root.optJSONObject(i) ?: continue
                        val basePath = listOf(JsonPathSegment.Index(i))
                        val label = obj.optString("name").takeIf { it.isNotBlank() }
                        for (field in DATABASE_SAFE_FIELDS) {
                            val value = obj.opt(field)
                            if (value is String && value.isNotBlank()) {
                                val actorGender = if (baseName == "actors") {
                                    genderRegistry.lookupActorId(obj.optInt("id", i))?.apiValue
                                } else null
                                addEntry(
                                    text = value,
                                    path = basePath + JsonPathSegment.Key(field),
                                    speakerContext = if (baseName == "actors" && label != null) "Actor[$i]:$label" else null,
                                    contextTag = "$baseName.$field",
                                    speakerGender = actorGender
                                )
                            }
                        }
                        // Extract ONLY <Help Description> inner text from note in allowed DB files
                        if (baseName in HELP_DESCRIPTION_BASE_NAMES) {
                            val note = obj.opt("note") as? String
                            if (!note.isNullOrBlank()) {
                                val match = HELP_DESCRIPTION_TAG_REGEX.find(note)
                                if (match != null) {
                                    val inner = match.groupValues[2].trim()
                                    if (inner.isNotEmpty() && inner.any { it.isLetter() }) {
                                        val prefix = note.substring(0, match.range.first) + match.groupValues[1]
                                        val suffix = match.groupValues[3] + note.substring(match.range.last + 1)
                                        addEntry(
                                            text = inner,
                                            path = basePath + JsonPathSegment.Key("note"),
                                            wrapPrefix = prefix,
                                            wrapSuffix = suffix,
                                            contextTag = "$baseName.helpDescription"
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                baseName == "system" -> {
                    if (!cleanJson.startsWith("{")) {
                        return ParseResult.Error("بنية غير متوقعة: يجب أن يبدأ ملف System.json بكائن { }")
                    }
                    val root = JSONObject(cleanJson)
                    for (field in listOf("gameTitle", "currencyUnit")) {
                        val value = root.opt(field)
                        if (value is String && value.isNotBlank()) {
                            addEntry(
                                text = value,
                                path = listOf(JsonPathSegment.Key(field)),
                                contextTag = "system.$field"
                            )
                        }
                    }
                    for (arrayField in SYSTEM_STRING_ARRAY_FIELDS) {
                        val arr = root.optJSONArray(arrayField) ?: continue
                        extractStringArray(arr, listOf(JsonPathSegment.Key(arrayField)), "system.$arrayField", ::addEntry)
                    }
                    val terms = root.optJSONObject("terms")
                    if (terms != null) {
                        val termsPath = listOf(JsonPathSegment.Key("terms"))
                        for (section in SYSTEM_TERMS_SECTIONS) {
                            val arr = terms.optJSONArray(section) ?: continue
                            extractStringArray(arr, termsPath + JsonPathSegment.Key(section), "system.terms.$section", ::addEntry)
                        }
                        val messages = terms.optJSONObject("messages")
                        if (messages != null) {
                            val msgPath = termsPath + JsonPathSegment.Key("messages")
                            val keys = messages.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                val value = messages.opt(key)
                                if (value is String && value.isNotBlank()) {
                                    addEntry(
                                        text = value,
                                        path = msgPath + JsonPathSegment.Key(key),
                                        contextTag = "system.terms.messages.$key"
                                    )
                                }
                            }
                        }
                    }
                }

                baseName == "mapinfos" -> {
                    if (!cleanJson.startsWith("[")) {
                        return ParseResult.Error("بنية غير متوقعة: يجب أن يبدأ ملف MapInfos.json بمصفوفة [ ]")
                    }
                    val root = JSONArray(cleanJson)
                    for (i in 0 until root.length()) {
                        val obj = root.optJSONObject(i) ?: continue
                        val name = obj.opt("name")
                        if (name is String && name.isNotBlank()) {
                            addEntry(
                                text = name,
                                path = listOf(JsonPathSegment.Index(i), JsonPathSegment.Key("name")),
                                contextTag = "mapinfo.name"
                            )
                        }
                    }
                }

                MAP_FILE_REGEX.matches(lower) -> {
                    if (!cleanJson.startsWith("{")) {
                        return ParseResult.Error("بنية غير متوقعة: يجب أن يبدأ ملف الخريطة بكائن { }")
                    }
                    val root = JSONObject(cleanJson)
                    val displayName = root.opt("displayName")
                    if (displayName is String && displayName.isNotBlank()) {
                        addEntry(
                            text = displayName,
                            path = listOf(JsonPathSegment.Key("displayName")),
                            contextTag = "map.displayName"
                        )
                    }
                    val events = root.optJSONArray("events")
                        ?: return if (entries.isEmpty()) ParseResult.NoText else ParseResult.Success(entries)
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
                            extractEventCommandList(list, listPath, entries, includeScriptSetNames, genderRegistry)
                        }
                    }
                }

                baseName == "commonevents" -> {
                    if (!cleanJson.startsWith("[")) {
                        return ParseResult.Error("بنية غير متوقعة: يجب أن يبدأ ملف CommonEvents.json بمصفوفة [ ]")
                    }
                    val root = JSONArray(cleanJson)
                    for (i in 0 until root.length()) {
                        val eventObj = root.optJSONObject(i) ?: continue
                        val list = eventObj.optJSONArray("list") ?: continue
                        val listPath = listOf(
                            JsonPathSegment.Index(i),
                            JsonPathSegment.Key("list")
                        )
                        extractEventCommandList(list, listPath, entries, includeScriptSetNames, genderRegistry)
                    }
                }

                baseName == "troops" -> {
                    if (!cleanJson.startsWith("[")) {
                        return ParseResult.Error("بنية غير متوقعة: يجب أن يبدأ ملف Troops.json بمصفوفة [ ]")
                    }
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
                            extractEventCommandList(list, listPath, entries, includeScriptSetNames, genderRegistry)
                        }
                    }
                }

                else -> {
                    // Validate JSON syntax even for unrecognized files so corrupt JSON is surfaced honestly,
                    // and structurally recognize renamed CommonEvents arrays so they aren't hidden as empty.
                    when {
                        cleanJson.startsWith("[") -> {
                            val root = JSONArray(cleanJson)
                            if (isCommonEventsArray(root)) {
                                for (i in 0 until root.length()) {
                                    val eventObj = root.optJSONObject(i) ?: continue
                                    val list = eventObj.optJSONArray("list") ?: continue
                                    val listPath = listOf(
                                        JsonPathSegment.Index(i),
                                        JsonPathSegment.Key("list")
                                    )
                                    extractEventCommandList(list, listPath, entries, includeScriptSetNames, genderRegistry)
                                }
                            } else {
                                return ParseResult.NoText
                            }
                        }
                        cleanJson.startsWith("{") -> {
                            JSONObject(cleanJson)
                            return ParseResult.NoText
                        }
                        else -> return ParseResult.Error("محتوى JSON غير صالح")
                    }
                }
            }
        } catch (e: JSONException) {
            val detail = e.message?.take(220).orEmpty().ifBlank { "صيغة JSON غير صالحة" }
            Log.e(TAG, "JSON syntax error in $fileName: $detail", e)
            return ParseResult.Error("JSON غير صالح: $detail")
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Out of memory parsing $fileName", e)
            return ParseResult.Error("حجم الملف أكبر من الذاكرة المتاحة حالياً")
        } catch (e: Exception) {
            val detail = e.localizedMessage?.take(220).orEmpty().ifBlank { e.javaClass.simpleName }
            Log.e(TAG, "Failed to parse $fileName: $detail", e)
            return ParseResult.Error(detail)
        }

        return if (entries.isEmpty()) ParseResult.NoText else ParseResult.Success(entries)
    }

    private fun isCommonEventsArray(root: JSONArray): Boolean {
        for (i in 0 until root.length()) {
            val obj = root.optJSONObject(i) ?: continue
            if (obj.has("list") && obj.optJSONArray("list") != null && !obj.has("pages")) {
                return true
            }
        }
        return false
    }

    /**
     * Re-injects translated strings into a fresh parse of the original JSON.
     * - For wrapped plugin/script entries, restores delimiters safely and escapes JS quotes.
     * - For choice entries (code=102), also updates any synced code=402 choice branch labels.
     * - For grouped code=401/405 blocks, splits multi-line translations back into slots cleanly.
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

        // 1. Apply non-grouped entries directly (plus synced code=402 targets)
        for (entry in entries) {
            if (entry.grouped401 != null) continue
            val translated = translatedMap[entry.id] ?: continue
            val finalValue = when {
                entry.isScriptLiteral -> {
                    val escaped = escapeForJsQuote(
                        translated.replace('\r', ' ').replace('\n', ' ').trim(),
                        quoteChar = if (entry.wrapPrefix.endsWith("'")) '\'' else '"'
                    ).ifEmpty { entry.text }
                    "${entry.wrapPrefix}$escaped${entry.wrapSuffix}"
                }

                entry.wrapPrefix.isNotEmpty() || entry.wrapSuffix.isNotEmpty() -> {
                    val cleaned = if (entry.wrapPrefix.trimStart().startsWith("<")) {
                        translated.replace('\r', ' ').replace('\n', ' ')
                            .replace('<', ' ').replace('>', ' ').trim()
                    } else {
                        translated.replace('\r', ' ').replace('\n', ' ').trim()
                    }
                    val safeLabel = cleaned.ifEmpty { entry.text }
                    "${entry.wrapPrefix}$safeLabel${entry.wrapSuffix}"
                }

                else -> translated
            }
            setValueAtPath(root, entry.path, finalValue)

            // Keep safe code=402 choice branch mirror labels synced with code=102
            for (sync in entry.syncPaths) {
                setValueAtPath(root, sync.path, translated)
            }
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
                    val lines = splitTranslationIntoSlots(translatedRaw, block.count)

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

    /**
     * Collects compact samples from Actors, MapInfos, and Map files for the automatic
     * pre-pass glossary & gender detection step.
     */
    fun collectGlossarySamples(files: List<Pair<String, String>>): GlossaryScanPayload {
        val actorHints = mutableListOf<GlossaryActorHint>()
        val placeNames = linkedSetOf<String>()
        val speakerTags = linkedSetOf<String>()
        val contextSnippets = mutableListOf<String>()
        val maxSnippets = 65
        val maxActors = 60
        val maxPlaces = 40
        val maxTags = 40

        for ((fileName, rawJson) in files) {
            val base = normalizeBaseName(fileName)
            val clean = stripBom(rawJson).trim()
            if (clean.isEmpty()) continue
            try {
                when {
                    base == "actors" && clean.startsWith("[") -> {
                        val arr = JSONArray(clean)
                        for (i in 0 until arr.length()) {
                            if (actorHints.size >= maxActors) break
                            val obj = arr.optJSONObject(i) ?: continue
                            val id = obj.optInt("id", i)
                            val name = obj.optString("name").trim()
                            val profile = obj.optString("profile").trim().replace('\n', ' ').take(120)
                            if (name.isNotBlank()) {
                                actorHints.add(GlossaryActorHint(id = id, name = name, profile = profile))
                            }
                        }
                    }

                    base == "mapinfos" && clean.startsWith("[") -> {
                        val arr = JSONArray(clean)
                        for (i in 0 until arr.length()) {
                            if (placeNames.size >= maxPlaces) break
                            val obj = arr.optJSONObject(i) ?: continue
                            val name = obj.optString("name").trim()
                            if (name.isNotBlank() && name.any { it.isLetter() }) {
                                placeNames.add(name)
                            }
                        }
                    }

                    base == "map" && clean.startsWith("{") -> {
                        val root = JSONObject(clean)
                        val displayName = root.optString("displayName").trim()
                        if (displayName.isNotBlank() && placeNames.size < maxPlaces) {
                            placeNames.add(displayName)
                        }
                        val events = root.optJSONArray("events") ?: continue
                        for (eIdx in 0 until events.length()) {
                            val eventObj = events.optJSONObject(eIdx) ?: continue
                            val pages = eventObj.optJSONArray("pages") ?: continue
                            for (pIdx in 0 until pages.length()) {
                                val list = pages.optJSONObject(pIdx)?.optJSONArray("list") ?: continue
                                var lastSpeaker: String? = null
                                for (cIdx in 0 until list.length()) {
                                    val cmd = list.optJSONObject(cIdx) ?: continue
                                    val code = cmd.optInt("code", -1)
                                    val params = cmd.optJSONArray("parameters") ?: continue
                                    when (code) {
                                        101 -> {
                                            val face = params.optString(0).takeIf { it.isNotBlank() }
                                            val speaker = if (params.length() > 4) {
                                                params.optString(4).takeIf { it.isNotBlank() }
                                            } else null
                                            lastSpeaker = speaker ?: face
                                            if (speaker != null && speakerTags.size < maxTags) {
                                                speakerTags.add(speaker)
                                            }
                                        }

                                        401 -> {
                                            val line = params.optString(0).trim()
                                            if (line.isEmpty()) continue
                                            val tagMatch = NAME_BOX_REGEX.find(line)
                                            if (tagMatch != null && speakerTags.size < maxTags) {
                                                val inner = tagMatch.groupValues[1].trim()
                                                if (inner.any { it.isLetter() }) {
                                                    speakerTags.add(tagMatch.value)
                                                }
                                            }
                                            if (contextSnippets.size < maxSnippets) {
                                                val hasActorRef = ACTOR_VAR_REGEX.containsMatchIn(line)
                                                val hasGenderCue = GENDER_CUE_REGEX.containsMatchIn(line)
                                                if (hasActorRef || hasGenderCue || tagMatch != null) {
                                                    val prefix = lastSpeaker?.let { "[$it] " }.orEmpty()
                                                    contextSnippets.add("$prefix${line.take(150)}")
                                                }
                                            }
                                        }
                                    }
                                    if (contextSnippets.size >= maxSnippets && speakerTags.size >= maxTags) {
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Skip malformed file during optional sampling; main parser reports exact errors
            }
        }

        return GlossaryScanPayload(
            actorHints = actorHints,
            placeNames = placeNames.toList(),
            speakerTags = speakerTags.toList(),
            contextSnippets = contextSnippets
        )
    }

    private fun createTextCommand(code: Int, indent: Int, text: String): JSONObject {
        return JSONObject()
            .put("code", code)
            .put("indent", indent)
            .put("parameters", JSONArray().put(text))
    }

    /**
     * Re-splits a translated grouped `401`/`405` block into exact [slotCount] lines.
     * - If the translator already preserved exact line count, uses them verbatim.
     * - If fewer lines were returned (e.g. merged Arabic paragraph for a 2-4 line block),
     *   splits cleanly at the nearest space or punctuation boundary so text never packs
     *   awkwardly into slot 0 leaving blank lines.
     * - If more lines were returned, keeps all lines so no text is dropped.
     */
    internal fun splitTranslationIntoSlots(translatedRaw: String, slotCount: Int): List<String> {
        val rawLines = translatedRaw.replace("\r\n", "\n").replace("\r", "\n").split('\n')
        if (slotCount <= 1 || rawLines.size >= slotCount) return rawLines
        // Preserve intentional multi-line breaks when translator explicitly provided multiple lines
        if (rawLines.size > 1) return rawLines

        // Single merged paragraph for a 2-4 line block: smartly re-split at nearest space/punctuation
        // Preserve leading speaker tag (e.g. \n<\n[1]>, \nd<Guard>) on line 0
        val flattened = rawLines.first().trim()
        if (flattened.isEmpty()) return List(slotCount) { "" }

        val speakerPrefix = LEADING_SPEAKER_TAG_REGEX.find(flattened)?.value.orEmpty()
        val body = flattened.removePrefix(speakerPrefix)
        if (body.isBlank()) {
            return buildList {
                add(speakerPrefix)
                repeat(slotCount - 1) { add("") }
            }
        }

        val words = body.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (words.size < slotCount) {
            return buildList {
                add(speakerPrefix + body.trim())
                repeat(slotCount - 1) { add("") }
            }
        }

        val targetLen = (body.length.toDouble() / slotCount).coerceAtLeast(1.0)
        val result = mutableListOf<String>()
        var cursor = 0
        for (slot in 0 until slotCount) {
            val remainingSlots = slotCount - slot
            if (remainingSlots == 1) {
                val tail = words.subList(cursor, words.size).joinToString(" ")
                result.add(if (slot == 0) speakerPrefix + tail else tail)
                break
            }
            val minEnd = cursor + 1
            val maxEnd = words.size - (remainingSlots - 1)
            val sb = StringBuilder()
            var bestIdx = minEnd
            var bestScore = Double.MAX_VALUE
            for (end in minEnd..maxEnd) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(words[end - 1])
                val len = sb.length.toDouble()
                val lastCh = words[end - 1].lastOrNull()
                val punctBonus = if (lastCh != null && lastCh in charArrayOf('،', '.', '!', '؟', '?', '؛', ':', ',')) -12.0 else 0.0
                val score = kotlin.math.abs(len - targetLen) + punctBonus
                if (score < bestScore) {
                    bestScore = score
                    bestIdx = end
                }
            }
            val piece = words.subList(cursor, bestIdx).joinToString(" ")
            result.add(if (slot == 0) speakerPrefix + piece else piece)
            cursor = bestIdx
        }
        return result
    }

    private val LEADING_SPEAKER_TAG_REGEX = Regex("""^(?:\\[A-Za-z_]+<[^>]*>\s*)+""")

    private fun extractStringArray(
        arr: JSONArray,
        basePath: List<JsonPathSegment>,
        contextTag: String,
        addEntry: (
            text: String,
            path: List<JsonPathSegment>,
            grouped401: Grouped401Block?,
            wrapPrefix: String,
            wrapSuffix: String,
            speakerContext: String?,
            contextTag: String?,
            syncPaths: List<SyncTargetPath>,
            isScriptLiteral: Boolean,
            speakerGender: String?,
            listenerGender: String?
        ) -> Unit
    ) {
        for (i in 0 until arr.length()) {
            val value = arr.opt(i)
            if (value is String && value.isNotBlank()) {
                addEntry(value, basePath + JsonPathSegment.Index(i), null, "", "", null, contextTag, emptyList(), false, null, null)
            }
        }
    }

    private fun extractEventCommandList(
        list: JSONArray,
        listPath: List<JsonPathSegment>,
        entries: MutableList<ExtractedEntry>,
        includeScriptSetNames: Boolean,
        genderRegistry: SpeakerGenderDetector.GenderRegistry = SpeakerGenderDetector.DEFAULT_REGISTRY
    ) {
        fun addEntry(
            text: String,
            path: List<JsonPathSegment>,
            grouped401: Grouped401Block? = null,
            wrapPrefix: String = "",
            wrapSuffix: String = "",
            speakerContext: String? = null,
            contextTag: String? = null,
            syncPaths: List<SyncTargetPath> = emptyList(),
            isScriptLiteral: Boolean = false,
            speakerGender: String? = null,
            listenerGender: String? = null
        ) {
            entries.add(
                ExtractedEntry(
                    id = entries.size,
                    text = text,
                    path = path,
                    grouped401 = grouped401,
                    wrapPrefix = wrapPrefix,
                    wrapSuffix = wrapSuffix,
                    speakerContext = speakerContext,
                    contextTag = contextTag,
                    syncPaths = syncPaths,
                    isScriptLiteral = isScriptLiteral,
                    speakerGender = speakerGender,
                    listenerGender = listenerGender
                )
            )
        }

        val genderTracker = SpeakerGenderDetector.EventGenderTracker(genderRegistry)
        var cmdIdx = 0
        var lastFaceName: String? = null
        var lastSpeakerHint: String? = null
        var lastSpeakerIndent = -1

        while (cmdIdx < list.length()) {
            val cmdObj = list.optJSONObject(cmdIdx)
            if (cmdObj == null) {
                cmdIdx++
                continue
            }
            val code = cmdObj.optInt("code", -1)
            val indent = cmdObj.optInt("indent", 0)
            val params = cmdObj.optJSONArray("parameters")
            if (params == null) {
                cmdIdx++
                continue
            }

            when (code) {
                101 -> {
                    // RPG Maker MV always has 4 params ([faceName, faceIndex, background, positionType]).
                    val faceName = params.optString(0).takeIf { it.isNotBlank() }
                    lastFaceName = faceName
                    val speaker = if (params.length() > 4) {
                        params.opt(4) as? String
                    } else null
                    lastSpeakerHint = speaker?.takeIf { it.isNotBlank() } ?: faceName
                    lastSpeakerIndent = indent

                    if (!speaker.isNullOrBlank()) {
                        val path = listPath + listOf(
                            JsonPathSegment.Index(cmdIdx),
                            JsonPathSegment.Key("parameters"),
                            JsonPathSegment.Index(4)
                        )
                        addEntry(
                            text = speaker,
                            path = path,
                            speakerContext = faceName,
                            contextTag = "speaker.101"
                        )
                    }
                    cmdIdx++
                }

                401, 405 -> {
                    val blockIndent = indent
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
                            val tagMatch = NAME_BOX_REGEX.find(merged)
                            val speakerHint = tagMatch?.value
                                ?: if (lastSpeakerIndent == blockIndent) lastSpeakerHint else null
                            val resolvedTurn = genderTracker.resolveDialogueTurn(
                                rawFirstLine = lines.first(),
                                fullDialogueText = merged,
                                faceName = if (lastSpeakerIndent == blockIndent) lastFaceName else null
                            )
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
                            addEntry(
                                text = merged,
                                path = firstPath,
                                grouped401 = block,
                                speakerContext = speakerHint,
                                contextTag = if (code == 405) "scroll.405" else "dialogue.401",
                                speakerGender = resolvedTurn.speakerGender.apiValue,
                                listenerGender = resolvedTurn.listenerGender.apiValue.takeIf {
                                    resolvedTurn.listenerGender != SpeakerGender.UNKNOWN
                                }
                            )
                        }
                    } else {
                        cmdIdx++
                    }
                }

                102 -> {
                    val choices = params.optJSONArray(0)
                    if (choices != null) {
                        val choicesPath = listPath + listOf(
                            JsonPathSegment.Index(cmdIdx),
                            JsonPathSegment.Key("parameters"),
                            JsonPathSegment.Index(0)
                        )
                        // Sync code=402 choice branches strictly by index (params[0]) within the same choice block
                        val syncMap = findMatchingChoiceBranchMirrors(list, listPath, cmdIdx, indent, choices)
                        val choiceGender = genderTracker.resolveChoiceGender()
                        for (cIdx in 0 until choices.length()) {
                            val choiceText = choices.opt(cIdx)
                            if (choiceText is String && choiceText.isNotBlank()) {
                                addEntry(
                                    text = choiceText,
                                    path = choicesPath + JsonPathSegment.Index(cIdx),
                                    speakerContext = if (lastSpeakerIndent == indent) lastSpeakerHint else null,
                                    contextTag = "choice.102",
                                    syncPaths = syncMap[cIdx].orEmpty(),
                                    speakerGender = choiceGender.speakerGender.apiValue,
                                    listenerGender = choiceGender.listenerGender.apiValue.takeIf {
                                        choiceGender.listenerGender != SpeakerGender.UNKNOWN
                                    }
                                )
                            }
                        }
                    }
                    cmdIdx++
                }

                320, 324, 325 -> {
                    if (params.length() > 1) {
                        val value = params.opt(1)
                        if (value is String && value.isNotBlank()) {
                            val path = listPath + listOf(
                                JsonPathSegment.Index(cmdIdx),
                                JsonPathSegment.Key("parameters"),
                                JsonPathSegment.Index(1)
                            )
                            val actorId = params.optInt(0, -1)
                            val gender = genderRegistry.lookupActorId(actorId)?.apiValue
                            addEntry(
                                text = value,
                                path = path,
                                contextTag = "actor.$code",
                                speakerGender = gender
                            )
                        }
                    }
                    cmdIdx++
                }

                108, 408 -> {
                    // Developer comments are always ignored per spec §3.1
                    cmdIdx++
                }

                356 -> {
                    val pluginCmd = params.opt(0) as? String
                    if (pluginCmd != null && !InternalTranslationFilter.isForbiddenPluginPrefix(pluginCmd)) {
                        val notifyMatch = extractNotifyPluginMessage(pluginCmd)
                        val popUpMatch = if (notifyMatch == null) extractPopUpIconMessage(pluginCmd) else null
                        val match = notifyMatch ?: popUpMatch
                        val tag = if (notifyMatch != null) "notify.356" else "popup_icon.356"
                        if (match != null) {
                            val path = listPath + listOf(
                                JsonPathSegment.Index(cmdIdx),
                                JsonPathSegment.Key("parameters"),
                                JsonPathSegment.Index(0)
                            )
                            addEntry(
                                text = match.label,
                                path = path,
                                wrapPrefix = match.prefix,
                                wrapSuffix = match.suffix,
                                contextTag = tag
                            )
                        }
                    }
                    cmdIdx++
                }

                355, 655 -> {
                    if (includeScriptSetNames) {
                        val scriptLine = params.opt(0) as? String
                        if (scriptLine != null) {
                            val extractedScript = extractWhitelistedScriptLiteral(scriptLine)
                            if (extractedScript != null) {
                                val path = listPath + listOf(
                                    JsonPathSegment.Index(cmdIdx),
                                    JsonPathSegment.Key("parameters"),
                                    JsonPathSegment.Index(0)
                                )
                                addEntry(
                                    text = extractedScript.label,
                                    path = path,
                                    wrapPrefix = extractedScript.prefix,
                                    wrapSuffix = extractedScript.suffix,
                                    contextTag = extractedScript.contextTag,
                                    isScriptLiteral = true
                                )
                            }
                        }
                    }
                    cmdIdx++
                }

                else -> {
                    cmdIdx++
                }
            }
        }
    }

    /**
     * Syncs `code 402` choice branches with `code 102` choices strictly by index (`params[0]`)
     * within the same choice block (until `code 404` or lower indent), preventing collisions
     * when two choices share the same English label.
     */
    private fun findMatchingChoiceBranchMirrors(
        list: JSONArray,
        listPath: List<JsonPathSegment>,
        startIdx: Int,
        choiceIndent: Int,
        choices: JSONArray
    ): Map<Int, List<SyncTargetPath>> {
        val result = mutableMapOf<Int, MutableList<SyncTargetPath>>()
        for (i in startIdx + 1 until list.length()) {
            val cand = list.optJSONObject(i) ?: continue
            val candIndent = cand.optInt("indent", 0)
            val candCode = cand.optInt("code", -1)
            if (candIndent < choiceIndent) break
            if (candIndent == choiceIndent && candCode == 404) break
            if (candIndent == choiceIndent && candCode == 402) {
                val cParams = cand.optJSONArray("parameters") ?: continue
                if (cParams.length() >= 2) {
                    val branchIdx = cParams.optInt(0, -1)
                    if (branchIdx in 0 until choices.length()) {
                        val path = listPath + listOf(
                            JsonPathSegment.Index(i),
                            JsonPathSegment.Key("parameters"),
                            JsonPathSegment.Index(1)
                        )
                        result.getOrPut(branchIdx) { mutableListOf() }.add(SyncTargetPath(path))
                    }
                }
            }
        }
        return result
    }

    private fun escapeForJsQuote(value: String, quoteChar: Char): String {
        val sb = StringBuilder(value.length + 4)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                quoteChar -> {
                    sb.append('\\')
                    sb.append(quoteChar)
                }
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private data class WrappedLabelMatch(
        val prefix: String,
        val label: String,
        val suffix: String
    )

    private data class ScriptLiteralMatch(
        val prefix: String,
        val label: String,
        val suffix: String,
        val contextTag: String
    )

    private fun extractNotifyPluginMessage(pluginCmd: String): WrappedLabelMatch? {
        val m = NOTIFY_PLUGIN_CMD_REGEX.matchEntire(pluginCmd) ?: return null
        return buildWrappedMatch(m)
    }

    private fun extractPopUpIconMessage(pluginCmd: String): WrappedLabelMatch? {
        val m = POPUP_ICON_CMD_REGEX.matchEntire(pluginCmd) ?: return null
        return buildWrappedMatch(m)
    }

    private fun extractWhitelistedScriptLiteral(scriptLine: String): ScriptLiteralMatch? {
        val candidates = listOf(
            SCRIPT_SET_NAME_REGEX to "script.setName",
            SCRIPT_NOTIFICATION_ADD_REGEX to "script.notification",
            SCRIPT_VAR_TEXT_REGEX to "script.text"
        )
        for ((regex, tag) in candidates) {
            val match = regex.matchEntire(scriptLine) ?: continue
            val prefix = match.groupValues[1]
            val rawText = match.groupValues[3]
            val suffix = match.groupValues[4]
            if (rawText.isNotBlank() && rawText.any { it.isLetter() }) {
                return ScriptLiteralMatch(
                    prefix = prefix,
                    label = rawText,
                    suffix = suffix,
                    contextTag = tag
                )
            }
        }
        return null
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

    private val GENDER_CUE_REGEX = Regex(
        "\\b(he|him|his|she|her|hers|husband|wife|brother|sister|father|mother|son|daughter|boy|girl|king|queen|prince|princess|sir|lady|madam|lord|mayor|baron|baroness)\\b",
        RegexOption.IGNORE_CASE
    )
}
