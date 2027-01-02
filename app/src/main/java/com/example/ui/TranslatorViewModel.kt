package com.example.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.DocumentsContract
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.AiProvider
import com.example.data.DiagnosticLogEntry
import com.example.data.FileQueueEntity
import com.example.data.FileStatus
import com.example.data.GlossaryEntry
import com.example.data.ImportedFileOutcome
import com.example.data.ImportedFilePayload
import com.example.data.LocalAiImportState
import com.example.data.LocalAiRunMode
import com.example.data.LocalAiServerStatus
import com.example.data.LocalAiUiState
import com.example.data.LogLevel
import com.example.data.ParseResult
import com.example.data.PostRuleImportPreview
import com.example.data.ProviderConfig
import com.example.data.ProviderRoute
import com.example.data.ReviewEditUndoRecord
import com.example.data.ReviewItem
import com.example.data.SecureApiKeyStore
import com.example.data.SessionMetaEntity
import com.example.data.TargetLanguage
import com.example.data.TmOrigin
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.GlossaryTxtParser
import com.example.engine.LocalAiTranslatorEngine
import com.example.engine.LocalModelState
import com.example.engine.LocalTranslatorEngine
import com.example.engine.PlainTextParser
import com.example.engine.PostCorrectionRule
import com.example.engine.PostCorrectionRules
import com.example.engine.RpgmJsonParser
import com.example.engine.SafZipManager
import com.example.service.AppRuntime
import com.example.service.TranslationForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ScreenMode {
    LOADING,
    RECOVERY,
    UPLOAD,
    WORKSPACE
}

data class TranslatorUiState(
    val mode: ScreenMode = ScreenMode.LOADING,
    val sessionMeta: SessionMetaEntity? = null,
    val files: List<FileQueueEntity> = emptyList(),
    val glossary: List<GlossaryEntry> = emptyList(),
    val logs: List<DiagnosticLogEntry> = emptyList(),
    val isImporting: Boolean = false,
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val isSplittingFallback: Boolean = false,
    val isBuildingGlossary: Boolean = false,
    val isProofreading: Boolean = false,
    val isExportingZip: Boolean = false,
    val activeFilePath: String? = null,
    val rateLimitWaitSeconds: Long? = null,
    val activeProvider: AiProvider = AiProvider.LOCAL,
    val hasGeminiKey: Boolean = false,
    val hasOpenAiKey: Boolean = false,
    val hasApiKey: Boolean = false,
    val selectedModel: String = SecureApiKeyStore.DEFAULT_LOCAL_MODEL,
    val autoModelEnabled: Boolean = true,
    val availableModels: List<String> = LocalTranslatorEngine.DEFAULT_MODE_CHAIN,
    val isModelFallback: Boolean = false,
    val isRefreshingModel: Boolean = false,
    val localSourceLanguage: String = SecureApiKeyStore.DEFAULT_LOCAL_SOURCE_LANG,
    val builtInRpgGlossaryEnabled: Boolean = true,
    val localModelState: LocalModelState = LocalModelState.Unknown,
    val showLocalModelPromptDialog: Boolean = false,
    val pendingLocalRetryFilePath: String? = null,
    val batchDelayMs: Long = SecureApiKeyStore.DEFAULT_BATCH_DELAY_MS,
    val batchSize: Int = SecureApiKeyStore.DEFAULT_BATCH_SIZE,
    val scriptSetNameEnabled: Boolean = false,
    val proofreadingEnabled: Boolean = false,
    val autoGlossaryEnabled: Boolean = true,
    val showApiKeySheet: Boolean = false,
    val showResetDialog: Boolean = false,
    val editingGlossaryEntry: GlossaryEntry? = null,
    val tmHits: Int = 0,
    val dictHits: Int = 0,
    val engineHits: Int = 0,
    val localWarningCount: Int = 0,
    val localSmartSplitEnabled: Boolean = true,
    val localArabicRefinerEnabled: Boolean = true,
    val localTmEnabled: Boolean = true,
    val tmCount: Int = 0,
    val postRules: List<PostCorrectionRule> = emptyList(),
    val postRulesImportPreview: PostRuleImportPreview? = null,
    val pendingTmImportUri: Uri? = null,
    val reviewFile: FileQueueEntity? = null,
    val reviewItems: List<ReviewItem> = emptyList(),
    val reviewLoading: Boolean = false,
    val reviewError: String? = null,
    val reviewUndoCount: Int = 0,
    val localAiState: LocalAiUiState = LocalAiUiState(),
    val providerConfigs: Map<AiProvider, ProviderConfig> = emptyMap(),
    val providerModelsByProvider: Map<AiProvider, List<String>> = emptyMap(),
    val providerRoute: ProviderRoute = ProviderRoute.None,
    val extractionFilter: com.example.data.ExtractionFilterConfig = com.example.data.ExtractionFilterConfig(),
    val arabicDialect: com.example.data.ArabicDialect = com.example.data.ArabicDialect.MSA,
    val keepAwakeInBackground: Boolean = true,
    val isIgnoringBatteryOptimizations: Boolean = true
) {
    val completedCount: Int
        get() = files.count { FileStatus.fromRaw(it.status) == FileStatus.COMPLETED }

    val skippedCount: Int
        get() = files.count { FileStatus.fromRaw(it.status) == FileStatus.SKIPPED }

    val errorCount: Int
        get() = files.count { FileStatus.fromRaw(it.status) == FileStatus.ERROR }

    val visibleQueueFiles: List<FileQueueEntity>
        get() = files.filter { FileStatus.fromRaw(it.status) != FileStatus.SKIPPED }

    val selectedFilesCount: Int
        get() = files.count { it.isSelected && FileStatus.fromRaw(it.status) != FileStatus.SKIPPED }

    val allSelectableChecked: Boolean
        get() {
            val selectable = visibleQueueFiles.filter { it.isSupported }
            return selectable.isNotEmpty() && selectable.all { it.isSelected }
        }

    val hasTranslatedOutput: Boolean
        get() = files.any {
            it.translatedFileRef != null ||
                FileStatus.fromRaw(it.status) == FileStatus.COMPLETED ||
                (it.checkpointFileRef != null && it.completedEntries > 0)
        }

    val translatableCount: Int
        get() = files.count { it.isSelected && FileStatus.fromRaw(it.status) != FileStatus.SKIPPED }

    val totalWarnings: Int
        get() = files.sumOf { it.warningCount }

    val logIssueCount: Int
        get() = logs.count { it.level == LogLevel.ERROR || it.level == LogLevel.WARN }

    val allDone: Boolean
        get() {
            val activeList = files.filter { it.isSelected }
            return activeList.isNotEmpty() && activeList.none {
                val st = FileStatus.fromRaw(it.status)
                st == FileStatus.PENDING || st == FileStatus.TRANSLATING || st == FileStatus.ERROR
            }
        }

    val isComplete: Boolean
        get() = allDone

    val hasStartedAny: Boolean
        get() = files.any {
            it.completedEntries > 0 || FileStatus.fromRaw(it.status) == FileStatus.COMPLETED
        }

    val activeFile: FileQueueEntity?
        get() = activeFilePath?.let { path -> files.firstOrNull { it.filePath == path } }
            ?: files.firstOrNull { FileStatus.fromRaw(it.status) == FileStatus.TRANSLATING }
            ?: files.firstOrNull { it.isSelected && FileStatus.fromRaw(it.status) == FileStatus.ERROR }
            ?: files.firstOrNull { it.isSelected && FileStatus.fromRaw(it.status) == FileStatus.PENDING }

    val currentLanguage: TargetLanguage
        get() = TargetLanguage.fromCode(sessionMeta?.targetLanguage ?: TargetLanguage.ARABIC.code)

    val autoDownloadEnabled: Boolean
        get() = sessionMeta?.autoDownload ?: true

    val outputTreeUri: String?
        get() = sessionMeta?.outputTreeUri
}

