package ir.solina.files.core.nativebridge

import android.os.Build
import ir.solina.files.core.hex.*
import ir.solina.files.core.pdf.view.*
import ir.solina.files.core.vault.VaultCipher
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** No fallback or assumption hides native loading failures. Also runnable on a Linux JVM with the host JNI library. */
class CoreCompatibilityTest {
    @get:Rule val temp = TemporaryFolder()

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun unhex(text: String) = text.filterNot(Char::isWhitespace).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun listAndStatsMatchFilesWithPersianNames() = runBlocking {
        assertTrue(NativeBridge.available)
        assertFalse(NativeBridge.nativeVersion().isNullOrEmpty())
        val root = temp.newFolder("پوشه")
        val dir = root.resolve("زیرپوشه").apply { mkdir() }
        root.resolve("فایل📁.txt").writeText("سلام")
        root.resolve(".hidden").writeBytes(byteArrayOf(1, 2))
        dir.resolve("empty").writeBytes(byteArrayOf())
        dir.resolve("data").writeBytes(ByteArray(31))
        val expected = root.listFiles()!!.associateBy { it.name }
        val listing = requireNotNull(NativeBridge.listDirectory(root.path)).associateBy { it.name }
        assertEquals(expected.keys, listing.keys)
        expected.forEach { (name, f) ->
            val entry = listing.getValue(name)
            assertEquals(f.isDirectory, entry.isDirectory)
            assertEquals(name.startsWith("."), entry.isHidden)
            if (f.isFile) assertEquals(f.length(), entry.size)
        }
        // Some Android filesystems do not support symlinks. When supported, verify
        // their listing flag and ensure recursive statistics ignore them.
        val loop = dir.resolve("loop")
        val linked = Build.VERSION.SDK_INT >= 26 &&
            runCatching { Files.createSymbolicLink(loop.toPath(), root.toPath()) }.isSuccess
        try {
            if (linked) assertTrue(NativeBridge.listDirectory(dir.path)!!.single { it.name == "loop" }.isSymlink)
            val bytes = expected.values.filter { it.isFile }.sumOf { it.length() } + 31
            assertEquals(bytes to 4, NativeBridge.folderStats(root.path))
            assertEquals(mapOf(dir.name to (31L to 2)), NativeBridge.folderStatsBatch(root.path, listOf(dir.name, "missing")))
            assertNull(NativeBridge.listDirectory(root.resolve("missing").path))
        } finally {
            if (linked && Build.VERSION.SDK_INT >= 26) Files.delete(loop.toPath())
        }
    }

    @Test fun hashesMatchJvmForEmptyAndUnicodeFiles() {
        for (data in listOf(byteArrayOf(), "سولینا 📁".repeat(8193).toByteArray())) {
            val file = temp.newFile().apply { writeBytes(data) }
            for (algo in NativeBridge.HashAlgo.entries) {
                val expected = if (algo == NativeBridge.HashAlgo.CRC32)
                    "%08x".format(CRC32().apply { update(data) }.value)
                else hex(MessageDigest.getInstance(algo.label).digest(data))
                assertEquals(algo.label, expected, NativeBridge.hash(file.path, algo))
            }
        }
        assertNull(NativeBridge.hash(temp.root.resolve("missing").path, NativeBridge.HashAlgo.SHA256))
    }

