// Batch C, gap 16 — ARM64 disassembler screen.
// Opens an APK (picks one of its .so files) or a plain .so / raw file,
// parses the ELF with ElfFile, and disassembles the .text section with
// Arm64Disassembler. Function symbols label the listing.
package ir.solina.files.feature.native

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.native.Arm64Disassembler
import ir.solina.files.core.native.ElfFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile

data class DisState(
    val fileName: String = "",
    val loading: Boolean = true,
    val error: String? = null,
    val libs: List<String> = emptyList(),
    val selectedLib: String? = null,
    val arch: String = "",
    val sectionName: String = "",
    val rawMode: Boolean = false,
    val instructions: List<Arm64Disassembler.Insn> = emptyList(),
    val visibleCount: Int = 1000,
    val query: String = "",
    val extractedPath: String? = null,
) {
    val unknownCount: Int get() = instructions.count { !it.known }
}

class DisassemblerViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(DisState())
    val state: StateFlow<DisState> = _state.asStateFlow()

    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var path = ""
    private var lib: String? = null
    private var loaded = false

    fun load(path: String, lib: String?) {
        if (loaded && this.path == path && this.lib == lib) return
        this.path = path
        this.lib = lib
        loaded = true
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val result = runCatching { withContext(io) { loadInternal(File(path), lib) } }
            result.onSuccess { _state.value = it }
            result.onFailure { e ->
                _state.update { it.copy(loading = false, error = e.message ?: tr(R.string.c2_dis_not_arm64)) }
            }
        }
    }

    fun selectLib(entry: String) {
        loaded = false
        load(path, entry)
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
    }

    fun showMore() {
        _state.update { it.copy(visibleCount = it.visibleCount + 1000) }
    }

    private fun loadInternal(file: File, lib: String?): DisState {
        val name = file.name
        if (isApk(name)) return loadApk(file, lib)
        val bytes = file.readBytes()
        return disassembleBytes(bytes, name, file.absolutePath)
    }

    private fun isApk(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".xapk")
    }

    private fun loadApk(file: File, lib: String?): DisState {
        val entries = ZipFile(file).use { zip ->
            java.util.Collections.list(zip.entries()).map { it.name }.filter { it.endsWith(".so") }
        }
        if (entries.isEmpty()) {
            return DisState(fileName = file.name, loading = false, error = tr(R.string.c2_dis_no_libs))
        }
        val entry = lib ?: entries.firstOrNull { "/arm64-v8a/" in it } ?: entries.first()
        if (lib == null && entries.size > 1 && entries.none { "/arm64-v8a/" in it }) {
            return DisState(fileName = file.name, loading = false, libs = entries)
        }
        val bytes = ZipFile(file).use { zip ->
            val zipEntry = zip.getEntry(entry) ?: return@use ByteArray(0)
            zip.getInputStream(zipEntry).readBytes()
        }
        val dir = File(getApplication<Application>().cacheDir, "so-dis").apply { mkdirs() }
        val out = File(dir, entry.substringAfterLast('/'))
        out.writeBytes(bytes)
        return disassembleBytes(bytes, entry.substringAfterLast('/'), out.absolutePath)
            .copy(libs = entries, selectedLib = entry)
    }

    private fun disassembleBytes(bytes: ByteArray, name: String, extractedPath: String?): DisState {
        if (!ElfFile.isElf(bytes)) {
            val insns = Arm64Disassembler.disassemble(bytes, baseAddress = 0L)
            return DisState(
                fileName = name, loading = false, rawMode = true,
                sectionName = tr(R.string.c2_dis_raw), instructions = insns,
                extractedPath = extractedPath,
            )
        }
        val elf = ElfFile.parse(bytes)
        if (elf.machine != 0xB7) {
            return DisState(fileName = name, loading = false, error = tr(R.string.c2_dis_not_arm64))
        }
        val arch = elf.machineName + if (elf.is64Bit) " · 64-bit" else " · 32-bit"
        val symbols = HashMap<Long, String>()
        for (sym in elf.symbols) {
            if (sym.type == 2 && sym.value != 0L && sym.name.isNotEmpty()) {
                symbols.putIfAbsent(sym.value, sym.name)
            }
        }
        val text = elf.sections.firstOrNull { it.name == ".text" }
            ?: elf.sections.firstOrNull { it.name.startsWith(".text") }
        if (text == null) {
            val insns = Arm64Disassembler.disassemble(bytes, baseAddress = 0L, symbols = symbols)
            return DisState(
                fileName = name, loading = false, rawMode = true, arch = arch,
                sectionName = tr(R.string.c2_dis_no_text), instructions = insns,
                extractedPath = extractedPath,
            )
        }
        val base = if (text.address != 0L) text.address else text.offset
        val insns = Arm64Disassembler.disassemble(
            bytes, baseAddress = base, startOffset = text.offset.toInt(), symbols = symbols,
        )
        return DisState(
            fileName = name, loading = false, arch = arch,
            sectionName = text.name, instructions = insns,
            extractedPath = extractedPath,
        )
    }
}
