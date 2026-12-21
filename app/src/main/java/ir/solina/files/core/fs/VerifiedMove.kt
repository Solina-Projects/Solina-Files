package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.util.UUID

internal object VerifiedMove {
    fun run(
        source: File, target: File, replace: Boolean, progress: (Long) -> Unit,
        native: Boolean = BuildConfig.NATIVE_MOVE,
    ): Boolean {
        if (FsUtil.isSymlink(source) || FsUtil.isSymlink(target) ||
            FsUtil.isSameOrDescendant(source, target) || FsUtil.isSameOrDescendant(target, source)
        ) return false
        if (native) {
            val part = ".solina-${UUID.randomUUID()}.part"
            when (NativeBridge.tryMoveLocal(source.absolutePath, target.absolutePath, part, replace, progress)) {
                1 -> return true // Atomic rename. Do not introduce a cancellation point after commit.
                2 -> return true
                null -> Unit
                else -> return false
            }
        }
        // No native engine: stage the copy even on one volume. File.renameTo
        // alone cannot enforce the no-replace policy on a competing name.
        val inventory = MoveInventory()
        inventory.capture(source) { progress(0) }
        if (!VerifiedCopy.tree(source, target, replace, true, mutableListOf(), progress)) return false
        val a = ByteArray(65536)
        val b = ByteArray(65536)
        return inventory.removeUnchanged { file ->
            progress(0)
            val dst = if (file == source) target else target.resolve(file.relativeTo(source))
            if (FsUtil.isSymlink(dst) || FsUtil.isSymlink(file)) false
            else if (file.isDirectory) dst.isDirectory
            else dst.isFile && file.length() == dst.length() && equal(file, dst, a, b, progress)
        }
    }

    private fun equal(src: File, dst: File, a: ByteArray, b: ByteArray, progress: (Long) -> Unit): Boolean {
        src.inputStream().use { left ->
            dst.inputStream().use { right ->
                while (true) {
                    progress(0)
                    val n = left.read(a)
                    if (n < 0) return right.read() < 0
                    var offset = 0
                    while (offset < n) {
                        val count = right.read(b, offset, n - offset)
                        if (count < 0) return false
                        offset += count
                    }
                    if ((0 until n).any { a[it] != b[it] }) return false
                }
            }
        }
    }
}