    @Test fun hexNativeAndJvmAgreeAcrossBoundaries() {
        val pattern = byteArrayOf(7, 8, 9, 10, 11)
        val data = ByteArray(2 * 1024 * 1024 + 19)
        val hits = listOf(65534, 1048574, data.size - pattern.size)
        hits.forEach { pattern.copyInto(data, it) }
        val file = temp.newFile().apply { writeBytes(data) }
        NativeByteSource(file.path).use { native ->
            FileChannelByteSource(file).use { jvm ->
                for (offset in listOf(-1L, 0L, 65534L, 1048575L, data.size.toLong(), Long.MAX_VALUE)) {
                    assertArrayEquals(jvm.read(offset, 32), native.read(offset, 32))
                    assertEquals(jvm.indexOf(pattern, offset), native.indexOf(pattern, offset))
                    assertEquals(jvm.lastIndexOf(pattern, offset), native.lastIndexOf(pattern, offset))
                }
            }
        }
        for (native in listOf(false, true)) {
            file.writeBytes(data)
            HexDocument(ByteSources.open(file.path, native)).use { doc ->
                val replacement = byteArrayOf(21, 22, 23, 24, 25)
                assertFalse(doc.write(Long.MAX_VALUE, replacement))
                assertFalse(doc.isDirty)
                assertTrue(doc.write(hits[0].toLong(), replacement))
                assertArrayEquals(replacement, doc.read(hits[0].toLong(), replacement.size))
                assertNotNull(doc.undo())
                assertArrayEquals(pattern, doc.read(hits[0].toLong(), pattern.size))
                assertNotNull(doc.redo())
                assertEquals(2, doc.replaceAll(pattern, replacement))
                assertEquals(15, doc.save())
            }
            val expected = data.copyOf()
            for (hit in hits) byteArrayOf(21,22,23,24,25).copyInto(expected, hit)
            assertArrayEquals(expected, file.readBytes())
        }
        val before = file.readBytes()
        assertFalse(NativeBridge.write(file.path, Long.MAX_VALUE, pattern))
        for (source in listOf(FileChannelByteSource(file), ChannelByteSource(RandomAccessFile(file, "rw").channel, true))) {
            source.use { assertThrows(IOException::class.java) { it.write(Long.MAX_VALUE, pattern) } }
        }
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun sparseFileOffsetsRemain64Bit() {
        val file = temp.newFile()
        val offset = (1L shl 32) + 37
        val bytes = byteArrayOf(11, 12, 13, 14)
        RandomAccessFile(file, "rw").use { it.setLength(offset + bytes.size); it.seek(offset); it.write(bytes) }
        assertEquals(offset + bytes.size, NativeBridge.size(file.path))
        assertEquals(offset + bytes.size to 1, runBlocking { NativeBridge.folderStats(temp.root.path) })
        assertArrayEquals(bytes, NativeBridge.read(file.path, offset, bytes.size))
        assertEquals(offset, NativeBridge.find(file.path, bytes, offset - 1))
        assertEquals(offset, NativeBridge.findLast(file.path, bytes, Long.MAX_VALUE))
    }

    @Test fun vaultKdfAndAuthenticatedStreamStayCompatible() {
        val key = requireNotNull(NativeBridge.deriveKey("correct horse battery".toByteArray(), ByteArray(16) { it.toByte() }, 4096, 3, 1))
        assertEquals("9902b53d23e1756a5b9149b4999d8d6a59953dd9572b838553f2717bd41f573d", hex(key))
        assertNull(NativeBridge.deriveKey(byteArrayOf(1), ByteArray(7), 64, 1, 1))
        // Published XChaCha20-Poly1305 empty-message vector; pins wire compatibility
        // independently of the encrypt/decrypt round-trip.
        val vectorKey = ByteArray(32) { (0x80 + it).toByte() }
        val nonce = ByteArray(24) { (0x40 + it).toByte() }
        val sealed = unhex("1dac8f73146d1e9da796cb7f7221a5df")
        assertArrayEquals(sealed, NativeBridge.seal(vectorKey, nonce, byteArrayOf(), byteArrayOf()))
        assertArrayEquals(byteArrayOf(), NativeBridge.open(vectorKey, nonce, byteArrayOf(), sealed))
        assertNull(NativeBridge.open(vectorKey, nonce, byteArrayOf(1), sealed))
        val id = ByteArray(16) { it.toByte() }
        for (size in listOf(0, 1, 4096, 8195)) {
            val data = ByteArray(size) { it.toByte() }
            val out = ByteArrayOutputStream()
            assertEquals(size.toLong(), VaultCipher.encrypt(data.inputStream(), out, key, id, SecureRandom(), 12))
            val encrypted = out.toByteArray()
            fun decrypt(blob: ByteArray, k: ByteArray = key): ByteArray = ByteArrayOutputStream().also {
                VaultCipher.decrypt(blob.inputStream(), it, k, id)
            }.toByteArray()
            assertArrayEquals(data, decrypt(encrypted))
            assertThrows(IOException::class.java) { decrypt(encrypted.copyOf(encrypted.size - 1)) }
            assertThrows(IOException::class.java) { decrypt(encrypted.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }) }
            assertThrows(IOException::class.java) { decrypt(encrypted, ByteArray(32)) }
        }
    }

