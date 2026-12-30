package ir.solina.files.core.archive

import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.ArchiveSink
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.NativeTooling
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.*
import java.util.Calendar
import java.util.UUID
import java.util.zip.CRC32
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import net.lingala.zip4j.io.inputstream.ZipInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import com.github.luben.zstd.ZstdInputStream

/** One bounded sink for native and compatibility codecs. Only finish() publishes a file. */
internal class ArchiveWalk private constructor(
    private val source: File, private val tar: Boolean, private val dest: File?,
    private val to: FileAccess, private val selection: ArchiveSelection?,
    private val job: Job?, private val progress: (OpProgress.Running) -> Unit,
    private val verify: Boolean = false, private val single: Boolean = false,
    private val extended: Boolean = false, private val originals: List<File> = listOf(source),
    private val splitZip: List<File> = emptyList(),
) : ArchiveSink {
    companion object {
        const val MAX_ENTRIES = 50_000
        const val MAX_FILE = 4L shl 30
        const val MAX_TOTAL = 8L shl 30
        fun extendedIndex(volume: ArchiveVolumes.Resolved, password: CharArray?, native: Boolean = BuildConfig.NATIVE_UNPACK): List<ArchiveEntry> {
            val walk = ArchiveWalk(volume.file, false, null, LocalFileAccess, null, null, {}, extended = true, originals = volume.originals)
            walk.readExtended(volume, password, native)
            return walk.entries
        }

        fun extended(volume: ArchiveVolumes.Resolved, dest: File?, to: FileAccess, password: CharArray?,
                     selection: ArchiveSelection?, job: Job?, native: Boolean = BuildConfig.NATIVE_UNPACK,
                     progress: (OpProgress.Running) -> Unit): Int {
            val walk = ArchiveWalk(volume.file, false, dest, to, selection, job, progress, verify = dest == null,
                extended = true, originals = volume.originals)
            walk.readExtended(volume, password, native)
            return walk.completed
        }

        fun index(file: File, from: FileAccess, tar: Boolean, native: Boolean = BuildConfig.NATIVE_UNPACK, splitZip: List<File> = emptyList()): List<ArchiveEntry> {
            val walk = ArchiveWalk(file, tar, null, LocalFileAccess, null, null, {}, splitZip = splitZip)
            walk.read(from, null, native)
            return walk.entries
        }

        fun extract(file: File, from: FileAccess, tar: Boolean, dest: File, to: FileAccess,
                    password: CharArray?, selection: ArchiveSelection?, job: Job?,
                    native: Boolean = BuildConfig.NATIVE_UNPACK, originals: List<File> = listOf(file), splitZip: List<File> = emptyList(), progress: (OpProgress.Running) -> Unit): Int {
            val walk = ArchiveWalk(file, tar, dest, to, selection, job, progress, originals = originals, splitZip = splitZip)
            walk.read(from, password, native)
            return walk.completed
        }

        fun single(file: File, from: FileAccess, dest: File, to: FileAccess, selection: ArchiveSelection?,
                   job: Job?, native: Boolean = BuildConfig.NATIVE_UNPACK, progress: (OpProgress.Running) -> Unit): Int {
            val walk = ArchiveWalk(file, false, dest, to, selection, job, progress, single = true)
            walk.read(from, null, native)
            return walk.completed
        }

        fun verify(file: File, from: FileAccess, tar: Boolean, single: Boolean, password: CharArray?, job: Job?,
                   native: Boolean = BuildConfig.NATIVE_UNPACK, splitZip: List<File> = emptyList(), progress: (OpProgress.Running) -> Unit): Int {
            val walk = ArchiveWalk(file, tar, null, LocalFileAccess, null, job, progress, verify = true, single = single, splitZip = splitZip)
            val before = file.lastModified() to file.length()
            walk.read(from, password, native)
            if (before != (file.lastModified() to file.length())) walk.reject()
            return walk.completed
        }
    }

    private val protectedPaths by lazy { (originals + source).map { it.canonicalPath }.toHashSet() }
    private val entries = ArrayList<ArchiveEntry>()
    private val seen = HashSet<String>()
    private var count = 0
    private var names = 0L
    private var total = 0L
    private var completed = 0
    private var part: File? = null
    private var target: File? = null
    private var previous: Pair<Long, Long>? = null
    private var expected = 0L
    private var stream: OutputStream? = null
    private var remaining = 0L
    private var written = 0L
    private val calendar = Calendar.getInstance()
    // Op 103 preflight plan for readZip (see preflightZip); null = the
    // original per-entry Kotlin decisions in accept() below.
    private var plan: ArrayDeque<PlannedRow>? = null

    private class PlannedRow(val rawPath: String, val verdict: Int, val clean: String, val mapped: String)
    private val buffer by lazy { ByteArray(65536) }

    private fun reject(): Nothing = throw IOException(tr(R.string.archive_unsafe_or_damaged))
    private fun limit(): Nothing = throw IOException(tr(R.string.archive_unpack_limit))

    /**
     * True when [out] stays inside [root] after resolving symlinks, with no
     * symlink component below [root]. Ancestors of [root] itself may be
     * symlinks — Android's cacheDir (/data/user/0/…) and /sdcard both are —
     * so canonical/absolute equality must not be required; that rejected
     * every archive entry opened into the app cache.
     */
    private fun contained(root: File, out: File): Boolean {
        val rootCanon = root.canonicalPath.trimEnd('/').ifEmpty { "/" }
        val outCanon = out.canonicalPath
        if (outCanon != rootCanon && !outCanon.startsWith(if (rootCanon == "/") "/" else "$rootCanon/")) return false
        var cur = out.absoluteFile
        val rootAbs = root.absolutePath.trimEnd('/').ifEmpty { "/" }
        while (cur.absolutePath != rootAbs) {
            if (to.isSymlink(cur)) return false
            cur = cur.parentFile ?: return false
            if (!cur.absolutePath.startsWith(rootAbs)) return false
        }
        return true
    }

    private fun read(from: FileAccess, password: CharArray?, native: Boolean) {
        try {
            if (dest != null && (!dest.isDirectory || to.isSymlink(dest))) reject()
            val name = source.name.lowercase()
            val supportedCodec = listOf(".gz", ".tgz", ".xz", ".txz", ".zst", ".zstd").any { name.endsWith(it) }
            if (native && splitZip.isEmpty() && from === LocalFileAccess && when {
                    single -> supportedCodec
                    tar -> name.endsWith(".tar") || supportedCodec
                    else -> true
                }) {
                when (NativeBridge.tryArchive(source.absolutePath, tar, dest != null || verify, this)) {
                    1 -> return
                    0 -> if (count != 0) reject()
                    else -> reject()
                }
            }
            when {
                single -> readSingle(from)
                tar -> readTar(from)
                else -> readZip(from, password)
            }
        } finally {
            try { stream?.close() } finally { part?.delete() }
        }
    }

    private fun readExtended(volume: ArchiveVolumes.Resolved, password: CharArray?, native: Boolean) {
        try {
            if (dest != null && (!dest.isDirectory || to.isSymlink(dest))) reject()
            volume.check()
            val mode = if (verify) 2 else if (dest != null) 1 else 0
            val pw = password?.takeIf { it.isNotEmpty() }?.let(::String)
            if (RarArchive.isRar(source.name)) {
                if (volume.access !== LocalFileAccess) reject()
                if (mode == 1) {
                    val headers = extendedIndex(volume, password, native)
                    if (pw == null && headers.any { it.encrypted && (selection == null || selection.target(it.path) != null) }) throw PasswordRequiredException(source.name)
                    val preflight = ArchiveWalk(source, false, null, LocalFileAccess, selection, job, {},
                        verify = true, extended = true, originals = volume.originals)
                    val checked = NativeBridge.tryRar(source.absolutePath, pw, 2, preflight)
                    if (checked != 0) throw RarArchive.failure(checked, source.name)
                    volume.check()
                }
                val code = NativeBridge.tryRar(source.absolutePath, pw, mode, this)
                if (code != 0) throw RarArchive.failure(code, source.name)
            } else {
                val result = if (native && volume.access === LocalFileAccess)
                    NativeBridge.trySevenZ(source.absolutePath, pw, mode, this) else 0
                when (result) {
                    1 -> Unit
                    0 -> { if (count != 0) reject(); readSevenZ(volume.access, password) }
                    -2 -> throw PasswordRequiredException(source.name)
                    -3 -> if (pw == null) throw PasswordRequiredException(source.name) else throw WrongPasswordException(source.name)
                    -4 -> limit()
                    else -> reject()
                }
            }
            volume.check()
        } finally {
            try { stream?.close() } finally { part?.delete(); SevenZKeys.clear() }
        }
    }

    /** Compatibility decoder for codecs not available in Rust and special-access channels. */
    private fun readSevenZ(from: FileAccess, password: CharArray?) {
        val boundedAes = org.apache.commons.compress.archivers.sevenz.SolinaAesDecoder.install()
        if (!boundedAes && password != null) throw IOException(tr(R.string.archive_unsupported, source.name))
        fun decodingFailure(e: IOException): IOException = when {
            e is org.apache.commons.compress.PasswordRequiredException -> PasswordRequiredException(source.name)
            password != null -> WrongPasswordException(source.name)
            else -> e
        }
        fun open(): org.apache.commons.compress.archivers.sevenz.SevenZFile {
            val channel = from.openReadChannel(source)
            try {
                return org.apache.commons.compress.archivers.sevenz.SevenZFile.builder()
                    .setSeekableByteChannel(channel).setMaxMemoryLimitKiB(65536)
                    .apply { if (password != null) setPassword(password) }.get()
            } catch (e: Throwable) {
                runCatching { channel.close() }
                throw if (e is IOException) decodingFailure(e) else e
            }
        }
        fun entry(e: org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry): ArchiveEntry {
            val attrs = e.windowsAttributes
            if (e.isAntiItem || (e.hasWindowsAttributes && (attrs and 0x400 != 0 ||
                    (attrs ushr 16 and 0xf000) !in listOf(0, 0x8000, 0x4000)))) reject()
            return ArchiveEntry(e.name, e.isDirectory, if (e.hasStream()) e.size else 0,
                time = if (e.hasLastModifiedDate) e.lastModifiedDate.time else 0)
        }
        try {
            val listing = dest == null && !verify
            val metadata = ArchiveWalk(source, false, null, LocalFileAccess, null, job, {}, extended = true)
            open().use { seven ->
                var bytes = 0L
                for (e in seven.entries) {
                    val header = entry(e)
                    if (!listing) {
                        if (header.size < 0 || header.size > MAX_FILE || header.size > MAX_TOTAL - bytes) limit()
                        bytes += header.size
                    }
                    if (listing) accept(header) else metadata.accept(header)
                }
            }
            if (listing) return
            val before = source.length() to source.lastModified()
            fun decode(publish: Boolean) {
                open().use { seven ->
                    while (true) {
                        checkpoint()
                        val e = try { seven.nextEntry } catch (e: IOException) { throw decodingFailure(e) } ?: break
                        val header = entry(e)
                        val take = publish && accept(header)
                        var left = header.size
                        val crc = CRC32()
                        while (true) {
                            checkpoint()
                            val n = try { seven.read(buffer) } catch (e: IOException) { throw decodingFailure(e) }
                            if (n < 0) break
                            left -= n
                            if (left < 0) reject()
                            crc.update(buffer, 0, n)
                            if (take) write(buffer, n)
                        }
                        if (left != 0L || (e.hasCrc && crc.value != e.crcValue)) {
                            if (password != null) throw WrongPasswordException(source.name)
                            reject()
                        }
                        if (take) finish()
                    }
                }
            }
            if (dest != null) {
                decode(false)
                if (before != (source.length() to source.lastModified())) reject()
            }
            decode(true)
        } catch (_: org.apache.commons.compress.PasswordRequiredException) {
            throw PasswordRequiredException(source.name)
        }
    }

    override fun begin(name: String, size: Long, packed: Long, time: Long, flags: Int): Boolean {
        val millis = if (tar || single || extended || time == 0L) time else calendar.run {
            clear()
            set(1980 + (time shr 25).toInt(), ((time shr 21).toInt() and 15) - 1,
                (time shr 16).toInt() and 31, (time shr 11).toInt() and 31,
                (time shr 5).toInt() and 63, (time.toInt() and 31) * 2)
            timeInMillis
        }
        return accept(ArchiveEntry(name, flags and 1 != 0, size, packed, millis, flags and 2 != 0, flags and 4 != 0))
    }


    /**
     * Op 103 mode 1 (sync_archive_logic.rs): replay accept()'s pure
     * decisions over the whole ZIP header list in Rust before any entry
     * is streamed. A terminal limit/reject throws here, before a single
     * file is written, at the same entry the streaming sink would stop.
     * Otherwise accept() consumes one planned row per entry and only
     * redoes the filesystem checks/writes. Null/invalid native output,
     * or an entry order that diverges from the header order (encrypted
     * split ZIPs), drops the plan and accept() decides in Kotlin as
     * before; count/names/seen/total are maintained either way, so
     * dropping mid-walk is exact. Native only above the threshold:
     * below it, packing costs more than the decisions it replaces.
     */
    private fun preflightZip(headers: Collection<ArchiveEntry>) {
        if (headers.size < 512 || !NativeTooling.enabled) return
        val mode = when { dest == null && !verify -> 0; verify -> 1; else -> 2 }
        val out = ByteArrayOutputStream()
        fun u32(v: Int) { out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
        fun i64(v: Long) { out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()) }
        fun units(text: String) {
            u32(text.length)
            val buf = ByteBuffer.allocate(text.length * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (c in text) buf.putChar(c)
            out.write(buf.array())
        }
        u32(headers.size)
        out.write(if (selection != null) 1 else 0); out.write(0); out.write(0); out.write(0)
        units(selection?.base ?: "")
        u32(selection?.paths?.size ?: 0)
        selection?.paths?.forEach { units(it) }
        for (e in headers) {
            units(e.path); i64(e.size); i64(e.compressedSize); i64(e.time)
            u32((if (e.isDirectory) 1 else 0) or (if (e.encrypted) 2 else 0) or (if (e.stored) 4 else 0))
        }
        val packet = out.toByteArray()
        if (packet.size > 32 * 1024 * 1024) return
        val raw = NativeTooling.bytes(103, packet, 1, mode) ?: return
        val rows = runCatching { unpackPlan(raw, headers.toList()) }.getOrNull() ?: return
        // Terminal verdicts were validated against the header sequence;
        // throw the same errors accept() would, before streaming starts.
        when (rows.second) {
            1 -> limit()
            2 -> reject()
            else -> plan = ArrayDeque(rows.first)
        }
    }

    /** Returns planned rows to terminal code (0 ok, 1 limit, 2 reject). */
    private fun unpackPlan(raw: ByteArray, headers: List<ArchiveEntry>): Pair<List<PlannedRow>, Int>? {
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        if (raw.size < 48) return null
        val rows = buf.int; val terminal = buf.int; val terminalIndex = buf.int
        val completedPlanned = buf.int; val data = buf.int; val dirs = buf.int
        val skips = buf.int; val listed = buf.int; val totalBytes = buf.long
        val maxDepth = buf.int; val encryptedData = buf.int
        if (rows !in 0..headers.size || terminal !in 0..2 || maxDepth < 0 ||
            listOf(completedPlanned, data, dirs, skips, listed, encryptedData).any { it < 0 } ||
            totalBytes < 0) return null
        if (terminal == 0 && (rows != headers.size || terminalIndex != -1)) return null
        if (terminal != 0 && (rows == 0 || terminalIndex != rows - 1)) return null
        fun units(): String? {
            val n = buf.int
            if (n !in 0..4096 || n > buf.remaining() / 2) return null
            return CharArray(n) { buf.char }.concatToString()
        }
        var dataSeen = 0; var dirsSeen = 0; var skipsSeen = 0; var listedSeen = 0
        var encryptedSeen = 0; var totalSeen = 0L; var depthSeen = 0
        val planned = ArrayList<PlannedRow>(rows)
        repeat(rows) { i ->
            if (buf.remaining() < 16) return null
            val index = buf.int
            val verdict = buf.get().toInt() and 0xff
            val flags = buf.get().toInt() and 0xff
            val depth = buf.short.toInt() and 0xffff
            val size = buf.long
            val clean = units() ?: return null
            val mapped = units() ?: return null
            val header = headers.getOrNull(index) ?: return null
            if (index != i || verdict !in 0..6 || flags and 0xf0 != 0 ||
                size != header.size || (flags and 1 != 0) != header.isDirectory ||
                (flags and 2 != 0) != header.encrypted ||
                (flags and 8 != 0) != mapped.isNotEmpty() ||
                depth != if (clean.isEmpty()) 0 else clean.count { it == '/' } + 1) return null
            if (verdict in 5..6 && i != rows - 1) return null
            when (verdict) {
                0 -> listedSeen++
                1 -> { dataSeen++; if (size > 0) totalSeen += size; if (header.encrypted) encryptedSeen++ }
                2 -> dirsSeen++
                3, 4 -> skipsSeen++
            }
            depthSeen = maxOf(depthSeen, depth)
            planned += PlannedRow(header.path, verdict, clean, mapped)
        }
        if (buf.hasRemaining() || dataSeen != data || dirsSeen != dirs ||
            skipsSeen != skips || listedSeen != listed ||
            encryptedSeen != encryptedData || totalSeen != totalBytes ||
            depthSeen != maxDepth || completedPlanned != data + dirs) return null
        if (terminal != 0 && planned.last().verdict != if (terminal == 1) 5 else 6) return null
        return planned to terminal
    }

    private fun accept(entry: ArchiveEntry): Boolean {
        job?.ensureActive()
        // Consume one op-103 planned row when the walk order still matches
        // the preflighted header order; any divergence drops the plan and
        // this entry is decided by the original Kotlin checks below.
        val planned = plan?.let { queue ->
            val head = queue.firstOrNull()
            if (head == null || head.rawPath != entry.path) { plan = null; null }
            else queue.removeFirst()
        }
        val clean: String
        val plannedMapped: String?
        if (planned != null) {
            names += entry.path.length
            if (++count > MAX_ENTRIES || names > 4_000_000) limit()
            clean = planned.clean
            when (planned.verdict) {
                3 -> return false // empty directory path, ignored
                4 -> { if (!seen.add(clean)) reject(); return false } // unselected
                0, 1, 2 -> if (!seen.add(clean)) reject()
                else -> reject() // terminal verdicts throw in preflightZip
            }
            plannedMapped = planned.mapped.takeIf { it.isNotEmpty() }
        } else {
            val path = entry.path.replace('\\', '/')
            names += path.length
            if (++count > MAX_ENTRIES || names > 4_000_000 || path.length > 4096 || path.count { it == '/' } > 64) limit()
            if (path.startsWith('/') || path.getOrNull(1) == ':' || '\u0000' in path ||
                path.split('/').any { it == ".." } || (entry.size < 0 && !(single && entry.size == -1L))) reject()
            clean = ArchiveTree.normalize(path)
            if (clean.isEmpty() && entry.isDirectory) return false
            if (clean.isEmpty() || !seen.add(clean)) reject()
            plannedMapped = null
        }
        if (dest == null && !verify) {
            entries += entry.copy(path = clean)
            return false
        }
        if (verify) {
            if (planned == null && selection != null && selection.target(clean) == null) return false
            progress(OpProgress.Running(clean, 0, 0, completed, 0))
            if (entry.isDirectory) { completed++; return false }
            startSize(entry.size)
            return true
        }
        val mapped = plannedMapped ?: if (selection == null) clean else selection.target(clean) ?: return false
        val root = requireNotNull(dest)
        val out = to.child(root, mapped)
        if (!contained(root, out) || to.isSymlink(out) ||
            out.canonicalPath in protectedPaths) reject()
        progress(OpProgress.Running(clean, 0, 0, completed, 0))
        if (entry.isDirectory) {
            if (!out.isDirectory && !out.mkdirs()) reject()
            completed++
            return false
        }
        startSize(entry.size)
        val parent = out.parentFile ?: reject()
        if (out.isDirectory || (!parent.isDirectory && !parent.mkdirs()) || !contained(root, parent)) reject()
        if (to === LocalFileAccess && entry.size >= 0 && parent.usableSpace < entry.size) limit()
        val temp = to.child(parent, ".solina-${UUID.randomUUID()}.part")
        if (!temp.createNewFile()) reject()
        previous = if (out.exists()) out.lastModified() to out.length() else null
        part = temp
        target = out
        stream = to.openOutput(temp)
        return true
    }

    private fun startSize(size: Long) {
        if (size > MAX_FILE || size > MAX_TOTAL - total) limit()
        if (size >= 0) total += size
        expected = size
        remaining = size
        written = 0
    }

    override fun checkpoint() { job?.ensureActive() }

    override fun write(data: ByteArray, length: Int) {
        checkpoint()
        if (length < 0 || length > data.size) reject()
        if (expected >= 0) {
            if (length > remaining) reject()
            remaining -= length
        } else {
            if (length > MAX_FILE - written || length > MAX_TOTAL - total) limit()
            total += length
        }
        written += length
        if (!verify) requireNotNull(stream).write(data, 0, length)
    }

    override fun finish() {
        checkpoint()
        if (expected >= 0 && remaining != 0L) reject()
        if (verify) { completed++; return }
        val temp = requireNotNull(part)
        val out = requireNotNull(target)
        val output = requireNotNull(stream)
        output.flush()
        if (output is FileOutputStream) output.fd.sync()
        output.close()
        stream = null
        val actual = if (out.exists()) out.lastModified() to out.length() else null
        if (previous != actual || temp.length() != written ||
            (dest != null && !contained(dest, out)) ||
            to.isSymlink(out) || to.isSymlink(temp) ||
            out.isDirectory || !temp.renameTo(out)) reject()
        part = null
        completed++
    }

    private fun pipe(input: InputStream, crc: Long = -1) {
        val sum = CRC32()
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (crc >= 0) sum.update(buffer, 0, n)
            write(buffer, n)
        }
        if (crc >= 0 && crc != sum.value) reject()
        finish()
    }

    private fun readZip(from: FileAccess, password: CharArray?) {
        val headers = linkedMapOf<String, ArchiveEntry>()
        val channel = if (splitZip.isEmpty()) from.openReadChannel(source)
            else org.apache.commons.compress.archivers.zip.ZipSplitReadOnlySeekableByteChannel.forFiles(*splitZip.toTypedArray())
        channel.use { input -> ZipFile.builder().setSeekableByteChannel(input).get().use { zip ->
            var chars = 0L
            for (e in zip.entries.asSequence()) {
                job?.ensureActive()
                chars += e.name.length
                if (headers.size >= MAX_ENTRIES || chars > 4_000_000) limit()
                if (e.isUnixSymlink || (e.unixMode and 0xf000) !in listOf(0, 0x8000, 0x4000) || e.name in headers) reject()
                headers[e.name] = ArchiveEntry(e.name, e.isDirectory, e.size, e.compressedSize,
                    e.time.coerceAtLeast(0), e.generalPurposeBit.usesEncryption(), e.method == 0)
            }
            preflightZip(headers.values)
            if ((dest == null && !verify) || headers.values.none { it.encrypted }) {
                for (e in zip.entries.asSequence()) {
                    if (accept(headers.getValue(e.name))) zip.getInputStream(e).use { pipe(it, e.crc) }
                }
                return
            }
        } }
        if (password == null) throw PasswordRequiredException(source.name)
        if (splitZip.isNotEmpty()) {
            net.lingala.zip4j.ZipFile(source, password).use { zip ->
                for (e in zip.fileHeaders) {
                    val header = headers.remove(e.fileName) ?: reject()
                    if (accept(header)) {
                        val input = try { zip.getInputStream(e) } catch (_: IOException) { throw WrongPasswordException(source.name) }
                        input.use { pipe(it) } // Zip4j checks CRC or AES authentication at the stream boundary.
                    }
                }
                if (headers.isNotEmpty()) reject()
            }
            return
        }
        var decoded = 0L
        ZipInputStream(from.openInput(source).buffered(), password).use { zip ->
            while (true) {
                val e = try { zip.nextEntry } catch (_: IOException) { throw WrongPasswordException(source.name) } ?: break
                val header = headers.remove(e.fileName) ?: reject()
                val selected = accept(header)
                var left = header.size
                if (left > MAX_FILE || left > MAX_TOTAL - decoded) limit()
                decoded += left
                while (true) {
                    job?.ensureActive()
                    val n = try { zip.read(buffer) } catch (_: IOException) { throw WrongPasswordException(source.name) }
                    if (n < 0) break
                    left -= n
                    if (left < 0) reject()
                    if (selected) write(buffer, n)
                }
                if (left != 0L) reject()
                if (selected) finish()
            }
            if (headers.isNotEmpty()) reject()
        }
    }

    private fun readSingle(from: FileAccess) {
        val name = source.name.substringBeforeLast('.', "").ifEmpty { "${source.name}.out" }
        if (!accept(ArchiveEntry(name, false, -1, source.length()))) return
        from.openInput(source).buffered().use { raw ->
            decompress(source.name.lowercase(), raw).use { pipe(it) }
        }
    }

    private fun readTar(from: FileAccess) {
        // Check the physical TAR records and codec trailer before any output.
        // This also bounds extension headers before Commons expands them.
        val before = source.lastModified() to source.length()
        from.openInput(source).buffered().use { raw ->
            decompress(source.name.lowercase(), raw).use { preflightTar(it) }
        }
        if (before != (source.lastModified() to source.length())) reject()
        from.openInput(source).buffered().use { raw ->
            TarArchiveInputStream(decompress(source.name.lowercase(), raw)).use { tar ->
                var scanned = 0L
                while (true) {
                    checkpoint()
                    val e = tar.nextEntry ?: break
                    if (!e.isCheckSumOK || e.isLink || e.isSymbolicLink || e.isSparse || (!e.isDirectory && !e.isFile)) reject()
                    if (e.size < 0 || e.size > MAX_TOTAL - scanned) limit()
                    scanned += e.size
                    if (accept(ArchiveEntry(e.name, e.isDirectory, e.size, time = e.modTime.time))) pipe(tar)
                    else while (tar.read(buffer) >= 0) checkpoint()
                }
            }
        }
        if (before != (source.lastModified() to source.length())) reject()
    }

    private fun preflightTar(input: InputStream) {
        val block = ByteArray(512)
        val data = DataInputStream(input)
        var scanned = 0L
        var physical = 0L
        var records = 0
        var paxSize: Long? = null
        while (true) {
            checkpoint()
            data.readFully(block)
            physical += 512
            if (block.all { it == 0.toByte() }) {
                if (paxSize != null) reject()
                data.readFully(block)
                if (block.any { it != 0.toByte() }) reject()
                physical += 512
                while (true) {
                    checkpoint()
                    val n = data.read(buffer)
                    if (n < 0) return
                    physical += n
                    if (physical > MAX_TOTAL + (256L shl 20) || (0 until n).any { buffer[it] != 0.toByte() }) reject()
                }
            }
            if (++records > MAX_ENTRIES * 2) limit()
            val e = org.apache.commons.compress.archivers.tar.TarArchiveEntry(block)
            if (!e.isCheckSumOK || e.isLink || e.isSymbolicLink || e.isSparse) reject()
            val size = e.size
            val extension = e.isGNULongNameEntry || e.isPaxHeader || e.isGlobalPaxHeader
            if (size < 0 || (extension && size > 65536) || (!extension && (!e.isDirectory && !e.isFile))) reject()
            if (!extension) {
                if (paxSize != null && paxSize != size) reject()
                paxSize = null
                if (size > MAX_TOTAL - scanned || (e.isDirectory && size != 0L)) limit()
                scanned += size
            }
            val padded = (size + 511) and 511L.inv()
            physical += padded
            if (physical > MAX_TOTAL + (256L shl 20)) limit()
            var left = padded
            if (e.isPaxHeader || e.isGlobalPaxHeader) {
                data.readFully(buffer, 0, size.toInt())
                var at = 0
                while (at < size) {
                    val space = (at until size.toInt()).firstOrNull { buffer[it] == 32.toByte() } ?: reject()
                    val length = String(buffer, at, space - at, Charsets.US_ASCII).toIntOrNull() ?: reject()
                    if (length <= space - at + 2 || length > size - at || buffer[at + length - 1] != 10.toByte()) reject()
                    val end = at + length - 1
                    val eq = (space + 1 until end).firstOrNull { buffer[it] == 61.toByte() } ?: reject()
                    val key = String(buffer, space + 1, eq - space - 1, Charsets.UTF_8)
                    if (key.startsWith("GNU.sparse.") || key == "SCHILY.realsize") reject()
                    if (key == "size") {
                        if (e.isGlobalPaxHeader || paxSize != null) reject()
                        paxSize = String(buffer, eq + 1, end - eq - 1, Charsets.US_ASCII).toLongOrNull() ?: reject()
                    }
                    at += length
                }
                left -= size
            }
            while (left > 0) {
                checkpoint()
                val n = minOf(left, buffer.size.toLong()).toInt()
                data.readFully(buffer, 0, n)
                left -= n
            }
        }
    }

    private fun decompress(name: String, input: InputStream): InputStream = when {
        name.endsWith(".gz") || name.endsWith(".tgz") -> GzipCompressorInputStream.builder().setInputStream(input).setDecompressConcatenated(true).get()
        name.endsWith(".bz2") || name.endsWith(".tbz2") -> BZip2CompressorInputStream(input, true)
        name.endsWith(".xz") || name.endsWith(".txz") -> XZCompressorInputStream.builder().setInputStream(input).setDecompressConcatenated(true).setMemoryLimitKiB(65536).get()
        name.endsWith(".zst") || name.endsWith(".zstd") -> ZstdInputStream(input).setLongMax(25)
        name.endsWith(".lz4") -> FramedLZ4CompressorInputStream(input, true)
        else -> input
    }
}
