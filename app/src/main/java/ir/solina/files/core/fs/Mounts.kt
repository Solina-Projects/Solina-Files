package ir.solina.files.core.fs

import ir.solina.files.core.nativebridge.NativeTooling
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class MountEntry(val device: String, val point: String, val type: String, val options: List<String>) {
    val readOnly: Boolean get() = "ro" in options
}

object Mounts {
    val SYSTEM_POINTS = setOf("/", "/system", "/system_ext", "/vendor", "/product", "/odm", "/oem", "/system_root")

    private val READ_ONLY_TYPES = setOf("erofs", "squashfs", "iso9660")

    // toolBytes op 97 (native/src/mounts.rs). Coordinator may move this
    // constant into NativeTooling alongside the dispatch entry.
    private const val OP_MOUNTS = ir.solina.files.core.nativebridge.NativeTooling.MOUNTS

    // /proc/self/mounts is typically tens of KB / hundreds of entries:
    // parse goes native at 16K chars, entry scans at 64 entries. The O(1)
    // helpers (canRemountRw/isReadOnlyType/remountCommand) stay Kotlin —
    // a packet round-trip would cost more than the set lookup / string
    // build (the Rust engine still implements them, sub-ops 3/4/5/6).
    // Any null/malformed native result falls back to the original code.
    private const val MIN_NATIVE_TEXT = 16_384
    private const val MIN_NATIVE_ENTRIES = 64

    fun parse(text: String): List<MountEntry> = nativeParse(text) ?: parseKt(text)

    private fun parseKt(text: String): List<MountEntry> = text.lineSequence().mapNotNull { line ->
        val f = line.trim().split(Regex("\\s+"))
        if (f.size < 4) null else MountEntry(unescape(f[0]), unescape(f[1]), f[2], f[3].split(','))
    }.toList()

    private fun unescape(s: String): String = s.replace(Regex("\\\\([0-7]{3})")) { it.groupValues[1].toInt(8).toChar().toString() }

    fun mountOf(file: File, entries: List<MountEntry>): MountEntry? =
        mountOf(runCatching { file.canonicalPath }.getOrDefault(file.absolutePath), entries)

    fun readOnly(folder: File, entries: List<MountEntry>, viaRoot: Boolean): Boolean {
        nativeReadOnly(folder, entries, viaRoot)?.let { return it }
        val m = mountOf(folder, entries)
        val roFileSystem = m != null && m.readOnly && m.type !in STORAGE_VIEWS
        return roFileSystem || (!viaRoot && !folder.canWrite())
    }

    private val STORAGE_VIEWS = setOf("fuse", "fuseblk", "sdcardfs", "esdfs")

    fun mountOf(path: String, entries: List<MountEntry>): MountEntry? {
        nativeMountIndex(path, entries)?.let { return if (it < 0) null else entries[it] }
        return mountOfKt(path, entries)
    }

    private fun mountOfKt(path: String, entries: List<MountEntry>): MountEntry? {
        val p = path.trimEnd('/').ifEmpty { "/" }
        return entries.asReversed()
            .filter { m -> m.point == "/" || p == m.point || p.startsWith(m.point.trimEnd('/') + "/") }
            .maxByOrNull { it.point.length }
    }

    fun canRemountRw(m: MountEntry): Boolean = m.point in SYSTEM_POINTS && m.type !in READ_ONLY_TYPES

    fun isReadOnlyType(m: MountEntry): Boolean = m.type in READ_ONLY_TYPES

    fun remountCommand(m: MountEntry, writable: Boolean): String =
        "mount -o ${if (writable) "rw" else "ro"},remount ${shellQuote(m.point)}"

    private fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    // ---- Native adapter (op 97) ----
    // Kotlin supplies the canonical path, canWrite and viaRoot facts.
    // Parse falls back if the text contains non-breaking spaces
    // (U+00A0/U+2007/U+202F): those are the only chars where Kotlin
    // trim() could differ from the Character.isWhitespace set the Rust
    // engine implements, so exactness never depends on that detail.

