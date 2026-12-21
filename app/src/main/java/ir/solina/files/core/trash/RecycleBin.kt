package ir.solina.files.core.trash

import ir.solina.files.R
import ir.solina.files.BuildConfig
import ir.solina.files.core.fs.VerifiedMove
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.stagedWrite
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.IOException
import ir.solina.files.core.fs.Conflict
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.model.FileItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
data class TrashInfo(
    val id: String,
    val originalPath: String,
    val deletedAt: Long,
    val isDirectory: Boolean,
    val size: Long,
)

data class TrashEntry(val info: TrashInfo, val stored: File, internal val stamp: String = "", internal val pending: Boolean = false) {
    val name: String get() = File(info.originalPath).name
    val originalParent: String get() = File(info.originalPath).parent ?: "/"
}

class RecycleBin(
    val root: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val filesDir = File(root, "files")
    private val infoDir = File(root, "info")
    private val json = Json { ignoreUnknownKeys = true }

    private val storage = if (root.name == "recycle" && root.parentFile?.name == ".solina")
        requireNotNull(root.absoluteFile.parentFile?.parentFile) else requireNotNull(root.absoluteFile.parentFile)

    fun contains(path: String): Boolean = FsUtil.isSameOrDescendant(root, File(path))

    private fun layout(): Boolean = listOf(root, filesDir, infoDir).all {
        it.isDirectory && it.canonicalFile == it.absoluteFile && !FsUtil.isSymlink(it)
    }

    private fun allowed(file: File): Boolean {
        if (!file.isAbsolute || file.canonicalFile != file || contains(file.path) ||
            FsUtil.isSameOrDescendant(file, root)) return false
        if (FsUtil.isSameOrDescendant(storage, file)) return true
        // Removable Android volumes are siblings of the primary storage tree.
        return storage.path.startsWith("/storage/") && VOLUME.matches(file.path)
    }

    private fun stamp(id: String, stored: File): String? {
        if (BuildConfig.NATIVE_TRASH) try {
            return NativeBridge.checkedTrashItem(root.absolutePath, id, "")
        } catch (_: UnsatisfiedLinkError) { /* Older library */ }
        if (FsUtil.isSymlink(stored) || (!stored.isDirectory && !stored.isFile)) return null
        return "local:${stored.isDirectory}:${stored.length()}:${stored.lastModified()}"
    }

    private fun readEntry(id: String): TrashEntry? {
        if (!ID.matches(id)) return null
        val f = infoFile(id)
        if (FsUtil.isSymlink(f) || !f.isFile || f.length() !in 1L..65536L) return null
        val info = try { json.decodeFromString(TrashInfo.serializer(), f.readText()) }
            catch (_: IllegalArgumentException) { return null }
        if (info.id != id || info.deletedAt < 0 || info.size < -1 || !allowed(File(info.originalPath))) return null
        val stored = File(filesDir, id)
        val token = stamp(id, stored) ?: return null
        if (info.isDirectory != stored.isDirectory) return null
        return TrashEntry(if (info.size < 0) info.copy(size = FsUtil.sizeOf(stored)) else info, stored, token, info.size < 0)
    }

    private inline fun <T> checked(block: () -> T): T? = try { block() }
        catch (_: IOException) { null }
        catch (_: SecurityException) { null }

    // Different screens have separate instances. Always read current records.
    fun list(): List<TrashEntry> {
        if (checked { layout() } != true) return emptyList()
        return infoDir.listFiles().orEmpty().filter { it.extension == "json" }
            .mapNotNull { checked { readEntry(it.nameWithoutExtension) } }
            .sortedByDescending { it.info.deletedAt }
    }

    private fun current(entry: TrashEntry): Boolean =
        layout() && readEntry(entry.info.id) == entry

    fun totalSize(): Long = list().sumOf { it.info.size }

    fun moveToTrash(items: List<FileItem>): Flow<OpProgress> = flow {
        val ready = checked { ensureDirs(); layout() } == true
        val total = items.size
        var done = 0
        val failed = mutableListOf<String>()
        for (item in items) {
            currentCoroutineContext().ensureActive()
            emit(OpProgress.Running(item.name, done.toLong(), total.toLong(), done, total))
            val src = File(item.path)
            if (!ready || checked { layout() && allowed(src) } != true) {
                failed += tr(R.string.trash_unavailable)
                continue
            }
            if (!FsUtil.exists(src) || item.isSymlink || src.isDirectory != item.isDirectory ||
                (!item.isDirectory && (src.length() != item.size || src.lastModified() != item.lastModified))) {
                failed += tr(R.string.trash_gone, item.name)
                continue
            }
            val id = newId()
            val wasDirectory = src.isDirectory
            val stored = File(filesDir, id)
            // Commit the recovery path before the source can disappear.
            val pending = TrashInfo(id, src.absolutePath, clock(), wasDirectory, -1L)
            if (!writeInfo(pending)) {
                failed += tr(R.string.trash_no_metadata, item.name)
                continue
            }
            val context = currentCoroutineContext()
            val movedBytes = checked { FsUtil.sizeOf(src) { context.ensureActive() } }
            if (movedBytes == null || checked {
                    layout() && VerifiedMove.run(src, stored, false, { context.ensureActive() })
                } != true) {
                checked { if (layout() && !FsUtil.exists(stored)) infoFile(id).delete() }
                failed += item.name
                continue
            }
            // The pending record is usable even if updating the size fails.
            writeInfo(pending.copy(size = movedBytes))
            done++
        }
        emit(OpProgress.Finished(done, failed))
    }.flowOn(Dispatchers.IO)

    fun restore(entries: List<TrashEntry>, conflict: Conflict = Conflict.KEEP_BOTH): Flow<OpProgress> = flow {
        val total = entries.size
        var done = 0
        val failed = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            emit(OpProgress.Running(entry.name, done.toLong(), total.toLong(), done, total))
            if (checked { current(entry) } != true) {
                failed += entry.name
                continue
            }
            val original = File(entry.info.originalPath)
            original.parentFile?.mkdirs()
            var target = original
            val existed = FsUtil.exists(target)
            if (existed) {
                when (conflict) {
                    Conflict.SKIP -> {
                        skipped += entry.name
                        continue
                    }
                    Conflict.KEEP_BOTH -> target = FsUtil.uniqueSibling(target, entry.info.isDirectory)
                    Conflict.OVERWRITE -> if (target.isDirectory || entry.info.isDirectory || FsUtil.isSymlink(target)) {
                        failed += tr(R.string.files_cannot_replace, entry.name)
                        continue
                    }
                }
            }
            val context = currentCoroutineContext()
            if (checked {
                    current(entry) && allowed(target) && VerifiedMove.run(entry.stored, target,
                        existed && conflict == Conflict.OVERWRITE, { context.ensureActive() })
                } != true) {
                failed += entry.name
                continue
            }
            checked { if (layout()) infoFile(entry.info.id).delete() }
            done++
        }
        emit(OpProgress.Finished(done, failed, skipped))
    }.flowOn(Dispatchers.IO)

    fun purge(entries: List<TrashEntry>): Flow<OpProgress> = flow {
        val total = entries.size
        var done = 0
        val failed = mutableListOf<String>()
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            emit(OpProgress.Running(entry.name, done.toLong(), total.toLong(), done, total))
            if (deleteConfirmed(entry)) {
                done++
            } else {
                failed += entry.name
            }
        }
        emit(OpProgress.Finished(done, failed))
    }.flowOn(Dispatchers.IO)

    private fun deleteConfirmed(entry: TrashEntry): Boolean = checked {
        if (!current(entry)) return@checked false
        val id = entry.info.id
        val removed = if (entry.stamp.startsWith("rust:")) {
            NativeBridge.checkedTrashItem(root.absolutePath, id, entry.stamp) == entry.stamp
        } else FsUtil.deleteRecursively(File(filesDir, id))
        if (removed && layout()) infoFile(id).delete()
        removed
    } == true

    fun purgeOlderThan(maxAgeMillis: Long): Int {
        if (maxAgeMillis <= 0) return 0
        val cutoff = clock() - maxAgeMillis
        var purged = 0
        for (entry in list()) {
            if (!entry.pending && entry.info.deletedAt < cutoff &&
                (entry.info.id.substringBefore('-').toLongOrNull() ?: Long.MAX_VALUE) < cutoff && deleteConfirmed(entry)) {
                purged++
            }
        }
        return purged
    }

    private fun ensureDirs() {
        if (root.canonicalFile != root.absoluteFile || FsUtil.isSymlink(root)) throw IOException(root.path)
        filesDir.mkdirs()
        infoDir.mkdirs()
        if (!layout()) throw IOException(root.path)
        val noMedia = File(root, ".nomedia")
        if (!noMedia.exists()) runCatching { noMedia.createNewFile() }
    }

    private fun newId(): String {
        while (true) {
            val id = "${clock()}-${UUID.randomUUID().toString().substring(0, 8)}"
            if (!FsUtil.exists(File(filesDir, id)) && !infoFile(id).exists()) return id
        }
    }

    private fun infoFile(id: String) = File(infoDir, "$id.json")

    private fun writeInfo(info: TrashInfo): Boolean = runCatching {
        LocalFileAccess.stagedWrite(infoFile(info.id), replace = info.size >= 0) {
            it.write(json.encodeToString(TrashInfo.serializer(), info).toByteArray())
        }
        true
    }.getOrDefault(false)

    companion object {
        private val ID = Regex("[0-9]{1,19}-[a-f0-9]{8}")
        private val VOLUME = Regex("/storage/[a-fA-F0-9]{4}-[a-fA-F0-9]{4}/.+")
        const val DIR_NAME = ".solina/recycle"

        fun forStorage(storageRoot: String) = RecycleBin(File(storageRoot, DIR_NAME))
    }
}
