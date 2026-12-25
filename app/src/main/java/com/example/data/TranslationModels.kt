package com.example.data

enum class FileStatus(val rawValue: String) {
    PENDING("pending"),
    TRANSLATING("translating"),
    COMPLETED("completed"),
    SKIPPED("skipped"),
    ERROR("error");

    companion object {
        fun fromRaw(value: String): FileStatus =
            entries.firstOrNull { it.rawValue == value } ?: PENDING
    }
}

enum class TargetLanguage(
    val code: String,
    val arabicLabel: String,
    val englishName: String
) {
    ARABIC("ar", "العربية (Arabic)", "Arabic"),
    ENGLISH("en", "الإنجليزية (English)", "English"),
    SPANISH("es", "الإسبانية (Spanish)", "Spanish"),
    FRENCH("fr", "الفرنسية (French)", "French"),
    GERMAN("de", "الألمانية (German)", "German"),
    RUSSIAN("ru", "الروسية (Russian)", "Russian"),
    TURKISH("tr", "التركية (Turkish)", "Turkish"),
    JAPANESE("ja", "اليابانية (Japanese)", "Japanese"),
    KOREAN("ko", "الكورية (Korean)", "Korean"),
    CHINESE("zh", "الصينية المبسطة (Chinese)", "Simplified Chinese");

    companion object {
        fun fromCode(code: String): TargetLanguage =
            entries.firstOrNull { it.code == code } ?: ARABIC
    }
}

sealed interface JsonPathSegment {
    data class Key(val name: String) : JsonPathSegment
    data class Index(val index: Int) : JsonPathSegment
}

/**
 * Describes a contiguous block of RPG Maker MV code=401 (Show Text) commands
 * merged into one multi-line entry for natural translation flow.
 */
data class Grouped401Block(
    val listPath: List<JsonPathSegment>,
    val startIndex: Int,
    val count: Int,
    val indent: Int
)

data class ExtractedEntry(
    val id: Int,
    val text: String,
    val path: List<JsonPathSegment>,
    val grouped401: Grouped401Block? = null,
    val wrapPrefix: String = "",
    val wrapSuffix: String = ""
)

data class ImportedFilePayload(
    val filePath: String,
    val fileName: String,
    val isJson: Boolean,
    val rawBytes: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ImportedFilePayload) return false
        return filePath == other.filePath &&
            fileName == other.fileName &&
            isJson == other.isJson &&
            rawBytes.contentEquals(other.rawBytes)
    }

    override fun hashCode(): Int {
        var result = filePath.hashCode()
        result = 31 * result + fileName.hashCode()
        result = 31 * result + isJson.hashCode()
        result = 31 * result + rawBytes.contentHashCode()
        return result
    }
}
