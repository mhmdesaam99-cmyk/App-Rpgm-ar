package com.example.data

import android.content.Context
import com.example.engine.LocalSentenceSplitter
import com.example.engine.PostCorrectionRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Manages durable Gen-2 local translation assets that survive game session resets:
 * 1) Persistent Room-backed Translation Memory (`USER_EDITED` > `GLOSSARY` > `AUTO_MLKIT`)
 *    with safe TSV `.txt` export/import honoring D6 conflict rules.
 * 2) User-editable post-translation Arabic correction rules (`wrong = right`).
 */
class LocalQualityRepository(
    context: Context,
    private val tmDao: TranslationMemoryDao
) {
    private val qualityDir = File(context.applicationContext.filesDir, "local_quality")
    private val rulesFile = File(qualityDir, "post_correction_rules.json")

    val tmCountFlow: Flow<Int> = tmDao.observeCount()

    private val _postRulesFlow = MutableStateFlow<List<PostCorrectionRule>>(emptyList())
    val postRulesFlow: StateFlow<List<PostCorrectionRule>> = _postRulesFlow.asStateFlow()

    init {
        qualityDir.mkdirs()
        _postRulesFlow.value = readRulesSync()
    }

    suspend fun getTmCount(): Int = withContext(Dispatchers.IO) {
        tmDao.getCount()
    }

    suspend fun lookupTm(
        sourceLang: String,
        targetLang: String,
        originalText: String
    ): TranslationMemoryEntity? = withContext(Dispatchers.IO) {
        val key = LocalSentenceSplitter.normalizeKey(originalText)
        if (key.isEmpty()) return@withContext null
        val src = sourceLang.trim().lowercase()
        val dst = targetLang.trim().lowercase()
        tmDao.lookup(src, dst, key)?.also {
            tmDao.incrementUseCount(src, dst, key)
        }
    }

    /**
     * Saves a Translation Memory record while respecting origin priority.
     * `USER_EDITED` entries are NEVER overwritten by `GLOSSARY` or `AUTO_MLKIT`.
     */
    suspend fun saveTmEntry(
        sourceLang: String,
        targetLang: String,
        originalText: String,
        translation: String,
        origin: TmOrigin,
        allowOverwriteUserEdited: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val key = LocalSentenceSplitter.normalizeKey(originalText)
        val cleanTranslation = translation.trim()
        if (key.isEmpty() || cleanTranslation.isEmpty()) return@withContext false
        val entity = TranslationMemoryEntity(
            sourceLang = sourceLang.trim().lowercase(),
            targetLang = targetLang.trim().lowercase(),
            normalizedSource = key,
            originalSource = originalText.trim(),
            translation = cleanTranslation,
            origin = origin.rawValue,
            useCount = 1,
            updatedAt = System.currentTimeMillis()
        )
        tmDao.upsertRespectingPriority(
            entry = entity,
            allowOverwriteUserEdited = allowOverwriteUserEdited
        )
    }

    /**
     * Loads all `USER_EDITED` overrides for [targetLang] in a single SQL query,
     * keyed by normalized source text. Most recently updated edit wins across source languages.
     */
    suspend fun getUserEditedMapForTarget(targetLang: String): Map<String, String> = withContext(Dispatchers.IO) {
        val dst = targetLang.trim().lowercase()
        val rows = tmDao.getByTargetLangAndOrigin(dst, TmOrigin.USER_EDITED.rawValue)
        if (rows.isEmpty()) return@withContext emptyMap()
        LinkedHashMap<String, String>(rows.size).apply {
            for (row in rows) {
                if (row.normalizedSource.isNotEmpty() && row.translation.isNotBlank()) {
                    put(row.normalizedSource, row.translation)
                }
            }
        }
    }

    suspend fun deleteUserEditedTmEntry(
        sourceLang: String,
        targetLang: String,
        originalText: String
    ) = withContext(Dispatchers.IO) {
        val key = LocalSentenceSplitter.normalizeKey(originalText)
        if (key.isEmpty()) return@withContext
        tmDao.deleteByKeyAndOrigin(
            sourceLang = sourceLang.trim().lowercase(),
            targetLang = targetLang.trim().lowercase(),
            normalizedSource = key,
            expectedOrigin = TmOrigin.USER_EDITED.rawValue
        )
    }

    suspend fun clearTm() = withContext(Dispatchers.IO) {
        tmDao.clearAll()
    }

    /**
     * Exports all Translation Memory entries as UTF-8 TSV `.txt` lines:
     * `source \t translation \t origin`
     */
    suspend fun exportTmToTsvTxt(): String = withContext(Dispatchers.IO) {
        val rows = tmDao.getAll()
        buildString {
            appendLine("# Translation Memory Export (source\\ttranslation\\torigin)")
            for (row in rows) {
                append(escapeTsv(row.originalSource))
                append('\t')
                append(escapeTsv(row.translation))
                append('\t')
                append(row.origin)
                append('\n')
            }
        }
    }

    /**
     * Imports Translation Memory lines (`source \t translation \t origin`) on a background thread.
     * Decision D6: existing `USER_EDITED` entries are preserved unless [replaceUserEdited] is true.
     */
    suspend fun importTmFromTsvTxt(
        rawText: String,
        sourceLang: String,
        targetLang: String,
        replaceUserEdited: Boolean
    ): ImportTmResult = withContext(Dispatchers.IO) {
        var imported = 0
        var skippedUser = 0
        var invalid = 0

        val src = sourceLang.trim().lowercase()
        val dst = targetLang.trim().lowercase()

        for (rawLine in rawText.lines()) {
            val line = rawLine.removePrefix("\uFEFF")
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            val parts = line.split('\t')
            if (parts.size < 2) {
                invalid++
                continue
            }
            val orig = unescapeTsv(parts[0]).trim()
            val trans = unescapeTsv(parts[1]).trim()
            val origin = TmOrigin.fromRaw(parts.getOrNull(2))
            val key = LocalSentenceSplitter.normalizeKey(orig)
            if (key.isEmpty() || trans.isEmpty()) {
                invalid++
                continue
            }

            val saved = tmDao.upsertRespectingPriority(
                entry = TranslationMemoryEntity(
                    sourceLang = src,
                    targetLang = dst,
                    normalizedSource = key,
                    originalSource = orig,
                    translation = trans,
                    origin = origin.rawValue,
                    useCount = 1,
                    updatedAt = System.currentTimeMillis()
                ),
                allowOverwriteUserEdited = replaceUserEdited
            )
            if (saved) imported++ else skippedUser++
        }

        ImportTmResult(
            importedCount = imported,
            skippedUserEditedCount = skippedUser,
            invalidLineCount = invalid
        )
    }

    fun getRulesSnapshot(): List<PostCorrectionRule> = _postRulesFlow.value

    suspend fun savePostCorrectionRules(rules: List<PostCorrectionRule>) = withContext(Dispatchers.IO) {
        qualityDir.mkdirs()
        val array = JSONArray()
        for (rule in rules) {
            array.put(
                JSONObject()
                    .put("id", rule.id)
                    .put("wrongText", rule.wrongText)
                    .put("rightText", rule.rightText)
                    .put("enabled", rule.enabled)
            )
        }
        writeBytesAtomic(rulesFile, array.toString().toByteArray(Charsets.UTF_8))
        _postRulesFlow.value = rules
    }

    suspend fun togglePostCorrectionRule(ruleId: String, enabled: Boolean) {
        val updated = _postRulesFlow.value.map {
            if (it.id == ruleId) it.copy(enabled = enabled) else it
        }
        savePostCorrectionRules(updated)
    }

    suspend fun deletePostCorrectionRule(ruleId: String) {
        val updated = _postRulesFlow.value.filterNot { it.id == ruleId }
        savePostCorrectionRules(updated)
    }

    suspend fun clearPostCorrectionRules() = withContext(Dispatchers.IO) {
        if (rulesFile.exists()) rulesFile.delete()
        _postRulesFlow.value = emptyList()
    }

    private fun readRulesSync(): List<PostCorrectionRule> {
        if (!rulesFile.exists()) return emptyList()
        return try {
            val array = JSONArray(rulesFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val wrong = obj.optString("wrongText").trim()
                    val right = obj.optString("rightText").trim()
                    if (wrong.isEmpty() || right.isEmpty()) continue
                    add(
                        PostCorrectionRule(
                            id = obj.optString("id").ifBlank { "rule_$i" },
                            wrongText = wrong,
                            rightText = right,
                            enabled = obj.optBoolean("enabled", true)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeBytesAtomic(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.outputStream().use { out ->
            out.write(data)
            out.flush()
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        internal fun escapeTsv(value: String): String = value
            .replace("\\", "\\\\")
            .replace("\t", "\\t")
            .replace("\r", "\\r")
            .replace("\n", "\\n")

        internal fun unescapeTsv(value: String): String {
            val sb = StringBuilder(value.length)
            var i = 0
            while (i < value.length) {
                val ch = value[i]
                if (ch == '\\' && i + 1 < value.length) {
                    when (value[i + 1]) {
                        't' -> { sb.append('\t'); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        '\\' -> { sb.append('\\'); i += 2 }
                        else -> { sb.append(ch); i++ }
                    }
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }
    }
}
