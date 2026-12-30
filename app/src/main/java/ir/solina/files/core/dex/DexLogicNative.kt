package ir.solina.files.core.dex

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Packing/validation for the Rust DEX-logic engine (toolBytes op 106,
 * `native/src/dex_logic.rs`). Every function returns null below its batch
 * threshold, when native tooling is off, or when the reply fails validation;
 * callers then run the original Kotlin code unchanged.
 *
 * Thresholds (batch size at which one packet beats per-item Kotlin work):
 * descriptors/scope/partition 256 classes, snippets 32 hits, dangling
 * 256 references, smali groups 128 files, label filter 128 labels.
 */
internal object DexLogicNative {

    // Coordinator: add `const val DEX_LOGIC = 106` to NativeTooling and use it here.
    private const val OP = ir.solina.files.core.nativebridge.NativeTooling.DEX_LOGIC
    private const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_RECORDS = 250_000

    data class ClassNames(
        val fqcn: String,
        val simpleName: String,
        val packageName: String,
        val smaliFileName: String,
    )

    data class Snippet(val text: String, val start: Int, val end: Int)

    data class Partition(
        val hits: List<List<Int>>,
        val kept: List<List<Int>>,
        val deleted: List<String>,
        val rewritten: List<Int>,
    )

    private class Packer {
        private var size = 0L
        private val strings = ArrayList<String>()
        private val ints = ArrayList<Int>()
        private val kinds = ArrayList<Boolean>() // true = string, false = int

        fun int(value: Int): Packer {
            size += 4
            ints += value
            kinds += false
            return this
        }

        fun string(value: String): Packer {
            size += 4 + 2L * value.length
            strings += value
            kinds += true
            return this
        }

        fun strings(values: List<String>): Packer {
            int(values.size)
            values.forEach { string(it) }
            return this
        }

        fun build(): ByteArray? {
            if (size > MAX_BYTES) return null
            val buffer = ByteBuffer.allocate(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            var si = 0
            var ii = 0
            for (isString in kinds) {
                if (isString) {
                    val value = strings[si++]
                    buffer.putInt(value.length)
                    for (c in value) buffer.putChar(c)
                } else {
                    buffer.putInt(ints[ii++])
                }
            }
            return buffer.array()
        }
    }

    // Flags travel as a single byte, so they are packed by hand, not Packer.
    private fun call(mode: Int, head: ByteArray, packer: Packer): ByteBuffer? {
        if (!NativeTooling.enabled) return null
        val body = packer.build() ?: return null
        if (head.size + body.size > MAX_BYTES) return null
        val raw = NativeTooling.bytes(OP, head + body, mode, 0) ?: return null
        return NativeTooling.packet(raw)
    }

    private fun ByteBuffer.readString(): String {
        val length = int
        require(length in 0..remaining() / 2)
        val chars = CharArray(length) { char }
        return String(chars)
    }

    private fun ByteBuffer.readCount(cap: Int): Int {
        val count = int
        require(count in 0..cap)
        return count
    }

    private fun ByteBuffer.readIndices(limit: Int, increasing: Boolean = false): List<Int> {
        val count = readCount(limit)
        val out = List(count) { int }
        require(out.all { it in 0 until limit })
        if (increasing) require(out.zipWithNext().all { (a, b) -> a < b })
        return out
    }

    fun descriptors(types: List<String>): List<ClassNames>? {
        if (types.size < 256 || types.size > MAX_RECORDS) return null
        val packet = call(0, ByteArray(0), Packer().strings(types)) ?: return null
        return runCatching {
            require(packet.readCount(MAX_RECORDS) == types.size)
            val out = List(types.size) {
                ClassNames(
                    packet.readString(), packet.readString(),
                    packet.readString(), packet.readString(),
                )
            }
            require(!packet.hasRemaining())
            out
        }.getOrNull()
    }

    fun scopeIndices(types: List<String>, pkg: String?): List<Int>? {
        if (types.size < 256 || types.size > MAX_RECORDS) return null
        val head = byteArrayOf(if (pkg == null) 0 else 1)
        val packer = Packer()
        if (pkg != null) packer.string(pkg)
        packer.strings(types)
        val packet = call(1, head, packer) ?: return null
        return runCatching {
            val out = packet.readIndices(types.size, increasing = true)
            require(!packet.hasRemaining())
            out
        }.getOrNull()
    }

