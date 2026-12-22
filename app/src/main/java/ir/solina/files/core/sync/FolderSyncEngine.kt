package ir.solina.files.core.sync

import ir.solina.files.R
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.stagedWrite
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.remote.RemoteEntry
import ir.solina.files.core.remote.RemoteFileSystem
import ir.solina.files.core.remote.RemotePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

data class SyncRunResult(val copied: Int, val deleted: Int, val failed: List<String>, val directories: Int = 0)

/** Read-only, bounded inventory and content comparison; applying a plan is a separate explicit operation. */
object FolderSyncEngine {
    suspend fun plan(
        localRoot: File, fs: RemoteFileSystem, remoteRoot: String, direction: SyncDirection,
        mirrorDeletes: Boolean = false,
    ): SyncPlan = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        val root = localRoot.absoluteFile
        if (!localRoot.isAbsolute || !safeDirectory(root)) invalid(root.path)
        val base = remoteRoot(remoteRoot)
        val localMeta = snapshotLocal(root, job)
        val remoteMeta = snapshotRemote(fs, base, job)
        val local = localMeta.mapValues { (path, entry) ->
            job?.ensureActive()
            if (entry.kind != SyncKind.FILE) entry else {
                val file = safeChild(root, path)
                if (localEntry(file) != entry) changed(path)
                val digest = file.inputStream().use { input ->
                    DigestSink(entry.size, job).also { input.copyTo(it, 64 * 1024) }.finish(path)
                }
                if (localEntry(file) != entry) changed(path)
                entry.copy(sha256 = digest)
            }
        }
        val remote = remoteMeta.mapValues { (path, entry) ->
            job?.ensureActive()
            if (entry.kind != SyncKind.FILE) entry else {
                val absolute = RemotePaths.join(base, path)
                val sink = DigestSink(entry.size, job)
                // Use the protocol's download contract (FTP also checks its final reply).
                // Bytes are hashed in memory, never saved to a file.
                fs.download(absolute, sink)
                entry.copy(sha256 = sink.finish(path))
            }
        }
        // Do not mistake a failed or incomplete enumeration for an empty source.
        // A second metadata walk catches visible changes during streaming hashes.
        if (snapshotLocal(root, job) != localMeta) changed(root.path)
        if (snapshotRemote(fs, base, job) != remoteMeta) changed(base)
        job?.ensureActive()
        val rows = SyncPlanner.calculate(local, remote, direction, mirrorDeletes)
        SyncPlan(root.path, base, direction, mirrorDeletes && direction != SyncDirection.TWO_WAY,
            rows.count { it.action == SyncAction.SKIP }, local, remote, rows.filterNot { it.action == SyncAction.SKIP })
    }

    private fun invalid(path: String): Nothing = throw IOException(tr(R.string.sync_invalid_path, path))
    private fun changed(path: String): Nothing = throw IOException(tr(R.string.sync_snapshot_changed, path))
    private fun limited(): Nothing = throw IOException(tr(R.string.sync_preview_limit))

    private fun safeDirectory(file: File): Boolean = file.isDirectory && !LocalFileAccess.isSymlink(file) && file.canonicalFile == file.absoluteFile

    private fun remoteRoot(raw: String): String {
        if (!raw.startsWith('/') || '\\' in raw || '\u0000' in raw ||
            raw.split('/').filter { it.isNotEmpty() }.any { !SyncPlanner.validName(it) }) invalid(raw)
        val base = RemotePaths.normalize(raw)
        if (base.length > SyncPlanner.MAX_NAME || base.trim('/').split('/').size > SyncPlanner.MAX_DEPTH) limited()
        return base
    }

    private fun safeChild(root: File, rel: String): File {
        if (!SyncPlanner.validRelative(rel) || !safeDirectory(root)) invalid(rel)
        val child = File(root, rel).absoluteFile
        if (!child.path.startsWith(root.path.trimEnd('/') + "/") || child.canonicalFile != child || LocalFileAccess.isSymlink(child)) invalid(rel)
        return child
    }

    private fun localEntry(file: File): SyncEntry? {
        // Canonical mismatch detects symbolic links (including directory links). A
        // dangling link from a listing is represented as unsafe by the scanner.
        if (LocalFileAccess.isSymlink(file) || file.canonicalFile != file.absoluteFile) return SyncEntry(SyncKind.UNSAFE, 0, 0)
        return when {
            file.isDirectory -> SyncEntry(SyncKind.DIRECTORY, 0, 0)
            file.isFile -> SyncEntry(SyncKind.FILE, file.length(), file.lastModified())
            file.exists() -> SyncEntry(SyncKind.UNSAFE, 0, 0)
            else -> null
        }
    }

    private fun remoteEntry(e: RemoteEntry): SyncEntry = when {
        e.isSymlink || e.isSpecial -> SyncEntry(SyncKind.UNSAFE, 0, 0)
        e.isDirectory -> SyncEntry(SyncKind.DIRECTORY, 0, 0)
        e.size < 0 -> invalid(e.path)
        // Every RemoteFileSystem adapter already returns milliseconds. Do not
        // reinterpret arbitrary small timestamps as seconds.
        else -> SyncEntry(SyncKind.FILE, e.size, e.modified)
    }

    private class Inventory {
        val entries = LinkedHashMap<String, SyncEntry>()
        private var chars = 0L
        fun add(path: String, entry: SyncEntry) {
            if (!SyncPlanner.validRelative(path) || path in entries) invalid(path)
            chars += path.length
            if (entries.size >= SyncPlanner.MAX_ENTRIES || chars > SyncPlanner.MAX_PATH_CHARS) limited()
            entries[path] = entry
        }
    }

    private fun snapshotLocal(root: File, job: Job?): Map<String, SyncEntry> {
        if (!safeDirectory(root)) invalid(root.path)
        val inventory = Inventory()
        val pending = ArrayDeque<Pair<File, String>>().apply { add(root to "") }
        while (pending.isNotEmpty()) {
            job?.ensureActive()
            val (dir, rel) = pending.removeLast()
            if (!safeDirectory(dir)) changed(dir.path)
            val children = dir.listFiles() ?: throw IOException(tr(R.string.sync_preview_unreadable, dir.path))
            for (file in children) {
                job?.ensureActive()
                if (!SyncPlanner.validName(file.name)) invalid(file.path)
                val path = if (rel.isEmpty()) file.name else "$rel/${file.name}"
                val entry = localEntry(file) ?: SyncEntry(SyncKind.UNSAFE, 0, 0)
                inventory.add(path, entry)
                if (entry.kind == SyncKind.DIRECTORY) pending.add(file to path)
            }
        }
        return inventory.entries
    }

    private fun snapshotRemote(fs: RemoteFileSystem, root: String, job: Job?): Map<String, SyncEntry> {
        requireRemoteAncestors(fs, root)
        val inventory = Inventory()
        val pending = ArrayDeque<Pair<String, String>>().apply { add(root to "") }
        while (pending.isNotEmpty()) {
            job?.ensureActive()
            val (dir, rel) = pending.removeLast()
            requireRemoteDirectory(fs, dir)
            val entries = fs.listForSync(dir) // I/O errors intentionally propagate
            for (e in entries) {
                job?.ensureActive()
                if (!SyncPlanner.validName(e.name) || e.path != RemotePaths.join(dir, e.name)) invalid(e.path)
                val path = if (rel.isEmpty()) e.name else "$rel/${e.name}"
                val entry = remoteEntry(e)
                inventory.add(path, entry)
                if (entry.kind == SyncKind.DIRECTORY) pending.add(e.path to path)
            }
            // Some protocols return an empty listing on disappearance; stat again.
            requireRemoteDirectory(fs, dir)
        }
        return inventory.entries
    }

    private fun requireRemoteAncestors(fs: RemoteFileSystem, path: String) {
        for (dir in listOf("/") + RemotePaths.breadcrumbs(path).drop(1)) requireRemoteDirectory(fs, dir)
    }

    private fun requireRemoteDirectory(fs: RemoteFileSystem, path: String) {
        val entry = fs.stat(path)
        if (entry == null || entry.path != path || remoteEntry(entry).kind != SyncKind.DIRECTORY)
            throw IOException(tr(R.string.sync_preview_unreadable, path))
    }

    private class DigestSink(private val size: Long, private val job: Job?) : OutputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var count = 0L
        override fun write(b: Int) {
            job?.ensureActive()
            if (count >= size) throw IOException(tr(R.string.sync_snapshot_changed, ""))
            digest.update(b.toByte())
            count++
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            job?.ensureActive()
            if (len < 0 || len.toLong() > size - count) throw IOException(tr(R.string.sync_snapshot_changed, ""))
            digest.update(b, off, len)
            count += len
        }
        fun finish(path: String): String {
            job?.ensureActive()
            if (count != size) changed(path)
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }

    /**
     * Compatibility executor. Never accepts raw actions from an old preview:
     * rescan before the first write and verify both entries again per action.
     * Full transactional remote publication/recovery is the next roadmap step.
     */
    suspend fun apply(
        fs: RemoteFileSystem, preview: SyncPlan, resolutions: Map<String, SyncAction>,
        onProgress: (done: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
    ): SyncRunResult = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        val root = File(preview.localRoot)
        val base = preview.remoteRoot
        val fresh = plan(root, fs, base, preview.direction, preview.mirrorDeletes)
        if (fresh != preview) changed(root.path)
        val resolvable = preview.items.filter { it.canResolve }.map { it.relativePath }.toSet()
        require(resolutions.keys == resolvable &&
            resolutions.values.all { it in listOf(SyncAction.UPLOAD, SyncAction.DOWNLOAD, SyncAction.SKIP) })
        val actions = preview.items.map { it to it.chosen(resolutions[it.relativePath]) }.filter { it.second.writes }
        var copied = 0
        var deleted = 0
        var directories = 0
        val failed = ArrayList<String>()
        val failedParents = HashSet<String>()
        actions.forEachIndexed { index, (item, action) ->
            job?.ensureActive()
            val rel = item.relativePath
            onProgress(index, actions.size, rel)
            if (ancestors(rel).any { it in failedParents }) { failed += rel; return@forEachIndexed }
            try {
                val local = safeChild(root, rel)
                val remote = RemotePaths.join(base, rel)
                requireRemoteAncestors(fs, RemotePaths.parent(remote))
                val expectedL = item.local?.copy(sha256 = null)
                val expectedR = item.remote?.copy(sha256 = null)
                if (localEntry(local) != expectedL || fs.stat(remote)?.let(::remoteEntry) != expectedR) changed(rel)
                when (action) {
                    SyncAction.CREATE_LOCAL_DIR -> {
                        if (!safeDirectory(requireNotNull(local.parentFile)) || !local.mkdir()) invalid(rel)
                        directories++
                    }
                    SyncAction.CREATE_REMOTE_DIR -> {
                        requireRemoteDirectory(fs, RemotePaths.parent(remote))
                        fs.mkdir(remote)
                        directories++
                    }
                    SyncAction.UPLOAD -> {
                        requireRemoteDirectory(fs, RemotePaths.parent(remote))
                        local.inputStream().use { fs.upload(it, remote) { job?.ensureActive() } }
                        copied++
                    }
                    SyncAction.DOWNLOAD -> {
                        if (!safeDirectory(requireNotNull(local.parentFile))) invalid(rel)
                        val expected = requireNotNull(item.remote)
                        LocalFileAccess.stagedWrite(local, replace = item.local != null,
                            expected = item.local?.let { it.modified to it.size },
                            verify = { part ->
                                val sink = DigestSink(expected.size, job)
                                part.inputStream().use { it.copyTo(sink, 64 * 1024) }
                                if (sink.finish(rel) != expected.sha256) changed(rel)
                            }) { out -> fs.download(remote, out) { job?.ensureActive() } }
                        if (expected.modified > 0) local.setLastModified(expected.modified)
                        copied++
                    }
                    SyncAction.DELETE_LOCAL -> {
                        if (!local.isFile || !local.delete()) invalid(rel)
                        deleted++
                    }
                    SyncAction.DELETE_REMOTE -> {
                        requireNotNull(item.remote).also { check(it.kind == SyncKind.FILE) }
                        fs.delete(remote, recursive = false)
                        deleted++
                    }
                    else -> error("Non-writing sync action")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed += rel
                failedParents += rel
            }
        }
        onProgress(actions.size, actions.size, "")
        SyncRunResult(copied, deleted, failed, directories)
    }

    private fun ancestors(path: String): Sequence<String> = sequence {
        var parent = path.substringBeforeLast('/', "")
        while (parent.isNotEmpty()) { yield(parent); parent = parent.substringBeforeLast('/', "") }
    }
}
