package ir.solina.files.core.fs

import java.io.File
import java.io.IOException

/** Only remove the exact entries seen before a copy-based move. Never walk and
 * recursively delete a live source again after the copy has finished. */
internal class MoveInventory(private val access: FileAccess = LocalFileAccess) {
    private data class Stamp(val file: File, val directory: Boolean, val size: Long, val modified: Long)
    private val entries = mutableListOf<Stamp>()

    fun capture(file: File) {
        if (access.isSymlink(file) || (!file.isFile && !file.isDirectory)) throw IOException(file.path)
        val directory = file.isDirectory
        entries.add(Stamp(file, directory, file.length(), file.lastModified()))
        if (directory) {
            val children = file.listFiles() ?: throw IOException(file.path)
            children.forEach(::capture)
        }
    }

    private fun unchanged(s: Stamp): Boolean = !access.isSymlink(s.file) &&
        s.directory == s.file.isDirectory && s.modified == s.file.lastModified() &&
        (s.directory || (s.file.isFile && s.file.length() == s.size))

    fun removeUnchanged(): Boolean {
        if (entries.isEmpty() || !entries.all(::unchanged)) return false
        for (entry in entries.asReversed()) {
            if (entry.directory) {
                if (!entry.file.isDirectory || access.isSymlink(entry.file)) return false
            } else if (!unchanged(entry)) return false
            if (!entry.file.delete()) return false
        }
        return true
    }
}
