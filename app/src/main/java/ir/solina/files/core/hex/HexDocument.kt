package ir.solina.files.core.hex

import java.io.Closeable
import java.util.TreeMap
import ir.solina.files.core.nativebridge.NativeTooling

class HexDocument(
    private val source: ByteSource,
    private val pageSize: Int = 4096,
    maxCachedPages: Int = 512,
    private val native: Boolean = true,
) : Closeable {

    private class Edit(val offset: Long, val before: ByteArray, val after: ByteArray)

    private val lock = Any()
    private val overlay = TreeMap<Long, Byte>()
    private val undoStack = ArrayDeque<Edit>()
    private val redoStack = ArrayDeque<Edit>()
    private val pages = object : LinkedHashMap<Long, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
            size > maxCachedPages
    }

    val size: Long get() = source.size
    val isWritable: Boolean get() = source.isWritable
    val isDirty: Boolean get() = synchronized(lock) { overlay.isNotEmpty() }
    val canUndo: Boolean get() = synchronized(lock) { undoStack.isNotEmpty() }
    val canRedo: Boolean get() = synchronized(lock) { redoStack.isNotEmpty() }
    val modifiedCount: Int get() = synchronized(lock) { overlay.size }

    fun isModified(offset: Long): Boolean = synchronized(lock) { overlay.containsKey(offset) }

    fun modifiedOffsets(from: Long, toExclusive: Long): Set<Long> = synchronized(lock) {
        if (toExclusive <= from) emptySet() else overlay.subMap(from, true, toExclusive, false).keys.toSet()
    }

    fun read(offset: Long, length: Int): ByteArray {
        synchronized(lock) {
            val total = source.size
            if (offset < 0 || offset >= total || length <= 0) return ByteArray(0)
            val len = minOf(length.toLong(), total - offset).toInt()
            val out = readOriginal(offset, len)
            val filled = out.size
            if (filled == 0) return out
            for ((k, v) in overlay.subMap(offset, true, offset + filled - 1, true)) {
                out[(k - offset).toInt()] = v
            }
            return out
        }
    }

    fun write(offset: Long, bytes: ByteArray): Boolean {
        synchronized(lock) {
            val total = source.size
            if (bytes.isEmpty() || offset < 0 || offset > total || bytes.size.toLong() > total - offset) return false
            val before = read(offset, bytes.size)
            if (before.size != bytes.size) return false
            if (before.contentEquals(bytes)) return true
            applyRaw(offset, bytes)
            undoStack.addLast(Edit(offset, before, bytes.copyOf()))
            redoStack.clear()
            return true
        }
    }

    fun undo(): Long? {
        synchronized(lock) {
            val e = undoStack.removeLastOrNull() ?: return null
            applyRaw(e.offset, e.before)
            redoStack.addLast(e)
            return e.offset
        }
    }

    fun redo(): Long? {
        synchronized(lock) {
            val e = redoStack.removeLastOrNull() ?: return null
            applyRaw(e.offset, e.after)
            undoStack.addLast(e)
            return e.offset
        }
    }

    fun save(): Int {
        synchronized(lock) {
            if (overlay.isEmpty()) return 0
            val entries = overlay.entries.toList()
            val plan = if (native && entries.size >= 4096) HexEditNative.runs(entries) else null
            if (plan != null) {
                for (run in plan) source.write(run.offset, run.bytes)
                val count = entries.size
                overlay.clear()
                pages.clear()
                return count
            }
            var written = 0
            var i = 0
            while (i < entries.size) {
                var j = i
                while (j + 1 < entries.size && entries[j + 1].key == entries[j].key + 1) j++
                val run = ByteArray(j - i + 1) { entries[i + it].value }
                source.write(entries[i].key, run)
                written += run.size
                i = j + 1
            }
            overlay.clear()
            pages.clear()
            return written
        }
    }

    fun find(pattern: ByteArray, from: Long, forward: Boolean): Long {
        synchronized(lock) {
            if (pattern.isEmpty()) return -1
            if (overlay.isEmpty()) {
                return if (forward) source.indexOf(pattern, from) else source.lastIndexOf(pattern, from)
            }
            val total = source.size
            return if (forward) {
                ChunkedSearch.indexOf(total, pattern, from) { o, l -> read(o, l) }
            } else {
                ChunkedSearch.lastIndexOf(total, pattern, from) { o, l -> read(o, l) }
            }
        }
    }

    fun replaceAll(pattern: ByteArray, replacement: ByteArray, limit: Int = Int.MAX_VALUE): Int {
        require(pattern.size == replacement.size) { "Replacement must be the same length in overwrite mode" }
        synchronized(lock) {
            if (pattern.isEmpty() || limit <= 0) return 0
            val total = size
            if (native && NativeTooling.enabled && total in 1024L..HexEditNative.MAX_SNAPSHOT.toLong() &&
                pattern.size <= HexEditNative.MAX_SNAPSHOT) {
                val snapshot = read(0, total.toInt())
                if (snapshot.size.toLong() == total) {
                    val hits = HexEditNative.matches(snapshot, pattern, limit)
                    if (hits != null) {
                        var count = 0
                        for (hit in hits) {
                            if (!write(hit.toLong(), replacement)) break
                            count++
                        }
                        return count
                    }
                }
            }
            var count = 0
            var pos = 0L
            while (count < limit) {
                val hit = find(pattern, pos, forward = true)
                if (hit < 0) break
                if (!write(hit, replacement)) break
                count++
                pos = hit + pattern.size
            }
            return count
        }
    }

    override fun close() = source.close()

    private fun page(index: Long): ByteArray =
        pages.getOrPut(index) { source.read(index * pageSize, pageSize) }

    private fun readOriginal(offset: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        var filled = 0
        while (filled < len) {
            val abs = offset + filled
            val page = page(abs / pageSize)
            val inPage = (abs % pageSize).toInt()
            if (inPage >= page.size) break
            val n = minOf(len - filled, page.size - inPage)
            System.arraycopy(page, inPage, out, filled, n)
            filled += n
        }
        return if (filled < len) out.copyOf(filled) else out
    }

    private fun sourceByte(offset: Long): Byte? {
        val page = page(offset / pageSize)
        val i = (offset % pageSize).toInt()
        return if (i < page.size) page[i] else null
    }

    private fun applyRaw(offset: Long, bytes: ByteArray) {
        val mask = if (native && NativeTooling.enabled && bytes.size in 1024..HexEditNative.MAX_SNAPSHOT) {
            val base = readOriginal(offset, bytes.size)
            if (base.size == bytes.size) HexEditNative.delta(base, bytes) else null
        } else null
        for (i in bytes.indices) {
            val abs = offset + i
            val differs = if (mask != null) (mask[i / 8].toInt() and (1 shl (i % 8))) != 0 else sourceByte(abs) != bytes[i]
            if (differs) overlay[abs] = bytes[i] else overlay.remove(abs)
        }
    }
}
