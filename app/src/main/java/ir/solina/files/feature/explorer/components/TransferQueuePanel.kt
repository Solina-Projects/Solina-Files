package ir.solina.files.feature.explorer.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.fs.TransferQueue
import ir.solina.files.core.fs.TransferRequest
import ir.solina.files.core.util.Formatters
import ir.solina.files.feature.explorer.TaskState
import java.util.Locale

@Composable
internal fun TransferQueuePanel(
    task: TaskState?, paused: Boolean, waiting: List<TransferQueue.Entry>, recovery: List<TransferRequest>,
    toggle: () -> Unit, cancel: () -> Unit, remove: (String) -> Unit, resolve: (TransferRequest, Boolean) -> Unit,
) {
    val active = task?.takeIf { it.controllable }
    if (active == null && waiting.isEmpty() && recovery.isEmpty()) return
    var expanded by remember { mutableStateOf(active != null || recovery.isNotEmpty()) }
    val count = waiting.size + recovery.size + if (active == null) 0 else 1
    val title = stringResource(R.string.queue_title, count)
    val rate = if (paused && active != null) stringResource(R.string.queue_paused)
        else if (active != null && active.bytesPerSecond > 0) {
            val speed = stringResource(R.string.queue_rate, Formatters.size(active.bytesPerSecond))
            val eta = active.remainingSeconds?.let {
                val clock = String.format(Locale.ROOT, "%02d:%02d:%02d", it / 3600, it / 60 % 60, it % 60)
                stringResource(R.string.queue_eta, clock)
            }
            listOfNotNull(speed, eta).joinToString(" · ")
        } else ""
    if (!expanded) {
        Surface(onClick = { expanded = true }, color = MaterialTheme.colorScheme.secondaryContainer) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(rate, style = MaterialTheme.typography.labelSmall)
            }
        }
        return
    }
    AlertDialog(
        onDismissRequest = { expanded = false },
        title = { Text(title) },
        confirmButton = { TextButton(onClick = { expanded = false }) { Text(stringResource(R.string.queue_hide)) } },
        text = {
            LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (active != null) item {
                    Text(active.title, style = MaterialTheme.typography.titleMedium)
                    Text(active.detail, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (active.indeterminate) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(progress = { active.fraction }, modifier = Modifier.fillMaxWidth())
                    if (!active.indeterminate) Text("${(active.fraction * 100).toInt()}%")
                    if (!paused && rate.isNotEmpty()) Text(rate)
                    Row {
                        TextButton(onClick = toggle) {
                            Text(stringResource(if (paused) R.string.transfer_resume else R.string.transfer_pause))
                        }
                        TextButton(onClick = cancel) { Text(stringResource(R.string.common_cancel)) }
                    }
                }
                items(waiting, key = { it.request.id }) { entry ->
                    RequestInfo(entry.request)
                    TextButton(onClick = { remove(entry.request.id) }) { Text(stringResource(R.string.common_cancel)) }
                }
                if (recovery.isNotEmpty()) item {
                    Text(stringResource(R.string.queue_recovery), style = MaterialTheme.typography.bodyMedium)
                }
                items(recovery, key = { it.id }) { request ->
                    RequestInfo(request)
                    Row {
                        TextButton(onClick = { resolve(request, true) }) { Text(stringResource(R.string.transfer_resume)) }
                        TextButton(onClick = { resolve(request, false) }) { Text(stringResource(R.string.queue_discard)) }
                    }
                }
            }
        },
    )
}

@Composable
private fun RequestInfo(r: TransferRequest) {
    HorizontalDivider()
    Text(stringResource(if (r.move) R.string.common_move else R.string.common_copy) + " · ${r.items.size}")
    Text(stringResource(R.string.panes_from, "\u2066${r.source}\u2069"))
    Text(stringResource(R.string.panes_to, "\u2066${r.destination}\u2069"))
    Text(r.items.take(3).joinToString(" · ") { it.name } + if (r.items.size > 3) " …" else "",
        style = MaterialTheme.typography.bodySmall)
}
