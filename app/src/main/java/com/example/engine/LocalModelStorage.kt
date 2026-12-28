package com.example.engine

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import com.example.data.LocalAiModelInfo
import com.example.data.RamPerformanceProfile
import com.example.data.RamPerformanceTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * Manages safely importing, inspecting, sizing, and deleting user-supplied `.gguf` models
 * (or `.zip` archives containing a `.gguf` file) inside app-private storage (`filesDir`)
 * with zero broad storage permissions and strict Zip-Slip + disk-space protection.
 */
class LocalModelStorage(private val context: Context) {

    private val appContext = context.applicationContext
    private val modelsDir: File
        get() = File(appContext.filesDir, MODELS_DIR_NAME).apply { mkdirs() }

    fun inspectDeviceRam(): RamPerformanceProfile {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val totalMb = (info.totalMem / (1024L * 1024L)).coerceAtLeast(1024L)
        val availMb = (info.availMem / (1024L * 1024L)).coerceAtLeast(256L)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        return computeRamProfile(totalRamMb = totalMb, availableRamMb = availMb, cpuCores = cores)
    }

    fun resolveStoredModel(path: String?): LocalAiModelInfo? {
        if (path.isNullOrBlank()) return null
        val file = File(path)
        if (!file.exists() || !file.isFile || file.length() < 128L) return null
        val header = GgufHeaderReader.readFromFile(file).getOrNull() ?: return null
        return LocalAiModelInfo(
            fileName = file.name,
            absolutePath = file.absolutePath,
            sizeBytes = file.length(),
            architecture = header.architecture,
            modelName = header.modelName.ifBlank { file.nameWithoutExtension },
            ggufVersion = header.version,
            isArchitectureKnownSupported = header.isKnownSupported
        )
    }

