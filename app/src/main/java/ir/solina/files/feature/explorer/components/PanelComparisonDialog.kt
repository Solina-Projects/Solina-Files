package ir.solina.files.feature.explorer.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ir.solina.files.R
import ir.solina.files.core.compare.*
import ir.solina.files.core.fs.Conflict
import ir.solina.files.feature.explorer.PaneState
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PanelStatus.label get() = when (this) {
    PanelStatus.SOURCE_ONLY -> R.string.panes_only_source
    PanelStatus.TARGET_ONLY -> R.string.panes_only_target
    PanelStatus.DIFFERENT -> R.string.panes_different
    PanelStatus.SOURCE_NEWER -> R.string.panes_source_newer
    PanelStatus.TARGET_NEWER -> R.string.panes_target_newer
    PanelStatus.SAME -> R.string.panes_same
    PanelStatus.PENDING -> R.string.panes_pending
    PanelStatus.UNREADABLE -> R.string.compare_unreadable
}

private val PanelStatus.mark get() = when (this) {
    PanelStatus.SOURCE_ONLY -> "+"
    PanelStatus.TARGET_ONLY -> "−"
    PanelStatus.SAME -> "="
    PanelStatus.DIFFERENT -> "≠"
    PanelStatus.SOURCE_NEWER, PanelStatus.TARGET_NEWER -> "◷"
    PanelStatus.PENDING -> "…"
    PanelStatus.UNREADABLE -> "?"
}

@Composable
internal fun PanelComparisonDialog(
    first: PaneState, second: PaneState, showHidden: Boolean,
    dismiss: () -> Unit,
    apply: (reversed: Boolean, rows: List<PanelRow>, move: Boolean?, conflict: Conflict) -> Unit,
) {
    var reversed by remember { mutableStateOf(false) }
    val src = if (reversed) second else first
    val dst = if (reversed) first else second
    var rows by remember { mutableStateOf(emptyList<PanelRow>()) }
    var busy by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf<PanelStatus?>(null) }
    val selected = remember { mutableStateMapOf<String, Boolean>() }
    var preview by remember { mutableStateOf<Boolean?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(reversed) {
        try {
            rows = withContext(Dispatchers.Default) { PanelComparison.rows(src.items, dst.items, showHidden, null) }
            val result = withContext(Dispatchers.IO) {
                val changes = FolderCompare.compare(File(src.path), File(dst.path))
                if (changes.any { it.path == "." }) throw IOException()
                PanelComparison.rows(src.items, dst.items, showHidden, changes)
            }
            filter = null
            rows = result
        } catch (_: IOException) {
            failed = true
        } catch (_: SecurityException) {
            failed = true
        } finally {
            busy = false
        }
    }
    val groups = remember(rows) { rows.groupBy { it.status } }
    val visible = filter?.let { groups[it].orEmpty() } ?: rows
    val chosen by remember(rows) { derivedStateOf { rows.filter { selected.containsKey(it.name) } } }
    fun verify(move: Boolean, conflict: Conflict? = null) {
        if (checking) return
        checking = true
        val snapshot = chosen
        scope.launch {
            val valid = withContext(Dispatchers.IO) {
                try { PanelComparison.valid(src.path, dst.path, snapshot) }
                catch (_: IOException) { false }
                catch (_: SecurityException) { false }
            }
            checking = false
            if (!valid) {
                preview = null
                failed = true
            } else if (conflict == null) preview = move
            else apply(reversed, snapshot, move, conflict)
        }
    }
    preview?.let { move ->
        TransferDialog(
            move = move, count = chosen.size, source = src.path, destination = dst.path,
            items = chosen.mapNotNull { it.source },
            conflicts = chosen.filter { it.target != null }.map { it.name },
            onDismiss = { if (!checking) preview = null },
            onConfirm = { verify(move, it) },
        )
        return
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.panes_title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(enabled = !busy && !checking && !failed, onClick = {
                        selected.clear()
                        filter = null
                        busy = true
                        rows = emptyList()
                        reversed = !reversed
                    }) { Text(stringResource(R.string.panes_swap)) }
                    TextButton(onClick = dismiss) { Text(stringResource(R.string.common_close)) }
                }
                key(filter, reversed) {
                    LazyColumn(Modifier.weight(1f)) {
                        item {
                            for ((label, path) in listOf(R.string.panes_from to src.path, R.string.panes_to to dst.path)) {
                                Text(stringResource(label, "\u2066$path\u2069"), Modifier.horizontalScroll(rememberScrollState()),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            if (busy || checking) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (failed) {
                                Text(stringResource(R.string.panes_stale), color = MaterialTheme.colorScheme.error)
                                return@item
                            }
                            if (busy) Text(stringResource(R.string.panes_pending))
                            if (!busy && rows.isEmpty()) Text(stringResource(R.string.panes_empty))
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for ((status, group) in groups) {
                                    FilterChip(selected = status == filter, enabled = !busy && !checking,
                                        onClick = { filter = if (filter == status) null else status },
                                        label = { Text("${status.mark} ${stringResource(status.label)} (${group.size})") })
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(enabled = !busy && !checking && visible.any { it.selectable },
                                    onClick = { visible.filter { it.selectable }.forEach { selected[it.name] = true } }
                                ) { Text(stringResource(R.string.common_select_all)) }
                                TextButton(enabled = !checking && selected.isNotEmpty(), onClick = { selected.clear() }) {
                                    Text(stringResource(R.string.common_clear_selection))
                                }
                                Text("(${selected.size})")
                            }
                        }
                        if (failed) return@LazyColumn
                        items(visible, key = { it.name }) { row ->
                            val checked = row.name in selected
                            val enabled = row.selectable && !checking
                            Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Checkbox) {
                                if (it) selected[row.name] = true else selected.remove(row.name)
                            }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked, onCheckedChange = null, enabled = enabled)
                                Column(Modifier.weight(1f).padding(8.dp)) {
                                    Text(row.name)
                                    Text("${row.status.mark} ${stringResource(row.status.label)}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (row.status == PanelStatus.UNREADABLE) MaterialTheme.colorScheme.error
                                            else MaterialTheme.colorScheme.primary)
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                val ready = !failed && selected.isNotEmpty() && !checking && !busy
                val canTransfer = ready && chosen.all { it.transferable }
                if (canTransfer) Text(stringResource(R.string.panes_preview), style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(enabled = ready, onClick = { apply(reversed, chosen, null, Conflict.KEEP_BOTH) }) {
                        Text(stringResource(R.string.common_select))
                    }
                    Button(enabled = canTransfer && !dst.readOnly, onClick = { verify(false) }) { Text(stringResource(R.string.common_copy)) }
                    OutlinedButton(enabled = canTransfer && !src.readOnly && !dst.readOnly, onClick = { verify(true) }) {
                        Text(stringResource(R.string.common_move))
                    }
                }
            }
        }
    }
}