    private fun rarFixture(name: String): File {
        val source = System.getProperty("solina.rarFixtures")?.let { File(it, "$name.hex").readText() }
            ?: androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
                .open("rar/$name.hex").bufferedReader().use { it.readText() }
        return temp.root.resolve(name).apply { writeBytes(unhex(source)) }
    }

    @Test fun rarEncryptedHeadersAndPayloadUseNativeCallback() {
        val file = rarFixture("test_read_format_rar5_encrypted_filenames.rar")
        fun read(password: String?): Pair<Int, Map<String, ByteArray>> {
            val files = linkedMapOf<String, ByteArray>()
            var current = ""
            var out = ByteArrayOutputStream()
            val status = NativeBridge.tryRar(file.path, password, 1, object : ArchiveSink {
                override fun begin(name: String, size: Long, packed: Long, time: Long, flags: Int): Boolean {
                    current = name
                    out = ByteArrayOutputStream()
                    return true
                }
                override fun write(data: ByteArray, length: Int) { out.write(data, 0, length) }
                override fun finish() { files[current] = out.toByteArray() }
            })
            return status to files
        }
        assertNotEquals(0, read(null).first)
        assertNotEquals(0, read("bad").first)
        val (status, files) = read("password")
        assertEquals(0, status)
        assertEquals("This is from b.txt", String(requireNotNull(files["b.txt"])))
    }

    @Test fun missingRarVolumeIsNotSuccessful() {
        val first = rarFixture("test_rar_multivolume_single_file.part1.rar")
        val status = NativeBridge.tryRar(first.path, null, 1, object : ArchiveSink {
            override fun begin(name: String, size: Long, packed: Long, time: Long, flags: Int) = true
            override fun write(data: ByteArray, length: Int) {}
            override fun finish() = fail("Incomplete volume must not finish successfully")
        })
        assertNotEquals(0, status)
    }

    @Test fun pdfiumOpensRendersAndExtractsText() {
        assertTrue(Pdfium.ensure())
        val pdf = temp.newFile("نمونه.pdf")
        val stream = "1 0 0 rg 0 0 100 100 re f\n0 0 0 rg BT /F1 14 Tf 10 50 Td (Solina) Tj ET\n"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Resources << /Font << /F1 5 0 R >> >> /Contents 6 0 R >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 300] >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Length ${stream.toByteArray().size} >>\nstream\n${stream}endstream",
        )
        val body = StringBuilder("%PDF-1.4\n")
        val offsets = objects.mapIndexed { i, obj -> body.length.also { body.append("${i+1} 0 obj\n$obj\nendobj\n") } }
        val xref = body.length
        body.append("xref\n0 ${objects.size+1}\n0000000000 65535 f \n")
        offsets.forEach { body.append(String.format(java.util.Locale.US, "%010d 00000 n \n", it)) }
        body.append("trailer\n<< /Size ${objects.size+1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        pdf.writeText(body.toString(), Charsets.US_ASCII)
        PdfDocument.open(pdf).use { doc ->
            assertEquals(2, doc.pageCount)
            assertEquals(100f, doc.pageWidth(0), 0.01f)
            assertEquals(300f, doc.pageHeight(1), 0.01f)
            val chars = doc.chars(0)
            assertTrue(buildString { repeat(chars.count) { append(chars.codepoint(it).toChar()) } }.contains("Solina"))
            val pixels = ByteBuffer.allocateDirect(100 * 100 * 4)
            assertEquals(PdfDocument.RenderResult.DONE, doc.render(0, pixels, 100, 100, 0, 0, 100, 100))
            assertEquals(255, pixels.get(0).toInt() and 255)
            assertEquals(0, pixels.get(1).toInt() and 255)
            assertEquals(0, pixels.get(2).toInt() and 255)
            assertEquals(PdfDocument.RenderResult.FAILED, doc.render(2, pixels, 100, 100, 0, 0, 100, 100))
        }
        assertThrows(PdfOpenException::class.java) { PdfDocument.open(temp.newFile().apply { writeText("invalid PDF") }) }
    }
}
