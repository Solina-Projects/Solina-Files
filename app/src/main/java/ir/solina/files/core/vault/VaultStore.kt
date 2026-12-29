package ir.solina.files.core.vault

import ir.solina.files.R
import ir.solina.files.BuildConfig
import ir.solina.files.core.crypto.FileCipher
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.remote.RemotePaths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class VaultStore(
    val dir: File,
    private val kdf: Kdf = Kdf(),
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val chunkLog2: Int = VaultCipher.DEFAULT_CHUNK_LOG2,
) {

    data class Kdf(val memoryKib: Int = 64 * 1024, val passes: Int = 3, val lanes: Int = 1)

    enum class State { NONE, LOCKED, UNLOCKED }

    data class Summary(val files: Int, val folders: Int, val bytes: Long)

    private class Session(val key: ByteArray)

    private class Opened(val path: String, val stamp: Long, val length: Long)

    private val keyFile = File(dir, "vault.json")
    private val indexFile = File(dir, "index.bin")
    private val backupIndex = File(dir, "index.bin.bak")
    private val blobDir = File(dir, "blobs")
    private val json = Json { ignoreUnknownKeys = true }
    private val entries = TreeMap<String, VaultEntry>()
    private val lockListeners = CopyOnWriteArrayList<() -> Unit>()
    private val opened = ConcurrentHashMap<String, Opened>()
    // Digest of the authenticated/written primary. Null after loading a
    // backup: the next commit must preserve that backup, not rotate damage.
    private var primaryHash: ByteArray? = null
    private val inFlightBlobs = HashSet<String>()

    @Volatile
    private var session: Session? = null

    private val _state = MutableStateFlow(if (keyFile.isFile) State.LOCKED else State.NONE)
    val state: StateFlow<State> = _state.asStateFlow()

    val exists: Boolean get() = keyFile.isFile

    val isUnlocked: Boolean get() = session != null

    val hasBiometric: Boolean get() = biometricWrap() != null

    fun onLock(listener: () -> Unit) {
        lockListeners += listener
    }

    fun create(password: CharArray) {
        require(password.isNotEmpty())
        fun requireEmpty() {
            if (session != null || listOf(keyFile,indexFile,backupIndex).any { it.exists() || FsUtil.isSymlink(it) } ||
                FsUtil.isSymlink(dir) || FsUtil.isSymlink(blobDir) ||
                blobDir.exists() && (!blobDir.isDirectory || blobDir.list()?.isNotEmpty() != false))
                throw IOException(tr(R.string.vault_err_exists))
        }
        synchronized(this) { requireEmpty() }
        val dataKey = ByteArray(KEY_SIZE).also(random::nextBytes)
        val salt = ByteArray(SALT_SIZE).also(random::nextBytes)
        var installed = false
        try {
            val wrapped = wrap(dataKey, password, salt, kdf)
            synchronized(this) {
                requireEmpty()
                if ((!dir.isDirectory && !dir.mkdirs()) || (!blobDir.isDirectory && !blobDir.mkdirs()))
                    throw VaultDamagedException()
                writeKeyFile(VaultKeyFile(memoryKib = kdf.memoryKib, passes = kdf.passes, lanes = kdf.lanes, salt = Hex.encode(salt), password = Hex.encode(wrapped)))
                entries.clear()
                session = Session(dataKey)
                primaryHash = null
                try {
                    saveIndex()
                    _state.value = State.UNLOCKED
                    installed = true
                } catch (e: Throwable) {
                    session = null
                    _state.value = State.LOCKED
                    throw e
                }
            }
        } finally {
            if (!installed) dataKey.fill(0)
        }
    }

    fun unlock(password: CharArray) {
        val file = readKeyFile() ?: throw IOException(tr(R.string.vault_err_missing))
        val dataKey = unwrap(file, password) ?: throw WrongVaultPasswordException()
        open(dataKey)
    }

    fun unlock(dataKey: ByteArray) {
        open(dataKey.copyOf())
    }

    fun checkPassword(password: CharArray): Boolean {
        val file = readKeyFile() ?: return false
        val key = unwrap(file, password) ?: return false
        key.fill(0)
        return true
    }

    fun trackOpened(local: File, path: String) {
        opened[local.path] = Opened(norm(path), local.lastModified(), local.length())
    }

    fun saveOpened(): List<String> {
        val saved = ArrayList<String>()
        val snapshot = opened.entries.toList()
        // Native change detection (op 107) only for larger opened sets;
        // the write-back itself and its error handling stay here.
        val changed = if (snapshot.size >= NativeVaultLogic.MIN_NATIVE_OPENED) {
            val stats = snapshot.map { (local, o) ->
                val f = File(local)
                longArrayOf(o.stamp, o.length, f.lastModified(), f.length()) to f.isFile
            }
            NativeVaultLogic.opened(stats.map { it.first }, stats.map { it.second })
                ?.mapTo(HashSet()) { snapshot[it].key }
        } else null
        for ((local, o) in snapshot) {
            if (changed != null && local !in changed) continue
            val file = File(local)
            if (!file.isFile || (file.lastModified() == o.stamp && file.length() == o.length)) continue
            runCatching {
                file.inputStream().use { write(o.path, it) }
                trackOpened(file, o.path)
                saved += o.path
            }
        }
        return saved
    }

    fun lock() {
        if (session == null) return
        runCatching { saveOpened() }
        opened.clear()
        val s: Session
        synchronized(this) {
            s = session ?: return
            session = null
            primaryHash = null
            entries.clear()
            _state.value = if (exists) State.LOCKED else State.NONE
        }
        s.key.fill(0)
        lockListeners.forEach { runCatching { it() } }
    }

    fun changePassword(old: CharArray, new: CharArray) {
        require(new.isNotEmpty())
        val file = readKeyFile() ?: throw IOException(tr(R.string.vault_err_missing))
        val dataKey = unwrap(file, old) ?: throw WrongVaultPasswordException()
        try {
            val salt = ByteArray(SALT_SIZE).also(random::nextBytes)
            val wrapped = wrap(dataKey, new, salt, kdf)
            synchronized(this) {
                val now = readKeyFile() ?: throw IOException(tr(R.string.vault_err_missing))
                writeKeyFile(now.copy(memoryKib = kdf.memoryKib, passes = kdf.passes, lanes = kdf.lanes, salt = Hex.encode(salt), password = Hex.encode(wrapped)))
            }
        } finally {
            dataKey.fill(0)
        }
    }

    fun dataKey(): ByteArray = current().key.copyOf()

    fun biometricWrap(): Pair<ByteArray, ByteArray>? {
        val f = readKeyFile() ?: return null
        val iv = f.biometricIv ?: return null
        val key = f.biometricKey ?: return null
        return Hex.decode(iv) to Hex.decode(key)
    }

    @Synchronized
    fun setBiometric(iv: ByteArray, wrapped: ByteArray) {
        current()
        val f = readKeyFile() ?: throw IOException(tr(R.string.vault_err_missing))
        writeKeyFile(f.copy(biometricIv = Hex.encode(iv), biometricKey = Hex.encode(wrapped)))
    }

    @Synchronized
    fun clearBiometric() {
        val f = readKeyFile() ?: return
        if (f.biometricKey != null || f.biometricIv != null) writeKeyFile(f.copy(biometricIv = null, biometricKey = null))
    }

    fun destroy() {
        lock()
        synchronized(this) {
            FsUtil.deleteRecursively(dir)
            entries.clear()
            _state.value = State.NONE
        }
    }

    @Synchronized
    fun summary(): Summary {
        current()
        if (entries.size >= NativeVaultLogic.MIN_NATIVE_ROWS) {
            val rows = entries.values.toList()
            NativeVaultLogic.summary(rows, null)?.takeIf { it.status == 0 }?.let {
                return Summary(it.files, it.folders, it.bytes)
            }
        }
        var files = 0
        var folders = 0
        var bytes = 0L
        for (e in entries.values) {
            if (e.dir) folders++ else {
                files++
                bytes += e.size
            }
        }
        return Summary(files, folders, bytes)
    }

    @Synchronized
    fun list(path: String): List<VaultEntry> {
        current()
        val p = norm(path)
        if (entries.size >= NativeVaultLogic.MIN_NATIVE_ROWS) {
            val rows = entries.values.toList()
            NativeVaultLogic.list(rows, path)?.let { plan ->
                if (plan.status == 1) throw notFound(p)
                if (plan.status == 0) return plan.indices.map { rows[it] }
            }
        }
        if (p != "/" && entries[p]?.dir != true) throw notFound(p)
        return children(p)
    }

    @Synchronized
    fun stat(path: String): VaultEntry? {
        current()
        val p = norm(path)
        if (entries.size >= NativeVaultLogic.MIN_NATIVE_ROWS) {
            val rows = entries.values.toList()
            NativeVaultLogic.stat(rows, path)?.let { plan ->
                when (plan.status) {
                    0 -> return rows[plan.indices.single()]
                    1 -> return VaultEntry("/", dir = true)
                    2 -> return null
                }
            }
        }
        return if (p == "/") VaultEntry("/", dir = true) else entries[p]
    }

    @Synchronized
    fun tree(path: String): List<VaultEntry> {
        current()
        val p = norm(path)
        if (entries.size >= NativeVaultLogic.MIN_NATIVE_ROWS) {
            val rows = entries.values.toList()
            NativeVaultLogic.tree(rows, path)?.let { plan ->
                if (plan.status == 1) throw notFound(p)
                if (plan.status == 0) return plan.indices.map { rows[it] }
            }
        }
        if (p == "/") return entries.values.toList()
        val entry = entries[p] ?: throw notFound(p)
        return listOf(entry) + descendants(p)
    }

    fun openInput(path: String): InputStream {
        val p = norm(path)
        val (s, entry) = synchronized(this) { current() to (entries[p] ?: throw notFound(p)) }
        val blob = entry.blob
        if (entry.dir || blob == null) throw IOException(tr(R.string.vault_err_is_folder, RemotePaths.name(p)))
        val key = s.key.copyOf()
        val raw = try {
            File(blobDir, blob).inputStream()
        } catch (e: FileNotFoundException) {
            key.fill(0)
            throw VaultDamagedException()
        }
        val stream = try {
            VaultCipher.DecryptingStream(raw, { key }, Hex.decode(blob), { session === s })
        } catch (e: Throwable) {
            key.fill(0)
            raw.close()
            throw e
        }
        return object : FilterInputStream(stream) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    key.fill(0)
                }
            }
        }
    }

    fun read(path: String, into: OutputStream, onBytes: (Long) -> Unit = {}): Long {
        val p = norm(path)
        val (s, blob, key) = synchronized(this) {
            val current = current()
            val entry = entries[p] ?: throw notFound(p)
            val blob = entry.blob
            if (entry.dir || blob == null) throw IOException(tr(R.string.vault_err_is_folder, RemotePaths.name(p)))
            Triple(current, blob, current.key.copyOf())
        }
        try {
            val raw = try { File(blobDir, blob).inputStream() }
                catch (_: FileNotFoundException) { throw VaultDamagedException() }
            return raw.use {
                VaultCipher.decrypt(it, into, key, Hex.decode(blob), { session === s }, onBytes)
            }
        } finally { key.fill(0) }
    }

    fun write(path: String, input: InputStream, origin: String? = null, modified: Long? = null, onBytes: (Long) -> Unit = {}) {
        val p = norm(path)
        if (p == "/") throw IOException(tr(R.string.vault_err_is_folder, "/"))
        val id = ByteArray(VaultCipher.ID_SIZE).also(random::nextBytes)
        val blob = Hex.encode(id)
        val part = File(blobDir, "$blob.part")
        val target = File(blobDir, blob)
        val (s,key) = synchronized(this) {
            val s = current()
            checkParent(p)
            if (entries[p]?.dir == true) throw IOException(tr(R.string.vault_err_is_folder, RemotePaths.name(p)))
            if (target.exists() || part.exists() || FsUtil.isSymlink(target) || FsUtil.isSymlink(part) ||
                !inFlightBlobs.add(blob)) throw IOException(tr(R.string.vault_err_write, RemotePaths.name(p)))
            s to s.key.copyOf()
        }
        var ownedPart = false
        var published = false
        var committed = false
        try {
            if (!blobDir.isDirectory && !blobDir.mkdirs() || FsUtil.isSymlink(blobDir)) throw VaultDamagedException()
            if (!part.createNewFile()) throw IOException(tr(R.string.vault_err_write, RemotePaths.name(p)))
            ownedPart = true
            val size = FileOutputStream(part).use { fos ->
                val out = fos.buffered(64 * 1024)
                val n = VaultCipher.encrypt(input, out, key, id, random, chunkLog2, alive = { session === s }, onBytes = onBytes)
                out.flush()
                fos.fd.sync()
                n
            }
            if (target.exists() || FsUtil.isSymlink(target)) throw IOException(tr(R.string.vault_err_write, RemotePaths.name(p)))
            if (BuildConfig.NATIVE_TOOLING && NativeBridge.supportsVaultCommit()) {
                val result = NativeBridge.runVaultBlobPublish(blobDir.absolutePath,blob)
                if (result == 0 || result == 2) { published = true; ownedPart = false }
                if (result != 0) throw IOException(tr(R.string.vault_err_write, RemotePaths.name(p)))
            } else {
                val native = NativeBridge.tryPublishNewFile(part.absolutePath,target.absolutePath)
                if (!(native ?: part.renameTo(target))) throw IOException(tr(R.string.vault_err_write, RemotePaths.name(p)))
                published = true
                ownedPart = false
            }
            synchronized(this) {
                if (session !== s) throw VaultLockedException()
                // Commit-time validation/merge planned in Rust (op 107) for
                // larger vaults; identical checks and field rules, with the
                // original code below as fallback.
                val now = clock()
                val rows = if (entries.size >= NativeVaultLogic.MIN_NATIVE_ROWS)
                    entries.values.toList() else null
                val plan = rows?.let { NativeVaultLogic.write(it, p, origin, now, modified) }
                    ?.takeIf { it.path == p }
                val old: VaultEntry?
                val added: Long
                val modifiedAt: Long
                val originAt: String?
                if (plan != null && rows != null) {
                    when (plan.status) {
                        1 -> throw IOException(tr(R.string.vault_err_is_folder, RemotePaths.name(p)))
                        2 -> throw IOException(tr(R.string.vault_err_no_folder, RemotePaths.name(RemotePaths.parent(p))))
                        0 -> Unit
                        else -> throw VaultDamagedException()
                    }
                    old = if (plan.oldIndex >= 0) rows[plan.oldIndex] else null
                    if (old != null && old.path != p) throw VaultDamagedException()
                    added = plan.added; modifiedAt = plan.modified; originAt = plan.origin
                } else {
                    checkParent(p)
                    old = entries[p]
                    if (old?.dir == true) throw IOException(tr(R.string.vault_err_is_folder, RemotePaths.name(p)))
                    added = old?.added ?: now
                    modifiedAt = modified ?: now
                    originAt = origin ?: old?.origin
                }
                entries[p] = VaultEntry(p, dir = false, blob = blob, size = size, modified = modifiedAt, added = added, origin = originAt)
                try {
                    saveIndex()
                    committed = true
                } catch (e: Throwable) {
                    if (old != null) entries[p] = old else entries.remove(p)
                    throw e
                }
            }
            // Older blobs may still be referenced by index.bin.bak. Only
            // garbage-collect after authenticating both generations on unlock.
        } finally {
            key.fill(0)
            if (ownedPart) part.delete()
            if (published && !committed) target.delete()
            synchronized(this) { inFlightBlobs.remove(blob) }
        }
    }

    @Synchronized
    fun mkdir(path: String, origin: String? = null) {
        current()
        val p = norm(path)
        val plan = if (entries.size >= NativeVaultLogic.MIN_NATIVE_ROWS)
            NativeVaultLogic.mkdir(entries.values.toList(), path)?.takeIf { it.path == p }
        else null
        if (plan != null) {
            when (plan.status) {
                0 -> Unit
                1 -> throw IOException(tr(R.string.common_already_exists, RemotePaths.name(p).ifEmpty { "/" }))
                2 -> throw IOException(tr(R.string.vault_err_no_folder, RemotePaths.name(RemotePaths.parent(p))))
                else -> throw VaultDamagedException()
            }
        } else {
            if (p == "/") throw IOException(tr(R.string.common_already_exists, "/"))
            checkParent(p)
            if (entries.containsKey(p)) throw IOException(tr(R.string.common_already_exists, RemotePaths.name(p)))
        }
        val now = clock()
        entries[p] = VaultEntry(p, dir = true, modified = now, added = now, origin = origin)
        try {
            saveIndex()
        } catch (e: Throwable) {
            entries.remove(p)
            throw e
        }
    }

    fun delete(path: String, recursive: Boolean) {
        synchronized(this) {
            current()
            val p = norm(path)
            val rows = if (entries.size >= NativeVaultLogic.MIN_NATIVE_ROWS)
                entries.values.toList() else null
            val plan = rows?.let { NativeVaultLogic.delete(it, path, recursive) }
                ?.takeIf { it.path == p }
            val all: List<VaultEntry>
            if (plan != null && rows != null) {
                when (plan.status) {
                    0 -> Unit
                    1 -> throw IOException(tr(R.string.vault_err_root))
                    2 -> throw notFound(p)
                    3 -> throw IOException(tr(R.string.vault_err_not_empty, RemotePaths.name(p)))
                    else -> throw VaultDamagedException()
                }
                all = plan.indices.map { rows[it] }
                if (all.firstOrNull()?.path != p) throw VaultDamagedException()
            } else {
                if (p == "/") throw IOException(tr(R.string.vault_err_root))
                val entry = entries[p] ?: throw notFound(p)
                val inside = descendants(p)
                if (entry.dir && inside.isNotEmpty() && !recursive) throw IOException(tr(R.string.vault_err_not_empty, RemotePaths.name(p)))
                all = listOf(entry) + inside
            }
            all.forEach { entries.remove(it.path) }
            try {
                saveIndex()
            } catch (e: Throwable) {
                all.forEach { entries[it.path] = it }
                throw e
            }
        }
        // The previous index may reference removed blobs until a later
        // successful rotation and unlock. Do not delete them here.
    }

    @Synchronized
    fun rename(from: String, to: String) {
        current()
        val a = norm(from)
        val b = norm(to)
        val rows = if (entries.size >= NativeVaultLogic.MIN_NATIVE_ROWS)
            entries.values.toList() else null
        val plan = rows?.let { NativeVaultLogic.rename(it, from, to) }
            ?.takeIf { it.from == a && it.to == b }
        val moved: List<VaultEntry>
        val newPaths: List<String>
        if (plan != null && rows != null) {
            when (plan.status) {
                0 -> Unit
                1 -> throw IOException(tr(R.string.vault_err_root))
                2 -> return
                3 -> throw notFound(a)
                4 -> throw IOException(tr(R.string.common_already_exists, RemotePaths.name(b)))
                5 -> throw IOException(tr(R.string.vault_err_into_itself, RemotePaths.name(a)))
                6 -> throw IOException(tr(R.string.vault_err_no_folder, RemotePaths.name(RemotePaths.parent(b))))
                else -> throw VaultDamagedException()
            }
            moved = plan.moved.map { rows[it.first] }
            newPaths = plan.moved.map { it.second }
            if (moved.firstOrNull()?.path != a || newPaths.firstOrNull() != b)
                throw VaultDamagedException()
        } else {
            if (a == "/" || b == "/") throw IOException(tr(R.string.vault_err_root))
            if (a == b) return
            val entry = entries[a] ?: throw notFound(a)
            if (entries.containsKey(b)) throw IOException(tr(R.string.common_already_exists, RemotePaths.name(b)))
            if (entry.dir && b.startsWith("$a/")) throw IOException(tr(R.string.vault_err_into_itself, RemotePaths.name(a)))
            checkParent(b)
            moved = listOf(entry) + descendants(a)
            newPaths = moved.map { b + it.path.substring(a.length) }
        }
        moved.forEach { entries.remove(it.path) }
        moved.forEachIndexed { i, e -> entries[newPaths[i]] = e.copy(path = newPaths[i]) }
        try {
            saveIndex()
        } catch (e: Throwable) {
            newPaths.forEach { entries.remove(it) }
            moved.forEach { entries[it.path] = it }
            throw e
        }
    }

    /** Long paths normalise in Rust (op 107); short ones stay in Kotlin. */
    private fun norm(path: String): String =
        if (path.length >= NativeVaultLogic.MIN_NATIVE_PATH)
            NativeVaultLogic.normalize(path)?.path ?: RemotePaths.normalize(path)
        else RemotePaths.normalize(path)

    /** Entry snapshot for native planning in VaultTransfers. */
    @Synchronized
    internal fun snapshotEntries(): List<VaultEntry> {
        current()
        return entries.values.toList()
    }

    private fun current(): Session = session ?: throw VaultLockedException()

    private fun notFound(path: String) = FileNotFoundException(tr(R.string.vault_err_not_found, RemotePaths.name(path).ifEmpty { "/" }))

    private fun checkParent(p: String) {
        val parent = RemotePaths.parent(p)
        if (parent != "/" && entries[parent]?.dir != true) throw IOException(tr(R.string.vault_err_no_folder, RemotePaths.name(parent)))
    }

    private fun children(p: String): List<VaultEntry> {
        val prefix = if (p == "/") "/" else "$p/"
        return entries.subMap(prefix, prefix + '\uFFFF').values.filter { it.path.indexOf('/', prefix.length) < 0 && it.path.length > prefix.length }
    }

    private fun descendants(p: String): List<VaultEntry> {
        val prefix = "$p/"
        return entries.subMap(prefix, prefix + '\uFFFF').values.toList()
    }

    private fun derive(password: CharArray, salt: ByteArray, k: Kdf): ByteArray {
        val bytes = FileCipher.passwordBytes(password)
        try {
            return NativeBridge.deriveKey(bytes, salt, k.memoryKib, k.passes, k.lanes) ?: throw IOException(tr(R.string.vault_err_unavailable))
        } finally {
            bytes.fill(0)
        }
    }

    private fun wrap(dataKey: ByteArray, password: CharArray, salt: ByteArray, k: Kdf): ByteArray {
        val wrapping = derive(password, salt, k)
        try {
            return VaultCipher.seal(wrapping, dataKey, KEY_AAD, random)
        } finally {
            wrapping.fill(0)
        }
    }

    private fun unwrap(file: VaultKeyFile, password: CharArray): ByteArray? {
        val sane = file.memoryKib in 8 * file.lanes..FileCipher.MAX_MEMORY_KIB && file.passes in 1..FileCipher.MAX_PASSES && file.lanes in 1..FileCipher.MAX_LANES
        if (!sane) throw VaultDamagedException()
        val wrapping = derive(password, Hex.decode(file.salt), Kdf(file.memoryKib, file.passes, file.lanes))
        try {
            return VaultCipher.open(wrapping, Hex.decode(file.password), KEY_AAD)
        } finally {
            wrapping.fill(0)
        }
    }

    private data class IndexGeneration(val rows: List<VaultEntry>, val digest: ByteArray)
    private data class LoadedIndex(val rows: List<VaultEntry>, val primaryHash: ByteArray?, val garbageKeep: Set<String>?)

    private fun open(dataKey: ByteArray) {
        synchronized(this) {
            val loaded = try { loadIndex(dataKey) } catch (e: Throwable) {
                dataKey.fill(0)
                throw e
            }
            session?.key?.fill(0)
            entries.clear()
            loaded.rows.forEach { entries[it.path] = it }
            primaryHash = loaded.primaryHash
            session = Session(dataKey)
            _state.value = State.UNLOCKED
            // Both index generations must be authenticated and complete (or
            // the backup absent). Never collect after backup-only recovery.
            loaded.garbageKeep?.let { keep -> runCatching { collectGarbage(keep) } }
        }
    }

    /** Validate referenced blob identity/header/length before exposing any
     * recovered index. Full content authentication stays in the read engine. */
    private fun blobAvailable(entry: VaultEntry): Boolean {
        val name = entry.blob ?: return entry.dir
        if (!Hex.isBlobName(name) || !blobDir.isDirectory || FsUtil.isSymlink(blobDir)) return false
        val file = File(blobDir,name)
        if (!file.isFile || FsUtil.isSymlink(file)) return false
        return runCatching {
            val header = ByteArray(VaultCipher.HEADER_SIZE)
            java.io.DataInputStream(file.inputStream()).use { it.readFully(header) }
            // Header/length arithmetic in Rust (op 107); filesystem checks
            // above and the fallback math below stay in Kotlin.
            NativeVaultLogic.blob(name, entry.size, header, file.length())
                ?.let { return@runCatching it.ok }
            val chunkLog = header[9].toInt() and 255
            if (!header.copyOfRange(0,8).contentEquals("STRAVLT1".toByteArray(Charsets.US_ASCII)) ||
                header[8] != 1.toByte() || chunkLog !in 12..24 ||
                !header.copyOfRange(16,32).contentEquals(Hex.decode(name))) return false
            val chunk = 1L shl chunkLog
            val chunks = if (entry.size == 0L) 1L else (entry.size - 1) / chunk + 1
            if (entry.size > Long.MAX_VALUE - VaultCipher.HEADER_SIZE ||
                chunks > 0x1_0000_0000L ||
                chunks > (Long.MAX_VALUE - VaultCipher.HEADER_SIZE - entry.size) / VaultCipher.TAG_SIZE) return false
            file.length() == VaultCipher.HEADER_SIZE + entry.size + chunks * VaultCipher.TAG_SIZE
        }.getOrDefault(false)
    }

    private fun generation(file: File, key: ByteArray): IndexGeneration? = runCatching {
        val bytes = VaultIndexPublication.read(file,VaultIndexPublication.INDEX_LIMIT)
        if (bytes.size < INDEX_HEADER.size || !INDEX_HEADER.indices.all { bytes[it] == INDEX_HEADER[it] }) return null
        val plain = VaultCipher.open(key,bytes.copyOfRange(INDEX_HEADER.size,bytes.size),INDEX_HEADER) ?: return null
        val rows = try {
            NativeVaultIndex.decode(plain) ?: run {
                val parsed = json.decodeFromString<VaultIndexFile>(String(plain,Charsets.UTF_8))
                if (parsed.version != 1) throw VaultDamagedException()
                NativeVaultIndex.validate(parsed.entries)
                parsed.entries
            }
        } finally { plain.fill(0) }
        if (!rows.all(::blobAvailable)) return null
        IndexGeneration(rows,VaultIndexPublication.digest(bytes))
    }.getOrNull()

    private fun loadIndex(key: ByteArray): LoadedIndex {
        val primary = generation(indexFile,key)
        val backup = generation(backupIndex,key)
        val backupPresent = backupIndex.exists() || FsUtil.isSymlink(backupIndex)
        val totalRows = (primary?.rows?.size ?: 0) + (backup?.rows?.size ?: 0)
        if (totalRows >= NativeVaultLogic.MIN_NATIVE_ROWS) {
            NativeVaultLogic.load(
                primary?.rows.orEmpty(), backup?.rows.orEmpty(),
                primary != null, backup != null, backupPresent,
            )?.let { plan ->
                when {
                    plan.status == 0 && primary != null ->
                        return LoadedIndex(primary.rows, primary.digest, plan.keep)
                    plan.status == 1 && primary != null ->
                        return LoadedIndex(primary.rows, primary.digest, null)
                    plan.status == 2 && backup != null ->
                        return LoadedIndex(backup.rows, null, null)
                    plan.status == 3 && primary == null && backup == null ->
                        throw VaultDamagedException()
                }
            }
        }
        if (primary != null) {
            val keep = if (backup != null || !backupIndex.exists() && !FsUtil.isSymlink(backupIndex))
                (primary.rows + backup?.rows.orEmpty()).mapNotNullTo(HashSet()) { it.blob } else null
            return LoadedIndex(primary.rows,primary.digest,keep)
        }
        if (backup != null) return LoadedIndex(backup.rows,null,null)
        throw VaultDamagedException()
    }

    private fun saveIndex() {
        val s = current()
        val rows = entries.values.toList()
        val plain = NativeVaultIndex.encode(rows) ?: json.encodeToString(VaultIndexFile(entries = rows)).toByteArray(Charsets.UTF_8)
        val sealed = try {
            if (plain.size > NativeVaultIndex.MAX_BYTES) throw VaultDamagedException()
            VaultCipher.seal(s.key,plain,INDEX_HEADER,random)
        } finally { plain.fill(0) }
        val data = INDEX_HEADER + sealed
        val digest = VaultIndexPublication.digest(data)
        VaultIndexPublication.commit(dir,data,previous = primaryHash)
        // No fallible IO after the commit: callers must not roll back a
        // published index or remove the newly referenced blob.
        primaryHash = digest
    }

    private fun collectGarbage(keep: Set<String>) {
        if (!blobDir.isDirectory || FsUtil.isSymlink(blobDir)) return
        val files = blobDir.listFiles()?.toList().orEmpty()
        if (files.size >= NativeVaultLogic.MIN_NATIVE_NAMES) {
            // Deletable-name decision in Rust (op 107) against the keep set
            // expressed as synthetic rows; isFile/symlink rechecked here.
            val keepRows = keep.map { VaultEntry("/$it", blob = it) }
            NativeVaultLogic.garbage(keepRows, files.map { it.name }, inFlightBlobs)
                ?.let { deletable ->
                    deletable.forEach { i ->
                        val f = files[i]
                        if (f.isFile && !FsUtil.isSymlink(f)) f.delete()
                    }
                    return
                }
        }
        files.forEach { f ->
            val name = f.name
            if (Hex.isBlobName(name) && name !in keep && name !in inFlightBlobs &&
                f.isFile && !FsUtil.isSymlink(f)) f.delete()
        }
    }

    private fun readKeyFile(): VaultKeyFile? =
        if (!keyFile.exists() && !FsUtil.isSymlink(keyFile)) null else runCatching {
            val bytes = VaultIndexPublication.read(keyFile,VaultIndexPublication.KEY_LIMIT)
            val parsed = json.decodeFromString<VaultKeyFile>(String(bytes,Charsets.UTF_8))
            if (parsed.version != 1) throw VaultDamagedException()
            parsed
        }.getOrElse { throw VaultDamagedException() }

    private fun writeKeyFile(file: VaultKeyFile) {
        VaultIndexPublication.commit(dir,json.encodeToString(file).toByteArray(Charsets.UTF_8),key = true)
        if (_state.value == State.NONE) _state.value = if (session != null) State.UNLOCKED else State.LOCKED
    }

    private companion object {
        const val KEY_SIZE = 32
        const val SALT_SIZE = 16
        val KEY_AAD = "solina-vault-key-v1".toByteArray(Charsets.US_ASCII)
        val INDEX_HEADER = "STRAVIDX\u0001".toByteArray(Charsets.US_ASCII)
    }
}
