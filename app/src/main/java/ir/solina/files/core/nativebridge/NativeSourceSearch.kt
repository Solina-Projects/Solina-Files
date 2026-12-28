package ir.solina.files.core.nativebridge

import ir.solina.files.core.dex.DexClass
import ir.solina.files.core.res.ArscResource
import java.nio.ByteBuffer

/** Read-only UTF-16 ranges for the DEX, Smali and Android resource viewers. */
internal object NativeSourceSearch {
    private const val LIMIT = 24 * 1024 * 1024
    private fun ByteBuffer.text(s: String) {
        putInt(s.length)
        asCharBuffer().put(s)
        position(position() + s.length * 2)
    }

    private fun size(s: String) = 4L + s.length * 2L

    private fun eligible(query: String, exact: Boolean) = NativeTooling.enabled && query.length <= 4096 &&
        (exact || query.all { it.code < 128 || it.code in 0x600..0x6ff || it.code in 0x200c..0x200d })

    private fun flags(exact: Boolean, whole: Boolean) = (if (exact) 1 else 0) or (if (whole) 2 else 0)

    data class SourceHit(val line: Int, val from: Int, val until: Int, val start: Int, val end: Int)

    fun lines(source: String, query: String, mode: Int, exact: Boolean, whole: Boolean): List<SourceHit>? {
        if (!eligible(query, exact) || query.isEmpty() || source.length > 4_000_000) return null
        val data = ByteArray((size(source) + size(query)).toInt())
        NativeTooling.packet(data).apply { text(query); text(source) }
        val raw = NativeTooling.bytes(81, data, mode, flags(exact, whole)) ?: return null
        if (raw.size % 20 != 0 || raw.size / 20 > 100_001) return null
        val packet = NativeTooling.packet(raw)
        var previous = 0
        return List(raw.size / 20) {
            val hit = SourceHit(packet.int, packet.int, packet.int, packet.int, packet.int)
            if (hit.line <= previous || hit.from < 0 || hit.until !in hit.from..source.length ||
                hit.start < 0 || hit.end <= hit.start || hit.end > hit.until - hit.from) return null
            previous = hit.line
            hit
        }
    }

    data class ClassHit(val index: Int, val name: String, val start: Int, val end: Int)

    fun classes(scope: List<DexClass>, query: String, exact: Boolean, whole: Boolean, limit: Int): List<ClassHit>? {
        if (!eligible(query, exact) || query.isEmpty() || scope.size > 250_000 || limit !in 1..100_000) return null
        var length = size(query) + 4
        val names = scope.map {
            val name = it.fqcn
            length += size(name)
            if (length > LIMIT) return null
            name
        }
        val data = ByteArray(length.toInt())
        NativeTooling.packet(data).apply {
            text(query)
            putInt(scope.size)
            for (name in names) text(name)
        }
        val raw = NativeTooling.bytes(82, data, flags(exact, whole), limit) ?: return null
        if (raw.size % 12 != 0 || raw.size / 12 > limit + 1) return null
        val packet = NativeTooling.packet(raw)
        var last = -1
        return List(raw.size / 12) {
            val index = packet.int
            val start = packet.int
            val end = packet.int
            if (index <= last || index !in names.indices || start < 0 || end <= start || end > names[index].length) return null
            last = index
            ClassHit(index, names[index], start, end)
        }
    }

    fun resources(rows: Collection<ArscResource>, type: String?, query: String): List<ArscResource>? {
        val q = query.trim()
        if (!eligible(q, false) || rows.size > 250_000) return null
        var length = size(q) + size(type.orEmpty()) + 4
        var count = 0L
        if (length > LIMIT) return null
        for (row in rows) {
            count += row.values.size
            if (count > 1_000_000) return null
            length += 8 + size(row.type) + size(row.name) + row.values.sumOf { size(it.text) }
            if (length > LIMIT) return null
        }
        val data = ByteArray(length.toInt())
        val stable = rows.toList()
        NativeTooling.packet(data).apply {
            text(q)
            text(type.orEmpty())
            putInt(stable.size)
            for (row in stable) {
                putInt(row.id)
                text(row.type)
                text(row.name)
                putInt(row.values.size)
                for (value in row.values) text(value.text)
            }
        }
        val raw = NativeTooling.bytes(83, data, if (type == null) 0 else 1) ?: return null
        if (raw.size % 4 != 0 || raw.size / 4 > stable.size) return null
        val packet = NativeTooling.packet(raw)
        var last = -1
        return List(raw.size / 4) {
            val index = packet.int
            if (index !in stable.indices || index <= last) return null
            last = index
            stable[index]
        }
    }
}
