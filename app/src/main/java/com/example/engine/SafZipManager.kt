package com.example.engine

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.example.data.FileQueueEntity
import com.example.data.ImportedFilePayload
import com.example.data.SessionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Zero-permission Storage Access Framework & safe ZIP archive handler.
 * Defends against ZIP path traversal (Zip Slip) and normalizes folder prefixes cleanly.
 */
object SafZipManager {

    private const val MAX_ZIP_ENTRIES = 2000
    private const val MAX_SINGLE_FILE_BYTES = 50L * 1024L * 1024L // 50 MB guard
    private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 250L * 1024L * 1024L // 250 MB guard

    suspend fun importFromZipUri(
        context: Context,
        zipUri: Uri
    ): List<ImportedFilePayload> = withContext(Dispatchers.IO) {
        val rawEntries = mutableListOf<Pair<String, ByteArray>>()
        val seenPaths = mutableSetOf<String>()
        var totalBytes = 0L

        context.contentResolver.openInputStream(zipUri)?.use { input ->
            ZipInputStream(input.buffered()).use { zis ->
                val buffer = ByteArray(8192)
                var count = 0
                while (true) {
                    val entry = zis.nextEntry ?: break
                    count++
                    if (count > MAX_ZIP_ENTRIES) {
                        throw IllegalArgumentException("الأرشيف يحتوي على عدد كبير جداً من الملفات.")
                    }
                    if (!entry.isDirectory) {
                        val sanitized = sanitizeArchivePath(entry.name)
                        if (sanitized != null &&
                            !sanitized.startsWith("__MACOSX/", ignoreCase = true) &&
                            !sanitized.substringAfterLast('/').startsWith("._") &&
                            seenPaths.add(sanitized.lowercase())
                        ) {
                            val out = ByteArrayOutputStream()
                            var fileBytes = 0L
                            while (true) {
                                val read = zis.read(buffer)
                                if (read <= 0) break
                                fileBytes += read
                                totalBytes += read
                                if (fileBytes > MAX_SINGLE_FILE_BYTES || totalBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                                    throw IllegalArgumentException("حجم الملفات داخل الأرشيف يتجاوز الحد المسموح به.")
                                }
                                out.write(buffer, 0, read)
                            }
                            rawEntries.add(sanitized to out.toByteArray())
                        }
                    }
                    zis.closeEntry()
                }
            }
        } ?: throw IllegalStateException("تعذر فتح ملف ZIP المحدد.")

        val normalized = stripCommonDataPrefix(rawEntries)
        normalized.map { (path, bytes) ->
            val name = path.substringAfterLast('/')
            ImportedFilePayload(
                filePath = path,
                fileName = name,
                isJson = name.lowercase().endsWith(".json"),
                rawBytes = bytes
            )
        }
    }

    suspend fun importFromTreeUri(
        context: Context,
        treeUri: Uri
    ): List<ImportedFilePayload> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rawEntries = mutableListOf<Pair<String, ByteArray>>()
        val seenPaths = mutableSetOf<String>()

