package ir.solina.files.feature.logcat

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.core.sys.LogLine
import ir.solina.files.core.sys.LogcatReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LogcatUiState(
    val loading: Boolean = true,
    val lines: List<LogLine> = emptyList(),
    val showAll: Boolean = false,
    val fullLogsWork: Boolean = false,
    val level: Char? = null,
    val query: String = "",
) {
    val visible: List<LogLine>
        get() = lines.filter { line ->
            (level == null || line.level == level) &&
                (query.isBlank() || line.raw.contains(query, ignoreCase = true))
        }
}

class LogcatViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(LogcatUiState())
    val state: StateFlow<LogcatUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        val showAll = _state.value.showAll
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            val (lines, fullWorks) = withContext(Dispatchers.IO) {
                if (showAll) {
                    LogcatReader.readAll()
                } else {
                    LogcatReader.readOwn() to false
                }
            }
            _state.update { it.copy(loading = false, lines = lines, fullLogsWork = fullWorks) }
        }
    }

    fun setShowAll(on: Boolean) {
        _state.update { it.copy(showAll = on) }
        refresh()
    }

    fun setLevel(level: Char?) = _state.update { it.copy(level = level) }
    fun setQuery(q: String) = _state.update { it.copy(query = q) }
    fun clearView() = _state.update { it.copy(lines = emptyList()) }
}
