package ir.solina.files.feature.explorer

import ir.solina.files.core.model.FileItem

/** Never present unknown folder sizes as zero. */
internal fun knownSelectionSize(items: List<FileItem>, folders: Map<String, Pair<Long, Int>>): Long? {
    if (items.isEmpty()) return null
    var total = 0L
    for (item in items) {
        val size = if (item.isDirectory) folders[item.path]?.first ?: return null else item.size
        if (size < 0L || Long.MAX_VALUE - total < size) return null
        total += size
    }
    return total
}
