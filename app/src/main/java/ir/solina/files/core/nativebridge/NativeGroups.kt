package ir.solina.files.core.nativebridge

import ir.solina.files.BuildConfig
import java.nio.ByteBuffer

internal object NativeGroups {
    fun <T, V> group(rows: Collection<T>, key: (T) -> String, value: (T) -> V): Map<String, List<V>> {
        if (BuildConfig.NATIVE_TOOLING && rows.size in 512..250_000) {
            val stable = rows.toList()
            native(stable, key, value)?.let { return it }
        }
        return rows.groupBy(key, value)
    }

    internal fun <T, V> native(rows: List<T>, key: (T) -> String, value: (T) -> V): Map<String, List<V>>? {
        if (rows.size > 250_000) return null
        val keys = ArrayList<String>(rows.size)
        var bytes = 4 + rows.size * 4
        for (row in rows) {
            val label = key(row)
            if (label.length > 65535) return null
            bytes += label.length * 2
            if (bytes > 32 * 1024 * 1024) return null
            keys.add(label)
        }
        val packet = ByteBuffer.allocate(bytes).putInt(rows.size)
        for (label in keys) {
            packet.putInt(label.length)
            for (unit in label) packet.putChar(unit)
        }
        val raw = NativeBridge.tryToolBytes(90, packet.array()) ?: return null
        if (raw.size < 4) return null
        val input = ByteBuffer.wrap(raw)
        val count = input.int
        if (count !in 0..rows.size || input.remaining() != (rows.size + count) * 4) return null
        val sizes = IntArray(count) { input.int }
        val seen = BooleanArray(rows.size)
        val groups = LinkedHashMap<String, List<V>>(count)
        var first = -1
        for (size in sizes) {
            if (size !in 1..input.remaining() / 4) return null
            val start = input.getInt(input.position())
            if (start !in rows.indices || start <= first) return null
            first = start
            val label = keys[start]
            var last = -1
            val items = List(size) {
                val index = input.int
                if (index !in rows.indices || index <= last || seen[index] || keys[index] != label) return null
                last = index
                seen[index] = true
                value(rows[index])
            }
            if (groups.put(label, items) != null) return null
        }
        return groups.takeUnless { input.hasRemaining() }
    }
}
