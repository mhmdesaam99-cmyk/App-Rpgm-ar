package com.example.service

import android.content.Context
import com.example.data.AiProvider
import com.example.data.DiagnosticLogEntry
import com.example.data.LocalAiUiState
import com.example.data.LocalQualityRepository
import com.example.data.LogLevel
import com.example.data.SecureApiKeyStore
import com.example.data.SessionRepository
import com.example.data.TranslatorDatabase
import com.example.engine.EmbeddedLlamaRuntime
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.LocalAiTranslatorEngine
import com.example.engine.LocalModelStorage
import com.example.engine.LocalServerLlamaRuntime
import com.example.engine.LocalTranslatorEngine
import com.example.engine.OpenAiTranslatorEngine
import com.example.engine.StandardTranslatorEngine
import com.example.engine.TranslatorApiEngine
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
    val activeProvider: AiProvider = AiProvider.LOCAL,
    val selectedModel: String = SecureApiKeyStore.DEFAULT_LOCAL_MODEL,
    val isModelFallback: Boolean = false,
    val autoModelEnabled: Boolean = true,
    val availableModels: List<String> = LocalTranslatorEngine.DEFAULT_MODE_CHAIN,
    val tmHits: Int = 0,
    val dictHits: Int = 0,
    val engineHits: Int = 0,
    val localWarningCount: Int = 0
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

    @Volatile
    private var localQualityRepository: LocalQualityRepository? = null

    @Volatile
    private var localModelStorage: LocalModelStorage? = null

    @Volatile
    private var embeddedLlamaRuntime: EmbeddedLlamaRuntime? = null

    @Volatile
    private var localServerLlamaRuntime: LocalServerLlamaRuntime? = null

    @Volatile
    private var localAiEngineInstance: LocalAiTranslatorEngine? = null

    private val _localAiState = MutableStateFlow(LocalAiUiState())
    val localAiState: StateFlow<LocalAiUiState> = _localAiState.asStateFlow()

    fun updateLocalAiState(transform: (LocalAiUiState) -> LocalAiUiState) {
        _localAiState.update(transform)
    }

    fun getLocalModelStorage(context: Context): LocalModelStorage {
        return localModelStorage ?: synchronized(this) {
            localModelStorage ?: LocalModelStorage(context.applicationContext).also {
                localModelStorage = it
            }
        }
    }

    fun getLocalServerRuntime(context: Context): LocalServerLlamaRuntime {
        val store = getApiKeyStore(context)
        return localServerLlamaRuntime ?: synchronized(this) {
            localServerLlamaRuntime ?: LocalServerLlamaRuntime(
                serverUrlProvider = { store.getLocalAiServerUrl() }
            ).also { localServerLlamaRuntime = it }
        }
    }

    fun getEmbeddedLlamaRuntime(context: Context): EmbeddedLlamaRuntime {
        val appCtx = context.applicationContext
        val store = getApiKeyStore(appCtx)
        val storage = getLocalModelStorage(appCtx)
        return embeddedLlamaRuntime ?: synchronized(this) {
            embeddedLlamaRuntime ?: EmbeddedLlamaRuntime(
                context = appCtx,
                modelPathProvider = { store.getLocalAiModelPath() },
                ramProfileProvider = {
                    _localAiState.value.ramProfile ?: storage.inspectDeviceRam()
                },
                onLoadedChanged = { loaded ->
                    _localAiState.update { it.copy(isModelLoadedInMemory = loaded) }
                }
            ).also { embeddedLlamaRuntime = it }
        }
    }

    fun getLocalAiEngine(context: Context): LocalAiTranslatorEngine {
        val appCtx = context.applicationContext
        val store = getApiKeyStore(appCtx)
        return localAiEngineInstance ?: synchronized(this) {
            localAiEngineInstance ?: LocalAiTranslatorEngine(
                runModeProvider = { store.getLocalAiRunMode() },
                embeddedRuntime = getEmbeddedLlamaRuntime(appCtx),
                serverRuntime = getLocalServerRuntime(appCtx)
            ).also { localAiEngineInstance = it }
        }
    }

    fun releaseLocalAiRuntime() {
        embeddedLlamaRuntime?.release()
    }

    val translatorEngine: GeminiTranslatorEngine by lazy {
        GeminiTranslatorEngine(
            arabicDialectProvider = {
                apiKeyStore?.getArabicDialect() ?: com.example.data.ArabicDialect.MSA
            }
        )
    }
    val openAiEngine: OpenAiTranslatorEngine by lazy {
        OpenAiTranslatorEngine(
            arabicDialectProvider = {
                apiKeyStore?.getArabicDialect() ?: com.example.data.ArabicDialect.MSA
            }
        )
    }
    val standardEngine: StandardTranslatorEngine by lazy {
        StandardTranslatorEngine(
            extractionFilterProvider = {
                (apiKeyStore?.getExtractionFilter() ?: com.example.data.ExtractionFilterConfig()).copy(
                    hideTags = true,
                    inlinePattern = com.example.data.HideTagInlinePattern.BRACKET_NUM,
                    hideNamesAndVars = true,
                    hideColorsAndStyles = true,
                    hideFlowAndWait = true,
                    hideSpeakerTags = true,
                    hidePluginAndPlaceholders = true,
                    hideNewlineEscapes = true
                )
            },
            postCorrectionRulesProvider = {
                localQualityRepository?.getRulesSnapshot().orEmpty()
            }
        )
    }
    val localEngine: LocalTranslatorEngine by lazy {
        LocalTranslatorEngine(
            sourceLangProvider = {
                apiKeyStore?.getLocalSourceLanguage() ?: SecureApiKeyStore.DEFAULT_LOCAL_SOURCE_LANG
            },
            builtInGlossaryEnabledProvider = {
                apiKeyStore?.isBuiltInRpgGlossaryEnabled() ?: true
            },
            smartSplitEnabledProvider = {
                apiKeyStore?.isLocalSmartSplitEnabled() ?: true
            },
            arabicRefinerEnabledProvider = {
                apiKeyStore?.isLocalArabicRefinerEnabled() ?: true
            },
            tmEnabledProvider = {
                apiKeyStore?.isLocalTmEnabled() ?: true
            },
            tmLookupProvider = { src, dst, orig ->
                localQualityRepository?.lookupTm(src, dst, orig)
                    ?.takeUnless { entry ->
                        dst.equals("ar", ignoreCase = true) &&
                            entry.origin == com.example.data.TmOrigin.AUTO_MLKIT.rawValue &&
                            com.example.engine.PostCorrectionRules.isUntranslatedLatinEcho(orig, entry.translation)
                    }
                    ?.translation
            },
            tmSaveProvider = { src, dst, orig, trans, origin ->
                localQualityRepository?.saveTmEntry(src, dst, orig, trans, origin)
            },
            postCorrectionRulesProvider = {
                localQualityRepository?.getRulesSnapshot().orEmpty()
            },
            extractionFilterProvider = {
                apiKeyStore?.getExtractionFilter() ?: com.example.data.ExtractionFilterConfig()
            },
            onLocalStatsDelta = { tmD, dictD, engD, warnD ->
                _snapshot.update { cur ->
                    cur.copy(
                        tmHits = cur.tmHits + tmD,
                        dictHits = cur.dictHits + dictD,
                        engineHits = cur.engineHits + engD,
                        localWarningCount = cur.localWarningCount + warnD
                    )
                }
            }
        )
    }

    fun engineFor(provider: AiProvider, context: Context? = null): TranslatorApiEngine = when (provider) {
        AiProvider.GEMINI -> translatorEngine
        AiProvider.OPENAI -> openAiEngine
        AiProvider.STANDARD -> standardEngine
        AiProvider.LOCAL -> localEngine
        AiProvider.LOCAL_AI -> localAiEngineInstance
            ?: (context?.let { getLocalAiEngine(it) })
            ?: error("LocalAiTranslatorEngine requires Context initialization")
    }

    fun defaultModelsFor(provider: AiProvider): List<String> = when (provider) {
        AiProvider.GEMINI -> GeminiTranslatorEngine.DEFAULT_MODEL_CHAIN
        AiProvider.OPENAI -> OpenAiTranslatorEngine.DEFAULT_MODEL_CHAIN
        AiProvider.STANDARD -> StandardTranslatorEngine.DEFAULT_ENGINE_CHAIN
        AiProvider.LOCAL -> LocalTranslatorEngine.DEFAULT_MODE_CHAIN
        AiProvider.LOCAL_AI -> LocalAiTranslatorEngine.DEFAULT_MODE_CHAIN
    }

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
            if (localQualityRepository == null) {
                localQualityRepository = LocalQualityRepository(appCtx, db.translationMemoryDao())
            }
            repository ?: SessionRepository(appCtx, db.translatorDao()).also { repository = it }
        }
    }

    fun getLocalQualityRepository(context: Context): LocalQualityRepository {
        return localQualityRepository ?: synchronized(this) {
            val appCtx = context.applicationContext
            val db = database ?: TranslatorDatabase.getInstance(appCtx).also { database = it }
            localQualityRepository ?: LocalQualityRepository(appCtx, db.translationMemoryDao()).also {
                localQualityRepository = it
            }
        }
    }

    fun resetLocalStats() {
        _snapshot.update {
            it.copy(
                tmHits = 0,
                dictHits = 0,
                engineHits = 0,
                localWarningCount = 0
            )
        }
    }

    fun getApiKeyStore(context: Context): SecureApiKeyStore {
        return apiKeyStore ?: synchronized(this) {
            apiKeyStore ?: SecureApiKeyStore(context.applicationContext).also {
                apiKeyStore = it
                val provider = it.getActiveProvider()
                _snapshot.update { cur ->
                    cur.copy(
                        activeProvider = provider,
                        selectedModel = it.getSelectedModel(provider),
                        isModelFallback = it.isModelFallback(provider),
                        autoModelEnabled = it.isAutoModelEnabled(provider),
                        availableModels = defaultModelsFor(provider)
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
