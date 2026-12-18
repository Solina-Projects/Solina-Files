package ir.solina.files.feature.explorer.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ir.solina.files.R
import ir.solina.files.core.util.FileKind
import ir.solina.files.feature.explorer.FolderLabels

@Composable
internal fun FolderLabelPicker(path: String) {
    val labels by FolderLabels.labels.collectAsStateWithLifecycle()
    val current = labels[path] ?: FileKind.FOLDER
    Text(stringResource(R.string.folder_label_hint), style = MaterialTheme.typography.labelMedium)
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        for (kind in listOf(FileKind.FOLDER) + FolderLabels.choices) {
            IconToggleButton(
                checked = current == kind,
                onCheckedChange = { FolderLabels.set(path, kind.takeUnless { it == FileKind.FOLDER }) },
            ) {
                Icon(kind.icon, contentDescription = stringResource(kind.label))
            }
        }
    }
}
