package ir.solina.files.core.remote

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPFileFilters
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.Closeable
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import java.time.Duration


class FtpFileSystem(private val connection: RemoteConnection) : RemoteFileSystem {
    override val exactFileSizes: Boolean get() = true

    private val client: FTPClient = if (connection.protocol == RemoteProtocol.FTPS) {
        FTPSClient(false)
    } else {
        FTPClient()
    }

    override fun connect() {
        client.connectTimeout = 15_000
        client.defaultTimeout = 30_000
        client.setDataTimeout(Duration.ofSeconds(60))
        client.setIpAddressFromPasvResponse(false)
        if (client is FTPSClient) {
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().first()
            client.setTrustManager(trust)
            client.setEndpointCheckingEnabled(true)
        }
        client.controlEncoding = "UTF-8"
        client.autodetectUTF8 = true
        try {
            client.connect(connection.host, connection.port)
        } catch (e: IOException) {
            throw when (e) {
                is java.net.ConnectException, is java.net.UnknownHostException, is java.net.SocketTimeoutException ->
                    RemoteConnectException(tr(R.string.remote_cant_reach, "${connection.host}:${connection.port}"), e)
                else -> RemoteConnectException(tr(R.string.remote_couldnt_connect_reason, e.message ?: e.javaClass.simpleName), e)
            }
        }
        if (!FTPReply.isPositiveCompletion(client.replyCode)) {
            silently { client.disconnect() }
            throw RemoteConnectException(tr(R.string.remote_server_refused, client.replyCode))
        }
        val user = if (connection.anonymous) "anonymous" else connection.username
        val pass = if (connection.anonymous) "anonymous@" else connection.password
        val ok = try {
            client.login(user, pass)
        } catch (e: IOException) {
            silently { client.disconnect() }
            throw RemoteConnectException(tr(R.string.remote_login_failed), e)
        }
        if (!ok) {
            silently { client.logout() }
            silently { client.disconnect() }
            throw RemoteAuthException(if (connection.anonymous) tr(R.string.remote_anonymous_refused) else tr(R.string.remote_wrong_login))
        }
        if (client is FTPSClient) {
            client.execPBSZ(0)
            client.execPROT("P")
        }
        client.enterLocalPassiveMode()
        if (!client.setFileType(FTP.BINARY_FILE_TYPE)) {
            silently { client.disconnect() }
            throw IOException(tr(R.string.remote_stream_invalid))
        }
    }

    override fun list(path: String): List<RemoteEntry> {
        val dir = RemotePaths.commandPath(path)
        return listForSync(dir)
    }

    override fun listForSync(path: String): List<RemoteEntry> {
        val dir = RemotePaths.commandPath(path)
        // Prefer machine-readable listings. Preserve unparsed rows rather than
        // dropping them, and request hidden files on legacy LIST servers.
        val entries = if (client.hasFeature("MLST")) {
            client.initiateMListParsing(dir).getFiles(FTPFileFilters.ALL)
        } else {
            val hidden = client.listHiddenFiles
            try {
                client.listHiddenFiles = true
                client.listFiles(dir, FTPFileFilters.ALL)
            } finally { client.listHiddenFiles = hidden }
        }
        if (!FTPReply.isPositiveCompletion(client.replyCode)) throw IOException(tr(R.string.remote_list_failed_reply, dir, client.replyString?.trim()))
        if (entries.any { it == null || !it.isValid }) throw IOException(tr(R.string.sync_preview_unreadable, dir))
        return RemotePaths.checkedListing(dir,
            entries.filter { it.name != "." && it.name != ".." }.map { it.toEntry(RemotePaths.checkedChild(dir, it.name)) })
    }

    override fun stat(path: String): RemoteEntry? {
        val p = RemotePaths.commandPath(path)
        if (p == "/") return RemoteEntry("/", "/", isDirectory = true, size = 0, modified = 0)
        if (client.hasFeature("MLST")) {
            client.mlistFile(p)?.let {
                if (!it.isValid) throw IOException(tr(R.string.remote_unsafe_listing))
                return it.toEntry(p).copy(name = RemotePaths.name(p))
            }
        }
        return listForSync(RemotePaths.parent(p)).firstOrNull { it.path == p }
    }

