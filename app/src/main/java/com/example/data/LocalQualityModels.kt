package com.example.data

import com.example.engine.PostCorrectionRule

data class ImportTmResult(
    val importedCount: Int,
    val skippedUserEditedCount: Int,
    val invalidLineCount: Int
)

enum class ReviewFilter(val label: String) {
    ALL("الكل"),
    WARNINGS("تنبيهات"),
    USER_EDITED("معدّل يدوياً"),
    SUSPICIOUS("مشكوك فيه"),
    UNTRANSLATED("غير مترجم")
}

data class ReviewItem(
    val id: Int,
    val sourceText: String,
    val currentText: String,
    val autoOriginalText: String,
    val hasWarning: Boolean,
    val isUserEdited: Boolean,
    val isSuspicious: Boolean,
    val isUntranslated: Boolean,
    val contextTag: String? = null
)

data class ReviewEditUndoRecord(
    val entryId: Int,
    val previousText: String,
    val previousHadWarning: Boolean,
    val previousUserEdited: Boolean
)

data class FileReviewLoadResult(
    val file: FileQueueEntity,
    val items: List<ReviewItem>,
    val originalSizeBytes: Long,
    val originalSha256: String,
    val errorMessage: String? = null
)

data class PostRuleImportPreview(
    val rules: List<PostCorrectionRule>,
    val skippedLines: Int,
    val conflicts: List<String>,
    val affectedEntriesCount: Int,
    val previewFileName: String?
)
