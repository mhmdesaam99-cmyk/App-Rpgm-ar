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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.FileQueueEntity
import com.example.ui.theme.ElectricTeal
import com.example.ui.theme.SlateBg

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
        // Proceed starting translation whether granted or denied (service runs safely either way)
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

    // SAF Launchers (zero broad storage permissions)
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

    val zipExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            viewModel.exportAllAsZip(uri)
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
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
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
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 20.dp, vertical = 20.dp),
                            verticalArrangement = Arrangement.spacedBy(20.dp)
                        ) {
                            AppHeader(
                                hasApiKey = uiState.hasApiKey,
                                selectedModel = uiState.selectedModel,
                                onApiKeyClick = viewModel::openApiKeySheet
                            )
                            Box(
                                modifier = Modifier.weight(1f),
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
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 20.dp, vertical = 20.dp),
                            verticalArrangement = Arrangement.spacedBy(20.dp)
                        ) {
                            AppHeader(
                                hasApiKey = uiState.hasApiKey,
                                selectedModel = uiState.selectedModel,
                                onApiKeyClick = viewModel::openApiKeySheet
                            )
                            Box(
                                modifier = Modifier.weight(1f),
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
                                    }
                                )
                            }
                        }
                    }

                    ScreenMode.WORKSPACE -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 16.dp,
                                bottom = 32.dp
                            ),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            item(key = "header") {
                                AppHeader(
                                    hasApiKey = uiState.hasApiKey,
                                    selectedModel = uiState.selectedModel,
                                    onApiKeyClick = viewModel::openApiKeySheet
                                )
                            }

                            item(key = "controls") {
                                ControlsBarCard(
                                    uiState = uiState,
                                    onLanguageSelected = viewModel::setTargetLanguage,
                                    onBatchDelaySelected = viewModel::setBatchDelayMs,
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

                            item(key = "queue_title") {
                                Text(
                                    text = stringResource(R.string.queue_header),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp, start = 4.dp)
                                )
                            }

                            items(
                                items = uiState.files,
                                key = { it.filePath }
                            ) { entity ->
                                FileQueueItemCard(
                                    entity = entity,
                                    isBusy = uiState.isRunning,
                                    onDownloadJson = {
                                        pendingSingleExport = entity
                                        singleFileExportLauncher.launch(entity.fileName)
                                    },
                                    onRetry = {
                                        runWithNotificationPermission {
                                            viewModel.retrySingleFile(entity.filePath)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (uiState.showApiKeySheet) {
        ApiKeyBottomSheet(
            initialKey = viewModel.readStoredApiKey(),
            selectedModel = uiState.selectedModel,
            isModelFallback = uiState.isModelFallback,
            isRefreshingModel = uiState.isRefreshingModel,
            onRefreshModel = { typedKey -> viewModel.refreshModelFromApi(typedKey) },
            onSave = viewModel::saveApiKey,
            onClear = viewModel::clearApiKey,
            onDismiss = viewModel::dismissApiKeySheet
        )
    }

    if (uiState.showResetDialog) {
        ResetConfirmationDialog(
            onConfirm = viewModel::confirmResetAndClearAll,
            onDismiss = viewModel::dismissResetDialog
        )
    }
}
