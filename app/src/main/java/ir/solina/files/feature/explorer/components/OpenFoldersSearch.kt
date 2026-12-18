package ir.solina.files.feature.explorer.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.vault.Vault
import ir.solina.files.feature.explorer.PaneState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun OpenFoldersSearch(
    panes: List<PaneState>,
    hidden: Boolean,
    displayPath: (String) -> String,
    select: (String, FileItem) -> Unit,
    dismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val results by produceState<List<Pair<String, FileItem>>>(emptyList(), query, panes, hidden) {
        val term = query.trim()
        value = emptyList()
        if (term.isNotEmpty()) value = withContext(Dispatchers.Default) {
            panes.asSequence().filterNot { Vault.isVault(it.path) }.flatMap { pane ->
                pane.items.asSequence()
                    .filter { (hidden || !it.isHidden) && it.name.contains(term, ignoreCase = true) }
                    .map { pane.path to it }
            }.distinctBy { it.second.path }.take(201).toList()
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.search_open_folders)) },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.explorer_filter)) },
                )
                Text(stringResource(R.string.search_open_hint), style = MaterialTheme.typography.bodySmall)
                LazyColumn {
                    items(results.take(200)) { (path, file) ->
                        Column(Modifier.fillMaxWidth().clickable { select(path, file) }.padding(vertical = 10.dp)) {
                            Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("\u2066${displayPath(path)}\u2069", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (results.size > 200) item { Text("…") }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.common_close)) } },
    )
}
