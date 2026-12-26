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
    val warningIds: MutableSet<Int> = mutableSetOf()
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
        autoDownload: Boolean
    ) = withContext(Dispatchers.IO) {
        clearAllSessionDataInternal()
        ensureDirs()

        val sorted = files.sortedWith(
            compareBy<ImportedFileOutcome> { !it.payload.isSupported }
                .thenBy { if (it.payload.isJson) 0 else 1 }
                .thenBy { filePriorityOrder(it.payload.fileName) }
                .thenBy { it.payload.filePath.lowercase() }
        )

        val entities = sorted.mapIndexed { index, outcome ->
            val payload = outcome.payload
            val safeKey = sha256Short(payload.filePath)
            val originalRef = "$safeKey.orig"
            writeBytesAtomic(File(originalsDir, originalRef), payload.rawBytes)

            val (status, totalEntries, errorMsg) = when (val res = outcome.parseResult) {
                is ParseResult.Success -> Triple(FileStatus.PENDING, res.entries.size, null)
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
                completedEntries = 0,
                warningCount = 0,
                originalFileRef = originalRef,
                translatedFileRef = null,
                checkpointFileRef = null,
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

    suspend fun readTranslatedOrOriginalBytes(entity: FileQueueEntity): ByteArray =
        withContext(Dispatchers.IO) {
            val translatedRef = entity.translatedFileRef
            if (translatedRef != null) {
                val translatedFile = confinedFile(translatedDir, translatedRef)
                if (translatedFile.exists()) return@withContext translatedFile.readBytes()
            }
            readOriginalBytes(entity.originalFileRef)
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
                FileCheckpoint(translatedMap = map, warningIds = warnings)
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
        val root = JSONObject()
            .put("translated", mapObj)
            .put("warnings", warnArray)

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

    suspend fun markFileCompleted(
        filePath: String,
        translatedContent: String,
        checkpoint: FileCheckpoint,
        checkpointRef: String?
    ) = withContext(Dispatchers.IO) {
        ensureDirs()
        val ext = if (com.example.engine.PlainTextParser.isTxtFile(filePath)) "txt" else "json"
        val translatedRef = "${sha256Short(filePath)}.$ext"
        writeBytesAtomic(
            confinedFile(translatedDir, translatedRef),
            translatedContent.toByteArray(Charsets.UTF_8)
        )
        dao.updateFileState(
            filePath = filePath,
            status = FileStatus.COMPLETED.rawValue,
            errorMessage = null,
            completedEntries = checkpoint.translatedMap.size,
            warningCount = checkpoint.warningIds.size,
            translatedFileRef = translatedRef,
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
