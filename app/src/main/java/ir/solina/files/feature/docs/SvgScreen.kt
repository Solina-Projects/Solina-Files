// Batch C: SVG / VectorDrawable convert + preview.
// Preview is drawn from the parsed shapes with Canvas (no new dependency);
// the converted VectorDrawable XML can be saved or copied. Coverage limits
// are listed in SvgTool and shown in the UI.
package ir.solina.files.feature.docs

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.docs.SvgDocument
import ir.solina.files.core.docs.SvgTool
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

data class SvgUiState(
    val fileName: String = "",
    val doc: SvgDocument? = null,
    val error: String? = null,
    val loaded: Boolean = false,
)

class SvgViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(SvgUiState())
    val state: StateFlow<SvgUiState> = _state.asStateFlow()

    fun load(path: String) {
        viewModelScope.launch {
            val file = File(path)
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = file.readBytes()
                    SvgTool.parse(TextEncoding.decode(bytes).text)
                }
            }
            val result = parsed.getOrNull()?.getOrNull()
            val failure = parsed.getOrNull()?.exceptionOrNull() ?: parsed.exceptionOrNull()
            _state.value = SvgUiState(
                fileName = file.name,
                doc = result,
                error = failure?.message,
                loaded = true,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SvgScreen(
    path: String,
    onBack: () -> Unit,
    vm: SvgViewModel = viewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val clipboard = rememberTextClipboard()
    val copiedText = stringResource(R.string.common_copied)
    var showXml by remember { mutableStateOf(false) }
    LaunchedEffect(path) { vm.load(path) }
    BackHandler { onBack() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.fileName.ifBlank { stringResource(R.string.c_docs_svg_title) }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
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
            if (!state.loaded) {
                Text(stringResource(R.string.common_loading), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            val doc = state.doc
            if (doc == null) {
                Text(
                    state.error ?: stringResource(R.string.c_docs_svg_no_shapes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                return@Column
            }
            val xml = remember(doc) { SvgTool.toVectorDrawable(doc) }
            val preview by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(initialValue = null, doc) {
                value = withContext(Dispatchers.Default) {
                    runCatching {
                        val vb = doc.viewBox ?: floatArrayOf(0f, 0f, 100f, 100f)
                        val w = 960
                        val h = (w * vb[3] / vb[2]).toInt().coerceIn(240, 1920)
                        SvgTool.render(doc, w, h)
                    }.getOrNull()
                }
            }
            Card(Modifier.fillMaxWidth()) {
                val bmp = preview
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        stringResource(R.string.c_docs_svg_no_shapes),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            Text(
                stringResource(R.string.c_docs_svg_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val vb = doc.viewBox
            Text(
                stringResource(R.string.c_docs_svg_shapes, doc.shapes.size),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (vb != null) {
                Text(
                    stringResource(R.string.c_docs_svg_viewbox) + ": " + vb.joinToString(" × ") { SvgTool.fmt(it) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (doc.width > 0f && doc.height > 0f) {
                Text(
                    stringResource(R.string.c_docs_svg_size) + ": " + SvgTool.fmt(doc.width) + " × " + SvgTool.fmt(doc.height),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (doc.warnings.isNotEmpty()) {
                Text(stringResource(R.string.c_docs_svg_warnings), style = MaterialTheme.typography.titleMedium)
                for (warning in doc.warnings) {
                    Text("• $warning", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                    val name = file.nameWithoutExtension + ".xml"
                                    val target = File(dir, FsUtil.uniqueName(name, false) { File(dir, it).exists() })
                                    target.writeText(xml, Charsets.UTF_8)
                                    target
                                }
                            }
                            snackbar.showSnackbar(
                                out.fold(
                                    { tr(R.string.c_docs_svg_saved, it.name) },
                                    { tr(R.string.c_docs_svg_save_failed, it.message) },
                                ),
                            )
                        }
                    },
                    enabled = doc.shapes.isNotEmpty(),
                ) { Text(stringResource(R.string.c_docs_svg_convert)) }
                OutlinedButton(
                    onClick = {
                        clipboard.setText(xml)
                        scope.launch { snackbar.showSnackbar(copiedText) }
                    },
                ) { Text(stringResource(R.string.c_docs_svg_copy_xml)) }
                OutlinedButton(onClick = { showXml = !showXml }) {
                    Text(stringResource(if (showXml) R.string.common_hide else R.string.common_show))
                }
            }
            if (showXml) {
                Text(stringResource(R.string.c_docs_svg_xml), style = MaterialTheme.typography.titleMedium)
                Card(Modifier.fillMaxWidth()) {
                    Text(
                        xml,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(12.dp).heightIn(max = 400.dp),
                    )
                }
            }
        }
    }
}
