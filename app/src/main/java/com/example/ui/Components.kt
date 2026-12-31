package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FindInPage
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.OfflineBolt
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.FileQueueEntity
import com.example.data.FileStatus
import com.example.data.TargetLanguage
import com.example.engine.LocalModelState
import com.example.engine.LocalTranslatorEngine
import com.example.engine.StandardTranslatorEngine
import com.example.ui.theme.MonoCodeFamily
import com.example.ui.theme.StatusCompleted
import com.example.ui.theme.StatusCompletedBg
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusErrorBg
import com.example.ui.theme.StatusPending
import com.example.ui.theme.StatusPendingBg
import com.example.ui.theme.StatusTranslating
import com.example.ui.theme.StatusTranslatingBg
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.StatusWarningBg
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun formatArabicTimestamp(epochMs: Long): String {
    val formatter = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US)
    return formatter.format(Date(epochMs))
}

@Composable
fun AppHeader(
    hasApiKey: Boolean,
    activeProvider: com.example.data.AiProvider,
    selectedModel: String,
    isLocalAiReady: Boolean = true,
    onApiKeyClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isReady = when (activeProvider) {
        com.example.data.AiProvider.LOCAL_AI -> isLocalAiReady
        com.example.data.AiProvider.GEMINI, com.example.data.AiProvider.OPENAI -> hasApiKey
        com.example.data.AiProvider.LOCAL, com.example.data.AiProvider.STANDARD -> true
    }

    val pillLabel = when {
        activeProvider == com.example.data.AiProvider.LOCAL ->
            if (selectedModel == LocalTranslatorEngine.MODE_DICT_ONLY) {
                stringResource(R.string.provider_header_local_dict)
            } else {
                stringResource(R.string.provider_header_local_offline)
            }
        activeProvider == com.example.data.AiProvider.LOCAL_AI ->
            if (!isLocalAiReady) {
                stringResource(R.string.provider_header_local_ai_setup)
            } else if (selectedModel == com.example.engine.LocalAiTranslatorEngine.MODE_SERVER) {
                stringResource(R.string.provider_header_local_ai_server)
            } else {
                stringResource(R.string.provider_header_local_ai_embedded)
            }
        activeProvider == com.example.data.AiProvider.STANDARD ->
            stringResource(
                R.string.provider_header_free_fmt,
                StandardTranslatorEngine.displayLabelFor(selectedModel)
            )
        hasApiKey -> "${activeProvider.shortBadge} • $selectedModel"
        else -> stringResource(R.string.api_key_badge_missing)
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .padding(end = 8.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.rpgm_translator_icon_1798150525024),
                contentDescription = stringResource(R.string.content_desc_app_logo),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
            )
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1
            )
        }

        Surface(
            onClick = onApiKeyClick,
            shape = RoundedCornerShape(999.dp),
            color = if (isReady) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            else StatusWarningBg,
            border = BorderStroke(
                1.dp,
                if (isReady) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                else StatusWarning.copy(alpha = 0.65f)
            ),
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("api_key_header_button")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = when {
                        !isReady -> Icons.Outlined.WarningAmber
                        activeProvider == com.example.data.AiProvider.LOCAL_AI -> Icons.Outlined.Psychology
                        activeProvider == com.example.data.AiProvider.LOCAL -> Icons.Outlined.OfflineBolt
                        activeProvider == com.example.data.AiProvider.STANDARD -> Icons.Outlined.Translate
                        else -> Icons.Outlined.Key
                    },
                    contentDescription = stringResource(R.string.content_desc_api_settings),
                    tint = if (isReady) MaterialTheme.colorScheme.primary else StatusWarning,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = pillLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isReady) MaterialTheme.colorScheme.onPrimaryContainer else StatusWarning,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun RecoveryCard(
    completedCount: Int,
    totalCount: Int,
    skippedCount: Int,
    updatedAt: Long,
    onResume: () -> Unit,
    onStartFresh: () -> Unit
) {
    val progress = if (totalCount > 0) completedCount.toFloat() / totalCount.toFloat() else 0f

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(26.dp)
                    )
                }
                Column {
                    Text(
                        text = stringResource(R.string.recovery_title),
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Text(
                        text = stringResource(
                            R.string.recovery_last_updated_fmt,
                            formatArabicTimestamp(updatedAt)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = stringResource(R.string.recovery_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(
                                R.string.recovery_progress_fmt,
                                completedCount,
                                totalCount
                            ),
                            style = MaterialTheme.typography.titleMedium
                        )
                        if (skippedCount > 0) {
                            Text(
                                text = stringResource(
                                    R.string.recovery_skipped_fmt,
                                    formatArabicFilesCount(skippedCount)
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.outlineVariant
                    )
                }
            }

            Button(
                onClick = onResume,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("resume_session_button"),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.action_resume_session))
            }

            OutlinedButton(
                onClick = onStartFresh,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("start_fresh_button"),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                )
            ) {
                Icon(
                    imageVector = Icons.Outlined.DeleteSweep,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.action_start_fresh))
            }
        }
    }
}

