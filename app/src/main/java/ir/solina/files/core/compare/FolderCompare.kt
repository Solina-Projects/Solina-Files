package ir.solina.files.core.compare

import ir.solina.files.BuildConfig
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object FolderCompare {
    suspend fun compare(left: File, right: File, native: Boolean = BuildConfig.NATIVE_COMPARE): List<ArchiveEntryDiff> {
        if (native) {
            NativeBridge.tryCompare(left.absolutePath, right.absolutePath, true)?.let { return decode(it) }
        }
        return local(left, right)
    }

    // Big-endian status, two sizes and length-prefixed UTF-8. Names may contain newlines.
    internal suspend fun decode(bytes: ByteArray): List<ArchiveEntryDiff> {
        val data = ByteBuffer.wrap(bytes)
        val rows = ArrayList<ArchiveEntryDiff>()
        while (data.hasRemaining()) {
            currentCoroutineContext().ensureActive()
            val status = when (data.get().toInt()) {
                0 -> EntryDiff.ADDED
                1 -> EntryDiff.REMOVED
                2 -> EntryDiff.CHANGED
                3 -> EntryDiff.SAME
                4 -> EntryDiff.UNREADABLE
                else -> throw IOException("Invalid comparison status")
            }
            val left = data.long
            val right = data.long
            val length = data.int
            require(length in 1..data.remaining())
            val path = String(bytes, data.position(), length, Charsets.UTF_8)
            data.position(data.position() + length)
            require(rows.isEmpty() || rows.last().path < path) { "Invalid comparison order" }
            rows += ArchiveEntryDiff(path, status, left, right)
        }
        return rows
    }

    private data class Pairing(val path: String, val left: File?, val right: File?)

    private fun File?.sizeOrMissing() = if (this != null && isFile && !FsUtil.isSymlink(this)) length() else -1L

    private fun File?.unknown() = this != null &&
        (FsUtil.isSymlink(this) || !canRead() || (!isFile && !isDirectory))

    private suspend fun local(left: File, right: File): List<ArchiveEntryDiff> {
        val stack = ArrayDeque<Pairing>()
        stack.add(Pairing("", left, right))
        val rows = ArrayList<ArchiveEntryDiff>()
        while (stack.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (path, a, b) = stack.removeLast()
            val status = try {
                when {
                    a.unknown() || b.unknown() -> EntryDiff.UNREADABLE
                    path.isEmpty() && (a?.isDirectory != true || b?.isDirectory != true) -> EntryDiff.UNREADABLE
                    a?.isFile != true && b?.isFile != true -> {
                        val l = a?.listFiles()
                        val r = b?.listFiles()
                        if ((a != null && l == null) || (b != null && r == null)) {
                            EntryDiff.UNREADABLE
                        } else if (a == null && r.orEmpty().isEmpty()) {
                            EntryDiff.ADDED
                        } else if (b == null && l.orEmpty().isEmpty()) {
                            EntryDiff.REMOVED
                        } else {
                            val x = l.orEmpty().associateBy { it.name }
                            val y = r.orEmpty().associateBy { it.name }
                            for (name in x.keys + y.keys) {
                                currentCoroutineContext().ensureActive()
                                val rel = if (path.isEmpty()) name else "$path/$name"
                                stack.add(Pairing(rel, x[name], y[name]))
                            }
                            continue
                        }
                    }
                    a == null -> EntryDiff.ADDED
                    b == null -> EntryDiff.REMOVED
                    a.isDirectory || b.isDirectory || a.length() != b.length() -> EntryDiff.CHANGED
                    FileCompare.stream(a, b, false).identical -> EntryDiff.SAME
                    else -> EntryDiff.CHANGED
                }
            } catch (_: IOException) {
                EntryDiff.UNREADABLE
            } catch (_: SecurityException) {
                EntryDiff.UNREADABLE
            }
            rows += ArchiveEntryDiff(path.ifEmpty { "." }, status, a.sizeOrMissing(), b.sizeOrMissing())
        }
        return rows.sortedBy { it.path }
    }
}
