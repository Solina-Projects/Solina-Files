package ir.solina.files.core.sync

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.remote.RemoteConnection
import ir.solina.files.core.remote.RemotePaths
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/** An interrupted operation belongs to the exact pair and endpoint, not just its display name. */
internal data class SyncCheckpoint(
    val item: SyncDiffItem,
    val action: SyncAction,
    val token: String = UUID.randomUUID().toString(),
    val phase: Phase = Phase.PREPARE,
) {
    enum class Phase { PREPARE, PARK, PUBLISH, COMMITTED }
    private val parent = item.relativePath.substringBeforeLast('/', "")
    val part = sibling("part")
    val backup = sibling("bak")
    private fun sibling(suffix: String) =
        (if (parent.isEmpty()) "" else "$parent/") + ".solina-sync-$token.$suffix"
    val localTarget get() = action in listOf(SyncAction.DOWNLOAD, SyncAction.DELETE_LOCAL, SyncAction.CREATE_LOCAL_DIR)
    val before get() = if (localTarget) item.local else item.remote
    val source get() = if (localTarget) item.remote else item.local
    val after get() = when (action) {
        SyncAction.DELETE_LOCAL, SyncAction.DELETE_REMOTE -> null
        else -> source
    }
}

/**
 * Private, bounded, versioned checkpoints. The pending record is written before
 * external changes. It is cleared only *after* verified history and cleanup.
 * No credentials or file contents are persisted. A corrupt record fails closed.
 */
class SyncStateStore(directory: File, pair: SyncPair, connection: RemoteConnection?) {
    private val localPath = File(pair.localPath).absoluteFile.path
    private val remotePath = RemotePaths.normalize(pair.remotePath)
    private val stateDirectory = directory
    private val prefix = File(directory, digest(listOf(pair.id)))
    private val identity = digest(listOf(pair.id, pair.localPath, pair.remotePath, pair.connectionId,
        connection?.protocol?.name.orEmpty(), connection?.host.orEmpty(), connection?.port.toString(), connection?.username.orEmpty(),
        connection?.anonymous.toString(), connection?.hostKey.orEmpty()))
    internal val historyFile = File(prefix.path + ".history")
    internal val pendingFile = File(prefix.path + ".pending")

    internal fun requireRoots(local: File, remote: String) {
        val root = local.absoluteFile.path.trimEnd('/')
        val privatePath = stateDirectory.canonicalPath
        if (local.absoluteFile.path != localPath || RemotePaths.normalize(remote) != remotePath ||
            privatePath == root || privatePath.startsWith("$root/"))
            throw IOException(tr(R.string.sync_invalid_path, local.path))
    }

    fun hasPending(): Boolean = pendingFile.exists() && readPending(requireIdentity = false) != null

    fun recoveryDetails(): String? = pending()?.let { record ->
        tr(if (record.localTarget) R.string.sync_side_local else R.string.sync_side_remote,
            listOf(record.item.relativePath, record.part, record.backup).joinToString("\n"))
    }

    internal fun history(): Map<String, SyncEntry> = read(historyFile) { input, owner ->
        // Changing the roots or server starts a new baseline. A pending
        // operation, by contrast, must be recovered using the old settings.
        val count = input.readInt()
        require(count in 0..(2 * SyncPlanner.MAX_ENTRIES))
        val entries = LinkedHashMap<String, SyncEntry>()
        var chars = 0L
        repeat(count) {
            val path = input.readUTF()
            chars += path.length
            require(SyncPlanner.validRelative(path) && chars <= 2L * SyncPlanner.MAX_PATH_CHARS)
            val value = requireNotNull(input.entry())
            require(value.kind != SyncKind.UNSAFE && entries.put(path, value) == null)
        }
        if (owner == identity) entries else emptyMap()
    } ?: emptyMap()

    internal fun saveHistory(entries: Map<String, SyncEntry>) {
        require(entries.size <= 2 * SyncPlanner.MAX_ENTRIES &&
            entries.keys.sumOf { it.length.toLong() } <= 2L * SyncPlanner.MAX_PATH_CHARS)
        save(historyFile) {
            writeInt(entries.size)
            for ((path, value) in entries) {
                require(SyncPlanner.validRelative(path) && value.kind != SyncKind.UNSAFE)
                writeUTF(path); entry(value)
            }
        }
    }

    internal fun pending(): SyncCheckpoint? = readPending(requireIdentity = true)

    private class EndpointChanged : IOException(tr(R.string.sync_recovery_endpoint))

    private fun readPending(requireIdentity: Boolean): SyncCheckpoint? = read(pendingFile) { input, owner ->
        if (!input.readBoolean()) null else {
            if (requireIdentity && owner != identity) throw EndpointChanged()
            val path = input.readUTF()
            require(SyncPlanner.validRelative(path))
            val local = input.entry()
            val remote = input.entry()
            val action = SyncAction.entries[input.readInt()]
            require(action.writes)
            val token = input.readUTF()
            require(UUID.fromString(token).toString() == token)
            val phase = SyncCheckpoint.Phase.entries[input.readInt()]
            SyncCheckpoint(SyncDiffItem(path, local, remote, action), action, token, phase)
        }
    }

    internal fun checkpoint(value: SyncCheckpoint?) = save(pendingFile) {
        writeBoolean(value != null)
        if (value != null) {
            writeUTF(value.item.relativePath)
            entry(value.item.local); entry(value.item.remote)
            writeInt(value.action.ordinal); writeUTF(value.token); writeInt(value.phase.ordinal)
        }
    }

    private fun <T> read(file: File, decode: (DataInputStream, String) -> T): T? {
        if (!file.exists()) return null
        try {
            require(file.isFile && file.length() in 1..MAX_BYTES.toLong())
            return DataInputStream(file.inputStream().buffered()).use { input ->
                require(input.readInt() == MAGIC)
                val result = decode(input, input.readUTF())
                require(input.read() == -1)
                result
            }
        } catch (e: Exception) {
            if (e is EndpointChanged) throw e
            throw IOException(tr(R.string.sync_state_error), e)
        }
    }

    private fun save(file: File, encode: DataOutputStream.() -> Unit) {
        val dir = requireNotNull(file.parentFile)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException(tr(R.string.sync_state_error))
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC); out.writeUTF(identity); out.encode()
        }
        if (bytes.size() > MAX_BYTES || NativeBridge.trySaveQueueRecord(file.path, bytes.toByteArray()) != true)
            throw IOException(tr(R.string.sync_state_error))
    }

    private fun DataOutputStream.entry(value: SyncEntry?) {
        writeBoolean(value != null)
        if (value != null) {
            writeInt(value.kind.ordinal); writeLong(value.size); writeLong(value.modified)
            writeUTF(value.sha256.orEmpty())
        }
    }

    private fun DataInputStream.entry(): SyncEntry? {
        if (!readBoolean()) return null
        val kind = SyncKind.entries[readInt()]
        val size = readLong(); val modified = readLong()
        val sha = readUTF().ifEmpty { null }
        require(size >= 0 && (kind != SyncKind.FILE || (sha != null && sha.matches(Regex("[0-9a-f]{64}")))))
        return SyncEntry(kind, size, modified, sha)
    }

    private companion object {
        const val MAGIC = 0x53594e31
        const val MAX_BYTES = 40 * 1024 * 1024
        fun digest(fields: List<String>): String {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out -> fields.forEach { out.writeUTF(it) } }
            return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}
