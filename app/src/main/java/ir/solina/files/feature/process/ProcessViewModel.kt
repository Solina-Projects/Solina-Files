package ir.solina.files.feature.process

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.sys.ProcInfo
import ir.solina.files.core.sys.ProcessManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ProcessUiState(
    val loading: Boolean = true,
    val processes: List<ProcInfo> = emptyList(),
    val query: String = "",
    val message: String? = null,
) {
    val visible: List<ProcInfo>
        get() = processes.filter { query.isBlank() || it.processName.contains(query, ignoreCase = true) }
}

class ProcessViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(ProcessUiState())
    val state: StateFlow<ProcessUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            val list = withContext(Dispatchers.IO) { ProcessManager.list(getApplication()) }
            _state.update { it.copy(loading = false, processes = list) }
        }
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q) }

    fun killBackground(proc: ProcInfo) {
        val pkg = proc.packageName ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                ProcessManager.killBackground(getApplication(), pkg)
            }
            _state.update {
                it.copy(message = if (ok) tr(R.string.c_sys_proc_killed) else tr(R.string.c_sys_proc_failed, pkg))
            }
            if (ok) refresh()
        }
    }

    fun forceStop(proc: ProcInfo) {
        val pkg = proc.packageName ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { ProcessManager.forceStop(pkg) }
            _state.update {
                it.copy(message = if (ok) tr(R.string.c_sys_proc_force_stopped) else tr(R.string.c_sys_proc_failed, pkg))
            }
            if (ok) refresh()
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }
}
