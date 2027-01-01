package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.data.ExtractionFilterConfig
import com.example.data.FileQueueEntity
import com.example.data.ReviewFilter
import com.example.data.ReviewItem
import com.example.engine.EscapeCodeMasker
import com.example.engine.EscapeCodeValidator
import com.example.engine.PostCorrectionRules
import com.example.ui.theme.MonoCodeFamily
import com.example.ui.theme.SlateBg
import com.example.ui.theme.StatusCompleted
import com.example.ui.theme.StatusCompletedBg
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusTranslating
import com.example.ui.theme.StatusTranslatingBg
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.StatusWarningBg

@Composable
fun ReviewEditDialogScreen(
    file: FileQueueEntity,
    items: List<ReviewItem>,
    isLoading: Boolean,
    errorMessage: String?,
    undoCount: Int,
    onSaveEdit: (entryId: Int, newText: String, restoreAutoOriginal: Boolean) -> Unit,
    onUndo: () -> Unit,
    onClose: () -> Unit,
    extractionFilter: ExtractionFilterConfig = ExtractionFilterConfig()
) {
    var searchQuery by remember { mutableStateOf("") }
    var activeFilter by remember { mutableStateOf(ReviewFilter.ALL) }
    var hideTagsInPreview by remember(extractionFilter.hideTags) { mutableStateOf(extractionFilter.hideTags) }
    var editingItem by remember { mutableStateOf<ReviewItem?>(null) }
    var draftText by remember { mutableStateOf("") }
    var showDiscardConfirm by remember { mutableStateOf(false) }

    val hasUnsavedDraft = editingItem != null && draftText != editingItem!!.currentText

    fun requestCloseScreen() {
        if (hasUnsavedDraft) {
            showDiscardConfirm = true
        } else {
            onClose()
        }
    }

    val filterCounts by remember(items) {
        derivedStateOf {
            mapOf(
                ReviewFilter.ALL to items.size,
                ReviewFilter.WARNINGS to items.count { it.hasWarning },
                ReviewFilter.USER_EDITED to items.count { it.isUserEdited },
                ReviewFilter.SUSPICIOUS to items.count { it.isSuspicious },
                ReviewFilter.UNTRANSLATED to items.count { it.isUntranslated }
            )
        }
    }

    val filteredItems by remember(items, searchQuery, activeFilter) {
        derivedStateOf {
            val q = searchQuery.trim().lowercase()
            items.filter { item ->
                val matchesFilter = when (activeFilter) {
                    ReviewFilter.ALL -> true
                    ReviewFilter.WARNINGS -> item.hasWarning
                    ReviewFilter.USER_EDITED -> item.isUserEdited
                    ReviewFilter.SUSPICIOUS -> item.isSuspicious
                    ReviewFilter.UNTRANSLATED -> item.isUntranslated
                }
                if (!matchesFilter) return@filter false
                if (q.isEmpty()) true
                else item.sourceText.lowercase().contains(q) || item.currentText.lowercase().contains(q)
            }
        }
    }

    Dialog(
        onDismissRequest = { requestCloseScreen() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        BackHandler {
            if (editingItem != null) {
                if (hasUnsavedDraft) showDiscardConfirm = true else editingItem = null
            } else {
                requestCloseScreen()
            }
        }

        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .background(SlateBg),
            containerColor = SlateBg,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                Surface(color = SlateBg, shadowElevation = 2.dp) {
                    Column(modifier = Modifier.statusBarsPadding()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            IconButton(
                                onClick = { requestCloseScreen() },
                                modifier = Modifier.testTag("review_close_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = stringResource(R.string.review_close_desc)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.review_screen_title),
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Text(
                                        text = file.fileName,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoCodeFamily),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (undoCount > 0) {
                                TextButton(
                                    onClick = onUndo,
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("review_undo_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Undo,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("${stringResource(R.string.review_undo_action)} ($undoCount)")
                                }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.review_search_hint)) },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.review_clear_search))
                            }
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("review_search_input")
                )

                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 2.dp)
                ) {
                    item(key = "toggle_hide_tags") {
                        FilterChip(
                            selected = hideTagsInPreview,
                            onClick = { hideTagsInPreview = !hideTagsInPreview },
                            label = { Text(stringResource(R.string.review_hide_tags_chip)) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                                selectedLabelColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("review_toggle_hide_tags")
                        )
                    }
                    items(ReviewFilter.entries, key = { it.name }) { filter ->
                        val count = filterCounts[filter] ?: 0
                        FilterChip(
                            selected = activeFilter == filter,
                            onClick = { activeFilter = filter },
                            label = { Text("${filter.label} ($count)") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("review_filter_${filter.name.lowercase()}")
                        )
                    }
                }

                if (hideTagsInPreview) {
                    Text(
                        text = stringResource(R.string.review_hide_tags_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }

                when {
                    isLoading -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                        }
                    }

                    !errorMessage.isNullOrBlank() -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = errorMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = StatusError
                            )
                        }
                    }

                    filteredItems.isEmpty() -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (searchQuery.isNotBlank()) {
                                    stringResource(R.string.review_empty_search)
                                } else {
                                    stringResource(R.string.review_empty_filter)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(bottom = 24.dp)
                        ) {
                            items(filteredItems, key = { it.id }) { item ->
                                ReviewEntryCard(
                                    item = item,
                                    hideTags = hideTagsInPreview,
                                    extractionFilter = extractionFilter,
                                    onClick = {
                                        editingItem = item
                                        draftText = item.currentText
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        editingItem?.let { item ->
            val validation = remember(item.sourceText, draftText) {
                EscapeCodeValidator.validate(item.sourceText, draftText, ignoreCase = false)
            }
            val isStillEnglish = remember(item.sourceText, draftText) {
                draftText.isNotBlank() && PostCorrectionRules.isUntranslatedLatinEcho(item.sourceText, draftText)
            }
            val isSafe = validation.isValid && !isStillEnglish
            AlertDialog(
                onDismissRequest = {
                    if (draftText != item.currentText) showDiscardConfirm = true else editingItem = null
                },
                containerColor = MaterialTheme.colorScheme.surface,
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(stringResource(R.string.review_edit_dialog_title_fmt, item.id))
                    }
                },
                text = {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val splitParts = remember(item.sourceText) {
                            EscapeCodeMasker.splitPrefixSuffix(item.sourceText)
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.review_edit_full_original_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Text(
                                        text = item.sourceText,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoCodeFamily),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }
                            if (splitParts.hasProtectedEdges && splitParts.body.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                                    border = BorderStroke(
                                        1.dp,
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("review_edit_clean_body_note")
                                ) {
                                    Column(
                                        modifier = Modifier.padding(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.review_edit_protected_edges_note),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                            Text(
                                                text = splitParts.body,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        OutlinedTextField(
                            value = draftText,
                            onValueChange = { draftText = it },
                            label = { Text(stringResource(R.string.review_edit_field_label)) },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                textDirection = TextDirection.Content
                            ),
                            minLines = 3,
                            maxLines = 8,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("review_edit_input")
                        )

                        val englishWarn = stringResource(R.string.review_untranslated_english_warning)
                        val bannerMessage = when {
                            isSafe -> stringResource(R.string.review_codes_valid)
                            !validation.isValid && isStillEnglish -> "${validation.formatMismatchSummary()}\n$englishWarn"
                            !validation.isValid -> validation.formatMismatchSummary()
                            else -> englishWarn
                        }

                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSafe) StatusCompletedBg else StatusWarningBg,
                            border = BorderStroke(
                                1.dp,
                                (if (isSafe) StatusCompleted else StatusWarning).copy(alpha = 0.45f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (isSafe) Icons.Outlined.CheckCircle else Icons.Outlined.WarningAmber,
                                    contentDescription = null,
                                    tint = if (isSafe) StatusCompleted else StatusWarning,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = bannerMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isSafe) StatusCompleted else StatusWarning
                                )
                            }
                        }

                        val qualityWarnings = remember(item.sourceText, draftText) {
                            com.example.engine.LocalArabicRefiner.inspectQuality(item.sourceText, draftText)
                        }
                        if (qualityWarnings.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = StatusWarningBg.copy(alpha = 0.7f),
                                border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.35f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("review_quality_warning_banner")
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.review_quality_warning_title),
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = StatusWarning
                                    )
                                    for (warning in qualityWarnings) {
                                        Text(
                                            text = "• ${warning.message}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }

                        if (item.autoOriginalText != draftText && item.isUserEdited) {
                            OutlinedButton(
                                onClick = {
                                    onSaveEdit(item.id, item.autoOriginalText, true)
                                    editingItem = null
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("review_restore_auto_button")
                            ) {
                                Icon(Icons.Outlined.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.review_restore_auto_action))
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            onSaveEdit(item.id, draftText, false)
                            editingItem = null
                        },
                        enabled = draftText.isNotBlank(),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("review_save_edit_button")
                    ) {
                        Icon(Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.review_save_update_action))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            if (draftText != item.currentText) showDiscardConfirm = true else editingItem = null
                        },
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }

        if (showDiscardConfirm) {
            AlertDialog(
                onDismissRequest = { showDiscardConfirm = false },
                containerColor = MaterialTheme.colorScheme.surface,
                title = { Text(stringResource(R.string.review_unsaved_title)) },
                text = { Text(stringResource(R.string.review_unsaved_body)) },
                confirmButton = {
                    Button(
                        onClick = {
                            showDiscardConfirm = false
                            editingItem = null
                            onClose()
                        }
                    ) {
                        Text(stringResource(R.string.review_unsaved_discard))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDiscardConfirm = false }) {
                        Text(stringResource(R.string.action_stay))
                    }
                }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewEntryCard(
    item: ReviewItem,
    hideTags: Boolean,
    extractionFilter: ExtractionFilterConfig,
    onClick: () -> Unit
) {
    val displaySource = remember(item.sourceText, hideTags, extractionFilter) {
        EscapeCodeMasker.formatForReviewDisplay(item.sourceText, hideTags, extractionFilter)
    }
    val displayCurrent = remember(item.currentText, hideTags, extractionFilter) {
        EscapeCodeMasker.formatForReviewDisplay(item.currentText, hideTags, extractionFilter)
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("review_item_${item.id}"),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            when {
                item.hasWarning -> StatusWarning.copy(alpha = 0.5f)
                item.isUserEdited -> StatusCompleted.copy(alpha = 0.4f)
                else -> MaterialTheme.colorScheme.outlineVariant
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "#${item.id}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoCodeFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (item.hasWarning) {
                        ReviewStatusBadge("تنبيه", StatusWarning, StatusWarningBg)
                    }
                    if (item.isUserEdited) {
                        ReviewStatusBadge("معدّل يدوياً", StatusCompleted, StatusCompletedBg)
                    }
                    if (item.isSuspicious) {
                        ReviewStatusBadge("مشكوك فيه", StatusTranslating, StatusTranslatingBg)
                    }
                    val cardQualityWarnings = remember(item.sourceText, item.currentText) {
                        com.example.engine.LocalArabicRefiner.inspectQuality(item.sourceText, item.currentText)
                    }
                    if (cardQualityWarnings.isNotEmpty()) {
                        ReviewStatusBadge(
                            stringResource(R.string.review_quality_badge),
                            StatusWarning,
                            StatusWarningBg
                        )
                    }
                    if (item.isUntranslated) {
                        ReviewStatusBadge("غير مترجم", MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceVariant)
                    }
                }
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(
                    text = displaySource,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            Text(
                text = displayCurrent,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.Medium,
                    textDirection = TextDirection.Content
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun ReviewStatusBadge(label: String, color: Color, bg: Color) {
    Surface(shape = RoundedCornerShape(999.dp), color = bg) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}
