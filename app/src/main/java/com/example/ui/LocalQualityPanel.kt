package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.PostRuleImportPreview
import com.example.data.TranslatorDatabase
import com.example.engine.PostCorrectionRule
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.StatusWarningBg

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CollapsibleLocalQualityPanel(
    smartSplitEnabled: Boolean,
    arabicRefinerEnabled: Boolean,
    tmEnabled: Boolean,
    tmCount: Int,
    postRules: List<PostCorrectionRule>,
    isRunning: Boolean,
    onSmartSplitToggled: (Boolean) -> Unit,
    onArabicRefinerToggled: (Boolean) -> Unit,
    onTmEnabledToggled: (Boolean) -> Unit,
    onExportTmTxt: () -> Unit,
    onImportTmTxt: () -> Unit,
    onClearTmConfirmed: () -> Unit,
    onImportPostRulesTxt: () -> Unit,
    onAddPresetPostRules: () -> Unit = {},
    onTogglePostRule: (String, Boolean) -> Unit,
    onDeletePostRule: (String) -> Unit,
    onClearPostRules: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val enabledRulesCount = postRules.count { it.enabled }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("local_quality_panel"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("local_quality_panel_header"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoFixHigh,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.local_quality_panel_title),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "ذاكرة: $tmCount عبارة · قواعد مفعّلة: $enabledRulesCount/${postRules.size}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = stringResource(R.string.content_desc_expand_toggle),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(),
                exit = shrinkVertically()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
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
                        onAddPresetPostRules = onAddPresetPostRules,
                        onTogglePostRule = onTogglePostRule,
                        onDeletePostRule = onDeletePostRule,
                        onClearPostRules = onClearPostRules
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalQualitySettingsContent(
    smartSplitEnabled: Boolean,
    arabicRefinerEnabled: Boolean,
    tmEnabled: Boolean,
    tmCount: Int,
    postRules: List<PostCorrectionRule>,
    isRunning: Boolean,
    onSmartSplitToggled: (Boolean) -> Unit,
    onArabicRefinerToggled: (Boolean) -> Unit,
    onTmEnabledToggled: (Boolean) -> Unit,
    onExportTmTxt: () -> Unit,
    onImportTmTxt: () -> Unit,
    onClearTmConfirmed: () -> Unit,
    onImportPostRulesTxt: () -> Unit,
    onAddPresetPostRules: () -> Unit = {},
    onTogglePostRule: (String, Boolean) -> Unit,
    onDeletePostRule: (String) -> Unit,
    onClearPostRules: () -> Unit
) {
    var showClearTmConfirm by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        QualityToggleRow(
            title = stringResource(R.string.toggle_local_smart_split_title),
            subtitle = stringResource(R.string.toggle_local_smart_split_desc),
            checked = smartSplitEnabled,
            enabled = !isRunning,
            testTag = "switch_local_smart_split",
            onCheckedChange = onSmartSplitToggled
        )

                    QualityToggleRow(
                        title = stringResource(R.string.toggle_local_arabic_refiner_title),
                        subtitle = stringResource(R.string.toggle_local_arabic_refiner_desc),
                        checked = arabicRefinerEnabled,
                        enabled = !isRunning,
                        testTag = "switch_local_arabic_refiner",
                        onCheckedChange = onArabicRefinerToggled
                    )

                    QualityToggleRow(
                        title = stringResource(R.string.toggle_local_tm_title),
                        subtitle = stringResource(R.string.toggle_local_tm_desc),
                        checked = tmEnabled,
                        enabled = !isRunning,
                        testTag = "switch_local_tm",
                        onCheckedChange = onTmEnabledToggled
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    // Translation Memory Backup & Status
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Memory,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.tm_section_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                        ) {
                            Text(
                                text = stringResource(R.string.tm_count_badge_fmt, tmCount),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }

                    if (tmCount >= TranslatorDatabase.TM_WARNING_THRESHOLD) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = StatusWarningBg,
                            border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.WarningAmber,
                                    contentDescription = null,
                                    tint = StatusWarning,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.tm_size_warning),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = StatusWarning
                                )
                            }
                        }
                    }

                    if (tmCount == 0) {
                        Text(
                            text = stringResource(R.string.tm_empty_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = onExportTmTxt,
                            enabled = tmCount > 0,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("tm_export_button")
                        ) {
                            Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.tm_action_export))
                        }
                        OutlinedButton(
                            onClick = onImportTmTxt,
                            enabled = !isRunning,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("tm_import_button")
                        ) {
                            Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.tm_action_import))
                        }
                        if (tmCount > 0) {
                            TextButton(
                                onClick = { showClearTmConfirm = true },
                                enabled = !isRunning,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("tm_clear_button")
                            ) {
                                Icon(
                                    Icons.Outlined.DeleteOutline,
                                    contentDescription = null,
                                    tint = StatusError,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(stringResource(R.string.tm_action_clear), color = StatusError)
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    // Post-Translation Correction Rules Section
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.post_rules_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.post_rules_format_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = onImportPostRulesTxt,
                            enabled = !isRunning,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("post_rules_import_button")
                        ) {
                            Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.post_rules_import_action))
                        }
                        OutlinedButton(
                            onClick = onAddPresetPostRules,
                            enabled = !isRunning,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("post_rules_add_presets_button")
                        ) {
                            Icon(Icons.Outlined.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.post_rules_add_presets))
                        }
                        if (postRules.isNotEmpty()) {
                            TextButton(
                                onClick = onClearPostRules,
                                enabled = !isRunning,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("post_rules_clear_button")
                            ) {
                                Text(stringResource(R.string.glossary_action_clear), color = StatusError)
                            }
                        }
                    }

                    if (postRules.isEmpty()) {
                        Text(
                            text = stringResource(R.string.post_rules_empty_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            postRules.forEach { rule ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Switch(
                                            checked = rule.enabled,
                                            onCheckedChange = { onTogglePostRule(rule.id, it) },
                                            enabled = !isRunning,
                                            colors = SwitchDefaults.colors(
                                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                                checkedTrackColor = MaterialTheme.colorScheme.primary
                                            )
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "${rule.wrongText}  ←  ${rule.rightText}",
                                                style = MaterialTheme.typography.bodySmall.copy(
                                                    fontWeight = if (rule.enabled) FontWeight.Medium else FontWeight.Normal
                                                ),
                                                color = if (rule.enabled) {
                                                    MaterialTheme.colorScheme.onSurface
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                }
                                            )
                                        }
                                        IconButton(
                                            onClick = { onDeletePostRule(rule.id) },
                                            enabled = !isRunning
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.DeleteOutline,
                                                contentDescription = stringResource(R.string.content_desc_delete_rule),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                        }
                    }
                }
            }
        }
    }


    if (showClearTmConfirm) {
        var typedConfirm by remember { mutableStateOf("") }
        val isConfirmed = typedConfirm.trim() == "مسح"
        AlertDialog(
            onDismissRequest = { showClearTmConfirm = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(stringResource(R.string.tm_clear_confirm_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.tm_clear_confirm_body_fmt, tmCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = typedConfirm,
                        onValueChange = { typedConfirm = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.tm_clear_confirm_input_label)) },
                        placeholder = { Text("مسح") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("tm_clear_confirm_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearTmConfirm = false
                        onClearTmConfirmed()
                    },
                    enabled = isConfirmed,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusError),
                    modifier = Modifier.testTag("tm_clear_confirm_button")
                ) {
                    Text(stringResource(R.string.tm_action_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearTmConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun QualityToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary
            ),
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
fun TmImportConflictDialog(
    onKeepUserEdited: () -> Unit,
    onReplaceUserEdited: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.tm_import_conflict_title)) },
        text = {
            Text(
                text = stringResource(R.string.tm_import_conflict_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = onKeepUserEdited,
                modifier = Modifier.testTag("tm_import_keep_user")
            ) {
                Text(stringResource(R.string.tm_import_keep_user_btn))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onReplaceUserEdited,
                    modifier = Modifier.testTag("tm_import_replace_user")
                ) {
                    Text(stringResource(R.string.tm_import_replace_user_btn), color = StatusWarning)
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        }
    )
}

@Composable
fun PostRulesImportPreviewDialog(
    preview: PostRuleImportPreview,
    onApply: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.post_rules_preview_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(
                        R.string.post_rules_preview_summary_fmt,
                        preview.rules.size,
                        preview.affectedEntriesCount
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (preview.skippedLines > 0) {
                    Text(
                        text = "تم تجاهل ${preview.skippedLines} سطراً غير صالح.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (preview.conflicts.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = StatusWarningBg,
                        border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "تنبيه تعارض (${preview.conflicts.size}):",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = StatusWarning
                            )
                            preview.conflicts.forEach { warn ->
                                Text(
                                    text = "• $warn",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = StatusWarning
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onApply,
                modifier = Modifier.testTag("post_rules_preview_apply")
            ) {
                Text(stringResource(R.string.post_rules_preview_apply_btn))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