    override fun openInput(path: String): InputStream {
        val stream = client.retrieveFileStream(RemotePaths.commandPath(path))
            ?: throw IOException(tr(R.string.remote_open_failed_reply, path, client.replyString?.trim()))
        return object : FilterInputStream(stream) {
            private var completed = false
            override fun close() {
                if (completed) return
                completed = true
                try {
                    super.close()
                    finishData()
                } catch (e: Throwable) {
                    silently { client.disconnect() }
                    throw e
                }
            }
        }
    }

    private fun finishData() {
        if (!client.completePendingCommand())
            throw IOException(tr(R.string.remote_stream_invalid))
    }

    // Data-channel EOF is not completion. Close the data stream, then require
    // FTP's positive final control reply. On cancellation/error discard the
    // connection; a stale reply must never be consumed by the next command.
    private inline fun <S : Closeable, T> transfer(stream: S, block: (S) -> T): T = try {
        val value = stream.use(block)
        finishData()
        value
    } catch (e: Throwable) {
        silently { client.disconnect() }
        throw e
    }

    private fun receive(path: String, into: OutputStream, expected: Long, hashing: Boolean, onBytes: (Long) -> Unit): RemoteReceipt {
        val stream = client.retrieveFileStream(RemotePaths.commandPath(path))
            ?: throw IOException(tr(R.string.remote_download_failed_reply, client.replyString?.trim()))
        return transfer(stream) { RemoteStreamPump.copy(it, into, expected, hashing, onBytes = onBytes) }
    }

    override fun download(path: String, into: OutputStream, onBytes: (Long) -> Unit) {
        receive(path, into, -1, false, onBytes)
    }

    override fun downloadChecked(path: String, into: OutputStream, expected: Long, onBytes: (Long) -> Unit): RemoteReceipt =
        receive(path, into, expected, true, onBytes)

    override fun upload(from: InputStream, path: String, onBytes: (Long) -> Unit) {
        val stream = client.storeFileStream(RemotePaths.commandPath(path))
            ?: throw IOException(tr(R.string.remote_upload_failed_reply, client.replyString?.trim()))
        transfer(stream) { RemoteStreamPump.copy(from, it, onBytes = onBytes) }
    }

    override fun mkdir(path: String) {
        if (!client.makeDirectory(RemotePaths.commandPath(path))) {
            throw IOException(tr(R.string.remote_mkdir_failed_reply, client.replyString?.trim()))
        }
    }

    override val nonRecursiveDirectoryDelete: Boolean get() = true

    override fun delete(path: String, recursive: Boolean) {
        val p = RemotePaths.commandPath(path)
        val entry = stat(p)
        if (entry?.isDirectory == true) {
            if (recursive) list(p).forEach { delete(it.path, recursive = true) }
            if (!client.removeDirectory(p)) throw IOException(tr(R.string.remote_delete_folder_failed_reply, client.replyString?.trim()))
        } else {
            if (!client.deleteFile(p)) throw IOException(tr(R.string.remote_delete_file_failed_reply, client.replyString?.trim()))
        }
    }

    override fun rename(from: String, to: String) {
        if (!client.rename(RemotePaths.commandPath(from), RemotePaths.commandPath(to))) {
            throw IOException(tr(R.string.remote_rename_failed_reply, client.replyString?.trim()))
        }
    }

    override val isConnected: Boolean get() = client.isConnected && client.isAvailable

    override fun close() {
        silently { if (client.isConnected) client.logout() }
        silently { if (client.isConnected) client.disconnect() }
    }

    private fun FTPFile.toEntry(fullPath: String) = RemoteEntry(
        name = name,
        path = fullPath,
        isDirectory = isDirectory,
        size = size.coerceAtLeast(0),
        modified = timestamp?.timeInMillis ?: 0,
        isSymlink = isSymbolicLink,
        isSpecial = !isFile && !isDirectory && !isSymbolicLink,
    )

    private inline fun silently(block: () -> Unit) = try { block() } catch (_: Exception) {}
}