        fun traverse(parentDocId: String, prefix: String) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            )
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)

                while (cursor.moveToNext()) {
                    if (rawEntries.size >= MAX_ZIP_ENTRIES) return
                    val docId = cursor.getString(idCol) ?: continue
                    val displayName = cursor.getString(nameCol) ?: continue
                    val mime = cursor.getString(mimeCol) ?: ""
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                    val relativePath = if (prefix.isEmpty()) displayName else "$prefix/$displayName"

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        traverse(docId, relativePath)
                    } else {
                        val sanitized = sanitizeArchivePath(relativePath) ?: continue
                        if (size > MAX_SINGLE_FILE_BYTES) continue
                        if (!seenPaths.add(sanitized.lowercase())) continue
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        val bytes = resolver.openInputStream(docUri)?.use { it.readBytes() } ?: continue
                        rawEntries.add(sanitized to bytes)
                    }
                }
            }
        }

        traverse(rootDocId, "")
        val normalized = stripCommonDataPrefix(rawEntries)
        normalized.map { (path, bytes) ->
            val name = path.substringAfterLast('/')
            ImportedFilePayload(
                filePath = path,
                fileName = name,
                isJson = PlainTextParser.isJsonFile(name),
                rawBytes = bytes
            )
        }
    }

    suspend fun importFromDocumentUris(
        context: Context,
        uris: List<Uri>
    ): List<ImportedFilePayload> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val results = mutableListOf<ImportedFilePayload>()
        val seenNames = mutableSetOf<String>()

        for (uri in uris) {
            if (results.size >= MAX_ZIP_ENTRIES) break
            var displayName: String? = null
            var declaredSize = 0L
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        declaredSize = cursor.getLong(sizeIdx)
                    }
                }
            }
            val rawName = displayName?.trim()?.takeIf { it.isNotEmpty() }
                ?: uri.lastPathSegment?.substringAfterLast('/')?.trim()
                ?: continue
            if (declaredSize > MAX_SINGLE_FILE_BYTES) {
                throw IllegalArgumentException("حجم الملف $rawName يتجاوز الحد المسموح به.")
            }
            val cleanName = rawName.substringAfterLast('/').substringAfterLast('\\')
            if (!seenNames.add(cleanName.lowercase())) continue

            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var fileBytes = 0L
            resolver.openInputStream(uri)?.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    fileBytes += read
                    if (fileBytes > MAX_SINGLE_FILE_BYTES) {
                        throw IllegalArgumentException("حجم الملف $cleanName يتجاوز الحد المسموح به.")
                    }
                    out.write(buffer, 0, read)
                }
            } ?: continue

            results.add(
                ImportedFilePayload(
                    filePath = cleanName,
                    fileName = cleanName,
                    isJson = PlainTextParser.isJsonFile(cleanName),
                    rawBytes = out.toByteArray()
                )
            )
        }
        results
    }

    data class ZipExportResult(
        val exportedCount: Int,
        val skippedFiles: List<Pair<String, String>>
    )

    suspend fun exportAllAsZip(
        context: Context,
        destZipUri: Uri,
        repository: SessionRepository,
        files: List<FileQueueEntity>
    ): ZipExportResult = withContext(Dispatchers.IO) {
        val writtenNames = mutableSetOf<String>()
        val skipped = mutableListOf<Pair<String, String>>()
        var exportedCount = 0
        openWriteStream(context.contentResolver, destZipUri)?.use { outStream ->
            ZipOutputStream(outStream.buffered()).use { zos ->
                for (entity in files) {
                    val safeName = sanitizeArchivePath(entity.filePath) ?: sanitizeArchivePath(entity.fileName) ?: continue
                    if (!writtenNames.add(safeName.lowercase())) continue
                    val bytes = repository.readTranslatedOrOriginalBytes(entity)
                    if (bytes.isEmpty()) {
                        skipped.add(entity.fileName to "الملف فارغ (0 بايت) وتم استبعاده من التصدير.")
                        continue
                    }
                    if (PlainTextParser.isJsonFile(entity.fileName)) {
                        val origJson = repository.readOriginalText(entity.originalFileRef)
                        val outJson = bytes.toString(Charsets.UTF_8)
                        val audit = RpgmStructuralAuditor.auditJson(entity.fileName, origJson, outJson)
                        if (audit is RpgmStructuralAuditor.AuditResult.Invalid) {
                            skipped.add(entity.fileName to audit.reason)
                            continue
                        }
                    }
                    val entry = ZipEntry(safeName)
                    zos.putNextEntry(entry)
                    zos.write(bytes)
                    zos.closeEntry()
                    exportedCount++
                }
                zos.finish()
            }
        } ?: throw IllegalStateException("تعذر إنشاء ملف ZIP في الموقع المحدد.")
        ZipExportResult(exportedCount = exportedCount, skippedFiles = skipped)
    }

    suspend fun writeBytesToUri(
        context: Context,
        destUri: Uri,
        bytes: ByteArray
    ) = withContext(Dispatchers.IO) {
        if (bytes.isEmpty()) {
            throw IllegalStateException("المحتوى المراد حفظه فارغ (0 بايت).")
        }
        openWriteStream(context.contentResolver, destUri)?.use { out ->
            out.write(bytes)
            out.flush()
        } ?: throw IllegalStateException("تعذر الكتابة إلى الملف المحدد.")
    }

    /**
     * Saves or overwrites a translated file (.json or .txt) inside the user-chosen SAF directory.
     */
    suspend fun saveFileToOutputTree(
        context: Context,
        treeUri: Uri,
        fileName: String,
        bytes: ByteArray
    ): Boolean = withContext(Dispatchers.IO) {
        if (bytes.isEmpty()) return@withContext false
        val resolver = context.contentResolver
        var createdUri: Uri? = null
        try {
            val cleanName = fileName.substringAfterLast('/').substringAfterLast('\\')
            val mimeType = when {
                PlainTextParser.isTxtFile(cleanName) -> "text/plain"
                PlainTextParser.isJsonFile(cleanName) -> "application/json"
                else -> "application/octet-stream"
            }
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            val existingUri = findChildDocumentUri(context, treeUri, rootDocId, cleanName)
            val targetUri = existingUri ?: DocumentsContract.createDocument(
                resolver,
                parentDocUri,
                mimeType,
                cleanName
            )?.also { createdUri = it } ?: return@withContext false

            val wrote = openWriteStream(resolver, targetUri)?.use { out ->
                out.write(bytes)
                out.flush()
                true
            } ?: false
            if (!wrote) {
                createdUri?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            }
            wrote
        } catch (_: Exception) {
            createdUri?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            false
        }
    }

    private fun openWriteStream(
        resolver: android.content.ContentResolver,
        uri: Uri
    ): java.io.OutputStream? {
        return try {
            resolver.openOutputStream(uri, "wt")
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        } ?: resolver.openOutputStream(uri, "w")
    }

    private fun findChildDocumentUri(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        targetName: String
    ): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameCol) ?: continue
                if (name.equals(targetName, ignoreCase = false)) {
                    val docId = cursor.getString(idCol) ?: continue
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                }
            }
        }
        return null
    }

    internal fun sanitizeArchivePath(rawPath: String): String? {
        if (rawPath.contains('\u0000')) return null
        val normalized = rawPath.replace('\\', '/').trim()
        if (normalized.isEmpty() || normalized.startsWith("/") || normalized.contains(':')) return null
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return null
        if (segments.any { it == ".." }) return null
        return segments.joinToString("/")
    }

    private fun stripCommonDataPrefix(
        entries: List<Pair<String, ByteArray>>
    ): List<Pair<String, ByteArray>> {
        if (entries.isEmpty()) return emptyList()
        val dataPrefixed = entries.all { (path, _) ->
            val parts = path.split('/')
            parts.size >= 2 && parts.dropLast(1).any { it.equals("data", ignoreCase = true) }
        }
        if (dataPrefixed) {
            return entries.map { (path, bytes) ->
                val parts = path.split('/')
                val dataIndex = parts.dropLast(1).indexOfLast { it.equals("data", ignoreCase = true) }
                val relative = parts.subList(dataIndex + 1, parts.size).joinToString("/")
                relative to bytes
            }
        }
        // If all entries share a single top-level wrapper folder, peel it off
        val firstSegments = entries.map { it.first.substringBefore('/', "") }.toSet()
        if (firstSegments.size == 1 && firstSegments.first().isNotEmpty() &&
            entries.all { it.first.contains('/') }
        ) {
            val prefix = firstSegments.first() + "/"
            return entries.map { (path, bytes) -> path.removePrefix(prefix) to bytes }
        }
        return entries
    }
}
