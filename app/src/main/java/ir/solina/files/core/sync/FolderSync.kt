package ir.solina.files.core.sync

import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.stagedWrite

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import ir.solina.files.core.remote.RemoteEntry
import ir.solina.files.core.remote.RemoteFileSystem
import ir.solina.files.core.remote.RemotePaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** Direction of a folder sync pair. */
@Serializable
enum class SyncDirection { UPLOAD, DOWNLOAD, TWO_WAY }

/** One saved sync pair: a local folder and a folder on a saved server. */
@Serializable
data class SyncPair(
    val id: String,
    val name: String,
    val localPath: String,
    val connectionId: String,
    val remotePath: String,
    val direction: SyncDirection,
)

enum class SyncAction { UPLOAD, DOWNLOAD, DELETE_LOCAL, DELETE_REMOTE, SKIP }

data class SyncDiffItem(
    val relativePath: String,
    val localSize: Long?,
    val localModified: Long?,
    val remoteSize: Long?,
    val remoteModified: Long?,
    val action: SyncAction,
)

data class SyncRunResult(val copied: Int, val deleted: Int, val failed: List<String>)

/**
 * Batch A2: folder sync between a local folder and a remote folder
 * (SMB/FTP/SFTP/WebDAV), reusing RemoteFileSystem. Files are compared by
 * size and modification time; one-way modes mirror the source (extra
 * files on the target side are deleted), two-way mode copies the newer
 * side. Nothing is applied without a preview: [plan] first, [apply] after
 * the user confirms the diff.
 */
object FolderSyncEngine {

    private const val TIME_TOLERANCE_MS = 2_000L

    suspend fun plan(localRoot: File, fs: RemoteFileSystem, remoteRoot: String, direction: SyncDirection): List<SyncDiffItem> =
        withContext(Dispatchers.IO) {
            val local = snapshotLocal(localRoot)
            val remote = snapshotRemote(fs, remoteRoot)
            val out = ArrayList<SyncDiffItem>()
            val keys = (local.keys + remote.keys).sorted()
            for (rel in keys) {
                val l = local[rel]
                val r = remote[rel]
                val action = decide(l, r, direction)
                if (action != SyncAction.SKIP) {
                    out += SyncDiffItem(rel, l?.first, l?.second, r?.size, r?.modified?.let(::normalizeTime), action)
                }
            }
            out
        }

    private fun decide(local: Pair<Long, Long>?, remote: RemoteEntry?, direction: SyncDirection): SyncAction {
        if (local == null && remote == null) return SyncAction.SKIP
        if (remote == null) {
            // Only local has it.
            return when (direction) {
                SyncDirection.UPLOAD, SyncDirection.TWO_WAY -> SyncAction.UPLOAD
                SyncDirection.DOWNLOAD -> SyncAction.DELETE_LOCAL
            }
        }
        if (local == null) {
            // Only remote has it.
            return when (direction) {
                SyncDirection.DOWNLOAD, SyncDirection.TWO_WAY -> SyncAction.DOWNLOAD
                SyncDirection.UPLOAD -> SyncAction.DELETE_REMOTE
            }
        }
        val remoteTime = normalizeTime(remote.modified)
        val same = local.first == remote.size && kotlin.math.abs(local.second - remoteTime) <= TIME_TOLERANCE_MS
        if (same) return SyncAction.SKIP
        return when (direction) {
            SyncDirection.UPLOAD -> SyncAction.UPLOAD
            SyncDirection.DOWNLOAD -> SyncAction.DOWNLOAD
            SyncDirection.TWO_WAY -> if (local.second >= remoteTime) SyncAction.UPLOAD else SyncAction.DOWNLOAD
        }
    }

    /** Some servers report seconds, others milliseconds; normalize to ms. */
    private fun normalizeTime(value: Long): Long = if (value < 1_000_000_000_000L) value * 1_000L else value

    private fun snapshotLocal(root: File): Map<String, Pair<Long, Long>> {
        val out = LinkedHashMap<String, Pair<Long, Long>>()
        if (!root.isDirectory) return out
        root.walkTopDown().forEach { f ->
            if (f.isFile) {
                val rel = runCatching { f.relativeTo(root).path.replace(File.separatorChar, '/') }.getOrNull() ?: return@forEach
                out[rel] = f.length() to f.lastModified()
            }
        }
        return out
    }

