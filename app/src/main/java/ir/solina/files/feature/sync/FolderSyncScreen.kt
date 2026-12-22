package ir.solina.files.feature.sync

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import ir.solina.files.core.sync.SyncPlan
import ir.solina.files.core.sync.SyncEntry
import ir.solina.files.core.sync.SyncKind
import ir.solina.files.core.sync.SyncStateStore
import ir.solina.files.core.util.Formatters
import ir.solina.files.ui.expressive.ExpressiveEmptyState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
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
    val plan: SyncPlan? = null,
    val previewPair: SyncPair? = null,
    val previewConnection: RemoteConnection? = null,
    val resolutions: Map<String, SyncAction> = emptyMap(),
    val previewing: Boolean = false,
    val running: Boolean = false,
    val progressDone: Int = 0,
    val progressTotal: Int = 0,
    val progressName: String = "",
    val message: String? = null,
    val recoveryPending: Boolean = false,
    val recoveryDetails: String? = null,
)

class FolderSyncViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = FolderSyncRepository(app)
    private val remoteRepo = RemoteConnectionRepository(app)
    private val stateDir = File(app.noBackupFilesDir, "folder-sync")
    private fun store(pair: SyncPair, connection: RemoteConnection?) = SyncStateStore(stateDir, pair, connection)

    private suspend fun mayModifyPair(pair: SyncPair): Boolean = try {
        val connection = _state.value.connections.firstOrNull { it.id == pair.connectionId }
        if (withContext(Dispatchers.IO) { store(pair, connection).hasPending() }) {
            _state.update { it.copy(message = tr(R.string.sync_recovery_needed)) }
            false
        } else true
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        _state.update { it.copy(message = tr(R.string.sync_failed, e.message ?: "")) }
        false
    }

    private val _state = MutableStateFlow(FolderSyncUiState())
    val state: StateFlow<FolderSyncUiState> = _state.asStateFlow()

    private var job: Job? = null
    private var generation = 0L

    init {
        viewModelScope.launch {
            repo.pairs.collect { list ->
                val old = _state.value
                if (!old.running && old.previewPair != null && old.previewPair !in list) cancelPreview()
                _state.update { it.copy(pairs = list, selectedPairId = it.selectedPairId?.takeIf { id -> list.any { p -> p.id == id } }) }
            }
        }
        viewModelScope.launch {
            remoteRepo.connections.collect { list ->
                val available = list.filter { it.protocol in SYNCABLE }
                val old = _state.value
                if (!old.running && old.previewConnection != null && old.previewConnection !in available) cancelPreview()
                _state.update { it.copy(connections = available) }
            }
        }
    }

    fun savePair(pair: SyncPair) = viewModelScope.launch {
        if (_state.value.running) return@launch
        if (pair.id.isNotBlank() && !mayModifyPair(pair)) return@launch
        if (_state.value.running) return@launch
        if (_state.value.selectedPairId == pair.id) cancelPreview()
        repo.save(pair)
    }

    fun deletePair(id: String) = viewModelScope.launch {
        if (_state.value.running) return@launch
        val pair = _state.value.pairs.firstOrNull { it.id == id } ?: return@launch
        if (!mayModifyPair(pair) || _state.value.running) return@launch
        if (_state.value.selectedPairId == id) {
            cancelPreview()
            _state.update { it.copy(selectedPairId = null) }
        }
        repo.remove(id)
    }

    fun cancelPreview() {
        if (_state.value.running) return
        generation++
        job?.cancel()
        _state.update { it.copy(previewing = false, plan = null, previewPair = null, previewConnection = null, resolutions = emptyMap(), recoveryPending = false, recoveryDetails = null) }
    }

    fun selectPair(pair: SyncPair?) {
        if (_state.value.running) return
        if (pair == null) {
            cancelPreview()
            _state.update { it.copy(selectedPairId = null) }
        } else preview(pair)
    }

    fun preview(pair: SyncPair) {
        if (_state.value.running || pair !in _state.value.pairs) return
        cancelPreview()
        val connection = _state.value.connections.firstOrNull { it.id == pair.connectionId }
        if (connection == null) {
            _state.update { it.copy(selectedPairId = pair.id, message = tr(R.string.sync_no_server)) }
            return
        }
        val ticket = generation
        _state.update { it.copy(selectedPairId = pair.id, previewing = true, previewPair = pair, previewConnection = connection, message = null) }
        job = viewModelScope.launch {
            try {
                val storage = store(pair, connection)
                val pending = withContext(Dispatchers.IO) { storage.hasPending() }
                if (pending) {
                    val details = withContext(Dispatchers.IO) { storage.recoveryDetails() }
                    ensureActive()
                    if (ticket == generation) _state.update { it.copy(previewing = false, recoveryPending = true, recoveryDetails = details) }
                    return@launch
                }
                val plan = withContext(Dispatchers.IO) {
                    RemoteFileSystems.create(connection).use { fs ->
                        fs.connect()
                        FolderSyncEngine.preview(File(pair.localPath), fs, pair.remotePath, pair.direction, pair.mirrorDeletes, storage)
                    }
                }
                ensureActive()
                if (ticket == generation) _state.update { it.copy(previewing = false, plan = plan) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ticket == generation) _state.update { it.copy(previewing = false, plan = null, message = tr(R.string.sync_failed, e.message ?: "")) }
            }
        }
    }

    fun resolve(path: String, action: SyncAction) {
        if (action !in listOf(SyncAction.UPLOAD, SyncAction.DOWNLOAD, SyncAction.SKIP)) return
        if (action == SyncAction.UPLOAD && _state.value.plan?.remotePublication != true) return
        _state.update {
            if (it.running || it.previewing || it.plan?.items?.any { row -> row.relativePath == path && row.canResolve } != true) it
            else it.copy(resolutions = it.resolutions + (path to action))
        }
    }

    fun runSync(pair: SyncPair, approved: SyncPlan, resolutions: Map<String, SyncAction>) {
        val current = _state.value
        if (current.running || current.previewing || current.plan !== approved || current.resolutions != resolutions ||
            current.previewPair != pair || current.selectedPairId != pair.id || pair !in current.pairs) return
        val connection = current.previewConnection ?: return
        if (connection !in current.connections || connection.id != pair.connectionId) return
        if (approved.items.any { it.canResolve && it.relativePath !in resolutions }) return
        val total = approved.items.count { it.chosen(resolutions[it.relativePath]).writes }
        if (total == 0 && approved.matched == 0 && approved.history.isEmpty()) return
        _state.update { it.copy(running = true, progressDone = 0, progressTotal = total, progressName = "", message = null) }
        job = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    RemoteFileSystems.create(connection).use { fs ->
                        fs.connect()
                        FolderSyncEngine.apply(fs, approved, resolutions, store(pair, connection)) { done, count, name ->
                            _state.update { it.copy(progressDone = done, progressTotal = count, progressName = name) }
                        }
                    }
                }
                val details = withContext(Dispatchers.IO) { store(pair, connection).recoveryDetails() }
                _state.update {
                    it.copy(running = false, plan = null, previewPair = null, previewConnection = null, resolutions = emptyMap(),
                        recoveryPending = result.recoveryPending, recoveryDetails = details,
                        message = tr(R.string.sync_done_checkpoint, result.copied, result.directories, result.deleted,
                            result.failed.size, result.remaining, result.failed.firstOrNull().orEmpty()))
                }
            } catch (e: CancellationException) {
                _state.update { it.copy(running = false, plan = null, previewPair = null, previewConnection = null, resolutions = emptyMap()) }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(running = false, plan = null, previewPair = null, previewConnection = null, resolutions = emptyMap(),
                    message = tr(R.string.sync_failed, e.message ?: "")) }
            }
        }
    }

    fun recover(pair: SyncPair, acknowledge: Boolean) {
        val current = _state.value
        if (current.running || current.previewing || current.selectedPairId != pair.id || !current.recoveryPending) return
        val connection = current.connections.firstOrNull { it.id == pair.connectionId } ?: return
        _state.update { it.copy(running = true, progressTotal = 0, progressDone = 0, progressName = "", message = null) }
        job = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val storage = store(pair, connection)
                    RemoteFileSystems.create(connection).use { fs ->
                        fs.connect()
                        if (acknowledge) FolderSyncEngine.acknowledgeRecovery(File(pair.localPath), fs, pair.remotePath, storage)
                        else FolderSyncEngine.recover(File(pair.localPath), fs, pair.remotePath, storage)
                    }
                }
                _state.update { it.copy(running = false, recoveryPending = false, recoveryDetails = null,
                    message = tr(R.string.sync_recovered)) }
            } catch (e: CancellationException) {
                _state.update { it.copy(running = false) }
                throw e
            } catch (e: Exception) {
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
    var confirming by remember { mutableStateOf(false) }
    var recoveryConfirm by remember(ui.selectedPairId) { mutableStateOf<Boolean?>(null) }
    var conflictsOnly by remember(ui.plan) { mutableStateOf(false) }
    val plan = ui.plan
    val actions = remember(plan, ui.resolutions) { plan?.items.orEmpty().map { it.chosen(ui.resolutions[it.relativePath]) } }
    val unresolved = remember(plan, ui.resolutions) { plan?.items.orEmpty().count { it.canResolve && it.relativePath !in ui.resolutions } }
    val conflictCount = remember(plan) { plan?.items.orEmpty().count { it.action == SyncAction.CONFLICT } }
    val blockedCount = remember(plan) { plan?.items.orEmpty().count { it.action == SyncAction.BLOCKED } }
    val keptCount = remember(plan) { plan?.items.orEmpty().count { it.action == SyncAction.KEEP_EXTRA } }
    val transfers = actions.count { it == SyncAction.UPLOAD || it == SyncAction.DOWNLOAD }
    val deletions = actions.count { it == SyncAction.DELETE_LOCAL || it == SyncAction.DELETE_REMOTE }
    val directories = actions.count { it == SyncAction.CREATE_LOCAL_DIR || it == SyncAction.CREATE_REMOTE_DIR }
    val replacements = remember(plan, ui.resolutions) { plan?.items.orEmpty().count {
        val choice = it.chosen(ui.resolutions[it.relativePath])
        (choice == SyncAction.UPLOAD && it.remote?.kind == SyncKind.FILE) ||
            (choice == SyncAction.DOWNLOAD && it.local?.kind == SyncKind.FILE)
    } }
    LaunchedEffect(plan, ui.resolutions, ui.selectedPairId) { confirming = false }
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
                        IconButton(onClick = { vm.preview(selected) }, enabled = !ui.running && !ui.previewing) {
                            Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.sync_preview))
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            if (!ui.running) ExtendedFloatingActionButton(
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
                            Column {
                                Text(stringResource(directionLabel(pair.direction)), style = MaterialTheme.typography.labelMedium)
                                Text(pair.localPath, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Ltr))
                                Text((connection?.name?.ifBlank { connection.host } ?: "?") + pair.remotePath,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Ltr))
                            }
                        },
                        leadingContent = {
                            Icon(
                                Icons.Rounded.Sync, null,
                                tint = if (pair.id == ui.selectedPairId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        trailingContent = {
                            Box {
                                IconButton(onClick = { menu = true }, enabled = !ui.running) {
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
                        modifier = Modifier.clickable(enabled = !ui.running) { vm.selectPair(pair) },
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
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    Text(stringResource(R.string.sync_scanning), style = MaterialTheme.typography.bodyMedium)
                                    TextButton(onClick = vm::cancelPreview) { Text(stringResource(R.string.common_cancel)) }
                                }
                                ui.running -> {
                                    LinearProgressIndicator(
                                        progress = { if (ui.progressTotal > 0) ui.progressDone.toFloat() / ui.progressTotal else 0f },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(stringResource(R.string.sync_progress_files, ui.progressDone, ui.progressTotal) +
                                        if (ui.progressName.isNotBlank()) " · " + ui.progressName else "",
                                        style = MaterialTheme.typography.bodyMedium)
                                }
                                ui.recoveryPending -> {
                                    Text(stringResource(R.string.sync_recovery_needed), color = MaterialTheme.colorScheme.error)
                                    ui.recoveryDetails?.let { Text(it, style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content)) }
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = { recoveryConfirm = false }) { Text(stringResource(R.string.sync_recover)) }
                                        TextButton(onClick = { recoveryConfirm = true }) { Text(stringResource(R.string.sync_recovery_ack)) }
                                    }
                                }
                                plan == null -> {
                                    TextButton(onClick = { vm.preview(selected) }) { Text(stringResource(R.string.sync_preview)) }
                                }
                                else -> {
                                    Text(stringResource(R.string.sync_read_only_preview), style = MaterialTheme.typography.bodySmall)
                                    Text(stringResource(R.string.sync_plan_summary, transfers, directories, deletions, plan.matched),
                                        style = MaterialTheme.typography.bodyMedium)
                                    if (replacements > 0) Text(stringResource(R.string.sync_replace_count, replacements),
                                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                    Text(stringResource(R.string.sync_conflict_summary, conflictCount, blockedCount, keptCount),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (conflictCount + blockedCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (!plan.remotePublication) Text(stringResource(R.string.sync_remote_publish_unsupported),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                    if (plan.items.isEmpty()) Text(stringResource(R.string.sync_preview_empty))
                                    if (conflictCount + blockedCount > 0) {
                                        FilterChip(selected = conflictsOnly, onClick = { conflictsOnly = !conflictsOnly },
                                            label = { Text(stringResource(R.string.sync_show_conflicts)) })
                                    }
                                    if (unresolved > 0) Text(stringResource(R.string.sync_unresolved, unresolved), color = MaterialTheme.colorScheme.error)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        TextButton(onClick = { confirming = true },
                                            enabled = unresolved == 0 && (transfers + deletions + directories > 0 || plan.matched > 0 || plan.history.isNotEmpty())) {
                                            Text(stringResource(R.string.sync_run))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!ui.previewing && !ui.running && plan != null) {
                        val visible = if (conflictsOnly) plan.items.filter { it.action in listOf(SyncAction.CONFLICT, SyncAction.BLOCKED) } else plan.items
                        items(visible, key = { "sync-row:" + it.relativePath }) { item ->
                            DiffRow(item, ui.resolutions[item.relativePath], plan.remotePublication) { action -> vm.resolve(item.relativePath, action) }
                            HorizontalDivider()
                        }
                        item { Box(Modifier.padding(bottom = 96.dp)) }
                    }
                }
            }
        }
    }
    if (confirming && plan != null && selected != null) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.sync_confirm_title)) },
            text = { Text(stringResource(R.string.sync_confirm_body, transfers, directories, deletions, replacements)) },
            confirmButton = {
                TextButton(onClick = { confirming = false; vm.runSync(selected, plan, ui.resolutions) }) {
                    Text(stringResource(R.string.sync_run))
                }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    recoveryConfirm?.let { acknowledge ->
        if (selected != null) AlertDialog(
            onDismissRequest = { recoveryConfirm = null },
            title = { Text(stringResource(if (acknowledge) R.string.sync_recovery_ack else R.string.sync_recover)) },
            text = { Text(stringResource(if (acknowledge) R.string.sync_recovery_ack_body else R.string.sync_recovery_body)) },
            confirmButton = { TextButton(onClick = { recoveryConfirm = null; vm.recover(selected, acknowledge) }) {
                Text(stringResource(if (acknowledge) R.string.sync_recovery_ack else R.string.sync_recover))
            } },
            dismissButton = { TextButton(onClick = { recoveryConfirm = null }) { Text(stringResource(R.string.common_cancel)) } },
        )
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

private fun directionLabel(direction: SyncDirection) = when (direction) {
    SyncDirection.UPLOAD -> R.string.sync_direction_upload
    SyncDirection.DOWNLOAD -> R.string.sync_direction_download
    SyncDirection.TWO_WAY -> R.string.sync_direction_two_way
}

private fun actionLabel(action: SyncAction) = when (action) {
    SyncAction.UPLOAD -> R.string.sync_upload
    SyncAction.DOWNLOAD -> R.string.sync_download
    SyncAction.DELETE_LOCAL -> R.string.sync_delete_local
    SyncAction.DELETE_REMOTE -> R.string.sync_delete_remote
    SyncAction.CREATE_LOCAL_DIR -> R.string.sync_create_local
    SyncAction.CREATE_REMOTE_DIR -> R.string.sync_create_remote
    SyncAction.CONFLICT -> R.string.sync_conflict
    SyncAction.BLOCKED -> R.string.sync_blocked
    SyncAction.KEEP_EXTRA -> R.string.sync_keep_extra
    SyncAction.SKIP -> R.string.sync_skip
}

private fun itemActionLabel(item: SyncDiffItem, action: SyncAction): Int = when {
    action == SyncAction.UPLOAD && item.remote?.kind == SyncKind.FILE -> R.string.sync_replace_remote
    action == SyncAction.DOWNLOAD && item.local?.kind == SyncKind.FILE -> R.string.sync_replace_local
    else -> actionLabel(action)
}

@Composable
private fun EntryDescription(entry: SyncEntry?): String = when (entry?.kind) {
    null -> stringResource(R.string.sync_missing)
    SyncKind.DIRECTORY -> stringResource(R.string.sync_directory)
    SyncKind.UNSAFE -> stringResource(R.string.sync_blocked)
    SyncKind.FILE -> Formatters.size(entry.size) + " · " + Formatters.date(entry.modified)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiffRow(item: SyncDiffItem, resolution: SyncAction?, remotePublication: Boolean, onResolve: (SyncAction) -> Unit) {
    val action = item.chosen(resolution)
    val danger = item.action in listOf(SyncAction.CONFLICT, SyncAction.BLOCKED)
    val icon = when (if (item.canResolve && resolution != null) action else item.action) {
        SyncAction.UPLOAD, SyncAction.CREATE_REMOTE_DIR -> Icons.Rounded.ArrowUpward
        SyncAction.DOWNLOAD, SyncAction.CREATE_LOCAL_DIR -> Icons.Rounded.ArrowDownward
        SyncAction.DELETE_LOCAL, SyncAction.DELETE_REMOTE -> Icons.Rounded.Delete
        else -> Icons.Rounded.Sync
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            Text(item.relativePath, modifier = Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr))
            Text(stringResource(itemActionLabel(item, item.action)), style = MaterialTheme.typography.labelMedium,
                color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(stringResource(R.string.sync_side_local, EntryDescription(item.local)), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.sync_side_remote, EntryDescription(item.remote)), style = MaterialTheme.typography.bodySmall)
        if (item.canResolve) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(SyncAction.UPLOAD, SyncAction.DOWNLOAD, SyncAction.SKIP).filter { remotePublication || it != SyncAction.UPLOAD }.forEach { choice ->
                    FilterChip(selected = resolution == choice, onClick = { onResolve(choice) },
                        label = { Text(stringResource(itemActionLabel(item, choice))) })
                }
            }
        }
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
    var mirrorDeletes by remember { mutableStateOf(existing?.mirrorDeletes ?: false) }
    var connectionMenu by remember { mutableStateOf(false) }
    val selectedConnection = connections.firstOrNull { it.id == connectionId }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (existing == null) R.string.sync_new_pair else R.string.sync_edit_pair)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                        FilterChip(selected = direction == d, onClick = { direction = d; if (d == SyncDirection.TWO_WAY) mirrorDeletes = false },
                            label = { Text(stringResource(directionLabel(d))) })
                    }
                }
                if (direction != SyncDirection.TWO_WAY) {
                    FilterChip(selected = mirrorDeletes, onClick = { mirrorDeletes = !mirrorDeletes },
                        label = { Text(stringResource(R.string.sync_mirror_deletes)) })
                    Text(stringResource(R.string.sync_mirror_help), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = localPath.trim().startsWith("/") && remotePath.trim().startsWith("/") && connectionId.isNotBlank(),
                onClick = {
                    onSave(
                        SyncPair(
                            id = existing?.id ?: "",
                            name = name.ifBlank { localPath.substringAfterLast('/') },
                            localPath = localPath.trim(),
                            connectionId = connectionId,
                            remotePath = if (remotePath.isBlank()) "/" else remotePath.trim(),
                            direction = direction,
                            mirrorDeletes = mirrorDeletes && direction != SyncDirection.TWO_WAY,
                        ),
                    )
                },
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}
