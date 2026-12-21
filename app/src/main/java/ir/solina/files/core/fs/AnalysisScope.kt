package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.model.FileItem
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class AnalysisScope(val files: List<FileItem>, val skippedFolders: Int) {
    val total = files.sumOf { it.size.coerceAtLeast(0L) }
    val sizes = files.associate { it.path to it.size }
}

/** Only descend from visible directories. Never re-list the parent or follow directory links. */
internal suspend fun analysisScope(
    visible: List<FileItem>,
    recursive: Boolean,
    showHidden: Boolean,
    filter: String,
) = withContext(Dispatchers.IO) {
    val files = ArrayList<FileItem>()
    val pending = ArrayDeque<File>()
    val visited = HashSet<String>()
    var skipped = 0
    fun include(item: FileItem, child: Boolean) {
        ensureActive()
        if (item.isSymlink || !item.path.startsWith('/') || (!showHidden && item.isHidden)) return
        if (item.isDirectory) {
            if (recursive) pending.addLast(File(item.path))
        } else if (!child || filter.isBlank() || item.name.contains(filter, ignoreCase = true)) {
            files.add(item)
        }
    }
    visible.forEach { include(it, false) }
    while (pending.isNotEmpty()) {
        ensureActive()
        val dir = pending.removeFirst()
        if (!visited.add(dir.absolutePath)) continue
        val children = try {
            if (FsUtil.isSymlink(dir)) null else LocalReads.list(dir, BuildConfig.NATIVE_LISTING)
        } catch (_: SecurityException) {
            null
        }
        if (children == null) skipped++ else children.forEach { include(it, true) }
    }
    files.sortByDescending { it.size }
    AnalysisScope(files, skipped)
}
