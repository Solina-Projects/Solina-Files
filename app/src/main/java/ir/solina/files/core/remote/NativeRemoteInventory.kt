package ir.solina.files.core.remote

import ir.solina.files.BuildConfig
import ir.solina.files.R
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
    data class Plan(val bytes: Long, val files: Int, val removalOrder: List<Int>)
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
    fun listing(base: String, rows: List<RemoteEntry>, enabled: Boolean = BuildConfig.NATIVE_REMOTE): Boolean? {
        if (!enabled) return null
        val result = NativeBridge.tryToolBytes(52, packet(base, rows), 0) ?: return null
        if (!result.contentEquals(byteArrayOf(1))) invalid()
        return true
    }
    fun plan(base: String, rows: List<RemoteEntry>, enabled: Boolean = BuildConfig.NATIVE_REMOTE): Plan {
        if (enabled) NativeBridge.tryToolBytes(52, packet(base, rows), 1)?.let { result ->
            if (result.firstOrNull() != 1.toByte()) invalid()
            return DataInputStream(ByteArrayInputStream(result)).use { input ->
                input.readByte()
                val bytes = input.readLong(); val files = input.readInt(); val count = input.readInt()
                if (bytes < 0 || files !in 0..rows.size || count != rows.size) invalid()
                val order = List(count) { input.readInt() }
                if (order != rows.indices.reversed().toList() || input.read() != -1) invalid()
                Plan(bytes, files, order)
            }
        }
        // Compatibility: validate the same component/parent contract.
        if (base == "/" || RemotePaths.normalize(base) != base || rows.firstOrNull()?.path != base ||
            rows.size > MAX_ROWS) invalid()
        val known = HashMap<String, Pair<Boolean, Int>>()
        var bytes = 0L; var files = 0; var units = base.length.toLong()
        for ((i, row) in rows.withIndex()) {
            units += row.path.length.toLong() + row.name.length
            if (units > MAX_UNITS || row.size < 0 || row.isSymlink || row.isSpecial ||
                !RemotePaths.validChild(row.name) || RemotePaths.name(row.path) != row.name ||
                row.path != RemotePaths.normalize(row.path) || row.path.removePrefix("/").split('/').any { !RemotePaths.validChild(it) }) invalid()
            val depth = if (i == 0) 0 else {
                val parent = known[RemotePaths.parent(row.path)] ?: invalid()
                if (!parent.first) invalid()
                parent.second + 1
            }
            if (depth > 64 || known.put(row.path, row.isDirectory to depth) != null) invalid()
            if (!row.isDirectory) {
                if (row.size > Long.MAX_VALUE - bytes) invalid()
                bytes += row.size; files++
            }
        }
        return Plan(bytes, files, rows.indices.reversed().toList())
    }
}
