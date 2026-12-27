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
        if (ir.solina.files.BuildConfig.NATIVE_COMPARE)
            nativeRows(source,target,showHidden,results)?.let { return it }
        return jvmRows(source,target,showHidden,results)
    }

    internal fun nativeRows(source: List<FileItem>, target: List<FileItem>, showHidden: Boolean,
        results: List<ArchiveEntryDiff>?): List<PanelRow>? {
        val n = source.size.toLong() + target.size
        val changes = results.orEmpty()
        if (n > 200_000 || changes.size > 200_000) return null
        val units = source.sumOf { it.name.length.toLong() } + target.sumOf { it.name.length.toLong() } +
            changes.sumOf { it.path.length.toLong() }
        if (units > 4_000_000) return null
        val buf = java.nio.ByteBuffer.allocate((13 + n*13 + changes.size*5 + units*2).toInt())
        fun text(value: String) {
            buf.putInt(value.length)
            for (c in value) buf.putChar(c)
        }
        buf.put(((if (showHidden) 1 else 0) + (if (results == null) 2 else 0)).toByte())
        for (items in listOf(source,target)) {
            buf.putInt(items.size)
            for (item in items) {
                text(item.name)
                var flags = if (item.isHidden) 1 else 0
                if (!item.canRead || item.isSymlink) flags = flags or 2
                if (item.isDirectory) flags = flags or 4
                buf.put(flags.toByte()).putLong(item.lastModified)
            }
        }
        buf.putInt(changes.size)
        for (change in changes) {
            text(change.path)
            buf.put(change.diff.ordinal.toByte())
        }
        val raw = ir.solina.files.core.nativebridge.NativeBridge.tryToolBytes(61,buf.array()) ?: return null
        if (raw.size % 9 != 0 || raw.size/9 > n) return null
        val input = java.nio.ByteBuffer.wrap(raw)
        var previous: String? = null
        val rows = ArrayList<PanelRow>(raw.size/9)
        while (input.hasRemaining()) {
            val i = input.int
            val j = input.int
            if (i !in -1 until source.size || j !in -1 until target.size || i == -1 && j == -1) return null
            val a = source.getOrNull(i)
            val b = target.getOrNull(j)
            val status = PanelStatus.entries.getOrNull(input.get().toInt()) ?: return null
            val row = PanelRow(a,b,status)
            if (a != null && b != null && a.name != b.name || previous?.let { it >= row.name } == true) return null
            previous = row.name
            rows += row
        }
        return rows
    }

    internal fun jvmRows(source: List<FileItem>, target: List<FileItem>, showHidden: Boolean,
        results: List<ArchiveEntryDiff>?): List<PanelRow> {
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
