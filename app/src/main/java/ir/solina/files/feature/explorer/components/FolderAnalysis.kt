package ir.solina.files.feature.explorer.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.compose.material3.*
import androidx.compose.runtime.*
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import ir.solina.files.core.download.DownloadEngine
import ir.solina.files.core.download.DownloadStatus
import ir.solina.files.core.util.FileKind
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

private class AnalysisPage(val title: Int, val rows: List<FileItem>)

@Suppress("DEPRECATION")
private suspend fun downloadStates(context: Context): Map<String, Boolean> = buildMap {
    DownloadEngine.init(context.applicationContext)
    for (item in DownloadEngine.items.value.sortedBy { it.createdAt }) {
        currentCoroutineContext().ensureActive()
        val path = item.destPath ?: item.destUri?.let { uri ->
            runCatching {
                context.contentResolver.query(Uri.parse(uri), arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            }.getOrNull()
        } ?: continue
        put(path, item.status in listOf(DownloadStatus.FAILED, DownloadStatus.CANCELLED, DownloadStatus.RESTART_REQUIRED))
    }
}

@Composable
internal fun FolderAnalysis(
    visible: List<FileItem>,
    showHidden: Boolean,
    filter: String,
    dismiss: () -> Unit,
    select: (List<String>) -> Unit,
) {
    val context = LocalContext.current
    var recursive by remember { mutableStateOf(false) }
    var scope by remember(visible, recursive, showHidden, filter) { mutableStateOf<AnalysisScope?>(null) }
    var scanning by remember(visible, recursive, showHidden, filter) { mutableStateOf(false) }
    var result by remember(visible, recursive, showHidden, filter) { mutableStateOf<DuplicateReport?>(null) }
    var expanded by remember(result) { mutableStateOf<List<File>?>(null) }
    var page by remember(scope) { mutableStateOf<AnalysisPage?>(null) }
    val list = scope?.files.orEmpty()
    val total = scope?.total ?: 0L
    LaunchedEffect(visible, recursive, showHidden, filter) {
        val downloads = withContext(Dispatchers.IO) { downloadStates(context) }
        scope = analysisScope(visible, recursive, showHidden, filter, downloads)
    }
    LaunchedEffect(scanning, scope) {
        if (scanning) result = withContext(Dispatchers.IO) { findDuplicates(list.map { File(it.path) }) }
    }
    val overviewScroll = rememberLazyListState()
    val detailScroll = if (page != null || scanning) rememberLazyListState() else overviewScroll
    fun back() {
        scanning = false
        result = null
        page = null
    }
    AlertDialog(
        onDismissRequest = { if (scanning || page != null) back() else dismiss() },
        title = { Text(stringResource(R.string.analysis_title)) },
        text = {
            LazyColumn(state = detailScroll, verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                } else if (page != null) {
                    page?.let { detail ->
                        item { Text(stringResource(detail.title), style = MaterialTheme.typography.titleMedium) }
                        items(detail.rows) { file ->
                            Column {
                                Text(if (recursive) file.path else file.name)
                                if (detail.title != R.string.analysis_empty) {
                                    val date = if (file.lastModified > 0) " · " + Formatters.shortDate(file.lastModified) else ""
                                    Text(Formatters.size(file.size) + date, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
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
                    scope?.let { data ->
                        item {
                            Column {
                                fun showPage(title: Int, rows: List<FileItem>) { page = AnalysisPage(title, rows) }
                                AnalysisRow(R.string.analysis_large, data.large) { showPage(R.string.analysis_large, data.large) }
                                AnalysisRow(R.string.analysis_old, data.old) { showPage(R.string.analysis_old, data.old) }
                                AnalysisRow(R.string.analysis_partial, data.partial) { showPage(R.string.analysis_partial, data.partial) }
                                if (recursive) {
                                    AnalysisRow(R.string.analysis_folders, data.folders) { showPage(R.string.analysis_folders, data.folders) }
                                    AnalysisRow(R.string.analysis_empty, data.empty) { showPage(R.string.analysis_empty, data.empty) }
                                }
                            }
                        }
                        if (data.categories.isNotEmpty()) item {
                            Text(stringResource(R.string.analysis_categories), style = MaterialTheme.typography.titleMedium)
                        }
                        items(data.categories) { (kind, rows, size) ->
                            val title = if (kind == FileKind.BINARY) R.string.props_other else kind.label
                            Column {
                                AnalysisRow(title, rows, size) { page = AnalysisPage(title, rows) }
                                LinearProgressIndicator(
                                    progress = { (size.toFloat() / total.coerceAtLeast(1L)).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                    if (list.isNotEmpty()) item {
                        Text(stringResource(R.string.analysis_largest), style = MaterialTheme.typography.titleMedium)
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
        dismissButton = {
            if (scanning || page != null) TextButton(onClick = { back() }) { Text(stringResource(R.string.common_back)) }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.common_close)) } },
    )
}

@Composable
private fun AnalysisRow(title: Int, rows: List<FileItem>, bytes: Long? = null, open: () -> Unit) {
    TextButton(onClick = open, enabled = rows.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(title), modifier = Modifier.weight(1f))
        Text(Formatters.number(rows.size.toLong()) + (bytes?.let { " · " + Formatters.size(it) } ?: ""))
    }
}
