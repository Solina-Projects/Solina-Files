package ir.solina.files.core.archive

import android.system.Os
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.nativebridge.ArchiveSink
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveWalkTest {
    @get:Rule val temp = TemporaryFolder()
    private val payload = ByteArray(170001) { it.toByte() }
    private val names = listOf("skip", "پوشه/داده", "پوشه/empty/")
    private val selection = ArchiveSelection(setOf(names[1]), "پوشه")

    private fun archive(type: String): File {
        val file = temp.newFile("test.$type")
        if (type == "zip") {
            ZipOutputStream(file.outputStream()).use { out ->
                for (name in names) {
                    out.putNextEntry(ZipEntry(name))
                    if (!name.endsWith('/')) out.write(payload)
                    out.closeEntry()
                }
            }
        } else {
            val stream = if (type == "tar") file.outputStream() else GZIPOutputStream(file.outputStream())
            TarArchiveOutputStream(stream).use { out ->
                for (name in names) {
                    val entry = TarArchiveEntry(name)
                    if (!entry.isDirectory) entry.size = payload.size.toLong()
                    out.putArchiveEntry(entry)
                    if (!entry.isDirectory) out.write(payload)
                    out.closeArchiveEntry()
                }
            }
        }
        return file
    }

    @Test fun nativeHeadersAndSelectedBytes() = runBlocking {
        for (type in listOf("zip","tar","tar.gz")) {
            val file = archive(type)
            if (type != "tar.gz") {
                val headers = mutableListOf<String>()
                val sink = object : ArchiveSink {
                    override fun begin(name: String, size: Long, packed: Long, time: Long, flags: Int): Boolean {
                        headers += name
                        return false
                    }
                    override fun write(data: ByteArray, length: Int) = fail()
                    override fun finish() = fail()
                }
                assertEquals(1, NativeBridge.tryArchive(file.path, type == "tar", false, sink))
                assertEquals(names, headers)
            }
            val index = ArchiveReader.list(file)
            assertEquals(names.map { it.trimEnd('/') }, index.map { it.path })
            val dest = temp.newFolder()
            val result = ArchiveManager.extract(file.path, dest.path, selection = selection).last() as OpProgress.Finished
            assertEquals(1, result.okCount)
            assertEquals(listOf("داده"), dest.list()!!.toList())
            assertArrayEquals(payload, dest.resolve("داده").readBytes())
            val fallback = temp.newFolder()
            assertEquals(1, ArchiveWalk.extract(file, LocalFileAccess, type != "zip", fallback,
                LocalFileAccess, null, selection, null, false) {})
            assertArrayEquals(payload, fallback.resolve("داده").readBytes())
        }
    }

    // Android cacheDir lives under the /data/user/0 symlink, so an archive
    // entry opened into the cache has a symlinked ancestor. That must not
    // be rejected as traversal (it broke install-from-zip on device).
    @Test fun symlinkedAncestorDestExtracts() = runBlocking {
        val zip = temp.newFile("artifact.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("app.apk")); out.write(payload); out.closeEntry()
        }
        val real = temp.newFolder("real")
        val link = temp.root.resolve("link")
        Os.symlink(real.path, link.path)
        val dest = link.resolve("cache").apply { mkdirs() }
        val result = ArchiveManager.extract(zip.path, dest.path,
            selection = ArchiveSelection(setOf("app.apk"))).last() as OpProgress.Finished
        assertEquals(1, result.okCount)
        assertArrayEquals(payload, dest.resolve("app.apk").readBytes())
    }

    @Test fun unsafeAndDuplicatePathsAreRejected() {
        for (names in listOf(listOf("../escape"), listOf("/outside"), listOf("a\\..\\b"), listOf("a/b","a/./b"))) {
            val f = temp.newFile()
            ZipOutputStream(f.outputStream()).use { zip ->
                for (name in names) { zip.putNextEntry(ZipEntry(name)); zip.closeEntry() }
            }
            for (native in listOf(true,false)) {
                assertThrows(IOException::class.java) { ArchiveWalk.index(f, LocalFileAccess, false, native) }
            }
        }
    }

    @Test fun encryptedZipKeepsPasswordSupport() {
        val zip = temp.root.resolve("locked.zip")
        val password = "test fixture".toCharArray()
        val src = temp.newFile("secret.txt").apply { writeText("content") }
        net.lingala.zip4j.ZipFile(zip, password).use { writer ->
            writer.addFile(src, net.lingala.zip4j.model.ZipParameters().apply {
                isEncryptFiles = true
                encryptionMethod = net.lingala.zip4j.model.enums.EncryptionMethod.AES
            })
        }
        assertTrue(ArchiveReader.list(zip).single().encrypted)
        val dest = temp.newFolder()
        assertThrows(PasswordRequiredException::class.java) {
            ArchiveWalk.extract(zip, LocalFileAccess, false, dest, LocalFileAccess, null, null, null) {}
        }
        assertEquals(1, ArchiveWalk.extract(zip, LocalFileAccess, false, dest, LocalFileAccess, password, null, null) {})
        assertEquals("content", dest.resolve("secret.txt").readText())
    }

    @Test fun tarLinksAndOversizedHeadersCannotPublish() {
        for (link in listOf(true, false)) {
            val file = temp.newFile()
            val header = if (link) TarArchiveEntry("link", '2'.code.toByte()).apply { linkName = "outside" }
                else TarArchiveEntry("huge").apply { size = ArchiveWalk.MAX_FILE + 1 }
            val block = ByteArray(512)
            header.writeEntryHeader(block)
            file.writeBytes(block)
            for (native in listOf(true, false)) {
                val dest = temp.newFolder()
                assertThrows(IOException::class.java) {
                    ArchiveWalk.extract(file, LocalFileAccess, true, dest, LocalFileAccess, null, null, null, native) {}
                }
                assertTrue(dest.list()!!.isEmpty())
            }
        }
    }

    @Test fun brokenCrcNeverReplacesTarget() {
        val zip = archive("zip")
        val bytes = zip.readBytes()
        val central = (0..bytes.size-4).first { bytes[it]==80.toByte() && bytes[it+1]==75.toByte() &&
            bytes[it+2]==1.toByte() && bytes[it+3]==2.toByte() }
        bytes[central+16] = (bytes[central+16].toInt() xor 1).toByte()
        zip.writeBytes(bytes)
        for (native in listOf(true,false)) {
            val dest = temp.newFolder()
            val old = dest.resolve("skip").apply { writeText("original") }
            assertThrows(IOException::class.java) {
                ArchiveWalk.extract(zip, LocalFileAccess, false, dest, LocalFileAccess, null, null, null, native) {}
            }
            assertEquals("original", old.readText())
            assertEquals(1, dest.list()!!.size)
        }
    }
}
