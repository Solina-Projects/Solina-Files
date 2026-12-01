package ir.solina.files.feature.native

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.native.ElfFile
import ir.solina.files.core.native.SoPatcher
import ir.solina.files.feature.build.runBuild
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class SoUiState(
    val fileName: String = "",
    val loading: Boolean = true,
    val error: String? = null,
    val libs: List<SoPatcher.NativeLib> = emptyList(),
    val selected: SoPatcher.NativeLib? = null,
    val elf: ElfFile.Info? = null,
    val elfError: String? = null,
    val stringQuery: String = "",
    val strings: List<ElfFile.FoundString> = emptyList(),
    val stringsTotal: Int = 0,
    val stringsTruncated: Boolean = false,
    val symbolQuery: String = "",
    val symbols: List<ElfFile.Symbol> = emptyList(),
    val patches: List<ElfFile.Patch> = emptyList(),
    val patchError: String? = null,
    val saving: Boolean = false,
    val apkNeedsSigning: Boolean = false,
    val build: BuildRun? = null,
    val message: String? = null,
)

class SoPatcherViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(SoUiState())
    val state: StateFlow<SoUiState> = _state.asStateFlow()

    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var path = ""
    private var loaded = false
    private var libBytes: ByteArray? = null
    private var allStrings: List<ElfFile.FoundString> = emptyList()
    private var listJob: Job? = null

    fun load(path: String) {
        if (loaded && this.path == path) return
        this.path = path
        loaded = true
        _state.value = SoUiState(fileName = File(path).name)
        viewModelScope.launch {
            val result = runCatching { withContext(io) { SoPatcher.listLibraries(File(path)) } }
            result.onSuccess { libs ->
                _state.update { it.copy(loading = false, libs = libs) }
                if (libs.size == 1) selectLib(libs[0])
            }.onFailure { e ->
                _state.update { it.copy(loading = false, error = e.message ?: tr(R.string.b1_so_cant_list)) }
            }
        }
    }

    fun selectLib(lib: SoPatcher.NativeLib) {
        _state.update {
            it.copy(selected = lib, elf = null, elfError = null, strings = emptyList(), stringsTotal = 0, symbols = emptyList(), stringQuery = "", symbolQuery = "")
        }
        viewModelScope.launch {
            val result = runCatching {
                withContext(io) {
                    val dir = File(getApplication<Application>().cacheDir, "so")
                    val file = SoPatcher.extract(File(path), lib.entry, dir)
                    val bytes = file.readBytes()
                    libBytes = bytes
                    ElfFile.parse(bytes) to ElfFile.findStrings(bytes)
                }
            }
            result.onSuccess { (info, strings) ->
                allStrings = strings
                _state.update {
                    it.copy(
                        elf = info,
                        stringsTotal = strings.size,
                        stringsTruncated = strings.size >= 5000,
                        strings = strings.take(200),
                        symbols = info.symbols,
                    )
                }
            }.onFailure { e ->
                _state.update { it.copy(elfError = e.message ?: tr(R.string.b1_so_not_elf, lib.name)) }
            }
        }
    }

    fun setStringQuery(query: String) {
        _state.update { it.copy(stringQuery = query) }
        refreshStrings()
    }

    fun setSymbolQuery(query: String) {
        _state.update { it.copy(symbolQuery = query) }
        refreshSymbols()
    }

    private fun refreshStrings() {
        val s = _state.value
        listJob?.cancel()
        listJob = viewModelScope.launch {
            val q = s.stringQuery.trim()
            val filtered = if (q.isEmpty()) allStrings else allStrings.filter { it.value.contains(q, ignoreCase = true) }
            _state.update { it.copy(strings = filtered.take(200), stringsTotal = filtered.size, stringsTruncated = filtered.size > 200) }
        }
    }

    private fun refreshSymbols() {
        val s = _state.value
        val q = s.symbolQuery.trim()
        val elf = s.elf ?: return
        val filtered = if (q.isEmpty()) elf.symbols else elf.symbols.filter { it.name.contains(q, ignoreCase = true) }
        _state.update { it.copy(symbols = filtered.take(200)) }
    }

    /** Queue a string replacement (new text must fit inside the old one). */
    fun addStringPatch(found: ElfFile.FoundString, newValue: String) {
        val bytes = libBytes ?: return
        val result = runCatching { ElfFile.stringPatch(bytes, found.offset, found.value, newValue) }
        result.onSuccess { patch ->
            _state.update { it.copy(patches = it.patches + patch, patchError = null, message = tr(R.string.b1_so_patch_queued)) }
        }.onFailure { e ->
            _state.update { it.copy(patchError = e.message) }
        }
    }

    /** Queue a raw hex patch at [offsetHex] (hex, e.g. "1A2B" or "0x1A2B"). */
    fun addHexPatch(offsetHex: String, hexBytes: String) {
        val offset = runCatching { offsetHex.trim().removePrefix("0x").removePrefix("0X").toLong(16) }.getOrNull()
        val bytes = ElfFile.parseHex(hexBytes)
        when {
            offset == null -> _state.update { it.copy(patchError = tr(R.string.b1_so_bad_offset)) }
            bytes == null -> _state.update { it.copy(patchError = tr(R.string.b1_so_bad_hex)) }
            else -> _state.update { it.copy(patches = it.patches + ElfFile.Patch(offset, bytes), patchError = null, message = tr(R.string.b1_so_patch_queued)) }
        }
    }

    fun removePatch(patch: ElfFile.Patch) {
        _state.update { it.copy(patches = it.patches - patch) }
    }

    fun save(onSaved: () -> Unit = {}) {
        val s = _state.value
        val lib = s.selected ?: return
        if (s.saving || s.patches.isEmpty()) return
        _state.update { it.copy(saving = true) }
        val target = File(path)
        val plan = listOf(
            tr(R.string.b1_so_step_extract, lib.name),
            tr(R.string.b1_so_step_patch),
            tr(R.string.dex_step_write_apk),
        )
        viewModelScope.launch {
            val result = runBuild(
                tr(R.string.b1_so_saving),
                target.name,
                plan,
                publish = { run -> _state.update { it.copy(build = run) } },
                summary = { _: Unit -> tr(R.string.b1_so_saved, lib.name, target.name) },
            ) { log ->
                withContext(io) {
                    SoPatcher.patch(target, lib.entry, s.patches, File(getApplication<Application>().cacheDir, "so"), log)
                }
            }
            result.onSuccess {
                _state.update { it.copy(saving = false, patches = emptyList(), apkNeedsSigning = true) }
                onSaved()
            }.onFailure {
                _state.update { it.copy(saving = false) }
            }
        }
    }

    fun acknowledgeSigning() = _state.update { it.copy(apkNeedsSigning = false) }

    fun closeBuild() = _state.update { it.copy(build = null) }

    fun consumeMessage() = _state.update { it.copy(message = null, patchError = null) }

    val apkPath: String get() = path
}
