// Batch C: text batch merge / encoding transcode.
// Merge several text files into one, or re-encode them (for example
// GBK / windows-1256 to UTF-8). Files are picked with the system picker;
// output is written to Downloads. Binary files are skipped.
package ir.solina.files.feature.docs

import android.app.Application
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.text.LineEnding
import ir.solina.files.core.text.MergeInput
import ir.solina.files.core.text.TextBatch
import ir.solina.files.core.text.TextEncoding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.Charset

enum class TextBatchMode { MERGE, TRANSCODE }

data class PickedTextFile(val uri: Uri, val name: String, val cacheFile: File)

data class TextBatchUiState(
    val files: List<PickedTextFile> = emptyList(),
    val mode: TextBatchMode = TextBatchMode.MERGE,
    val sourceCharset: Charset? = null,
    val targetCharset: Charset = Charsets.UTF_8,
    val separator: String = "",
    val headers: Boolean = true,
    val lineEnding: LineEnding = LineEnding.LF,
    val outputName: String = "merged.txt",
    val running: Boolean = false,
    val result: String? = null,
)

class TextBatchViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(TextBatchUiState())
    val state: StateFlow<TextBatchUiState> = _state.asStateFlow()

    fun addFiles(picked: List<PickedTextFile>) {
        _state.update { it.copy(files = it.files + picked.filter { f -> it.files.none { old -> old.uri == f.uri } }) }
    }

    fun removeFile(uri: Uri) {
        _state.update { state ->
            val removed = state.files.firstOrNull { it.uri == uri }
            removed?.cacheFile?.delete()
            state.copy(files = state.files.filter { it.uri != uri })
        }
    }

    fun setMode(mode: TextBatchMode) = _state.update { it.copy(mode = mode) }
    fun setSourceCharset(charset: Charset?) = _state.update { it.copy(sourceCharset = charset) }
    fun setTargetCharset(charset: Charset) = _state.update { it.copy(targetCharset = charset) }
    fun setSeparator(value: String) = _state.update { it.copy(separator = value) }
    fun setHeaders(value: Boolean) = _state.update { it.copy(headers = value) }
    fun setLineEnding(value: LineEnding) = _state.update { it.copy(lineEnding = value) }
    fun setOutputName(value: String) = _state.update { it.copy(outputName = value) }

    fun run() {
        val current = _state.value
        if (current.files.isEmpty() || current.running) return
        _state.update { it.copy(running = true, result = null) }
        viewModelScope.launch {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
            val inputs = current.files.map { MergeInput(it.cacheFile, current.sourceCharset) }
            val message = runCatching {
                withContext(Dispatchers.IO) {
                    when (current.mode) {
                        TextBatchMode.MERGE -> {
                            val name = current.outputName.ifBlank { "merged.txt" }
                            require(name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\u0000' }) { tr(R.string.common_invalid_name) }
                            val output = File(downloads, name)
                            val result = TextBatch.merge(inputs, output, current.targetCharset, current.separator, current.headers, current.lineEnding)
                            val skipped = if (result.skipped.isEmpty()) "" else " (" + result.skipped.joinToString(", ") + ")"
                            tr(R.string.c_docs_text_batch_done, result.output.name + skipped)
                        }
                        TextBatchMode.TRANSCODE -> {
                            val results = TextBatch.transcode(inputs, downloads, current.targetCharset, TextBatch.transcodeSuffix(current.targetCharset))
                            val done = results.count { it.output != null }
                            val failed = results.filter { it.output == null }.map { it.input.name }
                            val suffix = if (failed.isEmpty()) "" else " (" + failed.joinToString(", ") + ")"
                            tr(R.string.c_docs_text_batch_done, done.toString() + suffix)
                        }
                    }
                }
            }
            _state.update {
                it.copy(
                    running = false,
                    result = message.getOrElse { e -> tr(R.string.c_docs_text_batch_failed, e.message) },
                )
            }
        }
    }

    override fun onCleared() {
        _state.value.files.forEach { it.cacheFile.delete() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextBatchScreen(
    onBack: () -> Unit,
    vm: TextBatchViewModel = viewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val result = state.result
    androidx.activity.compose.BackHandler { onBack() }
    androidx.compose.runtime.LaunchedEffect(result) {
        result?.let { snackbar.showSnackbar(it) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        scope.launch(Dispatchers.IO) {
            val picked = uris.mapNotNull { uri ->
                runCatching {
                    val name = queryName(context, uri) ?: "text.txt"
                    val dir = File(context.cacheDir, "textbatch").apply { mkdirs() }
                    val cacheFile = File(dir, uniqueCacheName(dir, name))
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        cacheFile.outputStream().use { input.copyTo(it) }
                    } ?: return@runCatching null
                    PickedTextFile(uri, name, cacheFile)
                }.getOrNull()
            }
            vm.addFiles(picked)
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.c_docs_text_batch_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { vm.setMode(TextBatchMode.MERGE) },
                    enabled = state.mode != TextBatchMode.MERGE,
                ) { Text(stringResource(R.string.c_docs_text_batch_merge)) }
                Button(
                    onClick = { vm.setMode(TextBatchMode.TRANSCODE) },
                    enabled = state.mode != TextBatchMode.TRANSCODE,
                ) { Text(stringResource(R.string.c_docs_text_batch_transcode)) }
            }
            OutlinedButton(onClick = { picker.launch("text/*") }) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Text(stringResource(R.string.c_docs_text_batch_add_files))
            }
            if (state.files.isEmpty()) {
                Text(
                    stringResource(R.string.c_docs_text_batch_no_files),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    stringResource(R.string.c_docs_text_batch_files, state.files.size),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (file in state.files) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        IconButton(onClick = { vm.removeFile(file.uri) }) {
                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.common_remove))
                        }
                    }
                }
            }
            CharsetPicker(
                label = stringResource(R.string.c_docs_text_batch_source),
                selected = state.sourceCharset?.name() ?: stringResource(R.string.c_docs_text_batch_auto),
                options = listOf(null) + TextEncoding.choices,
                optionLabel = { it?.name() ?: "" },
                autoLabel = stringResource(R.string.c_docs_text_batch_auto),
                onSelect = { vm.setSourceCharset(it) },
            )
            CharsetPicker(
                label = stringResource(R.string.c_docs_text_batch_target),
                selected = state.targetCharset.name(),
                options = TextEncoding.choices,
                optionLabel = { it?.name() ?: "" },
                autoLabel = null,
                onSelect = { it?.let { vm.setTargetCharset(it) } },
            )
            if (state.mode == TextBatchMode.MERGE) {
                OutlinedTextField(
                    value = state.separator,
                    onValueChange = { vm.setSeparator(it) },
                    label = { Text(stringResource(R.string.c_docs_text_batch_separator)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = state.headers, onCheckedChange = { vm.setHeaders(it) })
                    Text(stringResource(R.string.c_docs_text_batch_headers), style = MaterialTheme.typography.bodyMedium)
                }
                LineEndingPicker(
                    selected = state.lineEnding,
                    onSelect = { vm.setLineEnding(it) },
                )
                OutlinedTextField(
                    value = state.outputName,
                    onValueChange = { vm.setOutputName(it) },
                    label = { Text(stringResource(R.string.c_docs_text_batch_output_name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Button(
                onClick = { vm.run() },
                enabled = state.files.isNotEmpty() && !state.running,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.c_docs_text_batch_run)) }
            Text(
                stringResource(R.string.c_docs_text_batch_hint) + " · " + stringResource(R.string.c_docs_text_batch_output_dir),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CharsetPicker(
    label: String,
    selected: String,
    options: List<Charset?>,
    optionLabel: (Charset?) -> String,
    autoLabel: String?,
    onSelect: (Charset?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            TextButton(onClick = { open = true }) { Text(selected) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                if (autoLabel != null) {
                    DropdownMenuItem(
                        text = { Text(autoLabel) },
                        onClick = { open = false; onSelect(null) },
                    )
                }
                for (option in options) {
                    if (option == null) continue
                    DropdownMenuItem(
                        text = { Text(optionLabel(option)) },
                        onClick = { open = false; onSelect(option) },
                    )
                }
            }
        }
    }
}

@Composable
private fun LineEndingPicker(selected: LineEnding, onSelect: (LineEnding) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(stringResource(R.string.c_docs_text_batch_line_endings), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            TextButton(onClick = { open = true }) { Text(selected.label) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (ending in LineEnding.entries) {
                    DropdownMenuItem(
                        text = { Text(ending.label) },
                        onClick = { open = false; onSelect(ending) },
                    )
                }
            }
        }
    }
}

private fun queryName(context: android.content.Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
}

private fun uniqueCacheName(dir: File, name: String): String {
    if (!File(dir, name).exists()) return name
    val base = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "")
    var n = 2
    while (true) {
        val candidate = if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext"
        if (!File(dir, candidate).exists()) return candidate
        n++
    }
}
