package ir.solina.files.core.remote

import ir.solina.files.R
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import java.io.File
import java.io.IOException

/** A copy-based provider move is not a recursive delete. The recorded paths
 * and verified content are the only candidates for removal. */
internal class RemoteMoveInventory private constructor(
    private val base: String,
    private val rows: List<RemoteEntry>,
    private val plan: NativeRemoteInventory.Plan,
) {
    companion object {
        private fun failure(): Nothing = throw IOException(tr(R.string.remote_copied_not_removed))
        fun capture(fs: RemoteFileSystem, path: String, directory: Boolean, expected: Long,
            requireSafeDelete: Boolean = true, active: () -> Unit): RemoteMoveInventory {
            active()
            if (path == "/" || path != RemotePaths.normalize(path) || path.removePrefix("/").split('/').any { !RemotePaths.validChild(it) }) failure()
            val root = fs.stat(path) ?: failure()
            if (directory && requireSafeDelete && !fs.nonRecursiveDirectoryDelete)
                throw IOException(tr(R.string.remote_move_safe_delete_unsupported))
            if (root.path != path || root.isDirectory != directory ||
                root.isSpecial || root.isSymlink || !directory && fs.exactFileSizes && root.size != expected)
                throw IOException(tr(R.string.remote_unsafe_listing))
            val stack = ArrayDeque<Pair<RemoteEntry, Int>>()
            stack.addLast(root to 0)
            val rows = ArrayList<RemoteEntry>()
            var units = root.path.length.toLong() + root.name.length
            while (stack.isNotEmpty()) {
                active()
                val (entry, depth) = stack.removeLast()
                if (depth > 64 || rows.size >= NativeRemoteInventory.MAX_ROWS ||
                    units > NativeRemoteInventory.MAX_UNITS || entry.isSymlink || entry.isSpecial) failure()
                rows += entry
                if (entry.isDirectory) {
                    val children = RemotePaths.checkedListing(entry.path, fs.listForSync(entry.path))
                    if (children.size > NativeRemoteInventory.MAX_ROWS - rows.size - stack.size) failure()
                    for (child in children.asReversed()) {
                        units += child.path.length.toLong() + child.name.length
                        if (units > NativeRemoteInventory.MAX_UNITS) failure()
                        stack.addLast(child to depth + 1)
                    }
                }
            }
            return RemoteMoveInventory(path, rows, NativeRemoteInventory.plan(path, rows))
        }

        /** Check protocol-completed bytes, not just the provider's metadata. */
        fun matchesLocal(fs: RemoteFileSystem, local: File, path: String, active: () -> Unit): Boolean {
            active()
            val current = fs.stat(path) ?: return false
            if (current.path != path || current.isSpecial || current.isSymlink || FsUtil.isSymlink(local) ||
                current.isDirectory != local.isDirectory) return false
            if (local.isDirectory) return true
            if (!local.isFile) return false
            val size = local.length()
            val changed = local.lastModified()
            if (fs.exactFileSizes && current.size != size) return false
            val localHash = local.inputStream().use { input ->
                RemoteStreamPump.copy(input, RemoteStreamPump.discard, size, hashing = true) { active() }
            }
            val remoteHash = fs.downloadChecked(path, RemoteStreamPump.discard, size) { active() }
            return localHash == remoteHash && local.isFile && !FsUtil.isSymlink(local) &&
                local.length() == size && local.lastModified() == changed && fs.stat(path) == current
        }
    }

    fun counts(): Pair<Long, Int> = plan.bytes to plan.files

    private fun rel(row: RemoteEntry): String = if (row.path == base) "" else row.path.removePrefix("$base/")
    private fun local(root: File, row: RemoteEntry) = rel(row).let { if (it.isEmpty()) root else File(root, it) }
    private fun targetPath(base: String, row: RemoteEntry) = rel(row).let { if (it.isEmpty()) base else RemotePaths.join(base, it) }

    /** Used before source cleanup when the other provider was uploaded via temp. */
    fun verifyTarget(fs: RemoteFileSystem, root: File, target: String, active: () -> Unit) {
        for (row in rows) if (!matchesLocal(fs, local(root, row), targetPath(target, row), active)) failure()
    }

    fun remove(fs: RemoteFileSystem, root: File, active: () -> Unit) {
        // Check the whole original tree and every copied byte before removal.
        val expectedChildren = rows.drop(1).groupBy { RemotePaths.parent(it.path) }
        for (row in rows) {
            active()
            if (fs.stat(row.path) != row || !matchesLocal(fs, local(root, row), row.path, active)) failure()
            if (row.isDirectory) {
                val current = RemotePaths.checkedListing(row.path, fs.listForSync(row.path)).associateBy { it.path }
                val expected = expectedChildren[row.path].orEmpty().associateBy { it.path }
                if (current != expected) failure()
            }
        }
        // Verify every entry again immediately before its non-recursive removal.
        for (i in plan.removalOrder) {
            active()
            val row = rows[i]
            val now = fs.stat(row.path) ?: failure()
            if (now.isSymlink || now.isSpecial || now.path != row.path || now.isDirectory != row.isDirectory) failure()
            if (row.isDirectory) {
                if (!fs.nonRecursiveDirectoryDelete || fs.listForSync(row.path).isNotEmpty()) failure()
            } else if (now != row || !matchesLocal(fs, local(root, row), row.path, active)) failure()
            fs.delete(row.path, recursive = false)
        }
    }
}
