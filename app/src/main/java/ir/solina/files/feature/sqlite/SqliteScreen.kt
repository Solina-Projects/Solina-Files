package ir.solina.files.feature.sqlite

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R

// Batch C: SQLite editor — table list, row browsing, SQL console,
// cell edit, row add/delete. Opens .db/.sqlite/.sqlite3 files.
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SqliteScreen(
    path: String,
    onBack: () -> Unit,
    vm: SqliteViewModel = viewModel(),
) {
    val s by vm.state.collectAsStateWithLifecycle()
    vm.open(path)
    BackHandler(onBack = onBack)
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(s.message) {
        s.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() }
    }
    var editing by remember { mutableStateOf<Triple<Int, String, String?>?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Int?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.c_sys_sqlite_title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(s.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) }
                },
                actions = {
                    if (s.isCopy) {
                        IconButton(onClick = vm::saveCopy) { Icon(Icons.Rounded.Save, contentDescription = stringResource(R.string.c_sys_sqlite_save_copy)) }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                s.loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                s.error != null -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
                    Text(s.error!!, color = MaterialTheme.colorScheme.error)
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    if (s.isCopy) {
                        item {
                            Text(
                                stringResource(R.string.c_sys_sqlite_copy_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                            )
                        }
                    }
                    item {
                        Text(
                            stringResource(R.string.c_sys_sqlite_tables),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp),
                        )
                    }
                    item {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            s.tables.forEach { t ->
                                AssistChip(
                                    onClick = { vm.selectTable(t.name) },
                                    label = { Text(t.name) },
                                )
                            }
                            if (s.tables.isEmpty()) Text(stringResource(R.string.c_sys_sqlite_no_tables))
                        }
                    }
                    item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                    item {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.c_sys_sqlite_rows),
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f),
                            )
                            if (s.selectedTable != null) {
                                Text("${s.offset + 1}–${(s.offset + s.rows.size).coerceAtMost(s.totalCount.toInt())} / ${s.totalCount}", style = MaterialTheme.typography.labelSmall)
                                IconButton(onClick = vm::prevPage, enabled = s.offset > 0) { Icon(Icons.Rounded.ChevronLeft, contentDescription = null) }
                                IconButton(onClick = vm::nextPage, enabled = s.offset + SqliteViewModel.PAGE < s.totalCount) { Icon(Icons.Rounded.ChevronRight, contentDescription = null) }
                                IconButton(onClick = { adding = true }, enabled = s.columns.isNotEmpty()) { Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.c_sys_sqlite_add_row)) }
                            }
                        }
                    }
                    if (s.rowIdColumn < 0 && s.rows.isNotEmpty()) {
                        item {
                            Text(
                                stringResource(R.string.c_sys_sqlite_no_rowid),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                        }
                    }
                    if (s.rows.isEmpty()) {
                        item { Text(stringResource(R.string.c_sys_sqlite_no_rows), modifier = Modifier.padding(16.dp)) }
                    } else {
                        item {
                            val scroll = rememberScrollState()
                            Column(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    s.queryResultHeader(s).forEach { h ->
                                        Text(h, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(8.dp))
                                    }
                                }
                                HorizontalDivider()
                                s.rows.forEachIndexed { rowIndex, row ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                        row.forEachIndexed { colIndex, value ->
                                            val colName = s.headerName(colIndex)
                                            TextButton(
                                                onClick = {
                                                    if (s.rowIdColumn >= 0 && colIndex != s.rowIdColumn) {
                                                        editing = Triple(rowIndex, colName, value)
                                                    }
                                                },
                                            ) {
                                                Text(
                                                    value ?: "NULL",
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 13.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    color = if (value == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                                )
                                            }
                                        }
                                        if (s.rowIdColumn >= 0) {
                                            IconButton(onClick = { deleting = rowIndex }) {
                                                Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.c_sys_sqlite_delete_row))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                    item {
                        Text(
                            stringResource(R.string.c_sys_sqlite_query),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(start = 16.dp, bottom = 4.dp),
                        )
                    }
                    item {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = s.query,
                                onValueChange = vm::setQuery,
                                placeholder = { Text(stringResource(R.string.c_sys_sqlite_query_hint)) },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                            )
                            Button(onClick = vm::runQuery, modifier = Modifier.align(Alignment.End)) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                                Text(stringResource(R.string.c_sys_sqlite_run))
                            }
                            s.queryError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            s.queryResult?.let { result ->
                                if (result.affected >= 0) {
                                    Text(stringResource(R.string.c_sys_sqlite_affected, result.affected), style = MaterialTheme.typography.bodySmall)
                                } else if (result.rows.isEmpty()) {
                                    Text(stringResource(R.string.c_sys_sqlite_no_rows), style = MaterialTheme.typography.bodySmall)
                                } else {
                                    val scroll = rememberScrollState()
                                    Column(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            result.columns.forEach { h ->
                                                Text(h, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(8.dp))
                                            }
                                        }
                                        HorizontalDivider()
                                        result.rows.forEach { row ->
                                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                row.forEach { value ->
                                                    Text(value ?: "NULL", fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { (rowIndex, column, value) ->
        var text by remember { mutableStateOf(value.orEmpty()) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(stringResource(R.string.c_sys_sqlite_edit_cell)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(column, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text(stringResource(R.string.c_sys_sqlite_value)) },
                        placeholder = { Text(stringResource(R.string.c_sys_sqlite_null_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.saveCell(rowIndex, column, text); editing = null }) {
                    Text(stringResource(R.string.common_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { editing = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    if (adding) {
        AddRowDialog(
            columns = s.columns.map { it.name },
            onConfirm = { values -> vm.addRow(values); adding = false },
            onDismiss = { adding = false },
        )
    }

    deleting?.let { rowIndex ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.c_sys_sqlite_delete_row)) },
            text = { Text(stringResource(R.string.c_sys_sqlite_delete_row_body)) },
            confirmButton = {
                TextButton(onClick = { vm.deleteRow(rowIndex); deleting = null }) {
                    Text(stringResource(R.string.common_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

private fun SqliteUiState.queryResultHeader(s: SqliteUiState): List<String> {
    // Header for the browse table: rowid column first when present.
    val cols = s.columns.map { it.name }
    return if (s.rowIdColumn >= 0) listOf("rowid") + cols else cols
}

private fun SqliteUiState.headerName(colIndex: Int): String {
    val cols = columns.map { it.name }
    return if (rowIdColumn >= 0) {
        if (colIndex == 0) "rowid" else cols.getOrElse(colIndex - 1) { "" }
    } else {
        cols.getOrElse(colIndex) { "" }
    }
}

@Composable
private fun AddRowDialog(
    columns: List<String>,
    onConfirm: (List<String?>) -> Unit,
    onDismiss: () -> Unit,
) {
    val values = remember { columns.associateWith { mutableStateOf("") } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.c_sys_sqlite_add_row)) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(columns) { _, col ->
                    OutlinedTextField(
                        value = values[col]?.value.orEmpty(),
                        onValueChange = { values[col]?.value = it },
                        label = { Text(col, fontFamily = FontFamily.Monospace) },
                        placeholder = { Text(stringResource(R.string.c_sys_sqlite_null_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(columns.map { values[it]?.value }) }) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}
