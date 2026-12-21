package ir.solina.files.core.fs

import java.io.File
import java.io.IOException

/** Only remove the exact entries seen before a copy-based move. Never walk and
 * recursively delete a live source again after the copy has finished. */
internal class MoveInventory(private val access: FileAccess = LocalFileAccess) {
    private data class Stamp(val file: File, val directory: Boolean, val size: Long, val modified: Long)
    private val entries = mutableListOf<Stamp>()

    fun capture(file: File, checkpoint: () -> Unit = {}) {
        checkpoint()
        if (access.isSymlink(file) || (!file.isFile && !file.isDirectory)) throw IOException(file.path)
        val directory = file.isDirectory
        entries.add(Stamp(file, directory, file.length(), file.lastModified()))
        if (directory) {
            val children = file.listFiles() ?: throw IOException(file.path)
            children.forEach { capture(it, checkpoint) }
        }
    }

    private fun unchanged(s: Stamp): Boolean = !access.isSymlink(s.file) &&
        s.directory == s.file.isDirectory && s.modified == s.file.lastModified() &&
        (s.directory || (s.file.isFile && s.file.length() == s.size))

    fun removeUnchanged(verify: (File) -> Boolean = { true }): Boolean {
        if (entries.isEmpty() || !entries.all { unchanged(it) && verify(it.file) }) return false
        for (entry in entries.asReversed()) {
            if (!verify(entry.file)) return false
            if (entry.directory) {
                if (!entry.file.isDirectory || access.isSymlink(entry.file)) return false
            } else if (!unchanged(entry)) return false
            if (!entry.file.delete()) return false
        }
        return true
    }
}
