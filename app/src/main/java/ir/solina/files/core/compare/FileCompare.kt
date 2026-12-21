package ir.solina.files.core.compare

import ir.solina.files.BuildConfig
import ir.solina.files.core.archive.ArchiveReader
import ir.solina.files.core.nativebridge.NativeBridge
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

enum class DiffOp { SAME, ADDED, REMOVED }
data class DiffLine(val op: DiffOp, val text: String, val leftNo: Int?, val rightNo: Int?)

data class DiffStats(val added: Int, val removed: Int, val same: Int) {
    val identical: Boolean get() = added == 0 && removed == 0
}

enum class EntryDiff { ADDED, REMOVED, CHANGED, SAME, UNREADABLE }
data class ArchiveEntryDiff(val path: String, val diff: EntryDiff, val leftSize: Long, val rightSize: Long)

object FileCompare {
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

    suspend fun binary(a: File, b: File, native: Boolean = BuildConfig.NATIVE_COMPARE): Binary {
        if (native) {
            val bytes = NativeBridge.tryCompare(a.absolutePath, b.absolutePath, false)
            if (bytes != null && bytes.size == 65) {
                return Binary(bytes[0].toInt() == 1, hex(bytes.copyOfRange(1, 33)), hex(bytes.copyOfRange(33, 65)))
            }
        }
        return stream(a, b, true)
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

    fun lines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val unix = text.replace("\r\n", "\n")
        return (if (unix.endsWith("\n")) unix.dropLast(1) else unix).split("\n")
    }

    fun textDiff(left: String, right: String): List<DiffLine> {
        val a = lines(left)
        val b = lines(right)
        val lcs = lcsTable(a, b)
        val out = ArrayList<DiffLine>()
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            if (a[i] == b[j]) {
                out += DiffLine(DiffOp.SAME, a[i], i + 1, j + 1)
                i++; j++
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                out += DiffLine(DiffOp.REMOVED, a[i], i + 1, null)
                i++
            } else {
                out += DiffLine(DiffOp.ADDED, b[j], null, j + 1)
                j++
            }
        }
        while (i < a.size) out += DiffLine(DiffOp.REMOVED, a[i], (i++) + 1, null)
        while (j < b.size) out += DiffLine(DiffOp.ADDED, b[j], null, (j++) + 1)
        return out
    }

    fun stats(diff: List<DiffLine>) = DiffStats(
        added = diff.count { it.op == DiffOp.ADDED },
        removed = diff.count { it.op == DiffOp.REMOVED },
        same = diff.count { it.op == DiffOp.SAME },
    )

    private fun lcsTable(a: List<String>, b: List<String>): Array<IntArray> {
        val dp = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
        return dp
    }

    fun archiveDiff(left: File, right: File): List<ArchiveEntryDiff> {
        val a = entryMap(left)
        val b = entryMap(right)
        val names = (a.keys + b.keys).toSortedSet()
        return names.map { name ->
            val l = a[name]
            val r = b[name]
            val diff = when {
                l == null -> EntryDiff.ADDED
                r == null -> EntryDiff.REMOVED
                l.size == r.size && l.crc == r.crc -> EntryDiff.SAME
                else -> EntryDiff.CHANGED
            }
            ArchiveEntryDiff(name, diff, l?.size ?: -1, r?.size ?: -1)
        }
    }

    fun isArchivePair(a: String, b: String): Boolean = ArchiveReader.isZip(a) && ArchiveReader.isZip(b)

    /** Batch B1: two standalone .dex files are compared by DEX classes. */
    fun isDexPair(a: String, b: String): Boolean =
        a.endsWith(".dex", ignoreCase = true) && b.endsWith(".dex", ignoreCase = true)

    /** Batch A1: two APKs are compared by DEX classes and resources, not as plain archives. */
    fun isApkPair(a: String, b: String): Boolean =
        a.endsWith(".apk", ignoreCase = true) && b.endsWith(".apk", ignoreCase = true)

    private data class Meta(val size: Long, val crc: Long)

    private fun entryMap(file: File): Map<String, Meta> = ZipFile(file).use { zip ->
        zip.entries().asSequence().filterNot { it.isDirectory }.associate { it.name to Meta(it.size, it.crc) }
    }
}
