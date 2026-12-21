package ir.solina.files.core.compare

import ir.solina.files.core.fs.DropRules
import ir.solina.files.core.fs.DropVerdict
import ir.solina.files.core.model.FileItem
import java.io.File

internal enum class PanelStatus {
    SOURCE_ONLY, TARGET_ONLY, SAME, DIFFERENT, SOURCE_NEWER, TARGET_NEWER, PENDING, UNREADABLE
}

internal data class PanelRow(val source: FileItem?, val target: FileItem?, val status: PanelStatus) {
    val name get() = (source ?: requireNotNull(target)).name
    val selectable get() = source != null && status != PanelStatus.PENDING && status != PanelStatus.UNREADABLE
    val transferable get() = selectable && status != PanelStatus.SAME
}

/** Reduce recursive Rust results to the top-level units the explorer can transfer. */
internal object PanelComparison {
    fun rows(
        source: List<FileItem>, target: List<FileItem>, showHidden: Boolean,
        results: List<ArchiveEntryDiff>?,
    ): List<PanelRow> {
        val left = source.associateBy { it.name }
        val right = target.associateBy { it.name }
        val changes = HashMap<String, EntryDiff>()
        var failed = false
        for (row in results.orEmpty()) {
            if (row.path == ".") failed = true
            val top = row.path.substringBefore('/')
            if (changes[top] != EntryDiff.UNREADABLE && (row.diff != EntryDiff.SAME || top !in changes)) {
                changes[top] = row.diff
            }
        }
        return (left.keys + right.keys).sorted().mapNotNull { name ->
            val a = left[name]
            val b = right[name]
            if (!showHidden && (a?.isHidden == true || b?.isHidden == true)) return@mapNotNull null
            val diff = changes[name]
            val status = when {
                failed || diff == EntryDiff.UNREADABLE || a?.isSymlink == true || b?.isSymlink == true ||
                    a?.canRead == false || b?.canRead == false -> PanelStatus.UNREADABLE
                results == null -> PanelStatus.PENDING
                a == null -> if (diff == EntryDiff.ADDED) PanelStatus.TARGET_ONLY else PanelStatus.UNREADABLE
                b == null -> if (diff == EntryDiff.REMOVED) PanelStatus.SOURCE_ONLY else PanelStatus.UNREADABLE
                a.isDirectory && b.isDirectory ->
                    if (diff == null || diff == EntryDiff.SAME) PanelStatus.SAME else PanelStatus.DIFFERENT
                diff == EntryDiff.SAME -> PanelStatus.SAME
                diff != EntryDiff.CHANGED -> PanelStatus.UNREADABLE
                a.isDirectory || b.isDirectory -> PanelStatus.DIFFERENT
                a.lastModified <= 0 || b.lastModified <= 0 -> PanelStatus.DIFFERENT
                a.lastModified > b.lastModified -> PanelStatus.SOURCE_NEWER
                a.lastModified < b.lastModified -> PanelStatus.TARGET_NEWER
                else -> PanelStatus.DIFFERENT
            }
            PanelRow(a, b, status)
        }
    }

    // Check aliases as well as literal paths. Called on IO before preview and confirmation.
    fun valid(source: String, target: String, rows: List<PanelRow>): Boolean {
        if (rows.isEmpty() || rows.any { !it.transferable }) return false
        val from = File(source).canonicalFile
        val to = File(target).canonicalFile
        if (!from.isDirectory || !to.isDirectory || from == to) return false
        return rows.all { row ->
            val item = requireNotNull(row.source)
            val file = File(item.path)
            val dst = File(to, row.name)
            file.canonicalFile == File(from, row.name) &&
                DropRules.verdict(listOf(file.canonicalPath), to.path) == DropVerdict.MOVE &&
                dst.canonicalFile == dst && !from.path.startsWith(dst.path + "/") && from != dst &&
                matches(file, item) && matches(dst, row.target)
        }
    }

    private fun matches(file: File, item: FileItem?): Boolean =
        if (item == null) !file.exists() && !ir.solina.files.core.fs.FsUtil.isSymlink(file)
        else file.canRead() && file.isDirectory == item.isDirectory &&
            (item.isDirectory || (file.isFile && file.length() == item.size && file.lastModified() == item.lastModified))
}
