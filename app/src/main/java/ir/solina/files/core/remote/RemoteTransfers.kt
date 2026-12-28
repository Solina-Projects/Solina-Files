package ir.solina.files.core.remote

import ir.solina.files.core.fs.stagedWrite
import ir.solina.files.core.fs.MoveInventory

import ir.solina.files.R
import ir.solina.files.core.fs.Conflict
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.model.FileItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.IOException

sealed interface Place {
    data class Local(val dir: String) : Place
    data class Remote(val connectionId: String, val dir: String) : Place

    companion object {
        fun of(path: String): Place = RemoteUri.parse(path)?.let { (id, p) -> Remote(id, p) } ?: Local(path)
    }
}

internal fun requireUploadListing(children: Array<File>?, failure: () -> String): List<File> =
    children?.let { NativeRemoteInventory.uploads(it) } ?: throw IOException(failure())

object RemoteTransfers {

    fun transfer(
        items: List<FileItem>,
        to: Place,
        move: Boolean,
        conflict: Conflict,
        sessions: RemoteSessions,
        tempDir: File,
    ): Flow<OpProgress> = channelFlow {
        val sources = items.map(Source::of)
        var totalBytes = 0L
        var totalFiles = 0
        for (s in sources) {
            val (b, f) = measure(s, sessions) { ensureActive() }
            if (b < 0 || f < 0 || b > Long.MAX_VALUE - totalBytes || f > Int.MAX_VALUE - totalFiles)
                throw IOException(tr(R.string.remote_stream_invalid))
            totalBytes += b
            totalFiles += f
        }
        val progress = Progress(totalBytes, totalFiles, { ensureActive() }) { trySend(it) }
        val created = ArrayList<String>()
        val failed = ArrayList<String>()
        val skipped = ArrayList<String>()
        var ok = 0
        val completed = mutableSetOf<String>()
        for ((index, s) in sources.withIndex()) {
            ensureActive()
            try {
                val result = transferOne(s, to, move, conflict, sessions, tempDir, progress)
                if (result == null) skipped += s.name else {
                    completed += items[index].path
                    created += result
                    ok++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += "${s.name}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        send(OpProgress.Finished(ok, failed, skipped, created, completed))
    }.flowOn(Dispatchers.IO)

    fun delete(items: List<FileItem>, sessions: RemoteSessions): Flow<OpProgress> = channelFlow {
        var ok = 0
        val failed = ArrayList<String>()
        items.forEachIndexed { i, item ->
            ensureActive()
            val location = RemoteUri.parse(item.path)
            if (location == null) {
                failed += tr(R.string.remote_not_on_storage_item, item.name)
                return@forEachIndexed
            }
            trySend(OpProgress.Running(item.name, 0, 0, i, items.size))
            try {
                sessions.use(location.first) { fs -> fs.delete(location.second, recursive = item.isDirectory) }
                ok++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += "${item.name}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        send(OpProgress.Finished(ok, failed))
    }.flowOn(Dispatchers.IO)

    private suspend fun transferOne(
        s: Source,
        to: Place,
        move: Boolean,
        conflict: Conflict,
        sessions: RemoteSessions,
        tempDir: File,
        progress: Progress,
    ): String? = when (s) {
        is Source.Local -> when (to) {
            is Place.Local -> throw IllegalArgumentException("Local copies go through FileOperations")
            is Place.Remote -> sessions.use(to.connectionId) { fs ->
                val target = remoteTarget(fs, to.dir, s.name, s.isDirectory, conflict) ?: return@use null
                val inventory = if (move) MoveInventory().apply { capture(s.file) { progress.check() } } else null
                upload(fs, s.file, target, progress, conflict == Conflict.OVERWRITE)
                if (inventory != null && !inventory.removeUnchanged { file ->
                    val dst = if (file == s.file) target else RemotePaths.join(target, file.relativeTo(s.file).invariantSeparatorsPath)
                    RemoteMoveInventory.matchesLocal(fs, file, dst) { progress.check() }
                }) throw IOException(tr(R.string.remote_copied_not_removed))
                RemoteUri.of(to.connectionId, target)
            }
        }
        is Source.Remote -> when (to) {
            is Place.Local -> {
                val target = localTarget(File(to.dir), s.name, s.isDirectory, conflict)
                if (target == null) null else {
                    sessions.use(s.id) { fs ->
                        val inventory = if (move) RemoteMoveInventory.capture(fs, s.path, s.isDirectory, s.size) { progress.check() } else null
                        download(fs, s.path, s.isDirectory, s.size, target, progress, conflict == Conflict.OVERWRITE)
                        inventory?.remove(fs, target) { progress.check() }
                    }
                    target.path
                }
            }
            is Place.Remote -> when {
                s.id == to.connectionId && s.isDirectory &&
                    (RemotePaths.normalize(to.dir) == s.path || RemotePaths.normalize(to.dir).startsWith("${s.path}/")) ->
                    throw IOException(tr(R.string.remote_unsafe_listing))
                s.id == to.connectionId && conflict == Conflict.OVERWRITE &&
                    RemotePaths.parent(s.path) == RemotePaths.normalize(to.dir) -> null
                move && s.id == to.connectionId && RemotePaths.parent(s.path) == RemotePaths.normalize(to.dir) -> null
                move && s.id == to.connectionId -> sessions.use(s.id) { fs ->
                    val dir = RemotePaths.normalize(to.dir)
                    if (s.isDirectory && (dir == s.path || dir.startsWith("${s.path}/"))) throw IOException(tr(R.string.remote_unsafe_listing))
                    val target = remoteTarget(fs, to.dir, s.name, s.isDirectory, conflict) ?: return@use null
                    fs.rename(s.path, target)
                    progress.fileDone(s.name, s.size)
                    RemoteUri.of(to.connectionId, target)
                }
                else -> viaTemp(s, to, move, conflict, sessions, tempDir, progress)
            }
        }
    }

    private suspend fun viaTemp(
        s: Source.Remote,
        to: Place.Remote,
        move: Boolean,
        conflict: Conflict,
        sessions: RemoteSessions,
        tempDir: File,
        progress: Progress,
    ): String? {
        if (!RemotePaths.validChild(s.name)) throw IOException(tr(R.string.remote_unsafe_listing))
        val tmp = File(tempDir, "transfer-${java.util.UUID.randomUUID()}")
        if (!tmp.mkdir()) throw IOException(tmp.path)
        try {
            val local = File(tmp, s.name)
            val inventory = sessions.use(s.id) { fs ->
                val captured = if (move) RemoteMoveInventory.capture(fs, s.path, s.isDirectory, s.size) { progress.check() } else null
                download(fs, s.path, s.isDirectory, s.size, local, progress.silent(), false)
                captured
            }
            val created = sessions.use(to.connectionId) { fs ->
                val target = remoteTarget(fs, to.dir, s.name, s.isDirectory, conflict) ?: return@use null
                upload(fs, local, target, progress, conflict == Conflict.OVERWRITE)
                inventory?.verifyTarget(fs, local, target) { progress.check() }
                RemoteUri.of(to.connectionId, target)
            }
            if (inventory != null && created != null) sessions.use(s.id) { fs -> inventory.remove(fs, local) { progress.check() } }
            return created
        } finally {
            FsUtil.deleteRecursively(tmp)
        }
    }

    private fun remoteTarget(fs: RemoteFileSystem, dir: String, name: String, isDirectory: Boolean, conflict: Conflict): String? {
        if (!RemotePaths.validChild(name)) throw IOException(tr(R.string.remote_unsafe_listing))
        return NativeRemoteInventory.destination(dir, fs.list(dir), name, isDirectory, conflict)
    }

    private fun localTarget(dir: File, name: String, isDirectory: Boolean, conflict: Conflict): File? {
        if (!RemotePaths.validChild(name)) throw IOException(tr(R.string.remote_unsafe_listing))
        val target = File(dir, name)
        if (!target.exists() && !FsUtil.isSymlink(target)) return target
        return when (conflict) {
            Conflict.SKIP -> null
            Conflict.OVERWRITE -> target
            Conflict.KEEP_BOTH -> FsUtil.uniqueSibling(target, isDirectory)
        }
    }

    private fun upload(fs: RemoteFileSystem, src: File, target: String, progress: Progress, replace: Boolean, depth: Int = 0) {
        progress.check()
        if (depth > 64) throw IOException(tr(R.string.remote_unsafe_listing))
        if (FsUtil.isSymlink(src)) throw IOException(src.path)
        if (src.isDirectory) {
            val children = requireUploadListing(src.listFiles()) {
                "${src.name}: ${tr(R.string.files_list_unreadable)}"
            }
            val old = fs.stat(target)
            if (old == null) fs.mkdir(target)
            else if (!replace || !old.isDirectory || old.isSymlink || old.isSpecial || old.path != target) {
                throw IOException(tr(R.string.remote_unsafe_listing))
            }
            children.forEach { upload(fs, it, RemotePaths.checkedChild(target, it.name), progress, replace, depth + 1) }
        } else {
            if (!src.isFile) throw IOException(src.path)
            val expected = src.length()
            val modified = src.lastModified()
            val old = fs.stat(target)
            if (old != null && (!replace || old.isDirectory || old.isSymlink || old.isSpecial || old.path != target)) {
                throw IOException(tr(R.string.remote_unsafe_listing))
            }
            src.inputStream().use { input ->
                val report = { n: Long -> progress.bytes(src.name, n) }
                if (!replace && fs.syncNoReplaceRename) fs.uploadForSync(input, target, report)
                else fs.upload(input, target, report)
            }
            progress.check()
            if (src.length() != expected || src.lastModified() != modified || !src.isFile || FsUtil.isSymlink(src)) {
                throw IOException(tr(R.string.remote_stream_invalid))
            }
            if (fs.exactFileSizes) {
                val current = fs.stat(target)
                if (current == null || current.path != target || current.isSymlink || current.isSpecial ||
                    current.isDirectory || current.size != expected) throw IOException(tr(R.string.remote_stream_invalid))
            }
            progress.fileDone(src.name, expected)
        }
    }

    private fun download(fs: RemoteFileSystem, path: String, isDirectory: Boolean, size: Long, target: File, progress: Progress, replace: Boolean, depth: Int = 0) {
        progress.check()
        if (depth > 64 || FsUtil.isSymlink(target) || (!replace && target.exists())) {
            throw IOException(tr(R.string.remote_unsafe_listing))
        }
        if (fs.exactFileSizes) {
            val current = fs.stat(path) ?: throw IOException(tr(R.string.remote_stream_invalid))
            if (current.isDirectory != isDirectory || current.isSpecial || current.isSymlink ||
                (!isDirectory && current.size != size)) throw IOException(tr(R.string.remote_stream_invalid))
        }
        if (isDirectory) {
            if (!target.mkdir() && (!replace || !target.isDirectory || FsUtil.isSymlink(target))) throw IOException(target.path)
            val children = fs.list(path)
            RemotePaths.checkedListing(path, children).forEach { e ->
                if (e.isSymlink || e.isSpecial) throw IOException(e.path)
                download(fs, e.path, e.isDirectory, e.size, File(target, e.name), progress, replace, depth + 1)
            }
        } else {
            target.parentFile?.mkdirs()
            ir.solina.files.core.fs.LocalFileAccess.stagedWrite(target, replace = replace) { out ->
                fs.downloadChecked(path, out, if (fs.exactFileSizes || size > 0) size else -1) { n ->
                    progress.bytes(target.name, n)
                }
                progress.check()
            }
            progress.fileDone(target.name, size)
        }
    }

    private suspend fun measure(s: Source, sessions: RemoteSessions, active: () -> Unit): Pair<Long, Int> = when (s) {
        is Source.Local -> if (s.file.isDirectory) {
            s.file.walkTopDown().onEnter { active(); !FsUtil.isSymlink(it) }.filter { it.isFile }.fold(0L to 0) { (b, f), file ->
                active()
                val size = file.length()
                if (size < 0 || size > Long.MAX_VALUE - b || f == Int.MAX_VALUE) throw IOException(tr(R.string.remote_stream_invalid))
                (b + size) to (f + 1)
            }
        } else {
            s.file.length() to 1
        }
        is Source.Remote -> if (s.isDirectory) sessions.read(s.id) { fs ->
            RemoteMoveInventory.capture(fs, s.path, true, s.size, requireSafeDelete = false, active = active).counts()
        } else s.size.coerceAtLeast(0) to 1
    }

    private sealed interface Source {
        val name: String
        val isDirectory: Boolean

        data class Local(val file: File) : Source {
            override val name: String get() = file.name
            override val isDirectory: Boolean get() = file.isDirectory
        }

        data class Remote(val id: String, val path: String, override val isDirectory: Boolean, val size: Long) : Source {
            override val name: String get() = RemotePaths.name(path)
        }

        companion object {
            fun of(item: FileItem): Source =
                RemoteUri.parse(item.path)?.let { (id, p) -> Remote(id, p, item.isDirectory, item.size) } ?: Local(File(item.path))
        }
    }

    private class Progress(private val totalBytes: Long, private val totalFiles: Int, private val active: () -> Unit, private val emit: (OpProgress) -> Unit) {
        private var doneBytes = 0L
        private var doneFiles = 0
        private var lastReported = 0L

        fun check() = active()
        fun silent() = Progress(0, 0, active) { }

        fun bytes(name: String, inFile: Long) {
            check()
            if (inFile - lastReported < 256 * 1024) return
            lastReported = inFile
            emit(OpProgress.Running(name, doneBytes + inFile, totalBytes, doneFiles, totalFiles))
        }

        fun fileDone(name: String, size: Long) {
            check()
            doneBytes += size.coerceAtLeast(0)
            doneFiles++
            lastReported = 0
            emit(OpProgress.Running(name, doneBytes, totalBytes, doneFiles, totalFiles))
        }

    }
}
