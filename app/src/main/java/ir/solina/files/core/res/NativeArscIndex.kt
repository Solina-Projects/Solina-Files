package ir.solina.files.core.res

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/** Read-only inventory, not resource resolution or mutation. */
internal object NativeArscIndex {
    private const val LIMIT = 32 * 1024 * 1024
    private fun bounded(input: InputStream, size: Long): ByteArray? {
        if (size !in 12L..LIMIT.toLong()) return null
        val data = ByteArray(size.toInt())
        DataInputStream(input).readFully(data)
        return data.takeIf { input.read() == -1 }
    }
    fun dump(file: File, archive: Boolean, enabled: Boolean = BuildConfig.NATIVE_TOOLING): String? {
        if (!enabled) return null
        val bytes = runCatching {
            if (archive) ZipFile(file).use { zip ->
                val entry = zip.getEntry("resources.arsc") ?: return null
                zip.getInputStream(entry).use { bounded(it, entry.size) }
            } else file.inputStream().use { bounded(it, file.length()) }
        }.getOrNull() ?: return null
        val packet = NativeBridge.tryToolBytes(51, bytes) ?: return null
        return runCatching {
            DataInputStream(ByteArrayInputStream(packet)).use { input ->
                fun string(): String {
                    val size = input.readInt()
                    require(size in 0..input.available())
                    val data = ByteArray(size)
                    input.readFully(data)
                    return data.toString(Charsets.UTF_8)
                }
                val packages = input.readInt()
                require(packages in 0..255)
                val result = buildString {
                    repeat(packages) {
                        val id = input.readInt()
                        val name = string()
                        val count = input.readInt()
                        require(id in 1..255 && count in 0..250_000 && count <= input.available() / 12)
                        append("package ").append(name).append(" (0x").append(id.toString(16)).append(")\n")
                        repeat(count) {
                            val rid = input.readInt()
                            append("  0x").append(rid.toUInt().toString(16).padStart(8, '0')).append("  ")
                            append(string()).append('/').append(string()).append('\n')
                        }
                        if (archive) append("  — ").append(count).append(" resources\n")
                        append('\n')
                    }
                }.trimEnd()
                require(input.read() == -1)
                result.takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }
}
