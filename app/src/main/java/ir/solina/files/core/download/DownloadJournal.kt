package ir.solina.files.core.download

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID

/** Position is advanced only after syncing the part and its SHA-256 checkpoint. */
internal data class DownloadCheckpoint(
    val offset: Long,
    val total: Long,
    val etag: String?,
    val resource: String,
    val sha256: String,
    val complete: Boolean = false,
)

internal class DownloadJournal(
    directory: File,
    id: String,
    private val saveAtomic: (File, ByteArray) -> Unit,
) {
    init { require(UUID.fromString(id).toString() == id) }
    private val directory = directory.canonicalFile
    val part = File(this.directory, "$id.part")
    private val state = File(this.directory, "$id.state")

    private fun safe(file: File): Boolean = file.absoluteFile == file.canonicalFile &&
        (!file.exists() || file.isFile)

    fun read(): DownloadCheckpoint? {
        if (!safe(part) || !safe(state)) throw RestartRequired()
        if (!state.exists()) {
            if (part.exists() && part.length() != 0L) throw RestartRequired()
            return null
        }
        try {
            val length = state.length()
            require(length in 1..16384)
            val data = ByteArray(length.toInt())
            DataInputStream(state.inputStream()).use { input ->
                input.readFully(data)
                require(input.read() == -1)
            }
            NativeDownload.decode(data)?.let { return it }
            return DataInputStream(ByteArrayInputStream(data)).use {
                require(it.readInt() == 0x444c4a31)
                val checkpoint = DownloadCheckpoint(it.readLong(), it.readLong(),
                    it.readUTF().ifEmpty { null }, it.readUTF(), it.readUTF(), it.readBoolean())
                require(it.read() == -1)
                require(checkpoint.offset >= 0 && checkpoint.total >= -1 &&
                    (checkpoint.total < 0 || checkpoint.offset <= checkpoint.total) &&
                    (!checkpoint.complete || checkpoint.offset == checkpoint.total) &&
                    checkpoint.sha256.matches(HEX) && checkpoint.resource.matches(HEX) &&
                    (checkpoint.etag == null || ResumePolicy.validator(checkpoint.etag) != null))
                checkpoint
            }
        } catch (_: Exception) { throw RestartRequired() }
    }

    fun save(checkpoint: DownloadCheckpoint) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("checkpoint directory")
        if (!safe(state) || !safe(part)) throw RestartRequired()
        NativeDownload.encode(checkpoint)?.let {
            saveAtomic(state, it)
            return
        }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(0x444c4a31)
            it.writeLong(checkpoint.offset); it.writeLong(checkpoint.total)
            it.writeUTF(checkpoint.etag.orEmpty()); it.writeUTF(checkpoint.resource); it.writeUTF(checkpoint.sha256)
            it.writeBoolean(checkpoint.complete)
        }
        saveAtomic(state, bytes.toByteArray())
    }

    /** Verify committed bytes, then trim only the uncommitted tail of our private part. */
    fun verifiedDigest(checkpoint: DownloadCheckpoint?, check: () -> Unit): MessageDigest {
        if (!safe(part)) throw RestartRequired()
        val count = checkpoint?.offset ?: 0L
        if ((!part.exists() && count > 0) || part.length() < count) throw RestartRequired()
        val digest = MessageDigest.getInstance("SHA-256")
        if (count > 0) part.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = count
            while (remaining > 0) {
                check()
                val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (n <= 0) throw RestartRequired()
                digest.update(buffer, 0, n)
                remaining -= n
            }
        }
        if (checkpoint != null && snapshot(digest, count, check) != checkpoint.sha256) throw RestartRequired()
        if (part.exists() && part.length() > count) RandomAccessFile(part, "rw").use {
            it.setLength(count); it.fd.sync()
        }
        return digest
    }

    fun snapshot(digest: MessageDigest, count: Long, check: () -> Unit = {}): String {
        val cloned = try { digest.clone() as MessageDigest } catch (_: CloneNotSupportedException) { null }
        if (cloned != null) return ResumePolicy.sha(cloned.digest())
        // A provider need not support clone; fall back to streaming the prefix.
        val copy = MessageDigest.getInstance("SHA-256")
        if (count > 0) part.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = count
            while (remaining > 0) {
                check()
                val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (n <= 0) throw IOException("checkpoint prefix")
                copy.update(buffer, 0, n); remaining -= n
            }
        }
        return ResumePolicy.sha(copy.digest())
    }

    fun open(offset: Long): RandomAccessFile {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("part directory")
        if (!safe(part) || part.length() != offset || (!part.exists() && !part.createNewFile()))
            throw RestartRequired()
        return RandomAccessFile(part, "rw").apply { seek(offset) }
    }

    /** Explicit restart only. Never touch a public file here. */
    fun discard() {
        for (file in listOf(part, state)) {
            if (!safe(file) || (file.exists() && !file.delete())) throw IOException("private download cleanup")
        }
    }

    companion object {
        private val HEX = Regex("[0-9a-f]{64}")
    }
}
