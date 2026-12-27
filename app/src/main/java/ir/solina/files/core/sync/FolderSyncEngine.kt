package ir.solina.files.core.sync

import ir.solina.files.R
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.remote.RemoteEntry
import ir.solina.files.core.remote.RemoteFileSystem
import ir.solina.files.core.remote.RemotePaths
import ir.solina.files.core.remote.RemoteStreamPump
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

data class SyncRunResult(val copied: Int, val deleted: Int, val failed: List<String>, val directories: Int = 0, val remaining: Int = 0, val recoveryPending: Boolean = false)

/** Read-only, bounded inventory and content comparison; applying a plan is a separate explicit operation. */
object FolderSyncEngine {
    // All sync writes/recovery share one process-wide lock, including different pairs.
    private val lock = Mutex()

    suspend fun preview(
        localRoot: File, fs: RemoteFileSystem, remoteRoot: String, direction: SyncDirection,
        mirrorDeletes: Boolean, store: SyncStateStore,
    ): SyncPlan = withContext(Dispatchers.IO) { lock.withLock {
        store.requireRoots(localRoot, remoteRoot)
        if (store.pending() != null) throw IOException(tr(R.string.sync_recovery_needed))
        plan(localRoot, fs, remoteRoot, direction, mirrorDeletes, store.history())
    } }

