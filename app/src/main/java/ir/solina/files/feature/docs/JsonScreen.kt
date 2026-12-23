// Batch C: JSON visualizer / formatter / validator.
// Tree view (collapsible), pretty-print, minify, validate, save formatted.
// Uses org.json from the Android framework only, no new dependency.
package ir.solina.files.feature.docs

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.docs.JsonArrayNode
import ir.solina.files.core.docs.JsonError
import ir.solina.files.core.docs.JsonNode
import ir.solina.files.core.docs.JsonObjectNode
import ir.solina.files.core.docs.JsonTool
import ir.solina.files.core.docs.JsonValueKind
import ir.solina.files.core.docs.JsonValueNode
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.text.TextEncoding
import ir.solina.files.ui.rememberTextClipboard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.IOException

data class JsonUiState(
    val fileName: String = "",
    val raw: String = "",
    val root: JsonNode? = null,
    val error: JsonError? = null,
    val loaded: Boolean = false,
)

class JsonViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(JsonUiState())
    val state: StateFlow<JsonUiState> = _state.asStateFlow()

    fun load(path: String) {
        viewModelScope.launch {
            val file = File(path)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (file.length() > JsonTool.MAX_INPUT) throw IOException(tr(R.string.markdown_too_large, 2))
                    val bytes = file.inputStream().use { input ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n == 0 || n > JsonTool.MAX_INPUT - out.size()) throw IOException(tr(R.string.markdown_too_large, 2))
                            out.write(buffer, 0, n)
                        }
                        out.toByteArray()
                    }
                    if (TextEncoding.looksBinary(bytes)) throw IOException(tr(R.string.editor_cant_open_file))
                    TextEncoding.decode(bytes).text
                }
            }
            val raw = result.getOrDefault("")
            val parsed = withContext(Dispatchers.Default) { JsonTool.parse(raw) }
            _state.value = JsonUiState(
                fileName = file.name,
                raw = raw,
                root = parsed.getOrNull(),
                error = (result.exceptionOrNull() ?: parsed.exceptionOrNull()?.takeUnless { raw.isBlank() })?.let { JsonError(it.message ?: tr(R.string.c_docs_json_invalid)) },
                loaded = true,
            )
        }
    }

    fun applyText(raw: String) {
        val old = _state.value.raw
        viewModelScope.launch {
            val parsed = withContext(Dispatchers.Default) { JsonTool.parse(raw) }
            if (_state.value.raw != old) return@launch
            _state.value = _state.value.copy(
                raw = raw,
                root = parsed.getOrNull(),
                error = parsed.exceptionOrNull()?.let { JsonError(it.message ?: "Invalid JSON") },
            )
        }
    }
}

private data class VisibleNode(val node: JsonNode, val depth: Int)

private fun flatten(node: JsonNode, expanded: Set<String>, depth: Int, out: MutableList<VisibleNode>) {
    out += VisibleNode(node, depth)
    if (node.path !in expanded) return
    val children = when (node) {
        is JsonObjectNode -> node.children
        is JsonArrayNode -> node.children
        is JsonValueNode -> emptyList()
    }
    for (child in children) flatten(child, expanded, depth + 1, out)
}