    private fun snapshotRemote(fs: RemoteFileSystem, root: String): Map<String, RemoteEntry> {
        val out = LinkedHashMap<String, RemoteEntry>()
        fun walk(dir: String) {
            val entries = runCatching { fs.list(dir) }.getOrDefault(emptyList())
            for (e in entries) {
                if (e.isDirectory) {
                    walk(e.path)
                } else {
                    val rel = RemotePaths.normalize(e.path).removePrefix(RemotePaths.normalize(root).trimEnd('/') + "/")
                    if (rel.isNotEmpty() && !rel.startsWith("/")) out[rel] = e
                }
            }
        }
        walk(RemotePaths.normalize(root))
        return out
    }

    suspend fun apply(
        localRoot: File,
        fs: RemoteFileSystem,
        remoteRoot: String,
        items: List<SyncDiffItem>,
        onProgress: (done: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
    ): SyncRunResult = withContext(Dispatchers.IO) {
        var copied = 0
        var deleted = 0
        val failed = ArrayList<String>()
        val base = RemotePaths.normalize(remoteRoot)
        items.forEachIndexed { index, item ->
            onProgress(index, items.size, item.relativePath)
            val ok = runCatching {
                when (item.action) {
                    SyncAction.UPLOAD -> {
                        val local = File(localRoot, item.relativePath)
                        val remote = RemotePaths.join(base, item.relativePath)
                        mkdirParents(fs, RemotePaths.parent(remote))
                        local.inputStream().use { input -> fs.upload(input, remote) }
                        copied++
                    }
                    SyncAction.DOWNLOAD -> {
                        val local = File(localRoot, item.relativePath)
                        val remote = RemotePaths.join(base, item.relativePath)
                        local.parentFile?.mkdirs()
                        LocalFileAccess.stagedWrite(local) { out -> fs.download(remote, out) }
                        item.remoteModified?.let { local.setLastModified(it) }
                        copied++
                    }
                    SyncAction.DELETE_LOCAL -> {
                        if (File(localRoot, item.relativePath).delete()) deleted++
                    }
                    SyncAction.DELETE_REMOTE -> {
                        fs.delete(RemotePaths.join(base, item.relativePath), recursive = false)
                        deleted++
                    }
                    SyncAction.SKIP -> Unit
                }
            }.isSuccess
            if (!ok) failed += item.relativePath
        }
        onProgress(items.size, items.size, "")
        SyncRunResult(copied, deleted, failed)
    }

    private fun mkdirParents(fs: RemoteFileSystem, dir: String) {
        if (dir == "/") return
        val parts = RemotePaths.normalize(dir).removePrefix("/").split('/')
        var current = ""
        for (part in parts) {
            current += "/$part"
            runCatching { fs.mkdir(current) }
        }
    }
}

private val Context.syncStore: DataStore<Preferences> by preferencesDataStore(name = "solina_sync_pairs")

class FolderSyncRepository(private val context: Context) {

    private val key = stringPreferencesKey("pairs")
    private val json = Json { ignoreUnknownKeys = true }

    val pairs: Flow<List<SyncPair>> = context.syncStore.data.map { decode(it[key]) }

    suspend fun save(pair: SyncPair): List<SyncPair> {
        var result = emptyList<SyncPair>()
        context.syncStore.edit { prefs ->
            val p = if (pair.id.isBlank()) pair.copy(id = UUID.randomUUID().toString()) else pair
            val list = decode(prefs[key]).toMutableList()
            val index = list.indexOfFirst { it.id == p.id }
            if (index < 0) list += p else list[index] = p
            result = list
            prefs[key] = json.encodeToString(list)
        }
        return result
    }

    suspend fun remove(id: String) {
        context.syncStore.edit { prefs ->
            val list = decode(prefs[key]).filterNot { it.id == id }
            prefs[key] = json.encodeToString(list)
        }
    }

    private fun decode(raw: String?): List<SyncPair> =
        if (raw.isNullOrBlank()) emptyList() else runCatching { json.decodeFromString<List<SyncPair>>(raw) }.getOrDefault(emptyList())
}
