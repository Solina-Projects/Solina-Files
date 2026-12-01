// Batch C, gap 16 — ARM64 disassembler screen UI.
package ir.solina.files.feature.native

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.native.Arm64Disassembler

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DisassemblerScreen(
    path: String,
    lib: String?,
    onBack: () -> Unit,
    onOpenHex: (String) -> Unit,
    vm: DisassemblerViewModel = viewModel(),
) {
    LaunchedEffect(path, lib) { vm.load(path, lib) }
    val s by vm.state.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) } },
                title = { Text(stringResource(R.string.c2_dis_title)) },
            )
        },
    ) { padding ->
        when {
            s.loading -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            s.error != null -> Box(Modifier.fillMaxSize().padding(padding).padding(16.dp), contentAlignment = Alignment.Center) {
                Text(s.error!!, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            s.selectedLib == null && s.libs.size > 1 -> LazyColumn(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Text(
                        stringResource(R.string.c2_dis_pick_lib),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                items(s.libs, key = { it }) { entry ->
                    ElevatedCard(onClick = { vm.selectLib(entry) }, modifier = Modifier.fillMaxWidth()) {
                        Text(entry, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(16.dp))
                    }
                }
            }
            else -> DisListing(s, vm, onOpenHex, Modifier.fillMaxSize().padding(padding))
        }
    }
}

@Composable
private fun DisListing(
    s: DisState,
    vm: DisassemblerViewModel,
    onOpenHex: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val query = s.query.trim()
    val filtered = if (query.isEmpty()) {
        s.instructions
    } else {
        s.instructions.filter { insn ->
            insn.text.contains(query, ignoreCase = true) ||
                (insn.label?.contains(query, ignoreCase = true) == true) ||
                Arm64Disassembler.addressText(insn.address).contains(query, ignoreCase = true)
        }
    }
    val visible = filtered.take(s.visibleCount)
    LazyColumn(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item {
            ElevatedCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(s.fileName, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
                    if (s.arch.isNotEmpty()) {
                        Text(s.arch, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        stringResource(R.string.c2_dis_section, s.sectionName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.c2_dis_instructions, s.instructions.size) +
                            if (s.unknownCount > 0) " · " + stringResource(R.string.c2_dis_unknown_count, s.unknownCount) else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.c2_dis_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val hexPath = s.extractedPath
                    if (hexPath != null) {
                        OutlinedButton(onClick = { onOpenHex(hexPath) }) {
                            Text(stringResource(R.string.c2_dis_open_hex))
                        }
                    }
                }
            }
        }
        if (s.libs.size > 1) {
            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    s.libs.forEach { entry ->
                        AssistChip(
                            onClick = { vm.selectLib(entry) },
                            label = { Text(entry.substringAfterLast('/')) },
                        )
                    }
                }
            }
        }
        item {
            OutlinedTextField(
                value = s.query,
                onValueChange = vm::setQuery,
                label = { Text(stringResource(R.string.c2_dis_search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }
        if (visible.isEmpty()) {
            item {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.c2_dis_no_match), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        items(visible, key = { it.address }) { insn ->
            Column(Modifier.fillMaxWidth()) {
                insn.label?.let { label ->
                    Text(
                        label + ":",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        Arm64Disassembler.addressText(insn.address),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(
                        Arm64Disassembler.wordText(insn.word).removePrefix(".word "),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(
                        insn.text,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = if (insn.known) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (filtered.size > visible.size) {
            item {
                FilledTonalButton(
                    onClick = vm::showMore,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                ) {
                    Text(stringResource(R.string.c2_dis_more))
                }
            }
        }
        item { Box(Modifier.padding(bottom = 16.dp)) }
    }
}
