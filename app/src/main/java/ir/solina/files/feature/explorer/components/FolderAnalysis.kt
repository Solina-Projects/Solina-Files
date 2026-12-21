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
import ir.solina.files.core.fs.AnalysisScope
import ir.solina.files.core.fs.analysisScope
import ir.solina.files.core.fs.DuplicateReport
import ir.solina.files.core.fs.findDuplicates
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.util.Formatters
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun FolderAnalysis(
    visible: List<FileItem>,
    showHidden: Boolean,
    filter: String,
    dismiss: () -> Unit,
    select: (List<String>) -> Unit,
) {
    var recursive by remember { mutableStateOf(false) }
    var scope by remember(visible, recursive, showHidden, filter) { mutableStateOf<AnalysisScope?>(null) }
    var scanning by remember(visible, recursive, showHidden, filter) { mutableStateOf(false) }
    var result by remember(visible, recursive, showHidden, filter) { mutableStateOf<DuplicateReport?>(null) }
    var expanded by remember(result) { mutableStateOf<List<File>?>(null) }
    val list = scope?.files.orEmpty()
    val total = scope?.total ?: 0L
    LaunchedEffect(visible, recursive, showHidden, filter) {
        scope = analysisScope(visible, recursive, showHidden, filter)
    }
    LaunchedEffect(scanning, scope) {
        if (scanning) result = withContext(Dispatchers.IO) { findDuplicates(list.map { File(it.path) }) }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.analysis_title)) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    FilterChip(
                        selected = recursive,
                        onClick = { recursive = !recursive },
                        label = { Text(stringResource(R.string.analysis_recursive)) },
                    )
                    Text(stringResource(if (recursive) R.string.analysis_tree_scope else R.string.analysis_scope))
                    val skipped = scope?.skippedFolders ?: 0
                    if (skipped > 0) Text(stringResource(R.string.analysis_skipped_dirs, skipped))
                    if (scope != null) Text(Formatters.number(list.size.toLong()) + " · " + Formatters.size(total),
                        style = MaterialTheme.typography.titleLarge)
                }
                if (scope == null || (scanning && result == null)) {
                    item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                } else if (scanning) {
                    result?.let { report ->
                        item {
                            val summary = if (recursive) R.string.analysis_tree_result else R.string.analysis_result
                            Text(stringResource(summary, report.groups.size, report.unreadable))
                            val bytes = report.recoverable
                            if (bytes != null) {
                                Text(stringResource(R.string.analysis_recoverable, Formatters.size(bytes)),
                                    style = MaterialTheme.typography.titleMedium)
                            } else if (report.groups.isNotEmpty()) {
                                Text(stringResource(R.string.analysis_no_estimate))
                            }
                        }
                        report.groups.forEach { group ->
                            item {
                                OutlinedButton(onClick = {
                                    if (recursive) expanded = if (expanded == group) null else group
                                    else select(group.map { it.path })
                                }, modifier = Modifier.fillMaxWidth()) {
                                    Column {
                                        val size = scope?.sizes?.get(group.first().path) ?: 0L
                                        Text(Formatters.number(group.size.toLong()) + " × " + Formatters.size(size))
                                        group.take(3).forEach { Text(it.name, maxLines = 1) }
                                        if (group.size > 3) Text("…")
                                    }
                                }
                            }
                            if (recursive && expanded == group) {
                                items(group) { file -> Text(file.path, style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                } else {
                    if (list.size > 1) item {
                        Button(onClick = { scanning = true }) { Text(stringResource(R.string.analysis_duplicates)) }
                    }
                    items(list.take(10)) { file ->
                        Column {
                            Text(if (recursive) file.path else file.name, maxLines = 2)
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
