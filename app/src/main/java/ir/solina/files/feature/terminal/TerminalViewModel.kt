// Batch C, gap 27 — built-in terminal ViewModel.
package ir.solina.files.feature.terminal

import android.app.Application
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.root.RootManager
import ir.solina.files.core.terminal.ShellSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class TerminalViewModel(app: Application) : AndroidViewModel(app) {

    private val session = ShellSession(viewModelScope)

    val lines: StateFlow<List<String>> = session.lines
    val alive: StateFlow<Boolean> = session.alive
    val mode: StateFlow<ShellSession.Mode> = session.mode
    val cwd: StateFlow<String> = session.cwd
    val history: StateFlow<List<String>> = session.history

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    init {
        val startDir = Environment.getExternalStorageDirectory()?.absolutePath ?: "/storage/emulated/0"
        session.start(ShellSession.Mode.APP, startDir)
    }

    fun setMode(mode: ShellSession.Mode) {
        if (mode == session.mode.value) return
        _message.value = null
        if (mode == ShellSession.Mode.ROOT) {
            viewModelScope.launch {
                if (!RootManager.request()) {
                    _message.value = tr(R.string.c2_term_no_root)
                    return@launch
                }
                session.start(mode, session.cwd.value)
            }
        } else {
            session.start(mode, session.cwd.value)
        }
    }

    fun send(command: String) {
        if (!session.send(command)) {
            _message.value = tr(R.string.c2_term_not_running)
        } else {
            _message.value = null
        }
    }

    fun clear() = session.clear()

    fun restart() {
        _message.value = null
        session.start(session.mode.value, session.cwd.value)
    }

    fun setMessage(message: String?) {
        _message.value = message
    }

    override fun onCleared() {
        session.stop()
        super.onCleared()
    }
}
