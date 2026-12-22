package ir.solina.files.core.archive

import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

class ExtendedArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val pw = "آزمایش-archive".toCharArray()
    private val payload = ByteArray(170001) { it.toByte() }
    private fun seven(name: String, password: CharArray? = null, header: Boolean = false): File {
        val file = temp.root.resolve(name)
        SevenZOutputFile(file, password).use { out ->
            out.setContentCompression(SevenZMethod.LZMA2)
            for (n in listOf("skip", "پوشه/داده", "empty")) {
                out.putArchiveEntry(SevenZArchiveEntry().apply { this.name = n; isDirectory = n == "empty" })
                if (n != "empty") out.write(payload)
                out.closeArchiveEntry()
            }
        }
        if (header) RandomAccessFile(file, "rw").use { SevenZHeaderCrypto.encryptHeader(it.channel, requireNotNull(password)) }
        return file
    }

    @Test fun sevenSelectedExtractionAndIntegrity() = runBlocking {
        val file = seven("plain.7z")
        ArchiveVolumes.resolve(file, LocalFileAccess).use { v ->
            for (native in listOf(true, false)) {
                assertEquals(setOf("skip", "پوشه/داده", "empty"), ArchiveWalk.extendedIndex(v, null, native).map { it.path }.toSet())
                val dest = temp.newFolder()
                assertEquals(1, ArchiveWalk.extended(v, dest, LocalFileAccess, null, ArchiveSelection(setOf("پوشه/داده"), "پوشه"), null, native) {})
                assertArrayEquals(payload, dest.resolve("داده").readBytes())
                assertEquals(3, ArchiveWalk.extended(v, null, LocalFileAccess, null, null, null, native) {})
            }
        }
    }

    @Test fun encryptedDataAndHeaders() {
        for (hidden in listOf(false, true)) {
            val file = seven("locked-$hidden.7z", pw, hidden)
            ArchiveVolumes.resolve(file, LocalFileAccess).use { v ->
                for (native in listOf(true, false)) {
                    val dest = temp.newFolder()
                    val old = dest.resolve("skip").apply { writeText("old") }
                    assertThrows(PasswordRequiredException::class.java) {
                        ArchiveWalk.extended(v, dest, LocalFileAccess, null, null, null, native) {}
                    }
                    assertThrows(IOException::class.java) {
                        ArchiveWalk.extended(v, dest, LocalFileAccess, "incorrect".toCharArray(), null, null, native) {}
                    }
                    assertEquals("old", old.readText())
                    assertEquals(3, ArchiveWalk.extended(v, dest, LocalFileAccess, pw, null, null, native) {})
                    assertArrayEquals(payload, old.readBytes())
                }
            }
        }
    }

    @Test fun rawVolumesOpenFromAnyPartAndRejectGaps(): Unit = runBlocking {
        val file = seven("Mixed.7z")
        val bytes = file.readBytes()
        file.delete()
        val p1 = temp.root.resolve("Mixed.7z.001").apply { writeBytes(bytes.copyOfRange(0, bytes.size / 2)) }
        val p2 = temp.root.resolve("Mixed.7z.002").apply { writeBytes(bytes.copyOfRange(bytes.size / 2, bytes.size)) }
        val names = temp.root.list()!!.toSet()
        assertEquals(3, ArchiveReader.list(p2).size)
        assertEquals(3, (ArchiveManager.test(p2.path).last() as OpProgress.Finished).okCount)
        assertEquals(names, temp.root.list()!!.toSet())
        assertTrue(p2.renameTo(temp.root.resolve("Mixed.7z.003")))
        assertThrows(IOException::class.java) { ArchiveReader.list(p1) }
    }

    @Test fun damagedDataNeverReplacesTarget() {
        val file = seven("broken.7z")
        val bytes = file.readBytes()
        bytes[40] = (bytes[40].toInt() xor 0x7f).toByte()
        file.writeBytes(bytes)
        ArchiveVolumes.resolve(file, LocalFileAccess).use { v ->
            for (native in listOf(true, false)) {
                val dest = temp.newFolder()
                val old = dest.resolve("skip").apply { writeText("old") }
                assertThrows(IOException::class.java) { ArchiveWalk.extended(v, dest, LocalFileAccess, null, null, null, native) {} }
                assertEquals("old", old.readText())
                assertEquals(listOf("skip"), dest.list()!!.toList())
            }
        }
    }

    @Test fun rarVolumesNotConcatenated() {
        val first = temp.newFile("Mixed.part01.rar").apply { writeText("one") }
        val second = temp.newFile("Mixed.part02.rar").apply { writeText("two") }
        ArchiveVolumes.resolve(second, LocalFileAccess).use {
            assertEquals(first, it.file)
            assertEquals(listOf(first, second), it.originals)
            assertEquals("one", it.file.readText())
        }
        val oldFirst = temp.newFile("Old.rar")
        val oldNext = temp.newFile("Old.r00")
        ArchiveVolumes.resolve(oldNext, LocalFileAccess).use { assertEquals(oldFirst, it.file) }
        assertTrue(second.renameTo(temp.root.resolve("Mixed.part03.rar")))
        assertThrows(IOException::class.java) { ArchiveVolumes.resolve(first, LocalFileAccess) }
    }
    @Test fun genuineSplitZipUsesDiskOffsets(): Unit = runBlocking {
        val src = temp.newFile("payload").apply { writeBytes(payload) }
        val zip = temp.root.resolve("split.zip")
        net.lingala.zip4j.ZipFile(zip).use { out ->
            out.createSplitZipFile(listOf(src), net.lingala.zip4j.model.ZipParameters().apply {
                compressionMethod = net.lingala.zip4j.model.enums.CompressionMethod.STORE
            }, true, 65536)
        }
        val first = temp.root.resolve("split.z01")
        assertTrue(first.isFile)
        assertEquals("payload", ArchiveReader.list(first).single().path)
        assertEquals(1, (ArchiveManager.test(first.path).last() as OpProgress.Finished).okCount)
        val dest = temp.newFolder()
        assertEquals(1, (ArchiveManager.extract(first.path, dest.path).last() as OpProgress.Finished).okCount)
        assertArrayEquals(payload, dest.resolve("payload").readBytes())
    }

    private fun rarFixture(name: String): File {
        val hex = System.getProperty("solina.rarFixtures")?.let { File(it, "$name.hex").readText() }
            ?: androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
                .open("rar/$name.hex").bufferedReader().use { it.readText() }
        val text = hex.filterNot(Char::isWhitespace)
        return temp.root.resolve(name).apply {
            writeBytes(ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        }
    }

    @Test fun rarEncryptedAndMissingVolumeKeepDestination(): Unit = runBlocking {
        val encrypted = rarFixture("test_read_format_rar5_encrypted_filenames.rar")
        val key = "password".toCharArray()
        val dest = temp.newFolder()
        val old = dest.resolve("b.txt").apply { writeText("old") }
        ArchiveVolumes.resolve(encrypted, LocalFileAccess).use { volume ->
            assertThrows(IOException::class.java) { ArchiveWalk.extended(volume, dest, LocalFileAccess, null, null, null) {} }
            assertThrows(IOException::class.java) { ArchiveWalk.extended(volume, dest, LocalFileAccess, "bad".toCharArray(), null, null) {} }
            assertEquals("old", old.readText())
            assertEquals(4, ArchiveWalk.extended(volume, dest, LocalFileAccess, key, null, null) {})
            assertEquals("This is from b.txt", old.readText())
        }
        val prefix = "test_rar_multivolume_single_file.part"
        val first = rarFixture("${prefix}1.rar")
        val second = rarFixture("${prefix}2.rar")
        val last = rarFixture("${prefix}3.rar")
        val entries = ArchiveReader.list(second)
        assertEquals(1, entries.count { !it.isDirectory })
        assertEquals(1, (ArchiveManager.test(last.path).last() as OpProgress.Finished).okCount)
        val output = temp.newFolder()
        val target = output.resolve(entries.single { !it.isDirectory }.path).apply { parentFile?.mkdirs(); writeText("old") }
        last.delete()
        ArchiveVolumes.resolve(first, LocalFileAccess).use { volume ->
            assertThrows(IOException::class.java) { ArchiveWalk.extended(volume, output, LocalFileAccess, null, null, null) {} }
        }
        assertEquals("old", target.readText())
    }

}
