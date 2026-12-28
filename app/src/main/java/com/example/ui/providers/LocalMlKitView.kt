package com.example.ui.providers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.TargetLanguage
import com.example.engine.BuiltInRpgGlossary
import com.example.engine.LocalModelState
import com.example.engine.LocalTranslatorEngine
import com.example.engine.PostCorrectionRule
import com.example.ui.LocalQualitySettingsContent
import com.example.ui.theme.MonoCodeFamily
import com.example.ui.theme.StatusCompleted
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusWarning

@Composable
fun LocalMlKitView(
    sourceLanguage: String,
    targetLanguage: TargetLanguage,
    selectedModel: String,
    autoModelEnabled: Boolean,
    availableModels: List<String>,
    builtInRpgGlossaryEnabled: Boolean,
    localModelState: LocalModelState,
    smartSplitEnabled: Boolean,
    arabicRefinerEnabled: Boolean,
    tmEnabled: Boolean,
    tmCount: Int,
    postRules: List<PostCorrectionRule>,
    isRunning: Boolean,
    onSourceLanguageSelected: (String) -> Unit,
    onTargetLanguageSelected: (TargetLanguage) -> Unit,
    onBuiltInGlossaryToggled: (Boolean) -> Unit,
    onDownloadLocalModel: () -> Unit,
    onDeleteLocalModel: () -> Unit,
    onRefreshLocalModelStatus: () -> Unit,
    onAutoModelSelected: () -> Unit,
    onManualModelSelected: (String) -> Unit,
    onSmartSplitToggled: (Boolean) -> Unit,
    onArabicRefinerToggled: (Boolean) -> Unit,
    onTmEnabledToggled: (Boolean) -> Unit,
    onExportTmTxt: () -> Unit,
    onImportTmTxt: () -> Unit,
    onClearTmConfirmed: () -> Unit,
    onImportPostRulesTxt: () -> Unit,
    onTogglePostRule: (String, Boolean) -> Unit,
    onDeletePostRule: (String) -> Unit,
    onClearPostRules: () -> Unit,
    onActivate: () -> Unit,
    onOpenHub: () -> Unit,
    onBack: () -> Unit
) {
    var sourceDropdownExpanded by remember { mutableStateOf(false) }
    var targetDropdownExpanded by remember { mutableStateOf(false) }
    var modeDropdownExpanded by remember { mutableStateOf(false) }
    val modeOptions = remember(availableModels, selectedModel) {
        (availableModels + listOf(selectedModel)).filter { it.isNotBlank() }.distinct()
    }

    ProviderScreenScaffold(
        title = stringResource(R.string.provider_page_local_title),
        subtitle = stringResource(R.string.provider_page_local_sub),
        onBack = onBack,
        onOpenHub = onOpenHub,
        primaryButtonText = stringResource(R.string.provider_activate_local),
        primaryButtonTestTag = "save_api_key_button",
        onPrimaryClick = onActivate
    ) {
        // Intro card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.24f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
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
            }
        }

        // Source & Target Languages + ML Kit pack card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.local_source_language_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Box {
                        Surface(
                            onClick = { sourceDropdownExpanded = true },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("local_source_lang_dropdown")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = LocalTranslatorEngine.sourceLanguageLabel(sourceLanguage),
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
                            expanded = sourceDropdownExpanded,
                            onDismissRequest = { sourceDropdownExpanded = false },
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            LocalTranslatorEngine.SOURCE_LANGUAGE_OPTIONS.forEach { opt ->
                                DropdownMenuItem(
                                    text = { Text(opt.arabicLabel) },
                                    onClick = {
                                        sourceDropdownExpanded = false
                                        onSourceLanguageSelected(opt.code)
                                    }
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.provider_target_language_pair_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Box {
                        Surface(
                            onClick = { if (!isRunning) targetDropdownExpanded = true },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("local_target_lang_dropdown")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = targetLanguage.arabicLabel,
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
                            expanded = targetDropdownExpanded,
                            onDismissRequest = { targetDropdownExpanded = false },
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            TargetLanguage.entries.forEach { lang ->
                                DropdownMenuItem(
                                    text = { Text(lang.arabicLabel) },
                                    onClick = {
                                        targetDropdownExpanded = false
                                        onTargetLanguageSelected(lang)
                                    }
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Live ML Kit Language Pack status
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${stringResource(R.string.local_model_pair_title)}: ${sourceLanguage.uppercase()} ← ${targetLanguage.code.uppercase()}",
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
                            modifier = Modifier.size(20.dp),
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
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else if (localModelState is LocalModelState.Downloaded) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = statusColor
                    )
                }

                if (localModelState !is LocalModelState.Downloaded) {
                    Button(
                        onClick = onDownloadLocalModel,
                        enabled = localModelState !is LocalModelState.Downloading,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("download_local_model_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.local_model_action_download))
                    }
                } else {
                    OutlinedButton(
                        onClick = onDeleteLocalModel,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("delete_local_model_button"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.local_model_action_delete))
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Built-in RPG Glossary Toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onBuiltInGlossaryToggled(!builtInRpgGlossaryEnabled) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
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
                        colors = SwitchDefaults.colors(checkedTrackColor = MaterialTheme.colorScheme.primary),
                        modifier = Modifier.testTag("builtin_rpg_glossary_switch")
                    )
                }

                // Local operation mode selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.local_mode_selector_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Surface(
                            onClick = { modeDropdownExpanded = true },
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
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
                                            stringResource(R.string.local_mode_auto_option)
                                        } else {
                                            stringResource(R.string.model_manual_label)
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Text(
                                            text = LocalTranslatorEngine.displayLabelFor(selectedModel),
                                            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoCodeFamily),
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
                            expanded = modeDropdownExpanded,
                            onDismissRequest = { modeDropdownExpanded = false },
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(R.string.local_mode_auto_option),
                                        color = if (autoModelEnabled) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                onClick = {
                                    modeDropdownExpanded = false
                                    onAutoModelSelected()
                                }
                            )
                            modeOptions.forEach { modeId ->
                                val isSelected = !autoModelEnabled && selectedModel == modeId
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = LocalTranslatorEngine.displayLabelFor(modeId),
                                            color = if (isSelected) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurface
                                        )
                                    },
                                    onClick = {
                                        modeDropdownExpanded = false
                                        onManualModelSelected(modeId)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Embedded Local Quality Improvements Section (exclusively relevant here & in shared tools)
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AutoFixHigh,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.provider_local_quality_section),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                LocalQualitySettingsContent(
                    smartSplitEnabled = smartSplitEnabled,
                    arabicRefinerEnabled = arabicRefinerEnabled,
                    tmEnabled = tmEnabled,
                    tmCount = tmCount,
                    postRules = postRules,
                    isRunning = isRunning,
                    onSmartSplitToggled = onSmartSplitToggled,
                    onArabicRefinerToggled = onArabicRefinerToggled,
                    onTmEnabledToggled = onTmEnabledToggled,
                    onExportTmTxt = onExportTmTxt,
                    onImportTmTxt = onImportTmTxt,
                    onClearTmConfirmed = onClearTmConfirmed,
                    onImportPostRulesTxt = onImportPostRulesTxt,
                    onTogglePostRule = onTogglePostRule,
                    onDeletePostRule = onDeletePostRule,
                    onClearPostRules = onClearPostRules
                )
            }
        }
    }
}
