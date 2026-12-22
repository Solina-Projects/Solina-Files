package ir.solina.files.core.archive

import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchivePackTest {
    @get:Rule val temp = TemporaryFolder()
    private val payload = ByteArray(210001) { (it * 17 + it / 257).toByte() }
    // A delegated access object deliberately routes through the compatibility codecs.
    private val fallback = object : FileAccess by LocalFileAccess {}
    private val formats = ArchiveFormat.entries.filter { it.nativeId >= 0 }

    @Test fun allFormatsRoundTripThroughBothReadersAndWriters() = runBlocking {
        assertTrue(NativeBridge.available)
        val folder = temp.newFolder("پوشه")
        val src = folder.resolve("داده.txt").apply { writeBytes(payload) }
        folder.resolve("empty").mkdir()
        // Force GNU/PAX long name support with a UTF-8 path >100 bytes.
        val longName = "فایل".repeat(25) + ".txt"
        val long = folder.resolve(longName).apply { writeBytes(payload) }
        for (access in listOf(LocalFileAccess, fallback)) {
            for (format in formats) {
                val input = if (format.singleFile) src else folder
                val prefix = if (format.singleFile) "داده.txt" else "test"
                val archive = temp.newFolder().resolve(prefix + format.extension)
                val result = ArchiveCreator.create(listOf(FileItem.of(input)), archive.path, ArchiveOptions(format), from = access, to = access).last()
                assertTrue(archive.isFile)
                assertTrue(result is OpProgress.Finished)
                val test = ArchiveManager.test(archive.path, from = access).last() as OpProgress.Finished
                assertEquals(if (format.singleFile) 1 else 4, test.okCount)
                for (native in listOf(true, false)) {
                    val dest = temp.newFolder()
                    if (format.singleFile) {
                        assertEquals(1, ArchiveWalk.single(archive, LocalFileAccess, dest, LocalFileAccess, null, null, native) {})
                        assertArrayEquals(payload, dest.resolve("داده.txt").readBytes())
                    } else {
                        val tar = format != ArchiveFormat.ZIP
                        assertEquals(4, ArchiveWalk.verify(archive, LocalFileAccess, tar, false, null, null, native) {})
                        assertEquals(4, ArchiveWalk.extract(archive, LocalFileAccess, tar, dest, LocalFileAccess, null, null, null, native) {})
                        assertArrayEquals(payload, dest.resolve("پوشه/داده.txt").readBytes())
                        assertArrayEquals(payload, dest.resolve("پوشه/${long.name}").readBytes())
                        assertTrue(dest.resolve("پوشه/empty").isDirectory)
                    }
                }
            }
        }
    }

    @Test fun standaloneAndTarCodecTruncationIsDetectedWithoutReplacingOldFile() = runBlocking {
        val src = temp.newFile("file.txt").apply { writeBytes(payload) }
        for (format in formats.filter { it != ArchiveFormat.ZIP && it != ArchiveFormat.TAR }) {
            val archive = temp.newFolder().resolve("file.txt" + format.extension)
            ArchiveCreator.create(listOf(FileItem.of(src)), archive.path, ArchiveOptions(format)).last()
            val bytes = archive.readBytes()
            archive.writeBytes(bytes.copyOf(bytes.size - 5))
            for (native in listOf(true, false)) {
                val dest = temp.newFolder()
                val old = dest.resolve("file.txt").apply { writeText("old") }
                val tar = !format.singleFile
                assertThrows(IOException::class.java) {
                    ArchiveWalk.verify(archive, LocalFileAccess, tar, !tar, null, null, native) {}
                }
                assertThrows(IOException::class.java) {
                    if (tar) ArchiveWalk.extract(archive, LocalFileAccess, true, dest, LocalFileAccess, null, null, null, native) {}
                    else ArchiveWalk.single(archive, LocalFileAccess, dest, LocalFileAccess, null, null, native) {}
                }
                assertEquals("old", old.readText())
                assertEquals(listOf("file.txt"), dest.list()!!.toList())
            }
        }
    }

    @Test fun concatenatedGzipReadsEveryMember() {
        val archive = temp.newFile("joined.gz")
        for (part in listOf("سلام", " world")) {
            archive.appendBytes(java.io.ByteArrayOutputStream().also { bytes ->
                GZIPOutputStream(bytes).use { it.write(part.toByteArray()) }
            }.toByteArray())
        }
        for (native in listOf(true, false)) {
            val dest = temp.newFolder()
            assertEquals(1, ArchiveWalk.single(archive, LocalFileAccess, dest, LocalFileAccess, null, null, native) {})
            assertEquals("سلام world", dest.resolve("joined").readText())
        }
    }

    @Test fun cancelledOrCompetingNativeCreationLeavesNoPartial() {
        val src = temp.newFile("source.bin").apply { writeBytes(payload) }
        val manifest = arrayOf(src.path, src.name)
        val dest = temp.root.resolve("created.zip")
        val part = ".test.part"
        var calls = 0
        assertThrows(CancellationException::class.java) {
            NativeBridge.tryCreateArchive(manifest, dest.path, part, 0, 3) {
                if (++calls == 5) throw CancellationException("fixture")
            }
        }
        assertFalse(dest.exists())
        assertFalse(temp.root.resolve(part).exists())
        val result = NativeBridge.tryCreateArchive(manifest, dest.path, part, 0, 3) {
            if (it == 1) dest.writeText("competing file")
        }
        assertEquals(-1, result)
        assertEquals("competing file", dest.readText())
        assertFalse(temp.root.resolve(part).exists())
    }

    @Test fun zipStoreUsesStoredMethodAndEncryptedTestStillWorks() = runBlocking {
        val src = temp.newFile("source.bin").apply { writeBytes(payload) }
        for (access in listOf(LocalFileAccess, fallback)) {
            val archive = temp.newFolder().resolve("stored.zip")
            ArchiveCreator.create(listOf(FileItem.of(src)), archive.path, ArchiveOptions(level = CompressionLevel.STORE), access, access).last()
            assertTrue(ArchiveReader.list(archive).single().stored)
        }
        val locked = temp.newFolder().resolve("locked.zip")
        val password = "fixture".toCharArray()
        ArchiveCreator.create(listOf(FileItem.of(src)), locked.path, ArchiveOptions(password = password)).last()
        assertThrows(PasswordRequiredException::class.java) {
            ArchiveWalk.verify(locked, LocalFileAccess, false, false, null, null) {}
        }
        assertEquals(1, ArchiveWalk.verify(locked, LocalFileAccess, false, false, password, null) {})
    }

    @Test fun singleFileFormatPreservesOriginalExtension() {
        val src = FileItem.of(temp.newFile("فیلم.mp4"))
        assertEquals("فیلم.mp4.gz", ArchiveFormat.GZIP.defaultName(src))
        assertEquals("فیلم.mp4.gz", ArchiveFormat.GZIP.fileName(src.name))
        assertEquals("file.zip.xz", ArchiveFormat.XZ.fileName("file.zip"))
    }
}
