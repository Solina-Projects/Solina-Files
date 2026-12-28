package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class TransferRequest(
    val items: List<FileItem>, val source: String, val destination: String,
    val move: Boolean, val conflict: Conflict, val keepTime: Boolean,
    val fromRoot: Boolean = false, val toRoot: Boolean = false, val recovered: Boolean = false,
    val id: String = "${System.currentTimeMillis()}-${UUID.randomUUID()}",
) {
    // Transient recovery metadata, never inherited by unrelated copies.
    internal var stamps: ByteArray? = null
    internal var originalStart = 0
    internal var originalIndices: IntArray? = null

    // Recovery must never replay an overwrite, duplicate a completed copy, or
    // silently upgrade a regular operation to privileged access.
    fun recoverable(native: Boolean = BuildConfig.NATIVE_QUEUE): List<FileItem> {
        if (fromRoot || toRoot) return emptyList()
        return QueueCodec.verified(this, candidates(native))
    }

    private fun candidates(native: Boolean): List<FileItem> {
        if (native) {
            val indices = QueueCodec.nativePacket(this)?.let { NativeBridge.tryQueueRecovery(it) }
            if (indices != null) {
                var previous = -1
                return indices.map { i ->
                    require(i in items.indices && i > previous)
                    previous = i
                    items[i]
                }.filter { File(it.path).name == it.name }
            }
        }
        // v1 has neither inode identity nor a persistent descendant inventory.
        // Never replay a directory move based only on its top-level mtime.
        if (!cleanAbsolute(source) || !cleanAbsolute(destination)) return emptyList()
        val base = runCatching { File(source).canonicalFile }.getOrNull() ?: return emptyList()
        val dst = runCatching { File(destination).canonicalFile }.getOrNull() ?: return emptyList()
        if (!base.isDirectory || !dst.isDirectory || !dst.canWrite() || dst == base) return emptyList()
        val seen = HashSet<String>()
        return items.filter { old ->
            if (!cleanAbsolute(old.path) || (move && old.isDirectory)) return@filter false
            val file = File(old.path)
            val target = File(dst, old.name)
            runCatching {
                file.name == old.name && file.parentFile?.canonicalFile == base &&
                    file.canRead() && !FsUtil.isSymlink(file) && !target.exists() && !FsUtil.isSymlink(target) &&
                    file.isDirectory == old.isDirectory && file.lastModified() == old.lastModified &&
                    (old.isDirectory || (file.isFile && file.length() == old.size)) &&
                    DropRules.verdict(listOf(file.canonicalPath), dst.path) == DropVerdict.MOVE &&
                    seen.add(file.canonicalPath)
            }.getOrDefault(false)
        }
    }

    private fun cleanAbsolute(path: String): Boolean =
        File(path).isAbsolute && '\u0000' !in path && path.split('/').none { it == "." || it == ".." }

}

internal class QueueJournal(private val dir: File, private val native: Boolean = BuildConfig.NATIVE_QUEUE) {
    private fun checkedId(id: String): String {
        require(id.length in 1..160 && id != "." && id != ".." &&
            id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-" })
        return id
    }

    private fun write(file: File, bytes: ByteArray) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Queue directory")
        if (native) {
            when (NativeBridge.trySaveQueueRecord(file.absolutePath, bytes)) {
                true -> return
                false -> throw IOException("Queue commit") // Never replay a possibly committed write.
                null -> Unit
            }
        }
        val tmp = File(dir, ".${file.name}-${UUID.randomUUID()}.tmp")
        if (!tmp.createNewFile()) throw IOException("Queue temp")
        try {
            tmp.outputStream().use { it.write(bytes); it.fd.sync() }
            if (!tmp.renameTo(file)) throw IOException("Queue commit")
        } finally { tmp.delete() }
    }

    fun save(r: TransferRequest) =
        write(File(dir, checkedId(r.id) + ".job"), QueueCodec.journal(r, native))

