package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.*
import java.util.UUID
import java.util.zip.CRC32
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
    // Recovery must never replay an overwrite, duplicate a completed copy, or
    // silently upgrade a regular operation to privileged access.
    fun recoverable(): List<FileItem> {
        val dst = File(destination)
        if (!dst.isDirectory || !dst.canWrite() || dst.canonicalFile == File(source).canonicalFile) return emptyList()
        return items.filter { old ->
            val file = File(old.path)
            val target = File(dst, old.name)
            file.canRead() && !FsUtil.isSymlink(file) && !target.exists() && !FsUtil.isSymlink(target) &&
                file.isDirectory == old.isDirectory && file.lastModified() == old.lastModified &&
                (old.isDirectory || (file.isFile && file.length() == old.size)) &&
                DropRules.verdict(listOf(file.canonicalPath), dst.canonicalPath) == DropVerdict.MOVE
        }
    }
}

internal class QueueJournal(private val dir: File, private val native: Boolean = BuildConfig.NATIVE_QUEUE) {
    private fun write(file: File, payload: ByteArray) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Queue directory")
        val bytes = ByteArrayOutputStream().apply {
            write(payload)
            DataOutputStream(this).writeLong(CRC32().apply { update(payload) }.value)
        }.toByteArray()
        if (native && NativeBridge.trySaveQueueRecord(file.absolutePath, bytes) == true) return
        val tmp = File(dir, file.name + ".tmp")
        try {
            tmp.outputStream().use { it.write(bytes); it.fd.sync() }
            if (!tmp.renameTo(file)) throw IOException("Queue commit")
        } finally { tmp.delete() }
    }

    private fun read(file: File): DataInputStream {
        require(file.length() in 9L..MAX_BYTES)
        val data = file.readBytes()
        val end = data.size - 8
        val crc = CRC32().apply { update(data, 0, end) }
        require(crc.value == DataInputStream(ByteArrayInputStream(data, end, 8)).readLong())
        return DataInputStream(ByteArrayInputStream(data, 0, end))
    }

    fun save(r: TransferRequest) {
        require(r.items.size in 1..250_000)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(1)
            out.writeUTF(r.source)
            out.writeUTF(r.destination)
            out.writeBoolean(r.move)
            out.writeUTF(r.conflict.name)
            out.writeBoolean(r.keepTime)
            out.writeInt(r.items.size)
            for (item in r.items) {
                out.writeUTF(item.path)
                out.writeBoolean(item.isDirectory)
                out.writeLong(item.size)
                out.writeLong(item.lastModified)
                require(bytes.size() + 8 <= MAX_BYTES)
            }
        }
        write(File(dir, r.id + ".job"), bytes.toByteArray())
    }

    fun checkpoint(id: String, index: Int) {
        write(File(dir, "$id.cursor"), java.nio.ByteBuffer.allocate(4).putInt(index).array())
    }

    fun remove(id: String) {
        val file = File(dir, "$id.job")
        if (file.exists() && !file.delete()) throw IOException("Queue delete")
        File(dir, "$id.cursor").delete()
    }

    fun load(onError: () -> Unit): List<TransferRequest> =
        dir.listFiles().orEmpty().filter { it.extension == "job" }.sortedBy { it.name }.mapNotNull { file ->
            try {
                val id = file.nameWithoutExtension
                val cursor = File(dir, "$id.cursor")
                val start = if (cursor.exists()) read(cursor).use { it.readInt() } else 0
                read(file).use { input ->
                    require(input.readInt() == 1)
                    val source = input.readUTF()
                    val destination = input.readUTF()
                    require(File(source).isAbsolute && File(destination).isAbsolute)
                    val move = input.readBoolean()
                    val conflict = Conflict.valueOf(input.readUTF())
                    val keep = input.readBoolean()
                    val count = input.readInt()
                    require(count in 1..250_000 && start in 0 until count)
                    val remaining = buildList {
                        repeat(count) { i ->
                            val path = File(input.readUTF())
                            require(path.isAbsolute && path.name !in setOf("", ".", ".."))
                            val folder = input.readBoolean()
                            val size = input.readLong()
                            val time = input.readLong()
                            if (i >= start) add(FileItem(path.name, path.path, folder, size, time, path.name.startsWith('.'), true))
                        }
                    }
                    require(input.available() == 0)
                    TransferRequest(remaining, source, destination, move, conflict, keep, id = id)
                }
            } catch (_: Exception) { onError(); null }
        }

    private companion object { const val MAX_BYTES = 32L * 1024 * 1024 }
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
                        if (items.isEmpty()) null else {
                            val next = r.copy(items = items, conflict = Conflict.SKIP, recovered = true)
                            journal.checkpoint(r.id, 0)
                            journal.save(next)
                            next
                        }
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

    fun cursor(id: String): (Int) -> Unit {
        var last: Long? = null
        return { index ->
            val now = System.nanoTime()
            if (index > 0 && (last == null || now - last!! >= 1_000_000_000L)) {
                journal.checkpoint(id, index)
                last = now
            }
        }
    }
}
