// Batch C: Office document preview (info + extracted text).
// Honest limit: this is NOT a renderer. Modern zipped formats
// (docx/xlsx/pptx/odt/ods/odp) show their text and properties; legacy OLE2
// files and OFD files only get a file-info card with an explanation.
package ir.solina.files.feature.docs

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.docs.OfficeInfo
import ir.solina.files.core.docs.OfficeKind
import ir.solina.files.core.docs.OfficePreview
import ir.solina.files.core.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class OfficePreviewViewModel(app: Application) : AndroidViewModel(app) {
    private val _info = MutableStateFlow<OfficeInfo?>(null)
    val info: StateFlow<OfficeInfo?> = _info.asStateFlow()

    fun load(path: String) {
        viewModelScope.launch {
            _info.value = withContext(Dispatchers.IO) { OfficePreview.read(File(path)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OfficePreviewScreen(
    path: String,
    onBack: () -> Unit,
    vm: OfficePreviewViewModel = viewModel(),
) {
    val info by vm.info.collectAsStateWithLifecycle()
    val fileName = remember(path) { File(path).name }
    androidx.compose.runtime.LaunchedEffect(path) { vm.load(path) }
    BackHandler { onBack() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(fileName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
            )
        },
    ) { padding ->
        val current = info
        if (current == null) {
            Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
                Text(stringResource(R.string.common_loading), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val kindLabel = stringResource(
                            when (current.kind) {
                                OfficeKind.DOCX -> R.string.c_docs_office_kind_word
                                OfficeKind.XLSX -> R.string.c_docs_office_kind_excel
                                OfficeKind.PPTX -> R.string.c_docs_office_kind_powerpoint
                                OfficeKind.ODT, OfficeKind.ODS, OfficeKind.ODP -> R.string.c_docs_office_kind_odf
                                OfficeKind.LEGACY -> R.string.c_docs_office_kind_legacy
                                OfficeKind.OFD -> R.string.c_docs_office_kind_ofd
                                OfficeKind.UNKNOWN -> R.string.c_docs_office_kind_unknown
                            },
                        )
                        Text(kindLabel, style = MaterialTheme.typography.titleMedium)
                        Text(Formatters.size(current.fileSize), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (current.title.isNotBlank()) Text(current.title, style = MaterialTheme.typography.bodyMedium)
                        if (current.creator.isNotBlank()) Text(
                            stringResource(R.string.c_docs_office_creator) + ": " + current.creator,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (current.created.isNotBlank()) Text(
                            stringResource(R.string.c_docs_office_created) + ": " + current.created,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (current.modified.isNotBlank()) Text(
                            stringResource(R.string.c_docs_office_modified) + ": " + current.modified,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (current.unitCount > 0) Text(
                            when (current.unitLabel) {
                                "paragraphs" -> stringResource(R.string.c_docs_office_units_paragraphs, current.unitCount)
                                "sheets" -> stringResource(R.string.c_docs_office_units_sheets, current.unitCount)
                                "slides" -> stringResource(R.string.c_docs_office_units_slides, current.unitCount)
                                else -> current.unitCount.toString()
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            item {
                val noteRes = when (current.note) {
                    "legacy" -> R.string.c_docs_office_note_legacy
                    "ofd" -> R.string.c_docs_office_note_ofd
                    "unknown" -> R.string.c_docs_office_note_unknown
                    "unreadable" -> R.string.c_docs_office_note_unreadable
                    else -> null
                }
                Text(
                    stringResource(noteRes ?: R.string.c_docs_office_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (current.textLines.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.c_docs_office_no_text),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                item {
                    Text(stringResource(R.string.c_docs_office_text), style = MaterialTheme.typography.titleMedium)
                    if (current.truncated) {
                        Text(
                            stringResource(R.string.c_docs_office_truncated, current.textChars),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(current.textLines) { line ->
                    Text(line, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                    HorizontalDivider()
                }
            }
        }
    }
}
