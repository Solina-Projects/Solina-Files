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
                            onRemove = { vm.remove(item) },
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
}

@Composable
private fun DownloadRow(
    item: DownloadItem,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
    onOpen: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.fileName, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        item.sourceHost,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                IconButton(onClick = onRemove) {
                    Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.common_delete))
                }
            }
            Text(
                statusText(item),
                style = MaterialTheme.typography.bodySmall,
                color = if (item.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (item.status == DownloadStatus.DOWNLOADING) {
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
                    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
                        TextButton(onClick = onCancel) { Text(stringResource(R.string.c2_dl_cancel)) }
                    }
                    DownloadStatus.DONE -> {
                        TextButton(onClick = onOpen) { Text(stringResource(R.string.c2_dl_open)) }
                    }
                    DownloadStatus.FAILED, DownloadStatus.CANCELLED -> {
                        TextButton(onClick = onRetry, enabled = item.url.isNotEmpty()) { Text(stringResource(R.string.c2_dl_retry)) }
                    }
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
            if (item.totalBytes > 0) (item.downloadedBytes * 100 / item.totalBytes).toInt() else 0,
        ) + " · " + sizeText
        DownloadStatus.DONE -> stringResource(R.string.c2_dl_done) + " · " + sizeText
        DownloadStatus.FAILED -> stringResource(R.string.c2_dl_failed, item.error ?: "") + " · " + sizeText
        DownloadStatus.CANCELLED -> stringResource(R.string.c2_dl_cancelled) + " · " + sizeText
    }
}
