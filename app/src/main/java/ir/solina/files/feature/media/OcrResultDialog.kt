package ir.solina.files.feature.media

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ir.solina.files.R

// Batch D, gap 19: shared OCR result state and dialog, used by the image
// viewer (whole image) and the PDF reader (current page).
sealed interface OcrUiState {
    data object Loading : OcrUiState
    data class Done(val text: String) : OcrUiState
    data object Empty : OcrUiState
    data object Failed : OcrUiState
    data object NeedsPlayServices : OcrUiState
}

@Composable
fun OcrResultDialog(
    state: OcrUiState,
    title: String,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            when (state) {
                OcrUiState.Loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.padding(end = 12.dp))
                    Text(stringResource(R.string.d_ocr_running))
                }
                is OcrUiState.Done -> Column {
                    Text(
                        state.text,
                        modifier = Modifier.verticalScroll(rememberScrollState()).heightIn(max = 320.dp),
                    )
                    Text(
                        stringResource(R.string.d_ocr_latin_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
                OcrUiState.Empty -> Column {
                    Text(stringResource(R.string.d_ocr_no_text))
                    Text(
                        stringResource(R.string.d_ocr_latin_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
                OcrUiState.Failed -> Text(stringResource(R.string.d_ocr_failed))
                OcrUiState.NeedsPlayServices -> Text(stringResource(R.string.d_ocr_needs_play))
            }
        },
        confirmButton = {
            if (state is OcrUiState.Done) {
                TextButton(onClick = { onCopy(state.text) }) { Text(stringResource(R.string.common_copy)) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } },
    )
}