    suspend fun importModelFromUri(
        uri: Uri,
        onProgress: (fileName: String, copiedBytes: Long, totalBytes: Long) -> Unit
    ): Result<LocalAiModelInfo> = withContext(Dispatchers.IO) {
        val resolver = appContext.contentResolver
        val (displayName, reportedSize) = queryDisplayNameAndSize(uri)
        val lowerName = displayName.lowercase()
        val tempFile = File(modelsDir, ".importing_${System.currentTimeMillis()}.tmp")

        try {
            // Check header magic bytes first so extensionless SAF URIs work reliably
            val isZip = lowerName.endsWith(".zip") || peekIsZip(uri)
            val freeBytes = availableInternalBytes()
            val minNeededBytes = when {
                reportedSize > 0L -> reportedSize + SAFETY_MARGIN_BYTES
                else -> MIN_UNKNOWN_FREE_BYTES
            }
            if (freeBytes < minNeededBytes) {
                val neededMb = minNeededBytes / (1024L * 1024L)
                val freeMb = freeBytes / (1024L * 1024L)
                return@withContext Result.failure(
                    IllegalStateException(
                        "مساحة التخزين غير كافية: المتاح ${freeMb}MB والمطلوب نحو ${neededMb}MB."
                    )
                )
            }

            var targetFileName = sanitizeGgufFileName(displayName)
            var totalExpectedBytes = reportedSize
            var copiedBytes = 0L

            if (isZip) {
                val input = resolver.openInputStream(uri)
                    ?: return@withContext Result.failure(IllegalStateException("تعذر فتح ملف ZIP المختار."))
                var foundEntry = false
                input.use { raw ->
                    ZipInputStream(BufferedInputStream(raw, COPY_BUFFER_SIZE)).use { zis ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val entry = zis.nextEntry ?: break
                            if (entry.isDirectory) {
                                zis.closeEntry()
                                continue
                            }
                            val safeName = extractSafeGgufEntryName(entry.name)
                            if (safeName == null) {
                                zis.closeEntry()
                                continue
                            }
                            foundEntry = true
                            targetFileName = safeName
                            totalExpectedBytes = if (entry.size > 0L) entry.size else reportedSize
                            if (entry.size > 0L && availableInternalBytes() < entry.size + SAFETY_MARGIN_BYTES) {
                                return@withContext Result.failure(
                                    IllegalStateException("مساحة التخزين لا تكفي لفك ضغط ملف $safeName.")
                                )
                            }
                            onProgress(targetFileName, 0L, totalExpectedBytes)
                            copiedBytes = copyStreamWithProgress(
                                input = zis,
                                destFile = tempFile,
                                expectedBytes = totalExpectedBytes,
                                fileName = targetFileName,
                                onProgress = onProgress
                            )
                            zis.closeEntry()
                            break
                        }
                    }
                }
                if (!foundEntry) {
                    return@withContext Result.failure(
                        IllegalArgumentException("لم يُعثر على أي ملف بصيغة .gguf داخل الأرشيف المضغوط.")
                    )
                }
            } else {
                val input = resolver.openInputStream(uri)
                    ?: return@withContext Result.failure(IllegalStateException("تعذر فتح ملف GGUF المختار."))
                onProgress(targetFileName, 0L, totalExpectedBytes)
                input.use { raw ->
                    copiedBytes = copyStreamWithProgress(
                        input = raw,
                        destFile = tempFile,
                        expectedBytes = totalExpectedBytes,
                        fileName = targetFileName,
                        onProgress = onProgress
                    )
                }
            }

            if (copiedBytes < 128L) {
                return@withContext Result.failure(IllegalArgumentException("الملف المستورد فارغ أو تالف."))
            }

            val headerResult = GgufHeaderReader.readFromFile(tempFile)
            val metadata = headerResult.getOrElse { err ->
                return@withContext Result.failure(
                    IllegalArgumentException(err.message ?: "ملف النموذج ليس بصيغة GGUF صالحة.")
                )
            }

            // Replace any previous model cleanly so user doesn't waste 1+ GB on duplicates
            modelsDir.listFiles()?.forEach { existing ->
                if (existing.isFile && existing != tempFile && existing.name.endsWith(".gguf", ignoreCase = true)) {
                    existing.delete()
                }
            }
            val finalFile = File(modelsDir, targetFileName)
            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }

