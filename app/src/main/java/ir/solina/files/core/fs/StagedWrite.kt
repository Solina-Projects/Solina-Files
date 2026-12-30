package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/** Publish only after closing the complete sibling. Never unlink the old destination. */
internal inline fun FileAccess.stagedWrite(
    target: File,
    replace: Boolean = true,
    expected: Pair<Long, Long>? = null,
    noinline verify: ((File) -> Unit)? = null,
    write: (OutputStream) -> Unit,
) {
    val parent = target.parentFile ?: throw IOException(target.path)
    val part = child(parent, ".solina-${UUID.randomUUID()}.part")
    if (!part.createNewFile()) throw IOException(part.path)
    try {
        openOutput(part).use { output ->
            write(output)
            output.flush()
            if (output is FileOutputStream) output.fd.sync()
        }
        verify?.invoke(part)
        if (isSymlink(target) || target.isDirectory || (!replace && target.exists()) ||
            (expected != null && (!target.exists() || expected != (target.lastModified() to target.length())))
        ) throw IOException(target.path)
        val published = if (!replace && this === LocalFileAccess && BuildConfig.NATIVE_COPY)
            NativeBridge.tryPublishNewFile(part.absolutePath, target.absolutePath) else null
        // Only a missing symbol permits the compatibility path. A failed
        // RENAME_NOREPLACE must never become an overwriting renameTo.
        if (!(published ?: part.renameTo(target))) throw IOException(target.path)
    } finally {
        part.delete()
    }
}
