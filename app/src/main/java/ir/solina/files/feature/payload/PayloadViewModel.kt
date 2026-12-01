package ir.solina.files.feature.payload

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.archive.PayloadBin
import ir.solina.files.core.archive.PayloadPartition
import ir.solina.files.core.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class PayloadUiState(
    val path: String = "",
    val loading: Boolean = true,
    val partitions: List<PayloadPartition> = emptyList(),
    val blockSize: Long = 0,
    val error: String? = null,
    val extracting: String? = null,
    val message: String? = null,
) {
    val name: String get() = File(path).name
    val fullPartitions: List<PayloadPartition> get() = partitions.filter { it.fullExtractable }
}

/** Batch B1: list the partitions of an OTA payload.bin and extract the full ones. */
class PayloadViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(PayloadUiState())
    val state: StateFlow<PayloadUiState> = _state.asStateFlow()

    private var started = false

    fun start(path: String) {
        if (started) return
        started = true
        _state.update { it.copy(path = path, loading = true) }
        viewModelScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { PayloadBin.parse(File(path)) } }
            result.onSuccess { manifest ->
                _state.update { it.copy(loading = false, partitions = manifest.partitions, blockSize = manifest.blockSize) }
            }.onFailure { e ->
                _state.update { it.copy(loading = false, error = e.message ?: tr(R.string.b1_payload_not_payload)) }
            }
        }
    }

    fun extract(partition: PayloadPartition) {
        if (_state.value.extracting != null) return
        viewModelScope.launch {
            _state.update { it.copy(extracting = partition.name, message = null) }
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    PayloadBin.extract(File(_state.value.path), partition, destDir())
                }
            }
            result.onSuccess { out ->
                _state.update { it.copy(extracting = null, message = tr(R.string.b1_payload_extracted_to, out.absolutePath)) }
            }.onFailure { e ->
                _state.update { it.copy(extracting = null, message = tr(R.string.b1_payload_extract_failed, e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    fun extractAllFull() {
        if (_state.value.extracting != null) return
        viewModelScope.launch {
            val todo = _state.value.fullPartitions
            var lastOut: File? = null
            for (partition in todo) {
                _state.update { it.copy(extracting = partition.name, message = null) }
                val result = runCatching {
                    withContext(Dispatchers.IO) { PayloadBin.extract(File(_state.value.path), partition, destDir()) }
                }
                result.onSuccess { out -> lastOut = out }
                    .onFailure { e ->
                        _state.update { it.copy(extracting = null, message = tr(R.string.b1_payload_extract_failed, e.message ?: e.javaClass.simpleName)) }
                        return@launch
                    }
            }
            _state.update {
                it.copy(
                    extracting = null,
                    message = lastOut?.let { out -> tr(R.string.b1_payload_extracted_to, out.parent ?: out.absolutePath) },
                )
            }
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    private fun destDir(): File {
        val file = File(_state.value.path)
        val base = file.nameWithoutExtension.ifEmpty { "payload" }
        return File(file.parentFile, "${base}_unpacked")
    }
}
