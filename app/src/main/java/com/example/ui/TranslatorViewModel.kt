package com.example.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.DiagnosticLogEntry
import com.example.data.FileQueueEntity
import com.example.data.FileStatus
import com.example.data.GlossaryEntry
import com.example.data.ImportedFileOutcome
import com.example.data.ImportedFilePayload
import com.example.data.LogLevel
import com.example.data.ParseResult
import com.example.data.SecureApiKeyStore
import com.example.data.SessionMetaEntity
import com.example.data.TargetLanguage
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.PlainTextParser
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
    val hasApiKey: Boolean = false,
    val selectedModel: String = SecureApiKeyStore.DEFAULT_MODEL,
    val autoModelEnabled: Boolean = true,
    val availableModels: List<String> = GeminiTranslatorEngine.DEFAULT_MODEL_CHAIN,
    val isModelFallback: Boolean = false,
    val isRefreshingModel: Boolean = false,
    val batchDelayMs: Long = SecureApiKeyStore.DEFAULT_BATCH_DELAY_MS,
    val batchSize: Int = SecureApiKeyStore.DEFAULT_BATCH_SIZE,
    val scriptSetNameEnabled: Boolean = false,
    val proofreadingEnabled: Boolean = false,
    val showApiKeySheet: Boolean = false,
    val showResetDialog: Boolean = false,
    val editingGlossaryEntry: GlossaryEntry? = null
) {
    val completedCount: Int
        get() = files.count { FileStatus.fromRaw(it.status) == FileStatus.COMPLETED }

    val skippedCount: Int
        get() = files.count { FileStatus.fromRaw(it.status) == FileStatus.SKIPPED }

    val errorCount: Int
        get() = files.count { FileStatus.fromRaw(it.status) == FileStatus.ERROR }

    val selectedFilesCount: Int
        get() = files.count { it.isSelected && FileStatus.fromRaw(it.status) != FileStatus.SKIPPED }

    val allSelectableChecked: Boolean
        get() {
            val selectable = files.filter { it.isSupported }
            return selectable.isNotEmpty() && selectable.all { it.isSelected }
        }

    val hasTranslatedOutput: Boolean
        get() = files.any {
            it.translatedFileRef != null || FileStatus.fromRaw(it.status) == FileStatus.COMPLETED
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
    private val apiKeyStore = AppRuntime.getApiKeyStore(appContext)
    private val translatorEngine = AppRuntime.translatorEngine

    private val _uiState = MutableStateFlow(
        TranslatorUiState(
            hasApiKey = apiKeyStore.hasApiKey(),
            selectedModel = apiKeyStore.getSelectedModel(),
            autoModelEnabled = apiKeyStore.isAutoModelEnabled(),
            isModelFallback = apiKeyStore.isModelFallback(),
            batchDelayMs = apiKeyStore.getBatchDelayMs(),
            batchSize = apiKeyStore.getBatchSize(),
            scriptSetNameEnabled = apiKeyStore.isScriptSetNameEnabled(),
            proofreadingEnabled = apiKeyStore.isProofreadingEnabled()
        )
    )
    val uiState: StateFlow<TranslatorUiState> = _uiState.asStateFlow()

    private val _localMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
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
                            selectedModel = runtime.selectedModel,
                            autoModelEnabled = runtime.autoModelEnabled,
                            availableModels = runtime.availableModels,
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
                            glossary = glossary,
                            logs = logs,
                            isRunning = runtime.isRunning,
                            isPaused = runtime.isPaused,
                            isSplittingFallback = runtime.isSplittingFallback,
                            isBuildingGlossary = runtime.isBuildingGlossary,
                            isProofreading = runtime.isProofreading,
                            activeFilePath = runtime.activeFilePath,
                            rateLimitWaitSeconds = runtime.rateLimitWaitSeconds,
                            selectedModel = runtime.selectedModel,
                            autoModelEnabled = runtime.autoModelEnabled,
                            availableModels = runtime.availableModels,
                            isModelFallback = runtime.isModelFallback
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
                if (apiKeyStore.isAutoModelEnabled()) {
                    refreshModelFromApi(rawKey.trim())
                }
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

    fun setAutoModelEnabled(enabled: Boolean) {
        apiKeyStore.setAutoModelEnabled(enabled)
        AppRuntime.updateSnapshot { it.copy(autoModelEnabled = enabled) }
        if (enabled && apiKeyStore.hasApiKey()) {
            refreshModelFromApi()
        }
    }

    fun selectManualModel(modelId: String) {
        val clean = modelId.trim().removePrefix("models/")
        if (clean.isEmpty()) return
        apiKeyStore.setAutoModelEnabled(false)
        apiKeyStore.saveSelectedModel(clean, isFallback = false)
        AppRuntime.updateSnapshot {
            it.copy(
                selectedModel = clean,
                autoModelEnabled = false,
                isModelFallback = false
            )
        }
        AppRuntime.appendLog(LogLevel.INFO, "النظام", "تم تحديد النموذج يدوياً: $clean")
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
                val ranked = translatorEngine.fetchRankedFlashModels(key)
                val available = (ranked.models + GeminiTranslatorEngine.DEFAULT_MODEL_CHAIN).distinct()
                val best = ranked.models.firstOrNull() ?: SecureApiKeyStore.DEFAULT_MODEL
                if (apiKeyStore.isAutoModelEnabled()) {
                    apiKeyStore.saveSelectedModel(best, ranked.isFallback)
                }
                AppRuntime.updateSnapshot {
                    it.copy(
                        selectedModel = if (it.autoModelEnabled) best else it.selectedModel,
                        isModelFallback = if (it.autoModelEnabled) ranked.isFallback else false,
                        availableModels = available
                    )
                }
                AppRuntime.appendLog(LogLevel.INFO, "النظام", "تم تحديث قائمة النماذج (${available.size} نموذج متاح).")
                emitMessage("تم اختيار أسرع نموذج متاح: $best")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Manual model refresh failed", e)
                AppRuntime.appendLog(LogLevel.WARN, "النظام", "تعذر جلب قائمة النماذج: ${e.message}")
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

    fun setBatchSize(batchSize: Int) {
        apiKeyStore.saveBatchSize(batchSize)
        _uiState.update { it.copy(batchSize = apiKeyStore.getBatchSize()) }
        AppRuntime.appendLog(LogLevel.INFO, "النظام", "تم ضبط حجم الدفعة إلى ${apiKeyStore.getBatchSize()} نص/طلب.")
    }

    fun setScriptSetNameEnabled(enabled: Boolean) {
        apiKeyStore.setScriptSetNameEnabled(enabled)
        _uiState.update { it.copy(scriptSetNameEnabled = enabled) }
        AppRuntime.appendLog(
            LogLevel.INFO,
            "النظام",
            if (enabled) "تم تفعيل ترجمة أسماء الشخصيات داخل .setName(\"…\") — أعد فحص الملفات لتحديث العدد."
            else "تم تعطيل ترجمة نصوص .setName داخل السكربتات."
        )
    }

    fun setProofreadingEnabled(enabled: Boolean) {
        apiKeyStore.setProofreadingEnabled(enabled)
        _uiState.update { it.copy(proofreadingEnabled = enabled) }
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
            val includeSetName = apiKeyStore.isScriptSetNameEnabled()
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
                    AppRuntime.appendLog(
                        LogLevel.INFO,
                        entity.fileName,
                        "إعادة الفحص نجحت: تم استخراج ${result.entries.size} نص قابل للترجمة."
                    )
                    emitMessage("تم العثور على ${result.entries.size} نص في ${entity.fileName}")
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
            AppRuntime.appendLog(LogLevel.INFO, "القاموس التلقائي", "تم مسح القاموس التلقائي — سيُعاد بناؤه تلقائياً عند البدء.")
            emitMessage("تم مسح القاموس التلقائي")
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
        val includeSetName = apiKeyStore.isScriptSetNameEnabled()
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

        val errCount = outcomes.count { it.parseResult is ParseResult.Error }
        val okCount = outcomes.count { it.parseResult is ParseResult.Success }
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

        val langCode = _uiState.value.currentLanguage.code
        val autoDl = _uiState.value.autoDownloadEnabled
        repository.saveImportedSession(outcomes, targetLanguage = langCode, autoDownload = autoDl)
        AppRuntime.appendLog(
            LogLevel.INFO,
            "الاستيراد",
            "تم استيراد $summaryLabel ($okCount جاهز للترجمة، $errCount أخطاء)."
        )
        _uiState.update {
            it.copy(
                mode = ScreenMode.WORKSPACE,
                isRunning = false,
                isPaused = false,
                activeFilePath = null
            )
        }
        emitMessage("تم استيراد $summaryLabel وحفظها محلياً")
    }

    fun startOrResumeTranslation() {
        if (!apiKeyStore.hasApiKey()) {
            _uiState.update { it.copy(showApiKeySheet = true) }
            emitMessage("يرجى إدخال مفتاح Gemini API أولاً لبدء التعريب.")
            return
        }
        if (_uiState.value.selectedFilesCount == 0) {
            emitMessage("يرجى تحديد ملف واحد على الأقل قبل بدء التعريب.")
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
                SafZipManager.exportAllAsZip(appContext, destZipUri, repository, files)
                emitMessage("تم حفظ data_translated.zip بنجاح")
            } catch (e: Exception) {
                Log.e(TAG, "Failed exporting ZIP", e)
                AppRuntime.appendLog(LogLevel.ERROR, "التصدير", "تعذر إنشاء ملف ZIP: ${e.message}")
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
