package ir.solina.files.feature.explorer.components

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.remote.RemoteUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

// Batch D, MTExplorer gap: a dedicated go-to-path dialog. The old jump
// action was a bare text field; this one completes the path from the
// folders on disk as you type, and remembers the last jumped-to paths.
private const val GOTO_PREFS = "solina_goto_path"
private const val GOTO_HISTORY_KEY = "history"
private const val MAX_GOTO_HISTORY = 10
private const val MAX_SUGGESTIONS = 8

private fun loadGotoHistory(context: Context): List<String> =
    context.getSharedPreferences(GOTO_PREFS, Context.MODE_PRIVATE)
        .getString(GOTO_HISTORY_KEY, null)
        ?.split('\n')
        ?.filter { it.isNotBlank() }
        ?: emptyList()

private fun saveGotoHistory(context: Context, path: String) {
    val updated = (listOf(path) + loadGotoHistory(context)).distinct().take(MAX_GOTO_HISTORY)
    context.getSharedPreferences(GOTO_PREFS, Context.MODE_PRIVATE).edit()
        .putString(GOTO_HISTORY_KEY, updated.joinToString("\n"))
        .apply()
}

private fun clearGotoHistory(context: Context) {
    context.getSharedPreferences(GOTO_PREFS, Context.MODE_PRIVATE).edit()
        .remove(GOTO_HISTORY_KEY)
        .apply()
}

// Subfolders of the typed path's parent whose names start with the typed
// last segment. Local paths only; remote paths have no completion.
private fun completeDirs(typed: String): List<String> {
    if (typed.isBlank() || RemoteUri.isRemote(typed)) return emptyList()
    val slash = typed.lastIndexOf('/')
    if (slash < 0) return emptyList()
    val parentPath = if (slash == 0) "/" else typed.substring(0, slash)
    val prefix = typed.substring(slash + 1)
    val parent = File(parentPath)
    if (!parent.isDirectory) return emptyList()
    val kids = parent.listFiles() ?: return emptyList()
    return kids.filter { it.isDirectory && it.name.startsWith(prefix, ignoreCase = true) }
        .sortedBy { it.name.lowercase() }
        .take(MAX_SUGGESTIONS)
        .map { it.path }
}

@Composable
fun GoToPathDialog(
    initialPath: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var value by remember { mutableStateOf(TextFieldValue(initialPath, selection = TextRange(initialPath.length))) }
    var error by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var history by remember { mutableStateOf(loadGotoHistory(context)) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }
    LaunchedEffect(value.text) {
        delay(120)
        suggestions = withContext(Dispatchers.IO) { completeDirs(value.text) }
    }

    fun confirm(path: String) {
        val clean = path.trim().let { if (it.length > 1) it.trimEnd('/') else it }
        if (clean.isEmpty()) return
        if (!RemoteUri.isRemote(clean)) {
            val target = if (clean.startsWith("/")) File(clean) else File(initialPath, clean)
            if (!target.isDirectory) {
                error = true
                return
            }
        }
        saveGotoHistory(context, clean)
        onConfirm(clean)
    }

    fun fill(path: String, trailingSlash: Boolean) {
        val filled = if (trailingSlash) "$path/" else path
        value = TextFieldValue(filled, selection = TextRange(filled.length))
        error = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.explorer_jump_to_path)) },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it; error = false },
                    label = { Text(stringResource(R.string.common_path)) },
                    singleLine = true,
                    isError = error,
                    supportingText = if (error) {
                        { Text(stringResource(R.string.d_goto_not_a_folder)) }
                    } else {
                        null
                    },
                    textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { confirm(value.text) }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
                if (suggestions.isNotEmpty()) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp).padding(top = 8.dp)) {
                        items(suggestions, key = { it }) { path ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable { fill(path, trailingSlash = true) }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.Folder,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    path,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(start = 12.dp),
                                )
                            }
                        }
                    }
                } else if (history.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            stringResource(R.string.d_goto_history),
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.weight(1f).padding(start = 8.dp),
                        )
                        TextButton(onClick = { clearGotoHistory(context); history = emptyList() }) {
                            Text(stringResource(R.string.d_goto_clear_history))
                        }
                    }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                        items(history, key = { it }) { path ->
                            Text(
                                path,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { fill(path, trailingSlash = false) }
                                    .padding(vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { confirm(value.text) }, enabled = value.text.isNotBlank()) {
                Text(stringResource(R.string.explorer_go))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}
