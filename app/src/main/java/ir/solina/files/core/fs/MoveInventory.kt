package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.io.IOException

/** Only remove the exact entries seen before a copy-based move. Never walk and
 * recursively delete a live source again after the copy has finished. */
internal class MoveInventory(
    private val access: FileAccess = LocalFileAccess,
    private val native: Boolean = BuildConfig.NATIVE_MOVE,
) {
    private var nativeRoot: File? = null
    private var nativePacket: ByteArray? = null
    private data class Stamp(val file: File, val directory: Boolean, val size: Long, val modified: Long)
    private val entries = mutableListOf<Stamp>()

    fun capture(file: File, checkpoint: () -> Unit = {}) {
        checkpoint()
        check(nativeRoot == null) { "Inventory already captured" }
        if (entries.isEmpty() && access === LocalFileAccess && native && NativeBridge.supportsMoveInventory()) {
            val path = file.absolutePath
            if (path.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) != path) throw IOException(file.path)
            nativePacket = NativeBridge.snapshotMoveInventory(path, Runnable { checkpoint() }) ?: throw IOException(file.path)
            nativeRoot = file
            return
        }
        captureJvm(file, checkpoint)
    }

    private fun captureJvm(file: File, checkpoint: () -> Unit) {
        checkpoint()
        if (access.isSymlink(file) || (!file.isFile && !file.isDirectory)) throw IOException(file.path)
        val directory = file.isDirectory
        entries.add(Stamp(file, directory, file.length(), file.lastModified()))
        if (directory) {
            val children = file.listFiles() ?: throw IOException(file.path)
            children.forEach { captureJvm(it, checkpoint) }
        }
    }

    private fun unchanged(s: Stamp): Boolean = !access.isSymlink(s.file) &&
        s.directory == s.file.isDirectory && s.modified == s.file.lastModified() &&
        (s.directory || (s.file.isFile && s.file.length() == s.size))

    fun removeUnchanged(verify: (File) -> Boolean = { true }): Boolean {
        nativeRoot?.let { root ->
            val packet = nativePacket ?: return false
            return NativeBridge.cleanMoveInventory(root.absolutePath, packet, java.util.function.Predicate { relative ->
                verify(if (relative.isEmpty()) root else File(root, relative))
            })
        }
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
