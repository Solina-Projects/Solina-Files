package ir.solina.files.core.archive

import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.io.IOException
import java.util.UUID

/** An unsupported ZIP layout is the only native failure that permits the
 * compatibility editor. Once Rust starts a staged mutation it owns the outcome. */
internal object NativeZipEdit {
    private const val UNSUPPORTED = -1
    private fun wellFormed(s: String) = s.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == s
    fun run(zip: File, mode: Int, names: List<String>, files: List<File> = emptyList(),
        enabled: Boolean = BuildConfig.NATIVE_TOOLING): Int? {
        if (!enabled || !zip.extension.equals("zip", true) || !zip.isFile ||
            !wellFormed(zip.absolutePath) || names.any { !wellFormed(it) } ||
            files.any { !wellFormed(it.absolutePath) }) return null
        val result = NativeBridge.tryZipEdit(zip.absolutePath, ".solina-${UUID.randomUUID()}.part",
            mode, names.toTypedArray(), files.map { it.absolutePath }.toTypedArray()) ?: return null
        return when {
            result >= 0 -> result
            result == UNSUPPORTED -> null
            result == -3 -> throw IOException(tr(R.string.common_already_exists, names.lastOrNull().orEmpty()))
            result == -4 -> throw IOException(tr(R.string.archive_not_in_archive, names.firstOrNull().orEmpty()))
            else -> throw IOException(zip.path)
        }
    }
}
