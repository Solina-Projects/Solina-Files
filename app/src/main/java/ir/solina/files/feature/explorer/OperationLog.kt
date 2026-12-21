package ir.solina.files.feature.explorer

import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.fs.CopyStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Session only. Never retain paths, server names or vault filenames. */
data class OperationSummary(val title: String, val completed: Int, val failed: Int, val skipped: Int, val time: Long,
    val files: List<Pair<String, CopyStatus>> = emptyList(),
    val renameFailures: List<String> = emptyList(),
)

class OperationLog {
    private val entries = MutableStateFlow<List<OperationSummary>>(emptyList())
    val history = entries.asStateFlow()

    fun record(title: String, result: OpProgress.Finished) {
        val summary = OperationSummary(title, result.okCount, result.failed.size, result.skipped.size, System.currentTimeMillis(),
            result.copies.map { it.destination.substringAfterLast('/') to it.status }, result.renameFailures)
        entries.update { old ->
            // Keep individual basenames only for the latest local copy.
            val previous = if (summary.files.isEmpty()) old else old.map {
                if (it.files.isEmpty()) it else it.copy(files = emptyList())
            }
            (listOf(summary) + previous).take(30)
        }
    }

    fun clear() { entries.value = emptyList() }
}