    fun checkpoint(id: String, index: Int) =
        write(File(dir, "${checkedId(id)}.cursor"), QueueCodec.cursor(index, native))

    fun remove(id: String) {
        val file = File(dir, "${checkedId(id)}.job")
        if (file.exists() && !file.delete()) throw IOException("Queue delete")
        File(dir, "$id.cursor").delete()
    }

    fun load(onError: () -> Unit): List<TransferRequest> =
        dir.listFiles().orEmpty().filter { it.extension == "job" }.sortedBy { it.name }.mapNotNull { file ->
            try {
                val id = checkedId(file.nameWithoutExtension)
                val cursor = File(dir, "$id.cursor")
                require(!FsUtil.isSymlink(file) && !FsUtil.isSymlink(cursor))
                val start = if (cursor.exists()) QueueCodec.cursor(QueueCodec.read(cursor), native) else 0
                QueueCodec.restore(QueueCodec.read(file), id, start, native)
            } catch (_: Exception) { onError(); null }
        }

}

/** Main-thread FIFO. A job becomes runnable only after its journal has committed. */
internal class TransferQueue(
    private val scope: CoroutineScope, private val journal: QueueJournal,
    private val wake: () -> Unit, private val error: () -> Unit,
) {
    class Entry(val request: TransferRequest, val done: (OpProgress.Finished) -> Unit)
    private val lock = Mutex()
    private val pending = MutableStateFlow<List<Entry>>(emptyList())
    val waiting = pending.asStateFlow()
    private val interrupted = MutableStateFlow<List<TransferRequest>>(emptyList())
    val recovery = interrupted.asStateFlow()
    private val resolving = mutableSetOf<String>()

    init {
        scope.launch {
            var damaged = false
            lock.withLock {
                interrupted.value = withContext(Dispatchers.IO) { journal.load { damaged = true } }
            }
            if (damaged) error()
        }
    }

    private fun update(block: suspend () -> Unit) {
        scope.launch {
            try { lock.withLock { block() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error() }
            wake()
        }
    }

    fun add(request: TransferRequest, done: (OpProgress.Finished) -> Unit) = update {
        withContext(Dispatchers.IO) { journal.save(request) }
        pending.value += Entry(request, done)
    }

    fun take(): Entry? {
        val next = pending.value.firstOrNull() ?: return null
        pending.value = pending.value.drop(1)
        return next
    }

    fun cancel(id: String) {
        if (pending.value.none { it.request.id == id }) return
        pending.value = pending.value.filterNot { it.request.id == id }
        finish(id)
    }

    fun finish(id: String) = update { withContext(Dispatchers.IO) { journal.remove(id) } }

    fun resolve(r: TransferRequest, resume: Boolean, skipped: (Int) -> Unit, done: (OpProgress.Finished) -> Unit) {
        if (r !in interrupted.value || !resolving.add(r.id)) return
        update {
            try {
                val safe = withContext(Dispatchers.IO) {
                    if (!resume) {
                        journal.remove(r.id)
                        null
                    } else {
                        val items = r.recoverable()
                        // Never rewind a live cursor before replacing its job.
                        // Keep the original journal and project progress onto it.
                        if (items.isEmpty()) null else QueueCodec.resumed(r, items)
                    }
                }
                if (resume && safe == null) {
                    skipped(r.items.size)
                    return@update
                }
                interrupted.value = interrupted.value - r
                if (safe != null) {
                    if (safe.items.size < r.items.size) skipped(r.items.size - safe.items.size)
                    pending.value += Entry(safe, done)
                }
            } finally { resolving.remove(r.id) }
        }
    }

    fun cursor(id: String, originalIndices: IntArray? = null): (Int) -> Unit {
        var last: Long? = null
        return { index ->
            val now = System.nanoTime()
            if (index > 0 && (last == null || now - last!! >= 1_000_000_000L)) {
                journal.checkpoint(id, originalIndices?.get(index) ?: index)
                last = now
            }
        }
    }
}
