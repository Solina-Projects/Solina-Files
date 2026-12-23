package ir.solina.files.feature.partition

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.sys.BootImage
import ir.solina.files.core.sys.BootImageException
import ir.solina.files.core.sys.BootImageInfo
import ir.solina.files.core.sys.PartitionInfo
import ir.solina.files.core.sys.PartitionTools
import ir.solina.files.core.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class PartitionUiState(
    val loading: Boolean = true,
    val partitions: List<PartitionInfo> = emptyList(),
    val rootAvailable: Boolean? = null,
    val bootPath: String = "",
    val bootInfo: BootImageInfo? = null,
    val message: String? = null,
    val busy: Boolean = false,
)

class PartitionViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(PartitionUiState())
    val state: StateFlow<PartitionUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            val parts = withContext(Dispatchers.IO) { PartitionTools.list() }
            val root = withContext(Dispatchers.IO) { PartitionTools.hasRoot() }
            val boot = withContext(Dispatchers.IO) { PartitionTools.defaultBootDevice() }
            _state.update {
                it.copy(
                    loading = false,
                    partitions = parts,
                    rootAvailable = root,
                    bootPath = if (it.bootPath.isBlank()) boot.orEmpty() else it.bootPath,
                )
            }
        }
    }

    fun setBootPath(path: String) = _state.update { it.copy(bootPath = path, bootInfo = null) }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    fun sizeText(size: Long): String =
        if (size < 0) tr(R.string.d_sys_part_unknown_size) else Formatters.size(size)

    fun dump(partition: PartitionInfo, dest: File) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val result = withContext(Dispatchers.IO) { PartitionTools.dump(partition, dest) }
            _state.update {
                it.copy(
                    busy = false,
                    message = if (result.ok) tr(R.string.d_sys_part_dumped, dest.path)
                    else tr(R.string.d_sys_part_dump_failed, partError(result.note)),
                )
            }
        }
    }

    fun flash(partition: PartitionInfo, imageFile: File) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val result = withContext(Dispatchers.IO) { PartitionTools.flash(imageFile, partition) }
            _state.update {
                it.copy(
                    busy = false,
                    message = if (result.ok) tr(R.string.d_sys_part_flashed, partition.name)
                    else tr(R.string.d_sys_part_flash_failed, partError(result.note)),
                )
            }
        }
    }

    fun parseBoot() {
        val path = _state.value.bootPath.trim()
        if (path.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val parsed = withContext(Dispatchers.IO) {
                runCatching { BootImage.parse(resolveBootFile(path)) }
            }
            _state.update {
                it.copy(
                    busy = false,
                    bootInfo = parsed.getOrNull(),
                    message = parsed.exceptionOrNull()?.let { e ->
                        tr(R.string.d_sys_part_boot_failed, bootError(e as? Exception ?: Exception(e.message)))
                    },
                )
            }
        }
    }

    fun unpackBoot() {
        val path = _state.value.bootPath.trim()
        if (path.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val dir = withContext(Dispatchers.IO) {
                runCatching {
                    val file = resolveBootFile(path)
                    val out = File(
                        android.os.Environment.getExternalStorageDirectory(),
                        "Solina/BootImage/" + File(path).nameWithoutExtension.ifBlank { "boot" },
                    )
                    BootImage.unpack(file, out)
                    out
                }
            }
            _state.update {
                it.copy(
                    busy = false,
                    message = dir.getOrNull()?.let { d -> tr(R.string.d_sys_part_unpacked, d.path) }
                        ?: dir.exceptionOrNull()?.let { e ->
                            tr(R.string.d_sys_part_boot_failed, bootError(e as? Exception ?: Exception(e.message)))
                        },
                )
            }
        }
    }

    fun repackBoot() {
        val path = _state.value.bootPath.trim()
        if (path.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val out = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(
                        android.os.Environment.getExternalStorageDirectory(),
                        "Solina/BootImage/" + File(path).nameWithoutExtension.ifBlank { "boot" },
                    )
                    val target = File(dir, "boot-new.img")
                    BootImage.repack(dir, target)
                    target
                }
            }
            _state.update {
                it.copy(
                    busy = false,
                    message = out.getOrNull()?.let { f -> tr(R.string.d_sys_part_repacked, f.path) }
                        ?: out.exceptionOrNull()?.let { e ->
                            tr(R.string.d_sys_part_boot_failed, bootError(e as? Exception ?: Exception(e.message)))
                        },
                )
            }
        }
    }

    // A block device cannot be read by the app directly; dump it to a
    // cache file with root first, then parse the copy.
    private suspend fun resolveBootFile(path: String): File {
        val file = File(path)
        if (file.exists() && file.canRead() && file.length() > 0) return file
        val cache = File(getApplication<Application>().cacheDir, "boot-read.img")
        val part = _state.value.partitions.firstOrNull { it.blockDevice == path }
            ?: PartitionInfo(File(path).name, path, -1, true)
        val result = PartitionTools.dump(part, cache)
        if (!result.ok) throw BootImageException(result.note ?: "dd-failed")
        return cache
    }

    fun partError(note: String?): String = when (note) {
        "root" -> tr(R.string.d_sys_part_err_root)
        "too-large" -> tr(R.string.d_sys_part_err_too_large)
        "size-mismatch" -> tr(R.string.d_sys_part_err_size_mismatch)
        "no-file" -> tr(R.string.d_sys_part_err_no_file)
        else -> note ?: ""
    }

    fun bootError(e: Exception): String = when ((e as? BootImageException)?.message) {
        "root" -> tr(R.string.d_sys_part_err_root)
        "dd-failed" -> tr(R.string.d_sys_part_err_no_file)
        "no-file" -> tr(R.string.d_sys_part_err_no_file)
        "bad-magic" -> tr(R.string.d_sys_part_err_bad_magic)
        "too-small" -> tr(R.string.d_sys_part_err_too_small)
        "bad-header-size" -> tr(R.string.d_sys_part_err_bad_header)
        "bad-page-size" -> tr(R.string.d_sys_part_err_bad_page)
        "no-header" -> tr(R.string.d_sys_part_err_no_header)
        "output-exists" -> tr(R.string.d_sys_part_err_output_exists)
        "missing-part", "truncated", "bad-layout", "repack-failed" -> tr(R.string.d_sys_part_err_invalid_component)
        "no-kernel" -> tr(R.string.d_sys_part_err_no_kernel)
        else -> e.message ?: ""
    }
}
