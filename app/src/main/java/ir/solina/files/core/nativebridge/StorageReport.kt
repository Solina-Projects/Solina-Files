package ir.solina.files.core.nativebridge

import ir.solina.files.core.model.FileItem
import java.nio.ByteBuffer

internal class StorageReport<K>(
    val files: List<FileItem>,
    val folders: List<FileItem>,
    val old: List<FileItem>,
    val partial: List<FileItem>,
    val total: Long,
    val largeCount: Int,
    val categories: List<Triple<K, List<FileItem>, Long>>,
) {
    companion object {
        // Each end is the exclusive file position after visiting one directory.
        fun subtreeSizes(
            directories: List<FileItem>, files: List<FileItem>, first: Int, ends: List<Int>,
        ): LongArray? {
            if (first !in 0..files.size || ends.size != directories.size) return null
            val count = files.size - first
            if (count.toLong() + directories.size > 250_000) return null
            val ids = HashMap<String, Int>(directories.size)
            directories.forEachIndexed { index, folder ->
                if (ids.put(folder.path, index + 1) != null) return null
            }
            val packet = ByteBuffer.allocate(8 + 8 * (directories.size + count))
            packet.putInt(directories.size).putInt(count)
            var cursor = first
            directories.forEachIndexed { index, folder ->
                val end = ends[index]
                if (end !in cursor..files.size) return null
                val parent = folder.parentPath?.let { ids[it] } ?: 0
                packet.putInt(parent).putInt(end - cursor)
                while (cursor < end) packet.putLong(files[cursor++].size)
            }
            if (cursor != files.size) return null
            val raw = NativeBridge.tryToolBytes(93, packet.array()) ?: return null
            if (raw.size != directories.size * 8) return null
            val data = ByteBuffer.wrap(raw)
            return LongArray(directories.size) { data.long.also { if (it < 0) return null } }
        }

        fun <K : Enum<K>> analyze(
            files: List<FileItem>, folders: List<FileItem>, cutoff: Long,
            kind: (FileItem) -> K, interrupted: (FileItem) -> Boolean,
        ): StorageReport<K>? {
            if (files.size.toLong() + folders.size > 250_000) return null
            val packet = ByteBuffer.allocate(16 + files.size * 18 + folders.size * 8)
            packet.putInt(files.size).putInt(folders.size).putLong(cutoff)
            val kinds = files.map(kind)
            files.forEachIndexed { index, item ->
                val code = kinds[index].ordinal
                if (code > 255) return null
                packet.putLong(item.size).putLong(item.lastModified).put(code.toByte())
                packet.put(if (interrupted(item)) 1.toByte() else 0.toByte())
            }
            for (folder in folders) packet.putLong(folder.size)
            val raw = NativeBridge.tryToolBytes(92, packet.array()) ?: return null
            val data = ByteBuffer.wrap(raw)
            if (data.remaining() < 32) return null
            val total = data.long
            val large = data.int
            if (total < 0 || large !in 0..files.size) return null
            fun take(rows: List<FileItem>, seen: BooleanArray = BooleanArray(rows.size)): List<FileItem>? {
                if (data.remaining() < 4) return null
                val count = data.int
                if (count !in 0..minOf(rows.size, data.remaining() / 4)) return null
                return List(count) {
                    val id = data.int
                    if (id !in rows.indices || seen[id]) return null
                    seen[id] = true
                    rows[id]
                }
            }
            val sorted = take(files) ?: return null
            val dirs = take(folders) ?: return null
            if (sorted.size != files.size || dirs.size != folders.size) return null
            val old = take(files) ?: return null
            val partial = take(files) ?: return null
            if (data.remaining() < 4) return null
            val count = data.int
            if (count !in 0..minOf(files.size, 256)) return null
            val seen = BooleanArray(files.size)
            val groups = List(count) {
                if (data.remaining() < 16) return null
                val bytes = data.long
                val first = data.getInt(data.position() + 4)
                val members = take(files, seen) ?: return null
                if (members.isEmpty() || bytes < 0) return null
                Triple(kinds[first], members, bytes)
            }
            if (data.hasRemaining() || seen.any { !it }) return null
            return StorageReport(sorted, dirs, old, partial, total, large, groups)
        }
    }
}
