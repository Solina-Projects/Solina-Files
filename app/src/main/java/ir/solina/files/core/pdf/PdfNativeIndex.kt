package ir.solina.files.core.pdf

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object PdfNativeIndex {
    const val MAX_ROWS = 1_000_000
    data class Row(val number: Int, val kind: Int, val second: Long, val third: Long)
    data class RepairRow(val offset: Int, val number: Int, val generation: Int)
    data class Repair(val rows: List<RepairRow>, val trailers: List<Int>)

    fun startOffset(tail: ByteArray): Long? =
        NativeTooling.bytes(NativeTooling.PDF_START_OFFSET, tail)?.takeIf { it.size == 8 }
            ?.let { NativeTooling.packet(it).long.takeIf { value -> value >= 0 } }

    fun objectPairs(data: ByteArray, first: Int, count: Int): Pair<IntArray, IntArray>? {
        if (!NativeTooling.enabled || first !in 0 until data.size || first > 8 * 1024 * 1024 ||
            count !in 1..MAX_ROWS || count > first / 3) return null
        val raw = NativeTooling.bytes(NativeTooling.PDF_OBJECT_PAIRS, data.copyOf(first), count, data.size - first) ?: return null
        if (raw.size != count * 8) return null
        val packet = NativeTooling.packet(raw)
        val numbers = IntArray(count)
        val offsets = IntArray(count)
        for (i in numbers.indices) {
            numbers[i] = packet.int
            offsets[i] = packet.int
            if (numbers[i] < 0 || offsets[i] !in 0 until data.size - first) return null
        }
        return numbers to offsets
    }

    class TableBatch(val consumed: Int, val rows: ByteBuffer)

    fun table(data: ByteArray, count: Int): TableBatch? {
        if (count !in 1..8192) return null
        val raw = NativeTooling.bytes(NativeTooling.PDF_TABLE_ROWS, data, count) ?: return null
        if (raw.size != 4 + count * 12) return null
        val packet = NativeTooling.packet(raw)
        val consumed = packet.int
        if (consumed !in 1..data.size) return null
        return TableBatch(consumed, packet)
    }

    fun stream(widths: List<Int>, index: List<Int>, data: ByteArray): List<Row>? {
        if (!NativeTooling.enabled || widths.size != 3 || index.size % 2 != 0 ||
            index.size > MAX_ROWS * 2 || data.size.toLong() + 16 + index.size.toLong() * 4 > 32L * 1024 * 1024) return null
        val input = ByteBuffer.allocate(16 + index.size * 4 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        widths.forEach { input.putInt(it) }
        input.putInt(index.size / 2)
        index.forEach { input.putInt(it) }
        input.put(data)
        val raw = NativeTooling.bytes(NativeTooling.PDF_XREF, input.array()) ?: return null
        return runCatching {
            require(raw.size % 24 == 0 && raw.size / 24 <= MAX_ROWS)
            val p = NativeTooling.packet(raw)
            List(raw.size / 24) {
                val n = p.int
                val type = p.int
                val second = p.long
                val third = p.long
                require(n > 0 && type in 0..2)
                if (type == 1) require(second >= 0 && third in 0..Int.MAX_VALUE.toLong())
                if (type == 2) require(second in 0..Int.MAX_VALUE.toLong() && third in 0..Int.MAX_VALUE.toLong())
                Row(n, type, second, third)
            }
        }.getOrNull()
    }

    fun repair(data: ByteArray, limit: Int): Repair? {
        val raw = NativeTooling.bytes(NativeTooling.PDF_REPAIR, data, limit) ?: return null
        return runCatching {
            val p = NativeTooling.packet(raw)
            val count = p.int
            val trailers = p.int
            require(count in 0..MAX_ROWS && trailers in 0..MAX_ROWS &&
                p.remaining().toLong() == 12L * count + 4L * trailers)
            val rows = List(count) {
                RepairRow(p.int, p.int, p.int).also {
                    require(it.offset in 0 until limit && it.number > 0 && it.generation >= 0)
                }
            }
            Repair(rows, List(trailers) { p.int.also { require(it in 0 until limit) } })
        }.getOrNull()
    }

    fun classic(offsets: LongArray): ByteArray? {
        if (!NativeTooling.enabled || offsets.size > MAX_ROWS) return null
        val p = ByteBuffer.allocate(offsets.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        offsets.forEach { p.putLong(it) }
        return NativeTooling.bytes(NativeTooling.PDF_XREF_WRITE, p.array())
            ?.takeIf { it.size == offsets.size * 20 }
    }
}
