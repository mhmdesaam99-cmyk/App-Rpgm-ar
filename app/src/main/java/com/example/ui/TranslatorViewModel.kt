package com.example.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.FileQueueEntity
import com.example.data.FileStatus
import com.example.data.ImportedFilePayload
import com.example.data.SecureApiKeyStore
import com.example.data.SessionMetaEntity
import com.example.data.TargetLanguage
import com.example.engine.RpgmJsonParser
import com.example.engine.SafZipManager
import com.example.service.AppRuntime
import com.example.service.TranslationForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
    val isImporting: Boolean = false,
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val isSplittingFallback: Boolean = false,
    val isExportingZip: Boolean = false,
    val activeFilePath: String? = null,
    val rateLimitWaitSeconds: Long? = null,
    val hasApiKey: Boolean = false,
    val selectedModel: String = SecureApiKeyStore.DEFAULT_MODEL,
    val isModelFallback: Boolean = false,
    val isRefreshingModel: Boolean = false,
    val batchDelayMs: Long = SecureApiKeyStore.DEFAULT_BATCH_DELAY_MS,
    val showApiKeySheet: Boolean = false,
    val showResetDialog: Boolean = false
) {
    val completedCount: Int
        get() = files.count { FileStatus.fromRaw(it.status) == FileStatus.COMPLETED }

    val skippedCount: Int
        get() = files.count { FileStatus.fromRaw(it.status) == FileStatus.SKIPPED }

    val translatableCount: Int
        get() = files.count { FileStatus.fromRaw(it.status) != FileStatus.SKIPPED }

    val totalWarnings: Int
        get() = files.sumOf { it.warningCount }

    val allDone: Boolean
        get() = files.isNotEmpty() && files.none {
            val st = FileStatus.fromRaw(it.status)
            st == FileStatus.PENDING || st == FileStatus.TRANSLATING || st == FileStatus.ERROR
        }

    val hasStartedAny: Boolean
        get() = files.any {
            it.completedEntries > 0 || FileStatus.fromRaw(it.status) == FileStatus.COMPLETED
        }

    val activeFile: FileQueueEntity?
        get() = activeFilePath?.let { path -> files.firstOrNull { it.filePath == path } }
            ?: files.firstOrNull { FileStatus.fromRaw(it.status) == FileStatus.TRANSLATING }
            ?: files.firstOrNull { FileStatus.fromRaw(it.status) == FileStatus.ERROR }
            ?: files.firstOrNull { FileStatus.fromRaw(it.status) == FileStatus.PENDING }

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
    private val apiKeyStore = AppRuntime.getApiKeyStore(appContext)
    private val translatorEngine = AppRuntime.translatorEngine

    private val _uiState = MutableStateFlow(
        TranslatorUiState(
            hasApiKey = apiKeyStore.hasApiKey(),
            selectedModel = apiKeyStore.getSelectedModel(),
            isModelFallback = apiKeyStore.isModelFallback(),
            batchDelayMs = apiKeyStore.getBatchDelayMs()
        )
    )
    val uiState: StateFlow<TranslatorUiState> = _uiState.asStateFlow()

    private val _localMessages = MutableSharedFlow<String>(extraBufferCapacity = 12)
    val messages: SharedFlow<String> = _localMessages.asSharedFlow()

    private var initialCheckDone = false

    init {
        observeState()
        observeServiceMessages()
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
            // Only reset stale 'translating' rows if the foreground service is NOT currently running
            if (!AppRuntime.snapshot.value.isRunning) {
                repository.recoverStaleStates()
            }
            combine(
                repository.sessionMetaFlow,
                repository.filesFlow,
                AppRuntime.snapshot
            ) { meta, files, runtime ->
                Triple(meta, files, runtime)
            }.collect { (meta, files, runtime) ->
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
                            isRunning = runtime.isRunning,
                            isPaused = runtime.isPaused,
                            isSplittingFallback = runtime.isSplittingFallback,
                            activeFilePath = runtime.activeFilePath,
                            rateLimitWaitSeconds = runtime.rateLimitWaitSeconds,
                            selectedModel = runtime.selectedModel,
                            isModelFallback = runtime.isModelFallback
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
                            isRunning = runtime.isRunning,
                            isPaused = runtime.isPaused,
                            isSplittingFallback = runtime.isSplittingFallback,
                            activeFilePath = runtime.activeFilePath,
                            rateLimitWaitSeconds = runtime.rateLimitWaitSeconds,
                            selectedModel = runtime.selectedModel,
                            isModelFallback = runtime.isModelFallback
                        )
                    }
                }
            }
        }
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
            _uiState.update {
                it.copy(
                    mode = ScreenMode.UPLOAD,
                    isRunning = false,
                    isPaused = false,
                    activeFilePath = null,
                    isSplittingFallback = false,
                    rateLimitWaitSeconds = null
                )
            }
        }
    }

    fun openApiKeySheet() {
        _uiState.update { it.copy(showApiKeySheet = true) }
    }

    fun dismissApiKeySheet() {
        _uiState.update { it.copy(showApiKeySheet = false) }
    }

    fun readStoredApiKey(): String = apiKeyStore.getApiKey()

    fun saveApiKey(rawKey: String) {
        try {
            apiKeyStore.saveApiKey(rawKey)
            val saved = apiKeyStore.hasApiKey()
            _uiState.update { it.copy(hasApiKey = saved, showApiKeySheet = false) }
            if (saved) {
                emitMessage("تم حفظ مفتاح API بنجاح")
                refreshModelFromApi(rawKey.trim())
            } else {
                emitMessage("تم مسح مفتاح API")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving API key", e)
            emitMessage(e.localizedMessage ?: "تعذر حفظ مفتاح API")
        }
    }

    fun clearApiKey() {
        apiKeyStore.clearApiKey()
        _uiState.update { it.copy(hasApiKey = false, showApiKeySheet = false) }
        emitMessage("تم مسح مفتاح API")
    }

    fun refreshModelFromApi(overrideKey: String? = null) {
        val key = (overrideKey ?: apiKeyStore.getApiKey()).trim()
        if (key.isEmpty()) {
            emitMessage("يرجى إدخال مفتاح Gemini API أولاً.")
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshingModel = true) }
            try {
                val result = translatorEngine.fetchBestFlashModel(key)
                apiKeyStore.saveSelectedModel(result.modelId, result.isFallback)
                AppRuntime.updateSnapshot {
                    it.copy(
                        selectedModel = result.modelId,
                        isModelFallback = result.isFallback
                    )
                }
                emitMessage("تم اختيار أسرع نموذج متاح: ${result.modelId}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Manual model refresh failed", e)
                emitMessage("تعذر تحديث قائمة النماذج، سيُستخدم النموذج الافتراضي.")
            } finally {
                _uiState.update { it.copy(isRefreshingModel = false) }
            }
        }
    }

    fun setBatchDelayMs(delayMs: Long) {
        apiKeyStore.saveBatchDelayMs(delayMs)
        _uiState.update { it.copy(batchDelayMs = apiKeyStore.getBatchDelayMs()) }
    }

    fun setTargetLanguage(language: TargetLanguage) {
        viewModelScope.launch {
            repository.updateTargetLanguage(language.code)
        }
    }

    fun setAutoDownload(enabled: Boolean, onNeedFolderPicker: () -> Unit) {
        viewModelScope.launch {
            repository.updateAutoDownload(enabled)
            if (enabled && _uiState.value.outputTreeUri.isNullOrBlank()) {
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
            emitMessage("تم تعيين مجلد الحفظ التلقائي بنجاح")
        }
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
                emitMessage(e.localizedMessage ?: "فشل استيراد المجلد المحدد")
            } finally {
                _uiState.update { it.copy(isImporting = false) }
            }
        }
    }

    private suspend fun finalizeImport(payloads: List<ImportedFilePayload>) {
        if (payloads.isEmpty() || payloads.none { it.isJson }) {
            emitMessage("لم يتم العثور على ملفات JSON صالحة داخل الاختيار.")
            return
        }
        val counted = withContext(Dispatchers.Default) {
            payloads.map { payload ->
                val count = if (payload.isJson && !RpgmJsonParser.shouldSkipFile(payload.fileName)) {
                    val text = payload.rawBytes.toString(Charsets.UTF_8)
                    RpgmJsonParser.extractEntries(payload.fileName, text).size
                } else {
                    0
                }
                payload to count
            }
        }
        val langCode = _uiState.value.currentLanguage.code
        val autoDl = _uiState.value.autoDownloadEnabled
        repository.saveImportedSession(counted, targetLanguage = langCode, autoDownload = autoDl)
        _uiState.update {
            it.copy(
                mode = ScreenMode.WORKSPACE,
                isRunning = false,
                isPaused = false,
                activeFilePath = null
            )
        }
        emitMessage("تم استيراد ${counted.count { it.first.isJson }} ملف JSON وحفظها محلياً")
    }

    fun startOrResumeTranslation() {
        if (!apiKeyStore.hasApiKey()) {
            _uiState.update { it.copy(showApiKeySheet = true) }
            emitMessage("يرجى إدخال مفتاح Gemini API أولاً لبدء الترجمة.")
            return
        }
        TranslationForegroundService.startAll(appContext)
    }

    fun pauseTranslation() {
        TranslationForegroundService.pause(appContext)
    }

    fun retrySingleFile(filePath: String) {
        if (!apiKeyStore.hasApiKey()) {
            _uiState.update { it.copy(showApiKeySheet = true) }
            emitMessage("يرجى إدخال مفتاح Gemini API أولاً.")
            return
        }
        TranslationForegroundService.retryFile(appContext, filePath)
    }

    fun exportSingleFile(entity: FileQueueEntity, destUri: Uri) {
        viewModelScope.launch {
            try {
                val bytes = repository.readTranslatedOrOriginalBytes(entity)
                SafZipManager.writeBytesToUri(appContext, destUri, bytes)
                emitMessage("تم حفظ الملف: ${entity.fileName}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed exporting ${entity.fileName}", e)
                emitMessage("تعذر حفظ الملف، يرجى المحاولة مجدداً.")
            }
        }
    }

    fun exportAllAsZip(destZipUri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isExportingZip = true) }
            try {
                val files = repository.getAllFiles()
                SafZipManager.exportAllAsZip(appContext, destZipUri, repository, files)
                emitMessage("تم حفظ data_translated.zip بنجاح")
            } catch (e: Exception) {
                Log.e(TAG, "Failed exporting ZIP", e)
                emitMessage("تعذر إنشاء ملف ZIP، يرجى المحاولة مجدداً.")
            } finally {
                _uiState.update { it.copy(isExportingZip = false) }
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
