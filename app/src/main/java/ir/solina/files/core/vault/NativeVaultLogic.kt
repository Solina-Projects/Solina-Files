package ir.solina.files.core.vault

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Kotlin side of toolBytes op 107 (native/src/vault_logic.rs): bounded pure
 * vault logic over entry metadata only. Never carries keys, passwords or
 * file contents. Packet and output buffers hold vault paths/origins, so
 * both are wiped after every call.
 *
 * Threshold: row-based plans run natively only at [MIN_NATIVE_ROWS] entries
 * or more — below that, copying every path into a packet (and the extra
 * plaintext copy that creates) costs more than the Kotlin TreeMap work.
 * Single-item checks with no entry copy (blob header arithmetic, long-path
 * normalisation) always try native. Any null/malformed native result means
 * the caller runs the original Kotlin implementation unchanged; a non-zero
 * status is a domain result the caller maps to the original exception.
 */
internal object NativeVaultLogic {
    // Coordinator: add VAULT_LOGIC = 107 to NativeTooling and dispatch
    // 107 => crate::vault_logic::process(data, a, b) in tooling.rs.
    private const val OP_VAULT_LOGIC = ir.solina.files.core.nativebridge.NativeTooling.VAULT_LOGIC
    const val MIN_NATIVE_ROWS = 32
    const val MIN_NATIVE_NAMES = 32
    const val MIN_NATIVE_OPENED = 16
    const val MIN_NATIVE_PATH = 128
    private const val MAX_ROWS = 50_000
    private const val MAX_UNITS = 4_000_000
    private const val MAX_TEXT = 16_384

    data class Summary(val status: Int, val files: Int, val folders: Int,
        val bytes: Long, val largest: Long, val maxDepth: Int, val latestModified: Long)
    data class IndexPlan(val status: Int, val indices: List<Int>)
    data class RenamePlan(val status: Int, val from: String, val to: String,
        val moved: List<Pair<Int, String>>)
    data class PathPlan(val status: Int, val path: String, val indices: List<Int>)
    data class WritePlan(val status: Int, val path: String, val oldIndex: Int,
        val added: Long, val modified: Long, val origin: String?)
    data class NormalizeResult(val path: String, val name: String, val parent: String,
        val depth: Int, val breadcrumbs: List<String>)
    data class BlobResult(val ok: Boolean, val expectedLength: Long,
        val chunks: Long, val chunkLog2: Int)
    data class LoadPlan(val status: Int, val keep: Set<String>)
    data class RestoreItem(val index: Int, val emptyDir: Boolean,
        val wanted: String, val name: String)
    data class RestorePlan(val status: Int, val top: String, val items: List<RestoreItem>,
        val totalBytes: Long, val totalFiles: Int, val deleteDirs: List<Int>)
    data class ImportPlan(val status: Int, val dir: String, val target: String?)

    private class PacketLimit : Exception()

    // Wipe the previous backing array on growth, including failed builds.
    private class Scratch {
        private var buf = ByteArray(256)
        private var used = 0
        private fun reserve(count: Int) {
            if (count > 32 * 1024 * 1024 - used) throw PacketLimit()
            if (used + count <= buf.size) return
            val previous = buf
            buf = previous.copyOf(maxOf(used + count, (previous.size * 2).coerceAtMost(32 * 1024 * 1024)))
            previous.fill(0)
        }
        fun write(value: Int) {
            reserve(1)
            buf[used++] = value.toByte()
        }
        fun write(value: ByteArray) {
            reserve(value.size)
            value.copyInto(buf, used)
            used += value.size
        }
        fun toByteArray() = buf.copyOf(used)
        fun clear() = buf.fill(0)
    }

    private class Packet {
        private val out = Scratch()
        fun clear() = out.clear()
        fun u8(v: Int) = out.write(v)
        fun u32(v: Int) { for (i in 0..3) out.write(v ushr (8 * i)) }
        fun i32(v: Int) = u32(v)
        fun i64(v: Long) { for (i in 0..7) out.write((v ushr (8 * i)).toInt()) }
        fun string(s: String) {
            u32(s.length)
            for (c in s) { out.write(c.code); out.write(c.code ushr 8) }
        }
        fun optString(s: String?) {
            if (s == null) i32(-1) else { i32(s.length); for (c in s) { out.write(c.code); out.write(c.code ushr 8) } }
        }
        fun raw(b: ByteArray) = out.write(b)
        fun rows(rows: List<VaultEntry>) {
            u32(rows.size)
            for (r in rows) {
                string(r.path); u8(if (r.dir) 1 else 0); optString(r.blob)
                i64(r.size); i64(r.modified); i64(r.added); optString(r.origin)
            }
        }
        fun bytes(): ByteArray = out.toByteArray()
    }