    /** Rows are (line text, match start, match end) before formatting. */
    fun snippets(rows: List<Triple<String, Int, Int>>): List<Snippet>? {
        if (rows.size < 32 || rows.size > MAX_RECORDS) return null
        val packer = Packer().int(rows.size)
        for ((text, start, end) in rows) {
            packer.string(text).int(start).int(end)
        }
        val packet = call(2, ByteArray(0), packer) ?: return null
        return runCatching {
            require(packet.readCount(MAX_RECORDS) == rows.size)
            val out = List(rows.size) {
                val start = packet.int
                val end = packet.int
                val text = packet.readString()
                require(start in 0..text.length && end in start..text.length)
                Snippet(text, start, end)
            }
            require(!packet.hasRemaining())
            out
        }.getOrNull()
    }

    fun dangling(
        deleted: Set<String>,
        refs: List<Triple<String, String, String>>,
    ): List<DexDanglingRef>? {
        if (refs.size < 256 || refs.size > 500_000 || deleted.size > MAX_RECORDS) return null
        val packer = Packer().strings(deleted.toList()).int(refs.size)
        for ((candidate, by, kind) in refs) {
            packer.string(candidate).string(by).string(kind)
        }
        val packet = call(3, ByteArray(0), packer) ?: return null
        return runCatching {
            val count = packet.readCount(refs.size)
            val out = List(count) {
                DexDanglingRef(packet.readString(), packet.readString(), packet.readString())
            }
            require(!packet.hasRemaining())
            require(out.distinct().size == out.size)
            out
        }.getOrNull()
    }

    /** Children are (name, path, isDirectory) of the root's immediate entries. */
    fun groups(
        children: List<Triple<String, String, Boolean>>,
        files: List<String>,
    ): List<Pair<String, List<Int>>>? {
        if (files.size < 128 || files.size > MAX_RECORDS || children.size > MAX_RECORDS) {
            return null
        }
        // Flag bytes sit between strings, so this packet is built directly.
        if (!NativeTooling.enabled) return null
        var size = 8L
        for ((name, path, _) in children) size += 9 + 2L * (name.length + path.length)
        for (file in files) size += 4 + 2L * file.length
        if (size > MAX_BYTES) return null
        val buffer = ByteBuffer.allocate(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        fun putString(value: String) {
            buffer.putInt(value.length)
            for (c in value) buffer.putChar(c)
        }
        buffer.putInt(children.size)
        for ((name, path, isDir) in children) {
            putString(name)
            putString(path)
            buffer.put(if (isDir) 1 else 0)
        }
        buffer.putInt(files.size)
        files.forEach { putString(it) }
        val raw = NativeTooling.bytes(OP, buffer.array(), 4, 0) ?: return null
        val packet = NativeTooling.packet(raw)
        return runCatching {
            val count = packet.readCount(children.size + 1)
            val out = List(count) {
                val name = packet.readString()
                val indices = packet.readIndices(files.size)
                require(indices.isNotEmpty() && indices.distinct().size == indices.size)
                require(indices == indices.sortedBy { files[it] })
                name to indices
            }
            require(!packet.hasRemaining())
            out
        }.getOrNull()
    }

    fun partition(wanted: Set<String>, entries: List<List<String>>): Partition? {
        val total = entries.sumOf { it.size }
        if (total < 256 || total > 500_000 || wanted.size > MAX_RECORDS) return null
        if (entries.size > 4096) return null
        val packer = Packer().strings(wanted.toList()).int(entries.size)
        for (entry in entries) packer.strings(entry)
        val packet = call(5, ByteArray(0), packer) ?: return null
        return runCatching {
            require(packet.readCount(4096) == entries.size)
            val hits = ArrayList<List<Int>>()
            val kept = ArrayList<List<Int>>()
            for (entry in entries) {
                val hit = packet.readIndices(entry.size, increasing = true)
                val keep = packet.readIndices(entry.size, increasing = true)
                require(hit.size + keep.size == entry.size)
                require((hit + keep).toSet().size == entry.size)
                require(hit.all { entry[it] in wanted } && keep.none { entry[it] in wanted })
                hits += hit
                kept += keep
            }
            val deletedCount = packet.readCount(total)
            val deleted = List(deletedCount) { packet.readString() }
            require(deleted.all { it in wanted })
            require(deleted == deleted.sortedBy { DexClass(it).fqcn })
            val rewritten = packet.readIndices(entries.size, increasing = true)
            require(rewritten == entries.indices.filter { hits[it].isNotEmpty() })
            require(!packet.hasRemaining())
            Partition(hits, kept, deleted, rewritten)
        }.getOrNull()
    }

    fun labelIndices(labels: List<String>, filter: String): List<Int>? {
        if (labels.size < 128 || labels.size > MAX_RECORDS) return null
        val packet = call(6, ByteArray(0), Packer().string(filter).strings(labels))
            ?: return null
        return runCatching {
            val out = packet.readIndices(labels.size, increasing = true)
            require(!packet.hasRemaining())
            out
        }.getOrNull()
    }
}
