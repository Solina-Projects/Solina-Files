package ir.solina.files.core.model

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge

internal object ExplorerOrder {
    private fun fold(c: Char): Char = when (c) {
        in '۰'..'۹' -> '0' + (c - '۰')
        in '٠'..'٩' -> '0' + (c - '٠')
        else -> c.uppercaseChar().lowercaseChar()
    }

    private fun key(s: String) = String(CharArray(s.length) { fold(s[it]) })

    fun visible(
        items: List<FileItem>, order: SortOrder, showHidden: Boolean, query: String,
        labels: Set<String>, native: Boolean = BuildConfig.NATIVE_ORDER,
    ): List<FileItem> {
        if (items.isEmpty()) return emptyList()
        val filter = query.ifBlank { "" }
        if (native) {
            nativeIndices(items, order, showHidden, filter, labels)?.let { indices ->
                return indices.map { items[it] }
            }
        }
        val needle = key(filter)
        return items.asSequence().filter { showHidden || !it.isHidden }
            .map { Row(it, key(it.name)) }
            .filter { needle in it.name || (filter == "#" && it.file.isDirectory && it.file.path in labels) }
            .sortedWith { a, b ->
                if (order.dirsFirst && a.file.isDirectory != b.file.isDirectory) {
                    b.file.isDirectory.compareTo(a.file.isDirectory)
                } else {
                    val cmp = when (order.by) {
                        SortBy.NAME -> natural(a.name, b.name)
                        SortBy.TYPE -> natural(a.extension, b.extension).takeIf { it != 0 } ?: natural(a.name, b.name)
                        SortBy.SIZE -> a.file.size.compareTo(b.file.size)
                        SortBy.DATE -> a.file.lastModified.compareTo(b.file.lastModified)
                    }
                    if (order.descending) -cmp else cmp
                }
            }.map { it.file }.toList()
    }

    // Same wire format as native/src/explorer_order.rs. Only indices cross back.
    internal fun nativeIndices(
        items: List<FileItem>, order: SortOrder, showHidden: Boolean, filter: String, labels: Set<String>,
    ): IntArray? {
        if (items.size > 250_000) return null
        val length = items.sumOf { it.name.length.toLong() } + filter.length
        if (length > 8_000_000) return null
        val text = CharArray(length.toInt())
        var pos = 0
        for (c in filter) text[pos++] = fold(c)
        val rows = IntArray(items.size)
        val values = LongArray(items.size)
        items.forEachIndexed { index, item ->
            for (c in item.name) text[pos++] = fold(c)
            var word = item.name.length shl 3
            if (item.isDirectory) word = word or 1
            if (item.isHidden) word = word or 2
            if (filter == "#" && item.isDirectory && item.path in labels) word = word or 4
            rows[index] = word
            values[index] = if (order.by == SortBy.DATE) item.lastModified else item.size
        }
        var options = when (order.by) {
            SortBy.NAME -> 0
            SortBy.SIZE -> 1
            SortBy.DATE -> 2
            SortBy.TYPE -> 3
        }
        if (order.descending) options = options or 4
        if (order.dirsFirst) options = options or 8
        if (showHidden) options = options or 16
        return NativeBridge.tryOrder(text, rows, values, filter.length, options)
    }

    private class Row(val file: FileItem, val name: String) {
        val extension = if (file.isDirectory) "" else name.substringAfterLast('.', "")
    }

    private fun natural(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i] in '0'..'9' && b[j] in '0'..'9') {
                while (i < a.length && a[i] == '0') i++
                while (j < b.length && b[j] == '0') j++
                val ai = i
                val bj = j
                while (i < a.length && a[i] in '0'..'9') i++
                while (j < b.length && b[j] in '0'..'9') j++
                val length = (i - ai).compareTo(j - bj)
                if (length != 0) return length
                for (k in 0 until i - ai) {
                    val cmp = a[ai + k].compareTo(b[bj + k])
                    if (cmp != 0) return cmp
                }
            } else {
                val cmp = a[i++].compareTo(b[j++])
                if (cmp != 0) return cmp
            }
        }
        return (a.length - i).compareTo(b.length - j)
    }
}
