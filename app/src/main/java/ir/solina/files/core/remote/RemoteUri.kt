package ir.solina.files.core.remote

import ir.solina.files.core.nativebridge.NativeSettingsRemote

object RemoteUri {
    const val SCHEME = "remote://"

    // Op 108 mode 6 plans long URIs; short ones and any bridge null use the
    // Kotlin logic below unchanged.
    private fun native(op: Int, s1: String, s2: String = "", flags: Int = 0) =
        NativeSettingsRemote.remotePath(op, s1, s2, flags)

    fun isRemote(path: String?): Boolean {
        if (path == null) return false
        native(14, path)?.let { return it.value == 1 }
        return path.startsWith(SCHEME)
    }

    fun of(connectionId: String, path: String = "/"): String {
        native(9, connectionId, path)?.let { result ->
            if (result.status == 0) return result.strings.single()
            require(connectionId.isNotEmpty() && '/' !in connectionId) { "Invalid storage id" }
        }
        require(connectionId.isNotEmpty() && '/' !in connectionId) { "Invalid storage id" }
        return SCHEME + connectionId + RemotePaths.normalize(path)
    }

    fun parse(uri: String): Pair<String, String>? {
        native(8, uri)?.let { result ->
            return if (result.status == 0 && result.strings.size == 2) {
                result.strings[0] to result.strings[1]
            } else {
                null
            }
        }
        if (!isRemote(uri)) return null
        val rest = uri.removePrefix(SCHEME)
        val slash = rest.indexOf('/')
        val id = if (slash < 0) rest else rest.substring(0, slash)
        if (id.isEmpty()) return null
        return id to RemotePaths.normalize(if (slash < 0) "/" else rest.substring(slash))
    }

    fun id(uri: String): String = requireNotNull(parse(uri)) { "Not a remote location: $uri" }.first

    fun path(uri: String): String = requireNotNull(parse(uri)) { "Not a remote location: $uri" }.second

    fun parent(uri: String): String? {
        native(10, uri)?.let { result ->
            return if (result.status == 0) result.strings.singleOrNull() else null
        }
        val (id, path) = parse(uri) ?: return null
        return if (path == "/") null else of(id, RemotePaths.parent(path))
    }

    fun child(uri: String, name: String): String {
        native(11, uri, name)?.let { result ->
            if (result.status == 0) return result.strings.single()
            // Invalid URI: fall through so requireNotNull throws as before.
        }
        val (id, path) = requireNotNull(parse(uri)) { "Not a remote location: $uri" }
        return of(id, RemotePaths.join(path, name))
    }

    fun name(uri: String): String =
        native(12, uri)?.takeIf { it.status == 0 }?.strings?.singleOrNull()
            ?: RemotePaths.name(path(uri))

    fun display(uri: String, storageName: String?): String {
        native(13, uri, storageName ?: "", if (storageName != null) 1 else 0)
            ?.strings?.singleOrNull()?.let { return it }
        val (id, path) = parse(uri) ?: return uri
        return "${storageName ?: id.take(8)}:$path"
    }
}
