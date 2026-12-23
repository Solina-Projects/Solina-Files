package ir.solina.files.core.text

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Match offsets are String indices (UTF-16), including any lone surrogates. */
internal object TextLiteral {
    fun positions(haystack: String, needle: String, native: Boolean = true): Sequence<Int> {
        if (needle.isEmpty() || needle.length > haystack.length) return emptySequence()
        if (native && haystack.length >= 1024) nativePositions(haystack, needle)?.let { return it.asSequence() }
        return sequence {
            var from = 0
            while (true) {
                val at = haystack.indexOf(needle, from)
                if (at < 0) break
                yield(at)
                from = at + needle.length
            }
        }
    }

    internal fun nativePositions(haystack: String, needle: String): IntArray? {
        if (needle.isEmpty() || haystack.length.toLong() + needle.length > 8_000_000 || !NativeTooling.enabled) return null
        val input = ByteBuffer.allocate((haystack.length + needle.length) * 2).order(ByteOrder.LITTLE_ENDIAN)
        input.asCharBuffer().put(haystack).put(needle)
        val raw = NativeTooling.bytes(NativeTooling.TEXT_LITERAL, input.array(), needle.length) ?: return null
        if (raw.size % 4 != 0 || raw.size > 4_000_000) return null
        val packet = NativeTooling.packet(raw)
        var next = 0
        return runCatching {
            IntArray(raw.size / 4) {
                packet.int.also {
                    require(it in next..haystack.length - needle.length)
                    next = it + needle.length
                }
            }
        }.getOrNull()
    }
}
