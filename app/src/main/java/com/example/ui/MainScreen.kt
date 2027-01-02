package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.AiProvider
import com.example.data.FileQueueEntity
import com.example.data.ProviderConfig
import com.example.data.ProviderRoute
import com.example.data.SecureApiKeyStore
import com.example.service.AppRuntime
import com.example.ui.providers.FreeStandardView
import com.example.ui.providers.GeminiView
import com.example.ui.providers.LocalGgufView
import com.example.ui.providers.LocalMlKitView
import com.example.ui.providers.OpenAiView
import com.example.ui.providers.ProviderHubScreen
import com.example.ui.theme.ElectricTeal
import com.example.ui.theme.SlateBg
import com.example.ui.theme.SlateBorderStrong
import com.example.ui.theme.SlateSurfaceHighest
import com.example.ui.theme.StatusCompleted
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusErrorBg
import com.example.ui.theme.StatusTranslating
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.TextPrimary

private enum class SharedToolSheet {
    GLOSSARY,
    QUALITY_MEMORY,
    LOGS
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(viewModel: TranslatorViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val batterySettingsUnavailableMsg = stringResource(R.string.battery_opt_settings_unavailable)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshBatteryOptimizationStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var pendingSingleExportPath by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingActionAfterNotifPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    var activeSharedTool by remember { mutableStateOf<SharedToolSheet?>(null) }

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
    ) { uri -> if (uri != null) viewModel.importFromFolder(uri) }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) viewModel.importFromZip(uri) }

    val filesPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) viewModel.importFromDocuments(uris) }

    val glossaryTxtPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) viewModel.importGlossaryFromTxt(uri) }

    val outputFolderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri -> viewModel.onOutputFolderSelected(uri) }

    val singleFileExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val filePath = pendingSingleExportPath
        pendingSingleExportPath = null
        when {
            uri != null && filePath != null -> viewModel.exportSingleFileByPath(filePath, uri)
            uri != null -> viewModel.cleanupEmptyExportUri(uri)
        }
    }

    val singleTxtExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val filePath = pendingSingleExportPath
        pendingSingleExportPath = null
        when {
            uri != null && filePath != null -> viewModel.exportSingleFileByPath(filePath, uri)
            uri != null -> viewModel.cleanupEmptyExportUri(uri)
        }
    }

    val zipExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri -> if (uri != null) viewModel.exportAllAsZip(uri) }

    val tmExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri -> if (uri != null) viewModel.exportTmToUri(uri) }

    val tmImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) viewModel.requestTmImportFromUri(uri) }

    val postRulesImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) viewModel.preparePostRulesImport(uri) }

    val localAiModelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) viewModel.importLocalAiModel(uri) }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    val activeConfig = uiState.providerConfigs[uiState.activeProvider]
    val isActiveProviderReady = activeConfig?.isConfigured ?: when (uiState.activeProvider) {
        AiProvider.GEMINI, AiProvider.OPENAI -> uiState.hasApiKey
        AiProvider.LOCAL_AI -> uiState.localAiState.isReady
        AiProvider.LOCAL, AiProvider.STANDARD -> true
    }

    val backgroundBrush = remember {
        Brush.radialGradient(
            colors = listOf(ElectricTeal.copy(alpha = 0.08f), SlateBg),
            radius = 900f
        )
    }

    // Router: dedicated Provider Hub & 5 provider settings pages replace the crowded BottomSheet
    when (val route = uiState.providerRoute) {
        ProviderRoute.Hub -> {
            ProviderHubScreen(
                activeProvider = uiState.activeProvider,
                providerConfigs = uiState.providerConfigs,
                onSelectProviderCard = { provider ->
                    viewModel.openProviderPage(provider, returnToHub = true)
                },
                onBack = viewModel::navigateBackFromProvider
            )
        }

        is ProviderRoute.Detail -> {
            val targetProvider = route.provider
            val cfg = uiState.providerConfigs[targetProvider] ?: fallbackConfig(targetProvider, uiState)
            val modelList = uiState.providerModelsByProvider[targetProvider]
                ?: AppRuntime.defaultModelsFor(targetProvider)

            when (targetProvider) {
                AiProvider.LOCAL -> LocalMlKitView(
                    sourceLanguage = uiState.localSourceLanguage,
                    targetLanguage = uiState.currentLanguage,
                    selectedModel = cfg.selectedModel,
                    autoModelEnabled = cfg.autoModelEnabled,
                    availableModels = modelList,
                    builtInRpgGlossaryEnabled = uiState.builtInRpgGlossaryEnabled,
                    localModelState = uiState.localModelState,
                    smartSplitEnabled = uiState.localSmartSplitEnabled,
                    arabicRefinerEnabled = uiState.localArabicRefinerEnabled,
                    tmEnabled = uiState.localTmEnabled,
                    tmCount = uiState.tmCount,
                    postRules = uiState.postRules,
                    isRunning = uiState.isRunning,
                    onSourceLanguageSelected = viewModel::selectLocalSourceLanguage,
                    onTargetLanguageSelected = viewModel::setTargetLanguage,
                    onBuiltInGlossaryToggled = viewModel::setBuiltInRpgGlossaryEnabled,
                    onDownloadLocalModel = { viewModel.downloadLocalModel(startAfter = false) },
                    onDeleteLocalModel = viewModel::deleteLocalModel,
                    onRefreshLocalModelStatus = { viewModel.refreshLocalModelStatus() },
                    onAutoModelSelected = { viewModel.setAutoModelEnabled(true, AiProvider.LOCAL) },
                    onManualModelSelected = { model -> viewModel.selectManualModel(model, AiProvider.LOCAL) },
                    onSmartSplitToggled = viewModel::setLocalSmartSplitEnabled,
                    onArabicRefinerToggled = viewModel::setLocalArabicRefinerEnabled,
                    onTmEnabledToggled = viewModel::setLocalTmEnabled,
                    onExportTmTxt = { tmExportLauncher.launch("translation_memory.txt") },
                    onImportTmTxt = {
                        tmImportLauncher.launch(arrayOf("text/plain", "text/*", "application/octet-stream"))
                    },
                    onClearTmConfirmed = viewModel::clearTm,
                    onImportPostRulesTxt = {
                        postRulesImportLauncher.launch(arrayOf("text/plain", "text/*", "application/octet-stream"))
                    },
                    onTogglePostRule = viewModel::togglePostRule,
                    onDeletePostRule = viewModel::deletePostRule,
                    onClearPostRules = viewModel::clearPostRules,
                    onActivate = { viewModel.saveApiKey(AiProvider.LOCAL, "") },
                    onOpenHub = viewModel::openProviderHub,
                    onBack = viewModel::navigateBackFromProvider
                )

                AiProvider.LOCAL_AI -> LocalGgufView(
                    state = uiState.localAiState,
                    scriptSetNameEnabled = cfg.scriptSetNameEnabled,
                    isRunning = uiState.isRunning,
                    onRunModeSelected = viewModel::setLocalAiRunMode,
                    onImportModelClick = { localAiModelPickerLauncher.launch(arrayOf("*/*")) },
                    onCancelImportClick = viewModel::cancelLocalAiImport,
                    onDeleteModelConfirmed = viewModel::deleteLocalAiModel,
                    onServerUrlChanged = viewModel::updateLocalAiServerUrl,
                    onTestServerClick = { url -> viewModel.testLocalAiServerConnection(url) },
                    onQuickTestClick = viewModel::runLocalAiQuickTest,
                    onScriptSetNameToggled = { enabled ->
                        viewModel.setScriptSetNameEnabled(enabled, AiProvider.LOCAL_AI)
                    },
                    onActivate = { viewModel.saveApiKey(AiProvider.LOCAL_AI, "") },
                    onOpenHub = viewModel::openProviderHub,
                    onBack = viewModel::navigateBackFromProvider
                )

                AiProvider.STANDARD -> FreeStandardView(
                    selectedModel = cfg.selectedModel,
                    autoModelEnabled = cfg.autoModelEnabled,
                    availableModels = modelList,
                    batchSize = cfg.batchSize,
                    batchDelayMs = cfg.batchDelayMs,
                    onAutoModelSelected = { viewModel.setAutoModelEnabled(true, AiProvider.STANDARD) },
                    onManualModelSelected = { model -> viewModel.selectManualModel(model, AiProvider.STANDARD) },
                    onBatchSizeSelected = { size -> viewModel.setBatchSize(size, AiProvider.STANDARD) },
                    onBatchDelaySelected = { ms -> viewModel.setBatchDelayMs(ms, AiProvider.STANDARD) },
                    onActivate = { viewModel.saveApiKey(AiProvider.STANDARD, "") },
                    onOpenHub = viewModel::openProviderHub,
                    onBack = viewModel::navigateBackFromProvider
                )

                AiProvider.GEMINI -> GeminiView(
                    config = cfg,
                    hasStoredKey = uiState.hasGeminiKey,
                    initialKey = viewModel.readStoredApiKey(AiProvider.GEMINI),
                    availableModels = modelList,
                    isRefreshingModel = uiState.isRefreshingModel,
                    isRunning = uiState.isRunning,
                    onAutoModelSelected = { viewModel.setAutoModelEnabled(true, AiProvider.GEMINI) },
                    onManualModelSelected = { model -> viewModel.selectManualModel(model, AiProvider.GEMINI) },
                    onRefreshModel = { key -> viewModel.refreshModelFromApi(AiProvider.GEMINI, key) },
                    onBatchSizeSelected = { size -> viewModel.setBatchSize(size, AiProvider.GEMINI) },
                    onBatchDelaySelected = { ms -> viewModel.setBatchDelayMs(ms, AiProvider.GEMINI) },
                    onScriptSetNameToggled = { enabled ->
                        viewModel.setScriptSetNameEnabled(enabled, AiProvider.GEMINI)
                    },
                    onProofreadingToggled = { enabled ->
                        viewModel.setProofreadingEnabled(enabled, AiProvider.GEMINI)
                    },
                    onAutoGlossaryToggled = { enabled ->
                        viewModel.setAutoGlossaryEnabled(enabled, AiProvider.GEMINI)
                    },
                    onSaveAndActivate = { key -> viewModel.saveApiKey(AiProvider.GEMINI, key) },
                    onClearKey = { viewModel.clearApiKey(AiProvider.GEMINI) },
                    onOpenHub = viewModel::openProviderHub,
                    onBack = viewModel::navigateBackFromProvider
                )

                AiProvider.OPENAI -> OpenAiView(
                    config = cfg,
                    hasStoredKey = uiState.hasOpenAiKey,
                    initialKey = viewModel.readStoredApiKey(AiProvider.OPENAI),
                    availableModels = modelList,
                    isRefreshingModel = uiState.isRefreshingModel,
                    isRunning = uiState.isRunning,
                    onAutoModelSelected = { viewModel.setAutoModelEnabled(true, AiProvider.OPENAI) },
                    onManualModelSelected = { model -> viewModel.selectManualModel(model, AiProvider.OPENAI) },
                    onRefreshModel = { key -> viewModel.refreshModelFromApi(AiProvider.OPENAI, key) },
                    onBatchSizeSelected = { size -> viewModel.setBatchSize(size, AiProvider.OPENAI) },
                    onBatchDelaySelected = { ms -> viewModel.setBatchDelayMs(ms, AiProvider.OPENAI) },
                    onScriptSetNameToggled = { enabled ->
                        viewModel.setScriptSetNameEnabled(enabled, AiProvider.OPENAI)
                    },
                    onProofreadingToggled = { enabled ->
                        viewModel.setProofreadingEnabled(enabled, AiProvider.OPENAI)
                    },
                    onAutoGlossaryToggled = { enabled ->
                        viewModel.setAutoGlossaryEnabled(enabled, AiProvider.OPENAI)
                    },
                    onSaveAndActivate = { key -> viewModel.saveApiKey(AiProvider.OPENAI, key) },
                    onClearKey = { viewModel.clearApiKey(AiProvider.OPENAI) },
                    onOpenHub = viewModel::openProviderHub,
                    onBack = viewModel::navigateBackFromProvider
                )
            }
        }

        ProviderRoute.None -> {
            Scaffold(
                modifier = Modifier
                    .fillMaxSize()
                    .background(SlateBg),
                containerColor = SlateBg,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = {
                    SnackbarHost(hostState = snackbarHostState) { data ->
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
                },
                bottomBar = {
                    if (uiState.mode == ScreenMode.WORKSPACE) {
                        SharedToolsBottomBar(
                            glossaryCount = uiState.glossary.size,
                            tmCount = uiState.tmCount,
                            logIssueCount = uiState.logIssueCount,
                            logsCount = uiState.logs.size,
                            onOpenGlossary = { activeSharedTool = SharedToolSheet.GLOSSARY },
                            onOpenQuality = { activeSharedTool = SharedToolSheet.QUALITY_MEMORY },
                            onOpenLogs = { activeSharedTool = SharedToolSheet.LOGS }
                        )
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
                                Column(modifier = Modifier.fillMaxSize()) {
                                    StickyOpaqueHeader(
                                        activeProvider = uiState.activeProvider,
                                        hasApiKey = uiState.hasApiKey,
                                        selectedModel = uiState.selectedModel,
                                        isLocalAiReady = uiState.localAiState.isReady,
                                        onApiKeyClick = viewModel::openActiveProviderPage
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
                                Column(modifier = Modifier.fillMaxSize()) {
                                    StickyOpaqueHeader(
                                        activeProvider = uiState.activeProvider,
                                        hasApiKey = uiState.hasApiKey,
                                        selectedModel = uiState.selectedModel,
                                        isLocalAiReady = uiState.localAiState.isReady,
                                        onApiKeyClick = viewModel::openActiveProviderPage
                                    )
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .weight(1f)
                                            .verticalScroll(rememberScrollState())
                                            .padding(horizontal = 16.dp, vertical = 16.dp)
                                            .widthIn(max = 600.dp)
                                            .align(Alignment.CenterHorizontally),
                                        verticalArrangement = Arrangement.spacedBy(14.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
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
                                        Surface(
                                            shape = RoundedCornerShape(14.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(
                                                text = stringResource(R.string.auto_protection_hint),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            ScreenMode.WORKSPACE -> {
                                Column(modifier = Modifier.fillMaxSize()) {
                                    StickyOpaqueHeader(
                                        hasApiKey = uiState.hasApiKey,
                                        activeProvider = uiState.activeProvider,
                                        selectedModel = uiState.selectedModel,
                                        isLocalAiReady = uiState.localAiState.isReady,
                                        onApiKeyClick = viewModel::openActiveProviderPage
                                    )

                                    LazyColumn(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .weight(1f),
                                        contentPadding = PaddingValues(
                                            start = 16.dp,
                                            end = 16.dp,
                                            top = 14.dp,
                                            bottom = 24.dp
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        item(key = "controls") {
                                            ControlsBarCard(
                                                uiState = uiState,
                                                isProviderReady = isActiveProviderReady,
                                                onSwitchProviderClick = viewModel::openProviderHub,
                                                onOpenProviderSettingsClick = viewModel::openActiveProviderPage,
                                                onArabicDialectSelected = viewModel::setArabicDialect,
                                                onLanguageSelected = viewModel::setTargetLanguage,
                                                onAutoDownloadToggled = { enabled ->
                                                    viewModel.setAutoDownload(enabled) {
                                                        outputFolderPickerLauncher.launch(null)
                                                    }
                                                },
                                                onPickOutputFolder = {
                                                    outputFolderPickerLauncher.launch(null)
                                                },
                                                onKeepAwakeToggled = viewModel::setKeepAwakeInBackground,
                                                onRequestBatterySettings = {
                                                    val opened = runCatching {
                                                        context.startActivity(
                                                            Intent(
                                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                                Uri.fromParts("package", context.packageName, null)
                                                            )
                                                        )
                                                    }.isSuccess || runCatching {
                                                        context.startActivity(
                                                            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                                        )
                                                    }.isSuccess
                                                    if (!opened) {
                                                        AppRuntime.emitMessage(batterySettingsUnavailableMsg)
                                                    }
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

                                        item(key = "queue_title") {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(top = 4.dp, start = 4.dp, end = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Text(
                                                    text = "${stringResource(R.string.queue_header)} (${uiState.selectedFilesCount}/${uiState.visibleQueueFiles.count { it.isSupported }})",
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

                                        if (uiState.visibleQueueFiles.isEmpty() && uiState.skippedCount > 0) {
                                            item(key = "queue_empty_skipped") {
                                                Surface(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .testTag("queue_all_skipped_notice"),
                                                    shape = RoundedCornerShape(16.dp),
                                                    color = MaterialTheme.colorScheme.surfaceContainerLow
                                                ) {
                                                    Column(
                                                        modifier = Modifier.padding(16.dp),
                                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                                    ) {
                                                        Text(
                                                            text = "لا توجد ملفات تحتوي على نصوص للاعب",
                                                            style = MaterialTheme.typography.titleSmall,
                                                            color = MaterialTheme.colorScheme.onSurface
                                                        )
                                                        Text(
                                                            text = "تم إخفاء ${uiState.skippedCount} ملفاً فارغاً من القائمة تلقائياً، وتبقى محفوظة داخلياً عند التصدير كـ ZIP.",
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                            }
                                        }

                                        items(
                                            items = uiState.visibleQueueFiles,
                                            key = { it.filePath }
                                        ) { entity ->
                                            FileQueueItemCard(
                                                entity = entity,
                                                isBusy = uiState.isRunning,
                                                onToggleSelected = { checked ->
                                                    viewModel.toggleFileSelection(entity.filePath, checked)
                                                },
                                                onDownloadJson = {
                                                    pendingSingleExportPath = entity.filePath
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
                                                onRescan = { viewModel.rescanFile(entity) },
                                                onReviewEdit = { viewModel.openReviewForFile(entity) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Shared Tool Bottom Sheets (Glossary / Local Quality & Memory / Diagnostic Logs)
    activeSharedTool?.let { tool ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { activeSharedTool = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .navigationBarsPadding()
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = when (tool) {
                        SharedToolSheet.GLOSSARY -> stringResource(R.string.glossary_panel_title)
                        SharedToolSheet.QUALITY_MEMORY -> stringResource(R.string.local_quality_panel_title)
                        SharedToolSheet.LOGS -> stringResource(R.string.logs_panel_title)
                    },
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                when (tool) {
                    SharedToolSheet.GLOSSARY -> GlossaryManagerContent(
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

                    SharedToolSheet.QUALITY_MEMORY -> LocalQualitySettingsContent(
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
                        onAddPresetPostRules = viewModel::addPresetPostRules,
                        onTogglePostRule = viewModel::togglePostRule,
                        onDeletePostRule = viewModel::deletePostRule,
                        onClearPostRules = viewModel::clearPostRules
                    )

                    SharedToolSheet.LOGS -> DiagnosticLogsContent(
                        logs = uiState.logs,
                        onClearLogs = viewModel::clearLogs
                    )
                }
            }
        }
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
            onClose = viewModel::closeReviewScreen,
            extractionFilter = uiState.extractionFilter
        )
    }
}

@Composable
private fun StickyOpaqueHeader(
    hasApiKey: Boolean,
    activeProvider: AiProvider,
    selectedModel: String,
    isLocalAiReady: Boolean,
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
                isLocalAiReady = isLocalAiReady,
                onApiKeyClick = onApiKeyClick,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun SharedToolsBottomBar(
    glossaryCount: Int,
    tmCount: Int,
    logIssueCount: Int,
    logsCount: Int,
    onOpenGlossary: () -> Unit,
    onOpenQuality: () -> Unit,
    onOpenLogs: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 640.dp)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BottomToolTab(
                        icon = Icons.Outlined.Book,
                        label = stringResource(R.string.bottom_tool_glossary),
                        badgeText = if (glossaryCount > 0) "$glossaryCount" else null,
                        badgeColor = StatusCompleted,
                        badgeBg = StatusTranslating.copy(alpha = 0.16f),
                        testTag = "bottom_tool_glossary",
                        onClick = onOpenGlossary,
                        modifier = Modifier.weight(1f)
                    )
                    BottomToolTab(
                        icon = Icons.Outlined.AutoFixHigh,
                        label = stringResource(R.string.bottom_tool_quality),
                        badgeText = if (tmCount > 0) "$tmCount" else null,
                        badgeColor = MaterialTheme.colorScheme.primary,
                        badgeBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        testTag = "bottom_tool_quality",
                        onClick = onOpenQuality,
                        modifier = Modifier.weight(1f)
                    )
                    BottomToolTab(
                        icon = Icons.Outlined.Terminal,
                        label = stringResource(R.string.bottom_tool_logs),
                        badgeText = when {
                            logIssueCount > 0 -> "$logIssueCount"
                            logsCount > 0 -> "$logsCount"
                            else -> null
                        },
                        badgeColor = if (logIssueCount > 0) StatusError else StatusWarning,
                        badgeBg = if (logIssueCount > 0) StatusErrorBg else MaterialTheme.colorScheme.surfaceVariant,
                        testTag = "bottom_tool_logs",
                        onClick = onOpenLogs,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun BottomToolTab(
    icon: ImageVector,
    label: String,
    badgeText: String?,
    badgeColor: androidx.compose.ui.graphics.Color,
    badgeBg: androidx.compose.ui.graphics.Color,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            if (badgeText != null) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeBg
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeColor,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                    )
                }
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

private fun fallbackConfig(provider: AiProvider, uiState: TranslatorUiState): ProviderConfig =
    ProviderConfig(
        provider = provider,
        isConfigured = when (provider) {
            AiProvider.GEMINI -> uiState.hasGeminiKey
            AiProvider.OPENAI -> uiState.hasOpenAiKey
            AiProvider.LOCAL_AI -> uiState.localAiState.isReady
            AiProvider.LOCAL, AiProvider.STANDARD -> true
        },
        selectedModel = SecureApiKeyStore.defaultModelFor(provider),
        autoModelEnabled = true,
        isModelFallback = false,
        batchSize = if (provider == AiProvider.LOCAL_AI) 1 else SecureApiKeyStore.DEFAULT_BATCH_SIZE,
        batchDelayMs = if (provider == AiProvider.LOCAL || provider == AiProvider.LOCAL_AI) 0L
        else SecureApiKeyStore.DEFAULT_BATCH_DELAY_MS,
        scriptSetNameEnabled = false,
        proofreadingEnabled = false,
        autoGlossaryEnabled = provider.requiresApiKey
    )