            Result.success(
                LocalAiModelInfo(
                    fileName = finalFile.name,
                    absolutePath = finalFile.absolutePath,
                    sizeBytes = finalFile.length(),
                    architecture = metadata.architecture,
                    modelName = metadata.modelName.ifBlank { finalFile.nameWithoutExtension },
                    ggufVersion = metadata.version,
                    isArchitectureKnownSupported = metadata.isKnownSupported
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: Exception) {
            tempFile.delete()
            Result.failure(e)
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    fun deleteStoredModel(path: String?): Boolean {
        var deletedAny = false
        if (!path.isNullOrBlank()) {
            val file = File(path)
            if (file.exists()) {
                deletedAny = file.delete() || deletedAny
            }
        }
        modelsDir.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(".gguf", ignoreCase = true) || file.name.endsWith(".tmp"))) {
                deletedAny = file.delete() || deletedAny
            }
        }
        return deletedAny
    }

    private suspend fun copyStreamWithProgress(
        input: java.io.InputStream,
        destFile: File,
        expectedBytes: Long,
        fileName: String,
        onProgress: (String, Long, Long) -> Unit
    ): Long {
        var copied = 0L
        var lastEmit = 0L
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        BufferedOutputStream(FileOutputStream(destFile), COPY_BUFFER_SIZE).use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
                copied += read
                val now = System.currentTimeMillis()
                if (now - lastEmit >= PROGRESS_THROTTLE_MS) {
                    lastEmit = now
                    onProgress(fileName, copied, expectedBytes)
                }
            }
            out.flush()
        }
        onProgress(fileName, copied, if (expectedBytes > 0L) expectedBytes else copied)
        return copied
    }

    private fun peekIsZip(uri: Uri): Boolean {
        return try {
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                val header = ByteArray(4)
                val read = stream.read(header)
                read >= 4 &&
                    header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = "local_model.gguf"
        var size = -1L
        try {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val queriedName = cursor.getString(nameIdx)
                        if (!queriedName.isNullOrBlank()) name = queriedName
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        } catch (_: Exception) {
            // Keep safe defaults
        }
        return name to size
    }

    private fun availableInternalBytes(): Long {
        return try {
            val stat = StatFs(modelsDir.absolutePath)
            stat.availableBytes
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }

    companion object {
        const val MODELS_DIR_NAME = "local_ai_models"
        private const val COPY_BUFFER_SIZE = 128 * 1024
        private const val PROGRESS_THROTTLE_MS = 180L
        private const val SAFETY_MARGIN_BYTES = 128L * 1024L * 1024L
        private const val MIN_UNKNOWN_FREE_BYTES = 1_300L * 1024L * 1024L

        fun computeRamProfile(
            totalRamMb: Long,
            availableRamMb: Long,
            cpuCores: Int
        ): RamPerformanceProfile {
            val safeCores = cpuCores.coerceAtLeast(1)
            return when {
                totalRamMb <= 4_600L -> RamPerformanceProfile(
                    totalRamMb = totalRamMb,
                    availableRamMb = availableRamMb,
                    cpuCores = safeCores,
                    tier = RamPerformanceTier.LOW,
                    numThreads = (safeCores - 1).coerceIn(1, 2),
                    contextLength = 1024,
                    batchSize = 128,
                    useMmap = true,
                    lowRamWarning = true
                )

                totalRamMb <= 9_200L -> RamPerformanceProfile(
                    totalRamMb = totalRamMb,
                    availableRamMb = availableRamMb,
                    cpuCores = safeCores,
                    tier = RamPerformanceTier.BALANCED,
                    numThreads = (safeCores / 2).coerceIn(2, 4),
                    contextLength = 2048,
                    batchSize = 256,
                    useMmap = true,
                    lowRamWarning = availableRamMb < 1_700L
                )

                else -> RamPerformanceProfile(
                    totalRamMb = totalRamMb,
                    availableRamMb = availableRamMb,
                    cpuCores = safeCores,
                    tier = RamPerformanceTier.FAST,
                    numThreads = (safeCores - 2).coerceIn(4, 6),
                    contextLength = 2048,
                    batchSize = 512,
                    useMmap = true,
                    lowRamWarning = availableRamMb < 1_700L
                )
            }
        }

        /**
         * Rejects Zip-Slip traversal paths, macOS metadata entries, and non-GGUF files.
         * Returns a clean single-segment filename ending with `.gguf`, or null if unsafe/not GGUF.
         */
        fun extractSafeGgufEntryName(entryName: String): String? {
            val normalized = entryName.replace('\\', '/').trim()
            if (normalized.isEmpty()) return null
            if (normalized.startsWith("/") || normalized.contains("../") || normalized == "..") return null
            if (normalized.startsWith("__MACOSX/") || normalized.contains("/._")) return null
            val baseName = normalized.substringAfterLast('/')
            if (baseName.isEmpty() || !baseName.lowercase().endsWith(".gguf")) return null
            return sanitizeGgufFileName(baseName)
        }

        fun sanitizeGgufFileName(rawName: String): String {
            val base = rawName.replace('\\', '/').substringAfterLast('/').trim()
            val cleaned = base.replace(Regex("""[^a-zA-Z0-9._\-]"""), "_").trim('_', '.')
            val stem = cleaned
                .removeSuffix(".zip")
                .removeSuffix(".ZIP")
                .removeSuffix(".gguf")
                .removeSuffix(".GGUF")
                .ifBlank { "local_model" }
            return "${stem.take(96)}.gguf"
        }
    }
}
