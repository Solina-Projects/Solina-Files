package ir.solina.files.core.archive

import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.ArchiveSink
import ir.solina.files.core.nativebridge.NativeBridge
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
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream

/** One bounded sink for native and compatibility codecs. Only finish() publishes a file. */
internal class ArchiveWalk private constructor(
    private val source: File, private val tar: Boolean, private val dest: File?,
    private val to: FileAccess, private val selection: ArchiveSelection?,
    private val job: Job?, private val progress: (OpProgress.Running) -> Unit,
) : ArchiveSink {
    companion object {
        const val MAX_ENTRIES = 50_000
        const val MAX_FILE = 4L shl 30
        const val MAX_TOTAL = 8L shl 30
        fun index(file: File, from: FileAccess, tar: Boolean, native: Boolean = BuildConfig.NATIVE_UNPACK): List<ArchiveEntry> {
            val walk = ArchiveWalk(file, tar, null, LocalFileAccess, null, null) {}
            walk.read(from, null, native)
            return walk.entries
        }

        fun extract(file: File, from: FileAccess, tar: Boolean, dest: File, to: FileAccess,
                    password: CharArray?, selection: ArchiveSelection?, job: Job?,
                    native: Boolean = BuildConfig.NATIVE_UNPACK, progress: (OpProgress.Running) -> Unit): Int {
            val walk = ArchiveWalk(file, tar, dest, to, selection, job, progress)
            walk.read(from, password, native)
            return walk.completed
        }
    }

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
    private val calendar = Calendar.getInstance()
    private val buffer by lazy { ByteArray(65536) }

    private fun reject(): Nothing = throw IOException(tr(R.string.archive_unsafe_or_damaged))
    private fun limit(): Nothing = throw IOException(tr(R.string.archive_unpack_limit))

    private fun read(from: FileAccess, password: CharArray?, native: Boolean) {
        try {
            if (dest != null && (!dest.isDirectory || to.isSymlink(dest) || dest.canonicalPath != dest.absolutePath)) reject()
            if (native && from === LocalFileAccess && (!tar || source.name.endsWith(".tar", true))) {
                when (NativeBridge.tryArchive(source.absolutePath, tar, dest != null, this)) {
                    1 -> return
                    0 -> if (count != 0) reject()
                    else -> reject()
                }
            }
            if (tar) readTar(from) else readZip(from, password)
        } finally {
            try { stream?.close() } finally { part?.delete() }
        }
    }

    override fun begin(name: String, size: Long, packed: Long, time: Long, flags: Int): Boolean {
        val millis = if (tar || time == 0L) time else calendar.run {
            clear()
            set(1980 + (time shr 25).toInt(), ((time shr 21).toInt() and 15) - 1,
                (time shr 16).toInt() and 31, (time shr 11).toInt() and 31,
                (time shr 5).toInt() and 63, (time.toInt() and 31) * 2)
            timeInMillis
        }
        return accept(ArchiveEntry(name, flags and 1 != 0, size, packed, millis, flags and 2 != 0, flags and 4 != 0))
    }

    private fun accept(entry: ArchiveEntry): Boolean {
        job?.ensureActive()
        val path = entry.path.replace('\\', '/')
        names += path.length
        if (++count > MAX_ENTRIES || names > 4_000_000 || path.length > 4096 || path.count { it == '/' } > 64) limit()
        if (path.startsWith('/') || path.getOrNull(1) == ':' || '\u0000' in path ||
            path.split('/').any { it == ".." } || entry.size < 0) reject()
        val clean = ArchiveTree.normalize(path)
        if (clean.isEmpty() && entry.isDirectory) return false
        if (clean.isEmpty() || !seen.add(clean)) reject()
        if (dest == null) {
            entries += entry.copy(path = clean)
            return false
        }
        val mapped = if (selection == null) clean else selection.target(clean) ?: return false
        val out = to.child(dest, mapped)
        if (out.canonicalPath != out.absolutePath || to.isSymlink(out) ||
            !out.absolutePath.startsWith(dest.absolutePath.trimEnd('/') + "/") ||
            out.canonicalPath == source.canonicalPath) reject()
        progress(OpProgress.Running(clean, 0, 0, completed, 0))
        if (entry.isDirectory) {
            if (!out.isDirectory && !out.mkdirs()) reject()
            completed++
            return false
        }
        if (entry.size > MAX_FILE || entry.size > MAX_TOTAL - total) limit()
        total += entry.size
        val parent = out.parentFile ?: reject()
        if (out.isDirectory || (!parent.isDirectory && !parent.mkdirs()) || parent.canonicalPath != parent.absolutePath) reject()
        if (to === LocalFileAccess && parent.usableSpace < entry.size) limit()
        val temp = to.child(parent, ".solina-${UUID.randomUUID()}.part")
        if (!temp.createNewFile()) reject()
        previous = if (out.exists()) out.lastModified() to out.length() else null
        expected = entry.size
        part = temp
        target = out
        remaining = entry.size
        stream = to.openOutput(temp)
        return true
    }

    override fun write(data: ByteArray, length: Int) {
        job?.ensureActive()
        if (length < 0 || length > remaining) reject()
        requireNotNull(stream).write(data, 0, length)
        remaining -= length
    }

    override fun finish() {
        job?.ensureActive()
        val temp = requireNotNull(part)
        val out = requireNotNull(target)
        val output = requireNotNull(stream)
        if (remaining != 0L) reject()
        output.flush()
        if (output is FileOutputStream) output.fd.sync()
        output.close()
        stream = null
        val actual = if (out.exists()) out.lastModified() to out.length() else null
        if (previous != actual || temp.length() != expected || out.canonicalPath != out.absolutePath ||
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
        ZipFile.builder().setSeekableByteChannel(from.openReadChannel(source)).get().use { zip ->
            var chars = 0L
            for (e in zip.entries.asSequence()) {
                job?.ensureActive()
                chars += e.name.length
                if (headers.size >= MAX_ENTRIES || chars > 4_000_000) limit()
                if (e.isUnixSymlink || e.name in headers) reject()
                headers[e.name] = ArchiveEntry(e.name, e.isDirectory, e.size, e.compressedSize,
                    e.time.coerceAtLeast(0), e.generalPurposeBit.usesEncryption(), e.method == 0)
            }
            if (dest == null || headers.values.none { it.encrypted }) {
                for (e in zip.entries.asSequence()) {
                    if (accept(headers.getValue(e.name))) zip.getInputStream(e).use { pipe(it, e.crc) }
                }
                return
            }
        }
        if (password == null) throw PasswordRequiredException(source.name)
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

    private fun readTar(from: FileAccess) {
        from.openInput(source).buffered().use { raw ->
            TarArchiveInputStream(decompress(source.name.lowercase(), raw)).use { tar ->
                var scanned = 0L
                while (true) {
                    val e = tar.nextEntry ?: break
                    if (e.isLink || e.isSymbolicLink || e.isSparse || (!e.isDirectory && !e.isFile)) reject()
                    if (e.size < 0 || e.size > MAX_TOTAL - scanned) limit()
                    scanned += e.size
                    if (accept(ArchiveEntry(e.name, e.isDirectory, e.size, time = e.modTime.time))) pipe(tar)
                }
            }
        }
    }

    private fun decompress(name: String, input: InputStream): InputStream = when {
        name.endsWith(".gz") || name.endsWith(".tgz") -> GzipCompressorInputStream(input)
        name.endsWith(".bz2") || name.endsWith(".tbz2") -> BZip2CompressorInputStream(input)
        name.endsWith(".xz") || name.endsWith(".txz") -> XZCompressorInputStream(input)
        name.endsWith(".zst") || name.endsWith(".zstd") -> ZstdCompressorInputStream(input)
        name.endsWith(".lz4") -> FramedLZ4CompressorInputStream(input)
        else -> input
    }
}
