package ir.solina.files.feature.setedit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.sys.SettingsEntry
import ir.solina.files.core.sys.SettingsTable

// Batch D: SetEdit — Settings.System / Secure / Global tables. Reading
// works without root; writing needs the ADB-granted permission or root,
// and the UI shows the exact ADB command.
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SetEditScreen(
    onBack: () -> Unit,
    vm: SetEditViewModel = viewModel(),
) {
    val s by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    var editing by remember { mutableStateOf<SettingsEntry?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SettingsEntry?>(null) }

    BackHandler(onBack = onBack)
    LaunchedEffect(s.message) {
        s.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.d_sys_setedit_title))
                        Text(
                            stringResource(
                                if (s.canWrite) R.string.d_sys_setedit_write_ready
                                else R.string.d_sys_setedit_write_blocked,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) }
                },
                actions = {
                    IconButton(onClick = { adding = true }) { Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.d_sys_setedit_add)) }
                    IconButton(onClick = vm::refresh) { Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.common_refresh)) }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Text(
                stringResource(R.string.d_sys_setedit_limit),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (!s.canWrite) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(stringResource(R.string.d_sys_setedit_adb_title), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.d_sys_setedit_adb_body), style = MaterialTheme.typography.bodySmall)
                    Text(
                        s.adbCommand,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    TextButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("adb", s.adbCommand))
                    }) { Text(stringResource(R.string.common_copy)) }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                for (table in SettingsTable.values()) {
                    FilterChip(
                        selected = s.table == table,
                        onClick = { vm.setTable(table) },
                        label = {
                            Text(
                                stringResource(
                                    when (table) {
                                        SettingsTable.SYSTEM -> R.string.d_sys_setedit_table_system
                                        SettingsTable.SECURE -> R.string.d_sys_setedit_table_secure
                                        SettingsTable.GLOBAL -> R.string.d_sys_setedit_table_global
                                    },
                                ),
                            )
                        },
                        modifier = Modifier.padding(end = 8.dp),
                    )
                }
            }
            if (s.entries == null) {
                Text(
                    stringResource(R.string.d_sys_setedit_no_list),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = s.lookupKey,
                        onValueChange = vm::setLookupKey,
                        label = { Text(stringResource(R.string.d_sys_setedit_lookup)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = vm::lookup, modifier = Modifier.padding(start = 8.dp)) {
                        Text(stringResource(R.string.common_search))
                    }
                }
                s.lookupValue?.let { value ->
                    SettingsRow(
                        entry = SettingsEntry(s.lookupKey, value),
                        onEdit = { editing = SettingsEntry(s.lookupKey, value) },
                        onDelete = { deleting = SettingsEntry(s.lookupKey, value) },
                    )
                }
            } else {
                OutlinedTextField(
                    value = s.query,
                    onValueChange = vm::setQuery,
                    placeholder = { Text(stringResource(R.string.d_sys_setedit_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
                if (s.loading) {
                    Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                } else if (s.visible.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
                        Text(stringResource(R.string.d_sys_setedit_empty))
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(s.visible, key = { it.key }) { entry ->
                            SettingsRow(
                                entry = entry,
                                onEdit = { editing = entry },
                                onDelete = { deleting = entry },
                            )
                        }
                    }
                }
            }
        }
    }

    editing?.let { entry ->
        var value by remember(entry) { mutableStateOf(entry.value) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(entry.key, fontFamily = FontFamily.Monospace) },
            text = {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(stringResource(R.string.d_sys_setedit_value)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = { editing = null; vm.save(entry.key, value) }) {
                    Text(stringResource(R.string.common_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { editing = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    if (adding) {
        var key by remember { mutableStateOf("") }
        var value by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { adding = false },
            title = { Text(stringResource(R.string.d_sys_setedit_add)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = key,
                        onValueChange = { key = it },
                        label = { Text(stringResource(R.string.d_sys_setedit_key)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it },
                        label = { Text(stringResource(R.string.d_sys_setedit_value)) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = key.isNotBlank(), onClick = { adding = false; vm.save(key, value) }) {
                    Text(stringResource(R.string.common_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { adding = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    deleting?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.d_sys_setedit_delete)) },
            text = { Text(stringResource(R.string.d_sys_setedit_delete_body, entry.key)) },
            confirmButton = {
                TextButton(onClick = { deleting = null; vm.delete(entry.key) }) {
                    Text(stringResource(R.string.d_sys_setedit_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@Composable
private fun SettingsRow(
    entry: SettingsEntry,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(entry.key, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                entry.value,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onEdit) { Text(stringResource(R.string.d_sys_setedit_edit)) }
        IconButton(onClick = onDelete) {
            Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.d_sys_setedit_delete))
        }
    }
}