    private class Cursor(private val buf: ByteBuffer) {
        fun u8(): Int = buf.get().toInt() and 0xFF
        fun u32(): Int = buf.int
        fun i32(): Int = buf.int
        fun i64(): Long = buf.long
        fun string(): String {
            val n = buf.int
            require(n in 0..MAX_TEXT + 4096 && n <= buf.remaining() / 2)
            val chars = CharArray(n) { buf.short.toInt().toChar() }
            return String(chars)
        }
        fun optString(): String? {
            val n = buf.int
            if (n == -1) return null
            require(n in 0..MAX_TEXT + 4096 && n <= buf.remaining() / 2)
            val chars = CharArray(n) { buf.short.toInt().toChar() }
            return String(chars)
        }
        fun indices(maxExclusive: Int): List<Int> {
            val n = buf.int
            require(n in 0..MAX_ROWS && n <= buf.remaining() / 4)
            val out = List(n) { buf.int }
            require(out.all { it in 0 until maxExclusive } && out.toSet().size == out.size)
            return out
        }
        fun done() = require(!buf.hasRemaining())
    }

    private fun rowsFit(rows: List<VaultEntry>): Boolean {
        if (rows.size > MAX_ROWS) return false
        var units = 0L
        for (r in rows) {
            units += r.path.length + (r.blob?.length ?: 0) + (r.origin?.length ?: 0)
            if (units > MAX_UNITS) return false
        }
        return true
    }

