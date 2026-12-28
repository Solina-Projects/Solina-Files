package ir.solina.files.core.remote

import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.fs.Conflict
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.DataInputStream
import java.io.ByteArrayInputStream
import java.io.IOException

internal object NativeRemoteInventory {
    const val MAX_ROWS = 50_000
    const val MAX_UNITS = 4_000_000
    data class Plan(val bytes: Long, val files: Int, val removalOrder: List<Int>, val parents: List<Int>) {
        fun children(rows: List<RemoteEntry>): Map<Int, Map<String, RemoteEntry>> {
            if (rows.size != parents.size + 1) invalid()
            val groups = HashMap<Int, MutableMap<String, RemoteEntry>>()
            for ((offset, parent) in parents.withIndex()) {
                val row = rows[offset + 1]
                if (parent !in 0..offset || !rows[parent].isDirectory) invalid()
                val base = rows[parent].path
                // Verify the exact component boundary independently before source cleanup.
                if (row.path.length != base.length + 1 + row.name.length ||
                    !row.path.startsWith(base) || row.path[base.length] != '/' ||
                    !row.path.endsWith(row.name)) invalid()
                if (groups.getOrPut(parent) { HashMap() }.put(row.path, row) != null) invalid()
            }
            return groups
        }
    }
    fun invalid(): Nothing = throw IOException(tr(R.string.remote_unsafe_listing))
    private fun packet(base: String, rows: List<RemoteEntry>): ByteArray {
        var units = base.length.toLong()
        if (rows.size > MAX_ROWS) invalid()
        for (row in rows) {
            units += row.path.length.toLong() + row.name.length
            if (units > MAX_UNITS) invalid()
        }
        if (units > MAX_UNITS) invalid()
        return ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                fun text(s: String) { out.writeInt(s.length); out.writeChars(s) }
                text(base)
                out.writeInt(rows.size)
                for (r in rows) {
                    text(r.path); text(r.name)
                    out.writeByte((if (r.isDirectory) 1 else 0) or (if (r.isSymlink) 2 else 0) or (if (r.isSpecial) 4 else 0))
                    out.writeLong(r.size); out.writeLong(r.modified)
                }
            }
        }.toByteArray()
    }
    fun display(rows: List<RemoteEntry>): List<RemoteEntry> {
        if (BuildConfig.NATIVE_REMOTE && rows.size >= 256) {
            ordered(rows, true, { it.name }, { it.isDirectory })?.let { return it }
        }
        return rows.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    fun uploads(files: Array<java.io.File>): List<java.io.File> {
        if (BuildConfig.NATIVE_REMOTE && files.size >= 256) {
            ordered(files.asList(), false, { it.name }, { false })?.let { return it }
        }
        return files.sortedBy { it.name }
    }

    internal fun <T> ordered(rows: List<T>, display: Boolean, name: (T) -> String, folder: (T) -> Boolean): List<T>? {
        if (rows.size > MAX_ROWS) return null
        var units = 0
        var ascii = true
        val keys = ArrayList<String>(rows.size)
        for (row in rows) {
            val label = name(row)
            if (label.length > 65535) return null
            units += label.length
            if (units > MAX_UNITS) return null
            if (display) for (c in label) {
                // Supplementary case mappings vary by runtime. Use its comparator directly.
                if (c.isSurrogate()) return null
                if (c.code > 127) ascii = false
            }
            keys.add(label)
        }
        val mode = if (display && ascii) 1 else 0
        val data = java.nio.ByteBuffer.allocate(4 + 5 * rows.size + 2 * units)
        data.putInt(rows.size)
        rows.forEachIndexed { index, row ->
            val key = keys[index]
            data.putInt(key.length)
            for (c in key) {
                // Match compareToIgnoreCase's per-character mapping, including dotted I.
                data.putChar(if (display && !ascii) c.uppercaseChar().lowercaseChar() else c)
            }
            data.put(if (folder(row)) 1.toByte() else 0.toByte())
        }
        val raw = NativeBridge.tryToolBytes(91, data.array(), mode) ?: return null
        if (raw.size != 4 * rows.size) return null
        val result = java.nio.ByteBuffer.wrap(raw)
        val seen = BooleanArray(rows.size)
        val stable = if (rows is RandomAccess) rows else rows.toList()
        return List(rows.size) {
            val id = result.int
            if (id !in rows.indices || seen[id]) return null
            seen[id] = true
            stable[id]
        }
    }

    fun destination(
        dir: String, rows: List<RemoteEntry>, name: String, directory: Boolean, policy: Conflict,
        native: Boolean = BuildConfig.NATIVE_REMOTE,
    ): String? {
        if (!RemotePaths.validChild(name)) invalid()
        val base = RemotePaths.commandPath(dir)
        if (native) {
            val listing = packet(base, rows)
            val data = java.nio.ByteBuffer.allocate(4 + 2 * name.length + listing.size)
            data.putInt(name.length)
            for (c in name) data.putChar(c)
            data.put(listing)
            val mode = when (policy) { Conflict.OVERWRITE -> 0; Conflict.SKIP -> 1; Conflict.KEEP_BOTH -> 2 }
            val result = NativeBridge.tryToolBytes(86, data.array(), mode, if (directory) 1 else 0)
            if (result != null) {
                if (result.size != 5) invalid()
                val code = result[0].toInt()
                val suffix = java.nio.ByteBuffer.wrap(result).getInt(1)
                val target = when {
                    code == 1 && suffix == 0 -> name
                    code == 2 && policy == Conflict.OVERWRITE && suffix == 0 -> name
                    code == 3 && policy == Conflict.SKIP -> return null
                    code == 4 && policy == Conflict.KEEP_BOTH && suffix in 1..rows.size + 1 -> {
                        val dot = name.lastIndexOf('.')
                        val at = if (!directory && dot > 0) dot else name.length
                        name.substring(0, at) + " ($suffix)" + name.substring(at)
                    }
                    else -> invalid()
                }
                return RemotePaths.checkedChild(base, target)
            }
        }
        val taken = RemotePaths.checkedListing(base, rows).associateBy { it.name }
        val old = taken[name] ?: return RemotePaths.checkedChild(base, name)
        return when (policy) {
            Conflict.SKIP -> null
            Conflict.OVERWRITE -> {
                if (old.isSymlink || old.isSpecial || old.isDirectory != directory) invalid()
                RemotePaths.checkedChild(base, name)
            }
            Conflict.KEEP_BOTH -> RemotePaths.checkedChild(base, FsUtil.uniqueName(name, directory) { it in taken })
        }
    }

    fun listing(base: String, rows: List<RemoteEntry>, enabled: Boolean = BuildConfig.NATIVE_REMOTE): Boolean? {
        if (!enabled) return null
        val result = NativeBridge.tryToolBytes(52, packet(base, rows), 0) ?: return null
        if (!result.contentEquals(byteArrayOf(1))) invalid()
        return true
    }
    fun plan(base: String, rows: List<RemoteEntry>, enabled: Boolean = BuildConfig.NATIVE_REMOTE): Plan {
        if (enabled) NativeBridge.tryToolBytes(52, packet(base, rows), 2)?.let { result ->
            if (result.firstOrNull() != 1.toByte()) invalid()
            return DataInputStream(ByteArrayInputStream(result)).use { input ->
                input.readByte()
                val bytes = input.readLong(); val files = input.readInt(); val count = input.readInt()
                if (count < 1 || result.size != 17 + 4 * (2 * rows.size - 1) || bytes < 0 || files !in 0..rows.size || count != rows.size) invalid()
                val order = List(count) { input.readInt() }
                if (order.indices.any { order[it] != count - 1 - it }) invalid()
                val parents = List(count - 1) { offset ->
                    input.readInt().also { if (it !in 0..offset || !rows[it].isDirectory) invalid() }
                }
                Plan(bytes, files, order, parents)
            }
        }
        // Compatibility: validate the same component/parent contract.
        if (base == "/" || RemotePaths.normalize(base) != base || rows.firstOrNull()?.path != base ||
            rows.size > MAX_ROWS) invalid()
        val known = HashMap<String, Pair<Int, Int>>()
        val parents = ArrayList<Int>()
        var bytes = 0L; var files = 0; var units = base.length.toLong()
        for ((i, row) in rows.withIndex()) {
            units += row.path.length.toLong() + row.name.length
            if (units > MAX_UNITS || row.size < 0 || row.isSymlink || row.isSpecial ||
                !RemotePaths.validChild(row.name) || RemotePaths.name(row.path) != row.name ||
                row.path != RemotePaths.normalize(row.path) || row.path.removePrefix("/").split('/').any { !RemotePaths.validChild(it) }) invalid()
            val depth = if (i == 0) 0 else {
                val parent = known[RemotePaths.parent(row.path)] ?: invalid()
                if (!rows[parent.first].isDirectory) invalid()
                parents.add(parent.first)
                parent.second + 1
            }
            if (depth > 64 || known.put(row.path, i to depth) != null) invalid()
            if (!row.isDirectory) {
                if (row.size > Long.MAX_VALUE - bytes) invalid()
                bytes += row.size; files++
            }
        }
        return Plan(bytes, files, rows.indices.reversed().toList(), parents)
    }
}
