package ir.solina.files.core.nativebridge

import ir.solina.files.core.hex.HexCodec
import ir.solina.files.core.hex.ChunkedSearch
import ir.solina.files.core.ninepatch.NinePatch
import ir.solina.files.core.ninepatch.Insets
import ir.solina.files.core.image.PngChunks
import ir.solina.files.core.media.FontInfoReader
import ir.solina.files.core.native.ElfFile
import ir.solina.files.core.pdf.PdfFilters
import ir.solina.files.core.res.AxmlDecoder
import ir.solina.files.core.sys.BootImage
import ir.solina.files.core.text.LineEnding
import ir.solina.files.core.text.TextEncoding
import ir.solina.files.core.text.TextPager
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.util.Random
import java.util.zip.DeflaterOutputStream

class NativeToolingTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun host() { assumeTrue("Requires native host JNI", NativeBridge.available) }

    @Test fun matchingCharsetsHexAndLineEndings() {
        val sample = "سلام\r\nHello\n中文\r\uD800".repeat(2000)
        val raw = sample.toCharArray()
        val native = NativeBridge.tryToolText(2, raw, LineEnding.CRLF.ordinal)
        assertNotNull(native)
        val expected = sample.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")
        assertEquals(expected, native!!.concatToString())
        assertEquals(expected, TextEncoding.convertLineEndings(sample, LineEnding.CRLF))
        assertEquals(LineEnding.CRLF, TextEncoding.lineEnding(sample))
        val bytes = ByteArray(4096).also { Random(7).nextBytes(it) }
        val text = bytes.joinToString(" ") { "%02X".format(it.toInt() and 255) }
        assertEquals(text, NativeBridge.tryToolBytes(2, bytes, 1)!!.toString(Charsets.US_ASCII))
        assertEquals(text, HexCodec.toHex(bytes))
        assertArrayEquals(bytes, HexCodec.parseHex(text))
        // Cross-check complete input and selected incomplete prefixes; native
        // unsupported malformed tails deliberately invoke the Java path.
        val rng = Random(31)
        repeat(1500) {
            val b = ByteArray(rng.nextInt(8)).also(rng::nextBytes)
            val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val valid = runCatching { decoder.decode(ByteBuffer.wrap(b)); true }.getOrDefault(false)
            assertEquals(valid, NativeBridge.tryToolBytes(1, b)!!.single().toInt() == 1)
        }
        assertArrayEquals(byteArrayOf(1), NativeBridge.tryToolBytes(1, byteArrayOf(0xf0.toByte(), 0x9f.toByte()), 1))
    }

    @Test fun pagedTextMatchesJvmForLargeUtf8AndUtf16() {
        val sample = ("الف🙂\n" + "A".repeat(301) + "🙂").repeat(5000)
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE, Charsets.ISO_8859_1)) {
            val encoded = sample.toByteArray(charset)
            val file = temp.newFile().apply { writeBytes(encoded) }
            val pure = Files.newByteChannel(file.toPath()).use {
                TextPager.index(it, encoded.size.toLong(), 0, charset, target = 2048, hardMax = 4096, native = false)
            }
            val direct = Files.newByteChannel(file.toPath()).use {
                TextPager.nativeIndex(it, encoded.size.toLong(), 0, charset, target = 2048, hardMax = 4096)
            }
            assertNotNull("Native index must not hide a JVM fallback", direct)
            val got = Files.newByteChannel(file.toPath()).use {
                TextPager.index(it, encoded.size.toLong(), 0, charset, target = 2048, hardMax = 4096)
            }
            assertTrue(got.size > 100)
            assertEquals(pure, direct)
            assertEquals(pure, got)
            assertEquals(encoded.size.toLong(), got.last().end)
        }
    }

    @Test fun elfRangesAndHeader() {
        val bytes = ByteArray(64)
        byteArrayOf(0x7f, 69, 76, 70, 2, 1).copyInto(bytes)
        bytes[16] = 3; bytes[18] = 183.toByte()
        assertNotNull(NativeBridge.tryToolBytes(5, bytes))
        val info = ElfFile.parse(bytes)
        assertTrue(info.is64Bit); assertTrue(info.littleEndian)
        assertEquals("AArch64", info.machineName)
        assertTrue(info.sections.isEmpty())
        val text = "\u0000سلامabcde\u0000test-end".toByteArray()
        val ranges = NativeBridge.tryToolBytes(4, text, 4, 10)
        assertNotNull(ranges)
        assertEquals(listOf("abcde", "test-end"), ElfFile.findStrings(text).map { it.value })
        // A genuine ELF used only as a read-only host fixture, when available.
        val executable = java.io.File("/bin/ls")
        if (executable.isFile && executable.length() < 32 * 1024 * 1024) {
            val data = executable.readBytes()
            assertNotNull(NativeBridge.tryToolBytes(5, data))
            val elf = ElfFile.parse(data)
            assertTrue(elf.sections.any { it.name == ".text" })
            assertTrue(elf.symbols.isNotEmpty())
        }
    }

    @Test fun pngAndPdfFilters() {
        val png = PngChunks.encode(intArrayOf(0xFF112233.toInt()), 1, 1,
            listOf(PngChunks.Chunk("npTc", byteArrayOf(1, 2, 3))), native = false)
        val packet = NativeBridge.tryToolBytes(6, png)
        assertNotNull(packet)
        val meta = PngChunks.metadata(png)
        assertEquals(1, meta.width); assertEquals(1, meta.height)
        assertArrayEquals(byteArrayOf(1, 2, 3), meta.chunks.single().data)
        val corrupt = png.copyOf().apply { this[20] = (this[20].toInt() xor 1).toByte() }
        assertNull(NativeBridge.tryToolBytes(6, corrupt))
        assertTrue(runCatching { PngChunks.metadata(corrupt) }.isFailure)
        val plain = "سولینا PDF ".repeat(10000).toByteArray()
        val compressed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(plain) } }.toByteArray()
        assertArrayEquals(plain, NativeBridge.tryToolBytes(15, compressed, 1))
        assertArrayEquals(plain, PdfFilters.inflate(compressed))
        assertArrayEquals(byteArrayOf(0x3a, 0xf0.toByte()), NativeBridge.tryToolBytes(7, "3a F>ff".toByteArray()))
        assertArrayEquals("Hello world!".toByteArray(), NativeBridge.tryToolBytes(8, "<~87cURD]j7BEbo80~>".toByteArray()))
        assertArrayEquals(byteArrayOf(1, 3, 6, 2, 4, 7), NativeBridge.tryToolBytes(10, byteArrayOf(1,1,2,3,2,1,1,1),3,1))
    }

    @Test fun chunkedSearchAndNinePatchRegions() {
        val data = ByteArray(150_000) { 0 }
        val pattern = byteArrayOf(1,2,3,4,5)
        pattern.copyInto(data, 65_534)
        pattern.copyInto(data, 130_000)
        assertEquals(65_534, NativeBridge.tryToolSearch(data, data.size, pattern, false))
        assertEquals(130_000, NativeBridge.tryToolSearch(data, data.size, pattern, true))
        assertEquals(-1, NativeBridge.tryToolSearch(data, data.size, byteArrayOf(9), false))
        val read: (Long, Int) -> ByteArray = { off, len -> data.copyOfRange(off.toInt(), off.toInt() + len) }
        assertEquals(65_534L, ChunkedSearch.indexOf(data.size.toLong(), pattern, 0, read = read))
        assertEquals(130_000L, ChunkedSearch.lastIndexOf(data.size.toLong(), pattern, data.size.toLong(), read = read))
        val pixels = IntArray(64 * 64) { if (it / 64 < 32) it and 0xffffff else 0xff556677.toInt() }
        val ys = intArrayOf(0,32)
        val native = NativeBridge.tryToolNineColors(pixels, 64, 64, intArrayOf(), ys)
        assertArrayEquals(intArrayOf(0, 0xff556677.toInt()), native)
        val patch = NinePatch(64, 64, pixels, intArrayOf(), ys, Insets.ZERO)
        assertArrayEquals(native, patch.regionColors())
    }

    @Test fun fontAxmlAndBootHeaders() {
        val font = ByteBuffer.allocate(64).order(ByteOrder.BIG_ENDIAN)
        font.putInt(0, 0x00010000).putShort(4, 1.toShort())
        font.putInt(12, 0x6d617870).putInt(20, 40).putInt(24, 6)
        font.putShort(44, 37.toShort())
        assertNotNull(NativeBridge.tryToolBytes(11, font.array()))
        assertEquals(37, FontInfoReader.read(font.array()).glyphCount)
        // Minimal UTF-8 string pool in a binary XML document, start/end node.
        val axml = ByteBuffer.allocate(104).order(ByteOrder.LITTLE_ENDIAN)
        axml.putInt(0x00080003).putInt(104)
        axml.putShort(1).putShort(28).putInt(36).putInt(1).putInt(0).putInt(0x100).putInt(32).putInt(0)
        axml.putInt(0).put(byteArrayOf(1, 1, 'A'.code.toByte(), 0))
        axml.putShort(0x0102).putShort(16).putInt(36).putInt(1).putInt(-1)
        axml.putInt(-1).putInt(0).putShort(20).putShort(20).putShort(0).putShort(0).putShort(0).putShort(0)
        axml.putShort(0x0103).putShort(16).putInt(24).putInt(1).putInt(-1).putInt(-1).putInt(0)
        assertNotNull(NativeBridge.tryToolBytes(13, axml.array(), 8, 36))
        assertTrue(AxmlDecoder.decode(axml.array()).contains("<A />"))
        val boot = ByteBuffer.allocate(1584).order(ByteOrder.LITTLE_ENDIAN)
        boot.put("ANDROID!".toByteArray()).putInt(8, 17).putInt(12, 25).putInt(20, 1584)
        boot.putInt(40, 4).putInt(1580, 32)
        assertNotNull(NativeBridge.tryToolBytes(14, boot.array()))
        val file = temp.newFile().apply { writeBytes(boot.array()) }
        val info = BootImage.parse(file)
        assertEquals(4, info.headerVersion)
        assertEquals(17L, info.kernelSize)
        assertEquals(25L, info.ramdiskSize)
        assertEquals(32L, info.signatureSize)
    }
}
