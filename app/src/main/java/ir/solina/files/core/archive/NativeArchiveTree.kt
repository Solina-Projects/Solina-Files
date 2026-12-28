package ir.solina.files.core.archive

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Native path normalization, synthetic folder construction and bulk matching.
 * Only presentation indices cross JNI; extraction continues to validate paths. */
internal object NativeArchiveTree {
    private const val MAX_ITEMS = 250_000
    private const val MAX_PACKET = 32 * 1024 * 1024
    private fun DataOutputStream.path(s: String) { writeInt(s.length); writeChars(s) }
    private fun DataInputStream.path(): String {
        val n = readInt()
        require(n in 1..65535 && n <= available()/2)
        return CharArray(n) { readChar() }.concatToString()
    }
    private fun bounded(names: Iterable<String>): Boolean {
        var size = 8L
        var count = 0
        for (name in names) {
            if (++count > MAX_ITEMS || name.length > 65535) return false
            size += 5 + 2L * name.length
            if (size > MAX_PACKET) return false
        }
        return true
    }
    private fun packet(write: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).use(write) }.toByteArray()

    fun sorted(entries: List<ArchiveEntry>): List<ArchiveEntry> =
        (if (entries.size >= 128 && BuildConfig.NATIVE_TOOLING) ordered(entries) else null)
            ?: entries.sortedWith(compareBy<ArchiveEntry>({ !it.isDirectory }, { it.name.lowercase() }))

    internal fun ordered(entries: List<ArchiveEntry>): List<ArchiveEntry>? {
        if (!bounded(entries.asSequence().map { it.name }.asIterable())) return null
        val keys = entries.map { it.name.lowercase() }
        if (!bounded(keys)) return null
        val data = packet {
            writeInt(entries.size)
            entries.forEachIndexed { index, entry ->
                path(keys[index])
                writeBoolean(entry.isDirectory)
            }
        }
        val raw = NativeBridge.tryToolBytes(87, data) ?: return null
        if (raw.size != entries.size * 4) return null
        val seen = BooleanArray(entries.size)
        return DataInputStream(ByteArrayInputStream(raw)).use { input ->
            List(entries.size) {
                val index = input.readInt()
                if (index !in entries.indices || seen[index]) return null
                seen[index] = true
                entries[index]
            }
        }
    }

    fun build(entries: List<ArchiveEntry>, enabled: Boolean = BuildConfig.NATIVE_TOOLING): LinkedHashMap<String, ArchiveEntry>? {
        if (!enabled || !bounded(entries.asSequence().map { it.path }.asIterable())) return null
        val data = packet {
            writeInt(entries.size)
            for (e in entries) { path(e.path); writeBoolean(e.isDirectory) }
        }
        val raw = NativeBridge.tryToolBytes(49, data) ?: return null
        return DataInputStream(ByteArrayInputStream(raw)).use { input ->
            val count = input.readInt()
            require(count in 0..500_000)
            val rows = LinkedHashMap<String, ArchiveEntry>(count)
            repeat(count) {
                val path = input.path()
                val index = input.readInt()
                val entry = if (index == -1) ArchiveEntry(path, true, 0) else entries[index].copy(path = path)
                require(rows.put(path, entry) == null)
            }
            require(input.read() == -1)
            rows
        }
    }

    fun matching(names: List<String>, selection: Collection<String>, enabled: Boolean = BuildConfig.NATIVE_TOOLING): List<String>? {
        if (!enabled || !bounded(names.asSequence().plus(selection.asSequence()).asIterable())) return null
        val data = packet {
            writeInt(selection.size); selection.forEach { path(it) }
            writeInt(names.size); names.forEach { path(it) }
        }
        val raw = NativeBridge.tryToolBytes(50, data) ?: return null
        return DataInputStream(ByteArrayInputStream(raw)).use { input ->
            val count = input.readInt()
            require(count in 0..names.size)
            var previous = -1
            List(count) {
                val index = input.readInt()
                require(index > previous && index in names.indices)
                previous = index
                names[index]
            }.also { require(input.read() == -1) }
        }
    }
}