    suspend fun plan(
        localRoot: File, fs: RemoteFileSystem, remoteRoot: String, direction: SyncDirection,
        mirrorDeletes: Boolean = false, history: Map<String, SyncEntry> = emptyMap(),
    ): SyncPlan = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        val root = localRoot.absoluteFile
        if (!localRoot.isAbsolute || !safeDirectory(root)) invalid(root.path)
        val base = remoteRoot(remoteRoot)
        val nativeLocal = NativeSyncSnapshot.supported()
        fun localSnapshot(hashes: Boolean = false) =
            if (nativeLocal) NativeSyncSnapshot.read(root, hashes, job) else snapshotLocal(root, job)
        val hashedLocal = if (nativeLocal) localSnapshot(hashes = true) else null
        val localMeta = hashedLocal?.mapValues { (_, entry) -> entry.copy(sha256 = null) } ?: localSnapshot()
        val remoteMeta = snapshotRemote(fs, base, job)
        val local = hashedLocal ?: localMeta.mapValues { (path, entry) ->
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
                val receipt = fs.downloadChecked(absolute, RemoteStreamPump.discard, entry.size) { job?.ensureActive() }
                entry.copy(sha256 = requireNotNull(receipt.sha256))
            }
        }
        // Do not mistake a failed or incomplete enumeration for an empty source.
        // A second metadata walk catches visible changes during streaming hashes.
        if (localSnapshot() != localMeta) changed(root.path)
        if (snapshotRemote(fs, base, job) != remoteMeta) changed(base)
        job?.ensureActive()
        val rows = SyncPlanner.calculate(local, remote, direction, mirrorDeletes, history).map { row ->
            if (!fs.syncNoReplaceRename && row.action in listOf(SyncAction.UPLOAD, SyncAction.DELETE_REMOTE))
                row.copy(action = SyncAction.BLOCKED) else row
        }
        SyncPlan(root.path, base, direction, mirrorDeletes && direction != SyncDirection.TWO_WAY,
            rows.count { it.action == SyncAction.SKIP }, local, remote, rows.filterNot { it.action == SyncAction.SKIP },
            history, fs.syncNoReplaceRename)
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
            // Never transfer another interrupted sync's staging or backup files.
            if (path.substringAfterLast('/').matches(ARTIFACT)) throw IOException(tr(R.string.sync_recovery_needed))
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

    private val ARTIFACT = Regex("\\.solina-sync-[0-9a-f-]{36}\\.(part|bak)")

    private fun same(a: SyncEntry?, b: SyncEntry?): Boolean =
        if (a == null || b == null) a == b else a.sameContent(b)

    private fun localFingerprint(file: File, job: Job?): SyncEntry? {
        val meta = localEntry(file) ?: return null
        if (meta.kind != SyncKind.FILE) return meta
        val sink = DigestSink(meta.size, job)
        file.inputStream().use { it.copyTo(sink, 64 * 1024) }
        if (localEntry(file) != meta) changed(file.path)
        return meta.copy(sha256 = sink.finish(file.path))
    }

    /** stat() alone is not sufficient: FTP/SFTP may report null after an I/O error. */
    private fun remoteMetadata(fs: RemoteFileSystem, path: String): SyncEntry? {
        val parent = RemotePaths.parent(path)
        requireRemoteAncestors(fs, parent)
        val names = HashSet<String>()
        val name = RemotePaths.name(path)
        val entries = fs.listForSync(parent)
        for (entry in entries) {
            if (!SyncPlanner.validName(entry.name) || entry.path != RemotePaths.join(parent, entry.name) ||
                !names.add(entry.name)) invalid(entry.path)
            if (entry.name != name && java.text.Normalizer.normalize(entry.name, java.text.Normalizer.Form.NFC)
                    .equals(java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC), ignoreCase = true))
                changed(path)
        }
        val listed = entries.firstOrNull { it.path == path }?.let(::remoteEntry)
        val stat = fs.stat(path)?.also { if (it.path != path) invalid(path) }?.let(::remoteEntry)
        if (listed != stat) changed(path)
        return listed
    }

    private fun remoteFingerprint(fs: RemoteFileSystem, path: String, job: Job?): SyncEntry? {
        val meta = remoteMetadata(fs, path) ?: return null
        if (meta.kind != SyncKind.FILE) return meta
        val receipt = fs.downloadChecked(path, RemoteStreamPump.discard, meta.size) { job?.ensureActive() }
        if (remoteMetadata(fs, path) != meta) changed(path)
        return meta.copy(sha256 = requireNotNull(receipt.sha256))
    }

    /** A single operation, on one side, with its sibling part and backup. */
    private class Target(val root: File, val fs: RemoteFileSystem, val base: String, val local: Boolean, val job: Job?) {
        fun fingerprint(rel: String): SyncEntry? {
            job?.ensureActive()
            return if (local) localFingerprint(safeChild(root, rel), job)
            else remoteFingerprint(fs, RemotePaths.join(base, rel), job)
        }
        fun rename(from: String, to: String) {
            job?.ensureActive()
            if (fingerprint(to) != null) changed(to)
            if (local) {
                val a = safeChild(root, from); val b = safeChild(root, to)
                if (!safeDirectory(requireNotNull(a.parentFile))) invalid(from)
                // Existing native renameat2(RENAME_NOREPLACE) contract.
                val placeholder = File(a.parentFile, ".solina-unused-" + java.util.UUID.randomUUID())
                if (NativeBridge.tryRenameGroup(arrayOf(a.path, b.path, placeholder.path), true)?.singleOrNull() != 1)
                    changed(to)
            } else {
                if (!fs.syncNoReplaceRename) throw IOException(tr(R.string.sync_remote_publish_unsupported))
                fs.rename(RemotePaths.join(base, from), RemotePaths.join(base, to))
            }
        }
        fun removeVerified(rel: String, expected: SyncEntry) {
            if (!same(fingerprint(rel), expected) || expected.kind != SyncKind.FILE) changed(rel)
            job?.ensureActive()
            if (local) {
                if (!safeChild(root, rel).delete()) invalid(rel)
            } else fs.delete(RemotePaths.join(base, rel), recursive = false)
            if (fingerprint(rel) != null) changed(rel)
        }
        fun mkdir(rel: String) {
            if (fingerprint(rel) != null) changed(rel)
            if (local) {
                val file = safeChild(root, rel)
                if (!safeDirectory(requireNotNull(file.parentFile)) || !file.mkdir()) invalid(rel)
            } else fs.mkdir(RemotePaths.join(base, rel))
        }
        fun stage(rel: String, part: String, expected: SyncEntry) {
            if (fingerprint(part) != null) changed(part)
            if (local) {
                val file = safeChild(root, part)
                if (!safeDirectory(requireNotNull(file.parentFile)) || !file.createNewFile()) invalid(part)
                FileOutputStream(file).use { output ->
                    val receipt = fs.downloadChecked(RemotePaths.join(base, rel), output, expected.size) { job?.ensureActive() }
                    if (receipt.sha256 != expected.sha256) changed(rel)
                    output.fd.sync()
                }
                // Best effort, as for the previous local download path.
                if (expected.modified > 0) file.setLastModified(expected.modified)
            } else {
                val file = safeChild(root, rel)
                file.inputStream().use { fs.uploadForSync(it, RemotePaths.join(base, part)) { job?.ensureActive() } }
            }
        }
    }

    private fun updateHistory(history: MutableMap<String, SyncEntry>, path: String, a: SyncEntry?, b: SyncEntry?) {
        if (a == null && b == null) history.remove(path)
        else if (a != null && same(a, b)) history[path] = a.copy(modified = 0)
        // Unresolved conflicts retain the last actually shared fingerprint.
    }

    private fun verifyPair(source: Target, target: Target, checkpoint: SyncCheckpoint) {
        val rel = checkpoint.item.relativePath
        if (source.fingerprint(rel) != checkpoint.source || target.fingerprint(rel) != checkpoint.before) changed(rel)
    }

    private fun finishCommitted(
        source: Target, target: Target, record: SyncCheckpoint, store: SyncStateStore,
        history: MutableMap<String, SyncEntry>,
    ) {
        val rel = record.item.relativePath
        val a = source.fingerprint(rel)
        val b = target.fingerprint(rel)
        if (!same(a, record.source) || !same(b, record.after)) changed(rel)
        // Save baseline before any backup is destroyed. If saving fails,
        // leave the committed journal available to recover, never replay.
        updateHistory(history, rel, a, b)
        store.saveHistory(history)
        val backup = target.fingerprint(record.backup)
        if (backup != null) {
            val before = record.before ?: changed(record.backup)
            target.removeVerified(record.backup, before)
        }
        val part = target.fingerprint(record.part)
        if (part != null) {
            val after = record.after ?: changed(record.part)
            target.removeVerified(record.part, after)
        }
        store.checkpoint(null)
    }

    /**
     * Execute only the reviewed snapshot. Stop the batch at the first uncertain
     * result; never replay a partly completed transfer using another backend.
     */
    suspend fun apply(
        fs: RemoteFileSystem, preview: SyncPlan, resolutions: Map<String, SyncAction>, store: SyncStateStore,
        onProgress: (done: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
    ): SyncRunResult = withContext(Dispatchers.IO) { lock.withLock {
        val job = currentCoroutineContext()[Job]
        val root = File(preview.localRoot)
        val base = preview.remoteRoot
        store.requireRoots(root, base)
        if (store.pending() != null) throw IOException(tr(R.string.sync_recovery_needed))
        val history = store.history().toMutableMap()
        if (history != preview.history) changed(root.path)
        val fresh = plan(root, fs, base, preview.direction, preview.mirrorDeletes, history.toMap())
        if (fresh != preview) changed(root.path)
        val resolvable = preview.items.filter { it.canResolve }.map { it.relativePath }.toSet()
        require(resolutions.keys == resolvable &&
            resolutions.values.all { it in listOf(SyncAction.UPLOAD, SyncAction.DOWNLOAD, SyncAction.SKIP) })
        require(fs.syncNoReplaceRename || resolutions.values.none { it == SyncAction.UPLOAD })
        val actions = preview.items.map { it to it.chosen(resolutions[it.relativePath]) }.filter { it.second.writes }
        val blocked = preview.items.filter { it.action == SyncAction.BLOCKED }.map { it.relativePath }.toSet()
        for (path in history.keys.toList()) if (path !in fresh.localSnapshot && path !in fresh.remoteSnapshot) history.remove(path)
        for ((path, a) in fresh.localSnapshot) if (path !in blocked)
            updateHistory(history, path, a, fresh.remoteSnapshot[path])
        store.saveHistory(history)
        var copied = 0; var deleted = 0; var directories = 0
        for ((index, pair) in actions.withIndex()) {
            job?.ensureActive()
            val (item, action) = pair
            val rel = item.relativePath
            onProgress(index, actions.size, rel)
            try {
                var record = SyncCheckpoint(item, action)
                val target = Target(root, fs, base, record.localTarget, job)
                val source = Target(root, fs, base, !record.localTarget, job)
                verifyPair(source, target, record)
                if (target.fingerprint(record.part) != null || target.fingerprint(record.backup) != null) changed(rel)
                store.checkpoint(record)
                when (action) {
                    SyncAction.CREATE_LOCAL_DIR, SyncAction.CREATE_REMOTE_DIR -> target.mkdir(rel)
                    else -> {
                        if (record.after != null) {
                            target.stage(rel, record.part, requireNotNull(record.after))
                            if (!same(target.fingerprint(record.part), record.after)) changed(record.part)
                        }
                        // Re-read both contents, not merely their timestamps, after the long copy.
                        verifyPair(source, target, record)
                        if (record.before != null) {
                            record = record.copy(phase = SyncCheckpoint.Phase.PARK)
                            store.checkpoint(record)
                            target.rename(rel, record.backup)
                            if (!same(target.fingerprint(record.backup), record.before)) changed(record.backup)
                        }
                        // A racing file at the destination must not be overwritten.
                        if (source.fingerprint(rel) != record.source || target.fingerprint(rel) != null) changed(rel)
                        if (record.after != null) {
                            record = record.copy(phase = SyncCheckpoint.Phase.PUBLISH)
                            store.checkpoint(record)
                            target.rename(record.part, rel)
                        }
                    }
                }
                if (!same(source.fingerprint(rel), record.source) || !same(target.fingerprint(rel), record.after)) changed(rel)
                record = record.copy(phase = SyncCheckpoint.Phase.COMMITTED)
                store.checkpoint(record)
                finishCommitted(source, target, record, store, history)
                when (action) {
                    SyncAction.UPLOAD, SyncAction.DOWNLOAD -> copied++
                    SyncAction.DELETE_LOCAL, SyncAction.DELETE_REMOTE -> deleted++
                    else -> directories++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock SyncRunResult(copied, deleted, listOf(rel), directories, actions.size - index - 1, store.hasPending())
            }
        }
        onProgress(actions.size, actions.size, "")
        SyncRunResult(copied, deleted, emptyList(), directories)
    } }

    /**
     * Explicit recovery reconciles one interrupted operation using its recorded
     * fingerprints. Restore an old parked version only to an absent name.
     * Unknown or partial artifacts are left for manual examination. No remaining
     * actions are replayed: the user must approve a new preview.
     */
    suspend fun recover(
        localRoot: File, fs: RemoteFileSystem, remoteRoot: String, store: SyncStateStore,
    ) = withContext(Dispatchers.IO) { lock.withLock {
        store.requireRoots(localRoot, remoteRoot)
        val record = store.pending() ?: return@withLock
        val job = currentCoroutineContext()[Job]
        val root = localRoot.absoluteFile
        val base = remoteRoot(remoteRoot)
        val target = Target(root, fs, base, record.localTarget, job)
        val source = Target(root, fs, base, !record.localTarget, job)
        val rel = record.item.relativePath
        val current = target.fingerprint(rel)
        val backup = target.fingerprint(record.backup)
        val part = target.fingerprint(record.part)
        val history = store.history().toMutableMap()

        if (record.phase == SyncCheckpoint.Phase.COMMITTED ||
            (record.phase == SyncCheckpoint.Phase.PUBLISH && part == null &&
                same(current, record.after) && same(backup, record.before) &&
                same(source.fingerprint(rel), record.source))) {
            val committed = record.copy(phase = SyncCheckpoint.Phase.COMMITTED)
            store.checkpoint(committed)
            finishCommitted(source, target, committed, store, history)
            return@withLock
        }
        if (record.action in listOf(SyncAction.CREATE_LOCAL_DIR, SyncAction.CREATE_REMOTE_DIR)) {
            // Never delete a possibly populated directory when recovering.
            if (current != null && current.kind != SyncKind.DIRECTORY) changed(rel)
            store.checkpoint(null)
            return@withLock
        }
        if (backup != null) {
            if (!same(backup, record.before) || current != null) changed(rel)
            target.rename(record.backup, rel)
            if (!same(target.fingerprint(rel), record.before)) changed(rel)
        } else if (!same(current, record.before)) changed(rel)
        if (part != null) {
            // A partial/modified file has no verified identity. Preserve it,
            // expose its exact name, and require manual examination/removal.
            val expected = record.after ?: changed(record.part)
            target.removeVerified(record.part, expected)
        }
        store.checkpoint(null)
    } }
    /** After manual reconciliation, discard only the record, never any user data. */
    suspend fun acknowledgeRecovery(
        localRoot: File, fs: RemoteFileSystem, remoteRoot: String, store: SyncStateStore,
    ) = withContext(Dispatchers.IO) { lock.withLock {
        store.requireRoots(localRoot, remoteRoot)
        val record = store.pending() ?: return@withLock
        val target = Target(localRoot.absoluteFile, fs, remoteRoot(remoteRoot), record.localTarget, currentCoroutineContext()[Job])
        if (target.fingerprint(record.part) != null || target.fingerprint(record.backup) != null)
            throw IOException(tr(R.string.sync_recovery_artifacts))
        val history = store.history().toMutableMap()
        history.remove(record.item.relativePath)
        store.saveHistory(history)
        store.checkpoint(null)
    } }

}
