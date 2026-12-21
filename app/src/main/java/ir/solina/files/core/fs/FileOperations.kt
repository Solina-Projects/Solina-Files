package ir.solina.files.core.fs

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.model.FileItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

sealed interface OpProgress {
    data class Running(
        val currentName: String,
        val doneBytes: Long,
        val totalBytes: Long,
        val doneFiles: Int,
        val totalFiles: Int,
    ) : OpProgress

    data class Finished(
        val okCount: Int,
        val failed: List<String>,
        val skipped: List<String> = emptyList(),
        val created: List<String> = emptyList(),
        val completedSources: Set<String> = emptySet(),
        val copies: List<CopyResult> = emptyList(),
        val replacedExisting: Boolean = false,
        val renameFailures: List<String> = emptyList(),
    ) : OpProgress
}

enum class Conflict { OVERWRITE, SKIP, KEEP_BOTH }

data class LinkRequest(val name: String, val target: String)

object FileOperations {
    fun validateName(name: String): String? = when {
        name.isBlank() -> tr(R.string.files_name_empty)
        name == "." || name == ".." -> tr(R.string.common_invalid_name)
        name.contains('/') -> tr(R.string.files_name_slash)
        name.contains('\u0000') -> tr(R.string.files_name_bad_char)
        name.toByteArray(Charsets.UTF_8).size > 255 -> tr(R.string.files_name_too_long)
        else -> null
    }

    suspend fun mkdir(parent: String, name: String, access: FileAccess = LocalFileAccess): Result<FileItem> = io {
        validateName(name)?.let { return@io Result.failure(IllegalArgumentException(it)) }
        val f = access.child(access.file(parent), name)
        when {
            FsUtil.exists(f, access) -> Result.failure(IllegalStateException(tr(R.string.files_item_exists)))
            f.mkdirs() -> Result.success(itemOf(f, access))
            else -> Result.failure(IllegalStateException(tr(R.string.files_mkdir_failed)))
        }
    }

    suspend fun newFile(parent: String, name: String, access: FileAccess = LocalFileAccess): Result<FileItem> = io {
        validateName(name)?.let { return@io Result.failure(IllegalArgumentException(it)) }
        val f = access.child(access.file(parent), name)
        when {
            FsUtil.exists(f, access) -> Result.failure(IllegalStateException(tr(R.string.files_item_exists)))
            runCatching { f.createNewFile() }.getOrDefault(false) -> Result.success(itemOf(f, access))
            else -> Result.failure(IllegalStateException(tr(R.string.files_create_failed)))
        }
    }

    private fun sameEntry(src: File, dst: File): Boolean = runCatching {
        val a = android.system.Os.lstat(src.path)
        val b = android.system.Os.lstat(dst.path)
        a.st_dev == b.st_dev && a.st_ino == b.st_ino && src.name.equals(dst.name, ignoreCase = true)
    }.getOrDefault(false)

    suspend fun rename(item: FileItem, newName: String, access: FileAccess = LocalFileAccess): Result<FileItem> = io {
        validateName(newName)?.let { return@io Result.failure(IllegalArgumentException(it)) }
        val src = access.file(item.path)
        val parent = src.parentFile ?: return@io Result.failure(IllegalStateException(tr(R.string.files_rename_root)))
        val dst = access.child(parent, newName)
        when {
            newName == src.name -> Result.success(item)
            FsUtil.exists(dst, access) && (access.isRoot || !sameEntry(src, dst)) ->
                Result.failure(IllegalStateException(tr(R.string.files_name_exists)))
            src.renameTo(dst) -> Result.success(itemOf(dst, access))
            else -> Result.failure(IllegalStateException(tr(R.string.files_rename_failed)))
        }
    }

    suspend fun setModified(paths: List<String>, millis: Long, access: FileAccess = LocalFileAccess): Int = io {
        paths.count { access.file(it).setLastModified(millis) }
    }

    fun delete(items: List<FileItem>, access: FileAccess = LocalFileAccess): Flow<OpProgress> = flow {
        val total = items.size
        var done = 0
        val failed = mutableListOf<String>()
        for (item in items) {
            currentCoroutineContext().ensureActive()
            emit(OpProgress.Running(item.name, done.toLong(), total.toLong(), done, total))
            if (runCatching { FsUtil.deleteRecursively(access.file(item.path), access) }.getOrDefault(false)) done++
            else failed += item.name
        }
        emit(OpProgress.Finished(done, failed))
    }.flowOn(Dispatchers.IO)

