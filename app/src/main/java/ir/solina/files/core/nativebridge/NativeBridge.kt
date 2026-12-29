package ir.solina.files.core.nativebridge

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object NativeBridge {

    @Volatile
    private var loaded = false

    @Synchronized
    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("solina_native")
            loaded = true
            true
        } catch (_: Throwable) {
            false
        }
    }

    val available: Boolean get() = ensureLoaded()

    private external fun orderIndices(
        text: CharArray, rows: IntArray, values: LongArray, queryLength: Int, options: Int,
    ): IntArray?

    internal fun tryOrder(
        text: CharArray, rows: IntArray, values: LongArray, queryLength: Int, options: Int,
    ): IntArray? = try {
        if (ensureLoaded()) orderIndices(text, rows, values, queryLength, options) else null
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    private external fun moveInventoryVersion(): Int
    private external fun captureMoveInventory(path: String, active: Runnable): ByteArray?
    private external fun removeMoveInventory(path: String, packet: ByteArray, verify: java.util.function.Predicate<String>): Boolean
    internal fun supportsMoveInventory(): Boolean = if (!ensureLoaded()) false else try {
        moveInventoryVersion() == 1
    } catch (_: UnsatisfiedLinkError) { false }
    internal fun snapshotMoveInventory(path: String, active: Runnable): ByteArray? = captureMoveInventory(path, active)
    internal fun cleanMoveInventory(path: String, packet: ByteArray, verify: java.util.function.Predicate<String>): Boolean =
        removeMoveInventory(path, packet, verify)

    private external fun apkBundle(path: String, entry: String, manifest: Boolean): ByteArray?
    internal fun tryApkBundle(path: String, entry: String? = null): ByteArray? =
        if (!ensureLoaded()) null else try { apkBundle(path,entry.orEmpty(),entry != null) } catch (_: UnsatisfiedLinkError) { null }

    private external fun dexScan(path: String, names: Array<String>, mode: Int, query: CharArray, sensitive: Boolean, expected: LongArray): ByteArray?
    internal fun tryDexScan(path: String, names: Array<String>, mode: Int, query: CharArray, sensitive: Boolean, expected: LongArray): ByteArray? =
        if (!ensureLoaded()) null else try { dexScan(path, names, mode, query, sensitive, expected) } catch (_: UnsatisfiedLinkError) { null }

    private external fun dexIdentity(path: String): LongArray?
    internal fun tryDexIdentity(path: String): LongArray? =
        if (!ensureLoaded()) null else try { dexIdentity(path) } catch (_: UnsatisfiedLinkError) { null }

    private external fun zipEdit(path: String, temp: String, mode: Int, names: Array<String>, files: Array<String>): Int
    internal fun tryZipEdit(path: String, temp: String, mode: Int, names: Array<String>, files: Array<String>): Int? =
        if (!ensureLoaded()) null else try { zipEdit(path, temp, mode, names, files) } catch (_: UnsatisfiedLinkError) { null }

    private external fun toolBytes(op: Int, data: ByteArray, a: Int, b: Int): ByteArray?
    private external fun il2cppDump(metadata: ByteArray, apkName: CharArray): ByteArray?

    internal fun tryIl2CppDump(metadata: ByteArray, apkName: CharArray): ByteArray? =
        if (!ensureLoaded()) null else try { il2cppDump(metadata, apkName) } catch (_: UnsatisfiedLinkError) { null }
    private external fun toolText(op: Int, data: CharArray, arg: Int): CharArray?
    private external fun toolSearch(data: ByteArray, length: Int, pattern: ByteArray, reverse: Boolean): Int
    private external fun toolArchiveDiff(left: String, right: String): ByteArray?
    private external fun toolFilePartsVersion(): Int
    private external fun toolFileParts(inputs: Array<String>, outputs: Array<String>, lengths: LongArray,
        split: Boolean, stage: String, progress: java.util.function.LongConsumer): Int
    private external fun toolBootUnpack(source: String, stage: String, header: ByteArray): Int
    private external fun toolBootRepack(dir: String, stage: String): Int
    private external fun toolImageFilter(pixels: IntArray, matrix: FloatArray): IntArray?
    private external fun toolImageGeometry(pixels: IntArray, width: Int, height: Int, quarter: Int, flips: Int): IntArray?
    private external fun toolNineColors(pixels: IntArray, width: Int, height: Int, xs: IntArray, ys: IntArray): IntArray?

    internal fun tryToolBytes(op: Int, data: ByteArray, a: Int = 0, b: Int = 0): ByteArray? =
        if (!ensureLoaded()) null else try { toolBytes(op, data, a, b) } catch (_: UnsatisfiedLinkError) { null }

    internal fun tryToolText(op: Int, data: CharArray, arg: Int = 0): CharArray? =
        if (!ensureLoaded()) null else try { toolText(op, data, arg) } catch (_: UnsatisfiedLinkError) { null }

    internal fun tryToolSearch(data: ByteArray, length: Int, pattern: ByteArray, reverse: Boolean): Int? =
        if (!ensureLoaded()) null else try { toolSearch(data, length, pattern, reverse).takeIf { it >= -1 } }
        catch (_: UnsatisfiedLinkError) { null }

    internal fun tryToolArchiveDiff(left: String, right: String): ByteArray? =
        if (!ensureLoaded()) null else try { toolArchiveDiff(left,right) } catch (_: UnsatisfiedLinkError) { null }

    internal fun supportsFileParts(): Boolean = if (!ensureLoaded()) false else try {
        toolFilePartsVersion() == 1
    } catch (_: UnsatisfiedLinkError) { false }

    internal fun runFileParts(inputs: Array<String>, outputs: Array<String>, lengths: LongArray,
        split: Boolean, stage: String, progress: java.util.function.LongConsumer): Int =
        toolFileParts(inputs, outputs, lengths, split, stage, progress)

    internal fun tryToolBootUnpack(source: String, stage: String, header: ByteArray): Int? =
        if (!ensureLoaded()) null else try { toolBootUnpack(source,stage,header) } catch (_: UnsatisfiedLinkError) { null }

    internal fun tryToolBootRepack(dir: String, stage: String): Int? =
        if (!ensureLoaded()) null else try { toolBootRepack(dir, stage) } catch (_: UnsatisfiedLinkError) { null }

    internal fun tryToolImageFilter(pixels: IntArray, matrix: FloatArray): IntArray? =
        if (!ensureLoaded()) null else try { toolImageFilter(pixels, matrix) } catch (_: UnsatisfiedLinkError) { null }

    internal fun tryToolImageGeometry(pixels: IntArray, width: Int, height: Int, quarter: Int, flips: Int): IntArray? =
        if (!ensureLoaded()) null else try { toolImageGeometry(pixels, width, height, quarter, flips) } catch (_: UnsatisfiedLinkError) { null }

    internal fun tryToolNineColors(pixels: IntArray, width: Int, height: Int, xs: IntArray, ys: IntArray): IntArray? =
        if (!ensureLoaded()) null else try { toolNineColors(pixels, width, height, xs, ys) } catch (_: UnsatisfiedLinkError) { null }

    private external fun version(): String
    private external fun hashFile(path: String, algo: Int): String
    private external fun fileSize(path: String): Long
    private external fun readRange(path: String, offset: Long, length: Int): ByteArray?
    private external fun indexOf(path: String, pattern: ByteArray, from: Long): Long
    private external fun lastIndexOf(path: String, pattern: ByteArray, from: Long): Long
    private external fun writeBytes(path: String, offset: Long, data: ByteArray): Boolean
    private external fun listDir(path: String): ByteArray?
    private external fun findText(
        path: String, pattern: String, sensitive: Boolean, regex: Boolean, limit: Int, token: Long,
    ): ByteArray?

    private external fun findArchiveText(
        stream: java.io.InputStream, pattern: String, sensitive: Boolean, regex: Boolean, limit: Int, token: Long,
    ): ByteArray?

    private external fun matchArchivePath(path: String, pattern: String, flags: Int, sensitive: Boolean): Int

    internal fun archiveName(path: String, pattern: String, flags: Int, sensitive: Boolean): Boolean? {
        if (!ensureLoaded()) return null
        return try {
            when (matchArchivePath(path, pattern, flags, sensitive)) {
                1 -> true
                0 -> false
                else -> null
            }
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    internal suspend fun textHits(
        path: String, pattern: String, sensitive: Boolean, regex: Boolean, limit: Int,
        stream: java.io.InputStream? = null,
    ): ByteArray? {
        if (!ensureLoaded()) return null
        var output: ByteArray? = null
        val completed = scans.run { token ->
            val bytes = try {
                if (stream == null) findText(path, pattern, sensitive, regex, limit, token)
                else findArchiveText(stream, pattern, sensitive, regex, limit, token)
            } catch (_: UnsatisfiedLinkError) {
                null
            }
            output = bytes
            when {
                bytes == null -> 0
                bytes.size == 1 -> -1 // Cancelled. Even an empty preview needs a 10-byte header.
                else -> 1
            }
        }
        return if (completed) output else null
    }

    private external fun openNamedSearch(
        root: String, excluded: Array<String>, options: LongArray,
        pattern: String, mode: Int, sensitive: Boolean,
    ): Long
    private external fun readSearch(id: Long): ByteArray?
    private external fun closeSearch(id: Long)

    /** False only before any results, so fallback cannot duplicate a partial search. */
    internal suspend fun searchPages(
        root: String,
        excluded: Array<String>,
        options: LongArray,
        pattern: String,
        mode: Int,
        sensitive: Boolean,
        consume: suspend (ByteArray) -> Boolean,
    ): Boolean {
        if (!ensureLoaded()) return false
        val id = try {
            openNamedSearch(root, excluded, options, pattern, mode, sensitive)
        } catch (_: UnsatisfiedLinkError) {
            return false
        }
        if (id == 0L) return false
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val page = readSearch(id) ?: throw IOException("Native search cursor unavailable")
                if (page.isEmpty() || !consume(page)) return true
            }
        } finally {
            closeSearch(id)
        }
    }

    private external fun createArchive(
        paths: Array<String>, destination: String, temporary: String, format: Int, level: Int,
        progress: java.util.function.IntConsumer,
    ): Int

    internal fun tryCreateArchive(
        paths: Array<String>, destination: String, temporary: String, format: Int, level: Int,
        progress: java.util.function.IntConsumer,
    ): Int = if (!ensureLoaded()) 0 else try {
        createArchive(paths, destination, temporary, format, level, progress)
    } catch (_: UnsatisfiedLinkError) { 0 }

    private external fun walkRar(path: String, password: String?, mode: Int, sink: ArchiveSink): Int
    internal fun tryRar(path: String, password: String?, mode: Int, sink: ArchiveSink): Int =
        if (!ensureLoaded()) -1 else try { walkRar(path, password, mode, sink) }
        catch (_: UnsatisfiedLinkError) { -1 }

    private external fun walkSevenZ(path: String, password: String?, mode: Int, sink: ArchiveSink): Int

    internal fun trySevenZ(path: String, password: String?, mode: Int, sink: ArchiveSink): Int =
        if (!ensureLoaded()) 0 else try { walkSevenZ(path, password, mode, sink) }
        catch (_: UnsatisfiedLinkError) { 0 }

    private external fun walkArchive(path: String, tar: Boolean, extracting: Boolean, sink: ArchiveSink): Int

    internal fun tryArchive(path: String, tar: Boolean, extracting: Boolean, sink: ArchiveSink): Int =
        if (!ensureLoaded()) 0 else try { walkArchive(path, tar, extracting, sink) }
        catch (_: UnsatisfiedLinkError) { 0 }

    private external fun trashItem(root: String, id: String, expected: String): String?

    internal fun checkedTrashItem(root: String, id: String, expected: String): String? {
        if (!ensureLoaded()) throw UnsatisfiedLinkError()
        return trashItem(root, id, expected)
    }

    private external fun renameGroup(paths: Array<String>, direct: Boolean, out: IntArray): Boolean

    internal fun tryRenameGroup(paths: Array<String>, direct: Boolean): IntArray? {
        if (!ensureLoaded()) return null
        val out = IntArray(paths.size / 3)
        return try {
            // A rejected transaction is not a reason to run the same writes twice.
            check(renameGroup(paths, direct, out))
            out
        } catch (_: UnsatisfiedLinkError) { null }
    }

    private external fun moveLocal(
        source: String, target: String, tempName: String, replace: Boolean, progress: java.util.function.LongConsumer,
    ): Int

    internal fun tryMoveLocal(
        source: String, target: String, tempName: String, replace: Boolean, progress: java.util.function.LongConsumer,
    ): Int? = if (!ensureLoaded()) null else try {
        moveLocal(source, target, tempName, replace, progress)
    } catch (_: UnsatisfiedLinkError) { null }

    private external fun publishNewFile(part: String, target: String): Boolean
    internal fun tryPublishNewFile(part: String, target: String): Boolean? =
        if (!ensureLoaded()) null else try { publishNewFile(part, target) } catch (_: UnsatisfiedLinkError) { null }

    private external fun copyTreeVersion(): Int
    private external fun copyTree(source: String, target: String, temp: String,
        replace: Boolean, keepTime: Boolean, progress: java.util.function.LongConsumer): ByteArray?

    internal fun supportsCopyTree(): Boolean = if (!ensureLoaded()) false else try {
        copyTreeVersion() == 1
    } catch (_: UnsatisfiedLinkError) { false }

    internal fun runCopyTree(source: String, target: String, temp: String,
        replace: Boolean, keepTime: Boolean, progress: java.util.function.LongConsumer): ByteArray? =
        copyTree(source, target, temp, replace, keepTime, progress)

    private external fun verifiedCopy(
        source: String, target: String, part: String, replace: Boolean, progress: java.util.function.LongConsumer,
    ): Int

    internal fun tryVerifiedCopy(
        source: String, target: String, part: String, replace: Boolean, progress: java.util.function.LongConsumer,
    ): Int? = if (!ensureLoaded()) null else try {
        verifiedCopy(source, target, part, replace, progress)
    } catch (_: UnsatisfiedLinkError) { null }

    private external fun queueRecovery(packet: ByteArray): IntArray?
    internal fun tryQueueRecovery(packet: ByteArray): IntArray? =
        if (!ensureLoaded()) null else try { queueRecovery(packet) } catch (_: UnsatisfiedLinkError) { null }

    private external fun saveQueueRecord(path: String, data: ByteArray): Boolean

    internal fun trySaveQueueRecord(path: String, data: ByteArray): Boolean? =
        if (!ensureLoaded()) null else try { saveQueueRecord(path, data) } catch (_: UnsatisfiedLinkError) { null }

    private external fun previewSample(width: Int, height: Int, maxSide: Int, maxPixels: Long): Int
    private external fun encodePreviewPng(argb: IntArray, width: Int, height: Int, extras: ByteArray): ByteArray?

    internal fun tryPreviewSample(width: Int, height: Int, maxSide: Int, maxPixels: Long): Int? =
        if (!ensureLoaded()) null else try { previewSample(width, height, maxSide, maxPixels) }
        catch (_: UnsatisfiedLinkError) { null }

    internal fun tryEncodePreviewPng(argb: IntArray, width: Int, height: Int, extras: ByteArray): ByteArray? =
        if (!ensureLoaded()) null else try { encodePreviewPng(argb, width, height, extras) }
        catch (_: UnsatisfiedLinkError) { null }

    private external fun remoteStreamVersion(): Int
    private external fun remoteStreamCopy(
        input: java.io.InputStream, output: java.io.OutputStream, expected: Long,
        hashing: Boolean, progress: java.util.function.LongConsumer,
    ): ByteArray?

    // Probe before opening/consuming any stream. Never catch a linkage or
    // callback exception from the actual copy and replay partially written bytes.
    internal fun supportsRemoteStream(): Boolean = if (!ensureLoaded()) false else try {
        remoteStreamVersion() == 1
    } catch (_: UnsatisfiedLinkError) { false }

    internal fun copyRemoteStream(
        input: java.io.InputStream, output: java.io.OutputStream, expected: Long,
        hashing: Boolean, progress: java.util.function.LongConsumer,
    ): ByteArray = remoteStreamCopy(input, output, expected, hashing, progress)
        ?: throw IOException(tr(R.string.remote_stream_invalid))

    private external fun syncSnapshotVersion(): Int
    private external fun syncSnapshot(root: String, hashes: Boolean, active: Runnable): ByteArray?
    internal fun supportsSyncSnapshot(): Boolean = if (!ensureLoaded()) false else try {
        syncSnapshotVersion() == 1
    } catch (_: UnsatisfiedLinkError) { false }
    internal fun runSyncSnapshot(root: String, hashes: Boolean, active: Runnable): ByteArray =
        syncSnapshot(root, hashes, active) ?: throw IOException(tr(R.string.sync_preview_unreadable, root))

    private external fun syncRecord(data: ByteArray, toDisk: Boolean, pending: Boolean): ByteArray?
    internal fun trySyncRecord(data: ByteArray, toDisk: Boolean, pending: Boolean): ByteArray? =
        if (!ensureLoaded()) null else try { syncRecord(data, toDisk, pending) } catch (_: UnsatisfiedLinkError) { null }

    private external fun planSync(facts: IntArray, direction: Int, mirror: Boolean): ByteArray?
    internal fun tryPlanSync(facts: IntArray, direction: Int, mirror: Boolean): ByteArray? =
        if (!ensureLoaded()) null else try { planSync(facts, direction, mirror) }
        catch (_: UnsatisfiedLinkError) { null }

    private external fun compareTextPair(left: String, right: String, token: Long): ByteArray?

    internal suspend fun tryTextPair(left: String, right: String): ByteArray? {
        if (!ensureLoaded()) return null
        var result: ByteArray? = null
        val ok = scans.run { token ->
            result = try { compareTextPair(left, right, token) } catch (_: UnsatisfiedLinkError) { null }
            if (result != null) 1 else 0
        }
        currentCoroutineContext().ensureActive()
        return if (ok) result else null
    }

    private external fun comparePaths(left: String, right: String, folders: Boolean, token: Long): ByteArray?

    internal suspend fun tryCompare(left: String, right: String, folders: Boolean): ByteArray? {
        if (!ensureLoaded()) return null
        var result: ByteArray? = null
        val ok = scans.run { token ->
            result = try { comparePaths(left, right, folders, token) } catch (_: UnsatisfiedLinkError) { null }
            if (result != null) 1 else 0
        }
        return if (ok) result else null
    }

    private external fun duplicateSummary(paths: Array<String>, token: Long, out: IntArray, bytes: LongArray): Int

    internal suspend fun duplicateIds(paths: Array<String>, bytes: LongArray = LongArray(1)): IntArray? {
        if (!ensureLoaded()) return null
        val ids = IntArray(paths.size)
        val success = scans.run { token ->
            try {
                duplicateSummary(paths, token, ids, bytes)
            } catch (_: UnsatisfiedLinkError) {
                0
            }
        }
        return if (success) ids else null
    }

    private external fun dirStats(path: String, token: Long, out: LongArray): Int
    private external fun dirStatsBatch(path: String, childNames: Array<String>, token: Long, out: LongArray): Int
    private external fun beginScan(token: Long): Boolean
    private external fun finishScan(token: Long)
    private external fun cancelScan(token: Long)
    private external fun rarList(path: String, password: String?, status: IntArray): Array<String>?
    private external fun rarExtract(path: String, password: String?, sink: RarSink): Int
    private external fun encDeriveKey(password: ByteArray, salt: ByteArray, mCostKib: Int, tCost: Int, pCost: Int): ByteArray?
    private external fun vaultIndexVersion(): Int
    private external fun vaultIndexCodec(data: ByteArray, toDisk: Boolean): ByteArray?
    internal fun supportsVaultIndex(): Boolean = if (!ensureLoaded()) false else try {
        vaultIndexVersion() == 1
    } catch (_: UnsatisfiedLinkError) { false }
    internal fun runVaultIndex(data: ByteArray, toDisk: Boolean): ByteArray? = vaultIndexCodec(data, toDisk)

    private external fun vaultCommitVersion(): Int
    private external fun vaultCommit(dir: String, kind: Int, data: ByteArray, expected: ByteArray, token: String): Int
    private external fun vaultBlobPublish(dir: String, name: String): Int
    internal fun runVaultBlobPublish(dir: String, name: String): Int = vaultBlobPublish(dir,name)
    internal fun supportsVaultCommit(): Boolean = if (!ensureLoaded()) false else try {
        vaultCommitVersion() == 1
    } catch (_: UnsatisfiedLinkError) { false }
    internal fun runVaultCommit(dir: String, kind: Int, data: ByteArray, expected: ByteArray, token: String): Int =
        vaultCommit(dir, kind, data, expected, token)

    private external fun vaultStreamVersion(): Int
    private external fun vaultStream(
        input: java.io.InputStream, output: java.io.OutputStream, scratch: ByteArray, key: ByteArray,
        id: ByteArray, prefix: ByteArray, log: Int, decrypt: Boolean, active: Runnable, progress: java.util.function.LongConsumer,
    ): Long
    internal fun supportsVaultStream(): Boolean = if (!ensureLoaded()) false else try {
        vaultStreamVersion() == 1
    } catch (_: UnsatisfiedLinkError) { false }
    internal fun runVaultStream(
        input: java.io.InputStream, output: java.io.OutputStream, scratch: ByteArray, key: ByteArray,
        id: ByteArray, prefix: ByteArray, log: Int, decrypt: Boolean, active: Runnable, progress: java.util.function.LongConsumer,
    ): Long = vaultStream(input, output, scratch, key, id, prefix, log, decrypt, active, progress)

    private external fun encSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, length: Int): ByteArray?
    private external fun encOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, length: Int): ByteArray?

    /** One entry of [listDirectory]; [flags] bits: 1 dir, 2 symlink, 4 hidden, 8 readable. */
    class DirEntry(val name: String, val size: Long, val lastModified: Long, val flags: Int) {
        val isDirectory: Boolean get() = flags and 1 != 0
        val isSymlink: Boolean get() = flags and 2 != 0
        val isHidden: Boolean get() = flags and 4 != 0
        val canRead: Boolean get() = flags and 8 != 0
    }

    /** Lists [path] in a single native call, or null if native is unavailable or the read failed. */
    fun listDirectory(path: String): List<DirEntry>? {
        if (!ensureLoaded()) return null
        val buf = runCatching { listDir(path) }.getOrNull() ?: return null
        return decodeDirectory(buf)
    }

    private external fun analysisCandidates(path: String, token: Long, hidden: Boolean, query: String): ByteArray?
    private external fun analysisEntries(path: String, token: Long): ByteArray?

    internal suspend fun analysisDirectory(path: String): List<DirEntry>? {
        if (!ensureLoaded()) return null
        var bytes: ByteArray? = null
        val ok = scans.run { token ->
            bytes = try { analysisEntries(path, token) } catch (_: UnsatisfiedLinkError) { null }
            if (bytes == null) 0 else 1
        }
        currentCoroutineContext().ensureActive()
        return if (ok) bytes?.let(::decodeDirectory) else null
    }

    internal data class AnalysisListing(val rows: List<DirEntry>, val physicallyEmpty: Boolean)

    internal suspend fun analysisListing(path: String, hidden: Boolean, filter: String): AnalysisListing? {
        if (!ensureLoaded()) return null
        // Unicode matching remains with Kotlin, including case mappings across scripts.
        val query = filter.takeIf { it.isNotBlank() && it.length <= 255 && it.none { c -> c.isSurrogate() } }.orEmpty()
        var bytes: ByteArray? = null
        val ok = scans.run { token ->
            bytes = try { analysisCandidates(path, token, hidden, query) } catch (_: UnsatisfiedLinkError) { null }
            if (bytes == null) 0 else 1
        }
        currentCoroutineContext().ensureActive()
        val raw = bytes ?: return null
        if (!ok || raw.size < 5 || raw.last().toInt() !in 0..1) return null
        val rows = decodeDirectory(raw, raw.size - 1) ?: return null
        val empty = raw.last().toInt() == 1
        if (empty && rows.isNotEmpty()) return null
        return AnalysisListing(rows, empty)
    }

    private fun decodeDirectory(buf: ByteArray, length: Int = buf.size): List<DirEntry>? {
        return runCatching {
            val bb = java.nio.ByteBuffer.wrap(buf, 0, length).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val count = bb.int
            require(count in 0..bb.remaining() / 19)
            val out = ArrayList<DirEntry>(count)
            repeat(count) {
                val flags = bb.get().toInt() and 0xff
                val size = bb.long
                val mtime = bb.long
                val len = bb.short.toInt() and 0xffff
                val name = String(buf, bb.position(), len, Charsets.UTF_8)
                bb.position(bb.position() + len)
                out.add(DirEntry(name, size, mtime, flags))
            }
            require(!bb.hasRemaining())
            out
        }.getOrNull()
    }

    private val scans = NativeScan(::beginScan, ::cancelScan, ::finishScan)

    /** Null signals failure. Cancellation propagates to the caller without a JVM retry. */
    suspend fun folderStats(path: String): Pair<Long, Int>? {
        if (!ensureLoaded()) return null
        val out = LongArray(3)
        if (!scans.run { dirStats(path, it, out) }) return null
        return out[0] to out[1].toInt()
    }

    suspend fun folderStatsBatch(
        path: String,
        childNames: List<String>,
    ): Map<String, Pair<Long, Int>>? {
        if (childNames.isEmpty()) return emptyMap()
        if (childNames.size > ScanBatches.SIZE) return null
        if (!ensureLoaded()) return null
        val names = childNames.toTypedArray()
        val out = LongArray(names.size * 3)
        if (!scans.run { dirStatsBatch(path, names, it, out) }) return null
        return buildMap(names.size) {
            names.forEachIndexed { index, name ->
                val offset = index * 3
                if (out[offset] >= 0) put(name, out[offset] to out[offset + 1].toInt())
            }
        }
    }

    fun nativeVersion(): String? = if (ensureLoaded()) runCatching { version() }.getOrNull() else null

    enum class HashAlgo(val code: Int, val label: String) {
        CRC32(0, "CRC32"),
        MD5(1, "MD5"),
        SHA1(2, "SHA-1"),
        SHA256(3, "SHA-256"),
    }

    fun hash(path: String, algo: HashAlgo): String? {
        if (!ensureLoaded()) return null
        return runCatching { hashFile(path, algo.code) }.getOrNull()?.ifEmpty { null }
    }

    fun size(path: String): Long? {
        if (!ensureLoaded()) return null
        return fileSize(path).takeIf { it >= 0 }
    }

    fun read(path: String, offset: Long, length: Int): ByteArray? {
        if (!ensureLoaded()) return null
        return readRange(path, offset, length)
    }

    fun find(path: String, pattern: ByteArray, from: Long): Long {
        check(ensureLoaded()) { tr(R.string.files_native_unavailable) }
        val r = indexOf(path, pattern, from)
        if (r < -1) throw IOException(tr(R.string.files_native_search_failed))
        return r
    }

    fun findLast(path: String, pattern: ByteArray, from: Long): Long {
        check(ensureLoaded()) { tr(R.string.files_native_unavailable) }
        val r = lastIndexOf(path, pattern, from)
        if (r < -1) throw IOException(tr(R.string.files_native_search_failed))
        return r
    }

    fun write(path: String, offset: Long, data: ByteArray): Boolean {
        if (!ensureLoaded()) return false
        return writeBytes(path, offset, data)
    }

    fun deriveKey(password: ByteArray, salt: ByteArray, mCostKib: Int, tCost: Int, pCost: Int): ByteArray? {
        if (!ensureLoaded()) return null
        return encDeriveKey(password, salt, mCostKib, tCost, pCost)
    }

    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, length: Int = data.size): ByteArray? {
        check(ensureLoaded()) { tr(R.string.files_native_unavailable) }
        return encSeal(key, nonce, aad, data, length)
    }

    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, length: Int = data.size): ByteArray? {
        check(ensureLoaded()) { tr(R.string.files_native_unavailable) }
        return encOpen(key, nonce, aad, data, length)
    }

    fun rarHeaders(path: String, password: String?, status: IntArray): Array<String>? =
        if (!ensureLoaded()) null.also { status[0] = -1 } else rarList(path, password, status)

    fun rarStream(path: String, password: String?, sink: RarSink): Int =
        if (!ensureLoaded()) -1 else rarExtract(path, password, sink)
}
