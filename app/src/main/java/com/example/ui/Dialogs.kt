package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.OfflineBolt
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.GlossaryEntry
import com.example.data.GlossaryGender
import com.example.data.LocalAiRunMode
import com.example.data.LocalAiUiState
import com.example.engine.BuiltInRpgGlossary
import com.example.engine.LocalModelState
import com.example.engine.LocalTranslatorEngine
import com.example.engine.StandardTranslatorEngine
import com.example.ui.theme.MonoCodeFamily
import com.example.ui.theme.StatusCompleted
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusWarning

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApiKeyBottomSheet(
    activeProvider: com.example.data.AiProvider,
    hasGeminiKey: Boolean,
    hasOpenAiKey: Boolean,
    initialKeyProvider: (com.example.data.AiProvider) -> String,
    selectedModel: String,
    autoModelEnabled: Boolean,
    availableModels: List<String>,
    isModelFallback: Boolean,
    isRefreshingModel: Boolean,
    localSourceLanguage: String,
    targetLanguageCode: String,
    builtInRpgGlossaryEnabled: Boolean,
    localModelState: LocalModelState,
    localAiState: LocalAiUiState,
    onLocalAiRunModeSelected: (LocalAiRunMode) -> Unit,
    onImportLocalAiModel: () -> Unit,
    onCancelLocalAiImport: () -> Unit,
    onDeleteLocalAiModel: () -> Unit,
    onLocalAiServerUrlChanged: (String) -> Unit,
    onTestLocalAiServer: (String) -> Unit,
    onLocalAiQuickTest: () -> Unit,
    onLocalSourceLanguageSelected: (String) -> Unit,
    onBuiltInGlossaryToggled: (Boolean) -> Unit,
    onDownloadLocalModel: () -> Unit,
    onDeleteLocalModel: () -> Unit,
    onRefreshLocalModelStatus: () -> Unit,
    onProviderSelected: (com.example.data.AiProvider) -> Unit,
    onAutoModelSelected: (com.example.data.AiProvider) -> Unit,
    onManualModelSelected: (com.example.data.AiProvider, String) -> Unit,
    onRefreshModel: (com.example.data.AiProvider, String) -> Unit,
    onSave: (com.example.data.AiProvider, String) -> Unit,
    onClear: (com.example.data.AiProvider) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var keyInput by remember(activeProvider) { mutableStateOf(initialKeyProvider(activeProvider)) }
    var visible by remember { mutableStateOf(false) }
    var modelDropdownExpanded by remember { mutableStateOf(false) }
    var sourceLangDropdownExpanded by remember { mutableStateOf(false) }

    val modelOptions = remember(availableModels, selectedModel) {
        (availableModels + listOf(selectedModel)).filter { it.isNotBlank() }.distinct()
    }

    val trimmedKey = keyInput.trim()
    val prefixMismatchHint = when {
        activeProvider == com.example.data.AiProvider.GEMINI && trimmedKey.startsWith("sk-") ->
            stringResource(R.string.api_key_mismatch_openai_on_gemini)
        activeProvider == com.example.data.AiProvider.OPENAI && trimmedKey.startsWith("AIza") ->
            stringResource(R.string.api_key_mismatch_gemini_on_openai)
        else -> null
    }
    val hasStoredForActive = when (activeProvider) {
        com.example.data.AiProvider.GEMINI -> hasGeminiKey
        com.example.data.AiProvider.OPENAI -> hasOpenAiKey
        com.example.data.AiProvider.STANDARD,
        com.example.data.AiProvider.LOCAL,
        com.example.data.AiProvider.LOCAL_AI -> false
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = when (activeProvider) {
                        com.example.data.AiProvider.LOCAL_AI -> Icons.Outlined.Psychology
                        com.example.data.AiProvider.LOCAL -> Icons.Outlined.OfflineBolt
                        com.example.data.AiProvider.STANDARD -> Icons.Outlined.Translate
                        else -> Icons.Outlined.Key
                    },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
                Text(
                    text = stringResource(R.string.api_key_sheet_title),
                    style = MaterialTheme.typography.titleLarge
                )
            }

            Text(
                text = stringResource(R.string.api_key_sheet_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // 2x2 Provider Switcher Grid (Local | Standard Free, Gemini | OpenAI)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.api_provider_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                val rows = com.example.data.AiProvider.entries.chunked(2)
                rows.forEach { rowProviders ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowProviders.forEach { provider ->
                            val isSelected = activeProvider == provider
                            val hasReadyForProvider = when (provider) {
                                com.example.data.AiProvider.GEMINI -> hasGeminiKey
                                com.example.data.AiProvider.OPENAI -> hasOpenAiKey
                                com.example.data.AiProvider.LOCAL_AI -> localAiState.isReady
                                com.example.data.AiProvider.STANDARD, com.example.data.AiProvider.LOCAL -> true
                            }
                            Surface(
                                onClick = { onProviderSelected(provider) },
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .minimumInteractiveComponentSize()
                                    .testTag("provider_option_${provider.rawValue}")
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = when (provider) {
                                            com.example.data.AiProvider.LOCAL -> "محلي مستقل"
                                            com.example.data.AiProvider.LOCAL_AI -> "AI محلي"
                                            com.example.data.AiProvider.STANDARD -> "بدون AI"
                                            else -> provider.shortBadge
                                        },
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                        else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = stringResource(
                                            when {
                                                provider == com.example.data.AiProvider.LOCAL_AI -> R.string.api_provider_status_local_ai
                                                provider == com.example.data.AiProvider.LOCAL -> R.string.api_provider_status_local
                                                !provider.requiresApiKey -> R.string.api_provider_status_free
                                                hasReadyForProvider -> R.string.api_provider_status_saved
                                                else -> R.string.api_provider_status_empty
                                            }
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (hasReadyForProvider) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (activeProvider == com.example.data.AiProvider.LOCAL_AI) {
                LocalAiSettingsPanel(
                    state = localAiState,
                    onRunModeSelected = onLocalAiRunModeSelected,
                    onImportModelClick = onImportLocalAiModel,
                    onCancelImportClick = onCancelLocalAiImport,
                    onDeleteModelConfirmed = onDeleteLocalAiModel,
                    onServerUrlChanged = onLocalAiServerUrlChanged,
                    onTestServerClick = onTestLocalAiServer,
                    onQuickTestClick = onLocalAiQuickTest
                )
            } else if (activeProvider == com.example.data.AiProvider.LOCAL) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.local_mode_card_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = stringResource(R.string.local_mode_card_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        // Source language selector dropdown
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.local_source_language_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            Box {
                                Surface(
                                    onClick = { sourceLangDropdownExpanded = true },
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("local_source_lang_dropdown")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = LocalTranslatorEngine.sourceLanguageLabel(localSourceLanguage),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Icon(
                                            imageVector = Icons.Outlined.ArrowDropDown,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                DropdownMenu(
                                    expanded = sourceLangDropdownExpanded,
                                    onDismissRequest = { sourceLangDropdownExpanded = false },
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                ) {
                                    LocalTranslatorEngine.SOURCE_LANGUAGE_OPTIONS.forEach { opt ->
                                        DropdownMenuItem(
                                            text = { Text(opt.arabicLabel) },
                                            onClick = {
                                                sourceLangDropdownExpanded = false
                                                onLocalSourceLanguageSelected(opt.code)
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        // Live ML Kit language pack status & controls
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${stringResource(R.string.local_model_pair_title)}: ${localSourceLanguage.uppercase()} ← ${targetLanguageCode.uppercase()}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    IconButton(
                                        onClick = onRefreshLocalModelStatus,
                                        modifier = Modifier.testTag("refresh_local_model_status_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Refresh,
                                            contentDescription = stringResource(R.string.local_model_action_refresh),
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }

                                val (statusText, statusColor) = when (localModelState) {
                                    LocalModelState.Unknown ->
                                        stringResource(R.string.local_model_status_unknown) to MaterialTheme.colorScheme.onSurfaceVariant
                                    LocalModelState.Downloaded ->
                                        stringResource(R.string.local_model_status_downloaded) to StatusCompleted
                                    LocalModelState.NotDownloaded ->
                                        stringResource(R.string.local_model_status_not_downloaded) to StatusWarning
                                    LocalModelState.Downloading ->
                                        stringResource(R.string.local_model_status_downloading) to MaterialTheme.colorScheme.primary
                                    is LocalModelState.Error ->
                                        stringResource(R.string.local_model_status_error_fmt, localModelState.message) to StatusError
                                }

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (localModelState is LocalModelState.Downloading) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp
                                        )
                                    } else if (localModelState is LocalModelState.Downloaded) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = statusColor,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = statusColor
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (localModelState !is LocalModelState.Downloaded) {
                                        Button(
                                            onClick = onDownloadLocalModel,
                                            enabled = localModelState !is LocalModelState.Downloading,
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp)
                                                .testTag("download_local_model_button"),
                                            shape = RoundedCornerShape(10.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Download,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = stringResource(R.string.local_model_action_download),
                                                maxLines = 1
                                            )
                                        }
                                    } else {
                                        OutlinedButton(
                                            onClick = onDeleteLocalModel,
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp)
                                                .testTag("delete_local_model_button"),
                                            shape = RoundedCornerShape(10.dp),
                                            colors = ButtonDefaults.outlinedButtonColors(
                                                contentColor = MaterialTheme.colorScheme.error
                                            )
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.DeleteOutline,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(stringResource(R.string.local_model_action_delete))
                                        }
                                    }
                                }
                            }
                        }

                        // Built-in RPG Glossary toggle
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onBuiltInGlossaryToggled(!builtInRpgGlossaryEnabled) },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 10.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.local_builtin_glossary_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = stringResource(
                                        R.string.local_builtin_glossary_desc,
                                        BuiltInRpgGlossary.entries.size
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = builtInRpgGlossaryEnabled,
                                onCheckedChange = onBuiltInGlossaryToggled,
                                colors = SwitchDefaults.colors(
                                    checkedTrackColor = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier.testTag("builtin_rpg_glossary_switch")
                            )
                        }
                    }
                }
            } else if (!activeProvider.requiresApiKey) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.standard_mode_card_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = stringResource(R.string.standard_mode_card_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            } else {
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("api_key_input"),
                    label = {
                        Text(
                            stringResource(
                                if (activeProvider == com.example.data.AiProvider.GEMINI) {
                                    R.string.api_key_input_label_gemini
                                } else {
                                    R.string.api_key_input_label_openai
                                }
                            )
                        )
                    },
                    placeholder = {
                        Text(
                            stringResource(
                                if (activeProvider == com.example.data.AiProvider.GEMINI) {
                                    R.string.api_key_input_placeholder_gemini
                                } else {
                                    R.string.api_key_input_placeholder_openai
                                }
                            )
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoCodeFamily),
                    trailingIcon = {
                        IconButton(
                            onClick = { visible = !visible },
                            modifier = Modifier.testTag("api_key_visibility_toggle")
                        ) {
                            Icon(
                                imageVector = if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = stringResource(
                                    if (visible) R.string.api_key_hide else R.string.api_key_show
                                )
                            )
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                    )
                )

                if (prefixMismatchHint != null) {
                    Text(
                        text = prefixMismatchHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }

            // Model / Engine Selector Dropdown (not shown for AI محلي which has its own dual-mode panel)
            if (activeProvider != com.example.data.AiProvider.LOCAL_AI) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = when (activeProvider) {
                                com.example.data.AiProvider.LOCAL -> stringResource(R.string.local_mode_selector_label)
                                com.example.data.AiProvider.STANDARD -> stringResource(R.string.standard_engine_selector_label)
                                else -> stringResource(R.string.model_mode_label_fmt, activeProvider.shortBadge)
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (activeProvider.requiresApiKey) {
                            TextButton(
                                onClick = { onRefreshModel(activeProvider, keyInput) },
                                enabled = !isRefreshingModel && keyInput.isNotBlank(),
                                modifier = Modifier.testTag("refresh_model_button")
                            ) {
                                if (isRefreshingModel) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.model_refreshing))
                                } else {
                                    Icon(
                                        imageVector = Icons.Outlined.Refresh,
                                        contentDescription = stringResource(R.string.content_desc_refresh_model),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.model_refresh_action))
                                }
                            }
                        }
                    }

                    Box(modifier = Modifier.fillMaxWidth()) {
                        Surface(
                            onClick = { modelDropdownExpanded = true },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .testTag("model_dropdown_trigger")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (autoModelEnabled) {
                                            when (activeProvider) {
                                                com.example.data.AiProvider.LOCAL -> stringResource(R.string.local_mode_auto_option)
                                                com.example.data.AiProvider.STANDARD -> stringResource(R.string.standard_engine_auto_option)
                                                else -> stringResource(R.string.model_auto_option)
                                            }
                                        } else {
                                            stringResource(R.string.model_manual_label)
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Text(
                                            text = when (activeProvider) {
                                                com.example.data.AiProvider.LOCAL -> LocalTranslatorEngine.displayLabelFor(selectedModel)
                                                com.example.data.AiProvider.STANDARD -> StandardTranslatorEngine.displayLabelFor(selectedModel)
                                                else -> selectedModel
                                            },
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontFamily = MonoCodeFamily
                                            ),
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = Icons.Outlined.ArrowDropDown,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        DropdownMenu(
                            expanded = modelDropdownExpanded,
                            onDismissRequest = { modelDropdownExpanded = false },
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = when (activeProvider) {
                                            com.example.data.AiProvider.LOCAL -> stringResource(R.string.local_mode_auto_option)
                                            com.example.data.AiProvider.STANDARD -> stringResource(R.string.standard_engine_auto_option)
                                            else -> stringResource(R.string.model_auto_option)
                                        },
                                        color = if (autoModelEnabled) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                onClick = {
                                    modelDropdownExpanded = false
                                    onAutoModelSelected(activeProvider)
                                }
                            )
                            modelOptions.forEach { modelId ->
                                val isSelected = !autoModelEnabled && selectedModel == modelId
                                DropdownMenuItem(
                                    text = {
                                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                            Text(
                                                text = when (activeProvider) {
                                                    com.example.data.AiProvider.LOCAL -> LocalTranslatorEngine.displayLabelFor(modelId)
                                                    com.example.data.AiProvider.STANDARD -> StandardTranslatorEngine.displayLabelFor(modelId)
                                                    else -> modelId
                                                },
                                                style = MaterialTheme.typography.bodySmall.copy(
                                                    fontFamily = MonoCodeFamily
                                                ),
                                                color = if (isSelected) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    },
                                    onClick = {
                                        modelDropdownExpanded = false
                                        onManualModelSelected(activeProvider, modelId)
                                    }
                                )
                            }
                        }
                    }

                    if (activeProvider.requiresApiKey && isModelFallback && autoModelEnabled) {
                        Text(
                            text = stringResource(R.string.model_fallback_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
            }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = { onSave(activeProvider, keyInput) },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("save_api_key_button"),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        stringResource(
                            when (activeProvider) {
                                com.example.data.AiProvider.LOCAL_AI -> R.string.local_ai_activate_button
                                com.example.data.AiProvider.LOCAL -> R.string.local_activate_button
                                com.example.data.AiProvider.STANDARD -> R.string.standard_activate_button
                                else -> R.string.api_key_save
                            }
                        )
                    )
                }

                if (hasStoredForActive) {
                    OutlinedButton(
                        onClick = { onClear(activeProvider) },
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("clear_api_key_button"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.api_key_clear))
                    }
                }
            }
        }
    }
}

@Composable
fun EditGlossaryEntryDialog(
    entry: GlossaryEntry,
    onSave: (GlossaryEntry) -> Unit,
    onDismiss: () -> Unit
) {
    var arabicName by remember(entry) { mutableStateOf(entry.arabicName) }
    var gender by remember(entry) { mutableStateOf(entry.gender) }
    var hasAl by remember(entry) { mutableStateOf(entry.hasAl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.glossary_edit_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Text(
                        text = "${entry.key} (${entry.originalName})",
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoCodeFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(
                    value = arabicName,
                    onValueChange = {
                        arabicName = it
                        hasAl = it.trim().startsWith("ال")
                    },
                    label = { Text(stringResource(R.string.glossary_edit_arabic_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.glossary_edit_gender_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlossaryGender.entries.forEach { option ->
                            val selected = gender == option
                            Surface(
                                onClick = { gender = option },
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier.minimumInteractiveComponentSize()
                            ) {
                                Text(
                                    text = option.arabicLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { hasAl = !hasAl }
                ) {
                    Checkbox(
                        checked = hasAl,
                        onCheckedChange = { hasAl = it }
                    )
                    Text(
                        text = stringResource(R.string.glossary_edit_has_al),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = arabicName.trim().ifEmpty { entry.arabicName }
                    onSave(entry.copy(arabicName = trimmed, gender = gender, hasAl = hasAl))
                }
            ) {
                Text(stringResource(R.string.glossary_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
fun ResetConfirmationDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        icon = {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
        },
        title = { Text(stringResource(R.string.confirm_reset_title)) },
        text = {
            Text(
                text = stringResource(R.string.confirm_reset_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                modifier = Modifier.testTag("confirm_reset_button")
            ) {
                Text(stringResource(R.string.action_confirm_reset))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("cancel_reset_button")
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
fun ExitDuringRunDialog(
    onConfirmExit: () -> Unit,
    onStay: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onStay,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.confirm_exit_title)) },
        text = {
            Text(
                text = stringResource(R.string.confirm_exit_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirmExit,
                modifier = Modifier.testTag("confirm_exit_button")
            ) {
                Text(stringResource(R.string.action_exit_app))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onStay,
                modifier = Modifier.testTag("stay_in_app_button")
            ) {
                Text(stringResource(R.string.action_stay))
            }
        }
    )
}

@Composable
fun LocalModelRequiredDialog(
    sourceCode: String,
    targetCode: String,
    onDownloadAndStart: () -> Unit,
    onContinueDictOnly: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        icon = {
            Icon(
                imageVector = Icons.Outlined.OfflineBolt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = { Text(stringResource(R.string.local_prompt_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(
                        R.string.local_prompt_body,
                        sourceCode.uppercase(),
                        targetCode.uppercase()
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = onDownloadAndStart,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("local_prompt_download_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Download,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.local_prompt_download_and_start))
                }
                OutlinedButton(
                    onClick = onContinueDictOnly,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("local_prompt_dict_only_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(stringResource(R.string.local_prompt_dict_only))
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("local_prompt_cancel_button")
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
