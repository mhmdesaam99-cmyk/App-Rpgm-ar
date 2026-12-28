package com.example.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.FileQueueEntity
import com.example.ui.theme.ElectricTeal
import com.example.ui.theme.SlateBg
import com.example.ui.theme.SlateBorderStrong
import com.example.ui.theme.SlateSurfaceHighest
import com.example.ui.theme.TextPrimary

@Composable
fun MainScreen(viewModel: TranslatorViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    var pendingSingleExport by remember { mutableStateOf<FileQueueEntity?>(null) }
    var pendingActionAfterNotifPermission by remember { mutableStateOf<(() -> Unit)?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        pendingActionAfterNotifPermission?.invoke()
        pendingActionAfterNotifPermission = null
    }

    fun runWithNotificationPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                action()
            } else {
                pendingActionAfterNotifPermission = action
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            action()
        }
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.importFromFolder(uri)
        }
    }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importFromZip(uri)
        }
    }

    val filesPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importFromDocuments(uris)
        }
    }

    val glossaryTxtPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importGlossaryFromTxt(uri)
        }
    }

    val outputFolderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        viewModel.onOutputFolderSelected(uri)
    }

    val singleFileExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val entity = pendingSingleExport
        pendingSingleExport = null
        if (uri != null && entity != null) {
            viewModel.exportSingleFile(entity, uri)
        }
    }

    val singleTxtExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val entity = pendingSingleExport
        pendingSingleExport = null
        if (uri != null && entity != null) {
            viewModel.exportSingleFile(entity, uri)
        }
    }

    val zipExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            viewModel.exportAllAsZip(uri)
        }
    }

    val tmExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            viewModel.exportTmToUri(uri)
        }
    }

    val tmImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.requestTmImportFromUri(uri)
        }
    }

    val postRulesImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.preparePostRulesImport(uri)
        }
    }

    val localAiModelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importLocalAiModel(uri)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    val backgroundBrush = remember {
        Brush.radialGradient(
            colors = listOf(
                ElectricTeal.copy(alpha = 0.08f),
                SlateBg
            ),
            radius = 900f
        )
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(SlateBg),
        containerColor = SlateBg,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState) { data ->
                // Dark-theme styled toast notification instead of default bright white
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = SlateSurfaceHighest,
                    border = BorderStroke(1.dp, SlateBorderStrong),
                    shadowElevation = 6.dp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Snackbar(
                        snackbarData = data,
                        containerColor = SlateSurfaceHighest,
                        contentColor = TextPrimary,
                        actionColor = ElectricTeal,
                        shape = RoundedCornerShape(14.dp)
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(backgroundBrush)
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            AnimatedContent(
                targetState = uiState.mode,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "screen_mode",
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 640.dp)
            ) { mode ->
                when (mode) {
                    ScreenMode.LOADING -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(40.dp)
                            )
                        }
                    }

                    ScreenMode.RECOVERY -> {
                        Column(
                            modifier = Modifier.fillMaxSize()
                        ) {
                            StickyOpaqueHeader(
                                activeProvider = uiState.activeProvider,
                                hasApiKey = uiState.hasApiKey,
                                selectedModel = uiState.selectedModel,
                                onApiKeyClick = viewModel::openApiKeySheet
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 20.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                RecoveryCard(
                                    completedCount = uiState.completedCount,
                                    totalCount = uiState.files.size,
                                    skippedCount = uiState.skippedCount,
                                    updatedAt = uiState.sessionMeta?.updatedAt
                                        ?: System.currentTimeMillis(),
                                    onResume = viewModel::resumeSavedSession,
                                    onStartFresh = viewModel::openResetDialog
                                )
                            }
                        }
                    }

                    ScreenMode.UPLOAD -> {
                        Column(
                            modifier = Modifier.fillMaxSize()
                        ) {
                            StickyOpaqueHeader(
                                activeProvider = uiState.activeProvider,
                                hasApiKey = uiState.hasApiKey,
                                selectedModel = uiState.selectedModel,
                                onApiKeyClick = viewModel::openApiKeySheet
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 20.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                UploadCard(
                                    isImporting = uiState.isImporting,
                                    onPickFolder = { folderPickerLauncher.launch(null) },
                                    onPickZip = {
                                        zipPickerLauncher.launch(
                                            arrayOf(
                                                "application/zip",
                                                "application/x-zip-compressed",
                                                "application/octet-stream"
                                            )
                                        )
                                    },
                                    onPickFiles = {
                                        filesPickerLauncher.launch(
                                            arrayOf(
                                                "text/plain",
                                                "text/*",
                                                "application/json",
                                                "application/octet-stream"
                                            )
                                        )
                                    }
                                )
                            }
                        }
                    }

                    ScreenMode.WORKSPACE -> {
                        // Sticky opaque header pinned OUTSIDE the scrollable LazyColumn
                        Column(modifier = Modifier.fillMaxSize()) {
                            StickyOpaqueHeader(
                                hasApiKey = uiState.hasApiKey,
                                activeProvider = uiState.activeProvider,
                                selectedModel = uiState.selectedModel,
                                onApiKeyClick = viewModel::openApiKeySheet
                            )

                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                contentPadding = PaddingValues(
                                    start = 16.dp,
                                    end = 16.dp,
                                    top = 14.dp,
                                    bottom = 32.dp
                                ),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                item(key = "controls") {
                                    ControlsBarCard(
                                        uiState = uiState,
                                        onLanguageSelected = viewModel::setTargetLanguage,
                                        onAutoDownloadToggled = { enabled ->
                                            viewModel.setAutoDownload(enabled) {
                                                outputFolderPickerLauncher.launch(null)
                                            }
                                        },
                                        onPickOutputFolder = {
                                            outputFolderPickerLauncher.launch(null)
                                        },
                                        onStartOrResume = {
                                            runWithNotificationPermission {
                                                viewModel.startOrResumeTranslation()
                                            }
                                        },
                                        onPause = viewModel::pauseTranslation,
                                        onReset = viewModel::openResetDialog,
                                        onDownloadAllZip = {
                                            zipExportLauncher.launch("data_translated.zip")
                                        }
                                    )
                                }

                                item(key = "progress") {
                                    CurrentProgressCard(uiState = uiState)
                                }

                                item(key = "advanced_options") {
                                    CollapsibleAdvancedOptionsPanel(
                                        batchSize = uiState.batchSize,
                                        batchDelayMs = uiState.batchDelayMs,
                                        scriptSetNameEnabled = uiState.scriptSetNameEnabled,
                                        proofreadingEnabled = uiState.proofreadingEnabled,
                                        autoGlossaryEnabled = uiState.autoGlossaryEnabled,
                                        isRunning = uiState.isRunning,
                                        onBatchSizeSelected = viewModel::setBatchSize,
                                        onBatchDelaySelected = viewModel::setBatchDelayMs,
                                        onScriptSetNameToggled = viewModel::setScriptSetNameEnabled,
                                        onProofreadingToggled = viewModel::setProofreadingEnabled,
                                        onAutoGlossaryToggled = viewModel::setAutoGlossaryEnabled
                                    )
                                }

                                item(key = "glossary_panel") {
                                    CollapsibleGlossaryPanel(
                                        glossary = uiState.glossary,
                                        onImportTxt = {
                                            glossaryTxtPickerLauncher.launch(
                                                arrayOf("text/plain", "text/*", "application/octet-stream")
                                            )
                                        },
                                        onEditEntry = viewModel::openEditGlossaryEntry,
                                        onDeleteEntry = viewModel::deleteGlossaryEntry,
                                        onClearGlossary = viewModel::clearGlossary
                                    )
                                }

                                item(key = "local_quality_panel") {
                                    CollapsibleLocalQualityPanel(
                                        smartSplitEnabled = uiState.localSmartSplitEnabled,
                                        arabicRefinerEnabled = uiState.localArabicRefinerEnabled,
                                        tmEnabled = uiState.localTmEnabled,
                                        tmCount = uiState.tmCount,
                                        postRules = uiState.postRules,
                                        isRunning = uiState.isRunning,
                                        onSmartSplitToggled = viewModel::setLocalSmartSplitEnabled,
                                        onArabicRefinerToggled = viewModel::setLocalArabicRefinerEnabled,
                                        onTmEnabledToggled = viewModel::setLocalTmEnabled,
                                        onExportTmTxt = { tmExportLauncher.launch("translation_memory.txt") },
                                        onImportTmTxt = {
                                            tmImportLauncher.launch(
                                                arrayOf("text/plain", "text/*", "application/octet-stream")
                                            )
                                        },
                                        onClearTmConfirmed = viewModel::clearTm,
                                        onImportPostRulesTxt = {
                                            postRulesImportLauncher.launch(
                                                arrayOf("text/plain", "text/*", "application/octet-stream")
                                            )
                                        },
                                        onTogglePostRule = viewModel::togglePostRule,
                                        onDeletePostRule = viewModel::deletePostRule,
                                        onClearPostRules = viewModel::clearPostRules
                                    )
                                }

                                item(key = "logs_panel") {
                                    CollapsibleLogsPanel(
                                        logs = uiState.logs,
                                        issueCount = uiState.logIssueCount,
                                        onClearLogs = viewModel::clearLogs
                                    )
                                }

                                item(key = "queue_title") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 6.dp, start = 4.dp, end = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = "${stringResource(R.string.queue_header)} (${uiState.selectedFilesCount}/${uiState.files.count { it.isSupported }})",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        TextButton(
                                            onClick = {
                                                viewModel.toggleSelectAllFiles(!uiState.allSelectableChecked)
                                            },
                                            enabled = !uiState.isRunning,
                                            modifier = Modifier.testTag("toggle_select_all_files")
                                        ) {
                                            Text(
                                                text = stringResource(
                                                    if (uiState.allSelectableChecked) R.string.action_deselect_all
                                                    else R.string.action_select_all
                                                )
                                            )
                                        }
                                    }
                                }

                                items(
                                    items = uiState.files,
                                    key = { it.filePath }
                                ) { entity ->
                                    FileQueueItemCard(
                                        entity = entity,
                                        isBusy = uiState.isRunning,
                                        onToggleSelected = { checked ->
                                            viewModel.toggleFileSelection(entity.filePath, checked)
                                        },
                                        onDownloadJson = {
                                            pendingSingleExport = entity
                                            if (entity.isTxt) {
                                                singleTxtExportLauncher.launch(entity.fileName)
                                            } else {
                                                singleFileExportLauncher.launch(entity.fileName)
                                            }
                                        },
                                        onRetry = {
                                            runWithNotificationPermission {
                                                viewModel.retrySingleFile(entity.filePath)
                                            }
                                        },
                                        onRescan = {
                                            viewModel.rescanFile(entity)
                                        },
                                        onReviewEdit = {
                                            viewModel.openReviewForFile(entity)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (uiState.showApiKeySheet) {
        ApiKeyBottomSheet(
            activeProvider = uiState.activeProvider,
            hasGeminiKey = uiState.hasGeminiKey,
            hasOpenAiKey = uiState.hasOpenAiKey,
            initialKeyProvider = { provider -> viewModel.readStoredApiKey(provider) },
            selectedModel = uiState.selectedModel,
            autoModelEnabled = uiState.autoModelEnabled,
            availableModels = uiState.availableModels,
            isModelFallback = uiState.isModelFallback,
            isRefreshingModel = uiState.isRefreshingModel,
            localSourceLanguage = uiState.localSourceLanguage,
            targetLanguageCode = uiState.currentLanguage.code,
            builtInRpgGlossaryEnabled = uiState.builtInRpgGlossaryEnabled,
            localModelState = uiState.localModelState,
            localAiState = uiState.localAiState,
            onLocalAiRunModeSelected = viewModel::setLocalAiRunMode,
            onImportLocalAiModel = {
                localAiModelPickerLauncher.launch(arrayOf("*/*"))
            },
            onCancelLocalAiImport = viewModel::cancelLocalAiImport,
            onDeleteLocalAiModel = viewModel::deleteLocalAiModel,
            onLocalAiServerUrlChanged = viewModel::updateLocalAiServerUrl,
            onTestLocalAiServer = { url -> viewModel.testLocalAiServerConnection(url) },
            onLocalAiQuickTest = viewModel::runLocalAiQuickTest,
            onLocalSourceLanguageSelected = viewModel::selectLocalSourceLanguage,
            onBuiltInGlossaryToggled = viewModel::setBuiltInRpgGlossaryEnabled,
            onDownloadLocalModel = { viewModel.downloadLocalModel(startAfter = false) },
            onDeleteLocalModel = viewModel::deleteLocalModel,
            onRefreshLocalModelStatus = { viewModel.refreshLocalModelStatus() },
            onProviderSelected = viewModel::selectProvider,
            onAutoModelSelected = { provider -> viewModel.setAutoModelEnabled(true, provider) },
            onManualModelSelected = { provider, modelId -> viewModel.selectManualModel(modelId, provider) },
            onRefreshModel = { provider, typedKey -> viewModel.refreshModelFromApi(provider, typedKey) },
            onSave = viewModel::saveApiKey,
            onClear = viewModel::clearApiKey,
            onDismiss = viewModel::dismissApiKeySheet
        )
    }

    if (uiState.showLocalModelPromptDialog) {
        LocalModelRequiredDialog(
            sourceCode = uiState.localSourceLanguage,
            targetCode = uiState.currentLanguage.code,
            onDownloadAndStart = { viewModel.downloadLocalModel(startAfter = true) },
            onContinueDictOnly = viewModel::confirmStartWithDictOnly,
            onDismiss = viewModel::dismissLocalModelPrompt
        )
    }

    if (uiState.showResetDialog) {
        ResetConfirmationDialog(
            onConfirm = viewModel::confirmResetAndClearAll,
            onDismiss = viewModel::dismissResetDialog
        )
    }

    uiState.editingGlossaryEntry?.let { entry ->
        EditGlossaryEntryDialog(
            entry = entry,
            onSave = viewModel::saveGlossaryEntry,
            onDismiss = viewModel::dismissEditGlossaryEntry
        )
    }

    if (uiState.pendingTmImportUri != null) {
        TmImportConflictDialog(
            onKeepUserEdited = { viewModel.confirmTmImport(replaceUserEdited = false) },
            onReplaceUserEdited = { viewModel.confirmTmImport(replaceUserEdited = true) },
            onDismiss = viewModel::dismissTmImportDialog
        )
    }

    uiState.postRulesImportPreview?.let { preview ->
        PostRulesImportPreviewDialog(
            preview = preview,
            onApply = viewModel::confirmApplyPostRules,
            onDismiss = viewModel::dismissPostRulesPreview
        )
    }

    uiState.reviewFile?.let { file ->
        ReviewEditDialogScreen(
            file = file,
            items = uiState.reviewItems,
            isLoading = uiState.reviewLoading,
            errorMessage = uiState.reviewError,
            undoCount = uiState.reviewUndoCount,
            onSaveEdit = viewModel::saveReviewedEdit,
            onUndo = viewModel::undoLastReviewEdit,
            onClose = viewModel::closeReviewScreen
        )
    }
}

@Composable
private fun StickyOpaqueHeader(
    hasApiKey: Boolean,
    activeProvider: com.example.data.AiProvider,
    selectedModel: String,
    onApiKeyClick: () -> Unit
) {
    Surface(
        color = SlateBg,
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            AppHeader(
                hasApiKey = hasApiKey,
                activeProvider = activeProvider,
                selectedModel = selectedModel,
                onApiKeyClick = onApiKeyClick,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}
