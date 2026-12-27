package ir.solina.files.core.remote

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.util.EnumSet

class SftpFileSystem(private val connection: RemoteConnection) : RemoteFileSystem {
    override val exactFileSizes: Boolean get() = true

    private var sshClient: SSHClient? = null
    private var sftp: SFTPClient? = null
    private var keyRejected = false
    private var presented: String? = null

    override fun connect() {
        CryptoProviders.ensureBouncyCastle()
        val ssh = SSHClient().also { sshClient = it }
        ssh.connectTimeout = 15_000
        ssh.timeout = 30_000
        ssh.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                val fingerprint = sha256(key.encoded)
                return (connection.hostKey == fingerprint).also { ok -> if (!ok) { keyRejected = true; presented = fingerprint } }
            }

            override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
        })
        try {
            ssh.connect(connection.host, connection.port)
        } catch (e: IOException) {
            silently { ssh.disconnect() }
            if (keyRejected) throw RemoteHostKeyChangedException(tr(R.string.remote_host_key_changed), presented)
            throw when (e) {
                is java.net.ConnectException, is java.net.UnknownHostException, is java.net.SocketTimeoutException ->
                    RemoteConnectException(tr(R.string.remote_cant_reach, "${connection.host}:${connection.port}"), e)
                else -> RemoteConnectException(tr(R.string.remote_couldnt_connect_reason, rootMessage(e)), e)
            }
        }
        try {
            val user = if (connection.anonymous) "anonymous" else connection.username
            ssh.authPassword(user, connection.password)
        } catch (e: UserAuthException) {
            silently { ssh.disconnect() }
            throw RemoteAuthException(tr(R.string.remote_wrong_login))
        } catch (e: IOException) {
            silently { ssh.disconnect() }
            throw RemoteConnectException(tr(R.string.remote_auth_failed), e)
        }
        sftp = ssh.newSFTPClient()
    }

    private fun rootMessage(e: Throwable): String {
        var t: Throwable = e
        while (t.cause != null && t.cause !== t) t = t.cause!!
        return t.message ?: t.javaClass.simpleName
    }


    override val isConnected: Boolean get() = sftp != null && sshClient?.isConnected == true

    override fun list(path: String): List<RemoteEntry> {
        val dir = RemotePaths.commandPath(path)
        return RemotePaths.checkedListing(dir, client().ls(dir)
            .filter { it.name != "." && it.name != ".." }
            .map { info ->
                val attrs = info.attributes
                RemoteEntry(
                    name = info.name,
                    path = RemotePaths.checkedChild(dir, info.name),
                    isDirectory = info.isDirectory,
                    size = attrs.size.coerceAtLeast(0),
                    modified = attrs.mtime * 1000L,
                    isSymlink = info.attributes.type == net.schmizz.sshj.sftp.FileMode.Type.SYMLINK,
                    isSpecial = info.attributes.type !in listOf(net.schmizz.sshj.sftp.FileMode.Type.REGULAR, net.schmizz.sshj.sftp.FileMode.Type.DIRECTORY, net.schmizz.sshj.sftp.FileMode.Type.SYMLINK),
                )
            })
    }

    override fun stat(path: String): RemoteEntry? {
        val p = RemotePaths.commandPath(path)
        if (p == "/") return RemoteEntry("/", "/", isDirectory = true, size = 0, modified = 0)
        return try {
            val a = client().lstat(p)
            RemoteEntry(
                name = RemotePaths.name(p),
                path = p,
                isDirectory = a.type == net.schmizz.sshj.sftp.FileMode.Type.DIRECTORY,
                size = a.size.coerceAtLeast(0),
                modified = a.mtime * 1000L,
                isSymlink = a.type == net.schmizz.sshj.sftp.FileMode.Type.SYMLINK,
                isSpecial = a.type !in listOf(net.schmizz.sshj.sftp.FileMode.Type.REGULAR, net.schmizz.sshj.sftp.FileMode.Type.DIRECTORY, net.schmizz.sshj.sftp.FileMode.Type.SYMLINK),
            )
        } catch (e: SFTPException) {
            if (e.statusCode in setOf(Response.StatusCode.NO_SUCH_FILE, Response.StatusCode.NO_SUCH_PATH)) null else throw e
        }
    }

    override fun openInput(path: String): InputStream {
        val remote: RemoteFile = client().open(RemotePaths.commandPath(path), EnumSet.of(OpenMode.READ))
        val stream = remote.RemoteFileInputStream()
        return object : FilterInputStream(stream) {
            override fun close() {
                try { super.close() } finally { remote.close() }
            }
        }
    }

    private fun receive(path: String, into: OutputStream, expected: Long, hashing: Boolean, onBytes: (Long) -> Unit): RemoteReceipt =
        client().open(RemotePaths.commandPath(path), EnumSet.of(OpenMode.READ)).use { remote ->
            remote.RemoteFileInputStream().use { input -> RemoteStreamPump.copy(input, into, expected, hashing, onBytes = onBytes) }
        }

    override fun download(path: String, into: OutputStream, onBytes: (Long) -> Unit) {
        receive(path, into, -1, false, onBytes)
    }

    override fun downloadChecked(path: String, into: OutputStream, expected: Long, onBytes: (Long) -> Unit): RemoteReceipt =
        receive(path, into, expected, true, onBytes)

    override fun upload(from: InputStream, path: String, onBytes: (Long) -> Unit) {
        val modes = EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)
        client().open(RemotePaths.commandPath(path), modes).use { remote ->
            remote.RemoteFileOutputStream().use { output -> RemoteStreamPump.copy(from, output, onBytes = onBytes) }
        }
    }

    override fun uploadForSync(from: InputStream, path: String, onBytes: (Long) -> Unit) {
        client().open(RemotePaths.commandPath(path), EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)).use { remote ->
            remote.RemoteFileOutputStream().use { output -> RemoteStreamPump.copy(from, output, onBytes = onBytes) }
        }
    }

    override fun mkdir(path: String) = client().mkdir(RemotePaths.commandPath(path))

    override val nonRecursiveDirectoryDelete: Boolean get() = true

    override fun delete(path: String, recursive: Boolean) {
        val p = RemotePaths.commandPath(path)
        val entry = stat(p)
        if (entry?.isDirectory == true) {
            if (recursive) list(p).forEach { delete(it.path, recursive = true) }
            client().rmdir(p)
        } else {
            client().rm(p)
        }
    }

    override val syncNoReplaceRename: Boolean get() = true

    override fun rename(from: String, to: String) =
        client().rename(RemotePaths.commandPath(from), RemotePaths.commandPath(to))

    override fun close() {
        silently { sftp?.close() }
        silently { sshClient?.takeIf { it.isConnected }?.disconnect() }
    }

    private fun client(): SFTPClient = sftp ?: error(tr(R.string.remote_not_connected))

    private fun sha256(bytes: ByteArray): String =
        java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

    private inline fun silently(block: () -> Unit) = try { block() } catch (_: Exception) {}
}
