package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CodeOff
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ExtractionFilterConfig
import com.example.data.HideTagInlinePattern
import com.example.engine.EscapeCodeMasker
import com.example.ui.theme.StatusWarning

/**
 * Pre-upload extraction filter card placed directly before picking the `data` JSON folder.
 * Allows users to hide/mask RPG Maker tags (`\n`, `\c`, `\i`, `<...>`, etc.), choose the inline
 * token pattern, skip pure-tag lines, hide duplicates, clean line formatting, and opt into
 * sensitive `setName` script strings.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExtractionFilterCard(
    filter: ExtractionFilterConfig,
    onUpdate: ((ExtractionFilterConfig) -> ExtractionFilterConfig) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(true) }

    val summaryText = remember(filter) {
        if (filter.hideTags) {
            null
        } else {
            ""
        }
    }
    val previewMaskResult = remember(filter) {
        val formatted = filter.formatTextSafely(ExtractionFilterConfig.SAMPLE_PREVIEW_INPUT)
        if (filter.hideTags) {
            EscapeCodeMasker.maskWithFilter(formatted, filter)
        } else {
            EscapeCodeMasker.MaskedText(formatted, emptyList())
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("extraction_filter_card"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header row (always visible, toggles expand/collapse)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("extraction_filter_toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FilterList,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(10.dp)
                            .size(22.dp)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.extract_filter_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val subtitle = if (summaryText == null) {
                        stringResource(
                            R.string.extract_filter_summary_hidden_fmt,
                            filter.enabledCategoryCount(),
                            filter.inlinePattern.exampleToken
                        )
                    } else {
                        stringResource(R.string.extract_filter_summary_off)
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (filter.hideTags) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }

                IconButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.testTag("extraction_filter_expand_button")
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = stringResource(R.string.extract_filter_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

                    // Primary toggle: Hide tags before translation
                    FilterSwitchRow(
                        title = stringResource(R.string.extract_filter_hide_tags_title),
                        subtitle = stringResource(R.string.extract_filter_hide_tags_desc),
                        checked = filter.hideTags,
                        onCheckedChange = { enabled -> onUpdate { it.copy(hideTags = enabled) } },
                        testTag = "filter_hide_tags_switch"
                    )

                    AnimatedVisibility(visible = filter.hideTags) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.extract_filter_categories_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                TagCategoryChip(
                                    label = stringResource(R.string.extract_filter_cat_names),
                                    selected = filter.hideNamesAndVars,
                                    onClick = { onUpdate { it.copy(hideNamesAndVars = !it.hideNamesAndVars) } },
                                    testTag = "filter_cat_names"
                                )
                                TagCategoryChip(
                                    label = stringResource(R.string.extract_filter_cat_colors),
                                    selected = filter.hideColorsAndStyles,
                                    onClick = { onUpdate { it.copy(hideColorsAndStyles = !it.hideColorsAndStyles) } },
                                    testTag = "filter_cat_colors"
                                )
                                TagCategoryChip(
                                    label = stringResource(R.string.extract_filter_cat_flow),
                                    selected = filter.hideFlowAndWait,
                                    onClick = { onUpdate { it.copy(hideFlowAndWait = !it.hideFlowAndWait) } },
                                    testTag = "filter_cat_flow"
                                )
                                TagCategoryChip(
                                    label = stringResource(R.string.extract_filter_cat_speakers),
                                    selected = filter.hideSpeakerTags,
                                    onClick = { onUpdate { it.copy(hideSpeakerTags = !it.hideSpeakerTags) } },
                                    testTag = "filter_cat_speakers"
                                )
                                TagCategoryChip(
                                    label = stringResource(R.string.extract_filter_cat_plugins),
                                    selected = filter.hidePluginAndPlaceholders,
                                    onClick = {
                                        onUpdate { it.copy(hidePluginAndPlaceholders = !it.hidePluginAndPlaceholders) }
                                    },
                                    testTag = "filter_cat_plugins"
                                )
                                TagCategoryChip(
                                    label = stringResource(R.string.extract_filter_cat_newlines),
                                    selected = filter.hideNewlineEscapes,
                                    onClick = { onUpdate { it.copy(hideNewlineEscapes = !it.hideNewlineEscapes) } },
                                    testTag = "filter_cat_newlines"
                                )
                            }

                            Spacer(modifier = Modifier.height(2.dp))

                            Text(
                                text = stringResource(R.string.extract_filter_pattern_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                HideTagInlinePattern.entries.forEach { pattern ->
                                    FilterChip(
                                        selected = filter.inlinePattern == pattern,
                                        onClick = { onUpdate { it.copy(inlinePattern = pattern) } },
                                        label = {
                                            Text(
                                                text = pattern.label,
                                                style = MaterialTheme.typography.labelMedium
                                            )
                                        },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                                            selectedLabelColor = MaterialTheme.colorScheme.primary
                                        ),
                                        modifier = Modifier.testTag("filter_pattern_${pattern.rawValue}")
                                    )
                                }
                            }
                        }
                    }

                    // Live before/after tag preview
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CodeOff,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(R.string.extract_filter_preview_label),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            val protectedLabel = buildString {
                                if (previewMaskResult.fixedPrefix.isNotEmpty()) append(previewMaskResult.fixedPrefix)
                                if (previewMaskResult.fixedSuffix.isNotEmpty()) {
                                    if (isNotEmpty()) append("  …  ")
                                    append(previewMaskResult.fixedSuffix)
                                }
                            }
                            if (protectedLabel.isNotEmpty()) {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Text(
                                        text = stringResource(
                                            R.string.extract_filter_preview_protected_fmt,
                                            protectedLabel.replace("\n", " ↵ ")
                                        ),
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = previewMaskResult.text.replace("\n", " ↵ "),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    // Additional extraction options mirroring SaveEditOnline checklist
                    FilterCheckboxRow(
                        title = stringResource(R.string.extract_filter_hide_dup_title),
                        subtitle = stringResource(R.string.extract_filter_hide_dup_desc),
                        checked = filter.hideDuplicates,
                        onCheckedChange = { checked -> onUpdate { it.copy(hideDuplicates = checked) } },
                        testTag = "filter_hide_duplicates_checkbox"
                    )
                    FilterCheckboxRow(
                        title = stringResource(R.string.extract_filter_skip_pure_title),
                        subtitle = stringResource(R.string.extract_filter_skip_pure_desc),
                        checked = filter.skipPureTagLines,
                        onCheckedChange = { checked -> onUpdate { it.copy(skipPureTagLines = checked) } },
                        testTag = "filter_skip_pure_tags_checkbox"
                    )
                    FilterCheckboxRow(
                        title = stringResource(R.string.extract_filter_skip_arabic_title),
                        subtitle = stringResource(R.string.extract_filter_skip_arabic_desc),
                        checked = filter.skipAlreadyArabic,
                        onCheckedChange = { checked -> onUpdate { it.copy(skipAlreadyArabic = checked) } },
                        testTag = "filter_skip_arabic_checkbox"
                    )
                    FilterCheckboxRow(
                        title = stringResource(R.string.extract_filter_fix_format_title),
                        subtitle = stringResource(R.string.extract_filter_fix_format_desc),
                        checked = filter.fixLineFormatting,
                        onCheckedChange = { checked -> onUpdate { it.copy(fixLineFormatting = checked) } },
                        testTag = "filter_fix_formatting_checkbox"
                    )
                    FilterCheckboxRow(
                        title = stringResource(R.string.extract_filter_scripts_title),
                        subtitle = stringResource(R.string.extract_filter_scripts_desc),
                        checked = filter.includeScripts,
                        onCheckedChange = { checked -> onUpdate { it.copy(includeScripts = checked) } },
                        isWarning = true,
                        testTag = "filter_include_scripts_checkbox"
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = onReset,
                            modifier = Modifier.testTag("filter_reset_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.RestartAlt,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.extract_filter_reset),
                                modifier = Modifier.padding(start = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TagCategoryChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall
            )
        },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
            selectedLabelColor = MaterialTheme.colorScheme.primary
        ),
        modifier = Modifier.testTag(testTag)
    )
}

@Composable
private fun FilterSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun FilterCheckboxRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    isWarning: Boolean = false,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(top = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (isWarning) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = StatusWarning,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = if (isWarning && checked) StatusWarning else MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