    fun copy(
        items: List<FileItem>,
        destDir: String,
        conflict: Conflict = Conflict.KEEP_BOTH,
        from: FileAccess = LocalFileAccess,
        to: FileAccess = from,
        keepTime: Boolean = true,
    ): Flow<OpProgress> = transfer(items, destDir, move = false, conflict, from, to, keepTime)

    fun move(
        items: List<FileItem>,
        destDir: String,
        conflict: Conflict = Conflict.OVERWRITE,
        from: FileAccess = LocalFileAccess,
        to: FileAccess = from,
    ): Flow<OpProgress> = transfer(items, destDir, move = true, conflict, from, to, keepTime = true)

    fun createLinks(
        destDir: String,
        requests: List<LinkRequest>,
        access: FileAccess = LocalFileAccess,
        keepBoth: Boolean = true,
    ): Flow<OpProgress> = flow {
        val dest = access.file(destDir)
        val total = requests.size
        val failed = mutableListOf<String>()
        val created = mutableListOf<String>()
        requests.forEachIndexed { i, r ->
            currentCoroutineContext().ensureActive()
            emit(OpProgress.Running(r.name, i.toLong(), total.toLong(), i, total))
            validateName(r.name)?.let {
                failed += tr(R.string.files_item_error, r.name, it)
                return@forEachIndexed
            }
            var link = access.child(dest, r.name)
            if (FsUtil.exists(link, access)) {
                if (!keepBoth) {
                    failed += tr(R.string.files_link_exists, r.name)
                    return@forEachIndexed
                }
                link = FsUtil.uniqueSibling(link, isDirectory = false, access = access)
            }
            try {
                access.createSymlink(link, r.target)
                created += link.absolutePath
            } catch (e: IOException) {
                failed += tr(R.string.files_item_error, r.name, e.message)
            }
        }
        emit(OpProgress.Finished(created.size, failed, created = created))
    }.flowOn(Dispatchers.IO)

    fun itemOf(f: File, access: FileAccess = LocalFileAccess): FileItem =
        if (!access.isRoot) {
            FileItem.of(f)
        } else {
            val dir = f.isDirectory
            FileItem(
                name = f.name,
                path = f.absolutePath,
                isDirectory = dir,
                size = if (dir) 0L else f.length(),
                lastModified = f.lastModified(),
                isHidden = f.name.startsWith('.'),
                canRead = f.canRead(),
                isSymlink = access.isSymlink(f),
            )
        }

