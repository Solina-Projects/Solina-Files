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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.native.ElfFile
import ir.solina.files.core.util.Formatters

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SoPatcherScreen(
    path: String,
    onBack: () -> Unit,
    onSignApk: (String) -> Unit,
    onDisassemble: (String) -> Unit = {},
    vm: SoPatcherViewModel = viewModel(),
) {
    LaunchedEffect(path) { vm.load(path) }
    val s by vm.state.collectAsStateWithLifecycle()
    var leaveAfterSign by remember { mutableStateOf(false) }
    var stringToPatch by remember { mutableStateOf<ElfFile.FoundString?>(null) }
    var hexDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) } },
                title = { Text(stringResource(R.string.b1_so_title)) },
            )
        },
    ) { padding ->
        when {
            s.loading -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            s.error != null -> Box(Modifier.fillMaxSize().padding(padding).padding(16.dp), contentAlignment = Alignment.Center) {
                Text(s.error!!, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            s.libs.isEmpty() -> Box(Modifier.fillMaxSize().padding(padding).padding(16.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.b1_so_none), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> LazyColumn(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Text(
                        stringResource(R.string.b1_so_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                item {
                    ElevatedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.b1_so_libraries, s.libs.size), style = MaterialTheme.typography.titleMedium)
                            s.libs.forEach { lib ->
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                    Icon(Icons.Rounded.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                        Text(lib.name, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                                        Text(
                                            "${lib.abi} · ${Formatters.size(lib.size)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(onClick = { vm.selectLib(lib) }) {
                                        Text(stringResource(if (s.selected == lib) R.string.b1_so_selected else R.string.b1_so_open))
                                    }
                                }
                            }
                        }
                    }
                }
                s.selected?.let { lib ->
                    item {
                        ElfInfoCard(s, lib.name)
                    }
                    if (s.elf != null) {
                        item {
                            OutlinedTextField(
                                value = s.stringQuery,
                                onValueChange = vm::setStringQuery,
                                label = { Text(stringResource(R.string.b1_so_search_strings)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        item {
                            Text(
                                stringResource(R.string.b1_so_strings_count, s.stringsTotal) +
                                    if (s.stringsTruncated) " · " + stringResource(R.string.b1_so_showing_first, s.strings.size) else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        items(s.strings, key = { it.offset }) { found ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.weight(1f)) {
                                    Text(found.value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                    Text(
                                        "0x" + found.offset.toString(16),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                                IconButton(onClick = { stringToPatch = found }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.common_edit))
                                }
                            }
                        }
                        item {
                            OutlinedTextField(
                                value = s.symbolQuery,
                                onValueChange = vm::setSymbolQuery,
                                label = { Text(stringResource(R.string.b1_so_search_symbols)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        itemsIndexed(s.symbols, key = { index, _ -> index }) { _, sym ->
                            Column(Modifier.fillMaxWidth()) {
                                Text(
                                    sym.name.ifEmpty { stringResource(R.string.b1_so_unnamed_symbol) },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                                Text(
                                    "${sym.bindName} ${sym.typeName} · 0x${sym.value.toString(16)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(onClick = { hexDialog = true }) { Text(stringResource(R.string.b1_so_hex_patch)) }
                                OutlinedButton(onClick = { s.selected?.let { onDisassemble(it.entry) } }) { Text(stringResource(R.string.c2_dis_title)) }
                                FilledTonalButton(
                                    onClick = { vm.save(onSaved = { if (vm.state.value.apkNeedsSigning) leaveAfterSign = true }) },
                                    enabled = s.patches.isNotEmpty() && !s.saving,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(stringResource(R.string.b1_so_save_patches, s.patches.size))
                                }
                            }
                        }
                    }
                }
                if (s.patches.isNotEmpty()) {
                    item {
                        ElevatedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.b1_so_pending), style = MaterialTheme.typography.titleMedium)
                                s.patches.forEach { patch ->
                                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                        Text(
                                            "0x${patch.offset.toString(16)} → ${patch.newBytes.size} ${stringResource(R.string.b1_so_bytes)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            modifier = Modifier.weight(1f),
                                        )
                                        IconButton(onClick = { vm.removePatch(patch) }) {
                                            Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.common_delete))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                s.patchError?.let { err ->
                    item { Text(err, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                }
                s.message?.let { msg ->
                    item { Text(msg, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
                }
                item { Box(Modifier.padding(bottom = 16.dp)) }
            }
        }
    }

    stringToPatch?.let { found ->
        StringPatchDialog(
            found = found,
            onConfirm = { newValue -> vm.addStringPatch(found, newValue); stringToPatch = null },
            onDismiss = { stringToPatch = null },
        )
    }

    if (hexDialog) {
        HexPatchDialog(
            onConfirm = { offset, hex -> vm.addHexPatch(offset, hex); hexDialog = false },
            onDismiss = { hexDialog = false },
        )
    }

    s.build?.let { ir.solina.files.feature.build.BuildDialog(it, onClose = vm::closeBuild) }

    if (s.apkNeedsSigning && s.build == null) {
        AlertDialog(
            onDismissRequest = { vm.acknowledgeSigning(); if (leaveAfterSign) onBack() },
            title = { Text(stringResource(R.string.b1_so_saved_title)) },
            text = { Text(stringResource(R.string.b1_manifest_needs_sign)) },
            confirmButton = {
                TextButton(onClick = { vm.acknowledgeSigning(); onSignApk(vm.apkPath); if (leaveAfterSign) onBack() }) {
                    Text(stringResource(R.string.common_sign_apk))
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.acknowledgeSigning(); if (leaveAfterSign) onBack() }) {
                    Text(stringResource(R.string.common_close))
                }
            },
        )
    }
}

@Composable
private fun ElfInfoCard(s: SoUiState, name: String) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
            val elf = s.elf
            when {
                s.elfError != null -> Text(s.elfError!!, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                elf == null -> CircularProgressIndicator()
                else -> {
                    InfoRow(stringResource(R.string.b1_so_arch), elf.machineName + if (elf.is64Bit) " · 64-bit" else " · 32-bit")
                    InfoRow(stringResource(R.string.b1_so_endian), if (elf.littleEndian) "Little-endian" else "Big-endian")
                    InfoRow(stringResource(R.string.b1_so_sections), elf.sections.size.toString())
                    InfoRow(stringResource(R.string.b1_so_symbols), elf.symbols.size.toString())
                    InfoRow(stringResource(R.string.b1_so_size), Formatters.size(elf.fileSize))
                    val interesting = elf.sections.filter { it.name in listOf(".text", ".rodata", ".data", ".dynstr", ".dynsym") }
                    if (interesting.isNotEmpty()) {
                        Row {
                            interesting.forEach { AssistChip(onClick = {}, label = { Text(it.name) }) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoRow(key: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(key, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 12.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun StringPatchDialog(found: ElfFile.FoundString, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(found.value) }
    val tooLong = value.toByteArray(Charsets.UTF_8).size > found.value.toByteArray(Charsets.UTF_8).size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.b1_so_replace_string)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.b1_so_original_string, found.value),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(stringResource(R.string.b1_so_new_value)) },
                    singleLine = true,
                    isError = tooLong,
                    supportingText = {
                        Text(
                            if (tooLong) stringResource(R.string.b1_so_too_long)
                            else stringResource(R.string.b1_so_fits, found.value.toByteArray(Charsets.UTF_8).size),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = !tooLong, onClick = { onConfirm(value) }) { Text(stringResource(R.string.common_apply)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun HexPatchDialog(onConfirm: (String, String) -> Unit, onDismiss: () -> Unit) {
    var offset by remember { mutableStateOf("") }
    var hex by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.b1_so_hex_patch)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = offset,
                    onValueChange = { offset = it },
                    label = { Text(stringResource(R.string.b1_so_offset_hex)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = hex,
                    onValueChange = { hex = it },
                    label = { Text(stringResource(R.string.b1_so_hex_bytes)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(stringResource(R.string.b1_so_hex_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(enabled = offset.isNotBlank() && hex.isNotBlank(), onClick = { onConfirm(offset, hex) }) {
                Text(stringResource(R.string.common_apply))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}
