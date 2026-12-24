package com.example.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class FileCheckpoint(
    val translatedMap: MutableMap<Int, String> = mutableMapOf(),
    val warningIds: MutableSet<Int> = mutableSetOf()
)

/**
 * Coordinates Room metadata persistence with atomic app-private file storage so large
 * RPG Maker MV JSON payloads and checkpoint maps never hit SQLite CursorWindow limits.
 */
class SessionRepository(
    context: Context,
    private val dao: TranslatorDao
) {
    private val sessionRoot = File(context.applicationContext.filesDir, "rpgm_session")
    private val originalsDir = File(sessionRoot, "originals")
    private val translatedDir = File(sessionRoot, "translated")
    private val checkpointsDir = File(sessionRoot, "checkpoints")

    val sessionMetaFlow: Flow<SessionMetaEntity?> = dao.observeSessionMeta()
    val filesFlow: Flow<List<FileQueueEntity>> = dao.observeAllFiles()

    init {
        ensureDirs()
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

    suspend fun touchUpdatedAt() {
        dao.touchSessionUpdatedAt()
    }

    suspend fun saveImportedSession(
        files: List<Pair<ImportedFilePayload, Int>>,
        targetLanguage: String,
        autoDownload: Boolean
    ) = withContext(Dispatchers.IO) {
        clearAllSessionDataInternal()
        ensureDirs()

        val sorted = files.sortedWith(
            compareBy<Pair<ImportedFilePayload, Int>> { !it.first.isJson }
                .thenBy { filePriorityOrder(it.first.fileName) }
                .thenBy { it.first.filePath.lowercase() }
        )

        val entities = sorted.mapIndexed { index, (payload, entryCount) ->
            val safeKey = sha256Short(payload.filePath)
            val originalRef = "$safeKey.orig"
            writeBytesAtomic(File(originalsDir, originalRef), payload.rawBytes)

            val status = if (payload.isJson && entryCount > 0) {
                FileStatus.PENDING
            } else {
                FileStatus.SKIPPED
            }

            FileQueueEntity(
                filePath = payload.filePath,
                fileName = payload.fileName,
                sortOrder = index,
                isJson = payload.isJson,
                status = status.rawValue,
                errorMessage = null,
                totalEntries = entryCount,
                completedEntries = 0,
                warningCount = 0,
                originalFileRef = originalRef,
                translatedFileRef = null,
                checkpointFileRef = null
            )
        }

        dao.upsertFiles(entities)
        dao.upsertSessionMeta(
            SessionMetaEntity(
                id = 1,
                targetLanguage = targetLanguage,
                autoDownload = autoDownload,
                outputTreeUri = null,
                updatedAt = System.currentTimeMillis(),
                totalFiles = entities.size
            )
        )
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
        translatedJson: String,
        checkpoint: FileCheckpoint,
        checkpointRef: String?
    ) = withContext(Dispatchers.IO) {
        ensureDirs()
        val translatedRef = "${sha256Short(filePath)}.json"
        writeBytesAtomic(
            confinedFile(translatedDir, translatedRef),
            translatedJson.toByteArray(Charsets.UTF_8)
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
        val lower = fileName.lowercase()
        return when {
            lower == "system.json" -> 0
            lower in DATABASE_PRIORITY -> 1 + DATABASE_PRIORITY.indexOf(lower)
            lower == "mapinfos.json" -> 20
            lower == "commonevents.json" -> 21
            lower == "troops.json" -> 22
            lower.startsWith("map") && lower.endsWith(".json") -> 30
            else -> 50
        }
    }

    companion object {
        private val DATABASE_PRIORITY = listOf(
            "actors.json",
            "classes.json",
            "skills.json",
            "items.json",
            "weapons.json",
            "armors.json",
            "enemies.json",
            "states.json"
        )
    }
}
