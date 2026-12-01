package ir.solina.files.core.search

import ir.solina.files.core.archive.ArchiveReader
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
 * Lists entries with [ArchiveReader] (ZIP/7z/RAR/TAR/…) and matches entry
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

    fun searchArchive(file: File, query: SearchQuery, nameRegex: Regex?): List<ArchiveHit> {
        val wantName = query.namePattern.isNotBlank()
        val wantContent = query.content.isNotBlank()
        if (!wantName && !wantContent) return emptyList()
        val entries = runCatching { ArchiveReader.list(file) }.getOrNull() ?: return emptyList()
        val out = ArrayList<ArchiveHit>()
        var scanned = 0
        for (entry in entries) {
            if (entry.isDirectory) continue
            if (scanned++ >= MAX_ENTRIES_SCANNED) break
            if (out.size >= query.maxHitsPerFile) break
            if (wantName && matchesEntryName(entry.path, query, nameRegex)) {
                // line 0 marks a name match (see ArchiveHit).
                out += ArchiveHit(entry.path, line = 0, column = 0, preview = "")
            }
            if (wantContent && entry.size != 0L && (entry.size < 0 || entry.size <= MAX_ENTRY_BYTES)) {
                out += searchEntryContent(file, entry.path, query)
            }
            if (out.size >= query.maxHitsPerFile) break
        }
        return out.take(query.maxHitsPerFile)
    }

    private fun matchesEntryName(entryPath: String, query: SearchQuery, nameRegex: Regex?): Boolean {
        val name = entryPath.substringAfterLast('/')
        return SearchEngine.matchesName(name, query, nameRegex) ||
            SearchEngine.matchesName(entryPath, query, nameRegex)
    }

    fun searchEntryContent(file: File, entryPath: String, query: SearchQuery): List<ArchiveHit> {
        if (query.content.isBlank()) return emptyList()
        val stream = runCatching { openEntryStream(file, entryPath) }.getOrNull() ?: return emptyList()
        return try {
            stream.buffered().use { input ->
                input.mark(BINARY_SNIFF_BYTES + 1)
                val sniff = ByteArray(BINARY_SNIFF_BYTES)
                val n = input.read(sniff)
                if (n > 0 && sniff.take(n).any { it == 0.toByte() }) return emptyList()
                input.reset()
                val opts = if (query.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
                val regex = if (query.contentRegex) runCatching { Regex(query.content, opts) }.getOrNull() else null
                if (query.contentRegex && regex == null) return emptyList()
                val hits = ArrayList<ArchiveHit>()
                var bytesRead = 0L
                var lineNo = 0
                for (line in input.bufferedReader(Charsets.UTF_8).lineSequence()) {
                    lineNo++
                    if (lineNo > MAX_LINES_PER_ENTRY) break
                    bytesRead += line.length
                    if (bytesRead > MAX_ENTRY_BYTES) break
                    val col = if (regex != null) {
                        regex.find(line)?.range?.first ?: -1
                    } else {
                        line.indexOf(query.content, ignoreCase = !query.caseSensitive)
                    }
                    if (col >= 0) {
                        hits += ArchiveHit(entryPath, lineNo, col, line.trim().take(PREVIEW_MAX))
                        if (hits.size >= query.maxHitsPerFile) break
                    }
                }
                hits
            }
        } catch (_: Exception) {
            emptyList()
        }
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
