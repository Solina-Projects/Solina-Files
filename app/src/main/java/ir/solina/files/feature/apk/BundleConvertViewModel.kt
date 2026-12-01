package ir.solina.files.feature.apk

import android.app.Application
import android.content.res.Resources
import android.os.Build
import android.os.Environment
import androidx.core.os.ConfigurationCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.apk.BaseInfo
import ir.solina.files.core.apk.BundleConverter
import ir.solina.files.core.apk.BundleInfo
import ir.solina.files.core.apk.DeviceConfig
import ir.solina.files.core.apk.InstalledApp
import ir.solina.files.core.apk.InstalledApps
import ir.solina.files.core.apk.SplitBundles
import ir.solina.files.core.apk.SplitKind
import ir.solina.files.core.apk.install.ApkInstaller
import ir.solina.files.core.apk.install.ApkSource
import ir.solina.files.core.apk.install.InstallFailure
import ir.solina.files.core.apk.install.InstallResult
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.root.RootManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile

data class BundleConvertState(
    val path: String = "",
    val loading: Boolean = true,
    val info: BundleInfo? = null,
    val baseInfo: BaseInfo? = null,
    val installed: InstalledApp? = null,
    val selected: Set<String> = emptySet(),
    val install: InstallPhase = InstallPhase.Idle,
    val busy: Boolean = false,
    val error: String? = null,
    val message: String? = null,
    val extractedSingle: File? = null,
    val extractedDir: File? = null,
    val extractedCount: Int = 0,
    val obbCopied: Int = 0,
) {
    val fileName: String get() = File(path).name
    val packageName: String? get() = baseInfo?.packageName ?: info?.packageName
    val selectedSize: Long get() = info?.bundle?.apks?.filter { it.entry in selected }?.sumOf { it.size.coerceAtLeast(0) } ?: 0
}

class BundleConvertViewModel(app: Application) : AndroidViewModel(app) {

    private val installer = ApkInstaller(app)
    private val _state = MutableStateFlow(BundleConvertState())
    val state: StateFlow<BundleConvertState> = _state.asStateFlow()

    fun load(path: String) {
        if (_state.value.path == path && !_state.value.loading) return
        _state.value = BundleConvertState(path = path)
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val file = File(path)
                    val info = BundleConverter.inspect(file)
                    val pkg = info.packageName
                    val installed = pkg?.let { InstalledApps(getApplication<Application>().packageManager).find(it) }
                    Triple(info, info.baseInfo, installed)
                }
            }
            result.onSuccess { (info, baseInfo, installed) ->
                val selected = SplitBundles.select(info.bundle, deviceConfig()).mapTo(HashSet()) { it.entry }
                _state.update {
                    it.copy(
                        loading = false,
                        info = info,
                        baseInfo = baseInfo,
                        installed = installed,
                        selected = selected,
                        error = when {
                            info.bundle.apks.isEmpty() -> tr(R.string.b2_convert_no_apk)
                            info.bundle.base == null -> tr(R.string.b2_convert_no_base)
                            else -> null
                        },
                    )
                }
            }.onFailure { e ->
                _state.update { it.copy(loading = false, error = e.message ?: tr(R.string.b2_convert_cant_read)) }
            }
        }
    }

    fun toggle(entry: String) {
        val bundle = _state.value.info?.bundle ?: return
        if (bundle.apks.firstOrNull { it.entry == entry }?.kind == SplitKind.Base) return
        _state.update { it.copy(selected = if (entry in it.selected) it.selected - entry else it.selected + entry) }
    }

    fun install(policy: InstallPolicy, allowDowngrade: Boolean = false) {
        val s = _state.value
        val info = s.info ?: return
        if (s.install is InstallPhase.Installing || s.busy) return
        val file = File(s.path)
        val parts = info.bundle.apks.filter { it.entry in s.selected }
            .sortedBy { if (it.kind == SplitKind.Base) 0 else 1 }
            .map { ApkSource.BundleEntry(file, it.entry, it.size) }
        if (parts.isEmpty()) return
        viewModelScope.launch {
            val viaRoot = policy.rootMode && policy.installWithRoot && RootManager.request()
            _state.update { it.copy(install = InstallPhase.Installing(viaRoot)) }
            val result = try {
                if (viaRoot) installer.installWithRoot(parts, s.packageName, allowDowngrade)
                else installer.installWithSystem(parts, s.packageName)
            } catch (e: Exception) {
                InstallResult.Failure(InstallFailure.OTHER, e.message ?: e.javaClass.simpleName)
            }
            val obbs = if (result is InstallResult.Success) withContext(Dispatchers.IO) { copyObbs(file, info) } else 0
            val installed = s.packageName?.let { pkg ->
                withContext(Dispatchers.IO) { InstalledApps(getApplication<Application>().packageManager).find(pkg) }
            }
            _state.update { it.copy(install = InstallPhase.Done(result, viaRoot), obbCopied = obbs, installed = installed) }
        }
    }

    fun resetInstall() = _state.update { it.copy(install = InstallPhase.Idle) }

    fun extractSingle() {
        val s = _state.value
        val info = s.info ?: return
        if (s.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    BundleConverter.extractSingleApk(File(s.path), info, File(s.path).parentFile ?: File("/"))
                }
            }
            result.onSuccess { out ->
                _state.update { it.copy(busy = false, extractedSingle = out, message = tr(R.string.b2_convert_extracted, out.absolutePath)) }
            }.onFailure { e ->
                _state.update { it.copy(busy = false, message = e.message ?: tr(R.string.b2_convert_cant_read)) }
            }
        }
    }

    fun extractAll() {
        val s = _state.value
        val info = s.info ?: return
        if (s.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    BundleConverter.extractAll(File(s.path), info, File(s.path).parentFile ?: File("/"))
                }
            }
            result.onSuccess { outs ->
                _state.update {
                    it.copy(
                        busy = false,
                        extractedDir = outs.firstOrNull()?.parentFile,
                        extractedCount = outs.size,
                        message = tr(R.string.b2_convert_extracted_all, outs.size, outs.firstOrNull()?.parentFile?.absolutePath ?: ""),
                    )
                }
            }.onFailure { e ->
                _state.update { it.copy(busy = false, message = e.message ?: tr(R.string.b2_convert_cant_read)) }
            }
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    private fun copyObbs(bundle: File, info: BundleInfo): Int {
        if (info.bundle.obbEntries.isEmpty()) return 0
        val storage = Environment.getExternalStorageDirectory().absolutePath
        var copied = 0
        ZipFile(bundle).use { zip ->
            for (name in info.bundle.obbEntries) {
                val target = SplitBundles.obbTarget(storage, name) ?: continue
                val entry = zip.getEntry(name) ?: continue
                runCatching {
                    val out = File(target)
                    out.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
                    copied++
                }
            }
        }
        return copied
    }

    private fun deviceConfig(): DeviceConfig {
        val config = Resources.getSystem().configuration
        val locales = ConfigurationCompat.getLocales(config)
        val languages = (0 until locales.size()).mapNotNull { locales[it]?.language }
        return DeviceConfig(
            abis = Build.SUPPORTED_ABIS.toList(),
            densityDpi = Resources.getSystem().displayMetrics.densityDpi,
            languages = languages,
        )
    }
}
