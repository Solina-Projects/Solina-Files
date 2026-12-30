package ir.solina.files.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Op 108 bridge: settings + remote pure logic (see settings_remote_logic.rs).
 *
 * Every function returns null to mean "run the existing Kotlin code", which
 * stays in place as the fallback at each call site. Thresholds keep the
 * native call off hot/small paths: backup and reset plans need at least 16
 * records (or 8192 string units for backup), the effective-settings merge
 * needs at least 24 stored records (or 4096 units), tab decode needs 512
 * chars and tab encode 4 tabs (or 512 units), remote path batches need 16
 * ops (or 2048 units), and the port-field filter needs a 32-char paste.
 * The connection save plan and protocol-switch port text are tap-frequency,
 * so they always try native first. No password, token or host-key value is
 * ever packed; the connection plan only reports whether the existing host
 * key may be kept.
 */
internal object NativeSettingsRemote {
    private const val OP = ir.solina.files.core.nativebridge.NativeTooling.SETTINGS_REMOTE_LOGIC
    private const val MAX_PACKET = 8 * 1024 * 1024
    private const val MAX_RECORDS = 100_000
    private const val MAX_STRING = 2_000_000

    /** Record kinds shared with Rust: 0 bool, 1 i32, 2 i64, 3 f32, 4 f64, 5 string, 6 other. */
    data class Value(
        val name: String,
        val kind: Int,
        val flags: Int = 0,
        val long: Long = 0,
        val fbits: Long = 0,
        val string: String = "",
    )

    data class Tab(val id: Long, val left: String, val right: String, val active: String)

    data class PathOp(val op: Int, val s1: String, val s2: String = "", val flags: Int = 0)

    data class PathResult(val status: Int, val value: Int, val strings: List<String>)

    data class ConnectionPlan(
        val enabled: Boolean,
        val keepHostKey: Boolean,
        val displayValid: Boolean,
        val unencrypted: Boolean,
        val ssh: Boolean,
        val port: Int,
        val name: String,
        val host: String,
        val username: String,
        val initialPath: String,
        val displayAddress: String,
        val label: String,
    )

    // ---- packet helpers -----------------------------------------------------

