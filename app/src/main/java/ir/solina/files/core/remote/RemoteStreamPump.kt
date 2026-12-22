package ir.solina.files.core.remote

import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

data class RemoteReceipt(val bytes: Long, val sha256: String?)

internal object RemoteStreamPump {
    const val CHUNK = 64 * 1024
    val discard: OutputStream get() = object : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    fun copy(
        input: InputStream, output: OutputStream, expected: Long = -1,
        hashing: Boolean = false, native: Boolean = BuildConfig.NATIVE_REMOTE,
        onBytes: (Long) -> Unit = {},
    ): RemoteReceipt {
        require(expected >= -1)
        if (native && NativeBridge.supportsRemoteStream()) {
            val receipt = NativeBridge.copyRemoteStream(input, output, expected, hashing) { onBytes(it) }
            if (receipt.size != (if (hashing) 40 else 8)) fail()
            val n = ByteBuffer.wrap(receipt).order(ByteOrder.LITTLE_ENDIAN).long
            if (n < 0 || (expected >= 0 && n != expected)) fail()
            return RemoteReceipt(n, if (hashing) hex(receipt.copyOfRange(8, 40)) else null)
        }
        val digest = if (hashing) MessageDigest.getInstance("SHA-256") else null
        val buffer = ByteArray(CHUNK)
        var count = 0L
        var empty = 0
        onBytes(0)
        while (true) {
            val n = input.read(buffer, 0, buffer.size)
            if (n == -1) break
            if (n == 0) {
                if (++empty >= 16) fail()
                onBytes(count)
                continue
            }
            if (n < 0 || n > buffer.size || count > Long.MAX_VALUE - n ||
                (expected >= 0 && n.toLong() > expected - count)) fail()
            empty = 0
            digest?.update(buffer, 0, n)
            output.write(buffer, 0, n)
            count += n
            onBytes(count)
        }
        if (expected >= 0 && count != expected) fail()
        return RemoteReceipt(count, digest?.digest()?.let(::hex))
    }

    /** Compatibility for providers that own their own output-copy implementation. */
    fun verifiedOutput(output: OutputStream, expected: Long, download: (OutputStream) -> Unit): RemoteReceipt {
        require(expected >= -1)
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        fun advance(n: Int) {
            if (n < 0 || count > Long.MAX_VALUE - n || (expected >= 0 && n.toLong() > expected - count)) fail()
            count += n
        }
        download(object : OutputStream() {
            override fun write(b: Int) { advance(1); digest.update(b.toByte()); output.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) {
                advance(len); digest.update(b, off, len); output.write(b, off, len)
            }
        })
        if (expected >= 0 && count != expected) fail()
        return RemoteReceipt(count, hex(digest.digest()))
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun fail(): Nothing = throw IOException(tr(R.string.remote_stream_invalid))
}
