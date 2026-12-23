package ir.solina.files.feature.partition

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.sys.PartitionInfo
import ir.solina.files.core.sys.PartitionTools
import ir.solina.files.core.util.Formatters
import java.io.File

// Batch D: partition dumper + boot image tools. Dumping/flashing need
// root; flashing asks twice and the danger is stated in the UI.
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PartitionScreen(
    onBack: () -> Unit,
    vm: PartitionViewModel = viewModel(),
) {
    val s by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var selected by remember { mutableStateOf<PartitionInfo?>(null) }
    var flashConfirm by remember { mutableStateOf<PartitionInfo?>(null) }
    var flashSource by remember { mutableStateOf("") }

    BackHandler(onBack = onBack)
    LaunchedEffect(s.message) {
        s.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.d_sys_part_title))
                        Text(
                            stringResource(
                                R.string.c_sys_batch_root_note,
                                stringResource(if (s.rootAvailable == true) R.string.c_sys_batch_root_on else R.string.c_sys_batch_root_off),
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) }
                },
                actions = {
                    IconButton(onClick = vm::refresh) { Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.common_refresh)) }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            item {
                Text(
                    stringResource(R.string.d_sys_part_limit),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item { BootCard(s, vm) }
            if (s.loading || s.busy) {
                item {
                    Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { CircularProgressIndicator() }
                }
            } else if (s.partitions.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) {
                        Text(stringResource(R.string.d_sys_part_empty))
                    }
                }
            } else {
                items(s.partitions, key = { it.blockDevice }) { part ->
                    PartitionRow(
                        part = part,
                        sizeText = vm.sizeText(part.sizeBytes),
                        onDump = { selected = part },
                        onFlash = { flashConfirm = part; flashSource = "" },
                    )
                }
            }
        }
    }

    selected?.let { part ->
        var dest by remember(part) { mutableStateOf(PartitionTools.dumpFileFor(part).path) }
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(part.name) },
            text = {
                Column {
                    Text(part.blockDevice, fontFamily = FontFamily.Monospace)
                    Text(
                        stringResource(R.string.d_sys_part_size, vm.sizeText(part.sizeBytes)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = dest,
                        onValueChange = { dest = it },
                        label = { Text(stringResource(R.string.d_sys_part_dest)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { selected = null; vm.dump(part, File(dest)) }) {
                    Text(stringResource(R.string.d_sys_part_dump))
                }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    flashConfirm?.let { part ->
        AlertDialog(
            onDismissRequest = { flashConfirm = null },
            title = { Text(stringResource(R.string.d_sys_part_flash_confirm, part.name)) },
            text = {
                Column {
                    Text(stringResource(R.string.d_sys_part_flash_body, part.blockDevice))
                    OutlinedTextField(
                        value = flashSource,
                        onValueChange = { flashSource = it },
                        label = { Text(stringResource(R.string.d_sys_part_source)) },
                        placeholder = { Text("/storage/emulated/0/Download/boot.img") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = flashSource.isNotBlank(),
                    onClick = { flashConfirm = null; vm.flash(part, File(flashSource.trim())) },
                ) { Text(stringResource(R.string.d_sys_part_flash)) }
            },
            dismissButton = {
                TextButton(onClick = { flashConfirm = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@Composable
private fun BootCard(s: PartitionUiState, vm: PartitionViewModel) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.d_sys_part_boot_title), style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = s.bootPath,
            onValueChange = vm::setBootPath,
            label = { Text(stringResource(R.string.d_sys_part_boot_path)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
        Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Button(onClick = vm::parseBoot, modifier = Modifier.padding(end = 8.dp)) {
                Text(stringResource(R.string.d_sys_part_parse))
            }
            OutlinedButton(onClick = vm::unpackBoot, modifier = Modifier.padding(end = 8.dp)) {
                Text(stringResource(R.string.d_sys_part_unpack))
            }
            OutlinedButton(onClick = vm::repackBoot) {
                Text(stringResource(R.string.d_sys_part_repack))
            }
        }
        s.bootInfo?.let { info ->
            Column(Modifier.padding(top = 8.dp)) {
                Text(stringResource(R.string.d_sys_part_header_version, info.headerVersion), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.d_sys_part_page_size, info.pageSize), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.d_sys_part_kernel, Formatters.size(info.kernelSize)), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.d_sys_part_ramdisk, Formatters.size(info.ramdiskSize)), style = MaterialTheme.typography.bodySmall)
                if (info.hasSecond) Text(stringResource(R.string.d_sys_part_second, Formatters.size(info.secondSize)), style = MaterialTheme.typography.bodySmall)
                if (info.recoveryDtboSize > 0) Text(stringResource(R.string.d_sys_part_dtbo, Formatters.size(info.recoveryDtboSize)), style = MaterialTheme.typography.bodySmall)
                if (info.hasDtb) Text(stringResource(R.string.d_sys_part_dtb, Formatters.size(info.dtbSize)), style = MaterialTheme.typography.bodySmall)
                if (info.osVersion.isNotEmpty()) Text(stringResource(R.string.d_sys_part_os_version, info.osVersion), style = MaterialTheme.typography.bodySmall)
                if (info.name.isNotEmpty()) Text(stringResource(R.string.d_sys_part_name, info.name), style = MaterialTheme.typography.bodySmall)
                if (info.cmdline.isNotEmpty()) {
                    Text(stringResource(R.string.d_sys_part_cmdline), style = MaterialTheme.typography.bodySmall)
                    Text(info.cmdline, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Text(
            stringResource(R.string.d_sys_part_repack_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun PartitionRow(
    part: PartitionInfo,
    sizeText: String,
    onDump: () -> Unit,
    onFlash: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(part.name, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                part.blockDevice + " · " + sizeText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onDump) {
            Icon(Icons.Rounded.Download, contentDescription = stringResource(R.string.d_sys_part_dump))
        }
        IconButton(onClick = onFlash) {
            Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = stringResource(R.string.d_sys_part_flash))
        }
    }
}
