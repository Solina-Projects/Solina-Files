package ir.solina.files.core.download

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Native DLJ1 codec and HTTP representation checks. Null is feature absence;
 * an empty response is an explicit rejection and must not fall through. */
internal object NativeDownload {
    private const val RECORD = 46
    private const val RESPONSE = 47

    private fun packet(write: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).use(write) }.toByteArray()

    private fun hash(value: String): ByteArray {
        require(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' })
        return ByteArray(32) { value.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
    private fun DataInputStream.hash(): String = ResumePolicy.sha(ByteArray(32).also(::readFully))

    fun encode(point: DownloadCheckpoint, enabled: Boolean = BuildConfig.NATIVE_TOOLING): ByteArray? {
        if (!enabled) return null
        val data = packet {
            writeInt(0x444c4a31)
            writeLong(point.offset); writeLong(point.total); writeUTF(point.etag.orEmpty())
            write(hash(point.resource)); write(hash(point.sha256)); writeBoolean(point.complete)
        }
        return NativeBridge.tryToolBytes(RECORD, data, 0)?.also { if (it.isEmpty()) throw RestartRequired() }
    }

    fun decode(data: ByteArray, enabled: Boolean = BuildConfig.NATIVE_TOOLING): DownloadCheckpoint? {
        if (!enabled) return null
        val result = NativeBridge.tryToolBytes(RECORD, data, 1) ?: return null
        if (result.isEmpty()) throw RestartRequired()
        return DataInputStream(ByteArrayInputStream(result)).use {
            require(it.readInt() == 0x444c4a31)
            val point = DownloadCheckpoint(it.readLong(), it.readLong(), it.readUTF().ifEmpty { null },
                it.hash(), it.hash(), it.readBoolean())
            require(it.read() == -1)
            point
        }
    }

    private fun DataOutputStream.string(value: String?) {
        writeBoolean(value != null)
        if (value != null) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size); write(bytes)
        }
    }
    fun accept(
        before: DownloadCheckpoint?, code: Int, length: Long, contentRange: String?,
        etag: String?, effectiveUrl: String, encoding: String?,
        enabled: Boolean = BuildConfig.NATIVE_TOOLING,
    ): ResumePolicy.Accepted? {
        if (!enabled) return null
        // Preserve the established JVM whitespace / integer parsing policy for
        // unusual non-ASCII headers. OkHttp's canonical URL remains Unicode-safe.
        if (listOfNotNull(before?.etag, contentRange, etag, encoding).any { value -> value.any { it.code > 127 } }) return null
        val data = packet {
            writeLong(before?.offset ?: 0L); writeLong(before?.total ?: -1L)
            string(before?.etag); string(before?.resource)
            writeInt(code); writeLong(length)
            string(contentRange); string(etag); string(effectiveUrl); string(encoding)
        }
        val result = NativeBridge.tryToolBytes(RESPONSE, data) ?: return null
        if (result.isEmpty()) throw RestartRequired()
        return DataInputStream(ByteArrayInputStream(result)).use {
            val accepted = ResumePolicy.Accepted(it.readLong(), it.readUTF().ifEmpty { null }, it.hash(), it.readBoolean())
            require(it.read() == -1)
            accepted
        }
    }
}
