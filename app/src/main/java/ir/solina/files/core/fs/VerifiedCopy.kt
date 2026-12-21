package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

enum class CopyStatus { VERIFIED, SKIPPED, NO_SPACE, INVALID, FAILED }
data class CopyResult(val source: String, val destination: String, val status: CopyStatus)

internal object VerifiedCopy {
    fun tree(
        src: File, dst: File, overwrite: Boolean, keepTime: Boolean,
        results: MutableList<CopyResult>, progress: (Long) -> Unit,
    ): Boolean {
        fun record(status: CopyStatus): Boolean {
            results += CopyResult(src.path, dst.path, status)
            return status == CopyStatus.VERIFIED
        }
        progress(0)
        return try {
            if (FsUtil.isSymlink(src) || FsUtil.isSymlink(dst)) return record(CopyStatus.FAILED)
            if (src.isDirectory) {
                val children = src.listFiles() ?: return record(CopyStatus.FAILED)
                if (dst.exists() && !overwrite) return record(CopyStatus.SKIPPED)
                if (!dst.isDirectory && !dst.mkdir()) return record(CopyStatus.FAILED)
                var complete = true
                for (child in children) {
                    if (!tree(child, File(dst, child.name), overwrite, keepTime, results, progress)) complete = false
                }
                if (complete && keepTime) dst.setLastModified(src.lastModified())
                complete
            } else {
                if (!src.isFile || dst.isDirectory) return record(CopyStatus.FAILED)
                if (!overwrite && dst.exists()) return record(CopyStatus.SKIPPED)
                val status = file(src, dst, overwrite, progress)
                if (status == CopyStatus.VERIFIED && keepTime) dst.setLastModified(src.lastModified())
                record(status)
            }
        } catch (_: IOException) { record(CopyStatus.FAILED) }
        catch (_: SecurityException) { record(CopyStatus.FAILED) }
    }

    internal fun file(
        src: File, dst: File, overwrite: Boolean, progress: (Long) -> Unit,
        native: Boolean = BuildConfig.NATIVE_COPY,
    ): CopyStatus {
        val dir = dst.absoluteFile.parentFile ?: return CopyStatus.FAILED
        if (native) {
            val part = File(dir, ".solina-${UUID.randomUUID()}.part")
            when (NativeBridge.tryVerifiedCopy(src.absolutePath, dst.absolutePath, part.path, overwrite, progress)) {
                0 -> return CopyStatus.VERIFIED
                2 -> return CopyStatus.NO_SPACE
                3 -> return CopyStatus.INVALID
                null -> Unit // Missing engine only; never retry a failed write.
                else -> return CopyStatus.FAILED
            }
        }
        val size = src.length()
        val modified = src.lastModified()
        if (dir.usableSpace < size) return CopyStatus.NO_SPACE
        val old = if (dst.exists()) dst.lastModified() to dst.length() else null
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var copied = 0L
        try {
            LocalFileAccess.stagedWrite(dst, replace = overwrite && old != null, expected = old, verify = { part ->
                val expected = hash.digest()
                part.inputStream().use { input ->
                    while (true) {
                        progress(0)
                        val n = input.read(buffer)
                        if (n < 0) break
                        hash.update(buffer, 0, n)
                    }
                }
                if (copied != size || size != src.length() || modified != src.lastModified() ||
                    !expected.contentEquals(hash.digest())) throw InvalidCopy()
            }) { out ->
                src.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        copied += n
                        if (copied > size) throw InvalidCopy()
                        out.write(buffer, 0, n)
                        hash.update(buffer, 0, n)
                        progress(n.toLong())
                    }
                }
            }
        } catch (_: InvalidCopy) { return CopyStatus.INVALID }
        return CopyStatus.VERIFIED
    }

    private class InvalidCopy : IOException()
}
