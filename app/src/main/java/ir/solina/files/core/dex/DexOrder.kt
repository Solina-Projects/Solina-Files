package ir.solina.files.core.dex

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.nio.ByteBuffer

internal object DexOrder {
    fun <T> sorted(rows: List<T>, enabled: Boolean = BuildConfig.NATIVE_TOOLING, name: (T) -> String): List<T> {
        if (enabled && rows.size in 128..250_000) {
            indices(rows, name)?.let { order -> return order.map { rows[it] } }
        }
        return rows.sortedWith(compareBy<T> { name(it).lowercase() }.thenBy { name(it) })
    }

    internal fun <T> indices(rows: List<T>, name: (T) -> String): IntArray? {
        if (rows.size > 250_000) return null
        val names = ArrayList<String>(rows.size)
        val folded = arrayOfNulls<String>(rows.size)
        var bytes = 4 + 8 * rows.size
        for ((i, row) in rows.withIndex()) {
            val label = name(row)
            if (label.length > 65535) return null
            val lower = if (label.all { it.code < 128 }) null else label.lowercase()
            val length = lower?.length ?: 0
            if (length > 65535) return null
            bytes += 2 * (label.length + length)
            if (bytes > 32 * 1024 * 1024) return null
            names.add(label)
            folded[i] = lower
        }
        val data = ByteBuffer.allocate(bytes).putInt(rows.size)
        for ((i, label) in names.withIndex()) {
            data.putInt(label.length)
            for (c in label) data.putChar(c)
            val lower = folded[i]
            data.putInt(lower?.length ?: -1)
            if (lower != null) for (c in lower) data.putChar(c)
        }
        val result = NativeBridge.tryToolBytes(88, data.array()) ?: return null
        if (result.size != rows.size * 4) return null
        val reader = ByteBuffer.wrap(result)
        val seen = BooleanArray(rows.size)
        val order = IntArray(rows.size)
        for (i in order.indices) {
            val index = reader.int
            if (index !in rows.indices || seen[index]) return null
            seen[index] = true
            order[i] = index
        }
        return order
    }
}
