package ir.solina.files.core.search

import androidx.test.platform.app.InstrumentationRegistry
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Test

class ArchiveSearchTest {
    private val path = "docs/كتاب۱۲.txt"
    private val entries = linkedMapOf(
        "binary" to byteArrayOf(0, 104, 105, 116),
        path to "first\r\n😀 hit\nhit".toByteArray(),
        "late" to ("x\n".repeat(5000) + "hit").toByteArray(),
        "last" to "hit".toByteArray(),
    )

    private fun fixture(file: File) {
        when (file.extension) {
            "zip" -> ZipOutputStream(file.outputStream()).use { zip ->
                for ((name, data) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(data)
                    zip.closeEntry()
                }
            }
            "7z" -> SevenZOutputFile(file).use { seven ->
                for ((path, bytes) in entries) {
                    seven.putArchiveEntry(SevenZArchiveEntry().apply { name = path })
                    seven.write(bytes)
                    seven.closeArchiveEntry()
                }
            }
            else -> file.outputStream().use { raw ->
                TarArchiveOutputStream(if (file.extension == "gz") GZIPOutputStream(raw) else raw, "UTF-8").use { tar ->
                    for ((name, data) in entries) {
                        tar.putArchiveEntry(TarArchiveEntry(name).apply { size = data.size.toLong() })
                        tar.write(data)
                        tar.closeArchiveEntry()
                    }
                }
            }
        }
    }

    @Test fun archiveLimitsAndCancellation() = runBlocking {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("limits", ".zip", dir)
        val q = SearchQuery(dir.path, content = "hit", searchArchives = true)
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("oversized"))
                zip.write("hit".toByteArray())
                val block = ByteArray(32768) { 97 }
                repeat(256) { zip.write(block) }
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("ok"))
                zip.write("hit".toByteArray())
                zip.closeEntry()
            }
            for (native in listOf(true, false)) {
                check(ArchiveSearch.searchArchive(file, q, null, native) == listOf(ArchiveHit("ok", 1, 0, "hit")))
            }
            val cancelled = object : java.io.InputStream() {
                override fun read(): Int = throw kotlinx.coroutines.CancellationException("stop")
            }
            try {
                NativeSearch.content("stop", q, cancelled)
                error("Cancellation lost")
            } catch (_: kotlinx.coroutines.CancellationException) {
                // A failed JNI callback must propagate cancellation, not request a retry.
            }
            file.writeText("broken")
            check(ArchiveSearch.searchArchive(file, q, null, true).isEmpty())
        } finally {
            check(file.delete())
        }
    }

    @Test fun archiveParity() = runBlocking {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = File(dir, "archive-${java.util.UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val q = SearchQuery(root.path, namePattern = "کتاب12.*", persianNames = true,
                content = "hit", searchArchives = true)
            val expected = listOf(ArchiveHit(path,0,0,""), ArchiveHit(path,2,3,"😀 hit"),
                ArchiveHit(path,3,0,"hit"), ArchiveHit("last",1,0,"hit"))
            check(NativeBridge.archiveName(path, q.pattern, 10, false) == true)
            check(NativeSearch.content(path, q, entries.getValue(path).inputStream())?.first() == ContentHit(2,3,"😀 hit"))
            for (ext in listOf("zip","tar","tar.gz","7z")) {
                val file = File(root, "sample.$ext")
                fixture(file)
                for (native in listOf(true, false)) {
                    suspend fun hits(query: SearchQuery) = ArchiveSearch.searchArchive(
                        file, query, SearchEngine.compileNameRegex(query), native)
                    val actual = hits(q)
                    check(actual == expected) { "$ext native=$native $actual" }
                    check(hits(q.copy(maxHitsPerFile = 2)) == expected.take(2))
                    check(hits(q.copy(content = "")) == expected.take(1))
                    check(hits(q.copy(contentRegex = true, content = "(?<= )hit")) == expected.take(2))
                }
            }
            val results = SearchEngine.search(q, true).toList().filterIsInstance<SearchEvent.Found>()
            check(results.size == 4 && results.all { it.result.archiveHits == expected })
        } finally {
            check(root.deleteRecursively())
        }
    }
}