    private fun transfer(
        items: List<FileItem>,
        destDir: String,
        move: Boolean,
        conflict: Conflict,
        from: FileAccess,
        to: FileAccess,
        keepTime: Boolean,
    ): Flow<OpProgress> = kotlinx.coroutines.flow.channelFlow {
        val dest = to.file(destDir)
        val context = currentCoroutineContext()
        val control = context[TransferControl]
        val measured = items.associate { item ->
            item.path to FsUtil.sizeOf(from.file(item.path), from) {
                control?.checkpoint(context) ?: context.ensureActive()
            }
        }
        val totalBytes = measured.values.sum()
        val completed = mutableSetOf<String>()
        val copies = mutableListOf<CopyResult>()
        var replacedExisting = false
        val localCopy = !move && from === LocalFileAccess && to === LocalFileAccess
        val totalFiles = items.size
        var doneBytes = 0L
        var done = 0
        val failed = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val created = mutableListOf<String>()

        for ((index, item) in items.withIndex()) {
            control?.checkpoint(context) ?: context.ensureActive()
            control?.beforeItem?.invoke(index)
            send(OpProgress.Running(item.name, doneBytes, totalBytes, done, totalFiles))
            val src = from.file(item.path)

            // A queued request must not move a replacement for the selected file.
            if (move && from === LocalFileAccess && to === LocalFileAccess &&
                (src.isDirectory != item.isDirectory || (!item.isDirectory &&
                    (src.length() != item.size || src.lastModified() != item.lastModified)))
            ) {
                failed += item.name
                continue
            }
            if (src.isDirectory && !from.isSymlink(src) && FsUtil.isSameOrDescendant(src, dest)) {
                if (localCopy) copies += CopyResult(item.path, dest.path, CopyStatus.FAILED)
                failed += tr(if (move) R.string.files_move_into_itself else R.string.files_copy_into_itself, item.name)
                continue
            }
            val sameDir = src.parentFile?.let { parent ->
                runCatching { parent.canonicalPath == dest.canonicalPath }.getOrDefault(false)
            } ?: false
            if (move && sameDir) {
                skipped += item.name
                continue
            }

            var target = to.child(dest, src.name)
            var merge = false
            val targetExisted = FsUtil.exists(target, to)
            if (targetExisted) {
                when (if (sameDir) Conflict.KEEP_BOTH else conflict) {
                    Conflict.SKIP -> {
                        if (localCopy) copies += CopyResult(item.path, target.path, CopyStatus.SKIPPED)
                        skipped += item.name
                        continue
                    }
                    Conflict.KEEP_BOTH -> target = FsUtil.uniqueSibling(target, src.isDirectory, to)
                    Conflict.OVERWRITE -> {
                        if (src.isDirectory && target.isDirectory && !to.isSymlink(target)) {
                            merge = true
                        } else if (src.isDirectory || target.isDirectory || to.isSymlink(target)) {
                            if (localCopy) copies += CopyResult(item.path, target.path, CopyStatus.FAILED)
                            failed += tr(R.string.files_cannot_replace, item.name)
                            continue
                        }
                    }
                }
            }

            control?.checkpoint(context)
            var last = 0L
            val start = copies.size
            val bytesCopied = try {
                transferOne(src, target, move, merge, from, to, keepTime,
                    conflict == Conflict.OVERWRITE && !sameDir && (targetExisted || !move),
                    measured[item.path], if (localCopy) copies else null,
                ) { bytes ->
                    control?.checkpoint(context) ?: context.ensureActive()
                    val now = System.nanoTime()
                    if (now - last >= 200_000_000L) {
                        trySend(OpProgress.Running(item.name, doneBytes + bytes, totalBytes, done, totalFiles))
                        last = now
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                -1L
            }
            if (bytesCopied >= 0) {
                done++
                if (move && targetExisted && conflict == Conflict.OVERWRITE) replacedExisting = true
                completed += item.path
                doneBytes += bytesCopied
                created += target.absolutePath
            } else {
                if (localCopy && copies.size == start) copies += CopyResult(item.path, target.path, CopyStatus.FAILED)
                failed += item.name
            }
        }
        send(OpProgress.Finished(done, failed, skipped, created, completed, copies, replacedExisting))
    }.flowOn(Dispatchers.IO)

    /**
     * Copies/moves one top-level item. Returns the number of bytes actually
     * copied/moved, or -1 on failure. The byte count is accumulated by
     * [FsUtil.copyTree]/[FsUtil.move] while the transfer runs, so callers no
     * longer need a second [FsUtil.sizeOf] walk over the just-written tree.
     */
    private fun transferOne(src: File, target: File, move: Boolean, merge: Boolean, from: FileAccess, to: FileAccess, keepTime: Boolean, overwrite: Boolean, measuredSize: Long?, copies: MutableList<CopyResult>?, report: (Long) -> Unit): Long {
        var bytes = 0L
        val onBytesCopied: (Long) -> Unit = { bytes += it; report(bytes) }
        val ok = if (copies != null) {
            VerifiedCopy.tree(src, target, overwrite, keepTime, copies, onBytesCopied)
        } else if (move && from === LocalFileAccess && to === LocalFileAccess) {
            VerifiedMove.run(src, target, overwrite, onBytesCopied).also {
                if (it && bytes == 0L) bytes = measuredSize ?: 0L
            }
        } else if (merge) {
            val inventory = if (move) MoveInventory(from).apply { capture(src) } else null
            val copied = FsUtil.copyTree(src, target, from, overwrite = true, to = to, keepTime = move || keepTime, onBytesCopied = onBytesCopied)
            copied && (inventory == null || inventory.removeUnchanged())
        } else if (move) {
            FsUtil.move(src, target, from, to, overwrite, measuredSize, onBytesCopied = onBytesCopied)
        } else {
            FsUtil.copyTree(src, target, from, overwrite = overwrite, to = to, keepTime = keepTime, onBytesCopied = onBytesCopied)
        }
        return if (ok) bytes else -1
    }

    private suspend fun <T> io(block: suspend CoroutineScope.() -> T): T =
        withContext(Dispatchers.IO) { block() }
}
