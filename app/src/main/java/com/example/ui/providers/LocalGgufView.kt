package com.example.ui.providers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.LocalAiRunMode
import com.example.data.LocalAiUiState
import com.example.ui.LocalAiSettingsPanel
import com.example.ui.theme.StatusCompleted

@Composable
fun LocalGgufView(
    state: LocalAiUiState,
    scriptSetNameEnabled: Boolean,
    isRunning: Boolean,
    onRunModeSelected: (LocalAiRunMode) -> Unit,
    onImportModelClick: () -> Unit,
    onCancelImportClick: () -> Unit,
    onDeleteModelConfirmed: () -> Unit,
    onServerUrlChanged: (String) -> Unit,
    onTestServerClick: (String) -> Unit,
    onQuickTestClick: () -> Unit,
    onScriptSetNameToggled: (Boolean) -> Unit,
    onActivate: () -> Unit,
    onOpenHub: () -> Unit,
    onBack: () -> Unit
) {
    ProviderScreenScaffold(
        title = stringResource(R.string.provider_page_local_ai_title),
        subtitle = stringResource(R.string.provider_page_local_ai_sub),
        onBack = onBack,
        onOpenHub = onOpenHub,
        primaryButtonText = stringResource(R.string.provider_activate_local_ai),
        primaryButtonTestTag = "save_api_key_button",
        onPrimaryClick = onActivate
    ) {
        LocalAiSettingsPanel(
            state = state,
            onRunModeSelected = onRunModeSelected,
            onImportModelClick = onImportModelClick,
            onCancelImportClick = onCancelImportClick,
            onDeleteModelConfirmed = onDeleteModelConfirmed,
            onServerUrlChanged = onServerUrlChanged,
            onTestServerClick = onTestServerClick,
            onQuickTestClick = onQuickTestClick
        )

        // Escape-code protection guarantee (batch = 1 line, model alone)
        Surface(
            shape = RoundedCornerShape(14.dp),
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
                        text = stringResource(R.string.provider_local_ai_codes_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = stringResource(R.string.provider_local_ai_codes_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Optional setName extraction toggle (honored cleanly during parsing without touching TM/glossary)
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(enabled = !isRunning) {
                        onScriptSetNameToggled(!scriptSetNameEnabled)
                    }
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = stringResource(R.string.toggle_script_setname_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.provider_local_ai_setname_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = scriptSetNameEnabled,
                    enabled = !isRunning,
                    onCheckedChange = onScriptSetNameToggled,
                    colors = SwitchDefaults.colors(checkedTrackColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier.testTag("local_ai_toggle_script_setname")
                )
            }
        }
    }
}
