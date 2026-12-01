package ir.solina.files.feature.setedit

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.sys.SettingsEditor
import ir.solina.files.core.sys.SettingsEntry
import ir.solina.files.core.sys.SettingsTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SetEditUiState(
    val loading: Boolean = true,
    val table: SettingsTable = SettingsTable.SYSTEM,
    // Null when the full list is unavailable (no root).
    val entries: List<SettingsEntry>? = null,
    val query: String = "",
    val lookupKey: String = "",
    val lookupValue: String? = null,
    val canWrite: Boolean = false,
    val adbCommand: String = "",
    val message: String? = null,
) {
    val visible: List<SettingsEntry>
        get() = entries.orEmpty().filter {
            query.isBlank() || it.key.contains(query, ignoreCase = true) ||
                it.value.contains(query, ignoreCase = true)
        }
}

class SetEditViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(
        SetEditUiState(adbCommand = SettingsEditor.adbGrantCommand(app)),
    )
    val state: StateFlow<SetEditUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            val app = getApplication<Application>()
            val entries = withContext(Dispatchers.IO) { SettingsEditor.list(_state.value.table) }
            val canWrite = withContext(Dispatchers.IO) {
                SettingsEditor.hasWritePermission(app) || SettingsEditor.hasRoot()
            }
            _state.update { it.copy(loading = false, entries = entries, canWrite = canWrite) }
        }
    }

    fun setTable(table: SettingsTable) {
        if (table == _state.value.table) return
        _state.update { it.copy(table = table, lookupKey = "", lookupValue = null) }
        refresh()
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q) }
    fun setLookupKey(k: String) = _state.update { it.copy(lookupKey = k) }

    fun lookup() {
        val key = _state.value.lookupKey.trim()
        if (key.isEmpty()) return
        viewModelScope.launch {
            val value = withContext(Dispatchers.IO) {
                SettingsEditor.get(getApplication(), _state.value.table, key)
            }
            _state.update { it.copy(lookupValue = value) }
        }
    }

    fun save(key: String, value: String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                SettingsEditor.put(getApplication(), _state.value.table, key.trim(), value)
            }
            _state.update {
                it.copy(
                    message = if (result.ok) tr(R.string.d_sys_setedit_saved)
                    else tr(R.string.d_sys_setedit_save_failed, setEditError(result.note)),
                )
            }
            if (result.ok) refresh()
        }
    }

    fun delete(key: String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                SettingsEditor.delete(getApplication(), _state.value.table, key)
            }
            _state.update {
                it.copy(
                    message = if (result.ok) tr(R.string.d_sys_setedit_deleted)
                    else tr(R.string.d_sys_setedit_save_failed, setEditError(result.note)),
                )
            }
            if (result.ok) refresh()
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    private fun setEditError(note: String?): String = when (note) {
        "no-permission" -> tr(R.string.d_sys_setedit_err_no_permission)
        "write-failed" -> tr(R.string.d_sys_setedit_err_write_failed)
        else -> note ?: ""
    }
}