    private fun <T> call(subOp: Int, b: Int = 0, build: Packet.() -> Unit,
        parse: Cursor.() -> T): T? {
        if (!NativeTooling.enabled) return null
        val builder = Packet()
        val packet = try {
            builder.apply(build).bytes()
        } catch (_: PacketLimit) {
            return null
        } finally {
            builder.clear()
        }
        val output = try {
            NativeTooling.bytes(OP_VAULT_LOGIC, packet, subOp, b)
        } finally {
            packet.fill(0)
        } ?: return null
        return try {
            val cursor = Cursor(ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN))
            val result = cursor.parse()
            cursor.done()
            result
        } catch (_: Exception) {
            null
        } finally {
            output.fill(0)
        }
    }

    fun summary(rows: List<VaultEntry>, path: String?): Summary? {
        if (!rowsFit(rows)) return null
        return call(1, build = {
            rows(rows); u8(if (path == null) 0 else 1); if (path != null) string(path)
        }) {
            val status = u32(); require(status in 0..1)
            if (status != 0) Summary(status, 0, 0, 0, 0, 0, 0)
            else Summary(0, u32(), u32(), i64(), i64(), u32(), i64())
        }?.takeIf { it.status == 1 || (it.files >= 0 && it.folders >= 0 &&
            it.files + it.folders <= rows.size && it.bytes >= 0) }
    }

    private fun indexPlan(subOp: Int, rows: List<VaultEntry>, path: String): IndexPlan? {
        if (!rowsFit(rows)) return null
        return call(subOp, build = { rows(rows); string(path) }) {
            val status = u32(); require(status in 0..1)
            IndexPlan(status, if (status == 0) indices(rows.size) else emptyList())
        }
    }

    fun list(rows: List<VaultEntry>, path: String): IndexPlan? = indexPlan(2, rows, path)
    fun tree(rows: List<VaultEntry>, path: String): IndexPlan? = indexPlan(3, rows, path)

    /** status 0 found (indices[0]), 1 root, 2 absent. */
    fun stat(rows: List<VaultEntry>, path: String): IndexPlan? {
        if (!rowsFit(rows)) return null
        return call(4, build = { rows(rows); string(path) }) {
            val status = u32(); require(status in 0..2)
            IndexPlan(status, if (status == 0) listOf(u32()) else emptyList())
        }?.takeIf { it.status != 0 || it.indices.single() in rows.indices }
    }

    fun rename(rows: List<VaultEntry>, from: String, to: String): RenamePlan? {
        if (!rowsFit(rows)) return null
        return call(5, build = { rows(rows); string(from); string(to) }) {
            val status = u32(); require(status in 0..6); val f = string(); val t = string()
            val moved = if (status == 0) {
                val n = u32(); require(n in 1..rows.size)
                List(n) { u32() to string() }
            } else emptyList()
            RenamePlan(status, f, t, moved)
        }?.takeIf { plan ->
            plan.moved.all { it.first in rows.indices && it.second.startsWith(plan.to) } &&
                plan.moved.map { it.first }.toSet().size == plan.moved.size &&
                plan.moved.map { it.second }.toSet().size == plan.moved.size
        }
    }

    fun delete(rows: List<VaultEntry>, path: String, recursive: Boolean): PathPlan? {
        if (!rowsFit(rows)) return null
        return call(6, b = if (recursive) 1 else 0,
            build = { rows(rows); string(path) }) {
            val status = u32(); require(status in 0..3); val p = string()
            PathPlan(status, p, if (status == 0) indices(rows.size) else emptyList())
        }
    }

    fun mkdir(rows: List<VaultEntry>, path: String): PathPlan? {
        if (!rowsFit(rows)) return null
        return call(7, build = { rows(rows); string(path) }) {
            val status = u32(); require(status in 0..2); PathPlan(status, string(), emptyList())
        }
    }

    fun write(rows: List<VaultEntry>, path: String, origin: String?,
        now: Long, modified: Long?): WritePlan? {
        if (!rowsFit(rows)) return null
        return call(8, build = {
            rows(rows); string(path); optString(origin); i64(now)
            u8(if (modified == null) 0 else 1); i64(modified ?: 0)
        }) {
            val status = u32(); require(status in 0..2); val p = string()
            if (status == 0) WritePlan(0, p, i32(), i64(), i64(), optString())
            else WritePlan(status, p, -1, 0, 0, null)
        }?.takeIf { it.oldIndex == -1 || it.oldIndex in rows.indices }
    }

    fun normalize(path: String): NormalizeResult? =
        call(9, build = { u32(0); string(path) }) {
            require(u32() == 0)
            val p = string(); val name = string(); val parent = string()
            val depth = u32(); val n = u32()
            require(n in 1..65)
            NormalizeResult(p, name, parent, depth, List(n) { string() })
        }

    fun blob(name: String, size: Long, header: ByteArray, fileLength: Long): BlobResult? =
        call(10, build = {
            u32(0); string(name); i64(size); u32(header.size); raw(header); i64(fileLength)
        }) {
            val status = u32(); require(status in 0..1)
            BlobResult(status == 0, i64(), i64(), u32())
        }

    fun garbage(rows: List<VaultEntry>, names: List<String>,
        inFlight: Collection<String>): List<Int>? {
        if (!rowsFit(rows) || names.size > MAX_ROWS || inFlight.size > MAX_ROWS) return null
        return call(11, build = {
            rows(rows)
            u32(names.size); names.forEach { string(it) }
            u32(inFlight.size); inFlight.forEach { string(it) }
        }) {
            require(u32() == 0)
            indices(names.size)
        }
    }

    /** status 0 primary+GC, 1 primary, 2 backup, 3 damaged. */
    fun load(primary: List<VaultEntry>, backup: List<VaultEntry>,
        primaryOk: Boolean, backupOk: Boolean, backupPresent: Boolean): LoadPlan? {
        if (!rowsFit(primary) || !rowsFit(backup)) return null
        return call(12, build = {
            rows(primary)
            u8(if (primaryOk) 1 else 0); u8(if (backupOk) 1 else 0)
            u8(if (backupPresent) 1 else 0); rows(backup)
        }) {
            val status = u32(); require(status in 0..3)
            val keep = if (status == 0) {
                val n = u32(); require(n in 0..MAX_ROWS)
                List(n) { string() }.toSet()
            } else emptySet()
            LoadPlan(status, keep)
        }
    }

    fun restore(rows: List<VaultEntry>, top: String, fallback: String): RestorePlan? {
        if (!rowsFit(rows)) return null
        return call(13, build = { rows(rows); string(top); string(fallback) }) {
            val status = u32(); require(status in 0..1); val t = string()
            if (status != 0) {
                RestorePlan(status, t, emptyList(), 0, 0, emptyList())
            } else {
                val n = u32(); require(n in 0..rows.size)
                val items = List(n) {
                    val index = u32(); val empty = u8()
                    require(empty in 0..1)
                    RestoreItem(index, empty == 1, string(), string())
                }
                RestorePlan(0, t, items, i64(), u32(), indices(rows.size))
            }
        }?.takeIf { plan ->
            plan.items.all { it.index in rows.indices } &&
                plan.items.map { it.index }.toSet().size == plan.items.size &&
                plan.totalBytes >= 0 && plan.totalFiles >= 0
        }
    }

    /** conflict: 0 skip, 1 overwrite, 2 keep-both (VaultTransfers mapping). */
    fun importTarget(rows: List<VaultEntry>, dir: String, name: String,
        isDirectory: Boolean, conflict: Int): ImportPlan? {
        if (!rowsFit(rows)) return null
        return call(14, build = {
            rows(rows); string(dir); string(name)
            u8(if (isDirectory) 1 else 0); u8(conflict)
        }) {
            val status = u32(); require(status in 0..2); ImportPlan(status, string(), optString())
        }
    }

    /** items: stamp, length, currentStamp, currentLength, isFile. */
    fun opened(items: List<LongArray>, isFile: List<Boolean>): List<Int>? {
        if (items.size > MAX_ROWS || items.size != isFile.size) return null
        return call(15, build = {
            u32(0); u32(items.size)
            items.forEachIndexed { i, v ->
                i64(v[0]); i64(v[1]); i64(v[2]); i64(v[3])
                u8(if (isFile[i]) 1 else 0)
            }
        }) {
            require(u32() == 0)
            indices(items.size)
        }
    }

    fun sortNames(names: List<String>): List<Int>? {
        if (names.size > MAX_ROWS) return null
        return call(16, build = {
            u32(0); u32(names.size); names.forEach { string(it) }
        }) {
            require(u32() == 0)
            indices(names.size)
        }?.takeIf { it.size == names.size }
    }
}