private fun allPaths(node: JsonNode, out: MutableSet<String>) {
    val children = when (node) {
        is JsonObjectNode -> node.children
        is JsonArrayNode -> node.children
        is JsonValueNode -> emptyList()
    }
    if (children.isNotEmpty()) {
        out += node.path
        for (child in children) allPaths(child, out)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JsonScreen(
    path: String,
    onBack: () -> Unit,
    vm: JsonViewModel = viewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val clipboard = rememberTextClipboard()
    var expanded by remember { mutableStateOf(setOf("root")) }
    val copiedText = stringResource(R.string.common_copied)
    LaunchedEffect(path) { vm.load(path) }
    BackHandler { onBack() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.fileName.ifBlank { stringResource(R.string.c_docs_json_title) }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!state.loaded) {
                Text(stringResource(R.string.common_loading), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            if (state.raw.isBlank()) {
                Text(state.error?.message ?: stringResource(R.string.c_docs_json_empty),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val raw = state.raw
                        scope.launch {
                            withContext(Dispatchers.Default) { JsonTool.pretty(raw) }
                                .onSuccess { if (vm.state.value.raw == raw) vm.applyText(it) }
                                .onFailure { snackbar.showSnackbar(it.message ?: tr(R.string.c_docs_json_invalid)) }
                        }
                    },
                    enabled = state.error == null,
                ) { Text(stringResource(R.string.c_docs_json_format)) }
                OutlinedButton(
                    onClick = {
                        val raw = state.raw
                        scope.launch {
                            withContext(Dispatchers.Default) { JsonTool.minify(raw) }
                                .onSuccess { if (vm.state.value.raw == raw) vm.applyText(it) }
                                .onFailure { snackbar.showSnackbar(it.message ?: tr(R.string.c_docs_json_invalid)) }
                        }
                    },
                    enabled = state.error == null,
                ) { Text(stringResource(R.string.c_docs_json_minify)) }
                OutlinedButton(
                    onClick = {
                        val raw = state.raw
                        scope.launch {
                            val pretty = withContext(Dispatchers.Default) { JsonTool.pretty(raw).getOrNull() ?: raw }
                            clipboard.setText(pretty)
                            snackbar.showSnackbar(copiedText)
                        }
                    },
                ) { Text(stringResource(R.string.common_copy)) }
            }
            val error = state.error
            if (error != null) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.c_docs_json_invalid), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                        Text(error.message, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                    }
                }
                return@Column
            }
            val root = state.root
            if (root == null) return@Column
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.c_docs_json_valid, JsonTool.count(root)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = {
                    val all = mutableSetOf<String>()
                    allPaths(root, all)
                    expanded = all
                }) { Text(stringResource(R.string.c_docs_json_expand_all)) }
                OutlinedButton(onClick = { expanded = setOf("root") }) { Text(stringResource(R.string.c_docs_json_collapse_all)) }
            }
            val visible = remember(root, expanded) {
                ArrayList<VisibleNode>().also { flatten(root, expanded, 0, it) }
            }
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(visible, key = { it.node.path }) { item ->
                    JsonRow(
                        item = item,
                        expanded = item.node.path in expanded,
                        onToggle = {
                            expanded = if (item.node.path in expanded) expanded - item.node.path else expanded + item.node.path
                        },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        scope.launch {
                            val out = runCatching {
                                withContext(Dispatchers.IO) {
                                    val file = File(path)
                                    val dir = file.parentFile?.takeIf { it.canWrite() }
                                        ?: android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                                    val name = file.nameWithoutExtension + "-formatted.json"
                                    val target = File(dir, FsUtil.uniqueName(name, false) { File(dir, it).exists() })
                                    target.writeText(JsonTool.pretty(state.raw).getOrThrow(), Charsets.UTF_8)
                                    target
                                }
                            }
                            snackbar.showSnackbar(
                                out.fold(
                                    { tr(R.string.c_docs_json_saved, it.name) },
                                    { tr(R.string.c_docs_json_save_failed, it.message) },
                                ),
                            )
                        }
                    },
                    enabled = state.error == null,
                ) { Text(stringResource(R.string.c_docs_json_save_formatted)) }
            }
        }
    }
}

@Composable
private fun JsonRow(item: VisibleNode, expanded: Boolean, onToggle: () -> Unit) {
    val node = item.node
    val isContainer = node is JsonObjectNode || node is JsonArrayNode
    Row(
        Modifier.fillMaxWidth().clickable(enabled = isContainer) { onToggle() }.padding(start = (item.depth * 20).dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isContainer) {
            Icon(
                if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                contentDescription = null,
                modifier = androidx.compose.ui.Modifier.padding(end = 4.dp),
            )
        }
        val summary = when (node) {
            is JsonObjectNode -> stringResource(R.string.c_docs_json_object, node.children.size)
            is JsonArrayNode -> stringResource(R.string.c_docs_json_array, node.children.size)
            is JsonValueNode -> node.value
        }
        val valueColor = when (node) {
            is JsonValueNode -> when (node.kind) {
                JsonValueKind.STRING -> Color(0xFF2E7D32)
                JsonValueKind.NUMBER -> Color(0xFF1565C0)
                JsonValueKind.BOOLEAN -> Color(0xFF6A1B9A)
                JsonValueKind.NULL -> Color(0xFF757575)
            }
            else -> MaterialTheme.colorScheme.onSurface
        }
        Text(
            text = if (node.path == "root") stringResource(R.string.c_docs_json_root) else node.key,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(end = 8.dp),
        )
        Text(
            text = summary,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            color = valueColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
