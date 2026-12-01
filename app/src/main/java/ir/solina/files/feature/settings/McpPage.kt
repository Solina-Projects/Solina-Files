package ir.solina.files.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DataObject
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import ir.solina.files.R
import ir.solina.files.core.mcp.McpConfig
import ir.solina.files.core.mcp.McpServer
import ir.solina.files.core.mcp.McpSettings
import ir.solina.files.core.mcp.McpStatus
import kotlinx.coroutines.launch

/**
 * Batch A1: Settings page for the local MCP server — enable/disable, port,
 * access token (copy / regenerate) and the explicit allow-list of folders.
 */
@Composable
fun McpPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val config by McpSettings.config(context).collectAsState(initial = McpConfig())
    val status by McpServer.status.collectAsState()

    var portText by remember(config.port) { mutableStateOf(config.port.toString()) }
    var portError by remember { mutableStateOf(false) }
    var rootsText by remember(config.roots) { mutableStateOf(config.roots.joinToString("\n")) }
    var notice by remember { mutableStateOf<Int?>(null) }

    SettingsPageScaffold(
        stringResource(R.string.settings_page_mcp),
        onBack,
        subtitle = stringResource(R.string.settings_summary_mcp),
    ) {
        // SettingsGroup's content lambda is a plain (non-@Composable) scope, so
        // all strings for switch()/custom() are resolved here, in @Composable
        // context, and passed in as plain values.
        val enableTitle = stringResource(R.string.mcp_enable)
        val statusSummary = when (val s = status) {
            is McpStatus.Running -> stringResource(R.string.mcp_status_running, s.port)
            is McpStatus.Error -> stringResource(R.string.mcp_status_error, s.message)
            McpStatus.Stopped -> stringResource(R.string.mcp_status_stopped)
        }
        val portTitle = stringResource(R.string.mcp_port_title)
        val portHint = stringResource(R.string.mcp_port_hint)
        val tokenTitle = stringResource(R.string.mcp_token_title)
        val tokenSummary = stringResource(R.string.mcp_token_summary)
        val rootsTitle = stringResource(R.string.mcp_roots_title)
        val rootsHint = stringResource(R.string.mcp_roots_hint)

        SettingsGroup(stringResource(R.string.mcp_group_server)) {
            switch(
                title = enableTitle,
                checked = config.enabled,
                onChange = { enabled ->
                    scope.launch {
                        McpSettings.setEnabled(context, enabled)
                        if (enabled) McpServer.ensureStarted(context) else McpServer.stop()
                    }
                },
                summary = statusSummary,
                icon = Icons.Rounded.DataObject,
                tint = Tint.PRIMARY,
            )
        }

        SettingsGroup(stringResource(R.string.mcp_group_access), footer = stringResource(R.string.mcp_note)) {
            custom(
                title = portTitle,
                summary = portHint,
            ) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = {
                        portText = it.filter { c -> c.isDigit() }.take(5)
                        portError = false
                    },
                    singleLine = true,
                    isError = portError,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (portError) {
                    Text(
                        stringResource(R.string.mcp_port_invalid),
                        color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                TextButton(
                    onClick = {
                        val port = portText.toIntOrNull()
                        if (port == null || port !in 1024..65535) {
                            portError = true
                            return@TextButton
                        }
                        scope.launch {
                            McpSettings.setPort(context, port)
                            McpServer.refresh(context)
                            notice = R.string.mcp_port_saved
                        }
                    },
                ) { Text(stringResource(R.string.mcp_port_save)) }
            }

            custom(
                title = tokenTitle,
                summary = tokenSummary,
            ) {
                Text(
                    config.token.ifBlank { "…" },
                    fontFamily = FontFamily.Monospace,
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            if (config.token.isNotBlank()) {
                                clipboard.setText(AnnotatedString(config.token))
                                notice = R.string.mcp_token_copied
                            }
                        },
                    ) { Text(stringResource(R.string.mcp_token_copy)) }
                    TextButton(
                        onClick = {
                            scope.launch {
                                McpSettings.regenerateToken(context)
                                McpServer.refresh(context)
                                notice = R.string.mcp_token_copied
                            }
                        },
                    ) {
                        androidx.compose.material3.Icon(Icons.Rounded.Refresh, contentDescription = null)
                        Text(stringResource(R.string.mcp_token_regenerate))
                    }
                }
            }

            custom(
                title = rootsTitle,
                summary = rootsHint,
            ) {
                OutlinedTextField(
                    value = rootsText,
                    onValueChange = { rootsText = it },
                    singleLine = false,
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    onClick = {
                        val roots = rootsText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        scope.launch {
                            McpSettings.setRoots(context, roots)
                            McpServer.refresh(context)
                            notice = R.string.mcp_roots_saved
                        }
                    },
                ) { Text(stringResource(R.string.mcp_roots_save)) }
            }
        }

        notice?.let { SettingNote(stringResource(it)) }
    }
}
