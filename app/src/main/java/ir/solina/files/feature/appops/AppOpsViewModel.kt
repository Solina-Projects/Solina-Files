package ir.solina.files.feature.appops

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.apk.InstalledApp
import ir.solina.files.core.apk.InstalledApps
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.sys.AppOpsTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AppOpsUiState(
    val loading: Boolean = true,
    val apps: List<InstalledApp> = emptyList(),
    val showSystem: Boolean = false,
    val query: String = "",
    val selected: InstalledApp? = null,
    val modes: Map<String, String> = emptyMap(),
    val modesLoading: Boolean = false,
    val rootAvailable: Boolean? = null,
    val message: String? = null,
) {
    val visibleApps: List<InstalledApp>
        get() = apps.asSequence()
            .filter { showSystem || !it.system }
            .filter { query.isBlank() || it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true) }
            .toList()
}

class AppOpsViewModel(app: Application) : AndroidViewModel(app) {

    private val pm = app.packageManager
    private val _state = MutableStateFlow(AppOpsUiState())
    val state: StateFlow<AppOpsUiState> = _state.asStateFlow()

    init {
        reload()
        viewModelScope.launch {
            val root = withContext(Dispatchers.IO) { AppOpsTools.hasRoot() }
            _state.update { it.copy(rootAvailable = root) }
        }
    }

    fun reload() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            val apps = withContext(Dispatchers.IO) { InstalledApps(pm).list(includeSystem = true) }
            _state.update { it.copy(loading = false, apps = apps) }
        }
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q) }
    fun setShowSystem(on: Boolean) = _state.update { it.copy(showSystem = on) }
    fun consumeMessage() = _state.update { it.copy(message = null) }

    fun select(app: InstalledApp?) {
        _state.update { it.copy(selected = app, modes = emptyMap()) }
        if (app == null) return
        viewModelScope.launch {
            _state.update { it.copy(modesLoading = true) }
            val modes = withContext(Dispatchers.IO) {
                AppOpsTools.getModes(app.packageName)?.toMutableMap() ?: run {
                    // No root: per-op check through AppOpsManager.
                    val ctx = getApplication<Application>()
                    val map = HashMap<String, String>()
                    for (def in AppOpsTools.COMMON_OPS) {
                        AppOpsTools.checkMode(ctx, app.uid, app.packageName, def.op)?.let { map[def.op] = it }
                    }
                    map
                }
            }
            _state.update { it.copy(modesLoading = false, modes = modes) }
        }
    }

    // Cycles allow -> deny -> ignore -> default. Root only.
    fun cycleMode(op: String) {
        val app = _state.value.selected ?: return
        val current = _state.value.modes[op] ?: AppOpsTools.MODE_DEFAULT
        val next = when (current) {
            AppOpsTools.MODE_ALLOW -> AppOpsTools.MODE_DENY
            AppOpsTools.MODE_DENY -> AppOpsTools.MODE_IGNORE
            AppOpsTools.MODE_IGNORE -> AppOpsTools.MODE_DEFAULT
            else -> AppOpsTools.MODE_ALLOW
        }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { AppOpsTools.setMode(app.packageName, op, next) }
            if (ok) {
                _state.update {
                    it.copy(
                        modes = it.modes + (op to next),
                        message = tr(
                            R.string.d_sys_appops_changed,
                            tr(AppOpsTools.COMMON_OPS.first { d -> d.op == op }.labelRes),
                            tr(AppOpsTools.modeLabelRes(next)),
                        ),
                    )
                }
            } else {
                _state.update {
                    it.copy(message = tr(R.string.d_sys_appops_set_failed, tr(R.string.d_sys_part_err_root)))
                }
            }
        }
    }
}
