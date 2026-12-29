package ir.solina.files.core.compare

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class DiffOp { SAME, ADDED, REMOVED }
data class DiffLine(val op: DiffOp, val text: String, val leftNo: Int?, val rightNo: Int?)
data class DiffStats(val added: Int, val removed: Int, val same: Int) {
    val identical: Boolean get() = added == 0 && removed == 0
}

/** Exact legacy tie break with bounded memory. Oversized comparisons fail
 * rather than pretending that a coarse edit script is a minimal diff. */
internal object TextDiffEngine {
    private const val MAX_LINES = 200_000
    private const val MAX_CELLS = 64_000_000L

    fun lines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val unix = text.replace("\r\n", "\n")
        return (if (unix.endsWith("\n")) unix.dropLast(1) else unix).split("\n")
    }

    private class IndexedLines(private val source: String, private val ends: IntArray) {
        var index = 0
            private set
        fun next(): String? {
            if (index >= ends.size) return null
            val start = if (index == 0) 0 else ends[index - 1]
            var end = ends[index++]
            if (source[end - 1] == '\n') {
                end--
                if (end > start && source[end - 1] == '\r') end--
            }
            return source.substring(start, end)
        }
    }

    internal fun nativeLines(left: String, right: String): List<DiffLine>? {
        val units = left.length.toLong() + right.length
        if (units > 8 * 1024 * 1024) return null
        val input = ByteBuffer.allocate(units.toInt() * 2).order(ByteOrder.LITTLE_ENDIAN)
        input.asCharBuffer().put(left).put(right)
        val raw = NativeTooling.bytes(94, input.array(), left.length) ?: return null
        if (raw.size < 8) return null
        val data = NativeTooling.packet(raw)
        val n = data.int
        val m = data.int
        if (n !in 0..MAX_LINES || m !in 0..(MAX_LINES - n) ||
            data.remaining() !in (4 * (n + m) + maxOf(n, m))..(5 * (n + m))) return null
        fun read(text: String, count: Int): IndexedLines? {
            var previous = 0
            val ends = IntArray(count) {
                val end = data.int
                if (end <= previous || end > text.length || (end < text.length && text[end-1] != '\n')) return null
                previous = end
                end
            }
            if (previous != text.length) return null
            return IndexedLines(text, ends)
        }
        val a = read(left, n) ?: return null
        val b = read(right, m) ?: return null
        val rows = ArrayList<DiffLine>(data.remaining())
        while (data.hasRemaining()) {
            rows += when (data.get().toInt()) {
                0 -> {
                    val line = a.next() ?: return null
                    if (line != b.next()) return null
                    DiffLine(DiffOp.SAME, line, a.index, b.index)
                }
                1 -> DiffLine(DiffOp.ADDED, b.next() ?: return null, null, b.index)
                2 -> DiffLine(DiffOp.REMOVED, a.next() ?: return null, a.index, null)
                else -> return null
            }
        }
        return rows.takeIf { a.index == n && b.index == m }
    }

    fun diff(left: String, right: String, native: Boolean = true): List<DiffLine> {
        if (native && NativeTooling.enabled && left.length.toLong() + right.length >= 1024) {
            nativeLines(left, right)?.let { return it }
        }
        fun count(text: String): Long = if (text.isEmpty()) 0 else
            text.count { it == '\n' }.toLong() + if (text.endsWith("\n")) 0 else 1
        require(count(left) + count(right) <= MAX_LINES) { tr(R.string.compare_text_limit) }
        val a = lines(left); val b = lines(right)
        var prefix = 0
        while (prefix < minOf(a.size,b.size) && a[prefix] == b[prefix]) prefix++
        require((a.size-prefix).toLong() * (b.size-prefix) <= MAX_CELLS) { tr(R.string.compare_text_limit) }
        val ids = HashMap<String,Int>()
        val leftIds = IntArray(a.size) { ids.getOrPut(a[it]) { ids.size } }
        val rightIds = IntArray(b.size) { ids.getOrPut(b[it]) { ids.size } }
        if (native) {
            val packet = ByteBuffer.allocate(8 + (a.size+b.size)*4).order(ByteOrder.LITTLE_ENDIAN)
            packet.putInt(a.size).putInt(b.size)
            for (line in leftIds) packet.putInt(line)
            for (line in rightIds) packet.putInt(line)
            NativeTooling.bytes(NativeTooling.TEXT_DIFF, packet.array())?.let { ops ->
                decode(a,b,ops)?.let { return it }
            }
        }
        return requireNotNull(decode(a,b,jvm(leftIds,rightIds,prefix)))
    }

    private fun decode(a: List<String>, b: List<String>, ops: ByteArray): List<DiffLine>? {
        if (ops.size > a.size+b.size) return null
        val out=ArrayList<DiffLine>(ops.size)
        var i=0; var j=0
        for (op in ops) when (op.toInt()) {
            0 -> { if (i>=a.size || j>=b.size || a[i]!=b[j]) return null; out += DiffLine(DiffOp.SAME,a[i],++i,++j) }
            1 -> { if (j>=b.size) return null; out += DiffLine(DiffOp.ADDED,b[j],null,++j) }
            2 -> { if (i>=a.size) return null; out += DiffLine(DiffOp.REMOVED,a[i],++i,null) }
            else -> return null
        }
        return out.takeIf { i==a.size && j==b.size }
    }

    private fun jvm(left: IntArray, right: IntArray, prefix: Int): ByteArray {
        val a=left.copyOfRange(prefix,left.size); val b=right.copyOfRange(prefix,right.size)
        val out=ByteArray(left.size+right.size)
        var used=prefix
        if (a.isEmpty() || b.isEmpty()) {
            repeat(a.size) { out[used++]=2 }
            repeat(b.size) { out[used++]=1 }
            return out.copyOf(used)
        }
        val cells=a.size*b.size
        val bits=ByteArray((cells+7)/8)
        var next=IntArray(b.size+1)
        var row=IntArray(b.size+1)
        for (i in a.indices.reversed()) {
            row[b.size]=0
            for (j in b.indices.reversed()) {
                if (a[i]==b[j]) row[j]=next[j+1]+1
                else if (next[j]>=row[j+1]) {
                    row[j]=next[j]
                    val bit=i*b.size+j; val pos=bit/8
                    bits[pos]=(bits[pos].toInt() or (1 shl (bit%8))).toByte()
                } else row[j]=row[j+1]
            }
            val temp=next; next=row; row=temp
        }
        var i=0; var j=0
        while (i<a.size && j<b.size) {
            val bit=i*b.size+j
            if (a[i]==b[j]) { out[used++]=0; i++; j++ }
            else if (bits[bit/8].toInt() and (1 shl (bit%8)) != 0) { out[used++]=2; i++ }
            else { out[used++]=1; j++ }
        }
        while (i++<a.size) out[used++]=2
        while (j++<b.size) out[used++]=1
        return out.copyOf(used)
    }
}
