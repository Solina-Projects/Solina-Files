package ir.solina.files.core.vault

import ir.solina.files.BuildConfig
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.stagedWrite
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/** Encrypted bytes only. Rotation never moves away the old primary. */
internal object VaultIndexPublication {
    const val INDEX_LIMIT = NativeVaultIndex.MAX_BYTES + 64
    const val KEY_LIMIT = 64 * 1024
    fun digest(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun read(file: File, limit: Int): ByteArray {
        val length = file.length()
        if (!file.isFile || FsUtil.isSymlink(file) || length !in 1..limit.toLong())
            throw VaultDamagedException()
        val bytes = ByteArray(length.toInt())
        DataInputStream(file.inputStream()).use {
            it.readFully(bytes)
            if (it.read() != -1) throw VaultDamagedException()
        }
        return bytes
    }

    fun commit(directory: File, data: ByteArray, key: Boolean = false, previous: ByteArray? = null,
        enabled: Boolean = BuildConfig.NATIVE_TOOLING) {
        val max = if (key) KEY_LIMIT else INDEX_LIMIT
        if (data.size !in 1..max || key && previous != null || previous != null && previous.size != 32)
            throw VaultDamagedException()
        if (!directory.isDirectory && !directory.mkdirs() || FsUtil.isSymlink(directory)) throw IOException(directory.path)
        if (enabled && NativeBridge.supportsVaultCommit()) {
            val result = NativeBridge.runVaultCommit(directory.absolutePath,if (key) 1 else 0,data,previous ?: ByteArray(0),UUID.randomUUID().toString())
            // 2 = primary published; parent sync failed. Do not retry or
            // roll back a successful publication and then delete its blobs.
            if (result != 0 && result != 2) throw IOException(directory.path)
            return
        }
        val primary = File(directory,if (key) "vault.json" else "index.bin")
        val backup = File(directory,"index.bin.bak")
        if (FsUtil.isSymlink(primary) || !key && FsUtil.isSymlink(backup)) throw VaultDamagedException()
        fun write(file: File, bytes: ByteArray) {
            LocalFileAccess.stagedWrite(file, verify = { part ->
                if (!read(part,max).contentEquals(bytes)) throw IOException(file.path)
            }) { it.write(bytes) }
        }
        if (previous != null) {
            val old = read(primary,INDEX_LIMIT)
            if (!MessageDigest.isEqual(digest(old),previous)) throw VaultDamagedException()
            write(backup,old)
            if (!MessageDigest.isEqual(digest(read(primary,INDEX_LIMIT)),previous)) throw VaultDamagedException()
        }
        write(primary,data)
    }
}