@Composable
fun UploadCard(
    isImporting: Boolean,
    onPickFolder: () -> Unit,
    onPickZip: () -> Unit,
    onPickFiles: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.upload_title),
                style = MaterialTheme.typography.headlineSmall
            )
            Text(
                text = stringResource(R.string.upload_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (isImporting) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(36.dp)
                    )
                    Text(
                        text = stringResource(R.string.upload_importing),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            } else {
                UploadOptionTile(
                    icon = Icons.Rounded.FolderOpen,
                    title = stringResource(R.string.action_pick_folder),
                    subtitle = stringResource(R.string.action_pick_folder_desc),
                    accentColor = MaterialTheme.colorScheme.primary,
                    onClick = onPickFolder,
                    testTag = "upload_folder_button"
                )
                UploadOptionTile(
                    icon = Icons.Outlined.FolderZip,
                    title = stringResource(R.string.action_pick_zip),
                    subtitle = stringResource(R.string.action_pick_zip_desc),
                    accentColor = StatusTranslating,
                    onClick = onPickZip,
                    testTag = "upload_zip_button"
                )
                UploadOptionTile(
                    icon = Icons.Outlined.Description,
                    title = stringResource(R.string.action_pick_files),
                    subtitle = stringResource(R.string.action_pick_files_desc),
                    accentColor = StatusCompleted,
                    onClick = onPickFiles,
                    testTag = "upload_files_button"
                )
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.upload_safe_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun UploadOptionTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    accentColor: Color,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(accentColor.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(26.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ControlsBarCard(
    uiState: TranslatorUiState,
    isProviderReady: Boolean = true,
    onSwitchProviderClick: (() -> Unit)? = null,
    onOpenProviderSettingsClick: (() -> Unit)? = null,
    onArabicDialectSelected: (com.example.data.ArabicDialect) -> Unit = {},
    onLanguageSelected: (TargetLanguage) -> Unit,
    onAutoDownloadToggled: (Boolean) -> Unit,
    onPickOutputFolder: () -> Unit,
    onKeepAwakeToggled: (Boolean) -> Unit = {},
    onRequestBatterySettings: () -> Unit = {},
    onStartOrResume: () -> Unit,
    onPause: () -> Unit,
    onReset: () -> Unit,
    onDownloadAllZip: () -> Unit
) {
    var langMenuExpanded by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // File Count (Arabic pluralized) + Fresh Local Save Timestamp Pill
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    val supportedFiles = uiState.files.filter { it.isSupported }
                    Text(
                        text = formatArabicSupportedFilesCount(
                            count = supportedFiles.size,
                            hasJson = supportedFiles.any { it.isJson },
                            hasTxt = supportedFiles.any { it.isTxt }
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = StatusCompletedBg,
                    border = BorderStroke(1.dp, StatusCompleted.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CloudDone,
                            contentDescription = stringResource(R.string.content_desc_saved),
                            tint = StatusCompleted,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = stringResource(R.string.saved_locally_pill),
                            style = MaterialTheme.typography.labelMedium,
                            color = StatusCompleted
                        )
                        val updated = uiState.sessionMeta?.updatedAt
                        if (updated != null) {
                            Text(
                                text = "• ${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(updated))}",
                                style = MaterialTheme.typography.labelSmall,
                                color = StatusCompleted.copy(alpha = 0.85f)
                            )
                        }
                    }
                }

                if (onSwitchProviderClick != null) {
                    Surface(
                        onClick = onSwitchProviderClick,
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("workspace_switch_provider_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Translate,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = stringResource(R.string.provider_switch_action),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            if (!isProviderReady && onOpenProviderSettingsClick != null) {
                Surface(
                    onClick = onOpenProviderSettingsClick,
                    shape = RoundedCornerShape(12.dp),
                    color = StatusWarningBg,
                    border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workspace_provider_setup_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = StatusWarning,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (uiState.activeProvider == com.example.data.AiProvider.LOCAL_AI) {
                                stringResource(R.string.provider_missing_setup_banner_gguf)
                            } else {
                                stringResource(
                                    R.string.provider_missing_setup_banner_api,
                                    uiState.activeProvider.shortBadge
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = StatusWarning,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // Language Selector Row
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
                        imageVector = Icons.Outlined.Language,
                        contentDescription = stringResource(R.string.content_desc_language),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.target_language_label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Box {
                    Surface(
                        onClick = { if (!uiState.isRunning) langMenuExpanded = true },
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("target_language_selector")
                    ) {
                        Text(
                            text = uiState.currentLanguage.arabicLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = langMenuExpanded,
                        onDismissRequest = { langMenuExpanded = false },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        TargetLanguage.entries.forEach { lang ->
                            DropdownMenuItem(
                                text = { Text(lang.arabicLabel) },
                                onClick = {
                                    langMenuExpanded = false
                                    onLanguageSelected(lang)
                                }
                            )
                        }
                    }
                }
            }

            // Arabic Dialect Toggle (MSA vs Iraqi) — shown smoothly when target is Arabic
            AnimatedVisibility(
                visible = uiState.currentLanguage == TargetLanguage.ARABIC,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.arabic_dialect_label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 12.dp)
                    )

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Row(
                            modifier = Modifier.padding(3.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            com.example.data.ArabicDialect.entries.forEach { dialect ->
                                val selected = uiState.arabicDialect == dialect
                                val containerColor by animateColorAsState(
                                    targetValue = if (selected) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                                    } else {
                                        androidx.compose.ui.graphics.Color.Transparent
                                    },
                                    label = "dialect_bg"
                                )
                                val contentColor by animateColorAsState(
                                    targetValue = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    label = "dialect_fg"
                                )
                                val labelRes = when (dialect) {
                                    com.example.data.ArabicDialect.MSA -> R.string.arabic_dialect_msa
                                    com.example.data.ArabicDialect.IRAQI -> R.string.arabic_dialect_iraqi
                                }
                                val tag = when (dialect) {
                                    com.example.data.ArabicDialect.MSA -> "arabic_dialect_toggle_msa"
                                    com.example.data.ArabicDialect.IRAQI -> "arabic_dialect_toggle_iraqi"
                                }
                                Surface(
                                    onClick = { if (!uiState.isRunning) onArabicDialectSelected(dialect) },
                                    shape = RoundedCornerShape(11.dp),
                                    color = containerColor,
                                    border = if (selected) {
                                        BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
                                    } else null,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .heightIn(min = 48.dp)
                                        .testTag(tag)
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                                    ) {
                                        Text(
                                            text = stringResource(labelRes),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = contentColor
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Auto-download toggle + honest folder status explanation
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onAutoDownloadToggled(!uiState.autoDownloadEnabled) }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.auto_download_label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp)
                    )
                    Switch(
                        checked = uiState.autoDownloadEnabled,
                        onCheckedChange = onAutoDownloadToggled,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = MaterialTheme.colorScheme.primary
                        ),
                        modifier = Modifier.testTag("auto_download_switch")
                    )
                }
                if (uiState.autoDownloadEnabled) {
                    val hasFolder = !uiState.outputTreeUri.isNullOrBlank()
                    Text(
                        text = stringResource(
                            if (hasFolder) R.string.auto_download_folder_set
                            else R.string.auto_download_folder_pick
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hasFolder) MaterialTheme.colorScheme.primary else StatusWarning,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onPickOutputFolder() }
                            .padding(vertical = 4.dp, horizontal = 2.dp)
                    )
                }
            }

            // Background execution toggle (keeps CPU + Wi-Fi awake when screen is off)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onKeepAwakeToggled(!uiState.keepAwakeInBackground) }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.keep_awake_label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp)
                    )
                    Switch(
                        checked = uiState.keepAwakeInBackground,
                        onCheckedChange = onKeepAwakeToggled,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = MaterialTheme.colorScheme.primary
                        ),
                        modifier = Modifier.testTag("background_work_switch")
                    )
                }
                if (uiState.keepAwakeInBackground) {
                    val exempted = uiState.isIgnoringBatteryOptimizations
                    Text(
                        text = stringResource(
                            if (exempted) R.string.battery_opt_exempt_hint
                            else R.string.battery_opt_restricted_hint
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (exempted) MaterialTheme.colorScheme.primary else StatusWarning,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .then(
                                if (!exempted) {
                                    Modifier
                                        .heightIn(min = 48.dp)
                                        .clickable { onRequestBatterySettings() }
                                        .testTag("battery_optimization_button")
                                } else {
                                    Modifier
                                }
                            )
                            .padding(vertical = 6.dp, horizontal = 2.dp)
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Primary Action Row (One-Click Automatic Localization)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (uiState.isRunning) {
                    Button(
                        onClick = onPause,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("pause_translation_button"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = StatusWarning,
                            contentColor = Color(0xFF0B1120)
                        )
                    ) {
                        Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.action_pause_translation))
                    }
                } else {
                    Button(
                        onClick = onStartOrResume,
                        enabled = !uiState.allDone && uiState.selectedFilesCount > 0,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("start_resume_translation_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            stringResource(
                                if (uiState.hasStartedAny) R.string.action_resume_translation
                                else R.string.action_start_translation
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                OutlinedButton(
                    onClick = onReset,
                    modifier = Modifier
                        .height(50.dp)
                        .testTag("reset_session_button"),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteSweep,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.action_reset_session))
                }
            }

            // Secondary Export All ZIP Button (disabled until at least one translated file exists)
            // plus clearly labeled auto-save folder button
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = onDownloadAllZip,
                        enabled = !uiState.isExportingZip && uiState.hasTranslatedOutput,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("download_all_zip_button"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        )
                    ) {
                        if (uiState.isExportingZip) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Archive,
                                contentDescription = null,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.action_download_all_zip),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (uiState.autoDownloadEnabled) {
                        OutlinedButton(
                            onClick = onPickOutputFolder,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("pick_output_folder_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CreateNewFolder,
                                contentDescription = stringResource(R.string.content_desc_change_folder),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.action_folder_button_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
                if (!uiState.hasTranslatedOutput) {
                    Text(
                        text = stringResource(R.string.action_download_all_zip_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CurrentProgressCard(uiState: TranslatorUiState) {
    val active = uiState.activeFile
    val totalTranslatable = uiState.translatableCount.coerceAtLeast(1)
    val completedSelected = uiState.files.count {
        it.isSelected && FileStatus.fromRaw(it.status) == FileStatus.COMPLETED
    }
    val overallCurrent = if (uiState.allDone) totalTranslatable
    else (completedSelected + if (uiState.isRunning) 1 else 0).coerceAtMost(totalTranslatable)

    val fileProgress = when {
        uiState.allDone -> 1f
        active != null && active.totalEntries > 0 ->
            (active.completedEntries.toFloat() / active.totalEntries.toFloat()).coerceIn(0f, 1f)
        else -> 0f
    }

    val pulseTransition = rememberInfiniteTransition(label = "live_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(750),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_alpha"
    )

    val statusColor by animateColorAsState(
        targetValue = when {
            uiState.allDone -> StatusCompleted
            uiState.isBuildingGlossary -> StatusTranslating
            uiState.isRunning -> StatusTranslating
            uiState.isPaused -> StatusWarning
            else -> MaterialTheme.colorScheme.primary
        },
        label = "status_color"
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (uiState.isRunning) StatusTranslating.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .alpha(if (uiState.isRunning) pulseAlpha else 1f)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Text(
                        text = when {
                            uiState.isBuildingGlossary -> stringResource(R.string.status_building_glossary)
                            uiState.isProofreading -> stringResource(R.string.status_proofreading)
                            uiState.allDone -> stringResource(R.string.status_all_done)
                            uiState.isRunning -> stringResource(R.string.status_running_live)
                            uiState.isPaused -> stringResource(R.string.status_paused)
                            else -> stringResource(R.string.status_idle_ready)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = statusColor
                    )
                }

                Text(
                    text = stringResource(
                        R.string.overall_progress_fmt,
                        overallCurrent,
                        totalTranslatable
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (active != null && !uiState.allDone && !uiState.isBuildingGlossary) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = "\u2066${active.fileName}\u2069",
                            style = MaterialTheme.typography.titleMedium.copy(fontFamily = MonoCodeFamily),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        text = "\u2066${formatArabicFileProgress(active.completedEntries, active.totalEntries)}\u2069",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (uiState.isBuildingGlossary) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = StatusTranslating,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            } else {
                LinearProgressIndicator(
                    progress = { fileProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = statusColor,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }

            if (uiState.localModelState is LocalModelState.Downloading) {
                StatusBanner(
                    icon = Icons.Outlined.OfflineBolt,
                    text = stringResource(R.string.status_downloading_local_model),
                    color = MaterialTheme.colorScheme.primary,
                    bgColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                )
            }
            if (uiState.isBuildingGlossary) {
                StatusBanner(
                    icon = Icons.Outlined.Book,
                    text = stringResource(R.string.status_building_glossary),
                    color = StatusTranslating,
                    bgColor = StatusTranslatingBg
                )
            }
            if (uiState.isProofreading) {
                StatusBanner(
                    icon = Icons.Outlined.AutoAwesome,
                    text = stringResource(R.string.status_proofreading),
                    color = MaterialTheme.colorScheme.primary,
                    bgColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                )
            }
            if (uiState.rateLimitWaitSeconds != null) {
                StatusBanner(
                    icon = Icons.Rounded.Schedule,
                    text = stringResource(R.string.rate_limit_retrying_fmt, uiState.rateLimitWaitSeconds),
                    color = StatusWarning,
                    bgColor = StatusWarningBg
                )
            }
            if (uiState.isSplittingFallback) {
                StatusBanner(
                    icon = Icons.Outlined.WarningAmber,
                    text = stringResource(R.string.status_splitting_fallback),
                    color = StatusWarning,
                    bgColor = StatusWarningBg
                )
            }
            if (uiState.tmHits > 0 || uiState.dictHits > 0 || uiState.engineHits > 0 || uiState.localWarningCount > 0) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("local_stats_row"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    LocalStatChip(label = "ذاكرة: ${uiState.tmHits}", color = StatusCompleted, bg = StatusCompletedBg)
                    LocalStatChip(label = "قاموس: ${uiState.dictHits}", color = StatusTranslating, bg = StatusTranslatingBg)
                    LocalStatChip(label = "محرك: ${uiState.engineHits}", color = MaterialTheme.colorScheme.primary, bg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f))
                    if (uiState.localWarningCount > 0) {
                        LocalStatChip(label = "تنبيهات: ${uiState.localWarningCount}", color = StatusWarning, bg = StatusWarningBg)
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalStatChip(label: String, color: Color, bg: Color) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun StatusBanner(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    color: Color,
    bgColor: Color
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bgColor,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = color
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FileQueueItemCard(
    entity: FileQueueEntity,
    isBusy: Boolean,
    onToggleSelected: (Boolean) -> Unit,
    onDownloadJson: () -> Unit,
    onRetry: () -> Unit,
    onRescan: () -> Unit,
    onReviewEdit: () -> Unit = {}
) {
    val status = FileStatus.fromRaw(entity.status)
    val (badgeText, badgeColor, badgeBg, badgeIcon) = when (status) {
        FileStatus.PENDING -> Quad(
            stringResource(R.string.badge_pending),
            StatusPending,
            StatusPendingBg,
            Icons.Rounded.Schedule
        )
        FileStatus.TRANSLATING -> Quad(
            stringResource(R.string.badge_translating),
            StatusTranslating,
            StatusTranslatingBg,
            Icons.Rounded.PlayArrow
        )
        FileStatus.COMPLETED -> Quad(
            stringResource(R.string.badge_completed),
            StatusCompleted,
            StatusCompletedBg,
            Icons.Rounded.CheckCircle
        )
        FileStatus.SKIPPED -> Quad(
            stringResource(R.string.badge_skipped),
            StatusPending,
            StatusPendingBg,
            Icons.Rounded.SkipNext
        )
        FileStatus.ERROR -> Quad(
            stringResource(R.string.badge_error),
            StatusError,
            StatusErrorBg,
            Icons.Rounded.ErrorOutline
        )
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("queue_item_${entity.fileName}"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            when {
                status == FileStatus.TRANSLATING -> StatusTranslating.copy(alpha = 0.5f)
                status == FileStatus.ERROR -> StatusError.copy(alpha = 0.45f)
                else -> MaterialTheme.colorScheme.outlineVariant
            }
        )
    ) {
        Column(
            modifier = Modifier.padding(start = 6.dp, end = 14.dp, top = 10.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked = entity.isSelected,
                    onCheckedChange = onToggleSelected,
                    enabled = entity.isSupported && !isBusy,
                    colors = CheckboxDefaults.colors(
                        checkedColor = MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.testTag("checkbox_${entity.fileName}")
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(
                                text = "\u2066${entity.fileName}\u2069",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontFamily = MonoCodeFamily,
                                    fontWeight = FontWeight.Medium
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                        }
                        if (entity.isTxt) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                            ) {
                                Text(
                                    text = "TXT",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = MonoCodeFamily,
                                        fontWeight = FontWeight.SemiBold
                                    ),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    if (entity.totalEntries > 0) {
                        Text(
                            text = formatArabicFileProgress(entity.completedEntries, entity.totalEntries),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (status == FileStatus.SKIPPED && !entity.errorMessage.isNullOrBlank()) {
                        Text(
                            text = entity.errorMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeBg
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = badgeIcon,
                            contentDescription = null,
                            tint = badgeColor,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelMedium,
                            color = badgeColor,
                            maxLines = 1
                        )
                    }
                }
            }

            if (status == FileStatus.ERROR && !entity.errorMessage.isNullOrBlank()) {
                val lines = entity.errorMessage.split("\n", limit = 2)
                Column(
                    modifier = Modifier.padding(start = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = lines[0],
                        style = MaterialTheme.typography.bodySmall,
                        color = StatusError
                    )
                    if (lines.size > 1 && lines[1].isNotBlank()) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(
                                text = lines[1],
                                style = MaterialTheme.typography.labelSmall,
                                color = StatusError.copy(alpha = 0.85f),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }

            if (entity.warningCount > 0 || status == FileStatus.COMPLETED || status == FileStatus.ERROR || status == FileStatus.SKIPPED || (entity.isSupported && entity.totalEntries > 0)) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    if (entity.warningCount > 0) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = StatusWarningBg,
                            border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.4f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.WarningAmber,
                                    contentDescription = stringResource(R.string.content_desc_warning),
                                    tint = StatusWarning,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = formatArabicWarningsCount(entity.warningCount),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StatusWarning
                                )
                            }
                        }
                    }

                    if (entity.isSupported && entity.totalEntries > 0) {
                        OutlinedButton(
                            onClick = onReviewEdit,
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("review_edit_file_${entity.fileName}"),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Edit,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.action_review_edit),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    if (entity.isSupported &&
                        entity.totalEntries > 0 &&
                        status != FileStatus.ERROR &&
                        status != FileStatus.SKIPPED &&
                        (status == FileStatus.COMPLETED || entity.completedEntries > 0)
                    ) {
                        val hasWarnings = entity.warningCount > 0
                        val btnTint = if (hasWarnings) StatusWarning else MaterialTheme.colorScheme.primary
                        val btnBorder = if (hasWarnings) {
                            StatusWarning.copy(alpha = 0.65f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        }
                        OutlinedButton(
                            onClick = onRetry,
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("retranslate_missing_file_${entity.fileName}"),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, btnBorder)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = btnTint
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.action_retranslate_missing),
                                color = btnTint
                            )
                        }
                    }

                    if (status == FileStatus.COMPLETED) {
                        FilledTonalButton(
                            onClick = onDownloadJson,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("download_file_${entity.fileName}"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Download,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_download_json))
                        }
                    }

                    if (status == FileStatus.ERROR && entity.totalEntries > 0) {
                        Button(
                            onClick = onRetry,
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("retry_file_${entity.fileName}"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = StatusError,
                                contentColor = MaterialTheme.colorScheme.onError
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_retry_file))
                        }
                    }

                    if ((status == FileStatus.ERROR || status == FileStatus.SKIPPED) && entity.isSupported) {
                        OutlinedButton(
                            onClick = onRescan,
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("rescan_file_${entity.fileName}"),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.FindInPage,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.action_rescan_file),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
