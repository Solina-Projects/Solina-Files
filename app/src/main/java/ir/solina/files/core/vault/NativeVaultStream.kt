package ir.solina.files.core.vault

import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.function.LongConsumer

internal object NativeVaultStream {
    fun supported(): Boolean = BuildConfig.NATIVE_TOOLING && NativeBridge.supportsVaultStream()
    fun run(
        input: InputStream, output: OutputStream, key: ByteArray, id: ByteArray, prefix: ByteArray,
        log: Int, decrypt: Boolean, alive: () -> Boolean, progress: (Long) -> Unit,
    ): Long {
        val scratch = ByteArray(64 * 1024)
        return try {
            val result = NativeBridge.runVaultStream(input, output, scratch, key, id, prefix, log, decrypt,
                Runnable { if (!alive()) throw VaultLockedException() }, LongConsumer { progress(it) })
            when {
                result >= 0 -> result
                result == -4L -> throw VaultLockedException()
                result == -3L -> throw IOException(tr(R.string.files_cipher_too_large))
                decrypt -> throw VaultDamagedException()
                else -> throw IOException(tr(R.string.files_cipher_failed))
            }
        } finally { scratch.fill(0) }
    }
}
