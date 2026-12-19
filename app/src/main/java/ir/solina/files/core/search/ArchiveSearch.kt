package ir.solina.files.core.search

import ir.solina.files.core.archive.ArchiveReader
import ir.solina.files.core.archive.ArchiveVolumes
import ir.solina.files.core.archive.SevenZKeys
import ir.solina.files.core.nativebridge.NativeBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream

/**
 * Batch A1: search inside archives.
 *
 * Iterates ZIP, TAR and 7z entries with one open archive and matches entry
 * names against the query, then reads text entry contents (ZIP/7z/TAR) for
 * content matches. RAR and single-file compressed entries are name-matched
 * only. Entry contents are capped so one huge archive cannot stall a search,
 * and nested archives are not recursed into.
 */
object ArchiveSearch {

    private const val MAX_ENTRY_BYTES = 8L * 1024 * 1024
    private const val MAX_LINES_PER_ENTRY = 5000
    private const val MAX_ENTRIES_SCANNED = 2000
    private const val BINARY_SNIFF_BYTES = 8000
    private const val PREVIEW_MAX = 200

    private val tarballSuffixes = listOf(".tar.gz", ".tgz", ".tar.bz2", ".tbz2", ".tar.xz", ".txz", ".tar.zst", ".tar.zstd", ".tar.lz4", ".tar")

    data class EntryText(val text: String, val truncated: Boolean)

    private const val MAX_ARCHIVE_BYTES = 64L * 1024 * 1024

    // Count decompressed bytes, including skips performed by the TAR decoder.
    private class Limited(
        private val source: InputStream,
        var left: Long,
        private val context: kotlin.coroutines.CoroutineContext,
    ) : InputStream() {
        override fun read(): Int {
            context.ensureActive()
            if (left <= 0) return -1
            return source.read().also { if (it >= 0) left-- }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            context.ensureActive()
            if (left <= 0) return -1
            return source.read(b, off, minOf(left, len.toLong()).toInt()).also { if (it > 0) left -= it }
        }
    }

