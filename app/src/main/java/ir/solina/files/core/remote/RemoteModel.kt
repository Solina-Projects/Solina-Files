package ir.solina.files.core.remote

import androidx.annotation.StringRes
import ir.solina.files.R

import ir.solina.files.core.nativebridge.NativeSettingsRemote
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
    // Op 108 batch (settings_remote_logic mode 6) plans long paths and
    // batches; short single paths stay on the Kotlin code below, which is
    // also the fallback whenever the bridge returns null.
    private fun native(op: Int, s1: String, s2: String = ""): NativeSettingsRemote.PathResult? =
        NativeSettingsRemote.remotePath(op, s1, s2)

    /** A server-provided name is one component, never an absolute or relative path. */
    fun validChild(name: String): Boolean =
        native(5, name)?.let { it.status == 0 && it.value == 1 }
            ?: (name.isNotEmpty() && name.length <= 4096 &&
                name !in listOf(".", "..") && name.none { it == '/' || it == '\\' || it == '\u0000' || it == '\r' || it == '\n' })

    fun checkedChild(dir: String, name: String): String {
        if (!validChild(name)) throw java.io.IOException(ir.solina.files.core.i18n.tr(R.string.remote_unsafe_listing))
        return join(dir, name)
    }

    /** Reject command delimiters before ever passing a path to a protocol client. */
    fun commandPath(path: String): String {
        native(6, path)?.let { result ->
            if (result.status != 0 || result.strings.size != 1)
                throw java.io.IOException(ir.solina.files.core.i18n.tr(R.string.remote_unsafe_listing))
            return result.strings[0]
        }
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

    fun normalize(path: String): String =
        native(0, path)?.strings?.singleOrNull() ?: normalizeKotlin(path)

    private fun normalizeKotlin(path: String): String {
        val parts = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        val stack = ArrayDeque<String>()
        for (p in parts) {
            if (p == "..") { if (stack.isNotEmpty()) stack.removeLast() } else stack.addLast(p)
        }
        return "/" + stack.joinToString("/")
    }

    fun name(path: String): String =
        native(1, path)?.strings?.singleOrNull() ?: normalize(path).substringAfterLast('/')

    fun parent(path: String): String {
        native(2, path)?.strings?.singleOrNull()?.let { return it }
        val n = normalize(path)
        if (n == "/") return "/"
        return n.substringBeforeLast('/').ifEmpty { "/" }
    }

    fun join(dir: String, child: String): String {
        native(3, dir, child)?.strings?.singleOrNull()?.let { return it }
        val d = normalize(dir)
        return normalize(if (d == "/") "/$child" else "$d/$child")
    }

    fun breadcrumbs(path: String): List<String> {
        native(4, path)?.takeIf { it.status == 0 && it.strings.isNotEmpty() }
            ?.let { return it.strings }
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
