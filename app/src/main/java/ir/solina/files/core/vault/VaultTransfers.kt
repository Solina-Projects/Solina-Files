package ir.solina.files.core.vault

import ir.solina.files.core.fs.stagedWrite

import ir.solina.files.R
import ir.solina.files.core.fs.Conflict
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.remote.RemotePaths
import ir.solina.files.core.remote.RemoteUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

object VaultTransfers {

    fun moveIn(items: List<FileItem>, store: VaultStore, dir: String, conflict: Conflict): Flow<OpProgress> = channelFlow {
        val sources = items.map { File(it.path) }
        var totalBytes = 0L
        var totalFiles = 0
        for (src in sources) {
            if (LocalFileAccess.isSymlink(src)) continue
            if (src.isDirectory) {
                walk(src) { f ->
                    totalBytes += f.length()
                    totalFiles++
                }
            } else {
                totalBytes += src.length()
                totalFiles++
            }
        }
        val progress = Progress(totalBytes, totalFiles) { trySend(it) }
        var ok = 0
        val failed = ArrayList<String>()
        val skipped = ArrayList<String>()
        val created = ArrayList<String>()
        for (src in sources) {
            ensureActive()
            try {
                if (LocalFileAccess.isSymlink(src)) {
                    failed += tr(R.string.vault_err_link, src.name)
                    continue
                }
                val target = target(store, dir, src.name, src.isDirectory, conflict)
                if (target == null) {
                    skipped += src.name
                    continue
                }
                val inventory = ir.solina.files.core.fs.MoveInventory().apply { capture(src) }
                val clean = copyIn(store, src, target, progress)
                created += RemoteUri.of(Vault.ID, target)
                if (!clean) {
                    failed += tr(R.string.vault_err_kept_links, src.name)
                } else if (!inventory.removeUnchanged()) {
                    failed += tr(R.string.vault_err_kept_original, src.name)
                } else {
                    ok++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += "${src.name}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        send(OpProgress.Finished(ok, failed, skipped, created))
    }.flowOn(Dispatchers.IO)

    private class RestorePlan(
        val top: String,
        val files: List<Pair<VaultEntry, File>>,
        val totalBytes: Long,
        val totalFiles: Int,
        val emptyDirs: Set<String>?,
        val deleteDirs: List<VaultEntry>?,
    )

    fun restore(paths: List<String>, store: VaultStore, fallback: File, conflict: Conflict): Flow<OpProgress> = channelFlow {
        // Whole-tree restore planning in Rust (op 107) for larger vaults:
        // length ordering, origin/fallback targets, empty-folder and
        // folder-deletion order, totals. Conflict handling and I/O below
        // stay in Kotlin; any null plan uses the original planning.
        val snapshot = runCatching { store.snapshotEntries() }.getOrNull()
            ?.takeIf { it.size >= NativeVaultLogic.MIN_NATIVE_ROWS }
        val plans = paths.map { p ->
            val top = RemotePaths.normalize(p)
            val native = snapshot?.let {
                NativeVaultLogic.restore(it, p, fallback.path)
                    ?.takeIf { plan -> plan.status == 0 && plan.top == top }
            }
            if (native != null && snapshot != null) {
                RestorePlan(
                    top,
                    native.items.map { item -> snapshot[item.index] to File(item.wanted) },
                    native.totalBytes,
                    native.totalFiles,
                    native.items.filter { it.emptyDir }
                        .mapTo(HashSet()) { snapshot[it.index].path },
                    native.deleteDirs.map { snapshot[it] },
                )
            } else {
                val base = RemotePaths.parent(top)
                val files = store.tree(top).sortedBy { it.path.length }.map { e ->
                    val relative = if (base == "/") e.path.removePrefix("/") else e.path.removePrefix("$base/")
                    e to (e.origin?.let(::File) ?: File(fallback, relative))
                }
                RestorePlan(
                    top, files,
                    files.sumOf { it.first.size },
                    files.count { !it.first.dir },
                    null, null,
                )
            }
        }
        val totalBytes = plans.sumOf { it.totalBytes }
        val totalFiles = plans.sumOf { it.totalFiles }
        val progress = Progress(totalBytes, totalFiles) { trySend(it) }
        var ok = 0
        val failed = ArrayList<String>()
        val skipped = ArrayList<String>()
        val created = ArrayList<String>()
        for (plan in plans) {
            val top = plan.top
            val files = plan.files
            ensureActive()
            var clean = true
            for ((entry, wanted) in files) {
                ensureActive()
                val name = RemotePaths.name(entry.path)
                try {
                    if (entry.dir) {
                        val empty = plan.emptyDirs?.contains(entry.path)
                            ?: files.none { (child, _) -> child.path.startsWith(entry.path.trimEnd('/') + "/") }
                        if (empty && !wanted.isDirectory && !wanted.mkdirs())
                            throw IOException(wanted.path)
                        continue
                    }
                    val target = localTarget(wanted, conflict)
                    if (target == null) {
                        skipped += name
                        clean = false
                        continue
                    }
                    target.parentFile?.mkdirs()
                    LocalFileAccess.stagedWrite(target, replace = conflict == Conflict.OVERWRITE) { out ->
                        if (store.read(entry.path, out) { n -> progress.bytes(name, n) } != entry.size) {
                            throw IOException(target.path)
                        }
                    }
                    if (entry.modified > 0) target.setLastModified(entry.modified)
                    store.delete(entry.path, recursive = false)
                    created += target.path
                    progress.fileDone(name, entry.size)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    clean = false
                    failed += "$name: ${e.message ?: e.javaClass.simpleName}"
                }
            }
            if (clean) {
                try {
                    val dirs = plan.deleteDirs
                        ?: files.asReversed().map { it.first }
                            .filter { it.dir && it.path != "/" }
                    for (entry in dirs) {
                        store.delete(entry.path, recursive = false)
                    }
                    ok++
                } catch (e: IOException) {
                    failed += "$top: ${e.message}"
                }
            }
        }
        send(OpProgress.Finished(ok, failed, skipped, created))
    }.flowOn(Dispatchers.IO)

    private fun walk(dir: File, onFile: (File) -> Unit) {
        dir.listFiles()?.forEach { f ->
            if (LocalFileAccess.isSymlink(f)) return@forEach
            if (f.isDirectory) walk(f, onFile) else onFile(f)
        }
    }

    private fun copyIn(store: VaultStore, src: File, target: String, progress: Progress): Boolean {
        if (src.isDirectory) {
            if (store.stat(target)?.dir != true) store.mkdir(target, origin = src.absolutePath)
            val children = src.listFiles() ?: throw IOException(tr(R.string.vault_err_read, src.name))
            var clean = true
            val ordered = if (children.size >= NativeVaultLogic.MIN_NATIVE_NAMES) {
                NativeVaultLogic.sortNames(children.map { it.name })
                    ?.map { children[it] }
            } else null
            for (child in ordered ?: children.sortedBy { it.name }) {
                if (LocalFileAccess.isSymlink(child)) {
                    clean = false
                    continue
                }
                if (!copyIn(store, child, RemotePaths.join(target, child.name), progress)) clean = false
            }
            return clean
        }
        if (store.stat(target)?.dir == true) throw IOException(tr(R.string.vault_err_is_folder, RemotePaths.name(target)))
        src.inputStream().use { input ->
            store.write(target, input, origin = src.absolutePath, modified = src.lastModified()) { n -> progress.bytes(src.name, n) }
        }
        progress.fileDone(src.name, src.length())
        return true
    }

    private fun target(store: VaultStore, dir: String, name: String, isDirectory: Boolean, conflict: Conflict): String? {
        val snapshot = runCatching { store.snapshotEntries() }.getOrNull()
            ?.takeIf { it.size >= NativeVaultLogic.MIN_NATIVE_ROWS }
        if (snapshot != null) {
            val conflictCode = when (conflict) {
                Conflict.SKIP -> 0
                Conflict.OVERWRITE -> 1
                Conflict.KEEP_BOTH -> 2
            }
            NativeVaultLogic.importTarget(snapshot, dir, name, isDirectory, conflictCode)
                ?.let { plan ->
                    // Status 1 (missing dir) falls through so store.list
                    // throws the original exception.
                    if (plan.status == 0) return plan.target
                    if (plan.status == 2) return null
                }
        }
        val taken = store.list(dir).mapTo(HashSet()) { RemotePaths.name(it.path) }
        if (name !in taken) return RemotePaths.join(dir, name)
        return when (conflict) {
            Conflict.SKIP -> null
            Conflict.OVERWRITE -> RemotePaths.join(dir, name)
            Conflict.KEEP_BOTH -> RemotePaths.join(dir, FsUtil.uniqueName(name, isDirectory) { it in taken })
        }
    }

    private fun localTarget(wanted: File, conflict: Conflict): File? {
        if (!wanted.exists()) return wanted
        return when (conflict) {
            Conflict.SKIP -> null
            Conflict.OVERWRITE -> wanted.takeIf { it.isFile } ?: FsUtil.uniqueSibling(wanted, false)
            Conflict.KEEP_BOTH -> FsUtil.uniqueSibling(wanted, false)
        }
    }

    private class Progress(private val totalBytes: Long, private val totalFiles: Int, private val emit: (OpProgress) -> Unit) {
        private var doneBytes = 0L
        private var doneFiles = 0
        private var lastReported = 0L

        fun bytes(name: String, inFile: Long) {
            if (inFile - lastReported < 256 * 1024) return
            lastReported = inFile
            emit(OpProgress.Running(name, doneBytes + inFile, totalBytes, doneFiles, totalFiles))
        }

        fun fileDone(name: String, size: Long) {
            doneBytes += size.coerceAtLeast(0)
            doneFiles++
            lastReported = 0
            emit(OpProgress.Running(name, doneBytes, totalBytes, doneFiles, totalFiles))
        }
    }
}