    private class Out(capacity: Int) {
        val buffer: ByteBuffer = ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN)
        fun int(v: Int) { buffer.putInt(v) }
        fun long(v: Long) { buffer.putLong(v) }
        fun string(s: String) {
            buffer.putInt(s.length)
            for (c in s) buffer.putChar(c)
        }
        fun bytes(): ByteArray = if (buffer.hasRemaining()) buffer.array().copyOf(buffer.position()) else buffer.array()
    }

    private class In(private val buffer: ByteBuffer) {
        fun int(): Int? = if (buffer.remaining() >= 4) buffer.int else null
        fun long(): Long? = if (buffer.remaining() >= 8) buffer.long else null
        fun string(): String? {
            val n = int() ?: return null
            if (n < 0 || n > MAX_STRING || buffer.remaining() < n * 2) return null
            val chars = CharArray(n)
            for (i in 0 until n) chars[i] = buffer.char
            return String(chars)
        }
        fun done(): Boolean = !buffer.hasRemaining()
    }

    private fun call(mode: Int, packet: ByteArray, subOp: Int = 0): In? {
        if (packet.size > MAX_PACKET) return null
        val raw = NativeTooling.bytes(OP, packet, mode, subOp) ?: return null
        if (raw.size > 16 * 1024 * 1024) return null
        return In(ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN))
    }

    private fun recordsPacket(values: List<Value>): ByteArray? {
        if (values.size > MAX_RECORDS) return null
        var size = 4L
        for (v in values) {
            if (v.name.length > MAX_STRING || v.string.length > MAX_STRING) return null
            size += 4 + 2L * v.name.length + 4 + 4 + 8 + 8 + 4 + 2L * v.string.length
            if (size > MAX_PACKET) return null
        }
        val out = Out(size.toInt())
        out.int(values.size)
        for (v in values) {
            out.string(v.name)
            out.int(v.kind)
            out.int(v.flags)
            out.long(v.long)
            out.long(v.fbits)
            out.string(v.string)
        }
        return out.bytes()
    }

    private fun readRecords(input: In): List<Value>? {
        val count = input.int() ?: return null
        if (count < 0 || count > MAX_RECORDS) return null
        val rows = ArrayList<Value>(count)
        repeat(count) {
            val name = input.string() ?: return null
            val kind = input.int() ?: return null
            val flags = input.int() ?: return null
            val long = input.long() ?: return null
            val fbits = input.long() ?: return null
            val string = input.string() ?: return null
            if (kind !in 0..6 || flags and 1.inv() != 0) return null
            if (kind == 0 && long != 0L && long != 1L) return null
            if (kind == 1 && long !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) return null
            rows += Value(name, kind, flags, long, fbits, string)
        }
        return if (input.done()) rows else null
    }

    private fun units(values: List<Value>): Long =
        values.sumOf { it.name.length.toLong() + it.string.length }

    // ---- settings modes -------------------------------------------------------

    fun backupExport(values: List<Value>): List<Value>? {
        if (values.size < 16 && units(values) < 8192) return null
        val packet = recordsPacket(values) ?: return null
        return readRecords(call(0, packet) ?: return null)
    }

    fun backupImport(values: List<Value>): List<Value>? {
        if (values.size < 16 && units(values) < 8192) return null
        val packet = recordsPacket(values) ?: return null
        val rows = readRecords(call(1, packet) ?: return null) ?: return null
        // Import plans only ever carry target kinds bool/int/float/string.
        if (rows.any { it.kind !in intArrayOf(0, 1, 3, 5) || it.flags != 0 }) return null
        if (rows.map { it.name }.toSet().size != rows.size) return null
        return rows
    }

    fun resetRemove(names: List<String>): List<Int>? {
        if (names.size < 16 || names.size > MAX_RECORDS) return null
        var size = 4L
        for (name in names) {
            size += 4 + 2L * name.length
            if (size > MAX_PACKET) return null
        }
        val out = Out(size.toInt())
        out.int(names.size)
        for (name in names) out.string(name)
        val input = call(2, out.bytes()) ?: return null
        val count = input.int() ?: return null
        if (count < 0 || count > names.size) return null
        val indices = ArrayList<Int>(count)
        var previous = -1
        repeat(count) {
            val index = input.int() ?: return null
            if (index <= previous || index >= names.size) return null
            previous = index
            indices += index
        }
        return if (input.done()) indices else null
    }

    fun effective(values: List<Value>): List<Value>? {
        if (values.size < 24 && units(values) < 4096) return null
        val packet = recordsPacket(values) ?: return null
        val rows = readRecords(call(3, packet) ?: return null) ?: return null
        if (rows.isEmpty() || rows.size > 200) return null
        if (rows.map { it.name }.toSet().size != rows.size) return null
        return rows
    }

    fun tabsDecode(text: String): List<Tab>? {
        if (text.length < 512 || text.length > MAX_STRING) return null
        val out = Out(4 + 2 * text.length)
        out.string(text)
        val input = call(4, out.bytes()) ?: return null
        val count = input.int() ?: return null
        if (count < 0 || count > 32) return null
        val tabs = ArrayList<Tab>(count)
        repeat(count) {
            val id = input.long() ?: return null
            val left = input.string() ?: return null
            val right = input.string() ?: return null
            val active = input.string() ?: return null
            tabs += Tab(id, left, right, active)
        }
        return if (input.done()) tabs else null
    }

    fun tabsEncode(tabs: List<Tab>): String? {
        val total = tabs.sumOf { it.left.length + it.right.length + it.active.length }
        if (tabs.size < 4 && total < 512) return null
        if (tabs.size > MAX_RECORDS) return null
        var size = 4L
        for (tab in tabs) {
            size += 8 + 12 + 2L * (tab.left.length + tab.right.length + tab.active.length)
            if (size > MAX_PACKET) return null
        }
        val out = Out(size.toInt())
        out.int(tabs.size)
        for (tab in tabs) {
            out.long(tab.id)
            out.string(tab.left)
            out.string(tab.right)
            out.string(tab.active)
        }
        val input = call(5, out.bytes()) ?: return null
        val text = input.string() ?: return null
        return if (input.done()) text else null
    }

    // ---- remote modes ---------------------------------------------------------

    fun remotePaths(ops: List<PathOp>): List<PathResult>? {
        val total = ops.sumOf { it.s1.length.toLong() + it.s2.length }
        if (ops.size < 16 && total < 2048) return null
        if (ops.size > 50_000) return null
        var size = 4L
        for (op in ops) {
            if (op.s1.length > MAX_STRING || op.s2.length > MAX_STRING) return null
            size += 8 + 8 + 2L * (op.s1.length + op.s2.length)
            if (size > MAX_PACKET) return null
        }
        val out = Out(size.toInt())
        out.int(ops.size)
        for (op in ops) {
            out.int(op.op)
            out.int(op.flags)
            out.string(op.s1)
            out.string(op.s2)
        }
        val input = call(6, out.bytes()) ?: return null
        val count = input.int() ?: return null
        if (count != ops.size) return null
        val results = ArrayList<PathResult>(count)
        repeat(count) {
            val status = input.int() ?: return null
            val value = input.int() ?: return null
            val n = input.int() ?: return null
            if (status !in 0..1 || value !in 0..1 || n < 0 || n > 8192) return null
            val strings = ArrayList<String>(n)
            repeat(n) { strings += input.string() ?: return null }
            results += PathResult(status, value, strings)
        }
        return if (input.done()) results else null
    }

    /** Single path op; only reaches native for long paths (see threshold). */
    fun remotePath(op: Int, s1: String, s2: String = "", flags: Int = 0): PathResult? =
        remotePaths(listOf(PathOp(op, s1, s2, flags)))?.singleOrNull()

    fun connectionPlan(
        protocol: Int,
        anonymous: Boolean,
        hasExisting: Boolean,
        existingProtocol: Int,
        existingPort: Int,
        name: String,
        host: String,
        portText: String,
        folder: String,
        username: String,
        existingHost: String,
    ): ConnectionPlan? {
        val strings = listOf(name, host, portText, folder, username, existingHost)
        if (strings.any { it.length > MAX_STRING }) return null
        val size = 20 + strings.sumOf { 4 + 2 * it.length }
        if (size > MAX_PACKET) return null
        val out = Out(size)
        out.int(protocol)
        out.int(if (anonymous) 1 else 0)
        out.int(if (hasExisting) 1 else 0)
        out.int(existingProtocol)
        out.int(existingPort)
        for (s in strings) out.string(s)
        val input = call(7, out.bytes()) ?: return null
        val flags = IntArray(5) { input.int() ?: return null }
        if (flags.any { it !in 0..1 }) return null
        val port = input.int() ?: return null
        val fields = Array(6) { input.string() ?: return null }
        if (!input.done()) return null
        return ConnectionPlan(
            enabled = flags[0] == 1,
            keepHostKey = flags[1] == 1,
            displayValid = flags[2] == 1,
            unencrypted = flags[3] == 1,
            ssh = flags[4] == 1,
            port = port,
            name = fields[0],
            host = fields[1],
            username = fields[2],
            initialPath = fields[3],
            displayAddress = fields[4],
            label = fields[5],
        )
    }

    fun portSwitch(oldProtocol: Int, newProtocol: Int, portText: String): String? {
        if (portText.length > MAX_STRING) return null
        val out = Out(8 + 4 + 2 * portText.length)
        out.int(oldProtocol)
        out.int(newProtocol)
        out.string(portText)
        val input = call(8, out.bytes(), subOp = 0) ?: return null
        val text = input.string() ?: return null
        return if (input.done()) text else null
    }

    fun portFilter(typed: String): String? {
        if (typed.length < 32 || typed.length > MAX_STRING) return null
        val out = Out(4 + 2 * typed.length)
        out.string(typed)
        val input = call(8, out.bytes(), subOp = 1) ?: return null
        val text = input.string() ?: return null
        return if (input.done() && text.length <= 5) text else null
    }
}
