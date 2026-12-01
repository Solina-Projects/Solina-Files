package ir.solina.files.feature.apk

import android.app.Application
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.apk.ApkManifestReader
import ir.solina.files.core.apk.ApkObfuscator
import ir.solina.files.core.apk.ApkSigning
import ir.solina.files.core.apk.SigningKeys
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.dex.DexTools
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import ir.solina.files.feature.build.runBuild
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

// Batch B2, gap 21 — APK obfuscation suite screen state.
data class ObfuscateUiState(
    val fileName: String = "",
    val packageName: String = "",
    val label: String = "",
    val loading: Boolean = true,
    val error: String? = null,
    val optStrings: Boolean = true,
    val optFlow: Boolean = true,
    val optRename: Boolean = true,
    val running: Boolean = false,
    val build: BuildRun? = null,
    val outputPath: String? = null,
)

class ObfuscateViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(ObfuscateUiState())
    val state: StateFlow<ObfuscateUiState> = _state.asStateFlow()

    private var path = ""
    private var loaded = false

    fun load(path: String) {
        if (loaded && this.path == path) return
        this.path = path
        loaded = true
        _state.value = ObfuscateUiState(fileName = File(path).name)
        viewModelScope.launch {
            val manifest = withContext(Dispatchers.IO) {
                runCatching { ApkManifestReader(getApplication<Application>().packageManager).read(path) }.getOrNull()
            }
            _state.update {
                it.copy(
                    loading = false,
                    packageName = manifest?.packageName ?: "",
                    label = manifest?.label ?: File(path).name,
                    error = if (manifest == null) tr(R.string.apk_not_an_apk) else null,
                )
            }
        }
    }

    fun setOptStrings(v: Boolean) = _state.update { it.copy(optStrings = v) }
    fun setOptFlow(v: Boolean) = _state.update { it.copy(optFlow = v) }
    fun setOptRename(v: Boolean) = _state.update { it.copy(optRename = v) }

    fun run() {
        val s = _state.value
        if (s.running || s.loading || s.error != null) return
        if (!s.optStrings && !s.optFlow && !s.optRename) {
            _state.update { it.copy(error = tr(R.string.b2_obfus_pick_one)) }
            return
        }
        val plan = listOf(
            tr(R.string.dex_step_find),
            tr(R.string.b2_obfus_step_patch),
            DexTools.STEP_WRITE_APK,
            ApkSigning.STEP_SIGN,
            ApkSigning.STEP_VERIFY,
        )
        viewModelScope.launch {
            _state.update { it.copy(running = true, outputPath = null, error = null) }
            val target = File(path)
            val result = runBuild(
                tr(R.string.b2_obfus_title),
                target.name,
                plan,
                publish = { run -> _state.update { it.copy(build = run) } },
                summary = { out: File -> tr(R.string.b2_obfus_done, out.name) },
            ) { log ->
                val work = File(getApplication<Application>().cacheDir, "obfus").apply { mkdirs() }
                    .let { File(it, "work-${System.nanoTime()}.apk") }
                try {
                    val counts = ApkObfuscator.obfuscate(
                        target,
                        work,
                        ApkObfuscator.ObfuscateOptions(s.optStrings, s.optFlow, s.optRename),
                        log,
                    )
                    log.info(tr(R.string.b2_obfus_result_strings, counts.stringsEncrypted))
                    log.info(tr(R.string.b2_obfus_result_methods, counts.methodsHardened))
                    log.info(tr(R.string.b2_obfus_result_renamed, counts.membersRenamed))
                    if (counts.classesSkipped > 0) {
                        log.warn(tr(R.string.b2_obfus_result_skipped, counts.classesSkipped))
                    }
                    val out = outputFile(target, "-obfuscated")
                    ApkSigning.sign(work, out, SigningKeys.default(getApplication<Application>().filesDir), log = log)
                    out
                } finally {
                    work.delete()
                }
            }
            result.onSuccess { out ->
                _state.update { it.copy(running = false, outputPath = out.absolutePath) }
            }.onFailure {
                _state.update { it.copy(running = false) }
            }
        }
    }

    fun closeBuild() = _state.update { it.copy(build = null) }

    private fun outputFile(target: File, suffix: String): File {
        val base = target.nameWithoutExtension
        val dir = target.parentFile?.takeIf { it.canWrite() }
            ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return FsUtil.uniqueSibling(File(dir, "$base$suffix.apk"), isDirectory = false)
    }
}
