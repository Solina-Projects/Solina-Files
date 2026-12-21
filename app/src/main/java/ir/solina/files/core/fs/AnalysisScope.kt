package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.util.FileKinds
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class AnalysisScope(
    val files: List<FileItem>,
    val skippedFolders: Int,
    val folders: List<FileItem>,
    val empty: List<FileItem>,
    val old: List<FileItem>,
    val partial: List<FileItem>,
) {
    val total = files.sumOf { it.size.coerceAtLeast(0L) }
    val sizes = files.associate { it.path to it.size }
    val large = files.takeWhile { it.size >= 100L * 1024 * 1024 }
    val categories = files.groupBy(FileKinds::of).map { (kind, items) ->
        Triple(kind, items, items.sumOf { it.size.coerceAtLeast(0L) })
    }.sortedByDescending { it.third }
}

private val partialExtensions = setOf("part", "crdownload", "partial", "opdownload", "aria2", "download")

/** Only descend from visible directories. Never re-list the parent or follow directory links. */
internal suspend fun analysisScope(
    visible: List<FileItem>,
    recursive: Boolean,
    showHidden: Boolean,
    filter: String,
    downloads: Map<String, Boolean> = emptyMap(), // true = known interrupted, false = active or completed
    now: Long = System.currentTimeMillis(),
) = withContext(Dispatchers.IO) {
    val files = ArrayList<FileItem>()
    val pending = ArrayDeque<FileItem>()
    val visited = HashSet<String>()
    val empty = mutableListOf<FileItem>()
    val directories = mutableListOf<FileItem>()
    val bytes = HashMap<String, Long>()
    var skipped = 0
    fun matches(item: FileItem) = filter.isBlank() || item.name.contains(filter, ignoreCase = true)
    fun include(item: FileItem, child: Boolean) {
        ensureActive()
        if (item.isSymlink || !item.path.startsWith('/') || (!showHidden && item.isHidden)) return
        if (item.isDirectory) {
            if (recursive) pending.addLast(item)
        } else if (!child || matches(item)) {
            files.add(item)
            if (child) item.parentPath?.let { bytes[it] = (bytes[it] ?: 0L) + item.size.coerceAtLeast(0L) }
        }
    }
    visible.forEach { include(it, false) }
    while (pending.isNotEmpty()) {
        ensureActive()
        val folder = pending.removeFirst()
        val dir = File(folder.path)
        if (!visited.add(dir.absolutePath)) continue
        val children = try {
            if (FsUtil.isSymlink(dir)) null else {
                val native = if (BuildConfig.NATIVE_LISTING) NativeBridge.analysisDirectory(dir.absolutePath) else null
                native?.map { FileItem.fromNative(dir.absolutePath, it) } ?: LocalReads.kotlinList(dir)
            }
        } catch (_: SecurityException) {
            null
        }
        if (children == null) {
            skipped++
            continue
        }
        directories.add(folder)
        // Inspect raw entries before applying hidden, symlink or name filters.
        if (children.isEmpty() && matches(folder)) empty.add(folder)
        children.forEach { include(it, true) }
    }
    // Children were visited after their parents. Sum each subtree once.
    val folders = mutableListOf<FileItem>()
    for (folder in directories.asReversed()) {
        ensureActive()
        val size = bytes[folder.path] ?: continue
        folder.parentPath?.let { bytes[it] = (bytes[it] ?: 0L) + size }
        if (size > 0) folders.add(folder.copy(size = size))
    }
    files.sortByDescending { it.size }
    folders.sortByDescending { it.size }
    val cutoff = now - 365L * 86_400_000L
    val old = files.filter { it.lastModified in 1L..cutoff }.sortedBy { it.lastModified }
    val partial = files.filter {
        downloads[it.path] ?: (!it.name.startsWith('.') && it.extension in partialExtensions)
    }
    AnalysisScope(files, skipped, folders, empty, old, partial)
}
