// Batch C, gap 27 — built-in shell session.
// A persistent shell (sh, or su when root is available) driven through
// ProcessBuilder, with stdout and stderr merged. This is a plain shell,
// not a terminal emulator: there is no PTY, so interactive programs
// (vim, top, ssh prompts), job control and arrow-key editing do not work.
// For a full terminal the screen offers to open the same folder in Termux.
package ir.solina.files.core.terminal

import android.os.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

class ShellSession(private val scope: CoroutineScope) {

    enum class Mode { APP, ROOT }

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private val _alive = MutableStateFlow(false)
    val alive: StateFlow<Boolean> = _alive.asStateFlow()

    private val _mode = MutableStateFlow(Mode.APP)
    val mode: StateFlow<Mode> = _mode.asStateFlow()

    private val _cwd = MutableStateFlow("")
    val cwd: StateFlow<String> = _cwd.asStateFlow()

    private val _history = MutableStateFlow<List<String>>(emptyList())
    val history: StateFlow<List<String>> = _history.asStateFlow()

    private var process: Process? = null
    private var readerJob: Job? = null
    private var waiterJob: Job? = null

    fun start(mode: Mode, cwd: String) {
        stop()
        _mode.value = mode
        _cwd.value = cwd
        scope.launch(Dispatchers.IO) {
            try {
                val proc = ProcessBuilder(if (mode == Mode.ROOT) "su" else "sh")
                    .directory(File(cwd))
                    .redirectErrorStream(true)
                    .start()
                process = proc
                _alive.value = true
                readerJob = scope.launch(Dispatchers.IO) {
                    try {
                        val reader = proc.inputStream.bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            append(line)
                        }
                    } catch (_: IOException) {
                        // Process died; the waiter below reports it.
                    }
                }
                waiterJob = scope.launch(Dispatchers.IO) {
                    runCatching { proc.waitFor() }
                    _alive.value = false
                    if (process === proc) process = null
                }
            } catch (e: IOException) {
                append("Cannot start shell: " + (e.message ?: ""))
                _alive.value = false
            }
        }
    }

    // Returns false when the shell is not running.
    fun send(raw: String): Boolean {
        val command = raw.trim()
        if (command.isEmpty()) return true
        _history.update { (listOf(command) + it).distinct().take(50) }
        append("$ " + command)
        when {
            command == "clear" -> {
                _lines.value = emptyList()
                return true
            }
            command == "exit" -> {
                stop()
                return true
            }
            command == "cd" || command.startsWith("cd ") -> {
                val arg = command.removePrefix("cd").trim()
                val target = when {
                    arg.isEmpty() -> Environment.getExternalStorageDirectory()?.absolutePath ?: _cwd.value
                    arg.startsWith("/") -> arg
                    else -> _cwd.value.trimEnd('/') + "/" + arg
                }
                val dir = runCatching { File(target).canonicalFile }.getOrNull()
                if (dir != null && dir.isDirectory) {
                    start(_mode.value, dir.absolutePath)
                } else {
                    append("cd: no such directory: " + arg)
                }
                return true
            }
        }
        val proc = process
        if (proc == null || !proc.isAliveCompat()) return false
        return try {
            proc.outputStream.write((command + "\n").toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()
            true
        } catch (_: IOException) {
            false
        }
    }

    fun clear() {
        _lines.value = emptyList()
    }

    fun stop() {
        readerJob?.cancel()
        waiterJob?.cancel()
        readerJob = null
        waiterJob = null
        runCatching { process?.destroy() }
        process = null
        _alive.value = false
    }

    private fun append(line: String) {
        _lines.update { current ->
            if (current.size >= MAX_LINES) current.drop(current.size - MAX_LINES + 1) + line
            else current + line
        }
    }

    // Process.isAlive needs API 26; below that, exitValue() throws
    // IllegalThreadStateException while the process is still running.
    private fun Process.isAliveCompat(): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            isAlive()
        } else {
            try {
                exitValue()
                false
            } catch (_: IllegalThreadStateException) {
                true
            }
        }
    }

    private companion object {
        const val MAX_LINES = 2000
    }
}
