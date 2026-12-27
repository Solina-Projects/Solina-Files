package ir.solina.files.core.remote

import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException

/** Only XML properties cross JNI. URI/origin validation stays with the
 * actual authenticated OkHttp request, and every path is checked in Kotlin. */
internal object NativeDavListing {
    data class Row(val href: String, val directory: Boolean, val size: Long, val modified: String)
    fun parse(xml: ByteArray, strict: Boolean, enabled: Boolean = BuildConfig.NATIVE_TOOLING): List<Row>? {
        if (!enabled) return null
        val packet = NativeBridge.tryToolBytes(48, xml, if (strict) 1 else 0) ?: return null
        if (packet.isEmpty()) throw IOException(tr(R.string.remote_unsafe_listing))
        return DataInputStream(ByteArrayInputStream(packet)).use { input ->
            fun string(): String {
                val n = input.readInt()
                require(n in 0..8 * 1024 * 1024 && n <= input.available())
                return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(ByteArray(n).also(input::readFully))).toString()
            }
            val count = input.readInt()
            require(count in 0..50_000)
            val rows = List(count) {
                val href = string()
                val isDirectory = input.readBoolean()
                val size = input.readLong()
                require(size >= 0)
                Row(href, isDirectory, size, string())
            }
            require(input.read() == -1)
            rows
        }
    }
}
