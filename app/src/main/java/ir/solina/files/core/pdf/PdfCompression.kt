package ir.solina.files.core.pdf

import ir.solina.files.core.nativebridge.NativeTooling
import java.io.ByteArrayOutputStream

/** Lossless stream filters, including the compatibility path for non-native builds. */
internal object PdfCompression {
    private const val LIMIT = 64 * 1024 * 1024

    fun pipeline(data: ByteArray, filters: List<String>, params: List<PdfDictionary?>, resolve: (PdfObject?) -> PdfObject?): ByteArray? {
        if (!NativeTooling.enabled || filters.size !in 1..8 ||
            data.size > 32 * 1024 * 1024 - filters.size * 24) return null
        // Single plain stages already have a direct entry point.
        if (filters.size == 1 && (filters.first() !in listOf("FlateDecode", "Fl", "LZWDecode", "LZW") ||
                params.firstOrNull()?.get("Predictor") == null)) return null
        val packet = ByteArray(filters.size * 24 + data.size)
        val buffer = NativeTooling.packet(packet)
        filters.forEachIndexed { index, name ->
            val codec = when (name) {
                "FlateDecode", "Fl" -> NativeTooling.PDF_INFLATE
                "LZWDecode", "LZW" -> NativeTooling.PDF_LZW
                "RunLengthDecode", "RL" -> NativeTooling.PDF_RUN_LENGTH
                "ASCIIHexDecode", "AHx" -> NativeTooling.PDF_HEX
                "ASCII85Decode", "A85" -> NativeTooling.PDF_ASCII85
                else -> return null
            }
            val param = params.getOrNull(index)
            fun int(key: String, default: Int) = param?.get(key)?.let { (resolve(it) as? PdfNumber)?.int } ?: default
            val predict = if (codec == NativeTooling.PDF_INFLATE || codec == NativeTooling.PDF_LZW) int("Predictor", 1) else 1
            buffer.putInt(codec).putInt(if (codec == NativeTooling.PDF_LZW) int("EarlyChange", 1) else 1).putInt(predict)
            if (predict > 1) buffer.putInt(int("Colors", 1)).putInt(int("BitsPerComponent", 8)).putInt(int("Columns", 1))
            else buffer.putInt(1).putInt(8).putInt(1)
        }
        buffer.put(data)
        return NativeTooling.bytes(NativeTooling.PDF_PIPELINE, packet, filters.size)
    }

    private fun invalid(): Nothing = throw PdfException("Invalid or oversized compressed PDF stream")

    fun runs(data: ByteArray, native: Boolean = true): ByteArray {
        if (native) NativeTooling.bytes(NativeTooling.PDF_RUN_LENGTH, data)?.let { return it }
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            val control = data[i++].toInt() and 255
            if (control == 128) return out.toByteArray()
            val n = if (control < 128) control + 1 else 257 - control
            if (n > LIMIT - out.size()) invalid()
            if (control < 128) {
                if (n > data.size - i) invalid()
                out.write(data, i, n)
                i += n
            } else {
                if (i == data.size) invalid()
                val value = data[i++].toInt()
                repeat(n) { out.write(value) }
            }
        }
        invalid()
    }

    fun lzw(data: ByteArray, early: Int, native: Boolean = true): ByteArray {
        if (early !in 0..1) invalid()
        if (native) NativeTooling.bytes(NativeTooling.PDF_LZW, data, early)?.let { return it }
        val out = ByteArrayOutputStream()
        val parent = IntArray(4096)
        val tail = ByteArray(4096) { it.toByte() }
        val stack = ByteArray(4096)
        var at = 0
        var bits = 0
        var pending = 0
        var width = 9
        var next = 258
        var previous = -1
        var first: Byte = 0
        while (true) {
            while (bits < width) {
                if (at == data.size) invalid()
                pending = (pending shl 8) or (data[at++].toInt() and 255)
                bits += 8
            }
            bits -= width
            val code = pending ushr bits
            pending = pending and ((1 shl bits) - 1)
            when (code) {
                256 -> { width = 9; next = 258; previous = -1; continue }
                257 -> return out.toByteArray()
            }
            if (code > next || (code == next && previous < 0)) invalid()
            var pos = stack.size
            var current = code
            if (code == next) {
                stack[--pos] = first
                current = previous
            }
            while (current >= 258) {
                stack[--pos] = tail[current]
                current = parent[current]
            }
            first = tail[current]
            stack[--pos] = first
            if (stack.size - pos > LIMIT - out.size()) invalid()
            out.write(stack, pos, stack.size - pos)
            if (previous >= 0 && next < 4096) {
                parent[next] = previous
                tail[next++] = first
                if (width < 12 && next + early == (1 shl width)) width++
            }
            previous = code
        }
    }

    fun samples(data: ByteArray, columns: Int, colors: Int, bits: Int, native: Boolean = true): ByteArray {
        if (columns <= 0 || colors !in 1..32 || bits !in listOf(1, 2, 4, 16)) invalid()
        val row = (columns.toLong() * colors * bits + 7) / 8
        if (row > 32 * 1024 * 1024 || data.size % row != 0L) invalid()
        if (native) NativeTooling.bytes(NativeTooling.PDF_PACKED_TIFF, data, columns, colors * 256 + bits)?.let { return it }
        val out = data.copyOf()
        for (start in out.indices step row.toInt()) {
            for (i in colors until columns * colors) {
                if (bits == 16) {
                    val p = start + i * 2
                    val prev = p - colors * 2
                    val sum = (out[p+1].toInt() and 255) + (out[prev+1].toInt() and 255)
                    out[p] = (out[p] + out[prev] + (sum ushr 8)).toByte()
                    out[p+1] = sum.toByte()
                } else {
                    val bit = i * bits
                    val prev = bit - colors * bits
                    val mask = (1 shl bits) - 1
                    val shift = 8 - bits - bit % 8
                    val p = start + bit / 8
                    val base = (out[start + prev / 8].toInt() ushr (8 - bits - prev % 8)) and mask
                    val sum = ((out[p].toInt() ushr shift) + base) and mask
                    out[p] = ((out[p].toInt() and (mask shl shift).inv()) or (sum shl shift)).toByte()
                }
            }
        }
        return out
    }
}
