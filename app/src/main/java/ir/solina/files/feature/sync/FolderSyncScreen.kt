package ir.solina.files.feature.sync

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.remote.RemoteConnection
import ir.solina.files.core.remote.RemoteConnectionRepository
import ir.solina.files.core.remote.RemoteFileSystems
import ir.solina.files.core.remote.RemoteProtocol
import ir.solina.files.core.sync.FolderSyncEngine
import ir.solina.files.core.sync.FolderSyncRepository
import ir.solina.files.core.sync.SyncAction
import ir.solina.files.core.sync.SyncDiffItem
import ir.solina.files.core.sync.SyncDirection
import ir.solina.files.core.sync.SyncPair
import ir.solina.files.ui.expressive.ExpressiveEmptyState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val SYNCABLE = setOf(
    RemoteProtocol.FTP, RemoteProtocol.FTPS, RemoteProtocol.SFTP,
    RemoteProtocol.SMB, RemoteProtocol.WEBDAV, RemoteProtocol.WEBDAVS,
)

data class FolderSyncUiState(
    val pairs: List<SyncPair> = emptyList(),
    val connections: List<RemoteConnection> = emptyList(),
    val selectedPairId: String? = null,
    val diff: List<SyncDiffItem> = emptyList(),
    val diffPairId: String? = null,
    val previewing: Boolean = false,
    val running: Boolean = false,
    val progressDone: Int = 0,
    val progressTotal: Int = 0,
    val progressName: String = "",
    val message: String? = null,
)

class FolderSyncViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = FolderSyncRepository(app)
    private val remoteRepo = RemoteConnectionRepository(app)

    private val _state = MutableStateFlow(FolderSyncUiState())
    val state: StateFlow<FolderSyncUiState> = _state.asStateFlow()

    private var job: Job? = null

    init {
        viewModelScope.launch { repo.pairs.collect { list -> _state.update { it.copy(pairs = list) } } }
        viewModelScope.launch {
            remoteRepo.connections.collect { list ->
                _state.update { it.copy(connections = list.filter { c -> c.protocol in SYNCABLE }) }
            }
        }
    }

    fun savePair(pair: SyncPair) = viewModelScope.launch { repo.save(pair) }

    fun deletePair(id: String) = viewModelScope.launch {
        repo.remove(id)
        _state.update {
            if (it.selectedPairId == id) it.copy(selectedPairId = null, diff = emptyList(), diffPairId = null)
            else it
        }
    }

    fun selectPair(pair: SyncPair?) {
        _state.update { it.copy(selectedPairId = pair?.id) }
        if (pair != null) preview(pair)
    }

    fun preview(pair: SyncPair) {
        val connection = _state.value.connections.firstOrNull { it.id == pair.connectionId } ?: return
        job?.cancel()
        _state.update { it.copy(previewing = true, diff = emptyList(), diffPairId = pair.id, message = null) }
        job = viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val fs = RemoteFileSystems.create(connection)
                    try {
                        fs.connect()
                        FolderSyncEngine.plan(File(pair.localPath), fs, pair.remotePath, pair.direction)
                    } finally {
                        runCatching { fs.close() }
                    }
                }
            }
            result.onSuccess { diff -> _state.update { it.copy(previewing = false, diff = diff) } }
                .onFailure { e -> _state.update { it.copy(previewing = false, message = e.message ?: tr(R.string.sync_failed, "")) } }
        }
    }

    fun runSync(pair: SyncPair, diff: List<SyncDiffItem>) {
        if (diff.isEmpty()) return
        val connection = _state.value.connections.firstOrNull { it.id == pair.connectionId } ?: return
        job?.cancel()
        _state.update { it.copy(running = true, progressDone = 0, progressTotal = diff.size, progressName = "", message = null) }
        job = viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val fs = RemoteFileSystems.create(connection)
                    try {
                        fs.connect()
                        FolderSyncEngine.apply(File(pair.localPath), fs, pair.remotePath, diff) { done, total, name ->
                            _state.update { it.copy(progressDone = done, progressTotal = total, progressName = name) }
                        }
                    } finally {
                        runCatching { fs.close() }
                    }
                }
            }
            result.onSuccess { r ->
                _state.update {
                    it.copy(
                        running = false,
                        message = tr(R.string.sync_done, r.copied, r.deleted) +
                            if (r.failed.isNotEmpty()) " (${r.failed.size})" else "",
                    )
                }
                preview(pair)
            }.onFailure { e ->
                _state.update { it.copy(running = false, message = tr(R.string.sync_failed, e.message ?: "")) }
            }
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    override fun onCleared() {
        job?.cancel()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderSyncScreen(
    onBack: () -> Unit,
    localDir: String?,
    vm: FolderSyncViewModel = viewModel(),
) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var editor by remember { mutableStateOf<SyncPair?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SyncPair?>(null) }
    ui.message?.let {
        LaunchedEffect(it) {
            snackbar.showSnackbar(it)
            vm.consumeMessage()
        }
    }
    BackHandler { onBack() }
    val selected = ui.pairs.firstOrNull { it.id == ui.selectedPairId }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.sync_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (selected != null) {
                        IconButton(onClick = { vm.preview(selected) }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.sync_preview))
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                text = { Text(stringResource(R.string.sync_new_pair)) },
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                onClick = { editor = null; showEditor = true },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        if (ui.pairs.isEmpty()) {
            ExpressiveEmptyState(
                stringResource(R.string.sync_pairs_empty),
                Modifier.fillMaxSize().padding(padding).padding(32.dp),
                icon = Icons.Rounded.Sync,
                body = stringResource(R.string.sync_pairs_empty_body),
                maxHero = 168.dp,
            )
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                items(ui.pairs, key = { it.id }) { pair ->
                    val connection = ui.connections.firstOrNull { it.id == pair.connectionId }
                    var menu by remember { mutableStateOf(false) }
                    ListItem(
                        headlineContent = { Text(pair.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Text(
                                pair.localPath + "  →  " + (connection?.name?.ifBlank { connection.host } ?: "?") + pair.remotePath,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        },
                        leadingContent = {
                            Icon(
                                Icons.Rounded.Sync, null,
                                tint = if (pair.id == ui.selectedPairId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        trailingContent = {
                            Box {
                                IconButton(onClick = { menu = true }) {
                                    Icon(Icons.Rounded.MoreVert, stringResource(R.string.common_more))
                                }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.sync_preview)) },
                                        leadingIcon = { Icon(Icons.Rounded.Refresh, null) },
                                        onClick = { menu = false; vm.selectPair(pair) },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.common_edit)) },
                                        leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                                        onClick = { menu = false; editor = pair; showEditor = true },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.common_delete)) },
                                        leadingIcon = { Icon(Icons.Rounded.Delete, null) },
                                        onClick = { menu = false; deleting = pair },
                                    )
                                }
                            }
                        },
                        modifier = Modifier.clickable { vm.selectPair(pair) },
                    )
                    HorizontalDivider()
                }
                if (selected != null) {
                    item {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                stringResource(R.string.sync_preview),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            when {
                                ui.previewing -> {
                                    Text(stringResource(R.string.sync_running), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                ui.running -> {
                                    LinearProgressIndicator(
                                        progress = { if (ui.progressTotal > 0) ui.progressDone.toFloat() / ui.progressTotal else 0f },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(
                                        stringResource(R.string.sync_progress_files, ui.progressDone, ui.progressTotal) +
                                            if (ui.progressName.isNotBlank()) " · " + ui.progressName else "",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                ui.diff.isEmpty() -> {
                                    Text(stringResource(R.string.sync_preview_empty), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                else -> {
                                    ui.diff.forEach { item ->
                                        DiffRow(item)
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        TextButton(onClick = { vm.runSync(selected, ui.diff) }, enabled = !ui.running) {
                                            Text(stringResource(R.string.sync_run))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (showEditor) {
        PairEditorDialog(
            existing = editor,
            connections = ui.connections,
            defaultLocalDir = localDir,
            onSave = { vm.savePair(it); showEditor = false },
            onDismiss = { showEditor = false },
        )
    }
    deleting?.let { pair ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.sync_delete_pair)) },
            text = { Text(stringResource(R.string.sync_delete_pair_body)) },
            confirmButton = {
                TextButton(onClick = { vm.deletePair(pair.id); deleting = null }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}

@Composable
private fun DiffRow(item: SyncDiffItem) {
    val (icon, label) = when (item.action) {
        SyncAction.UPLOAD -> Icons.Rounded.ArrowUpward to R.string.sync_upload
        SyncAction.DOWNLOAD -> Icons.Rounded.ArrowDownward to R.string.sync_download
        SyncAction.DELETE_LOCAL -> Icons.Rounded.Delete to R.string.sync_delete_local
        SyncAction.DELETE_REMOTE -> Icons.Rounded.Delete to R.string.sync_delete_remote
        SyncAction.SKIP -> Icons.Rounded.Sync to R.string.sync_skip
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Text(item.relativePath, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PairEditorDialog(
    existing: SyncPair?,
    connections: List<RemoteConnection>,
    defaultLocalDir: String?,
    onSave: (SyncPair) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(existing?.name ?: "") }
    var localPath by remember { mutableStateOf(existing?.localPath ?: defaultLocalDir.orEmpty()) }
    var remotePath by remember { mutableStateOf(existing?.remotePath ?: "/") }
    var connectionId by remember { mutableStateOf(existing?.connectionId ?: connections.firstOrNull()?.id.orEmpty()) }
    var direction by remember { mutableStateOf(existing?.direction ?: SyncDirection.TWO_WAY) }
    var connectionMenu by remember { mutableStateOf(false) }
    val selectedConnection = connections.firstOrNull { it.id == connectionId }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (existing == null) R.string.sync_new_pair else R.string.sync_edit_pair)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.sync_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    localPath, { localPath = it }, label = { Text(stringResource(R.string.sync_local_folder)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                if (connections.isEmpty()) {
                    Text(stringResource(R.string.sync_no_server), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                } else {
                    Box {
                        OutlinedTextField(
                            selectedConnection?.name?.ifBlank { selectedConnection.host } ?: "",
                            {},
                            label = { Text(stringResource(R.string.sync_remote_server)) },
                            singleLine = true, readOnly = true, modifier = Modifier.fillMaxWidth().clickable { connectionMenu = true },
                        )
                        DropdownMenu(expanded = connectionMenu, onDismissRequest = { connectionMenu = false }) {
                            connections.forEach { c ->
                                DropdownMenuItem(
                                    text = { Text(c.name.ifBlank { c.host }) },
                                    onClick = { connectionId = c.id; connectionMenu = false },
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    remotePath, { remotePath = it.trim() }, label = { Text(stringResource(R.string.sync_remote_folder)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Text(stringResource(R.string.sync_direction), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SyncDirection.entries.forEach { d ->
                        val label = when (d) {
                            SyncDirection.UPLOAD -> R.string.sync_direction_upload
                            SyncDirection.DOWNLOAD -> R.string.sync_direction_download
                            SyncDirection.TWO_WAY -> R.string.sync_direction_two_way
                        }
                        FilterChip(selected = direction == d, onClick = { direction = d }, label = { Text(stringResource(label)) })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = localPath.isNotBlank() && connectionId.isNotBlank(),
                onClick = {
                    onSave(
                        SyncPair(
                            id = existing?.id ?: "",
                            name = name.ifBlank { localPath.substringAfterLast('/') },
                            localPath = localPath.trim(),
                            connectionId = connectionId,
                            remotePath = if (remotePath.isBlank()) "/" else remotePath.trim(),
                            direction = direction,
                        ),
                    )
                },
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}
