package ir.solina.files.core.archive

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.function.LongConsumer

internal object NativeArchiveVolumes {
    data class Plan(val kind: Int, val parts: List<File>)
    fun plan(file: File, siblings: Array<out File>, enabled: Boolean = BuildConfig.NATIVE_TOOLING): Plan? {
        if (!enabled || siblings.size > 50_000) return null
        val names = listOf(file.name) + siblings.map { it.name }
        if (names.sumOf { it.length.toLong() } > 4_000_000L ||
            names.any { s -> s.any { it.code !in 32..126 || it == '/' } }) return null
        val packet = ByteArrayOutputStream().also { b ->
            DataOutputStream(b).use { out ->
                fun text(name: String) { out.writeInt(name.length); out.writeBytes(name) }
                text(file.name); out.writeInt(siblings.size); siblings.forEach { text(it.name) }
            }
        }.toByteArray()
        val bytes = NativeBridge.tryToolBytes(53, packet) ?: return null
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val kind = input.readUnsignedByte()
            val n = input.readInt()
            require(kind in 0..4 && n in 0..10_000 && (kind <= 1) == (n == 0))
            val indices = List(n) { input.readInt() }
            require(indices.all { it in siblings.indices } && indices.distinct().size == n && input.read() == -1)
            Plan(kind, indices.map { siblings[it] })
        }
    }
    /** The existing checked native split/merge engine operates on raw bytes only. */
    fun join(parts: List<File>, output: File, maxBytes: Long, active: () -> Unit,
        enabled: Boolean = BuildConfig.NATIVE_TOOLING): Boolean {
        if (!enabled || parts.size !in 2..10_000 || !NativeBridge.supportsFileParts()) return false
        val lengths = parts.map { it.length() }.toLongArray()
        var bytes = 0L
        for (n in lengths) {
            if (n < 0 || n > maxBytes - bytes) throw IOException(output.path)
            bytes += n
        }
        val paths = parts.map { it.absolutePath } + output.absolutePath
        if (paths.any { it.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) != it }) return false
        val result = NativeBridge.runFileParts(paths.dropLast(1).toTypedArray(), arrayOf(output.absolutePath),
            lengths, false, ".solina-${UUID.randomUUID()}.parts", LongConsumer { active() })
        if (result != 0) throw IOException(output.path)
        return true
    }
}
