package ir.solina.files.feature.batchops

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.apk.InstalledApp
import ir.solina.files.core.apk.InstalledApps
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.sys.BatchAppOps
import ir.solina.files.core.sys.BatchOp
import ir.solina.files.feature.explorer.TaskState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class BatchOpsUiState(
    val loading: Boolean = true,
    val all: List<InstalledApp> = emptyList(),
    val showSystem: Boolean = false,
    val query: String = "",
    val selected: Set<String> = emptySet(),
    val rootAvailable: Boolean? = null,
    val task: TaskState? = null,
    val message: String? = null,
    // Package awaiting the system uninstall dialog (no-root path).
    val pendingUninstall: String? = null,
    val pendingUninstallQueue: List<String> = emptyList(),
) {
    val visible: List<InstalledApp>
        get() = all.asSequence()
            .filter { showSystem || !it.system }
            .filter { query.isBlank() || it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true) }
            .toList()
}

class BatchOpsViewModel(app: Application) : AndroidViewModel(app) {

    private val pm = app.packageManager
    private val ops = BatchAppOps(app)
    private val _state = MutableStateFlow(BatchOpsUiState())
    val state: StateFlow<BatchOpsUiState> = _state.asStateFlow()

    init {
        reload()
        viewModelScope.launch {
            val root = withContext(Dispatchers.IO) { ops.hasRoot() }
            _state.update { it.copy(rootAvailable = root) }
        }
    }

    fun reload() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            val apps = withContext(Dispatchers.IO) { InstalledApps(pm).list(includeSystem = true) }
            _state.update { it.copy(loading = false, all = apps) }
        }
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q) }
    fun setShowSystem(on: Boolean) = _state.update { it.copy(showSystem = on) }

    fun toggle(pkg: String) = _state.update {
        it.copy(selected = if (pkg in it.selected) it.selected - pkg else it.selected + pkg)
    }

    fun selectAll() = _state.update { s -> s.copy(selected = s.visible.mapTo(HashSet()) { it.packageName }) }
    fun clearSelection() = _state.update { it.copy(selected = emptySet()) }
    fun consumeMessage() = _state.update { it.copy(message = null) }

    fun hasBackup(pkg: String): Boolean = ops.hasBackup(pkg)

    fun runOp(op: BatchOp) {
        val targets = _state.value.all.filter { it.packageName in _state.value.selected }
        if (targets.isEmpty()) {
            _state.update { it.copy(message = tr(R.string.c_sys_batch_select_apps)) }
            return
        }
        viewModelScope.launch {
            var done = 0
            val failed = ArrayList<String>()
            val dialogQueue = ArrayList<String>()
            try {
                for ((i, app) in targets.withIndex()) {
                    _state.update {
                        it.copy(task = TaskState(opLabel(op), app.label, i.toFloat() / targets.size, indeterminate = false))
                    }
                    val result = withContext(Dispatchers.IO) { ops.apply(op, app) }
                    when {
                        result.ok -> done++
                        result.needsSystemDialog -> dialogQueue += app.packageName
                        else -> failed += app.label
                    }
                    _state.update {
                        it.copy(task = TaskState(opLabel(op), app.label, (i + 1f) / targets.size, indeterminate = false))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                _state.update { it.copy(task = null) }
            }
            val msg = if (failed.isEmpty() && dialogQueue.isEmpty()) {
                tr(R.string.c_sys_batch_done, done, targets.size)
            } else if (dialogQueue.isNotEmpty() && failed.isEmpty()) {
                tr(R.string.c_sys_batch_done, done, targets.size)
            } else {
                tr(R.string.c_sys_batch_partial, done, targets.size, failed.joinToString())
            }
            _state.update {
                it.copy(
                    message = msg,
                    selected = if (dialogQueue.isEmpty()) emptySet() else it.selected,
                    pendingUninstall = dialogQueue.firstOrNull(),
                    pendingUninstallQueue = dialogQueue.drop(1),
                )
            }
        }
    }

    // Called after the system uninstall dialog for the pending package
    // returns (any result): advance to the next queued package.
    fun advanceUninstallQueue() {
        val s = _state.value
        val next = s.pendingUninstallQueue.firstOrNull()
        _state.update {
            it.copy(
                pendingUninstall = next,
                pendingUninstallQueue = s.pendingUninstallQueue.drop(1),
                selected = if (next == null) emptySet() else it.selected,
            )
        }
        if (next == null) reload()
    }

    private fun opLabel(op: BatchOp): String = when (op) {
        BatchOp.FREEZE -> tr(R.string.c_sys_batch_freeze)
        BatchOp.UNFREEZE -> tr(R.string.c_sys_batch_unfreeze)
        BatchOp.UNINSTALL -> tr(R.string.c_sys_batch_uninstall)
        BatchOp.CLEAR_DATA -> tr(R.string.c_sys_batch_clear_data)
        BatchOp.BACKUP_DATA -> tr(R.string.c_sys_batch_backup)
        BatchOp.RESTORE_DATA -> tr(R.string.c_sys_batch_restore)
    }
}
