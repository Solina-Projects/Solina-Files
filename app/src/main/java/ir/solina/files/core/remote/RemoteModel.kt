package ir.solina.files.core.remote

import androidx.annotation.StringRes
import ir.solina.files.R

import kotlinx.serialization.Serializable

@Serializable
enum class RemoteProtocol(val defaultPort: Int, @StringRes val label: Int) {
    FTP(21, R.string.model_protocol_ftp),
    FTPS(21, R.string.model_protocol_ftps),
    SFTP(22, R.string.model_protocol_sftp),
    SMB(445, R.string.model_protocol_smb),
    WEBDAV(80, R.string.model_protocol_webdav),
    WEBDAVS(443, R.string.model_protocol_webdavs),
    SAF(0, R.string.model_protocol_saf),
    VAULT(0, R.string.model_protocol_vault),
}

@Serializable
data class RemoteConnection(
    val id: String,
    val name: String,
    val protocol: RemoteProtocol,
    val host: String,
    val port: Int = protocol.defaultPort,
    val username: String = "",
    val password: String = "",
    val anonymous: Boolean = false,
    val savePassword: Boolean = true,
    val initialPath: String = "/",
    val hostKey: String = "",
) {
    val displayAddress: String
        get() = if (protocol == RemoteProtocol.SAF) safAddress() else buildString {
            append(protocol.name.lowercase()).append("://")
            if (!anonymous && username.isNotBlank()) append(username).append('@')
            append(host)
            if (port != protocol.defaultPort) append(':').append(port)
        }

    private fun safAddress(): String = runCatching {
        val uri = java.net.URI(host)
        uri.authority + " · " + uri.path.substringAfter("/tree/")
    }.getOrDefault(host)
}

data class RemoteEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
    val isSymlink: Boolean = false,
    val isSpecial: Boolean = false,
)

object RemotePaths {
    /** A server-provided name is one component, never an absolute or relative path. */
    fun validChild(name: String): Boolean = name.isNotEmpty() && name.length <= 4096 &&
        name !in listOf(".", "..") && name.none { it == '/' || it == '\\' || it == '\u0000' || it == '\r' || it == '\n' }

    fun checkedChild(dir: String, name: String): String {
        if (!validChild(name)) throw java.io.IOException(ir.solina.files.core.i18n.tr(R.string.remote_unsafe_listing))
        return join(dir, name)
    }

    /** Reject command delimiters before ever passing a path to a protocol client. */
    fun commandPath(path: String): String {
        if (path.any { it == '\u0000' || it == '\r' || it == '\n' })
            throw java.io.IOException(ir.solina.files.core.i18n.tr(R.string.remote_unsafe_listing))
        return normalize(path)
    }

    fun checkedListing(dir: String, entries: List<RemoteEntry>): List<RemoteEntry> {
        if (NativeRemoteInventory.listing(dir, entries) == true) return entries
        val base = normalize(dir)
        val seen = HashSet<String>()
        var chars = 0L
        if (entries.size > 50_000) throw java.io.IOException(ir.solina.files.core.i18n.tr(R.string.remote_unsafe_listing))
        for (entry in entries) {
            chars += entry.path.length
            if (chars > 4_000_000L || !validChild(entry.name) || entry.path != checkedChild(base, entry.name) ||
                !seen.add(entry.path) || entry.size < 0)
                throw java.io.IOException(ir.solina.files.core.i18n.tr(R.string.remote_unsafe_listing))
        }
        return entries
    }

    fun normalize(path: String): String {
        val parts = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        val stack = ArrayDeque<String>()
        for (p in parts) {
            if (p == "..") { if (stack.isNotEmpty()) stack.removeLast() } else stack.addLast(p)
        }
        return "/" + stack.joinToString("/")
    }

    fun name(path: String): String = normalize(path).substringAfterLast('/')

    fun parent(path: String): String {
        val n = normalize(path)
        if (n == "/") return "/"
        return n.substringBeforeLast('/').ifEmpty { "/" }
    }

    fun join(dir: String, child: String): String {
        val d = normalize(dir)
        return normalize(if (d == "/") "/$child" else "$d/$child")
    }

    fun breadcrumbs(path: String): List<String> {
        val n = normalize(path)
        if (n == "/") return listOf("/")
        val out = ArrayList<String>()
        val sb = StringBuilder()
        out += "/"
        for (seg in n.removePrefix("/").split('/')) {
            sb.append('/').append(seg)
            out += sb.toString()
        }
        return out
    }
}
