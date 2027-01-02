package com.example.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class FileCheckpoint(
    val translatedMap: MutableMap<Int, String> = mutableMapOf(),
    val warningIds: MutableSet<Int> = mutableSetOf(),
    val userEditedIds: MutableSet<Int> = mutableSetOf(),
    val autoOriginalMap: MutableMap<Int, String> = mutableMapOf()
)

data class ImportedFileOutcome(
    val payload: ImportedFilePayload,
    val parseResult: ParseResult
)

/**
 * Coordinates Room metadata persistence with atomic app-private file storage so large
 * RPG Maker MV/MZ JSON payloads, checkpoint maps, and the auto-glossary never hit SQLite limits.
 */
class SessionRepository(
    context: Context,
    private val dao: TranslatorDao
) {
    private val sessionRoot = File(context.applicationContext.filesDir, "rpgm_session")
    private val originalsDir = File(sessionRoot, "originals")
    private val translatedDir = File(sessionRoot, "translated")
    private val checkpointsDir = File(sessionRoot, "checkpoints")
    private val glossaryFile = File(sessionRoot, "auto_glossary.json")

    val sessionMetaFlow: Flow<SessionMetaEntity?> = dao.observeSessionMeta()
    val filesFlow: Flow<List<FileQueueEntity>> = dao.observeAllFiles()

    private val _glossaryFlow = MutableStateFlow<List<GlossaryEntry>>(emptyList())
    val glossaryFlow: StateFlow<List<GlossaryEntry>> = _glossaryFlow.asStateFlow()

    init {
        ensureDirs()
        _glossaryFlow.value = readGlossarySync()
    }

    private fun ensureDirs() {
        originalsDir.mkdirs()
        translatedDir.mkdirs()
        checkpointsDir.mkdirs()
    }

    suspend fun getSessionMeta(): SessionMetaEntity? = dao.getSessionMeta()

    suspend fun getAllFiles(): List<FileQueueEntity> = dao.getAllFiles()

    suspend fun getFileByPath(filePath: String): FileQueueEntity? = dao.getFileByPath(filePath)

    suspend fun recoverStaleStates() {
        dao.resetTranslatingToPending()
    }

    suspend fun updateTargetLanguage(languageCode: String) {
        dao.updateTargetLanguage(languageCode)
    }

    suspend fun updateAutoDownload(enabled: Boolean) {
        dao.updateAutoDownload(enabled)
    }

    suspend fun updateOutputTreeUri(treeUri: String?) {
        dao.updateOutputTreeUri(treeUri)
    }

    suspend fun updateFileSelection(filePath: String, isSelected: Boolean) {
        dao.updateFileSelection(filePath, isSelected)
        dao.touchSessionUpdatedAt()
    }

    suspend fun updateAllFilesSelection(isSelected: Boolean) {
        dao.updateAllFilesSelection(isSelected)
        dao.touchSessionUpdatedAt()
    }

    suspend fun touchUpdatedAt() {
        dao.touchSessionUpdatedAt()
    }

    suspend fun readGlossary(): List<GlossaryEntry> = withContext(Dispatchers.IO) {
        val loaded = readGlossarySync()
        _glossaryFlow.value = loaded
        loaded
    }

    suspend fun saveGlossary(entries: List<GlossaryEntry>) = withContext(Dispatchers.IO) {
        ensureDirs()
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject()
                    .put("key", entry.key)
                    .put("originalName", entry.originalName)
                    .put("arabicName", entry.arabicName)
                    .put("gender", entry.gender.rawValue)
                    .put("hasAl", entry.hasAl)
            )
        }
        writeBytesAtomic(glossaryFile, array.toString().toByteArray(Charsets.UTF_8))
        _glossaryFlow.value = entries
        dao.touchSessionUpdatedAt()
    }

    suspend fun clearGlossary() = withContext(Dispatchers.IO) {
        if (glossaryFile.exists()) glossaryFile.delete()
        _glossaryFlow.value = emptyList()
        dao.touchSessionUpdatedAt()
    }

    private fun readGlossarySync(): List<GlossaryEntry> {
        if (!glossaryFile.exists()) return emptyList()
        return try {
            val array = JSONArray(glossaryFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val key = obj.optString("key").trim()
                    val orig = obj.optString("originalName").trim()
                    val ar = obj.optString("arabicName").trim()
                    if (key.isEmpty() || ar.isEmpty()) continue
                    add(
                        GlossaryEntry(
                            key = key,
                            originalName = orig.ifEmpty { key },
                            arabicName = ar,
                            gender = GlossaryGender.fromRaw(obj.optString("gender")),
                            hasAl = if (obj.has("hasAl")) obj.optBoolean("hasAl") else ar.startsWith("ال")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun saveImportedSession(
        files: List<ImportedFileOutcome>,
        targetLanguage: String,
        autoDownload: Boolean,
        skipAlreadyArabicFilter: ExtractionFilterConfig? = null
    ) = withContext(Dispatchers.IO) {
        clearAllSessionDataInternal()
        ensureDirs()

        val sorted = files.sortedWith(
            compareBy<ImportedFileOutcome> { !it.payload.isSupported }
                .thenBy { if (it.payload.isJson) 0 else 1 }
                .thenBy { filePriorityOrder(it.payload.fileName) }
                .thenBy { it.payload.filePath.lowercase() }
        )

        val detectArabic = skipAlreadyArabicFilter != null &&
            skipAlreadyArabicFilter.skipAlreadyArabic &&
            targetLanguage.equals(TargetLanguage.ARABIC.code, ignoreCase = true)

        val entities = sorted.mapIndexed { index, outcome ->
            val payload = outcome.payload
            val safeKey = sha256Short(payload.filePath)
            val originalRef = "$safeKey.orig"
            writeBytesAtomic(File(originalsDir, originalRef), payload.rawBytes)

            var checkpointRef: String? = null
            var preCompletedCount = 0
            val (status, totalEntries, errorMsg) = when (val res = outcome.parseResult) {
                is ParseResult.Success -> {
                    if (detectArabic && skipAlreadyArabicFilter != null) {
                        val arabicMap = linkedMapOf<Int, String>()
                        for (entry in res.entries) {
                            if (skipAlreadyArabicFilter.isAlreadyTranslatedArabic(entry.text)) {
                                arabicMap[entry.id] = entry.text
                            }
                        }
                        if (arabicMap.isNotEmpty()) {
                            preCompletedCount = arabicMap.size
                            val ref = "$safeKey.ckpt"
                            val mapObj = JSONObject()
                            for ((id, text) in arabicMap) {
                                mapObj.put(id.toString(), text)
                            }
                            val ckptJson = JSONObject()
                                .put("translated", mapObj)
                                .put("warnings", JSONArray())
                                .put("userEdited", JSONArray())
                                .put("autoOriginals", JSONObject())
                            writeBytesAtomic(
                                confinedFile(checkpointsDir, ref),
                                ckptJson.toString().toByteArray(Charsets.UTF_8)
                            )
                            checkpointRef = ref
                        }
                    }
                    val fileStatus = if (preCompletedCount >= res.entries.size && res.entries.isNotEmpty()) {
                        FileStatus.COMPLETED
                    } else {
                        FileStatus.PENDING
                    }
                    Triple(fileStatus, res.entries.size, null)
                }
                is ParseResult.NoText -> Triple(
                    FileStatus.SKIPPED,
                    0,
                    if (payload.isSupported) "لا توجد نصوص قابلة للترجمة" else null
                )
                is ParseResult.Error -> Triple(
                    FileStatus.ERROR,
                    0,
                    "خطأ في تحليل الملف: ${res.reason}"
                )
            }

            FileQueueEntity(
                filePath = payload.filePath,
                fileName = payload.fileName,
                sortOrder = index,
                isJson = payload.isJson,
                status = status.rawValue,
                errorMessage = errorMsg,
                totalEntries = totalEntries,
                completedEntries = preCompletedCount,
                warningCount = 0,
                originalFileRef = originalRef,
                translatedFileRef = null,
                checkpointFileRef = checkpointRef,
                isSelected = status == FileStatus.PENDING
            )
        }

        val now = System.currentTimeMillis()
        dao.upsertFiles(entities)
        dao.upsertSessionMeta(
            SessionMetaEntity(
                id = 1,
                targetLanguage = targetLanguage,
                autoDownload = autoDownload,
                outputTreeUri = null,
                updatedAt = now,
                totalFiles = entities.size
            )
        )
    }

    suspend fun updateFileAfterRescan(
        filePath: String,
        parseResult: ParseResult
    ) {
        val current = dao.getFileByPath(filePath) ?: return
        val (status, totalEntries, errorMsg) = when (parseResult) {
            is ParseResult.Success -> Triple(FileStatus.PENDING, parseResult.entries.size, null)
            is ParseResult.NoText -> Triple(FileStatus.SKIPPED, 0, "لا توجد نصوص قابلة للترجمة")
            is ParseResult.Error -> Triple(FileStatus.ERROR, 0, "خطأ في تحليل الملف: ${parseResult.reason}")
        }
        dao.updateFileRescan(
            filePath = filePath,
            status = status.rawValue,
            errorMessage = errorMsg,
            totalEntries = totalEntries,
            completedEntries = if (status == FileStatus.PENDING) current.completedEntries.coerceAtMost(totalEntries) else 0,
            warningCount = if (status == FileStatus.PENDING) current.warningCount else 0
        )
        if (status == FileStatus.PENDING && !current.isSelected) {
            dao.updateFileSelection(filePath, true)
        }
        dao.touchSessionUpdatedAt()
    }

    suspend fun readOriginalBytes(fileRef: String): ByteArray = withContext(Dispatchers.IO) {
        val file = confinedFile(originalsDir, fileRef)
        if (file.exists()) file.readBytes() else ByteArray(0)
    }

    suspend fun readOriginalText(fileRef: String): String = withContext(Dispatchers.IO) {
        val bytes = readOriginalBytes(fileRef)
        stripUtf8Bom(bytes.toString(Charsets.UTF_8))
    }

    suspend fun readTranslatedOrOriginalBytes(
        entity: FileQueueEntity,
        includeSetName: Boolean = false
    ): ByteArray =
        withContext(Dispatchers.IO) {
            val translatedRef = entity.translatedFileRef
            if (translatedRef != null) {
                val translatedFile = confinedFile(translatedDir, translatedRef)
                if (translatedFile.exists() && translatedFile.length() > 0L) {
                    return@withContext translatedFile.readBytes()
                }
            }
            val originalBytes = readOriginalBytes(entity.originalFileRef)
            val ckptRef = entity.checkpointFileRef
            if (originalBytes.isNotEmpty() && !ckptRef.isNullOrBlank()) {
                val checkpoint = readCheckpoint(ckptRef)
                if (checkpoint.translatedMap.isNotEmpty()) {
                    return@withContext try {
                        val rawText = stripUtf8Bom(originalBytes.toString(Charsets.UTF_8))
                        val injected = if (entity.isTxt) {
                            val entries = when (val res = com.example.engine.PlainTextParser.parseEntries(entity.fileName, rawText)) {
                                is ParseResult.Success -> res.entries
                                else -> emptyList()
                            }
                            com.example.engine.PlainTextParser.injectTranslations(
                                originalText = rawText,
                                entries = entries,
                                translatedMap = checkpoint.translatedMap
                            )
                        } else {
                            val entries = com.example.engine.RpgmJsonParser.extractEntries(
                                entity.fileName,
                                rawText,
                                includeSetName
                            )
                            com.example.engine.RpgmJsonParser.injectTranslations(
                                originalJson = rawText,
                                entries = entries,
                                translatedMap = checkpoint.translatedMap
                            )
                        }
                        if (injected.isNotBlank()) injected.toByteArray(Charsets.UTF_8) else originalBytes
                    } catch (_: Exception) {
                        originalBytes
                    }
                }
            }
            originalBytes
        }

    suspend fun readCheckpoint(checkpointRef: String?): FileCheckpoint =
        withContext(Dispatchers.IO) {
            if (checkpointRef.isNullOrBlank()) return@withContext FileCheckpoint()
            val file = confinedFile(checkpointsDir, checkpointRef)
            if (!file.exists()) return@withContext FileCheckpoint()
            return@withContext try {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val mapObj = root.optJSONObject("translated") ?: JSONObject()
                val map = mutableMapOf<Int, String>()
                val keys = mapObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val id = key.toIntOrNull() ?: continue
                    map[id] = mapObj.getString(key)
                }
                val warnArray = root.optJSONArray("warnings") ?: JSONArray()
                val warnings = mutableSetOf<Int>()
                for (i in 0 until warnArray.length()) {
                    warnings.add(warnArray.getInt(i))
                }
                val userEditedArray = root.optJSONArray("userEdited") ?: JSONArray()
                val userEdited = mutableSetOf<Int>()
                for (i in 0 until userEditedArray.length()) {
                    userEdited.add(userEditedArray.getInt(i))
                }
                val autoOrigObj = root.optJSONObject("autoOriginals") ?: JSONObject()
                val autoOrigMap = mutableMapOf<Int, String>()
                val autoKeys = autoOrigObj.keys()
                while (autoKeys.hasNext()) {
                    val key = autoKeys.next()
                    val id = key.toIntOrNull() ?: continue
                    autoOrigMap[id] = autoOrigObj.getString(key)
                }
                FileCheckpoint(
                    translatedMap = map,
                    warningIds = warnings,
                    userEditedIds = userEdited,
                    autoOriginalMap = autoOrigMap
                )
            } catch (_: Exception) {
                FileCheckpoint()
            }
        }

    suspend fun persistBatchCheckpoint(
        filePath: String,
        checkpoint: FileCheckpoint,
        status: FileStatus = FileStatus.TRANSLATING
    ): String = withContext(Dispatchers.IO) {
        ensureDirs()
        val ref = "${sha256Short(filePath)}.ckpt"
        val mapObj = JSONObject()
        for ((id, text) in checkpoint.translatedMap) {
            mapObj.put(id.toString(), text)
        }
        val warnArray = JSONArray()
        for (id in checkpoint.warningIds) {
            warnArray.put(id)
        }
        val userEditedArray = JSONArray()
        for (id in checkpoint.userEditedIds) {
            userEditedArray.put(id)
        }
        val autoOrigObj = JSONObject()
        for ((id, text) in checkpoint.autoOriginalMap) {
            autoOrigObj.put(id.toString(), text)
        }
        val root = JSONObject()
            .put("translated", mapObj)
            .put("warnings", warnArray)
            .put("userEdited", userEditedArray)
            .put("autoOriginals", autoOrigObj)

        writeBytesAtomic(confinedFile(checkpointsDir, ref), root.toString().toByteArray(Charsets.UTF_8))

        val current = dao.getFileByPath(filePath)
        if (current != null) {
            dao.updateFileState(
                filePath = filePath,
                status = status.rawValue,
                errorMessage = null,
                completedEntries = checkpoint.translatedMap.size,
                warningCount = checkpoint.warningIds.size,
                translatedFileRef = current.translatedFileRef,
                checkpointFileRef = ref
            )
            dao.touchSessionUpdatedAt()
        }
        ref
    }

    suspend fun loadFileReviewItems(
        entity: FileQueueEntity,
        includeSetName: Boolean
    ): FileReviewLoadResult = withContext(Dispatchers.IO) {
        val rawBytes = readOriginalBytes(entity.originalFileRef)
        if (rawBytes.isEmpty()) {
            return@withContext FileReviewLoadResult(
                file = entity,
                items = emptyList(),
                originalSizeBytes = 0L,
                originalSha256 = "",
                errorMessage = "الملف الأصلي غير موجود في الجلسة."
            )
        }
        val originalHash = sha256Full(rawBytes)
        val rawText = stripUtf8Bom(rawBytes.toString(Charsets.UTF_8))
        val parseResult = if (entity.isTxt) {
            com.example.engine.PlainTextParser.parseEntries(entity.fileName, rawText)
        } else {
            com.example.engine.RpgmJsonParser.parseEntries(entity.fileName, rawText, includeSetName)
        }
        val entries = when (parseResult) {
            is ParseResult.Success -> parseResult.entries
            is ParseResult.NoText -> return@withContext FileReviewLoadResult(
                file = entity,
                items = emptyList(),
                originalSizeBytes = rawBytes.size.toLong(),
                originalSha256 = originalHash,
                errorMessage = "لا توجد نصوص قابلة للمراجعة في هذا الملف."
            )
            is ParseResult.Error -> return@withContext FileReviewLoadResult(
                file = entity,
                items = emptyList(),
                originalSizeBytes = rawBytes.size.toLong(),
                originalSha256 = originalHash,
                errorMessage = "تعذر تحليل الملف: ${parseResult.reason}"
            )
        }

        val targetLang = TargetLanguage.fromCode(dao.getSessionMeta()?.targetLanguage ?: TargetLanguage.ARABIC.code)
        val isArabicTarget = targetLang == TargetLanguage.ARABIC
        val checkpoint = readCheckpoint(entity.checkpointFileRef)
        val items = entries.map { entry ->
            val currentText = checkpoint.translatedMap[entry.id] ?: entry.text
            val isUntranslated = !checkpoint.translatedMap.containsKey(entry.id)
            val autoOriginal = checkpoint.autoOriginalMap[entry.id] ?: currentText
            val isUserEdited = entry.id in checkpoint.userEditedIds
            val isUntranslatedEcho = !isUserEdited && !isUntranslated && isArabicTarget &&
                com.example.engine.PostCorrectionRules.isUntranslatedLatinEcho(entry.text, currentText)
            val hasWarning = entry.id in checkpoint.warningIds || isUntranslatedEcho
            val isSuspicious = !isUntranslated &&
                com.example.engine.PostCorrectionRules.isSuspiciousLiteral(entry.text, currentText)
            ReviewItem(
                id = entry.id,
                sourceText = entry.text,
                currentText = currentText,
                autoOriginalText = autoOriginal,
                hasWarning = hasWarning,
                isUserEdited = isUserEdited,
                isSuspicious = isSuspicious,
                isUntranslated = isUntranslated,
                contextTag = entry.contextTag
            )
        }
        FileReviewLoadResult(
            file = entity,
            items = items,
            originalSizeBytes = rawBytes.size.toLong(),
            originalSha256 = originalHash
        )
    }

    suspend fun saveReviewedEntryEdit(
        entity: FileQueueEntity,
        entryId: Int,
        newText: String,
        includeSetName: Boolean,
        expectedOriginalSha256: String?,
        markAsUserEdited: Boolean,
        overrideWarning: Boolean? = null
    ): Result<FileCheckpoint> = withContext(Dispatchers.IO) {
        try {
            val rawBytes = readOriginalBytes(entity.originalFileRef)
            if (rawBytes.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("الملف الأصلي مفقود."))
            }
            if (!expectedOriginalSha256.isNullOrBlank() && sha256Full(rawBytes) != expectedOriginalSha256) {
                return@withContext Result.failure(
                    IllegalStateException("تغير محتوى الملف الأصلي خارجياً — أعد فتح شاشة المراجعة للتأكيد قبل الكتابة.")
                )
            }
            val rawText = stripUtf8Bom(rawBytes.toString(Charsets.UTF_8))
            val parseResult = if (entity.isTxt) {
                com.example.engine.PlainTextParser.parseEntries(entity.fileName, rawText)
            } else {
                com.example.engine.RpgmJsonParser.parseEntries(entity.fileName, rawText, includeSetName)
            }
            val entries = (parseResult as? ParseResult.Success)?.entries
                ?: return@withContext Result.failure(IllegalStateException("تعذر تحليل الملف الأصلي لإعادة الحقن."))
            val targetEntry = entries.firstOrNull { it.id == entryId }
                ?: return@withContext Result.failure(IllegalStateException("السطر المطلوب غير موجود."))

            val checkpoint = readCheckpoint(entity.checkpointFileRef)
            if (!checkpoint.autoOriginalMap.containsKey(entryId)) {
                checkpoint.autoOriginalMap[entryId] = checkpoint.translatedMap[entryId] ?: targetEntry.text
            }
            checkpoint.translatedMap[entryId] = newText

            val check = com.example.engine.EscapeCodeValidator.validate(targetEntry.text, newText, ignoreCase = true)
            val shouldWarn = overrideWarning ?: !check.isValid
            if (shouldWarn) {
                checkpoint.warningIds.add(entryId)
            } else {
                checkpoint.warningIds.remove(entryId)
            }
            if (markAsUserEdited) {
                checkpoint.userEditedIds.add(entryId)
            } else {
                checkpoint.userEditedIds.remove(entryId)
            }

            val currentStatus = FileStatus.fromRaw(entity.status)
            val nextStatus = if (currentStatus == FileStatus.COMPLETED || checkpoint.translatedMap.size >= entries.size) {
                FileStatus.COMPLETED
            } else {
                currentStatus
            }
            val ref = persistBatchCheckpoint(entity.filePath, checkpoint, nextStatus)

            // Re-inject output file atomically so exported/saved output always matches edits
            val injected = if (entity.isTxt) {
                com.example.engine.PlainTextParser.injectTranslations(rawText, entries, checkpoint.translatedMap)
            } else {
                com.example.engine.RpgmJsonParser.injectTranslations(rawText, entries, checkpoint.translatedMap)
            }
            val ext = if (entity.isTxt) "txt" else "json"
            val translatedRef = "${sha256Short(entity.filePath)}.$ext"
            val safeInjected = if (injected.isNotBlank()) injected else rawText
            writeBytesAtomic(
                confinedFile(translatedDir, translatedRef),
                safeInjected.toByteArray(Charsets.UTF_8)
            )
            dao.updateFileState(
                filePath = entity.filePath,
                status = nextStatus.rawValue,
                errorMessage = null,
                completedEntries = checkpoint.translatedMap.size,
                warningCount = checkpoint.warningIds.size,
                translatedFileRef = translatedRef,
                checkpointFileRef = ref
            )
            dao.touchSessionUpdatedAt()
            Result.success(checkpoint)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun markFileCompleted(
        filePath: String,
        translatedContent: String,
        checkpoint: FileCheckpoint,
        checkpointRef: String?
    ) = withContext(Dispatchers.IO) {
        ensureDirs()
        val ext = if (com.example.engine.PlainTextParser.isTxtFile(filePath)) "txt" else "json"
        val translatedRef = "${sha256Short(filePath)}.$ext"
        val existing = dao.getFileByPath(filePath)
        val safeContent = if (translatedContent.isNotBlank()) {
            translatedContent
        } else {
            existing?.originalFileRef?.let { readOriginalText(it) }.orEmpty()
        }
        if (safeContent.isNotEmpty()) {
            writeBytesAtomic(
                confinedFile(translatedDir, translatedRef),
                safeContent.toByteArray(Charsets.UTF_8)
            )
        }
        val finalCompleted = if (existing != null) {
            maxOf(checkpoint.translatedMap.size, existing.totalEntries)
        } else {
            checkpoint.translatedMap.size
        }
        dao.updateFileState(
            filePath = filePath,
            status = FileStatus.COMPLETED.rawValue,
            errorMessage = null,
            completedEntries = finalCompleted,
            warningCount = checkpoint.warningIds.size,
            translatedFileRef = if (safeContent.isNotEmpty()) translatedRef else existing?.translatedFileRef,
            checkpointFileRef = checkpointRef
        )
        dao.touchSessionUpdatedAt()
    }

    suspend fun markFileStatus(
        filePath: String,
        status: FileStatus,
        errorMessage: String? = null,
        completedEntries: Int? = null,
        warningCount: Int? = null
    ) {
        val current = dao.getFileByPath(filePath) ?: return
        dao.updateFileState(
            filePath = filePath,
            status = status.rawValue,
            errorMessage = errorMessage,
            completedEntries = completedEntries ?: current.completedEntries,
            warningCount = warningCount ?: current.warningCount,
            translatedFileRef = current.translatedFileRef,
            checkpointFileRef = current.checkpointFileRef
        )
        dao.touchSessionUpdatedAt()
    }

    suspend fun clearAllSessionData() = withContext(Dispatchers.IO) {
        clearAllSessionDataInternal()
    }

    private suspend fun clearAllSessionDataInternal() {
        dao.clearAllFiles()
        dao.clearSessionMeta()
        if (sessionRoot.exists()) {
            sessionRoot.deleteRecursively()
        }
        _glossaryFlow.value = emptyList()
        ensureDirs()
    }

    private fun confinedFile(baseDir: File, fileName: String): File {
        val cleanName = fileName.substringAfterLast('/').substringAfterLast('\\')
        val candidate = File(baseDir, cleanName).canonicalFile
        val baseCanonical = baseDir.canonicalFile
        require(candidate.path.startsWith(baseCanonical.path + File.separator)) {
            "Invalid storage path reference"
        }
        return candidate
    }

    private fun writeBytesAtomic(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.outputStream().use { out ->
            out.write(data)
            out.flush()
        }
        if (target.exists()) {
            target.delete()
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun stripUtf8Bom(text: String): String =
        if (text.startsWith("\uFEFF")) text.substring(1) else text

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    private fun sha256Full(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun filePriorityOrder(fileName: String): Int {
        val base = com.example.engine.RpgmJsonParser.normalizeBaseName(fileName)
        return when {
            base == "system" -> 0
            base in DATABASE_PRIORITY -> 1 + DATABASE_PRIORITY.indexOf(base)
            base == "mapinfos" -> 20
            base == "commonevents" -> 21
            base == "troops" -> 22
            base.startsWith("map") -> 30
            else -> 50
        }
    }

    companion object {
        private val DATABASE_PRIORITY = listOf(
            "actors",
            "classes",
            "skills",
            "items",
            "weapons",
            "armors",
            "enemies",
            "states"
        )
    }
}