    private class Packet {
        private val out = ByteArrayOutputStream()
        fun int(v: Int) {
            out.write(v)
            out.write(v shr 8)
            out.write(v shr 16)
            out.write(v shr 24)
        }
        fun str(s: String) {
            int(s.length)
            for (c in s) {
                out.write(c.code)
                out.write(c.code shr 8)
            }
        }
        fun entries(entries: List<MountEntry>) {
            int(entries.size)
            for (e in entries) {
                str(e.point)
                str(e.type)
                int(e.options.size)
                e.options.forEach { str(it) }
            }
        }
        fun bytes(): ByteArray = out.toByteArray()
    }

    private class Cursor(bytes: ByteArray) {
        private val buf: ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun int(): Int = buf.int
        fun str(): String {
            val n = buf.int
            require(n in 0..8_000_000 && buf.remaining() >= n * 2)
            return String(CharArray(n) { buf.short.toInt().toChar() })
        }
        fun done(): Boolean = buf.remaining() == 0
    }

    private fun nativeParse(text: String): List<MountEntry>? {
        if (text.length < MIN_NATIVE_TEXT || !NativeTooling.enabled) return null
        if (text.any { it == '\u00A0' || it == '\u2007' || it == '\u202F' }) return null
        val packet = Packet().apply { str(text) }
        val result = NativeTooling.bytes(OP_MOUNTS, packet.bytes(), subOpParse) ?: return null
        return runCatching {
            val cursor = Cursor(result)
            val count = cursor.int()
            require(count in 0..100_000)
            val entries = List(count) {
                val device = cursor.str()
                val point = cursor.str()
                val type = cursor.str()
                val optionCount = cursor.int()
                require(optionCount in 0..4_096)
                MountEntry(device, point, type, List(optionCount) { cursor.str() })
            }
            require(cursor.done())
            entries
        }.getOrNull()
    }

    private fun entriesPacket(path: String, entries: List<MountEntry>): ByteArray? {
        var units = path.length.toLong()
        for (e in entries) {
            units += e.point.length + e.type.length
            for (o in e.options) units += o.length
        }
        if (units > 4_000_000) return null
        return Packet().apply {
            entries(entries)
            str(path)
        }.bytes()
    }

    private fun nativeMountIndex(path: String, entries: List<MountEntry>): Int? {
        if (entries.size < MIN_NATIVE_ENTRIES || !NativeTooling.enabled) return null
        val packet = entriesPacket(path, entries) ?: return null
        val result = NativeTooling.bytes(OP_MOUNTS, packet, subOpMountOf) ?: return null
        return runCatching {
            val cursor = Cursor(result)
            val index = cursor.int()
            require(cursor.done() && (index == -1 || index in entries.indices))
            index
        }.getOrNull()
    }

    private fun nativeReadOnly(folder: File, entries: List<MountEntry>, viaRoot: Boolean): Boolean? {
        if (entries.size < MIN_NATIVE_ENTRIES || !NativeTooling.enabled) return null
        val path = runCatching { folder.canonicalPath }.getOrDefault(folder.absolutePath)
        val packet = entriesPacket(path, entries) ?: return null
        val flags = (if (viaRoot) 1 else 0) or (if (folder.canWrite()) 2 else 0)
        val result = NativeTooling.bytes(OP_MOUNTS, packet, subOpReadOnly, flags) ?: return null
        return runCatching {
            val cursor = Cursor(result)
            val flag = cursor.int()
            val index = cursor.int()
            require(cursor.done() && flag in 0..1 && (index == -1 || index in entries.indices))
            flag == 1
        }.getOrNull()
    }

    private const val subOpParse = 0
    private const val subOpMountOf = 1
    private const val subOpReadOnly = 2
}
