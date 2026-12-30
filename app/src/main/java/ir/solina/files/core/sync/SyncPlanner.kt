package ir.solina.files.core.sync

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale

// The wire IDs are shared with sync_plan.rs. Never reorder these values.
enum class SyncKind { FILE, DIRECTORY, UNSAFE }
enum class SyncAction {
    SKIP, UPLOAD, DOWNLOAD, DELETE_LOCAL, DELETE_REMOTE, CREATE_LOCAL_DIR, CREATE_REMOTE_DIR,
    CONFLICT, BLOCKED, KEEP_EXTRA;

    val writes: Boolean get() = when (this) {
        UPLOAD, DOWNLOAD, DELETE_LOCAL, DELETE_REMOTE, CREATE_LOCAL_DIR, CREATE_REMOTE_DIR -> true
        else -> false
    }
}

/** A file's fingerprint, not a timestamp-based guess about its content. */
data class SyncEntry(val kind: SyncKind, val size: Long, val modified: Long, val sha256: String? = null) {
    fun sameContent(other: SyncEntry): Boolean =
        kind == other.kind && when (kind) {
            SyncKind.FILE -> size == other.size && sha256 != null && sha256 == other.sha256
            SyncKind.DIRECTORY -> true
            SyncKind.UNSAFE -> false
        }
}

data class SyncDiffItem(
    val relativePath: String,
    val local: SyncEntry?,
    val remote: SyncEntry?,
    val action: SyncAction,
) {
    val canResolve: Boolean get() = action == SyncAction.CONFLICT &&
        local?.kind == SyncKind.FILE && remote?.kind == SyncKind.FILE
    fun chosen(choice: SyncAction?): SyncAction = when {
        action == SyncAction.CONFLICT && canResolve && choice in listOf(SyncAction.UPLOAD, SyncAction.DOWNLOAD) -> requireNotNull(choice)
        action == SyncAction.CONFLICT || action == SyncAction.BLOCKED || action == SyncAction.KEEP_EXTRA -> SyncAction.SKIP
        else -> action
    }
}

data class SyncPlan(
    val localRoot: String,
    val remoteRoot: String,
    val direction: SyncDirection,
    val mirrorDeletes: Boolean,
    val matched: Int,
    val localSnapshot: Map<String, SyncEntry>,
    val remoteSnapshot: Map<String, SyncEntry>,
    val items: List<SyncDiffItem>,
    val history: Map<String, SyncEntry> = emptyMap(),
    val remotePublication: Boolean = true,
)

internal object SyncPlanner {
    const val MAX_ENTRIES = 50_000
    const val MAX_PATH_CHARS = 4_000_000
    const val MAX_DEPTH = 64
    const val MAX_NAME = 4096

    fun validName(name: String): Boolean = name.isNotEmpty() && name !in listOf(".", "..") &&
        name.length <= MAX_NAME && '/' !in name && '\\' !in name && '\u0000' !in name

    fun validRelative(path: String): Boolean = path.length <= MAX_NAME && path.split('/').let {
        it.size <= MAX_DEPTH && it.all(::validName)
    }

