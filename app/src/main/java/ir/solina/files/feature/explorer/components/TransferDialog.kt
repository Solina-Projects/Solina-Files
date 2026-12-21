package ir.solina.files.feature.explorer.components

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.util.Formatters
import ir.solina.files.feature.explorer.knownSelectionSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.fs.Conflict

@Composable
fun TransferDialog(
    move: Boolean,
    count: Int,
    destination: String,
    conflicts: List<String> = emptyList(),
    items: List<FileItem> = emptyList(),
    source: String? = null,
    onConfirm: (Conflict) -> Unit,
    onDismiss: () -> Unit,
) {
    var conflict by remember(destination, items, conflicts) { mutableStateOf(Conflict.KEEP_BOTH) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (move) R.string.common_move else R.string.common_copy)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val n = conflicts.size
                val size = remember(items) { knownSelectionSize(items, emptyMap()) }
                Text(Formatters.number(count.toLong()) + (size?.let { " · " + Formatters.size(it) } ?: ""),
                    style = MaterialTheme.typography.titleMedium)
                source?.let {
                    Text(stringResource(R.string.panes_from, "\u2066$it\u2069"), fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(vertical = 8.dp))
                }
                Text(stringResource(R.string.transfer_destination_label), style = MaterialTheme.typography.labelLarge)
                Text("\u2066$destination\u2069", fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp))
                if (n == 0) {
                    items.take(5).forEach { Text("• ${it.name}") }
                    if (count > 5) Text("…")
                    return@Column
                }
                val header = if (n == 1) {
                    stringResource(R.string.explorer_conflict_one, conflicts.first())
                } else {
                    stringResource(R.string.explorer_conflict_many, n, count)
                }
                Text(header)
                if (n > 1) {
                    val list = conflicts.take(6).joinToString("\n") { "• $it" } + if (n > 6) "\n• …" else ""
                    Text(
                        list,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Text(stringResource(R.string.explorer_conflict_question), style = MaterialTheme.typography.labelLarge)
                Column(Modifier.selectableGroup()) {
                    listOf(
                        Conflict.KEEP_BOTH to stringResource(R.string.explorer_conflict_keep_both),
                        Conflict.OVERWRITE to stringResource(R.string.explorer_conflict_replace),
                        Conflict.SKIP to stringResource(R.string.common_skip),
                    ).forEach { (option, label) ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .selectable(selected = conflict == option, onClick = { conflict = option }, role = Role.RadioButton)
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = conflict == option, onClick = null)
                            Text(label, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(conflict) }) { Text(stringResource(if (move) R.string.common_move else R.string.common_copy)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}
