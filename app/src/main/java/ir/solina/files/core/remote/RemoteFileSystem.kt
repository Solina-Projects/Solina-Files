package ir.solina.files.core.remote

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.vault.Vault
import ir.solina.files.core.vault.VaultFileSystem
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class RemoteAuthException(message: String) : IOException(message)

class RemoteConnectException(message: String, cause: Throwable? = null) : IOException(message, cause)

interface RemoteFileSystem : Closeable {
    /** Network adapter listings provide a concrete content length. */
    val exactFileSizes: Boolean get() = false

    fun connect()

    fun list(path: String): List<RemoteEntry>

    /** A synchronization inventory must not silently return a partial listing. */
    fun listForSync(path: String): List<RemoteEntry> = list(path)

    fun stat(path: String): RemoteEntry?

    fun openInput(path: String): InputStream

    fun download(path: String, into: OutputStream, onBytes: (Long) -> Unit = {})

    /** Exact length (if known) and SHA-256, only after protocol completion. */
    fun downloadChecked(path: String, into: OutputStream, expected: Long, onBytes: (Long) -> Unit = {}): RemoteReceipt =
        RemoteStreamPump.verifiedOutput(into, expected) { download(path, it, onBytes) }

    fun upload(from: InputStream, path: String, onBytes: (Long) -> Unit = {})

    /** Create a fresh regular file; never truncate an existing name. */
    fun uploadForSync(from: InputStream, path: String, onBytes: (Long) -> Unit = {}) {
        throw IOException(tr(R.string.sync_remote_publish_unsupported))
    }

    fun mkdir(path: String)

    fun delete(path: String, recursive: Boolean)

    /** True only where the server can reject deletion of a nonempty directory. */
    val nonRecursiveDirectoryDelete: Boolean get() = false

    /** True only when the protocol rename contract rejects an existing destination. */
    val syncNoReplaceRename: Boolean get() = false

    fun rename(from: String, to: String)

    fun newlyTrustedHostKey(): String? = null

    val isConnected: Boolean get() = true
}

class RemotePasswordNeededException(val connection: RemoteConnection) :
    IOException(tr(R.string.remote_password_needed, connection.name.ifBlank { connection.host }))

class RemoteHostKeyChangedException(message: String, val presented: String? = null) : IOException(message)

object RemoteFileSystems {
    fun create(connection: RemoteConnection): RemoteFileSystem = when (connection.protocol) {
        RemoteProtocol.FTP, RemoteProtocol.FTPS -> FtpFileSystem(connection)
        RemoteProtocol.SFTP -> SftpFileSystem(connection)
        RemoteProtocol.SMB -> SmbFileSystem(connection)
        RemoteProtocol.WEBDAV, RemoteProtocol.WEBDAVS -> WebDavFileSystem(connection)
        RemoteProtocol.SAF -> SafFileSystem(connection, SafFileSystem.appContext ?: throw IOException(tr(R.string.remote_saf_not_here)))
        RemoteProtocol.VAULT -> VaultFileSystem(Vault.store)
    }
}
