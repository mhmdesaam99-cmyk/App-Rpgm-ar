package com.example.ui.providers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AiProvider
import com.example.data.ProviderConfig
import com.example.ui.theme.MonoCodeFamily

@Composable
fun GeminiView(
    config: ProviderConfig,
    hasStoredKey: Boolean,
    initialKey: String,
    availableModels: List<String>,
    isRefreshingModel: Boolean,
    isRunning: Boolean,
    onAutoModelSelected: () -> Unit,
    onManualModelSelected: (String) -> Unit,
    onRefreshModel: (String) -> Unit,
    onBatchSizeSelected: (Int) -> Unit,
    onBatchDelaySelected: (Long) -> Unit,
    onScriptSetNameToggled: (Boolean) -> Unit,
    onProofreadingToggled: (Boolean) -> Unit,
    onAutoGlossaryToggled: (Boolean) -> Unit,
    onSaveAndActivate: (String) -> Unit,
    onClearKey: () -> Unit,
    onOpenHub: () -> Unit,
    onBack: () -> Unit
) {
    CloudAiProviderPage(
        provider = AiProvider.GEMINI,
        title = stringResource(R.string.provider_page_gemini_title),
        subtitle = stringResource(R.string.provider_page_gemini_sub),
        activateButtonText = stringResource(R.string.provider_activate_gemini),
        config = config,
        hasStoredKey = hasStoredKey,
        initialKey = initialKey,
        availableModels = availableModels,
        isRefreshingModel = isRefreshingModel,
        isRunning = isRunning,
        onAutoModelSelected = onAutoModelSelected,
        onManualModelSelected = onManualModelSelected,
        onRefreshModel = onRefreshModel,
        onBatchSizeSelected = onBatchSizeSelected,
        onBatchDelaySelected = onBatchDelaySelected,
        onScriptSetNameToggled = onScriptSetNameToggled,
        onProofreadingToggled = onProofreadingToggled,
        onAutoGlossaryToggled = onAutoGlossaryToggled,
        onSaveAndActivate = onSaveAndActivate,
        onClearKey = onClearKey,
        onOpenHub = onOpenHub,
        onBack = onBack
    )
}

@Composable
fun OpenAiView(
    config: ProviderConfig,
    hasStoredKey: Boolean,
    initialKey: String,
    availableModels: List<String>,
    isRefreshingModel: Boolean,
    isRunning: Boolean,
    onAutoModelSelected: () -> Unit,
    onManualModelSelected: (String) -> Unit,
    onRefreshModel: (String) -> Unit,
    onBatchSizeSelected: (Int) -> Unit,
    onBatchDelaySelected: (Long) -> Unit,
    onScriptSetNameToggled: (Boolean) -> Unit,
    onProofreadingToggled: (Boolean) -> Unit,
    onAutoGlossaryToggled: (Boolean) -> Unit,
    onSaveAndActivate: (String) -> Unit,
    onClearKey: () -> Unit,
    onOpenHub: () -> Unit,
    onBack: () -> Unit
) {
    CloudAiProviderPage(
        provider = AiProvider.OPENAI,
        title = stringResource(R.string.provider_page_openai_title),
        subtitle = stringResource(R.string.provider_page_openai_sub),
        activateButtonText = stringResource(R.string.provider_activate_openai),
        config = config,
        hasStoredKey = hasStoredKey,
        initialKey = initialKey,
        availableModels = availableModels,
        isRefreshingModel = isRefreshingModel,
        isRunning = isRunning,
        onAutoModelSelected = onAutoModelSelected,
        onManualModelSelected = onManualModelSelected,
        onRefreshModel = onRefreshModel,
        onBatchSizeSelected = onBatchSizeSelected,
        onBatchDelaySelected = onBatchDelaySelected,
        onScriptSetNameToggled = onScriptSetNameToggled,
        onProofreadingToggled = onProofreadingToggled,
        onAutoGlossaryToggled = onAutoGlossaryToggled,
        onSaveAndActivate = onSaveAndActivate,
        onClearKey = onClearKey,
        onOpenHub = onOpenHub,
        onBack = onBack
    )
}