    suspend fun searchArchive(
        file: File, query: SearchQuery, nameRegex: Regex?, native: Boolean,
    ): List<ArchiveHit> {
        val wantName = query.namePattern.isNotBlank()
        val regex = if (query.contentRegex && query.content.isNotBlank()) {
            val opts = if (query.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
            runCatching { Regex(query.content, opts) }.getOrNull()
        } else null
        val wantText = query.content.isNotBlank() && (!query.contentRegex || regex != null)
        if ((!wantName && !wantText) || query.maxHitsPerFile <= 0) return emptyList()
        val flags = NativeSearch.nameFlags(query, nameRegex)
        val out = ArrayList<ArchiveHit>()
        val context = currentCoroutineContext()
        var budget = MAX_ARCHIVE_BYTES
        var scanned = 0
        fun more() = scanned < MAX_ENTRIES_SCANNED && out.size < query.maxHitsPerFile

        fun visit(path: String, size: Long): Boolean {
            context.ensureActive()
            scanned++
            if (wantName) {
                val match = if (native && flags != 0) NativeBridge.archiveName(path, query.pattern, flags, query.caseSensitive) else null
                if (match ?: matchesEntryName(path, query, nameRegex)) out += ArchiveHit(path, 0, 0, "")
            }
            return wantText && out.size < query.maxHitsPerFile && budget > 0 &&
                size != 0L && size <= minOf(MAX_ENTRY_BYTES, budget)
        }

        suspend fun read(path: String, source: InputStream) {
            val cap = minOf(budget, MAX_ENTRY_BYTES)
            val limited = Limited(source, cap, context)
            val input = limited.buffered(8192)
            val remaining = query.maxHitsPerFile - out.size
            try {
                if (native) {
                    // Replay the same entry for JVM-only patterns without reopening the archive.
                    input.mark(cap.toInt() + 1)
                    val hits = NativeSearch.content(path, query.copy(maxHitsPerFile = remaining), input)
                    if (hits != null) {
                        for (hit in hits) out += ArchiveHit(path, hit.line, hit.column, hit.preview)
                        return
                    }
                    input.reset()
                }
                input.mark(BINARY_SNIFF_BYTES + 1)
                val sniff = ByteArray(BINARY_SNIFF_BYTES)
                val n = input.read(sniff)
                if ((0 until n).any { sniff[it] == 0.toByte() }) return
                input.reset()
                val reader = input.bufferedReader(Charsets.UTF_8)
                for (lineNo in 1..MAX_LINES_PER_ENTRY) {
                    context.ensureActive()
                    val line = reader.readLine() ?: break
                    val col = if (regex != null) regex.find(line)?.range?.first ?: -1
                        else line.indexOf(query.content, ignoreCase = !query.caseSensitive)
                    if (col >= 0) {
                        out += ArchiveHit(path, lineNo, col, line.trim().take(PREVIEW_MAX))
                        if (out.size >= query.maxHitsPerFile) break
                    }
                }
            } finally {
                budget -= cap - limited.left
            }
        }

        val name = file.name.lowercase()
        try {
            context.ensureActive()
            when {
                ArchiveReader.isZip(name) && !ArchiveVolumes.isVolume(file) -> {
                    org.apache.commons.compress.archivers.zip.ZipFile.builder().setFile(file).get().use { zip ->
                        val entries = zip.entries
                        while (more() && entries.hasMoreElements()) {
                            context.ensureActive()
                            val entry = entries.nextElement()
                            if (!entry.isDirectory && visit(entry.name, entry.size) && zip.canReadEntryData(entry)) {
                                try {
                                    zip.getInputStream(entry).use { read(entry.name, it) }
                                } catch (_: java.io.IOException) {
                                    // Other ZIP entries are independently readable.
                                }
                            }
                        }
                    }
                }
                tarballSuffixes.any { name.endsWith(it) } -> file.inputStream().buffered().use { raw ->
                    decompress(name, raw).use { decoded ->
                        TarArchiveInputStream(Limited(decoded, MAX_ARCHIVE_BYTES, context)).use { tar ->
                            while (more()) {
                                context.ensureActive()
                                val entry = tar.nextEntry ?: break
                                if (!entry.isDirectory && visit(entry.name, entry.size) && entry.isFile) read(entry.name, tar)
                            }
                        }
                    }
                }
                name.endsWith(".7z") -> try {
                    SevenZFile.builder().setFile(file).get().use { seven ->
                        var remaining = MAX_ARCHIVE_BYTES
                        val source = object : InputStream() {
                            override fun read(): Int = seven.read()
                            override fun read(b: ByteArray, off: Int, len: Int) = seven.read(b, off, len)
                        }
                        val metadata = seven.entries.iterator()
                        while (more()) {
                            context.ensureActive()
                            val entry = if (wantText) seven.nextEntry ?: break
                                else if (metadata.hasNext()) metadata.next() else break
                            if (entry.isDirectory) continue
                            if (wantText) {
                                if (entry.size < 0 || entry.size > remaining) break
                                remaining -= entry.size
                            }
                            val path = entry.name ?: continue
                            if (visit(path, entry.size)) read(path, source)
                        }
                    }
                } finally {
                    SevenZKeys.clear()
                }
                else -> for (entry in ArchiveReader.list(file)) {
                    if (!more()) break
                    if (!entry.isDirectory) visit(entry.path, entry.size)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Unreadable or truncated archive. Keep complete hits already found.
        }
        return out
    }

    private fun matchesEntryName(entryPath: String, query: SearchQuery, nameRegex: Regex?): Boolean {
        val name = entryPath.substringAfterLast('/')
        return SearchEngine.matchesName(name, query, nameRegex) ||
            SearchEngine.matchesName(entryPath, query, nameRegex)
    }

    /** Reads one archive entry as text (ZIP/7z/TAR), or null when it is missing, binary or unreadable. */
    fun readArchiveEntryText(file: File, entryPath: String, maxBytes: Long = 256 * 1024): EntryText? {
        val stream = runCatching { openEntryStream(file, entryPath) }.getOrNull() ?: return null
        return try {
            stream.buffered().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0L
                var truncated = false
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (total + n > maxBytes) {
                        out.write(buf, 0, (maxBytes - total).toInt())
                        truncated = true
                        break
                    }
                    out.write(buf, 0, n)
                    total += n
                }
                val bytes = out.toByteArray()
                if (bytes.take(minOf(bytes.size, BINARY_SNIFF_BYTES)).any { it == 0.toByte() }) return null
                EntryText(String(bytes, Charsets.UTF_8), truncated)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Opens a stream for one entry. RAR and single-file compressed entries are not supported here. */
    private fun openEntryStream(file: File, entryPath: String): InputStream? {
        val name = file.name.lowercase()
        return when {
            ArchiveReader.isZip(name) -> openZipEntry(file, entryPath)
            name.endsWith(".7z") -> openSevenZEntry(file, entryPath)
            tarballSuffixes.any { name.endsWith(it) } -> openTarEntry(file, entryPath)
            else -> null
        }
    }

    private fun openZipEntry(file: File, entryPath: String): InputStream? {
        val zip = java.util.zip.ZipFile(file)
        val entry = zip.getEntry(entryPath) ?: run { zip.close(); return null }
        val inner = zip.getInputStream(entry)
        return object : InputStream() {
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
            override fun close() {
                runCatching { inner.close() }
                zip.close()
            }
        }
    }

    private fun openSevenZEntry(file: File, entryPath: String): InputStream? {
        val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
        val sevenZ = SevenZFile.builder().setSeekableByteChannel(channel).get()
        try {
            var entry = sevenZ.nextEntry
            while (entry != null) {
                if (entry.name == entryPath && !entry.isDirectory) {
                    return object : InputStream() {
                        override fun read(): Int {
                            val buf = ByteArray(1)
                            val n = sevenZ.read(buf, 0, 1)
                            return if (n < 0) -1 else buf[0].toInt() and 0xff
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int = sevenZ.read(b, off, len)

                        override fun close() {
                            runCatching { sevenZ.close() }
                            runCatching { channel.close() }
                        }
                    }
                }
                entry = sevenZ.nextEntry
            }
        } catch (_: Exception) {
            // Fall through to close below.
        }
        runCatching { sevenZ.close() }
        runCatching { channel.close() }
        return null
    }

    private fun openTarEntry(file: File, entryPath: String): InputStream? {
        val name = file.name.lowercase()
        val tar = TarArchiveInputStream(decompress(name, file.inputStream().buffered()))
        try {
            var entry = tar.nextEntry
            while (entry != null) {
                if (entry.name == entryPath && !entry.isDirectory) {
                    return object : InputStream() {
                        override fun read(): Int = tar.read()
                        override fun read(b: ByteArray, off: Int, len: Int): Int = tar.read(b, off, len)
                        override fun close() = runCatching { tar.close() }.let { }
                    }
                }
                entry = tar.nextEntry
            }
        } catch (_: Exception) {
            // Fall through to close below.
        }
        runCatching { tar.close() }
        return null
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
