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

enum class AiProvider(
    val rawValue: String,
    val displayName: String,
    val shortBadge: String,
    val requiresApiKey: Boolean = true
) {
    LOCAL("local", "محلي مستقل", "محلي", requiresApiKey = false),
    LOCAL_AI("local_ai", "AI محلي", "AI محلي", requiresApiKey = false),
    STANDARD("standard", "بدون AI (مجاني)", "مجاني", requiresApiKey = false),
    GEMINI("gemini", "Google Gemini", "Gemini", requiresApiKey = true),
    OPENAI("openai", "OpenAI Platform", "OpenAI", requiresApiKey = true);

    companion object {
        fun fromRaw(value: String?): AiProvider =
            entries.firstOrNull { it.rawValue.equals(value?.trim(), ignoreCase = true) } ?: LOCAL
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

enum class ArabicDialect(
    val rawValue: String,
    val arabicLabel: String
) {
    MSA("msa", "الفصحى"),
    IRAQI("iraqi", "العراقية");

    companion object {
        fun fromRaw(value: String?): ArabicDialect =
            entries.firstOrNull { it.rawValue.equals(value?.trim(), ignoreCase = true) } ?: MSA
    }
}

enum class GlossaryGender(val rawValue: String, val arabicLabel: String) {
    MALE("male", "مذكر"),
    FEMALE("female", "مؤنث"),
    UNKNOWN("unknown", "غير محدد");

    companion object {
        fun fromRaw(value: String): GlossaryGender =
            when (value.trim().lowercase()) {
                "male", "m", "مذكر" -> MALE
                "female", "f", "مؤنث" -> FEMALE
                else -> UNKNOWN
            }
    }
}

data class GlossaryEntry(
    val key: String,
    val originalName: String,
    val arabicName: String,
    val gender: GlossaryGender = GlossaryGender.UNKNOWN,
    val hasAl: Boolean = arabicName.trim().startsWith("ال")
)

enum class LogLevel {
    INFO,
    WARN,
    ERROR
}

data class DiagnosticLogEntry(
    val timestampMs: Long = System.currentTimeMillis(),
    val level: LogLevel,
    val source: String,
    val message: String
)

sealed interface JsonPathSegment {
    data class Key(val name: String) : JsonPathSegment
    data class Index(val index: Int) : JsonPathSegment
}

/**
 * Describes a contiguous block of RPG Maker MV/MZ code=401 (Show Text) or code=405
 * (Scrolling Text) commands merged into one multi-line entry for natural translation flow.
 */
data class Grouped401Block(
    val listPath: List<JsonPathSegment>,
    val startIndex: Int,
    val count: Int,
    val indent: Int
)

/**
 * Describes a safe single-string target inside a choice branch mirror (code=402)
 * synced automatically from its corresponding translated code=102 choice entry.
 */
data class SyncTargetPath(
    val path: List<JsonPathSegment>
)

data class ExtractedEntry(
    val id: Int,
    val text: String,
    val path: List<JsonPathSegment>,
    val grouped401: Grouped401Block? = null,
    val wrapPrefix: String = "",
    val wrapSuffix: String = "",
    val speakerContext: String? = null,
    val contextTag: String? = null,
    val syncPaths: List<SyncTargetPath> = emptyList(),
    val isScriptLiteral: Boolean = false,
    val speakerGender: String? = null,
    val listenerGender: String? = null
)

sealed interface ParseResult {
    data class Success(val entries: List<ExtractedEntry>) : ParseResult
    data object NoText : ParseResult
    data class Error(val reason: String) : ParseResult
}

data class ImportedFilePayload(
    val filePath: String,
    val fileName: String,
    val isJson: Boolean,
    val rawBytes: ByteArray
) {
    val isTxt: Boolean
        get() = com.example.engine.PlainTextParser.isTxtFile(fileName)

    val isSupported: Boolean
        get() = isJson || isTxt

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
