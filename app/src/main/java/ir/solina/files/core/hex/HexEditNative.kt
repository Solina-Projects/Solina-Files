package ir.solina.files.core.hex

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** All native results are plans, never mutations or source access. */
internal object HexEditNative {
    const val MAX_SNAPSHOT = 8 * 1024 * 1024
    private const val MAX_CHANGES = 1_000_000
    data class Run(val offset: Long, val bytes: ByteArray)

    fun matches(snapshot: ByteArray, pattern: ByteArray, limit: Int): IntArray? {
        if (!NativeTooling.enabled || pattern.isEmpty() || pattern.size > MAX_SNAPSHOT ||
            snapshot.size > MAX_SNAPSHOT || limit < 0) return null
        val packet = pattern + snapshot
        val raw = NativeTooling.bytes(NativeTooling.HEX_MATCHES, packet, pattern.size, limit) ?: return null
        return runCatching {
            require(raw.size % 4 == 0 && raw.size / 4 <= minOf(MAX_CHANGES, limit))
            val p = NativeTooling.packet(raw)
            var next = 0
            IntArray(raw.size / 4) {
                val at = p.int
                require(at in next..snapshot.size - pattern.size)
                next = at + pattern.size
                at
            }
        }.getOrNull()
    }

    fun runs(entries: List<Map.Entry<Long, Byte>>): List<Run>? {
        if (!NativeTooling.enabled || entries.size > MAX_CHANGES) return null
        val packet = ByteBuffer.allocate(entries.size * 9).order(ByteOrder.LITTLE_ENDIAN)
        entries.forEach { packet.putLong(it.key).put(it.value) }
        val raw = NativeTooling.bytes(NativeTooling.HEX_RUNS, packet.array()) ?: return null
        return runCatching {
            val p = NativeTooling.packet(raw)
            val runs = ArrayList<Run>()
            var index = 0
            while (p.hasRemaining()) {
                val offset = p.long
                val count = p.int
                require(count > 0 && count <= entries.size - index && p.remaining() >= count)
                val bytes = ByteArray(count).also { p.get(it) }
                for (i in bytes.indices) {
                    val entry = entries[index++]
                    require(entry.key == offset + i && entry.value == bytes[i])
                }
                runs += Run(offset, bytes)
            }
            require(index == entries.size)
            runs
        }.getOrNull()
    }

    fun delta(original: ByteArray, after: ByteArray): ByteArray? {
        if (!NativeTooling.enabled || original.size != after.size || original.size > MAX_SNAPSHOT) return null
        val raw = NativeTooling.bytes(NativeTooling.HEX_DELTA, original + after) ?: return null
        return raw.takeIf { it.size == (after.size + 7) / 8 }
    }
}