class TranslatorViewModel(
    private val appContext: Context
) : ViewModel() {

    private val repository = AppRuntime.getRepository(appContext)
    private val localQualityRepo = AppRuntime.getLocalQualityRepository(appContext)
    private val apiKeyStore = AppRuntime.getApiKeyStore(appContext)
    private val localModelStorage = AppRuntime.getLocalModelStorage(appContext)
    private val translatorEngine = AppRuntime.translatorEngine

    private var localAiImportJob: Job? = null
    private var localAiTestJob: Job? = null
    private val reviewUndoStack = ArrayDeque<ReviewEditUndoRecord>()
    private var reviewExpectedSha256: String? = null

    private val initialProvider = apiKeyStore.getActiveProvider()

    private val _uiState = MutableStateFlow(
        TranslatorUiState(
            activeProvider = initialProvider,
            hasGeminiKey = apiKeyStore.hasApiKey(AiProvider.GEMINI),
            hasOpenAiKey = apiKeyStore.hasApiKey(AiProvider.OPENAI),
            hasApiKey = apiKeyStore.hasApiKey(initialProvider),
            selectedModel = apiKeyStore.getSelectedModel(initialProvider),
            autoModelEnabled = apiKeyStore.isAutoModelEnabled(initialProvider),
            availableModels = AppRuntime.defaultModelsFor(initialProvider),
            isModelFallback = apiKeyStore.isModelFallback(initialProvider),
            localSourceLanguage = apiKeyStore.getLocalSourceLanguage(),
            builtInRpgGlossaryEnabled = apiKeyStore.isBuiltInRpgGlossaryEnabled(),
            localSmartSplitEnabled = apiKeyStore.isLocalSmartSplitEnabled(),
            localArabicRefinerEnabled = apiKeyStore.isLocalArabicRefinerEnabled(),
            localTmEnabled = apiKeyStore.isLocalTmEnabled(),
            batchDelayMs = apiKeyStore.getBatchDelayMs(initialProvider),
            batchSize = apiKeyStore.getBatchSize(initialProvider),
            scriptSetNameEnabled = apiKeyStore.isScriptSetNameEnabled(initialProvider),
            proofreadingEnabled = apiKeyStore.isProofreadingEnabled(initialProvider),
            autoGlossaryEnabled = apiKeyStore.isAutoGlossaryEnabled(initialProvider),
            providerConfigs = apiKeyStore.getAllProviderConfigs(),
            providerModelsByProvider = AiProvider.entries.associateWith { AppRuntime.defaultModelsFor(it) },
            extractionFilter = apiKeyStore.getExtractionFilter(),
            arabicDialect = apiKeyStore.getArabicDialect(),
            keepAwakeInBackground = apiKeyStore.isKeepAwakeInBackground(),
            isIgnoringBatteryOptimizations = checkIgnoringBatteryOptimizations(appContext)
        )
    )
    val uiState: StateFlow<TranslatorUiState> = _uiState.asStateFlow()

    private val _localMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _localMessages.asSharedFlow()

    private var initialCheckDone = false

    init {
        observeState()
        observeLocalQualityAssets()
        observeLocalAiState()
        observeServiceMessages()
        refreshLocalModelStatus()
        initLocalAiState()
    }

    private fun observeLocalQualityAssets() {
        viewModelScope.launch {
            localQualityRepo.tmCountFlow.collect { count ->
                _uiState.update { it.copy(tmCount = count) }
            }
        }
        viewModelScope.launch {
            localQualityRepo.postRulesFlow.collect { rules ->
                _uiState.update { it.copy(postRules = rules) }
            }
        }
    }

    private fun observeServiceMessages() {
        viewModelScope.launch {
            AppRuntime.messages.collect { msg ->
                _localMessages.emit(msg)
            }
        }
    }

    private fun observeState() {
        viewModelScope.launch {
            if (!AppRuntime.snapshot.value.isRunning) {
                repository.recoverStaleStates()
            }
            combine(
                repository.sessionMetaFlow,
                repository.filesFlow,
                AppRuntime.snapshot,
                repository.glossaryFlow,
                AppRuntime.logs
            ) { meta, files, runtime, glossary, logs ->
                CombinedSnapshot(meta, files, runtime, glossary, logs)
            }.collect { combined ->
                val (meta, files, runtime, glossary, logs) = combined
                if (!initialCheckDone) {
                    initialCheckDone = true
                    val startMode = when {
                        runtime.isRunning && files.isNotEmpty() -> ScreenMode.WORKSPACE
                        meta != null && files.isNotEmpty() -> ScreenMode.RECOVERY
                        else -> ScreenMode.UPLOAD
                    }
                    _uiState.update {
                        it.copy(
                            mode = startMode,
                            sessionMeta = meta,
                            files = files,
                            glossary = glossary,
                            logs = logs,
                            isRunning = runtime.isRunning,
                            isPaused = runtime.isPaused,
                            isSplittingFallback = runtime.isSplittingFallback,
                            isBuildingGlossary = runtime.isBuildingGlossary,
                            isProofreading = runtime.isProofreading,
                            activeFilePath = runtime.activeFilePath,
                            rateLimitWaitSeconds = runtime.rateLimitWaitSeconds,
                            activeProvider = runtime.activeProvider,
                            selectedModel = runtime.selectedModel,
                            autoModelEnabled = runtime.autoModelEnabled,
                            availableModels = runtime.availableModels,
                            isModelFallback = runtime.isModelFallback,
                            tmHits = runtime.tmHits,
                            dictHits = runtime.dictHits,
                            engineHits = runtime.engineHits,
                            localWarningCount = runtime.localWarningCount,
                            providerConfigs = apiKeyStore.getAllProviderConfigs(),
                            providerModelsByProvider = it.providerModelsByProvider + (runtime.activeProvider to runtime.availableModels)
                        )
                    }
                } else {
                    _uiState.update { current ->
                        val nextMode = if (current.mode == ScreenMode.WORKSPACE && files.isEmpty()) {
                            ScreenMode.UPLOAD
                        } else {
                            current.mode
                        }
                        current.copy(
                            mode = nextMode,
                            sessionMeta = meta,
                            files = files,
                            glossary = glossary,
                            logs = logs,
                            isRunning = runtime.isRunning,
                            isPaused = runtime.isPaused,
                            isSplittingFallback = runtime.isSplittingFallback,
                            isBuildingGlossary = runtime.isBuildingGlossary,
                            isProofreading = runtime.isProofreading,
                            activeFilePath = runtime.activeFilePath,
                            rateLimitWaitSeconds = runtime.rateLimitWaitSeconds,
                            activeProvider = runtime.activeProvider,
                            selectedModel = runtime.selectedModel,
                            autoModelEnabled = runtime.autoModelEnabled,
                            availableModels = runtime.availableModels,
                            isModelFallback = runtime.isModelFallback,
                            tmHits = runtime.tmHits,
                            dictHits = runtime.dictHits,
                            engineHits = runtime.engineHits,
                            localWarningCount = runtime.localWarningCount,
                            providerConfigs = apiKeyStore.getAllProviderConfigs(),
                            providerModelsByProvider = current.providerModelsByProvider + (runtime.activeProvider to runtime.availableModels)
                        )
                    }
                }
            }
        }
    }

    private data class CombinedSnapshot(
        val meta: SessionMetaEntity?,
        val files: List<FileQueueEntity>,
        val runtime: com.example.service.RuntimeTranslationSnapshot,
        val glossary: List<GlossaryEntry>,
        val logs: List<DiagnosticLogEntry>
    )

    fun updateExtractionFilter(transform: (com.example.data.ExtractionFilterConfig) -> com.example.data.ExtractionFilterConfig) {
        val updated = transform(_uiState.value.extractionFilter)
        apiKeyStore.saveExtractionFilter(updated)
        _uiState.update { it.copy(extractionFilter = updated) }
    }

    fun resetExtractionFilter() {
        val defaults = com.example.data.ExtractionFilterConfig()
        apiKeyStore.saveExtractionFilter(defaults)
        _uiState.update { it.copy(extractionFilter = defaults) }
    }

    fun setArabicDialect(dialect: com.example.data.ArabicDialect) {
        apiKeyStore.setArabicDialect(dialect)
        _uiState.update { it.copy(arabicDialect = dialect) }
    }

    fun setKeepAwakeInBackground(enabled: Boolean) {
        apiKeyStore.setKeepAwakeInBackground(enabled)
        _uiState.update { it.copy(keepAwakeInBackground = enabled) }
    }

    fun refreshBatteryOptimizationStatus() {
        val exempted = checkIgnoringBatteryOptimizations(appContext)
        _uiState.update { it.copy(isIgnoringBatteryOptimizations = exempted) }
    }

    private fun checkIgnoringBatteryOptimizations(context: Context): Boolean {
        return runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        }.getOrDefault(true)
    }

    fun resumeSavedSession() {
        _uiState.update { it.copy(mode = ScreenMode.WORKSPACE) }
    }

    fun openResetDialog() {
        _uiState.update { it.copy(showResetDialog = true) }
    }

    fun dismissResetDialog() {
        _uiState.update { it.copy(showResetDialog = false) }
    }

    fun confirmResetAndClearAll() {
        pauseTranslation()
        _uiState.update { it.copy(showResetDialog = false) }
        viewModelScope.launch {
            repository.clearAllSessionData()
            AppRuntime.clearLogs()
            _uiState.update {
                it.copy(
                    mode = ScreenMode.UPLOAD,
                    isRunning = false,
                    isPaused = false,
                    activeFilePath = null,
                    isSplittingFallback = false,
                    isBuildingGlossary = false,
                    isProofreading = false,
                    rateLimitWaitSeconds = null
                )
            }
        }
    }

    fun openApiKeySheet() {
        openActiveProviderPage()
    }

    fun dismissApiKeySheet() {
        closeProviderNavigation()
    }

    fun openProviderHub() {
        _uiState.update {
            it.copy(
                providerRoute = ProviderRoute.Hub,
                providerConfigs = apiKeyStore.getAllProviderConfigs(),
                showApiKeySheet = false
            )
        }
    }

    fun openActiveProviderPage() {
        val active = _uiState.value.activeProvider
        openProviderPage(active, returnToHub = false)
    }

    fun openProviderPage(provider: AiProvider, returnToHub: Boolean = true) {
        if (provider == AiProvider.LOCAL) {
            refreshLocalModelStatus()
        } else if (provider == AiProvider.LOCAL_AI) {
            refreshLocalAiRamAndModel()
        }
        _uiState.update {
            it.copy(
                providerRoute = ProviderRoute.Detail(provider = provider, returnToHub = returnToHub),
                providerConfigs = apiKeyStore.getAllProviderConfigs(),
                showApiKeySheet = false
            )
        }
    }

    fun navigateBackFromProvider() {
        _uiState.update { current ->
            val nextRoute = when (val route = current.providerRoute) {
                is ProviderRoute.Detail -> if (route.returnToHub) ProviderRoute.Hub else ProviderRoute.None
                ProviderRoute.Hub -> ProviderRoute.None
                ProviderRoute.None -> ProviderRoute.None
            }
            current.copy(providerRoute = nextRoute, showApiKeySheet = false)
        }
    }

    fun closeProviderNavigation() {
        _uiState.update { it.copy(providerRoute = ProviderRoute.None, showApiKeySheet = false) }
    }

    private fun refreshProviderConfigsSnapshot() {
        _uiState.update { current ->
            val active = apiKeyStore.getActiveProvider()
            current.copy(
                providerConfigs = apiKeyStore.getAllProviderConfigs(),
                hasGeminiKey = apiKeyStore.hasApiKey(AiProvider.GEMINI),
                hasOpenAiKey = apiKeyStore.hasApiKey(AiProvider.OPENAI),
                hasApiKey = apiKeyStore.hasApiKey(active),
                batchSize = apiKeyStore.getBatchSize(active),
                batchDelayMs = apiKeyStore.getBatchDelayMs(active),
                scriptSetNameEnabled = apiKeyStore.isScriptSetNameEnabled(active),
                proofreadingEnabled = apiKeyStore.isProofreadingEnabled(active),
                autoGlossaryEnabled = apiKeyStore.isAutoGlossaryEnabled(active)
            )
        }
    }

    fun readStoredApiKey(provider: AiProvider = apiKeyStore.getActiveProvider()): String =
        apiKeyStore.getApiKey(provider)

    fun selectProvider(provider: AiProvider) {
        apiKeyStore.saveActiveProvider(provider)
        val hasGemini = apiKeyStore.hasApiKey(AiProvider.GEMINI)
        val hasOpenAi = apiKeyStore.hasApiKey(AiProvider.OPENAI)
        val hasSelected = when (provider) {
            AiProvider.GEMINI -> hasGemini
            AiProvider.OPENAI -> hasOpenAi
            AiProvider.STANDARD, AiProvider.LOCAL, AiProvider.LOCAL_AI -> true
        }
        val selectedModel = apiKeyStore.getSelectedModel(provider)
        val autoMode = apiKeyStore.isAutoModelEnabled(provider)
        val isFallback = apiKeyStore.isModelFallback(provider)
        val cachedList = _uiState.value.providerModelsByProvider[provider]
            ?: AppRuntime.defaultModelsFor(provider)

        AppRuntime.updateSnapshot {
            it.copy(
                activeProvider = provider,
                selectedModel = selectedModel,
                autoModelEnabled = autoMode,
                isModelFallback = isFallback,
                availableModels = cachedList
            )
        }
        _uiState.update {
            it.copy(
                activeProvider = provider,
                hasGeminiKey = hasGemini,
                hasOpenAiKey = hasOpenAi,
                hasApiKey = hasSelected,
                selectedModel = selectedModel,
                autoModelEnabled = autoMode,
                isModelFallback = isFallback,
                availableModels = cachedList,
                batchSize = apiKeyStore.getBatchSize(provider),
                batchDelayMs = apiKeyStore.getBatchDelayMs(provider),
                scriptSetNameEnabled = apiKeyStore.isScriptSetNameEnabled(provider),
                proofreadingEnabled = apiKeyStore.isProofreadingEnabled(provider),
                autoGlossaryEnabled = apiKeyStore.isAutoGlossaryEnabled(provider),
                providerConfigs = apiKeyStore.getAllProviderConfigs()
            )
        }
        AppRuntime.appendLog(LogLevel.INFO, "النظام", "تم تبديل المزوّد إلى: ${provider.displayName}")
        if (provider == AiProvider.LOCAL) {
            refreshLocalModelStatus()
        } else if (provider == AiProvider.LOCAL_AI) {
            refreshLocalAiRamAndModel()
        }
    }

    fun saveApiKey(provider: AiProvider, rawKey: String) {
        try {
            apiKeyStore.saveActiveProvider(provider)
            if (provider.requiresApiKey) {
                apiKeyStore.saveApiKey(provider, rawKey)
            }
            val hasGemini = apiKeyStore.hasApiKey(AiProvider.GEMINI)
            val hasOpenAi = apiKeyStore.hasApiKey(AiProvider.OPENAI)
            val saved = when (provider) {
                AiProvider.GEMINI -> hasGemini
                AiProvider.OPENAI -> hasOpenAi
                AiProvider.STANDARD, AiProvider.LOCAL, AiProvider.LOCAL_AI -> true
            }
            val selectedModel = apiKeyStore.getSelectedModel(provider)
            val autoMode = apiKeyStore.isAutoModelEnabled(provider)
            val isFallback = apiKeyStore.isModelFallback(provider)
            val cachedList = _uiState.value.providerModelsByProvider[provider]
                ?: AppRuntime.defaultModelsFor(provider)

            AppRuntime.updateSnapshot {
                it.copy(
                    activeProvider = provider,
                    selectedModel = selectedModel,
                    autoModelEnabled = autoMode,
                    isModelFallback = isFallback,
                    availableModels = cachedList
                )
            }
            _uiState.update {
                it.copy(
                    activeProvider = provider,
                    hasGeminiKey = hasGemini,
                    hasOpenAiKey = hasOpenAi,
                    hasApiKey = saved,
                    selectedModel = selectedModel,
                    autoModelEnabled = autoMode,
                    isModelFallback = isFallback,
                    availableModels = cachedList,
                    batchSize = apiKeyStore.getBatchSize(provider),
                    batchDelayMs = apiKeyStore.getBatchDelayMs(provider),
                    scriptSetNameEnabled = apiKeyStore.isScriptSetNameEnabled(provider),
                    proofreadingEnabled = apiKeyStore.isProofreadingEnabled(provider),
                    autoGlossaryEnabled = apiKeyStore.isAutoGlossaryEnabled(provider),
                    providerConfigs = apiKeyStore.getAllProviderConfigs(),
                    showApiKeySheet = false,
                    providerRoute = ProviderRoute.None
                )
            }
            if (provider == AiProvider.LOCAL_AI) {
                val modeLabel = apiKeyStore.getLocalAiRunMode().arabicLabel
                emitMessage("تم تفعيل AI محلي ($modeLabel)")
            } else if (provider == AiProvider.LOCAL) {
                emitMessage("تم تفعيل المترجم المحلي المستقل داخل التطبيق")
            } else if (!provider.requiresApiKey) {
                emitMessage("تم تفعيل المترجم القياسي المجاني (بدون AI)")
            } else if (saved) {
                emitMessage("تم حفظ مفتاح ${provider.shortBadge} بنجاح")
                if (autoMode) {
                    refreshModelFromApi(provider, rawKey.trim())
                }
            } else {
                emitMessage("تم مسح مفتاح ${provider.shortBadge}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving API key for ${provider.rawValue}", e)
            emitMessage(e.localizedMessage ?: "تعذر حفظ مفتاح API")
        }
    }

    fun clearApiKey(provider: AiProvider) {
        apiKeyStore.clearApiKey(provider)
        val hasGemini = apiKeyStore.hasApiKey(AiProvider.GEMINI)
        val hasOpenAi = apiKeyStore.hasApiKey(AiProvider.OPENAI)
        val active = _uiState.value.activeProvider
        val activeHasKey = when (active) {
            AiProvider.GEMINI -> hasGemini
            AiProvider.OPENAI -> hasOpenAi
            AiProvider.STANDARD, AiProvider.LOCAL, AiProvider.LOCAL_AI -> true
        }
        _uiState.update {
            it.copy(
                hasGeminiKey = hasGemini,
                hasOpenAiKey = hasOpenAi,
                hasApiKey = activeHasKey,
                providerConfigs = apiKeyStore.getAllProviderConfigs(),
                showApiKeySheet = false
            )
        }
        emitMessage("تم مسح مفتاح ${provider.shortBadge}")
    }

    fun setAutoModelEnabled(enabled: Boolean, provider: AiProvider = _uiState.value.activeProvider) {
        apiKeyStore.setAutoModelEnabled(provider, enabled)
        if (provider == _uiState.value.activeProvider) {
            AppRuntime.updateSnapshot { it.copy(autoModelEnabled = enabled) }
        }
        refreshProviderConfigsSnapshot()
        if (enabled && apiKeyStore.hasApiKey(provider)) {
            refreshModelFromApi(provider)
        }
    }

    fun selectManualModel(modelId: String, provider: AiProvider = _uiState.value.activeProvider) {
        val clean = modelId.trim()
            .let { if (provider == AiProvider.GEMINI) it.removePrefix("models/") else it }
        if (clean.isEmpty()) return
        apiKeyStore.setAutoModelEnabled(provider, false)
        apiKeyStore.saveSelectedModel(provider, clean, isFallback = false)
        if (provider == _uiState.value.activeProvider) {
            AppRuntime.updateSnapshot {
                it.copy(
                    selectedModel = clean,
                    autoModelEnabled = false,
                    isModelFallback = false
                )
            }
        }
        refreshProviderConfigsSnapshot()
        AppRuntime.appendLog(LogLevel.INFO, provider.shortBadge, "تم تحديد النموذج يدوياً: $clean")
    }

    fun refreshModelFromApi(
        provider: AiProvider = _uiState.value.activeProvider,
        overrideKey: String? = null
    ) {
        if (!provider.requiresApiKey) {
            return
        }
        val key = (overrideKey ?: apiKeyStore.getApiKey(provider)).trim()
        if (key.isEmpty()) {
            emitMessage("يرجى إدخال مفتاح ${provider.displayName} API أولاً.")
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshingModel = true) }
            try {
                val engine = AppRuntime.engineFor(provider)
                val ranked = engine.fetchRankedModels(key)
                val available = (ranked.models + engine.defaultModelChain).distinct()
                val best = ranked.models.firstOrNull() ?: SecureApiKeyStore.defaultModelFor(provider)
                val autoMode = apiKeyStore.isAutoModelEnabled(provider)
                if (autoMode) {
                    apiKeyStore.saveSelectedModel(provider, best, ranked.isFallback)
                }
                _uiState.update { current ->
                    current.copy(
                        providerModelsByProvider = current.providerModelsByProvider + (provider to available),
                        providerConfigs = apiKeyStore.getAllProviderConfigs()
                    )
                }
                if (provider == apiKeyStore.getActiveProvider()) {
                    AppRuntime.updateSnapshot {
                        it.copy(
                            activeProvider = provider,
                            selectedModel = if (autoMode) best else it.selectedModel,
                            isModelFallback = if (autoMode) ranked.isFallback else false,
                            availableModels = available
                        )
                    }
                }
                AppRuntime.appendLog(
                    LogLevel.INFO,
                    provider.shortBadge,
                    "تم تحديث قائمة النماذج (${available.size} نموذج متاح)."
                )
                emitMessage("تم اختيار أسرع نموذج متاح (${provider.shortBadge}): $best")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Manual model refresh failed for ${provider.rawValue}", e)
                AppRuntime.appendLog(LogLevel.WARN, provider.shortBadge, "تعذر جلب قائمة النماذج: ${e.message}")
                emitMessage("تعذر تحديث قائمة النماذج، سيُستخدم النموذج الافتراضي.")
            } finally {
                _uiState.update { it.copy(isRefreshingModel = false) }
            }
        }
    }

    fun setBatchDelayMs(delayMs: Long, provider: AiProvider = _uiState.value.activeProvider) {
        apiKeyStore.saveBatchDelayMs(provider, delayMs)
        refreshProviderConfigsSnapshot()
    }

    fun setBatchSize(batchSize: Int, provider: AiProvider = _uiState.value.activeProvider) {
        apiKeyStore.saveBatchSize(provider, batchSize)
        refreshProviderConfigsSnapshot()
        val saved = apiKeyStore.getBatchSize(provider)
        val recommendedMax = SecureApiKeyStore.recommendedMaxBatchSizeFor(provider)
        if (provider != AiProvider.LOCAL_AI && saved > recommendedMax) {
            val msg = "تم ضبط حجم الدفعة لـ ${provider.shortBadge} إلى $saved نص/طلب (تحذير: يتجاوز الحد الموصى به $recommendedMax)."
            AppRuntime.appendLog(LogLevel.WARN, provider.shortBadge, msg)
            emitMessage(msg)
        } else {
            AppRuntime.appendLog(
                LogLevel.INFO,
                provider.shortBadge,
                "تم ضبط حجم الدفعة لـ ${provider.shortBadge} إلى $saved نص/طلب."
            )
        }
    }

    fun setScriptSetNameEnabled(enabled: Boolean, provider: AiProvider = _uiState.value.activeProvider) {
        apiKeyStore.setScriptSetNameEnabled(provider, enabled)
        refreshProviderConfigsSnapshot()
        AppRuntime.appendLog(
            LogLevel.INFO,
            provider.shortBadge,
            if (enabled) "تم تفعيل ترجمة أسماء الشخصيات داخل .setName(\"…\") — أعد فحص الملفات لتحديث العدد."
            else "تم تعطيل ترجمة نصوص .setName داخل السكربتات."
        )
    }

    fun setProofreadingEnabled(enabled: Boolean, provider: AiProvider = _uiState.value.activeProvider) {
        apiKeyStore.setProofreadingEnabled(provider, enabled)
        refreshProviderConfigsSnapshot()
    }

    fun setAutoGlossaryEnabled(enabled: Boolean, provider: AiProvider = _uiState.value.activeProvider) {
        apiKeyStore.setAutoGlossaryEnabled(provider, enabled)
        refreshProviderConfigsSnapshot()
        AppRuntime.appendLog(
            LogLevel.INFO,
            provider.shortBadge,
            if (enabled) "تم تفعيل بناء القاموس التلقائي لملفات ألعاب RPG Maker (JSON)."
            else "تم تعطيل بناء القاموس التلقائي — ستبدأ الترجمة مباشرة."
        )
    }

    fun toggleFileSelection(filePath: String, isSelected: Boolean) {
        viewModelScope.launch {
            repository.updateFileSelection(filePath, isSelected)
        }
    }

    fun toggleSelectAllFiles(selectAll: Boolean) {
        viewModelScope.launch {
            repository.updateAllFilesSelection(selectAll)
        }
    }

    fun rescanFile(entity: FileQueueEntity) {
        viewModelScope.launch {
            val originalText = repository.readOriginalText(entity.originalFileRef)
            val includeSetName = apiKeyStore.getExtractionFilter().includeScripts || apiKeyStore.isScriptSetNameEnabled()
            val result = withContext(Dispatchers.Default) {
                if (entity.isTxt) {
                    PlainTextParser.parseEntries(entity.fileName, originalText)
                } else {
                    RpgmJsonParser.parseEntries(entity.fileName, originalText, includeSetName)
                }
            }
            repository.updateFileAfterRescan(entity.filePath, result)
            when (result) {
                is ParseResult.Success -> {
                    val activeFilter = apiKeyStore.getExtractionFilter()
                    val targetIsArabic = _uiState.value.currentLanguage == TargetLanguage.ARABIC
                    val arabicCount = if (targetIsArabic && activeFilter.skipAlreadyArabic) {
                        result.entries.count { activeFilter.isAlreadyTranslatedArabic(it.text) }
                    } else 0
                    val remaining = (result.entries.size - arabicCount).coerceAtLeast(0)
                    val msg = if (arabicCount > 0) {
                        "تم العثور على ${result.entries.size} نص ($arabicCount عربي محفوظ، متبقي $remaining غير عربي) في ${entity.fileName}"
                    } else {
                        "تم العثور على ${result.entries.size} نص في ${entity.fileName}"
                    }
                    AppRuntime.appendLog(LogLevel.INFO, entity.fileName, "إعادة الفحص نجحت: $msg")
                    emitMessage(msg)
                }
                is ParseResult.NoText -> {
                    AppRuntime.appendLog(LogLevel.INFO, entity.fileName, "إعادة الفحص: لا توجد نصوص قابلة للترجمة.")
                    emitMessage("${entity.fileName}: لا توجد نصوص قابلة للترجمة")
                }
                is ParseResult.Error -> {
                    AppRuntime.appendLog(LogLevel.ERROR, entity.fileName, "خطأ في تحليل الملف: ${result.reason}")
                    emitMessage("خطأ في تحليل ${entity.fileName}: ${result.reason}")
                }
            }
        }
    }

    fun setTargetLanguage(language: TargetLanguage) {
        viewModelScope.launch {
            repository.updateTargetLanguage(language.code)
            refreshLocalModelStatus(targetOverride = language.code)
        }
    }

    fun selectLocalSourceLanguage(code: String) {
        apiKeyStore.saveLocalSourceLanguage(code)
        val clean = apiKeyStore.getLocalSourceLanguage()
        _uiState.update { it.copy(localSourceLanguage = clean) }
        AppRuntime.appendLog(
            LogLevel.INFO,
            "محلي",
            "تم تحديد لغة المصدر للمترجم المحلي: ${LocalTranslatorEngine.sourceLanguageLabel(clean)}"
        )
        refreshLocalModelStatus(sourceOverride = clean)
    }

    fun setBuiltInRpgGlossaryEnabled(enabled: Boolean) {
        apiKeyStore.setBuiltInRpgGlossaryEnabled(enabled)
        _uiState.update { it.copy(builtInRpgGlossaryEnabled = enabled) }
        AppRuntime.appendLog(
            LogLevel.INFO,
            "محلي",
            if (enabled) "تم تفعيل قاموس RPG المدمج (${com.example.engine.BuiltInRpgGlossary.entries.size} مصطلح)."
            else "تم تعطيل قاموس RPG المدمج — سيعتمد على قاموسك المرفوع فقط."
        )
    }

    fun refreshLocalModelStatus(
        sourceOverride: String? = null,
        targetOverride: String? = null
    ) {
        val src = sourceOverride ?: apiKeyStore.getLocalSourceLanguage()
        val dst = targetOverride ?: _uiState.value.currentLanguage.code
        viewModelScope.launch {
            val downloaded = withContext(Dispatchers.IO) {
                AppRuntime.localEngine.isModelDownloaded(src, dst)
            }
            _uiState.update { current ->
                if (current.localModelState is LocalModelState.Downloading) current
                else current.copy(
                    localModelState = if (downloaded) LocalModelState.Downloaded else LocalModelState.NotDownloaded
                )
            }
        }
    }

    fun downloadLocalModel(startAfter: Boolean = false) {
        val src = apiKeyStore.getLocalSourceLanguage()
        val dst = _uiState.value.currentLanguage.code
        val pendingRetry = _uiState.value.pendingLocalRetryFilePath
        _uiState.update {
            it.copy(
                localModelState = LocalModelState.Downloading,
                showLocalModelPromptDialog = false
            )
        }
        AppRuntime.appendLog(
            LogLevel.INFO,
            "محلي",
            "جاري تحميل حزمة اللغة المحلية (${src.uppercase()} ← ${dst.uppercase()})…"
        )
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                AppRuntime.localEngine.downloadModel(src, dst)
            }
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(
                        localModelState = LocalModelState.Downloaded,
                        pendingLocalRetryFilePath = null
                    )
                }
                AppRuntime.appendLog(
                    LogLevel.INFO,
                    "محلي",
                    "تم تحميل حزمة اللغة المحلية بنجاح — تعمل الآن بدون إنترنت."
                )
                emitMessage("تم تحميل حزمة اللغة المحلية بنجاح! جاهزة للعمل بدون إنترنت.")
                if (startAfter) {
                    if (!pendingRetry.isNullOrBlank()) {
                        TranslationForegroundService.retryFile(appContext, pendingRetry)
                    } else if (_uiState.value.selectedFilesCount > 0) {
                        TranslationForegroundService.startAll(appContext)
                    }
                }
            } else {
                val reason = result.exceptionOrNull()?.localizedMessage ?: "تأكد من الاتصال بالإنترنت"
                _uiState.update {
                    it.copy(
                        localModelState = LocalModelState.Error(reason),
                        pendingLocalRetryFilePath = null
                    )
                }
                AppRuntime.appendLog(LogLevel.ERROR, "محلي", "فشل تحميل حزمة اللغة: $reason")
                emitMessage("تعذر تحميل حزمة اللغة المحلية: $reason")
            }
        }
    }

    fun deleteLocalModel() {
        val src = apiKeyStore.getLocalSourceLanguage()
        val dst = _uiState.value.currentLanguage.code
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                AppRuntime.localEngine.deleteModel(src, dst)
            }
            if (result.isSuccess) {
                _uiState.update { it.copy(localModelState = LocalModelState.NotDownloaded) }
                AppRuntime.appendLog(LogLevel.INFO, "محلي", "تم حذف حزمة اللغة المحلية لتوفير المساحة.")
                emitMessage("تم حذف حزمة اللغة المحلية")
            } else {
                val reason = result.exceptionOrNull()?.localizedMessage ?: "خطأ غير معروف"
                emitMessage("تعذر حذف حزمة اللغة: $reason")
            }
        }
    }

    fun dismissLocalModelPrompt() {
        _uiState.update {
            it.copy(
                showLocalModelPromptDialog = false,
                pendingLocalRetryFilePath = null
            )
        }
    }

    fun confirmStartWithDictOnly() {
        val pendingRetry = _uiState.value.pendingLocalRetryFilePath
        selectManualModel(LocalTranslatorEngine.MODE_DICT_ONLY, AiProvider.LOCAL)
        _uiState.update {
            it.copy(
                selectedModel = LocalTranslatorEngine.MODE_DICT_ONLY,
                autoModelEnabled = false,
                showLocalModelPromptDialog = false,
                pendingLocalRetryFilePath = null
            )
        }
        if (!pendingRetry.isNullOrBlank()) {
            TranslationForegroundService.retryFile(appContext, pendingRetry)
        } else if (_uiState.value.selectedFilesCount > 0) {
            TranslationForegroundService.startAll(appContext)
        }
    }

    fun setAutoDownload(enabled: Boolean, onNeedFolderPicker: () -> Unit) {
        viewModelScope.launch {
            repository.updateAutoDownload(enabled)
            if (enabled && _uiState.value.outputTreeUri.isNullOrBlank()) {
                emitMessage("لم يُختر مجلد حفظ بعد — ستبقى الملفات داخل التطبيق لتصديرها كـ ZIP حتى تختار مجلداً.")
                onNeedFolderPicker()
            }
        }
    }

    fun onOutputFolderSelected(treeUri: Uri?) {
        if (treeUri == null) return
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            appContext.contentResolver.takePersistableUriPermission(treeUri, flags)
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not persist output tree URI permission", e)
        }
        viewModelScope.launch {
            repository.updateOutputTreeUri(treeUri.toString())
            repository.updateAutoDownload(true)
            AppRuntime.appendLog(LogLevel.INFO, "التخزين", "تم تعيين مجلد الحفظ التلقائي بنجاح.")
            emitMessage("تم تعيين مجلد الحفظ التلقائي بنجاح")
        }
    }

    fun openEditGlossaryEntry(entry: GlossaryEntry) {
        _uiState.update { it.copy(editingGlossaryEntry = entry) }
    }

    fun dismissEditGlossaryEntry() {
        _uiState.update { it.copy(editingGlossaryEntry = null) }
    }

    fun saveGlossaryEntry(updated: GlossaryEntry) {
        _uiState.update { it.copy(editingGlossaryEntry = null) }
        viewModelScope.launch {
            val current = repository.readGlossary().toMutableList()
            val idx = current.indexOfFirst { it.key == updated.key }
            if (idx >= 0) current[idx] = updated else current.add(updated)
            repository.saveGlossary(current)
            emitMessage("تم تحديث مصطلح القاموس: ${updated.arabicName}")
        }
    }

    fun deleteGlossaryEntry(key: String) {
        viewModelScope.launch {
            val current = repository.readGlossary().filterNot { it.key == key }
            repository.saveGlossary(current)
        }
    }

    fun clearGlossary() {
        viewModelScope.launch {
            repository.clearGlossary()
            AppRuntime.appendLog(LogLevel.INFO, "قاموس المصطلحات", "تم مسح قاموس المصطلحات.")
            emitMessage("تم مسح قاموس المصطلحات")
        }
    }

    fun importGlossaryFromTxt(uri: Uri) {
        viewModelScope.launch {
            try {
                val rawText = withContext(Dispatchers.IO) {
                    appContext.contentResolver.openInputStream(uri)?.use { stream ->
                        stream.bufferedReader(Charsets.UTF_8).readText()
                    } ?: ""
                }
                if (rawText.isBlank()) {
                    emitMessage("ملف القاموس فارغ أو تعذر قراءته.")
                    return@launch
                }
                val parsed = withContext(Dispatchers.Default) {
                    GlossaryTxtParser.parse(rawText)
                }
                if (parsed.isEmpty()) {
                    AppRuntime.appendLog(
                        LogLevel.WARN,
                        "قاموس المصطلحات",
                        "لم يُعثر على سطور صالحة داخل ملف القاموس. الصيغة المدعومة: word = الترجمة"
                    )
                    emitMessage("لم يُعثر على مصطلحات صالحة داخل الملف (استخدم صيغة: word = الترجمة)")
                    return@launch
                }
                val existing = repository.readGlossary()
                val merged = GlossaryTxtParser.merge(existing, parsed)
                repository.saveGlossary(merged)
                AppRuntime.appendLog(
                    LogLevel.INFO,
                    "قاموس المصطلحات",
                    "تم استيراد ${parsed.size} مصطلحاً من ملف TXT (الإجمالي الآن: ${merged.size})."
                )
                emitMessage("تم استيراد ${parsed.size} مصطلحاً بنجاح (الإجمالي: ${merged.size})")
            } catch (e: Exception) {
                Log.e(TAG, "Failed importing glossary txt", e)
                AppRuntime.appendLog(
                    LogLevel.ERROR,
                    "قاموس المصطلحات",
                    "فشل استيراد ملف القاموس: ${e.localizedMessage ?: "خطأ غير معروف"}"
                )
                emitMessage("تعذر استيراد ملف القاموس، تأكد أنه ملف نصي UTF-8.")
            }
        }
    }

    fun clearLogs() {
        AppRuntime.clearLogs()
    }

    fun importFromZip(zipUri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isImporting = true) }
            try {
                val payloads = SafZipManager.importFromZipUri(appContext, zipUri)
                finalizeImport(payloads)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "ZIP import failed", e)
                AppRuntime.appendLog(LogLevel.ERROR, "الاستيراد", "فشل استيراد ملف ZIP: ${e.localizedMessage}")
                emitMessage(e.localizedMessage ?: "فشل استيراد ملف ZIP")
            } finally {
                _uiState.update { it.copy(isImporting = false) }
            }
        }
    }

    fun importFromFolder(treeUri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isImporting = true) }
            try {
                val payloads = SafZipManager.importFromTreeUri(appContext, treeUri)
                finalizeImport(payloads)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Folder import failed", e)
                AppRuntime.appendLog(LogLevel.ERROR, "الاستيراد", "فشل استيراد المجلد: ${e.localizedMessage}")
                emitMessage(e.localizedMessage ?: "فشل استيراد المجلد المحدد")
            } finally {
                _uiState.update { it.copy(isImporting = false) }
            }
        }
    }

    fun importFromDocuments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isImporting = true) }
            try {
                val payloads = SafZipManager.importFromDocumentUris(appContext, uris)
                finalizeImport(payloads)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Document import failed", e)
                AppRuntime.appendLog(LogLevel.ERROR, "الاستيراد", "فشل استيراد الملفات: ${e.localizedMessage}")
                emitMessage(e.localizedMessage ?: "فشل استيراد الملفات المحددة")
            } finally {
                _uiState.update { it.copy(isImporting = false) }
            }
        }
    }

    private suspend fun finalizeImport(payloads: List<ImportedFilePayload>) {
        if (payloads.isEmpty() || payloads.none { it.isSupported }) {
            AppRuntime.appendLog(LogLevel.WARN, "الاستيراد", "لم يتم العثور على ملفات JSON أو TXT صالحة داخل الاختيار.")
            emitMessage("لم يتم العثور على ملفات JSON أو TXT صالحة داخل الاختيار.")
            return
        }
        val includeSetName = apiKeyStore.getExtractionFilter().includeScripts || apiKeyStore.isScriptSetNameEnabled()
        val outcomes = withContext(Dispatchers.Default) {
            payloads.map { payload ->
                val result = when {
                    payload.isJson -> {
                        val text = payload.rawBytes.toString(Charsets.UTF_8)
                        RpgmJsonParser.parseEntries(payload.fileName, text, includeSetName)
                    }
                    payload.isTxt -> {
                        val text = payload.rawBytes.toString(Charsets.UTF_8)
                        PlainTextParser.parseEntries(payload.fileName, text)
                    }
                    else -> ParseResult.NoText
                }
                ImportedFileOutcome(payload, result)
            }
        }

        val activeFilter = apiKeyStore.getExtractionFilter()
        val langCode = _uiState.value.currentLanguage.code
        val detectArabic = activeFilter.skipAlreadyArabic &&
            langCode.equals(TargetLanguage.ARABIC.code, ignoreCase = true)

        var totalArabicSkipped = 0
        var totalRemainingEntries = 0
        if (detectArabic) {
            for (o in outcomes) {
                val res = o.parseResult as? ParseResult.Success ?: continue
                val arCount = res.entries.count { activeFilter.isAlreadyTranslatedArabic(it.text) }
                totalArabicSkipped += arCount
                totalRemainingEntries += (res.entries.size - arCount).coerceAtLeast(0)
            }
        }

        val errCount = outcomes.count { it.parseResult is ParseResult.Error }
        val okCount = outcomes.count { it.parseResult is ParseResult.Success }
        val hiddenNoTextCount = outcomes.count {
            it.payload.isSupported && it.parseResult is ParseResult.NoText
        }
        val supportedPayloads = outcomes.filter { it.payload.isSupported }
        val supportedCount = supportedPayloads.size
        val summaryLabel = formatArabicSupportedFilesCount(
            count = supportedCount,
            hasJson = supportedPayloads.any { it.payload.isJson },
            hasTxt = supportedPayloads.any { it.payload.isTxt }
        )
        for (o in outcomes) {
            val res = o.parseResult
            if (res is ParseResult.Error) {
                AppRuntime.appendLog(LogLevel.ERROR, o.payload.fileName, "خطأ في تحليل الملف: ${res.reason}")
            }
        }

        val autoDl = _uiState.value.autoDownloadEnabled
        repository.saveImportedSession(
            files = outcomes,
            targetLanguage = langCode,
            autoDownload = autoDl,
            skipAlreadyArabicFilter = if (detectArabic) activeFilter else null
        )
        val alreadyFullArabicFiles = if (detectArabic) {
            outcomes.count { o ->
                val res = o.parseResult as? ParseResult.Success ?: return@count false
                res.entries.isNotEmpty() && res.entries.all { activeFilter.isAlreadyTranslatedArabic(it.text) }
            }
        } else 0
        val readyToTranslateFiles = (okCount - alreadyFullArabicFiles).coerceAtLeast(0)
        val details = buildList {
            add("$readyToTranslateFiles جاهز للترجمة")
            if (alreadyFullArabicFiles > 0) add("$alreadyFullArabicFiles مكتمل بالعربية مسبقاً")
            if (hiddenNoTextCount > 0) add("تم إخفاء $hiddenNoTextCount ملفاً بلا نصوص")
            if (totalArabicSkipped > 0) add("تخطّي $totalArabicSkipped نصاً عربياً · متبقي $totalRemainingEntries غير عربي")
            if (errCount > 0) add("$errCount أخطاء")
        }.joinToString("، ")
        AppRuntime.appendLog(
            LogLevel.INFO,
            "الاستيراد",
            "تم استيراد $summaryLabel ($details)."
        )
        _uiState.update {
            it.copy(
                mode = ScreenMode.WORKSPACE,
                isRunning = false,
                isPaused = false,
                activeFilePath = null
            )
        }
        val toastText = when {
            totalArabicSkipped > 0 ->
                "تم اكتشاف $totalArabicSkipped نصاً عربياً محفوظاً — متبقي $totalRemainingEntries نصاً غير عربي للترجمة"
            hiddenNoTextCount > 0 ->
                "تم استيراد $okCount ملفاً بها نصوص (تم إخفاء $hiddenNoTextCount ملفاً بلا نصوص)"
            else ->
                "تم استيراد $summaryLabel وحفظها محلياً"
        }
        emitMessage(toastText)
    }

    fun startOrResumeTranslation() {
        val provider = apiKeyStore.getActiveProvider()
        if (provider.requiresApiKey && !apiKeyStore.hasApiKey(provider)) {
            openProviderPage(provider, returnToHub = false)
            emitMessage("يرجى إدخال مفتاح ${provider.displayName} API أولاً لبدء التعريب.")
            return
        }
        if (_uiState.value.selectedFilesCount == 0) {
            emitMessage("يرجى تحديد ملف واحد على الأقل قبل بدء التعريب.")
            return
        }
        if (provider == AiProvider.LOCAL && needsLocalModelDownload()) {
            checkLocalModelThenRun(retryFilePath = null)
            return
        }
        if (provider == AiProvider.LOCAL_AI && !ensureLocalAiConfiguredBeforeRun()) {
            return
        }
        TranslationForegroundService.startAll(appContext)
    }

    fun pauseTranslation() {
        TranslationForegroundService.pause(appContext)
    }

    fun retrySingleFile(filePath: String) {
        val provider = apiKeyStore.getActiveProvider()
        if (provider.requiresApiKey && !apiKeyStore.hasApiKey(provider)) {
            openProviderPage(provider, returnToHub = false)
            emitMessage("يرجى إدخال مفتاح ${provider.displayName} API أولاً.")
            return
        }
        if (provider == AiProvider.LOCAL && needsLocalModelDownload()) {
            checkLocalModelThenRun(retryFilePath = filePath)
            return
        }
        if (provider == AiProvider.LOCAL_AI && !ensureLocalAiConfiguredBeforeRun()) {
            return
        }
        TranslationForegroundService.retryFile(appContext, filePath)
    }

    private fun needsLocalModelDownload(): Boolean {
        val mode = apiKeyStore.getSelectedModel(AiProvider.LOCAL)
        val autoMode = apiKeyStore.isAutoModelEnabled(AiProvider.LOCAL)
        val effectiveMode = if (autoMode) LocalTranslatorEngine.MODE_MLKIT else mode
        if (effectiveMode == LocalTranslatorEngine.MODE_DICT_ONLY) return false
        val src = apiKeyStore.getLocalSourceLanguage()
        val dst = _uiState.value.currentLanguage.code
        return LocalTranslatorEngine.mapLanguageCode(src) != LocalTranslatorEngine.mapLanguageCode(dst)
    }

    private fun checkLocalModelThenRun(retryFilePath: String?) {
        val src = apiKeyStore.getLocalSourceLanguage()
        val dst = _uiState.value.currentLanguage.code
        viewModelScope.launch {
            val downloaded = withContext(Dispatchers.IO) {
                AppRuntime.localEngine.isModelDownloaded(src, dst)
            }
            if (downloaded) {
                _uiState.update { it.copy(localModelState = LocalModelState.Downloaded) }
                if (!retryFilePath.isNullOrBlank()) {
                    TranslationForegroundService.retryFile(appContext, retryFilePath)
                } else {
                    TranslationForegroundService.startAll(appContext)
                }
            } else {
                _uiState.update {
                    it.copy(
                        localModelState = LocalModelState.NotDownloaded,
                        showLocalModelPromptDialog = true,
                        pendingLocalRetryFilePath = retryFilePath
                    )
                }
            }
        }
    }

    private fun deleteOrphanDocument(uri: Uri) {
        runCatching {
            DocumentsContract.deleteDocument(appContext.contentResolver, uri)
        }
    }

    fun cleanupEmptyExportUri(destUri: Uri) {
        viewModelScope.launch {
            deleteOrphanDocument(destUri)
            emitMessage("تعذر إتمام التصدير بعد إعادة فتح الشاشة — يرجى الضغط على حفظ مجدداً.")
        }
    }

    fun exportSingleFileByPath(filePath: String, destUri: Uri) {
        viewModelScope.launch {
            val entity = repository.getFileByPath(filePath)
            if (entity == null) {
                deleteOrphanDocument(destUri)
                AppRuntime.appendLog(LogLevel.ERROR, filePath, "تعذر العثور على الملف المطلوب تصديره.")
                emitMessage("تعذر العثور على الملف المطلوب تصديره، يرجى المحاولة مجدداً.")
                return@launch
            }
            exportSingleFile(entity, destUri)
        }
    }

    fun exportSingleFile(entity: FileQueueEntity, destUri: Uri) {
        viewModelScope.launch {
            try {
                val bytes = repository.readTranslatedOrOriginalBytes(entity)
                if (bytes.isEmpty()) {
                    deleteOrphanDocument(destUri)
                    val msg = "المحتوى الناتج فارغ (0 بايت) — تم إيقاف تصدير ${entity.fileName}."
                    AppRuntime.appendLog(LogLevel.ERROR, entity.fileName, msg)
                    emitMessage("تعذر تصدير ${entity.fileName}: الملف فارغ (0 بايت).")
                    return@launch
                }
                if (com.example.engine.PlainTextParser.isJsonFile(entity.fileName)) {
                    val originalJson = repository.readOriginalText(entity.originalFileRef)
                    val outJson = bytes.toString(Charsets.UTF_8)
                    val audit = com.example.engine.RpgmStructuralAuditor.auditJson(
                        fileName = entity.fileName,
                        originalJson = originalJson,
                        translatedJson = outJson
                    )
                    if (audit is com.example.engine.RpgmStructuralAuditor.AuditResult.Invalid) {
                        deleteOrphanDocument(destUri)
                        val msg = "تم إيقاف تصدير الملف بسبب خلل بنيوي: ${audit.reason}"
                        AppRuntime.appendLog(LogLevel.ERROR, entity.fileName, msg)
                        emitMessage("تم إيقاف تصدير ${entity.fileName} بسبب خلل بنيوي — راجع سجل التشخيص.")
                        return@launch
                    }
                }
                SafZipManager.writeBytesToUri(appContext, destUri, bytes)
                emitMessage("تم حفظ الملف: ${entity.fileName}")
            } catch (e: Exception) {
                deleteOrphanDocument(destUri)
                Log.e(TAG, "Failed exporting ${entity.fileName}", e)
                AppRuntime.appendLog(LogLevel.ERROR, entity.fileName, "تعذر حفظ الملف: ${e.message}")
                emitMessage("تعذر حفظ الملف، يرجى المحاولة مجدداً.")
            }
        }
    }

    fun exportAllAsZip(destZipUri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isExportingZip = true) }
            try {
                val files = repository.getAllFiles()
                val report = SafZipManager.exportAllAsZip(appContext, destZipUri, repository, files)
                if (report.skippedFiles.isNotEmpty()) {
                    for ((fileName, reason) in report.skippedFiles) {
                        AppRuntime.appendLog(
                            LogLevel.ERROR,
                            fileName,
                            "تم استبعاد الملف من التصدير داخل ZIP: $reason"
                        )
                    }
                }
                if (report.exportedCount == 0) {
                    deleteOrphanDocument(destZipUri)
                    AppRuntime.appendLog(LogLevel.ERROR, "التصدير", "لم يتم تصدير أي ملف صالح داخل ZIP.")
                    emitMessage("لم يتم تصدير أي ملف صالح داخل ZIP — راجع سجل التشخيص.")
                } else if (report.skippedFiles.isNotEmpty()) {
                    emitMessage(
                        "تم تصدير ${report.exportedCount} ملف واستبعاد ${report.skippedFiles.size} ملف — راجع السجل."
                    )
                } else {
                    emitMessage("تم حفظ data_translated.zip بنجاح")
                }
            } catch (e: Exception) {
                deleteOrphanDocument(destZipUri)
                Log.e(TAG, "Failed exporting ZIP", e)
                AppRuntime.appendLog(LogLevel.ERROR, "التصدير", "تعذر إنشاء ملف ZIP: ${e.message}")
                emitMessage("تعذر إنشاء ملف ZIP، يرجى المحاولة مجدداً.")
            } finally {
                _uiState.update { it.copy(isExportingZip = false) }
            }
        }
    }

    // --- Gen-2 Local Quality Controls, TM Backup & Post-Correction Rules ---

    fun setLocalSmartSplitEnabled(enabled: Boolean) {
        apiKeyStore.setLocalSmartSplitEnabled(enabled)
        _uiState.update { it.copy(localSmartSplitEnabled = enabled) }
    }

    fun setLocalArabicRefinerEnabled(enabled: Boolean) {
        apiKeyStore.setLocalArabicRefinerEnabled(enabled)
        _uiState.update { it.copy(localArabicRefinerEnabled = enabled) }
    }

    fun setLocalTmEnabled(enabled: Boolean) {
        apiKeyStore.setLocalTmEnabled(enabled)
        _uiState.update { it.copy(localTmEnabled = enabled) }
    }

    fun exportTmToUri(destUri: Uri) {
        viewModelScope.launch {
            try {
                val tsv = localQualityRepo.exportTmToTsvTxt()
                SafZipManager.writeBytesToUri(appContext, destUri, tsv.toByteArray(Charsets.UTF_8))
                emitMessage("تم تصدير ذاكرة الترجمة بنجاح")
            } catch (e: Exception) {
                Log.e(TAG, "Failed exporting TM", e)
                emitMessage("تعذر تصدير ذاكرة الترجمة.")
            }
        }
    }

    fun requestTmImportFromUri(uri: Uri) {
        _uiState.update { it.copy(pendingTmImportUri = uri) }
    }

    fun dismissTmImportDialog() {
        _uiState.update { it.copy(pendingTmImportUri = null) }
    }

    fun confirmTmImport(replaceUserEdited: Boolean) {
        val uri = _uiState.value.pendingTmImportUri ?: return
        _uiState.update { it.copy(pendingTmImportUri = null) }
        viewModelScope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    appContext.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: throw IllegalStateException("تعذر قراءة الملف المحدد")
                }
                val result = localQualityRepo.importTmFromTsvTxt(
                    rawText = raw,
                    sourceLang = apiKeyStore.getLocalSourceLanguage(),
                    targetLang = _uiState.value.currentLanguage.code,
                    replaceUserEdited = replaceUserEdited
                )
                val skipNote = if (result.skippedUserEditedCount > 0) {
                    " (تم الحفاظ على ${result.skippedUserEditedCount} تعديلاً يدوياً)"
                } else {
                    ""
                }
                emitMessage("تم استيراد ${result.importedCount} عبارة$skipNote")
            } catch (e: Exception) {
                Log.e(TAG, "Failed importing TM", e)
                emitMessage("تعذر استيراد ذاكرة الترجمة، تأكد أنه ملف نصي UTF-8.")
            }
        }
    }

    fun clearTm() {
        viewModelScope.launch {
            localQualityRepo.clearTm()
            emitMessage("تم مسح ذاكرة الترجمة بالكامل")
        }
    }

    fun preparePostRulesImport(uri: Uri) {
        viewModelScope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    appContext.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: throw IllegalStateException("تعذر قراءة الملف المحدد")
                }
                val existing = localQualityRepo.getRulesSnapshot()
                val parseResult = withContext(Dispatchers.Default) {
                    PostCorrectionRules.parseTxt(raw, existing)
                }
                if (parseResult.rules.isEmpty()) {
                    emitMessage("لم يتم العثور على قواعد صالحة (استخدم صيغة: خطأ = صواب).")
                    return@launch
                }
                // Count affected entries across currently translated checkpoints for preview
                val previewAffected = withContext(Dispatchers.IO) {
                    val sampleTexts = mutableListOf<String>()
                    val allFiles = repository.getAllFiles().filter { it.checkpointFileRef != null }
                    for (file in allFiles.take(10)) {
                        val ckpt = repository.readCheckpoint(file.checkpointFileRef)
                        sampleTexts.addAll(ckpt.translatedMap.values)
                        if (sampleTexts.size >= 5_000) break
                    }
                    PostCorrectionRules.countAffectedEntries(sampleTexts.take(5_000), parseResult.rules)
                }
                _uiState.update {
                    it.copy(
                        postRulesImportPreview = PostRuleImportPreview(
                            rules = parseResult.rules,
                            skippedLines = parseResult.skippedLines,
                            conflicts = parseResult.conflicts,
                            affectedEntriesCount = previewAffected,
                            previewFileName = uri.lastPathSegment
                        )
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed parsing post-correction rules", e)
                emitMessage("تعذر قراءة ملف قواعد التصحيح.")
            }
        }
    }

    fun dismissPostRulesPreview() {
        _uiState.update { it.copy(postRulesImportPreview = null) }
    }

    fun confirmApplyPostRules() {
        val preview = _uiState.value.postRulesImportPreview ?: return
        _uiState.update { it.copy(postRulesImportPreview = null) }
        viewModelScope.launch {
            val merged = PostCorrectionRules.mergeRules(localQualityRepo.getRulesSnapshot(), preview.rules)
            localQualityRepo.savePostCorrectionRules(merged)
            emitMessage("تم تفعيل ${preview.rules.size} قاعدة (الإجمالي: ${merged.size})")
        }
    }

    fun togglePostRule(ruleId: String, enabled: Boolean) {
        viewModelScope.launch {
            localQualityRepo.togglePostCorrectionRule(ruleId, enabled)
        }
    }

    fun deletePostRule(ruleId: String) {
        viewModelScope.launch {
            localQualityRepo.deletePostCorrectionRule(ruleId)
        }
    }

    fun addPresetPostRules() {
        viewModelScope.launch {
            val existing = localQualityRepo.getRulesSnapshot()
            val merged = PostCorrectionRules.mergeRules(existing, PostCorrectionRules.RPG_MT_PRESETS)
            val addedCount = (merged.size - existing.size).coerceAtLeast(0)
            localQualityRepo.savePostCorrectionRules(merged)
            if (addedCount > 0) {
                emitMessage("تمت إضافة $addedCount قواعد جاهزة للتصحيح (الإجمالي: ${merged.size})")
            } else {
                emitMessage("القواعد الجاهزة مفعّلة مسبقاً (الإجمالي: ${merged.size})")
            }
        }
    }

    fun clearPostRules() {
        viewModelScope.launch {
            localQualityRepo.clearPostCorrectionRules()
            emitMessage("تم مسح قواعد التصحيح")
        }
    }

    // --- Review & Edit Screen ---

    fun openReviewForFile(entity: FileQueueEntity) {
        reviewUndoStack.clear()
        reviewExpectedSha256 = null
        _uiState.update {
            it.copy(
                reviewFile = entity,
                reviewItems = emptyList(),
                reviewLoading = true,
                reviewError = null,
                reviewUndoCount = 0
            )
        }
        viewModelScope.launch {
            val includeSetName = apiKeyStore.getExtractionFilter().includeScripts || apiKeyStore.isScriptSetNameEnabled()
            val result = repository.loadFileReviewItems(entity, includeSetName)
            reviewExpectedSha256 = result.originalSha256.ifBlank { null }
            _uiState.update {
                it.copy(
                    reviewLoading = false,
                    reviewItems = result.items,
                    reviewError = result.errorMessage
                )
            }
        }
    }

    fun closeReviewScreen() {
        reviewUndoStack.clear()
        reviewExpectedSha256 = null
        _uiState.update {
            it.copy(
                reviewFile = null,
                reviewItems = emptyList(),
                reviewLoading = false,
                reviewError = null,
                reviewUndoCount = 0
            )
        }
    }

    fun saveReviewedEdit(entryId: Int, newText: String, restoreAutoOriginal: Boolean) {
        val file = _uiState.value.reviewFile ?: return
        val currentItems = _uiState.value.reviewItems
        val existing = currentItems.firstOrNull { it.id == entryId } ?: return
        if (existing.currentText == newText && !restoreAutoOriginal) return

        viewModelScope.launch {
            val latestEntity = repository.getFileByPath(file.filePath) ?: file
            val saveResult = repository.saveReviewedEntryEdit(
                entity = latestEntity,
                entryId = entryId,
                newText = newText,
                includeSetName = apiKeyStore.getExtractionFilter().includeScripts || apiKeyStore.isScriptSetNameEnabled(),
                expectedOriginalSha256 = reviewExpectedSha256,
                markAsUserEdited = !restoreAutoOriginal
            )
            saveResult.onSuccess { checkpoint ->
                // Maintain 20-step undo history
                if (reviewUndoStack.size >= 20) reviewUndoStack.removeFirst()
                reviewUndoStack.addLast(
                    ReviewEditUndoRecord(
                        entryId = entryId,
                        previousText = existing.currentText,
                        previousHadWarning = existing.hasWarning,
                        previousUserEdited = existing.isUserEdited
                    )
                )
                if (!restoreAutoOriginal) {
                    localQualityRepo.saveTmEntry(
                        sourceLang = apiKeyStore.getLocalSourceLanguage(),
                        targetLang = _uiState.value.currentLanguage.code,
                        originalText = existing.sourceText,
                        translation = newText,
                        origin = TmOrigin.USER_EDITED,
                        allowOverwriteUserEdited = true
                    )
                } else {
                    localQualityRepo.deleteUserEditedTmEntry(
                        sourceLang = apiKeyStore.getLocalSourceLanguage(),
                        targetLang = _uiState.value.currentLanguage.code,
                        originalText = existing.sourceText
                    )
                }
                val updatedItems = currentItems.map { item ->
                    if (item.id != entryId) item
                    else item.copy(
                        currentText = newText,
                        hasWarning = entryId in checkpoint.warningIds,
                        isUserEdited = !restoreAutoOriginal,
                        isUntranslated = false,
                        isSuspicious = PostCorrectionRules.isSuspiciousLiteral(item.sourceText, newText)
                    )
                }
                val refreshedEntity = repository.getFileByPath(file.filePath) ?: latestEntity
                _uiState.update {
                    it.copy(
                        reviewFile = refreshedEntity,
                        reviewItems = updatedItems,
                        reviewUndoCount = reviewUndoStack.size
                    )
                }
                emitMessage(
                    if (restoreAutoOriginal) "تمت استعادة الأصل المترجم آلياً وتحديث الملف"
                    else "تم الحفظ وتحديث الملف وذاكرة الترجمة"
                )
            }.onFailure { err ->
                emitMessage(err.message ?: "تعذر حفظ التعديل.")
            }
        }
    }

    fun undoLastReviewEdit() {
        val file = _uiState.value.reviewFile ?: return
        val record = reviewUndoStack.removeLastOrNull() ?: return
        val currentItems = _uiState.value.reviewItems
        val existing = currentItems.firstOrNull { it.id == record.entryId } ?: return

        viewModelScope.launch {
            val latestEntity = repository.getFileByPath(file.filePath) ?: file
            val res = repository.saveReviewedEntryEdit(
                entity = latestEntity,
                entryId = record.entryId,
                newText = record.previousText,
                includeSetName = apiKeyStore.getExtractionFilter().includeScripts || apiKeyStore.isScriptSetNameEnabled(),
                expectedOriginalSha256 = reviewExpectedSha256,
                markAsUserEdited = record.previousUserEdited,
                overrideWarning = record.previousHadWarning
            )
            res.onSuccess {
                val updatedItems = currentItems.map { item ->
                    if (item.id != record.entryId) item
                    else item.copy(
                        currentText = record.previousText,
                        hasWarning = record.previousHadWarning,
                        isUserEdited = record.previousUserEdited,
                        isSuspicious = PostCorrectionRules.isSuspiciousLiteral(item.sourceText, record.previousText)
                    )
                }
                val refreshedEntity = repository.getFileByPath(file.filePath) ?: latestEntity
                _uiState.update {
                    it.copy(
                        reviewFile = refreshedEntity,
                        reviewItems = updatedItems,
                        reviewUndoCount = reviewUndoStack.size
                    )
                }
                emitMessage("تم التراجع عن آخر تعديل")
            }.onFailure { err ->
                emitMessage(err.message ?: "تعذر التراجع.")
            }
        }
    }

    // --- AI محلي (GGUF Hy-MT2-1.8B) Actions ---

    private fun observeLocalAiState() {
        viewModelScope.launch {
            AppRuntime.localAiState.collect { aiState ->
                _uiState.update {
                    it.copy(
                        localAiState = aiState,
                        providerConfigs = apiKeyStore.getAllProviderConfigs()
                    )
                }
            }
        }
    }

    private fun initLocalAiState() {
        val runMode = apiKeyStore.getLocalAiRunMode()
        val serverUrl = apiKeyStore.getLocalAiServerUrl()
        val savedPath = apiKeyStore.getLocalAiModelPath()
        AppRuntime.updateLocalAiState {
            it.copy(
                runMode = runMode,
                serverUrl = serverUrl,
                ramProfile = localModelStorage.inspectDeviceRam()
            )
        }
        if (apiKeyStore.getActiveProvider() == AiProvider.LOCAL_AI) {
            val modeModelId = LocalAiTranslatorEngine.modelIdFor(runMode)
            apiKeyStore.saveSelectedModel(AiProvider.LOCAL_AI, modeModelId, isFallback = false)
            AppRuntime.updateSnapshot { it.copy(selectedModel = modeModelId) }
            _uiState.update { it.copy(selectedModel = modeModelId) }
        }
        if (!savedPath.isNullOrBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                val info = localModelStorage.resolveStoredModel(savedPath)
                if (info == null) {
                    apiKeyStore.saveLocalAiModelPath(null)
                }
                AppRuntime.updateLocalAiState { it.copy(modelInfo = info) }
            }
        }
    }

    fun refreshLocalAiRamAndModel() {
        val profile = localModelStorage.inspectDeviceRam()
        val savedPath = apiKeyStore.getLocalAiModelPath()
        AppRuntime.updateLocalAiState { it.copy(ramProfile = profile) }
        if (!savedPath.isNullOrBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                val info = localModelStorage.resolveStoredModel(savedPath)
                if (info == null) {
                    apiKeyStore.saveLocalAiModelPath(null)
                }
                AppRuntime.updateLocalAiState { it.copy(modelInfo = info) }
            }
        }
    }

    fun setLocalAiRunMode(mode: LocalAiRunMode) {
        apiKeyStore.saveLocalAiRunMode(mode)
        val modelId = LocalAiTranslatorEngine.modelIdFor(mode)
        apiKeyStore.saveSelectedModel(AiProvider.LOCAL_AI, modelId, isFallback = false)
        if (mode == LocalAiRunMode.LOCAL_SERVER) {
            AppRuntime.releaseLocalAiRuntime()
        }
        AppRuntime.updateLocalAiState {
            it.copy(
                runMode = mode,
                testResult = null,
                testError = null
            )
        }
        if (apiKeyStore.getActiveProvider() == AiProvider.LOCAL_AI) {
            AppRuntime.updateSnapshot { it.copy(selectedModel = modelId) }
            _uiState.update { it.copy(selectedModel = modelId) }
        }
    }

    fun importLocalAiModel(uri: Uri) {
        if (localAiImportJob?.isActive == true) return
        AppRuntime.releaseLocalAiRuntime()
        localAiImportJob = viewModelScope.launch {
            AppRuntime.updateLocalAiState {
                it.copy(
                    importState = LocalAiImportState.Importing("جاري فحص الملف…", 0L, -1L),
                    testResult = null,
                    testError = null
                )
            }
            try {
                val result = localModelStorage.importModelFromUri(uri) { name, copied, total ->
                    AppRuntime.updateLocalAiState {
                        it.copy(importState = LocalAiImportState.Importing(name, copied, total))
                    }
                }
                result.onSuccess { info ->
                    apiKeyStore.saveLocalAiModelPath(info.absolutePath)
                    AppRuntime.updateLocalAiState {
                        it.copy(
                            modelInfo = info,
                            importState = LocalAiImportState.Idle,
                            ramProfile = localModelStorage.inspectDeviceRam()
                        )
                    }
                    AppRuntime.appendLog(
                        LogLevel.INFO,
                        "AI محلي",
                        "تم استيراد النموذج ${info.fileName} (${info.sizeGbLabel} · معمارية: ${info.architecture})."
                    )
                    if (!info.isArchitectureKnownSupported) {
                        emitMessage("تم الاستيراد — تنبيه: معمارية ${info.architecture} قد تحتاج وضع الخادم المحلي (Termux).")
                    } else {
                        emitMessage("تم استيراد النموذج ${info.fileName} بنجاح")
                    }
                }.onFailure { err ->
                    val msg = err.message ?: "تعذر استيراد ملف النموذج."
                    AppRuntime.updateLocalAiState {
                        it.copy(importState = LocalAiImportState.Error(msg))
                    }
                    AppRuntime.appendLog(LogLevel.ERROR, "AI محلي", msg)
                    emitMessage(msg)
                }
            } catch (_: CancellationException) {
                AppRuntime.updateLocalAiState { it.copy(importState = LocalAiImportState.Idle) }
                emitMessage("تم إلغاء استيراد النموذج.")
            }
        }
    }

    fun cancelLocalAiImport() {
        localAiImportJob?.cancel()
        localAiImportJob = null
        AppRuntime.updateLocalAiState { it.copy(importState = LocalAiImportState.Idle) }
    }

    fun deleteLocalAiModel() {
        localAiImportJob?.cancel()
        AppRuntime.releaseLocalAiRuntime()
        val existingPath = apiKeyStore.getLocalAiModelPath()
        viewModelScope.launch(Dispatchers.IO) {
            localModelStorage.deleteStoredModel(existingPath)
            apiKeyStore.saveLocalAiModelPath(null)
            AppRuntime.updateLocalAiState {
                it.copy(
                    modelInfo = null,
                    importState = LocalAiImportState.Idle,
                    isModelLoadedInMemory = false,
                    testResult = null,
                    testError = null
                )
            }
            AppRuntime.appendLog(LogLevel.INFO, "AI محلي", "تم حذف ملف النموذج المحلي وتحرير مساحة التخزين.")
            emitMessage("تم حذف ملف النموذج وتحرير المساحة.")
        }
    }

    fun updateLocalAiServerUrl(rawUrl: String) {
        apiKeyStore.saveLocalAiServerUrl(rawUrl)
        AppRuntime.updateLocalAiState {
            it.copy(
                serverUrl = rawUrl,
                serverStatus = LocalAiServerStatus.Unknown
            )
        }
    }

    fun testLocalAiServerConnection(rawUrl: String? = null) {
        val urlToCheck = (rawUrl ?: apiKeyStore.getLocalAiServerUrl()).trim()
        apiKeyStore.saveLocalAiServerUrl(urlToCheck)
        AppRuntime.updateLocalAiState {
            it.copy(
                serverUrl = urlToCheck,
                serverStatus = LocalAiServerStatus.Checking
            )
        }
        viewModelScope.launch {
            val status = AppRuntime.getLocalServerRuntime(appContext).checkHealth()
            AppRuntime.updateLocalAiState { it.copy(serverStatus = status) }
            when (status) {
                is LocalAiServerStatus.Connected -> emitMessage("تم الاتصال بالخادم المحلي: ${status.modelName}")
                is LocalAiServerStatus.Error -> emitMessage(status.message)
                else -> Unit
            }
        }
    }

    fun runLocalAiQuickTest() {
        if (localAiTestJob?.isActive == true) return
        val targetLang = _uiState.value.currentLanguage
        val sample = "Hello, brave hero! Welcome to our village."
        AppRuntime.updateLocalAiState {
            it.copy(isTesting = true, testResult = null, testError = null)
        }
        localAiTestJob = viewModelScope.launch {
            val engine = AppRuntime.getLocalAiEngine(appContext)
            val result = engine.testSampleTranslation(
                sourceText = sample,
                targetLanguage = targetLang,
                onLog = { lvl, msg -> AppRuntime.appendLog(lvl, "AI محلي", msg) }
            )
            result.onSuccess { output ->
                AppRuntime.updateLocalAiState {
                    it.copy(isTesting = false, testResult = output, testError = null)
                }
            }.onFailure { err ->
                val msg = err.message ?: "تعذر تنفيذ اختبار الترجمة."
                AppRuntime.updateLocalAiState {
                    it.copy(isTesting = false, testResult = null, testError = msg)
                }
            }
        }
    }

    private fun ensureLocalAiConfiguredBeforeRun(): Boolean {
        val mode = apiKeyStore.getLocalAiRunMode()
        return when (mode) {
            LocalAiRunMode.EMBEDDED -> {
                val modelPath = apiKeyStore.getLocalAiModelPath()
                val modelValid = !modelPath.isNullOrBlank() && java.io.File(modelPath).exists()
                if (!modelValid) {
                    openProviderPage(AiProvider.LOCAL_AI, returnToHub = false)
                    emitMessage("يرجى استيراد ملف نموذج GGUF أو ZIP أولاً من إعدادات «AI محلي».")
                    false
                } else {
                    true
                }
            }

            LocalAiRunMode.LOCAL_SERVER -> {
                val url = apiKeyStore.getLocalAiServerUrl().trim()
                if (url.isBlank()) {
                    openProviderPage(AiProvider.LOCAL_AI, returnToHub = false)
                    emitMessage("يرجى إدخال رابط الخادم المحلي (llama-server) أولاً.")
                    false
                } else {
                    true
                }
            }
        }
    }

    private fun emitMessage(text: String) {
        _localMessages.tryEmit(text)
    }

    class Factory(private val appContext: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return TranslatorViewModel(appContext = appContext.applicationContext) as T
        }
    }

    companion object {
        private const val TAG = "TranslatorViewModel"
    }
}
