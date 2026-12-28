package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.StorageReport
import ir.solina.files.core.util.FileKind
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
    report: StorageReport<FileKind>? = null,
) {
    val total = report?.total ?: files.sumOf { it.size.coerceAtLeast(0L) }
    val sizes = files.associate { it.path to it.size }
    val large = report?.let { files.take(it.largeCount) } ?: files.takeWhile { it.size >= 100L * 1024 * 1024 }
    val categories = report?.categories ?: files.groupBy(FileKinds::of).map { (kind, items) ->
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
    val ends = ArrayList<Int>()
    var skipped = 0
    fun matches(item: FileItem) = filter.isBlank() || item.name.contains(filter, ignoreCase = true)
    fun include(item: FileItem, child: Boolean) {
        ensureActive()
        if (item.isSymlink || !item.path.startsWith('/') || (!showHidden && item.isHidden)) return
        if (item.isDirectory) {
            if (recursive) pending.addLast(item)
        } else if (!child || matches(item)) {
            files.add(item)
        }
    }
    visible.forEach { include(it, false) }
    val firstChild = files.size
    while (pending.isNotEmpty()) {
        ensureActive()
        val folder = pending.removeFirst()
        val dir = File(folder.path)
        if (!visited.add(dir.absolutePath)) continue
        var physicallyEmpty: Boolean? = null
        val children = try {
            if (FsUtil.isSymlink(dir)) null else {
                val native = if (BuildConfig.NATIVE_LISTING) NativeBridge.analysisListing(dir.absolutePath, showHidden, filter) else null
                physicallyEmpty = native?.physicallyEmpty
                native?.rows?.map { FileItem.fromNative(dir.absolutePath, it) } ?: LocalReads.kotlinList(dir)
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
        if ((physicallyEmpty ?: children.isEmpty()) && matches(folder)) empty.add(folder)
        children.forEach { include(it, true) }
        ends.add(files.size)
    }
    val folders = mutableListOf<FileItem>()
    val totals = if (BuildConfig.NATIVE_TOOLING && directories.isNotEmpty() &&
        directories.size.toLong() + files.size - firstChild >= 512) {
        ensureActive()
        StorageReport.subtreeSizes(directories, files, firstChild, ends)
    } else null
    if (totals != null) {
        for (i in directories.indices.reversed()) {
            ensureActive()
            if (totals[i] > 0) folders.add(directories[i].copy(size = totals[i]))
        }
    } else {
        val bytes = HashMap<String, Long>()
        for (i in firstChild until files.size) {
            ensureActive()
            val item = files[i]
            item.parentPath?.let { bytes[it] = (bytes[it] ?: 0L) + item.size.coerceAtLeast(0L) }
        }
        for (folder in directories.asReversed()) {
            ensureActive()
            val size = bytes[folder.path] ?: continue
            folder.parentPath?.let { bytes[it] = (bytes[it] ?: 0L) + size }
            if (size > 0) folders.add(folder.copy(size = size))
        }
    }
    val cutoff = now - 365L * 86_400_000L
    fun interrupted(item: FileItem) = downloads[item.path]
        ?: (!item.name.startsWith('.') && item.extension in partialExtensions)
    if (BuildConfig.NATIVE_TOOLING && files.size.toLong() + folders.size >= 512) {
        ensureActive()
        val report = StorageReport.analyze(files, folders, cutoff, FileKinds::of, ::interrupted)
        ensureActive()
        if (report != null) return@withContext AnalysisScope(
            report.files, skipped, report.folders, empty, report.old, report.partial, report
        )
    }
    files.sortByDescending { it.size }
    folders.sortByDescending { it.size }
    val old = files.filter { it.lastModified in 1L..cutoff }.sortedBy { it.lastModified }
    val partial = files.filter(::interrupted)
    AnalysisScope(files, skipped, folders, empty, old, partial)
}
