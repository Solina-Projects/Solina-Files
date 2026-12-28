package ir.solina.files.core.nativebridge

import ir.solina.files.core.model.FileItem

/** Stable-order membership over original paths, including remote URIs. */
internal object ExplorerSets {
    private const val MIN_ROWS = 512
    private const val MAX_ROWS = 250_000
    private const val MAX_UNITS = 8_000_000

    private fun packet(lookup: Collection<String>, input: List<String>): ByteArray? {
        if (!NativeTooling.enabled || lookup.size > MAX_ROWS || input.size > MAX_ROWS) return null
        var units = 0L
        for (paths in listOf(lookup, input)) for (path in paths) {
            units += path.length
            if (path.length > 65535 || units > MAX_UNITS) return null
        }
        val bytes = ByteArray(8 + (lookup.size + input.size) * 4 + units.toInt() * 2)
        val data = NativeTooling.packet(bytes)
        for (paths in listOf(lookup, input)) {
            data.putInt(paths.size)
            for (path in paths) {
                data.putInt(path.length)
                for (unit in path) data.putChar(unit)
            }
        }
        return bytes
    }

    internal fun indices(known: Collection<String>, rows: List<String>, mode: Int): IntArray? {
        val input = packet(known, rows) ?: return null
        val raw = NativeTooling.bytes(84, input, mode) ?: return null
        if (raw.size % 4 != 0 || raw.size / 4 > rows.size) return null
        val data = NativeTooling.packet(raw)
        var previous = -1
        val result = IntArray(raw.size / 4)
        for (i in result.indices) {
            val value = data.int
            if (value <= previous || value >= rows.size) return null
            previous = value
            result[i] = value
        }
        return result
    }

    fun selectAll(paths: List<String>): Set<String> {
        if (paths.size >= MIN_ROWS) indices(emptyList(), paths, 2)?.let { order ->
            return order.mapTo(LinkedHashSet()) { paths[it] }
        }
        return paths.toSet()
    }

    fun invert(paths: List<String>, selected: Set<String>): Set<String> {
        if (selected.isEmpty()) return selectAll(paths)
        if (paths.size >= MIN_ROWS) indices(selected, paths, 3)?.let { order ->
            return order.mapTo(LinkedHashSet()) { paths[it] }
        }
        return paths.filterNotTo(LinkedHashSet()) { it in selected }
    }

    fun retain(items: List<FileItem>, selected: Set<String>): Set<String> {
        if (selected.isEmpty() || items.isEmpty()) return emptySet()
        if (items.size >= MIN_ROWS && selected.size >= 32) {
            val paths = items.map { it.path }
            val old = selected.toList()
            indices(paths, old, 4)?.let { order ->
                return order.mapTo(LinkedHashSet()) { old[it] }
            }
        }
        val present = items.mapTo(HashSet()) { it.path }
        return selected.filterTo(LinkedHashSet()) { it in present }
    }

    fun items(rows: List<FileItem>, selected: Set<String>, exclude: Boolean = false): List<FileItem> {
        if (selected.isEmpty()) return if (exclude) rows else emptyList()
        if (rows.size >= MIN_ROWS && selected.size >= 32) {
            indices(selected, rows.map { it.path }, if (exclude) 1 else 0)?.let { order ->
                return order.map { rows[it] }
            }
        }
        return rows.filter { (it.path in selected) != exclude }
    }

    fun conflicts(names: List<String>, taken: Set<String>): List<String> {
        if (names.size >= MIN_ROWS) indices(taken, names, 5)?.let { order -> return order.map { names[it] } }
        val seen = HashSet<String>()
        return names.filter { it in taken || !seen.add(it) }.distinct()
    }

    fun firstVisible(rows: List<FileItem>, targets: Set<String>): Int {
        if (rows.size >= MIN_ROWS && targets.size >= 32) {
            val input = packet(targets, rows.map { it.path })
            val raw = input?.let { NativeTooling.bytes(85, it) }
            if (raw != null && raw.size == targets.size * 4) {
                val data = NativeTooling.packet(raw)
                var first = rows.size
                for (path in targets) {
                    val index = data.int
                    if (index == -1) continue
                    if (index !in rows.indices || rows[index].path != path) return rows.indexOfFirst { it.path in targets }
                    first = minOf(first, index)
                }
                return if (first < rows.size) first else -1
            }
        }
        return rows.indexOfFirst { it.path in targets }
    }
}
