package ir.solina.files.feature.logcat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.sys.LogLine

// Batch C: logcat reader. Shows this app's own logs by default; the full
// device log is attempted on request and the UI reports honestly whether
// other apps' lines actually appeared (READ_LOGS is system-only).
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LogcatScreen(
    onBack: () -> Unit,
    vm: LogcatViewModel = viewModel(),
) {
    val s by vm.state.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.c_sys_logcat_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) }
                },
                actions = {
                    IconButton(onClick = vm::clearView) { Icon(Icons.Rounded.Clear, contentDescription = stringResource(R.string.c_sys_logcat_clear_view)) }
                    IconButton(onClick = vm::refresh) { Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.c_sys_logcat_refresh)) }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Text(
                stringResource(if (s.showAll && s.fullLogsWork) R.string.c_sys_logcat_all else R.string.c_sys_logcat_own_only),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.c_sys_logcat_title), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                Switch(checked = s.showAll, onCheckedChange = vm::setShowAll)
            }
            OutlinedTextField(
                value = s.query,
                onValueChange = vm::setQuery,
                placeholder = { Text(stringResource(R.string.c_sys_logcat_filter_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LevelChip(null, s.level, vm::setLevel)
                listOf('V', 'D', 'I', 'W', 'E', 'F').forEach { level ->
                    LevelChip(level, s.level, vm::setLevel)
                }
            }
            Text(
                stringResource(R.string.c_sys_logcat_lines, s.visible.size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, top = 4.dp),
            )
            if (s.loading) {
                Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
            } else if (s.visible.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
                    Text(stringResource(R.string.c_sys_logcat_empty))
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    itemsIndexed(s.visible, key = { index, _ -> index }) { _, line ->
                        LogRow(line)
                    }
                }
            }
        }
    }
}

@Composable
private fun LevelChip(level: Char?, selected: Char?, onSelect: (Char?) -> Unit) {
    AssistChip(
        onClick = { onSelect(level) },
        label = { Text(level?.toString() ?: stringResource(R.string.c_sys_logcat_level_all)) },
    )
}

@Composable
private fun LogRow(line: LogLine) {
    val color = when (line.level) {
        'E', 'F' -> MaterialTheme.colorScheme.error
        'W' -> Color(0xFF8A6D00)
        'I' -> MaterialTheme.colorScheme.primary
        'D' -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp)) {
        Text(
            "${line.time}  ${line.pid}  ${line.level}/${line.tag}",
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = color,
        )
        Text(
            line.message,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