    private fun folded(path: String): String = Normalizer.normalize(path, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    // The optional history is a common verified fingerprint from a previous successful run.
    // The executor advances this baseline only after verification.
    fun calculate(
        local: Map<String, SyncEntry>, remote: Map<String, SyncEntry>, direction: SyncDirection,
        mirror: Boolean, history: Map<String, SyncEntry> = emptyMap(),
        native: Boolean = BuildConfig.NATIVE_SYNC,
    ): List<SyncDiffItem> {
        // Op 103 (sync_archive_logic.rs mode 0) classifies the whole plan
        // in Rust above the threshold; null/invalid falls back to the
        // original Kotlin classification below, unchanged.
        if (native) nativeCalculate(local, remote, direction, mirror, history)?.let { return it }
        require(local.size <= MAX_ENTRIES && remote.size <= MAX_ENTRIES)
        val paths = (local.keys + remote.keys).sorted()
        require(paths.all(::validRelative))
        require(paths.sumOf { it.length.toLong() } <= MAX_PATH_CHARS * 2L)
        val blocked = HashSet<String>()
        val spellings = HashMap<String, String>()
        for (path in paths) {
            val a = local[path]
            val b = remote[path]
            if (a?.kind == SyncKind.UNSAFE || b?.kind == SyncKind.UNSAFE ||
                (a != null && b != null && a.kind != b.kind)) blocked += path
            // A case-insensitive server or Unicode-normalizing filesystem may alias
            // these distinct names. Do not copy, overwrite or delete either subtree.
            val old = spellings.putIfAbsent(folded(path), path)
            if (old != null && old != path) { blocked += old; blocked += path }
        }
        fun isBlocked(path: String): Boolean {
            var parent = path
            while (parent.isNotEmpty()) {
                if (parent in blocked) return true
                parent = parent.substringBeforeLast('/', "")
            }
            return false
        }
        fun kind(entry: SyncEntry?) = if (entry == null) 0 else entry.kind.ordinal + 1
        val facts = IntArray(paths.size) { i ->
            val path = paths[i]
            val a = local[path]
            val b = remote[path]
            val prior = history[path]
            val changed = if (prior == null) 0 else {
                val ac = a == null || !a.sameContent(prior)
                val bc = b == null || !b.sameContent(prior)
                when { ac && bc -> 3; ac -> 1; bc -> 2; else -> 4 }
            }
            kind(a) or (kind(b) shl 2) or (if (a != null && b != null && a.sameContent(b)) 16 else 0) or
                (if (isBlocked(path)) 32 else 0) or (changed shl 6)
        }
        val mode = direction.ordinal
        val result = if (native) NativeBridge.tryPlanSync(facts, mode, mirror) else null
        check(result == null || (result.size == paths.size && result.all { it.toInt() in SyncAction.entries.indices }))
        return paths.mapIndexed { i, path ->
            SyncDiffItem(path, local[path], remote[path],
                if (result != null) SyncAction.entries[result[i].toInt()] else decide(facts[i], mode, mirror))
        }
    }


    // Native path only for large plans: below this the packet packing
    // costs more than the Kotlin classification it replaces.
    private const val NATIVE_MIN_ROWS = 512
    private const val OP_SYNC_ARCHIVE = ir.solina.files.core.nativebridge.NativeTooling.SYNC_ARCHIVE_LOGIC

    internal fun nativeCalculate(
        local: Map<String, SyncEntry>, remote: Map<String, SyncEntry>,
        direction: SyncDirection, mirror: Boolean, history: Map<String, SyncEntry>,
    ): List<SyncDiffItem>? {
        if (local.size + remote.size < NATIVE_MIN_ROWS ||
            local.size > MAX_ENTRIES || remote.size > MAX_ENTRIES ||
            history.size > 100_000 || !NativeTooling.enabled) return null
        val localRows = local.entries.toList()
        val remoteRows = remote.entries.toList()
        val historyRows = history.entries.toList()
        // Folded alias keys need JVM Unicode tables (NFC + ROOT lowercase),
        // so Kotlin supplies them; Rust does union/sort/blocking/history/
        // decision/totals. Cache so shared paths fold only once.
        val foldedCache = HashMap<String, String>()
        fun foldedKey(path: String) = foldedCache.getOrPut(path) { folded(path) }
        // Bound the complete wire representation before allocating it.
        var bytes = 12L
        fun measure(rows: List<Map.Entry<String, SyncEntry>>, includeFolded: Boolean): Boolean {
            for ((path, entry) in rows) {
                if (path.length > MAX_NAME) return false
                val keyLength = if (includeFolded) foldedKey(path).length else 0
                bytes += 28L + 2L * (path.length + keyLength)
                if (entry.kind == SyncKind.FILE) entry.sha256?.let { bytes += 4L + 2L * it.length }
                if (bytes > 32L * 1024 * 1024) return false
            }
            return true
        }
        if (!measure(localRows, true) || !measure(remoteRows, true) || !measure(historyRows, false)) return null
        val out = ByteBuffer.allocate(bytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        fun u32(v: Int) { out.putInt(v) }
        fun i64(v: Long) { out.putLong(v) }
        fun units(text: String) {
            u32(text.length)
            for (c in text) out.putChar(c)
        }
        fun row(path: String, entry: SyncEntry, withFolded: Boolean) {
            units(path)
            units(if (withFolded) foldedKey(path) else "")
            val sha = if (entry.kind == SyncKind.FILE) entry.sha256 else null
            out.put(entry.kind.ordinal.toByte()); out.put((if (sha != null) 1 else 0).toByte())
            out.putShort(0)
            i64(entry.size); i64(entry.modified)
            if (sha != null) units(sha)
        }
        u32(localRows.size); u32(remoteRows.size); u32(historyRows.size)
        for ((path, entry) in localRows) row(path, entry, true)
        for ((path, entry) in remoteRows) row(path, entry, true)
        for ((path, entry) in historyRows) row(path, entry, false)
        if (out.hasRemaining()) return null
        val packet = out.array()
        val b = direction.ordinal or (if (mirror) 0x100 else 0)
        val raw = NativeTooling.bytes(OP_SYNC_ARCHIVE, packet, 0, b) ?: return null
        return runCatching { unpackNative(raw, localRows, remoteRows, historyRows) }.getOrNull()
    }

    private fun unpackNative(
        raw: ByteArray,
        localRows: List<Map.Entry<String, SyncEntry>>,
        remoteRows: List<Map.Entry<String, SyncEntry>>,
        historyRows: List<Map.Entry<String, SyncEntry>>,
    ): List<SyncDiffItem>? {
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        if (raw.size < 92) return null
        val rows = buf.int; val matched = buf.int; val writes = buf.int
        val conflicts = buf.int; val blocked = buf.int
        val byteTotals = LongArray(4) { buf.long }
        val counts = IntArray(10) { buf.int }
        if (rows < 0 || raw.size.toLong() != 92L + rows * 36L || counts.any { it < 0 } ||
            counts.sum() != rows || matched != counts[SyncAction.SKIP.ordinal] ||
            conflicts != counts[SyncAction.CONFLICT.ordinal] ||
            blocked != counts[SyncAction.BLOCKED.ordinal] ||
            writes != counts.filterIndexed { i, _ -> SyncAction.entries[i].writes }.sum()) return null
        val seenLocal = BooleanArray(localRows.size)
        val seenRemote = BooleanArray(remoteRows.size)
        val totals = LongArray(4)
        val items = ArrayList<SyncDiffItem>(rows)
        repeat(rows) {
            val li = buf.int; val ri = buf.int; val hi = buf.int
            val action = buf.get().toInt() and 0xff
            val historyState = buf.get().toInt() and 0xff
            val flags = buf.short.toInt() and 0xffff
            val depth = buf.short.toInt() and 0xffff
            if (buf.short.toInt() != 0) return null
            val transfer = buf.long
            if (buf.long != 0L || action !in SyncAction.entries.indices ||
                historyState !in 0..4 || flags and 0xffc0 != 0 ||
                (li < 0 && ri < 0) || transfer < 0) return null
            if (li >= 0 && (li !in localRows.indices || seenLocal[li])) return null
            if (ri >= 0 && (ri !in remoteRows.indices || seenRemote[ri])) return null
            if (li >= 0) seenLocal[li] = true
            if (ri >= 0) seenRemote[ri] = true
            val path = if (li >= 0) localRows[li].key else remoteRows[ri].key
            if (li >= 0 && ri >= 0 && remoteRows[ri].key != path) return null
            if (hi >= 0 && (hi !in historyRows.indices || historyRows[hi].key != path)) return null
            if ((flags and 32 != 0) != (hi >= 0)) return null
            if (depth != path.count { it == '/' } + 1) return null
            when (SyncAction.entries[action]) {
                SyncAction.UPLOAD -> totals[0] += transfer
                SyncAction.DOWNLOAD -> totals[1] += transfer
                SyncAction.DELETE_LOCAL -> totals[2] += transfer
                SyncAction.DELETE_REMOTE -> totals[3] += transfer
                else -> if (transfer != 0L) return null
            }
            items += SyncDiffItem(path,
                if (li >= 0) localRows[li].value else null,
                if (ri >= 0) remoteRows[ri].value else null,
                SyncAction.entries[action])
        }
        if (buf.hasRemaining() || seenLocal.any { !it } || seenRemote.any { !it } ||
            !totals.contentEquals(byteTotals)) return null
        // Rows must arrive in the same sorted order calculate() produces.
        if (items.zipWithNext().any { (a, b) -> a.relativePath >= b.relativePath }) return null
        return items
    }

    private fun decide(row: Int, mode: Int, mirror: Boolean): SyncAction {
        val l = row and 3
        val r = (row shr 2) and 3
        val eq = row and 16 != 0
        val history = row shr 6
        if (row and 32 != 0 || l == 3 || r == 3 || (l != 0 && r != 0 && l != r)) return SyncAction.BLOCKED
        if (l == r && (l != 1 || eq)) return SyncAction.SKIP
        val upload = if (l == 2) SyncAction.CREATE_REMOTE_DIR else SyncAction.UPLOAD
        val download = if (r == 2) SyncAction.CREATE_LOCAL_DIR else SyncAction.DOWNLOAD
        return when (mode) {
            0 -> if (l != 0) upload else if (mirror && r == 1) SyncAction.DELETE_REMOTE else SyncAction.KEEP_EXTRA
            1 -> if (r != 0) download else if (mirror && l == 1) SyncAction.DELETE_LOCAL else SyncAction.KEEP_EXTRA
            else -> if (l == 0 || r == 0) {
                if (history != 0) SyncAction.CONFLICT else if (l == 0) download else upload
            } else when (history) { 1 -> SyncAction.UPLOAD; 2 -> SyncAction.DOWNLOAD; else -> SyncAction.CONFLICT }
        }
    }
}
