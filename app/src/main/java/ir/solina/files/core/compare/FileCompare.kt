package ir.solina.files.core.compare

import ir.solina.files.BuildConfig
import ir.solina.files.core.archive.ArchiveReader
import ir.solina.files.core.nativebridge.NativeBridge
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import ir.solina.files.core.text.TextEncoding
import java.security.MessageDigest

object FileCompare {
    const val TEXT_LIMIT = 4L * 1024 * 1024

    internal suspend fun textPair(a: File, b: File, native: Boolean = BuildConfig.NATIVE_COMPARE): Pair<String, String>? {
        val raw = if (native) NativeBridge.tryTextPair(a.absolutePath, b.absolutePath) else null
        val (left, right) = if (raw != null) {
            if (raw.size == 1 && raw[0].toInt() == 0) return null
            if (raw.size < 9 || raw[0].toInt() != 1) throw IOException()
            val packet = java.nio.ByteBuffer.wrap(raw)
            packet.get()
            fun part(): ByteArray {
                if (packet.remaining() < 4) throw IOException()
                val size = packet.int
                if (size < 0 || size > TEXT_LIMIT || size > packet.remaining()) throw IOException()
                return ByteArray(size).also(packet::get)
            }
            val pair = part() to part()
            if (packet.hasRemaining()) throw IOException()
            pair
        } else {
            val sizes = longArrayOf(a.length(), b.length())
            if (sizes.any { it !in 0L..TEXT_LIMIT }) return null
            val times = longArrayOf(a.lastModified(), b.lastModified())
            suspend fun read(file: File, index: Int): ByteArray {
                val data = ByteArray(sizes[index].toInt())
                java.io.DataInputStream(file.inputStream()).use { input ->
                    var offset = 0
                    while (offset < data.size) {
                        currentCoroutineContext().ensureActive()
                        val size = minOf(65536, data.size - offset)
                        input.readFully(data, offset, size)
                        offset += size
                    }
                    if (input.read() != -1) throw IOException()
                }
                return data
            }
            val first = read(a, 0)
            if (TextEncoding.looksBinary(first)) return null
            val second = read(b, 1)
            if (TextEncoding.looksBinary(second)) return null
            listOf(a, b).forEachIndexed { i, file ->
                if (!file.isFile || file.length() != sizes[i] || file.lastModified() != times[i]) throw IOException()
            }
            first to second
        }
        currentCoroutineContext().ensureActive()
        return TextEncoding.decode(left).text to TextEncoding.decode(right).text
    }

    fun sameSize(a: File, b: File): Boolean = a.length() == b.length()

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    data class Binary(val identical: Boolean, val leftSha: String, val rightSha: String)

    internal data class Snapshot(val result: Binary, val leftSize: Long, val rightSize: Long)

    suspend fun binary(a: File, b: File, native: Boolean = BuildConfig.NATIVE_COMPARE): Binary =
        snapshot(a, b, native).result

    internal suspend fun snapshot(a: File, b: File, native: Boolean = BuildConfig.NATIVE_COMPARE): Snapshot {
        val leftSize = a.length()
        val rightSize = b.length()
        val leftTime = a.lastModified()
        val rightTime = b.lastModified()
        val bytes = if (native) NativeBridge.tryCompare(a.absolutePath, b.absolutePath, false) else null
        val result = if (bytes == null) {
            stream(a, b, true)
        } else {
            // A rejected or malformed comparison must not trigger a second read.
            if (bytes.size != 65 || bytes[0].toInt() !in 0..1) throw java.io.IOException()
            Binary(bytes[0].toInt() == 1, hex(bytes.copyOfRange(1, 33)), hex(bytes.copyOfRange(33, 65)))
        }
        currentCoroutineContext().ensureActive()
        if (!a.isFile || !b.isFile || leftSize != a.length() || rightSize != b.length() ||
            leftTime != a.lastModified() || rightTime != b.lastModified()) throw java.io.IOException()
        return Snapshot(result, leftSize, rightSize)
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    internal suspend fun stream(a: File, b: File, hashes: Boolean): Binary {
        val left = if (hashes) MessageDigest.getInstance("SHA-256") else null
        val right = if (hashes) MessageDigest.getInstance("SHA-256") else null
        var same = true
        a.inputStream().use { ia ->
            b.inputStream().use { ib ->
                val ba = ByteArray(65536)
                val bb = ByteArray(65536)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val na = fill(ia, ba)
                    val nb = fill(ib, bb)
                    if (na == 0 && nb == 0) break
                    if (na != nb || (0 until na).any { ba[it] != bb[it] }) {
                        same = false
                        if (!hashes) break
                    }
                    left?.update(ba, 0, na)
                    right?.update(bb, 0, nb)
                }
            }
        }
        return Binary(same, left?.digest()?.let(::hex).orEmpty(), right?.digest()?.let(::hex).orEmpty())
    }

    private fun fill(input: java.io.InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) break
            off += n
        }
        return off
    }

    fun lines(text: String): List<String> = TextDiffEngine.lines(text)

    fun textDiff(left: String, right: String): List<DiffLine> = TextDiffEngine.diff(left,right)

    fun stats(diff: List<DiffLine>) = DiffStats(
        added = diff.count { it.op == DiffOp.ADDED },
        removed = diff.count { it.op == DiffOp.REMOVED },
        same = diff.count { it.op == DiffOp.SAME },
    )

    fun archiveDiff(left: File, right: File): List<ArchiveEntryDiff> = ArchiveDiffEngine.compare(left,right,BuildConfig.NATIVE_COMPARE)

    fun isArchivePair(a: String, b: String): Boolean = ArchiveReader.isZip(a) && ArchiveReader.isZip(b)

    /** Batch B1: two standalone .dex files are compared by DEX classes. */
    fun isDexPair(a: String, b: String): Boolean =
        a.endsWith(".dex", ignoreCase = true) && b.endsWith(".dex", ignoreCase = true)

    /** Batch A1: two APKs are compared by DEX classes and resources, not as plain archives. */
    fun isApkPair(a: String, b: String): Boolean =
        a.endsWith(".apk", ignoreCase = true) && b.endsWith(".apk", ignoreCase = true)

}
