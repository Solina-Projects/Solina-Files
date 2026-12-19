package ir.solina.files.core.fs

import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Local, read-only operations. Call from an IO worker. */
internal object LocalReads {
    fun nativeList(dir: File): List<FileItem>? =
        NativeBridge.listDirectory(dir.absolutePath)?.map { FileItem.fromNative(dir.absolutePath, it) }

    fun kotlinList(dir: File): List<FileItem>? = dir.listFiles()?.map { FileItem.of(it, false) }

    fun list(dir: File, nativeEnabled: Boolean): List<FileItem>? {
        if (nativeEnabled) nativeList(dir)?.let { return it }
        return kotlinList(dir)
    }

    suspend fun stats(
        parent: String,
        directories: List<FileItem>,
        nativeEnabled: Boolean,
    ): Map<String, Pair<Long, Int>> {
        currentCoroutineContext().ensureActive()
        val native = if (nativeEnabled) NativeBridge.folderStatsBatch(parent, directories.map { it.name }) else null
        val ready = linkedMapOf<String, Pair<Long, Int>>()
        for (item in directories) {
            currentCoroutineContext().ensureActive()
            val value = native?.get(item.name) ?: kotlinStats(item.path)
            if (value != null) ready[item.path] = value
        }
        return ready
    }

    suspend fun kotlinStats(path: String): Pair<Long, Int>? = withContext(Dispatchers.IO) {
        try {
            ensureActive()
            var bytes = 0L
            var count = 0
            val root = File(path)
            if (!root.isDirectory) return@withContext null
            root.walkTopDown()
                .onFail { file, error -> if (file == root) throw error }
                .onEnter { ensureActive(); it == root || !FsUtil.isSymlink(it) }
                .filter { it.isFile && !FsUtil.isSymlink(it) }
                .forEach { f ->
                    bytes += f.length()
                    count++
                    if (count % 256 == 0) ensureActive()
                }
            bytes to count
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}
