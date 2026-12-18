package ir.solina.files.feature.explorer.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.fs.DuplicateReport
import ir.solina.files.core.fs.findDuplicates
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.util.Formatters
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun FolderAnalysis(visible: List<FileItem>, dismiss: () -> Unit, select: (List<String>) -> Unit) {
    val files by produceState<List<FileItem>?>(null, visible) {
        value = withContext(Dispatchers.Default) {
            visible.filter { !it.isDirectory && !it.isSymlink }.sortedByDescending { it.size }
        }
    }
    var scanning by remember(visible) { mutableStateOf(false) }
    var result by remember(visible) { mutableStateOf<DuplicateReport?>(null) }
    val list = files.orEmpty()
    val total = remember(list) { list.sumOf { it.size.coerceAtLeast(0L) } }
    LaunchedEffect(scanning, files) {
        if (scanning) result = findDuplicates(list.map { File(it.path) })
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.analysis_title)) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text(stringResource(R.string.analysis_scope))
                    Text(Formatters.number(list.size.toLong()) + " · " + Formatters.size(total),
                        style = MaterialTheme.typography.titleLarge)
                }
                if (files == null || (scanning && result == null)) {
                    item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                } else if (scanning) {
                    result?.let { report ->
                        item { Text(stringResource(R.string.analysis_result, report.groups.size, report.unreadable)) }
                        items(report.groups) { group ->
                            OutlinedButton(onClick = { select(group.map { it.path }) }, modifier = Modifier.fillMaxWidth()) {
                                Column {
                                    Text(Formatters.number(group.size.toLong()) + " × " + Formatters.size(list.firstOrNull { it.path == group.first().path }?.size ?: 0L))
                                    group.take(3).forEach { Text(it.name, maxLines = 1) }
                                    if (group.size > 3) Text("…")
                                }
                            }
                        }
                    }
                } else {
                    if (list.size > 1) item {
                        Button(onClick = { scanning = true }) { Text(stringResource(R.string.analysis_duplicates)) }
                    }
                    items(list.take(10)) { file ->
                        Column {
                            Text(file.name, maxLines = 2)
                            Text(Formatters.size(file.size), style = MaterialTheme.typography.labelSmall)
                            LinearProgressIndicator(progress = { (file.size.toFloat() / total.coerceAtLeast(1L)).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.common_close)) } },
    )
}
