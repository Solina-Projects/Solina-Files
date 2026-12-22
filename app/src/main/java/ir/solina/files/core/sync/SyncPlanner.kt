package ir.solina.files.core.sync

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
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
