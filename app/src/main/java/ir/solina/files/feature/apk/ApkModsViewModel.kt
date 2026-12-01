package ir.solina.files.feature.apk

import android.app.Application
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.apk.ApkCloner
import ir.solina.files.core.apk.ApkManifestReader
import ir.solina.files.core.apk.ApkMods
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

// Batch B2, gap 22 — one-click APK mods screen state.
data class ApkModsUiState(
    val fileName: String = "",
    val packageName: String = "",
    val label: String = "",
    val loading: Boolean = true,
    val error: String? = null,
    val modXposed: Boolean = false,
    val modPopup: Boolean = false,
    val modLog: Boolean = false,
    val modSecure: Boolean = false,
    val modCrash: Boolean = false,
    val modRename: Boolean = false,
    val newPackage: String = "",
    val running: Boolean = false,
    val build: BuildRun? = null,
    val outputPath: String? = null,
)

class ApkModsViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(ApkModsUiState())
    val state: StateFlow<ApkModsUiState> = _state.asStateFlow()

    private var path = ""
    private var loaded = false

    fun load(path: String) {
        if (loaded && this.path == path) return
        this.path = path
        loaded = true
        _state.value = ApkModsUiState(fileName = File(path).name)
        viewModelScope.launch {
            val manifest = withContext(Dispatchers.IO) {
                runCatching { ApkManifestReader(getApplication<Application>().packageManager).read(path) }.getOrNull()
            }
            _state.update {
                it.copy(
                    loading = false,
                    packageName = manifest?.packageName ?: "",
                    label = manifest?.label ?: File(path).name,
                    newPackage = manifest?.packageName?.let { pkg -> ApkCloner.suggestPackage(pkg) } ?: "",
                    error = if (manifest == null) tr(R.string.apk_not_an_apk) else null,
                )
            }
        }
    }

    fun setModXposed(v: Boolean) = _state.update { it.copy(modXposed = v) }
    fun setModPopup(v: Boolean) = _state.update { it.copy(modPopup = v) }
    fun setModLog(v: Boolean) = _state.update { it.copy(modLog = v) }
    fun setModSecure(v: Boolean) = _state.update { it.copy(modSecure = v) }
    fun setModCrash(v: Boolean) = _state.update { it.copy(modCrash = v) }
    fun setModRename(v: Boolean) = _state.update { it.copy(modRename = v) }
    fun setNewPackage(v: String) = _state.update { it.copy(newPackage = v) }

    fun run() {
        val s = _state.value
        if (s.running || s.loading || s.error != null) return
        val options = ApkMods.ModsOptions(
            removeXposed = s.modXposed,
            removePopup = s.modPopup,
            stripLog = s.modLog,
            noScreenshot = s.modSecure,
            crashLog = s.modCrash,
            newPackage = if (s.modRename) s.newPackage.trim().takeIf { it.isNotEmpty() } else null,
        )
        if (!options.anyPatch && options.newPackage == null) {
            _state.update { it.copy(error = tr(R.string.b2_mods_nothing_selected)) }
            return
        }
        if (s.modRename) {
            ApkCloner.validatePackage(s.newPackage.trim())?.let { problem ->
                _state.update { it.copy(error = problem) }
                return
            }
            if (s.newPackage.trim() == s.packageName) {
                _state.update { it.copy(error = tr(R.string.apk_clone_same_package)) }
                return
            }
        }
        val plan = buildList {
            add(tr(R.string.dex_step_find))
            if (options.newPackage != null) {
                add(ApkCloner.STEP_RENAME)
                add(ApkCloner.STEP_REBASE)
            }
            add(tr(R.string.b2_mods_step_patch))
            add(DexTools.STEP_WRITE_APK)
            add(ApkSigning.STEP_SIGN)
            add(ApkSigning.STEP_VERIFY)
        }
        viewModelScope.launch {
            _state.update { it.copy(running = true, outputPath = null, error = null) }
            val target = File(path)
            val result = runBuild(
                tr(R.string.b2_mods_title),
                target.name,
                plan,
                publish = { run -> _state.update { it.copy(build = run) } },
                summary = { out: File -> tr(R.string.b2_mods_done, out.name) },
            ) { log ->
                val work = File(getApplication<Application>().cacheDir, "apkmods").apply { mkdirs() }
                    .let { File(it, "work-${System.nanoTime()}.apk") }
                try {
                    val counts = ApkMods.apply(target, work, options, log)
                    if (counts.renamed) log.info(tr(R.string.b2_mods_result_renamed))
                    log.info(tr(R.string.b2_mods_result_xposed, counts.xposedStubbed))
                    log.info(tr(R.string.b2_mods_result_popup, counts.popupsRemoved))
                    log.info(tr(R.string.b2_mods_result_log, counts.logCallsRemoved))
                    log.info(tr(R.string.b2_mods_result_secure, counts.activitiesSecured))
                    log.info(tr(R.string.b2_mods_result_crash, counts.crashLogInstalled))
                    if (counts.classesSkipped > 0) {
                        log.warn(tr(R.string.b2_obfus_result_skipped, counts.classesSkipped))
                    }
                    if (!counts.renamed && counts.xposedStubbed == 0 && counts.popupsRemoved == 0 &&
                        counts.logCallsRemoved == 0 && counts.activitiesSecured == 0 && counts.crashLogInstalled == 0
                    ) {
                        log.warn(tr(R.string.b2_mods_result_none))
                    }
                    val out = outputFile(target, "-patched")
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
