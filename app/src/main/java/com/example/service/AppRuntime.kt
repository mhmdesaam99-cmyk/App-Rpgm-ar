package com.example.service

import android.content.Context
import com.example.data.DiagnosticLogEntry
import com.example.data.LogLevel
import com.example.data.SecureApiKeyStore
import com.example.data.SessionRepository
import com.example.data.TranslatorDatabase
import com.example.engine.GeminiTranslatorEngine
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class RuntimeTranslationSnapshot(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val isSplittingFallback: Boolean = false,
    val isBuildingGlossary: Boolean = false,
    val isProofreading: Boolean = false,
    val activeFilePath: String? = null,
    val rateLimitWaitSeconds: Long? = null,
    val selectedModel: String = SecureApiKeyStore.DEFAULT_MODEL,
    val isModelFallback: Boolean = false,
    val autoModelEnabled: Boolean = true,
    val availableModels: List<String> = GeminiTranslatorEngine.DEFAULT_MODEL_CHAIN
)

/**
 * Application-scoped dependency container and live event bus shared cleanly
 * between TranslationForegroundService and TranslatorViewModel without leaking Activities.
 */
object AppRuntime {
    private const val MAX_LOGS = 250

    @Volatile
    private var database: TranslatorDatabase? = null

    @Volatile
    private var repository: SessionRepository? = null

    @Volatile
    private var apiKeyStore: SecureApiKeyStore? = null

    val translatorEngine: GeminiTranslatorEngine by lazy { GeminiTranslatorEngine() }

    private val _snapshot = MutableStateFlow(RuntimeTranslationSnapshot())
    val snapshot: StateFlow<RuntimeTranslationSnapshot> = _snapshot.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 24)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _logs = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
    val logs: StateFlow<List<DiagnosticLogEntry>> = _logs.asStateFlow()

    fun getRepository(context: Context): SessionRepository {
        return repository ?: synchronized(this) {
            val appCtx = context.applicationContext
            val db = database ?: TranslatorDatabase.getInstance(appCtx).also { database = it }
            repository ?: SessionRepository(appCtx, db.translatorDao()).also { repository = it }
        }
    }

    fun getApiKeyStore(context: Context): SecureApiKeyStore {
        return apiKeyStore ?: synchronized(this) {
            apiKeyStore ?: SecureApiKeyStore(context.applicationContext).also {
                apiKeyStore = it
                _snapshot.update { cur ->
                    cur.copy(
                        selectedModel = it.getSelectedModel(),
                        isModelFallback = it.isModelFallback(),
                        autoModelEnabled = it.isAutoModelEnabled()
                    )
                }
            }
        }
    }

    fun updateSnapshot(transform: (RuntimeTranslationSnapshot) -> RuntimeTranslationSnapshot) {
        _snapshot.update(transform)
    }

    fun emitMessage(text: String) {
        _messages.tryEmit(text)
    }

    fun appendLog(level: LogLevel, source: String, message: String) {
        val entry = DiagnosticLogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            source = source,
            message = message
        )
        _logs.update { current ->
            val updated = current + entry
            if (updated.size > MAX_LOGS) updated.takeLast(MAX_LOGS) else updated
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
