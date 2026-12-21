package ir.solina.files.feature.explorer.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import ir.solina.files.core.fs.CopyStatus
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ir.solina.files.R
import ir.solina.files.feature.explorer.OperationLog
import java.text.DateFormat
import java.util.Date

@Composable
internal fun OperationHistoryDialog(log: OperationLog, dismiss: () -> Unit) {
    val entries by log.history.collectAsStateWithLifecycle()
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    var expanded by remember { mutableStateOf<Long?>(null) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.session_operations)) },
        text = {
            if (entries.isEmpty()) Text(stringResource(R.string.c2_web_empty_history))
            else LazyColumn {
                entries.forEach { entry ->
                    item {
                        Column(Modifier.padding(vertical = 8.dp)) {
                            Text(entry.title + " · " + time.format(Date(entry.time)), style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(R.string.operation_summary, entry.completed, entry.failed, entry.skipped),
                                color = if (entry.failed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (entry.renameFailures.isNotEmpty()) {
                        items(entry.renameFailures) { name ->
                            Text(name, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (entry.files.isNotEmpty()) {
                        item {
                            TextButton(onClick = { expanded = if (expanded == entry.time) null else entry.time }) {
                                Text(stringResource(R.string.copy_result_details, entry.files.size))
                            }
                        }
                        if (expanded == entry.time) items(entry.files) { (name, status) ->
                            val label = when (status) {
                                CopyStatus.VERIFIED -> R.string.copy_result_verified
                                CopyStatus.FAILED -> R.string.copy_result_failed
                                CopyStatus.INVALID -> R.string.copy_result_invalid
                                CopyStatus.SKIPPED -> R.string.copy_result_skipped
                                CopyStatus.NO_SPACE -> R.string.copy_result_space
                            }
                            Text(name + " · " + stringResource(label), modifier = Modifier.padding(vertical = 4.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.common_close)) } },
        dismissButton = { if (entries.isNotEmpty()) TextButton(onClick = log::clear) { Text(stringResource(R.string.c2_web_clear_history)) } },
    )
}
