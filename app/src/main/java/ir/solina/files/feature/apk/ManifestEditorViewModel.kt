package ir.solina.files.feature.apk

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.apk.ManifestEditor
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.i18n.tr
import ir.solina.files.feature.build.runBuild
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class ManifestUiState(
    val fileName: String = "",
    val packageName: String = "",
    val loading: Boolean = true,
    val error: String? = null,
    val text: String = "",
    val dirty: Boolean = false,
    val saving: Boolean = false,
    val apkNeedsSigning: Boolean = false,
    val build: BuildRun? = null,
)

class ManifestEditorViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(ManifestUiState())
    val state: StateFlow<ManifestUiState> = _state.asStateFlow()

    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var path = ""
    private var original = ""
    private var loaded = false

    fun load(path: String) {
        if (loaded && this.path == path) return
        this.path = path
        loaded = true
        _state.value = ManifestUiState(fileName = File(path).name)
        viewModelScope.launch {
            val result = runCatching { withContext(io) { ManifestEditor.decode(File(path)) } }
            result.onSuccess { xml ->
                original = xml
                _state.update { it.copy(loading = false, text = xml) }
            }.onFailure { e ->
                _state.update { it.copy(loading = false, error = e.message ?: tr(R.string.b1_manifest_cant_read)) }
            }
        }
    }

    fun setText(text: String) {
        _state.update { it.copy(text = text, dirty = text != original) }
    }

    fun save(onSaved: () -> Unit = {}) {
        val s = _state.value
        if (s.saving || !s.dirty) return
        _state.update { it.copy(saving = true) }
        val target = File(path)
        val plan = listOf(
            tr(R.string.b1_manifest_step_encode),
            tr(R.string.dex_step_write_apk),
        )
        viewModelScope.launch {
            val result = runBuild(
                tr(R.string.b1_manifest_saving),
                target.name,
                plan,
                publish = { run -> _state.update { it.copy(build = run) } },
                summary = { _: Unit -> tr(R.string.b1_manifest_saved, target.name) },
            ) { log ->
                withContext(io) {
                    ManifestEditor.save(target, s.text, File(getApplication<Application>().cacheDir, "manifest"), log)
                }
            }
            result.onSuccess {
                original = s.text
                _state.update { it.copy(saving = false, dirty = false, apkNeedsSigning = true) }
                onSaved()
            }.onFailure {
                _state.update { it.copy(saving = false) }
            }
        }
    }

    fun acknowledgeSigning() = _state.update { it.copy(apkNeedsSigning = false) }

    fun closeBuild() = _state.update { it.copy(build = null) }

    val apkPath: String get() = path
}
