package ir.solina.files.core.image

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.NativeTooling
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

internal class PngLimitException : java.io.IOException("PNG exceeds the safe image limits")

object PngChunks {
    val SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
    const val MAX_INPUT_BYTES = 24 * 1024 * 1024
    const val MAX_SIDE = 4098
    const val MAX_PIXELS = 4_202_500L
    private const val EXTRA_BYTES = 64 * 1024
    private const val IDAT_SIZE = 64 * 1024
    private const val PROBE_BYTES = 1024 * 1024

    class Chunk(val type: String, val data: ByteArray)
    data class Metadata(val width: Int, val height: Int, val chunks: List<Chunk>)

    fun readBounded(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(IDAT_SIZE)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            require(n > 0) { "PNG input made no progress" }
            if (n > MAX_INPUT_BYTES - out.size()) throw PngLimitException()
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** Copy only relevant ancillary metadata, not compressed image data.
     * Validate geometry and all chunk CRCs before handing a PNG to a decoder.
     */
    fun metadata(png: ByteArray): Metadata {
        if (BuildConfig.NATIVE_IMAGE) NativeTooling.bytes(NativeTooling.PNG, png)?.let { packet ->
            val result = runCatching {
                val p = NativeTooling.packet(packet)
                val width = p.int
                val height = p.int
                require(ImageLimits.fits(width, height, MAX_SIDE, MAX_PIXELS))
                require(p.remaining() % 12 == 0 && p.remaining() / 12 <= 2)
                val chunks = List(p.remaining() / 12) {
                    val kind = String(ByteArray(4).also { p.get(it) }, Charsets.US_ASCII)
                    val at = p.int
                    val len = p.int
                    require(kind == "npTc" || kind == "npLb")
                    require(at >= 0 && len in 0..EXTRA_BYTES && at <= png.size && len <= png.size - at)
                    Chunk(kind, png.copyOfRange(at, at + len))
                }
                Metadata(width, height, chunks)
            }.getOrNull()
            if (result != null) return result
        }
        require(png.size in 8..MAX_INPUT_BYTES && png.copyOf(8).contentEquals(SIGNATURE)) { "Not a bounded PNG" }
        var i = 8
        var width = 0
        var height = 0
        var idat = false
        var count = 0
        val out = ArrayList<Chunk>()
        while (i <= png.size - 12) {
            require(++count <= 100_000) { "Too many PNG chunks" }
            val len = int(png, i)
            require(len >= 0 && len <= png.size - i - 12) { "Truncated PNG chunk" }
            val type = String(png, i + 4, 4, Charsets.ISO_8859_1)
            val crc = CRC32().apply { update(png, i + 4, len + 4) }.value.toInt()
            require(crc == int(png, i + 8 + len)) { "Bad PNG CRC" }
            if (i == 8) {
                require(type == "IHDR" && len == 13) { "Missing PNG dimensions" }
                width = int(png, i + 8)
                height = int(png, i + 12)
                if (!ImageLimits.fits(width, height, MAX_SIDE, MAX_PIXELS)) throw PngLimitException()
            } else require(type != "IHDR") { "Duplicate IHDR" }
            when (type) {
                "npTc", "npLb" -> {
                    require(len <= EXTRA_BYTES && out.none { it.type == type }) { "Invalid nine-patch metadata" }
                    out += Chunk(type, png.copyOfRange(i + 8, i + 8 + len))
                }
                "IDAT" -> idat = true
                "IEND" -> {
                    require(idat && len == 0 && i + 12 == png.size) { "Incomplete PNG" }
                    return Metadata(width, height, out)
                }
            }
            i += len + 12
        }
        error("PNG missing IEND")
    }

    fun encode(argb: IntArray, width: Int, height: Int, extra: List<Chunk> = emptyList(),
               native: Boolean = BuildConfig.NATIVE_IMAGE): ByteArray {
        require(ImageLimits.fits(width, height, MAX_SIDE, MAX_PIXELS) && argb.size.toLong() >= width.toLong() * height) { "Bad picture size" }
        require(extra.size <= 16 && extra.sumOf { it.data.size.toLong() + 8 } <= EXTRA_BYTES) { "PNG metadata limit" }
        val packed = ByteArrayOutputStream()
        for (c in extra) {
            require(c.type.length == 4 && c.type.all { it in 'a'..'z' || it in 'A'..'Z' } &&
                c.type[0] in 'a'..'z' && c.type[2] in 'A'..'Z') { "Bad ancillary chunk" }
            packed.write(c.type.toByteArray(Charsets.US_ASCII))
            packed.write(be(c.data.size))
            packed.write(c.data)
        }
        if (native) NativeBridge.tryEncodePreviewPng(argb, width, height, packed.toByteArray())?.let { return it }
        // Equivalent streaming fallback, also without a full RGBA staging array.
        val out = ByteArrayOutputStream()
        out.write(SIGNATURE)
        val ihdr = ByteArrayOutputStream(13).apply {
            write(be(width)); write(be(height)); write(8); write(6); write(0); write(0); write(0)
        }.toByteArray()
        append(out, "IHDR", ihdr, ihdr.size)
        extra.forEach { append(out, it.type, it.data, it.data.size) }
        val sink = object : OutputStream() {
            private val data = ByteArray(IDAT_SIZE)
            private var used = 0
            override fun write(b: Int) { data[used++] = b.toByte(); if (used == data.size) flush() }
            override fun write(b: ByteArray, off: Int, len: Int) {
                var pos = off
                var left = len
                while (left > 0) {
                    val n = minOf(left, data.size - used)
                    b.copyInto(data, used, pos, pos + n)
                    used += n; pos += n; left -= n
                    if (used == data.size) flush()
                }
            }
            override fun flush() {
                if (used > 0) { append(out, "IDAT", data, used); used = 0 }
            }
            override fun close() = flush()
        }
        val row = ByteArray(1 + width * 4)
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        try {
            DeflaterOutputStream(sink, deflater, IDAT_SIZE).use { compressed ->
                for (y in 0 until height) {
                    var i = 1
                    for (x in 0 until width) {
                        val p = argb[y * width + x]
                        row[i++] = (p ushr 16).toByte(); row[i++] = (p ushr 8).toByte()
                        row[i++] = p.toByte(); row[i++] = (p ushr 24).toByte()
                    }
                    compressed.write(row)
                }
            }
        } finally { deflater.end() }
        append(out, "IEND", ByteArray(0), 0)
        return out.toByteArray()
    }

    private fun append(out: ByteArrayOutputStream, type: String, data: ByteArray, len: Int) {
        require(type.length == 4 && len in 0..data.size && out.size().toLong() + 12 + len <= MAX_INPUT_BYTES) { "PNG output limit" }
        val kind = type.toByteArray(Charsets.ISO_8859_1)
        out.write(be(len)); out.write(kind); out.write(data, 0, len)
        out.write(be(CRC32().apply { update(kind); update(data, 0, len) }.value.toInt()))
    }

    /** Cheap bounded probe on the directory-listing path. */
    fun hasNpTc(input: InputStream): Boolean {
        val d = DataInputStream(input)
        val sig = ByteArray(8)
        try {
            d.readFully(sig)
            if (!sig.contentEquals(SIGNATURE)) return false
            var remaining = PROBE_BYTES - sig.size
            for (chunk in 0 until 1024) {
                if (remaining < 12) return false
                val len = d.readInt()
                val type = ByteArray(4).also { d.readFully(it) }.toString(Charsets.ISO_8859_1)
                if (len < 0 || len > remaining - 12) return false
                when (type) {
                    "npTc" -> return len in 1..EXTRA_BYTES
                    "IDAT", "IEND" -> return false
                }
                skipFully(d, len.toLong() + 4)
                remaining -= len + 12
            }
        } catch (_: EOFException) {}
        return false
    }

    private fun skipFully(input: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val k = input.skip(left)
            if (k > 0) left -= k else if (input.read() < 0) throw EOFException() else left--
        }
    }

    fun head(input: InputStream, n: Int): ByteArray {
        require(n in 0..PROBE_BYTES)
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val k = input.read(buf, read, n - read)
            if (k <= 0) break
            read += k
        }
        return if (read == n) buf else buf.copyOf(read)
    }

    internal fun int(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)

    internal fun be(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
}
