package ir.solina.files.feature.explorer

import ir.solina.files.core.fs.OpProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Session only. Never retain paths, server names or vault filenames. */
data class OperationSummary(val title: String, val completed: Int, val failed: Int, val skipped: Int, val time: Long)

class OperationLog {
    private val entries = MutableStateFlow<List<OperationSummary>>(emptyList())
    val history = entries.asStateFlow()

    fun record(title: String, result: OpProgress.Finished) {
        val summary = OperationSummary(title, result.okCount, result.failed.size, result.skipped.size, System.currentTimeMillis())
        entries.update { (listOf(summary) + it).take(30) }
    }

    fun clear() { entries.value = emptyList() }
}
