package com.example.data

enum class LocalAiRunMode(
    val rawValue: String,
    val arabicLabel: String
) {
    EMBEDDED("embedded", "مدمج داخل التطبيق"),
    LOCAL_SERVER("local_server", "خادم محلي (Termux)");

    companion object {
        fun fromRaw(value: String?): LocalAiRunMode =
            entries.firstOrNull { it.rawValue.equals(value?.trim(), ignoreCase = true) } ?: EMBEDDED
    }
}

enum class RamPerformanceTier(
    val arabicLabel: String,
    val descriptionArabic: String
) {
    LOW("اقتصادي", "مناسب للأجهزة حتى 4GB RAM"),
    BALANCED("متوازن", "مناسب للأجهزة 6GB–8GB RAM"),
    FAST("سريع", "مناسب للأجهزة 10GB+ RAM")
}

data class RamPerformanceProfile(
    val totalRamMb: Long,
    val availableRamMb: Long,
    val cpuCores: Int,
    val tier: RamPerformanceTier,
    val numThreads: Int,
    val contextLength: Int,
    val batchSize: Int,
    val useMmap: Boolean,
    val lowRamWarning: Boolean
)

data class LocalAiModelInfo(
    val fileName: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val architecture: String,
    val modelName: String,
    val ggufVersion: Int,
    val isArchitectureKnownSupported: Boolean
) {
    val sizeGbLabel: String
        get() {
            val gb = sizeBytes / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 0.99) {
                String.format(java.util.Locale.US, "%.2f GB", gb)
            } else {
                val mb = sizeBytes / (1024.0 * 1024.0)
                String.format(java.util.Locale.US, "%.0f MB", mb)
            }
        }
}

sealed interface LocalAiImportState {
    data object Idle : LocalAiImportState
    data class Importing(
        val fileName: String,
        val bytesCopied: Long,
        val totalBytes: Long
    ) : LocalAiImportState {
        val progress: Float?
            get() = if (totalBytes > 0L) (bytesCopied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
    }
    data class Error(val message: String) : LocalAiImportState
}

sealed interface LocalAiServerStatus {
    data object Unknown : LocalAiServerStatus
    data object Checking : LocalAiServerStatus
    data class Connected(
        val serverUrl: String,
        val modelName: String
    ) : LocalAiServerStatus
    data class Error(val message: String) : LocalAiServerStatus
}

data class LocalAiUiState(
    val runMode: LocalAiRunMode = LocalAiRunMode.EMBEDDED,
    val modelInfo: LocalAiModelInfo? = null,
    val importState: LocalAiImportState = LocalAiImportState.Idle,
    val ramProfile: RamPerformanceProfile? = null,
    val serverUrl: String = DEFAULT_LOCAL_AI_SERVER_URL,
    val serverStatus: LocalAiServerStatus = LocalAiServerStatus.Unknown,
    val isModelLoadedInMemory: Boolean = false,
    val isTesting: Boolean = false,
    val testResult: String? = null,
    val testError: String? = null
) {
    val isReady: Boolean
        get() = when (runMode) {
            LocalAiRunMode.EMBEDDED -> modelInfo != null
            LocalAiRunMode.LOCAL_SERVER -> serverUrl.isNotBlank()
        }

    companion object {
        const val DEFAULT_LOCAL_AI_SERVER_URL = "http://127.0.0.1:8080"
    }
}
