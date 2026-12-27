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
        native: Boolean = BuildConfig.NATIVE_COPY,
    ): Boolean {
        if (native && src.isDirectory && NativeBridge.supportsCopyTree()) {
            val packet = NativeBridge.runCopyTree(src.absolutePath, dst.absolutePath,
                ".solina-${UUID.randomUUID()}.part", overwrite, keepTime, progress)
            // Null here means a failed native walk, not a missing engine.
            // Never replay the tree after a possibly partial publication.
            if (packet == null) {
                results += CopyResult(src.path, dst.path, CopyStatus.FAILED)
                return false
            }
            return try {
                val p = java.nio.ByteBuffer.wrap(packet).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val complete = p.get().toInt()
                val count = p.int
                require(complete in 0..1 && count in 0..250_000 && packet.size <= 32*1024*1024)
                val decoded = ArrayList<CopyResult>(count)
                val seen = HashSet<String>()
                repeat(count) {
                    val status = CopyStatus.entries[p.get().toInt()]
                    val len = p.int
                    require(len in 0..p.remaining())
                    val rel = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(ByteArray(len).also { p.get(it) })).toString()
                    require(rel.isEmpty() || (!rel.startsWith('/') && '\u0000' !in rel &&
                        rel.split('/').none { it.isEmpty() || it == "." || it == ".." }))
                    require(seen.add(rel))
                    decoded += CopyResult(if (rel.isEmpty()) src.path else File(src, rel).path,
                        if (rel.isEmpty()) dst.path else File(dst, rel).path, status)
                }
                require(!p.hasRemaining() && (complete == 1) == decoded.all { it.status == CopyStatus.VERIFIED })
                results += decoded
                complete == 1
            } catch (_: Exception) {
                results += CopyResult(src.path, dst.path, CopyStatus.FAILED)
                false
            }
        }
        return treeJvm(src, dst, overwrite, keepTime, results, progress, native)
    }

    private fun treeJvm(
        src: File, dst: File, overwrite: Boolean, keepTime: Boolean,
        results: MutableList<CopyResult>, progress: (Long) -> Unit, native: Boolean,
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
                val existed = dst.exists()
                if (existed && !overwrite) return record(CopyStatus.SKIPPED)
                if (existed && !dst.isDirectory || !existed && !dst.mkdir()) return record(CopyStatus.FAILED)
                var complete = true
                for (child in children) {
                    if (!treeJvm(child, File(dst, child.name), overwrite, keepTime, results, progress, native)) complete = false
                }
                if (complete && keepTime) dst.setLastModified(src.lastModified())
                complete
            } else {
                if (!src.isFile || dst.isDirectory) return record(CopyStatus.FAILED)
                val existed = dst.exists()
                if (!overwrite && existed) return record(CopyStatus.SKIPPED)
                val status = file(src, dst, overwrite && existed, progress, native)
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
