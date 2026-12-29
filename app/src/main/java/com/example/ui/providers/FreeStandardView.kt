package com.example.ui.providers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AiProvider
import com.example.data.SecureApiKeyStore
import com.example.engine.StandardTranslatorEngine
import com.example.ui.theme.MonoCodeFamily
import com.example.ui.theme.StatusCompleted

/**
 * Dedicated settings page for Free Standard Translation (no AI).
 * Strictly hides API key fields, proofreading, and auto-glossary controls.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FreeStandardView(
    selectedModel: String,
    autoModelEnabled: Boolean,
    availableModels: List<String>,
    batchSize: Int,
    batchDelayMs: Long,
    onAutoModelSelected: () -> Unit,
    onManualModelSelected: (String) -> Unit,
    onBatchSizeSelected: (Int) -> Unit,
    onBatchDelaySelected: (Long) -> Unit,
    onActivate: () -> Unit,
    onOpenHub: () -> Unit,
    onBack: () -> Unit
) {
    var engineDropdownExpanded by remember { mutableStateOf(false) }
    val options = remember(availableModels, selectedModel) {
        (availableModels + listOf(selectedModel)).filter { it.isNotBlank() }.distinct()
    }

    ProviderScreenScaffold(
        title = stringResource(R.string.provider_page_standard_title),
        subtitle = stringResource(R.string.provider_page_standard_sub),
        onBack = onBack,
        onOpenHub = onOpenHub,
        primaryButtonText = stringResource(R.string.provider_activate_free),
        primaryButtonTestTag = "save_api_key_button",
        onPrimaryClick = onActivate
    ) {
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Translate,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.standard_mode_card_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = stringResource(R.string.standard_mode_card_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        // Standard engine selector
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
                Text(
                    text = stringResource(R.string.standard_engine_selector_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Box(modifier = Modifier.fillMaxWidth()) {
                    Surface(
                        onClick = { engineDropdownExpanded = true },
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
                                        stringResource(R.string.standard_engine_auto_option)
                                    } else {
                                        stringResource(R.string.model_manual_label)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Text(
                                        text = StandardTranslatorEngine.displayLabelFor(selectedModel),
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
                        expanded = engineDropdownExpanded,
                        onDismissRequest = { engineDropdownExpanded = false },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.standard_engine_auto_option),
                                    color = if (autoModelEnabled) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface
                                )
                            },
                            onClick = {
                                engineDropdownExpanded = false
                                onAutoModelSelected()
                            }
                        )
                        options.forEach { engineId ->
                            val isSelected = !autoModelEnabled && selectedModel == engineId
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = StandardTranslatorEngine.displayLabelFor(engineId),
                                        color = if (isSelected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                onClick = {
                                    engineDropdownExpanded = false
                                    onManualModelSelected(engineId)
                                }
                            )
                        }
                    }
                }
            }
        }

        // Control-code protection summary
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Shield,
                        contentDescription = null,
                        tint = StatusCompleted,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.provider_free_codes_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = stringResource(R.string.provider_free_codes_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Isolated Batch & Delay controls for avoiding rate limits on free engines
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
                Text(
                    text = stringResource(R.string.provider_free_batch_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )

                BatchSizeChipsRow(
                    batchSize = batchSize,
                    onBatchSizeSelected = onBatchSizeSelected,
                    recommendedMax = SecureApiKeyStore.recommendedMaxBatchSizeFor(AiProvider.STANDARD),
                    isStandardEngine = true
                )

                BatchDelayChipsRow(
                    batchDelayMs = batchDelayMs,
                    onBatchDelaySelected = onBatchDelaySelected
                )
            }
        }
    }
}