@Composable
private fun CloudAiProviderPage(
    provider: AiProvider,
    title: String,
    subtitle: String,
    activateButtonText: String,
    config: ProviderConfig,
    hasStoredKey: Boolean,
    initialKey: String,
    availableModels: List<String>,
    isRefreshingModel: Boolean,
    isRunning: Boolean,
    onAutoModelSelected: () -> Unit,
    onManualModelSelected: (String) -> Unit,
    onRefreshModel: (String) -> Unit,
    onBatchSizeSelected: (Int) -> Unit,
    onBatchDelaySelected: (Long) -> Unit,
    onScriptSetNameToggled: (Boolean) -> Unit,
    onProofreadingToggled: (Boolean) -> Unit,
    onAutoGlossaryToggled: (Boolean) -> Unit,
    onSaveAndActivate: (String) -> Unit,
    onClearKey: () -> Unit,
    onOpenHub: () -> Unit,
    onBack: () -> Unit
) {
    var keyInput by remember(provider, initialKey) { mutableStateOf(initialKey) }
    var visible by remember { mutableStateOf(false) }
    var modelDropdownExpanded by remember { mutableStateOf(false) }
    val modelOptions = remember(availableModels, config.selectedModel) {
        (availableModels + listOf(config.selectedModel)).filter { it.isNotBlank() }.distinct()
    }

    val trimmedKey = keyInput.trim()
    val prefixMismatchHint = when {
        provider == AiProvider.GEMINI && trimmedKey.startsWith("sk-") ->
            stringResource(R.string.api_key_mismatch_openai_on_gemini)
        provider == AiProvider.OPENAI && trimmedKey.startsWith("AIza") ->
            stringResource(R.string.api_key_mismatch_gemini_on_openai)
        else -> null
    }

    ProviderScreenScaffold(
        title = title,
        subtitle = subtitle,
        onBack = onBack,
        onOpenHub = onOpenHub,
        primaryButtonText = activateButtonText,
        primaryButtonTestTag = "save_api_key_button",
        onPrimaryClick = { onSaveAndActivate(keyInput) },
        secondaryFooterContent = if (hasStoredKey) {
            {
                OutlinedButton(
                    onClick = onClearKey,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .height(50.dp)
                        .testTag("clear_api_key_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = stringResource(R.string.api_key_clear),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        } else null
    ) {
        // Encrypted API Key Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("api_key_input"),
                    label = {
                        Text(
                            stringResource(
                                if (provider == AiProvider.GEMINI) R.string.api_key_input_label_gemini
                                else R.string.api_key_input_label_openai
                            )
                        )
                    },
                    placeholder = {
                        Text(
                            stringResource(
                                if (provider == AiProvider.GEMINI) R.string.api_key_input_placeholder_gemini
                                else R.string.api_key_input_placeholder_openai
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

                // Model selector + Refresh
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.model_mode_label_fmt, provider.shortBadge),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    TextButton(
                        onClick = { onRefreshModel(keyInput) },
                        enabled = !isRefreshingModel && keyInput.isNotBlank(),
                        modifier = Modifier.testTag("refresh_model_button")
                    ) {
                        if (isRefreshingModel) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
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

                Box(modifier = Modifier.fillMaxWidth()) {
                    Surface(
                        onClick = { modelDropdownExpanded = true },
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
                                    text = if (config.autoModelEnabled) {
                                        stringResource(R.string.model_auto_option)
                                    } else {
                                        stringResource(R.string.model_manual_label)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Text(
                                        text = config.selectedModel,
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
                        expanded = modelDropdownExpanded,
                        onDismissRequest = { modelDropdownExpanded = false },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.model_auto_option),
                                    color = if (config.autoModelEnabled) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface
                                )
                            },
                            onClick = {
                                modelDropdownExpanded = false
                                onAutoModelSelected()
                            }
                        )
                        modelOptions.forEach { modelId ->
                            val isSelected = !config.autoModelEnabled && config.selectedModel == modelId
                            DropdownMenuItem(
                                text = {
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Text(
                                            text = modelId,
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoCodeFamily),
                                            color = if (isSelected) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                },
                                onClick = {
                                    modelDropdownExpanded = false
                                    onManualModelSelected(modelId)
                                }
                            )
                        }
                    }
                }

                if (config.isModelFallback && config.autoModelEnabled) {
                    Text(
                        text = stringResource(R.string.model_fallback_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }
        }

        // AI-Only Advanced Options Card (strictly hidden on LOCAL / LOCAL_AI / STANDARD)
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.provider_ai_advanced_title),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.provider_ai_advanced_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                BatchSizeChipsRow(
                    batchSize = config.batchSize,
                    onBatchSizeSelected = onBatchSizeSelected
                )

                BatchDelayChipsRow(
                    batchDelayMs = config.batchDelayMs,
                    onBatchDelaySelected = onBatchDelaySelected
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                AiToggleOptionRow(
                    title = stringResource(R.string.toggle_script_setname_title),
                    subtitle = stringResource(R.string.toggle_script_setname_desc),
                    icon = null,
                    checked = config.scriptSetNameEnabled,
                    enabled = !isRunning,
                    testTag = "toggle_script_setname",
                    onCheckedChange = onScriptSetNameToggled
                )

                AiToggleOptionRow(
                    title = stringResource(R.string.toggle_proofread_title),
                    subtitle = stringResource(R.string.toggle_proofread_desc),
                    icon = Icons.Outlined.AutoAwesome,
                    checked = config.proofreadingEnabled,
                    enabled = true,
                    testTag = "toggle_proofreading",
                    onCheckedChange = onProofreadingToggled
                )

                AiToggleOptionRow(
                    title = stringResource(R.string.toggle_auto_glossary_title),
                    subtitle = stringResource(R.string.toggle_auto_glossary_desc),
                    icon = Icons.Outlined.Book,
                    checked = config.autoGlossaryEnabled,
                    enabled = !isRunning,
                    testTag = "toggle_auto_glossary",
                    onCheckedChange = onAutoGlossaryToggled
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BatchSizeChipsRow(
    batchSize: Int,
    onBatchSizeSelected: (Int) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.batch_size_label),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(10, 15, 20, 30).forEach { size ->
                val selected = batchSize == size
                Surface(
                    onClick = { onBatchSizeSelected(size) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        1.dp,
                        if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant
                    ),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("batch_size_$size")
                ) {
                    Text(
                        text = "$size",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BatchDelayChipsRow(
    batchDelayMs: Long,
    onBatchDelaySelected: (Long) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.batch_delay_label),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(500L to "0.5", 1000L to "1", 2000L to "2", 4000L to "4").forEach { (ms, label) ->
                val selected = batchDelayMs == ms
                Surface(
                    onClick = { onBatchDelaySelected(ms) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        1.dp,
                        if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant
                    ),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("batch_delay_$ms")
                ) {
                    Text(
                        text = stringResource(R.string.batch_delay_value_fmt, label),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun AiToggleOptionRow(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    checked: Boolean,
    enabled: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = MaterialTheme.colorScheme.primary),
            modifier = Modifier.testTag(testTag)
        )
    }
}
