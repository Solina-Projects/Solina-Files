// Batch C, gap 28 — downloads list screen UI.
package ir.solina.files.feature.download

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.download.DownloadItem
import ir.solina.files.core.download.DownloadStatus
import ir.solina.files.core.util.Formatters

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(
    onBack: () -> Unit,
    onLocate: (String, String?) -> Unit,
    vm: DownloadsViewModel = viewModel(),
) {
    val items by vm.items.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    var url by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<DownloadItem?>(null) }
    var restarting by remember { mutableStateOf<DownloadItem?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) } },
                title = { Text(stringResource(R.string.c2_dl_title)) },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            Text(
                stringResource(R.string.c2_dl_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; vm.clearMessage() },
                    label = { Text(stringResource(R.string.c2_dl_url)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { vm.add(url); url = "" }),
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(
                    onClick = { vm.add(url); url = "" },
                    enabled = url.isNotBlank(),
                    modifier = Modifier.padding(start = 8.dp),
                ) { Text(stringResource(R.string.c2_dl_add)) }
            }
            message?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
            }
            if (items.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.c2_dl_empty), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxSize().padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(items, key = { it.id }) { item ->
                        DownloadRow(
                            item = item,
                            onCancel = { vm.cancel(item) },
                            onRetry = { vm.retry(item) },
                            onRemove = { removing = item },
                            onRestart = { restarting = item },
                            onOpen = {
                                val folder = ir.solina.files.core.download.DownloadEngine.downloadsFolder().absolutePath
                                onLocate(folder, item.fileName)
                            },
                        )
                    }
                    item { Box(Modifier.padding(bottom = 16.dp)) }
                }
            }
        }
    }
    removing?.let { item ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.c2_dl_remove_title)) },
            text = { Text(stringResource(R.string.c2_dl_remove_body)) },
            confirmButton = { TextButton(onClick = { removing = null; vm.remove(item) }) { Text(stringResource(R.string.common_delete)) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    restarting?.let { item ->
        AlertDialog(
            onDismissRequest = { restarting = null },
            title = { Text(stringResource(R.string.c2_dl_restart)) },
            text = { Text(stringResource(R.string.c2_dl_restart_body)) },
            confirmButton = { TextButton(onClick = { restarting = null; vm.restart(item) }) { Text(stringResource(R.string.c2_dl_restart)) } },
            dismissButton = { TextButton(onClick = { restarting = null }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}

@Composable
private fun DownloadRow(
    item: DownloadItem,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
    onRestart: () -> Unit,
    onOpen: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.fileName, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        item.sourceHost,
                        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                IconButton(onClick = onRemove, enabled = item.status != DownloadStatus.FINALIZING) {
                    Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.common_delete))
                }
            }
            Text(
                statusText(item),
                style = MaterialTheme.typography.bodySmall,
                color = if (item.status in listOf(DownloadStatus.FAILED, DownloadStatus.RESTART_REQUIRED)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (item.status == DownloadStatus.FINALIZING) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (item.status == DownloadStatus.DOWNLOADING) {
                if (item.totalBytes > 0) {
                    LinearProgressIndicator(
                        progress = (item.downloadedBytes.toFloat() / item.totalBytes.toFloat()).coerceIn(0f, 1f),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (item.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.WAITING_NETWORK -> {
                        TextButton(onClick = onCancel) { Text(stringResource(R.string.c2_dl_pause)) }
                    }
                    DownloadStatus.DONE -> {
                        TextButton(onClick = onOpen) { Text(stringResource(R.string.c2_dl_open)) }
                    }
                    DownloadStatus.FAILED, DownloadStatus.CANCELLED -> {
                        TextButton(onClick = onRetry, enabled = item.url.isNotEmpty()) { Text(stringResource(R.string.c2_dl_resume)) }
                    }
                    DownloadStatus.RESTART_REQUIRED -> {
                        TextButton(onClick = onRestart, enabled = item.url.isNotEmpty()) { Text(stringResource(R.string.c2_dl_restart)) }
                    }
                    DownloadStatus.FINALIZING -> Unit
                }
            }
        }
    }
}

@Composable
private fun statusText(item: DownloadItem): String {
    val sizeText = if (item.totalBytes > 0) {
        stringResource(
            R.string.c2_dl_size,
            Formatters.size(item.downloadedBytes),
            Formatters.size(item.totalBytes),
        )
    } else if (item.downloadedBytes > 0) {
        Formatters.size(item.downloadedBytes)
    } else {
        stringResource(R.string.c2_dl_unknown_size)
    }
    return when (item.status) {
        DownloadStatus.QUEUED -> stringResource(R.string.c2_dl_queued)
        DownloadStatus.DOWNLOADING -> stringResource(
            R.string.c2_dl_downloading,
            if (item.totalBytes > 0) (item.downloadedBytes.toDouble() / item.totalBytes * 100).coerceIn(0.0, 100.0).toInt() else 0,
        ) + " · " + sizeText
        DownloadStatus.WAITING_NETWORK -> (item.error ?: stringResource(R.string.c2_dl_waiting_network)) + " · " + sizeText
        DownloadStatus.FINALIZING -> stringResource(R.string.c2_dl_finalizing) + " · " + sizeText
        DownloadStatus.RESTART_REQUIRED -> (item.error ?: stringResource(R.string.c2_dl_restart_reason)) + " · " + sizeText
        DownloadStatus.DONE -> stringResource(R.string.c2_dl_done) + " · " + sizeText
        DownloadStatus.FAILED -> stringResource(R.string.c2_dl_failed, item.error ?: "") + " · " + sizeText
        DownloadStatus.CANCELLED -> stringResource(R.string.c2_dl_paused) + " · " + sizeText
    }
}
