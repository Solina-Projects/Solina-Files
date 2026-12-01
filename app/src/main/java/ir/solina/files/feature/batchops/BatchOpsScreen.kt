package ir.solina.files.feature.batchops

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.apk.InstalledApp
import ir.solina.files.core.sys.BatchOp
import ir.solina.files.feature.explorer.components.TaskOverlay

// Batch C: batch app ops — freeze / unfreeze / uninstall / clear data /
// data backup / restore for several apps at once. Privileged ops need
// root; without root, uninstall falls back to the system dialog per app.
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BatchOpsScreen(
    onBack: () -> Unit,
    vm: BatchOpsViewModel = viewModel(),
) {
    val s by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var searching by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var confirmUninstall by remember { mutableStateOf(false) }

    val uninstallLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { vm.advanceUninstallQueue() }

    // No-root uninstall path: open the system dialog for each queued app.
    LaunchedEffect(s.pendingUninstall) {
        val pkg = s.pendingUninstall ?: return@LaunchedEffect
        val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
        runCatching { uninstallLauncher.launch(intent) }.onFailure { vm.advanceUninstallQueue() }
    }

    LaunchedEffect(s.message) {
        s.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() }
    }

    BackHandler {
        when {
            s.selected.isNotEmpty() -> vm.clearSelection()
            searching -> { searching = false; vm.setQuery("") }
            else -> onBack()
        }
    }

    Scaffold(
        topBar = {
            if (s.selected.isNotEmpty()) {
                TopAppBar(
                    navigationIcon = { IconButton(onClick = vm::clearSelection) { Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.common_clear_selection)) } },
                    title = { Text(stringResource(R.string.apps_selected, s.selected.size)) },
                    actions = {
                        IconButton(onClick = vm::selectAll) { Icon(Icons.Rounded.SelectAll, contentDescription = stringResource(R.string.common_select_all)) }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.apps_options)) }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.c_sys_batch_freeze)) },
                                    onClick = { menu = false; vm.runOp(BatchOp.FREEZE) },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.c_sys_batch_unfreeze)) },
                                    onClick = { menu = false; vm.runOp(BatchOp.UNFREEZE) },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.c_sys_batch_backup)) },
                                    onClick = { menu = false; vm.runOp(BatchOp.BACKUP_DATA) },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.c_sys_batch_restore)) },
                                    onClick = { menu = false; vm.runOp(BatchOp.RESTORE_DATA) },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.c_sys_batch_clear_data)) },
                                    onClick = { menu = false; vm.runOp(BatchOp.CLEAR_DATA) },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.common_uninstall)) },
                                    onClick = { menu = false; confirmUninstall = true },
                                )
                            }
                        }
                    },
                )
            } else {
                TopAppBar(
                    navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) } },
                    title = {
                        if (searching) {
                            OutlinedTextField(
                                value = s.query,
                                onValueChange = vm::setQuery,
                                placeholder = { Text(stringResource(R.string.apps_search_hint)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Column {
                                Text(stringResource(R.string.c_sys_batch_title))
                                Text(
                                    stringResource(
                                        R.string.c_sys_batch_root_note,
                                        stringResource(if (s.rootAvailable == true) R.string.c_sys_batch_root_on else R.string.c_sys_batch_root_off),
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    actions = {
                        IconButton(onClick = { searching = !searching; if (!searching) vm.setQuery("") }) {
                            Icon(if (searching) Icons.Rounded.Close else Icons.Rounded.Search, contentDescription = stringResource(R.string.common_search))
                        }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.apps_options)) }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.apps_show_system)) },
                                    trailingIcon = { Checkbox(checked = s.showSystem, onCheckedChange = null) },
                                    onClick = { menu = false; vm.setShowSystem(!s.showSystem) },
                                )
                                DropdownMenuItem(text = { Text(stringResource(R.string.common_refresh)) }, onClick = { menu = false; vm.reload() })
                            }
                        }
                    },
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Text(
                stringResource(R.string.c_sys_batch_needs_root),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (s.loading) {
                Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
            } else {
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    items(s.visible, key = { it.packageName }) { app ->
                        BatchAppRow(
                            app = app,
                            selected = app.packageName in s.selected,
                            hasBackup = vm.hasBackup(app.packageName),
                            onClick = { if (s.selected.isNotEmpty()) vm.toggle(app.packageName) else vm.toggle(app.packageName) },
                            onLongClick = { vm.toggle(app.packageName) },
                        )
                    }
                }
            }
        }
    }

    s.task?.let { TaskOverlay(it) }

    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text(stringResource(R.string.c_sys_batch_confirm_uninstall)) },
            text = { Text(stringResource(R.string.c_sys_batch_confirm_uninstall_body, s.selected.size)) },
            confirmButton = {
                TextButton(onClick = { confirmUninstall = false; vm.runOp(BatchOp.UNINSTALL) }) {
                    Text(stringResource(R.string.common_uninstall))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BatchAppRow(
    app: InstalledApp,
    selected: Boolean,
    hasBackup: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = selected, onCheckedChange = null)
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                app.packageName + if (hasBackup) " · " + stringResource(R.string.c_sys_batch_has_backup) else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            if (app.enabled) "" else "✕",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}
