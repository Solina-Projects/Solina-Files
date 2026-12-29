package ir.solina.files.core.nativebridge

import ir.solina.files.core.hex.HexCodec
import ir.solina.files.core.hex.ChunkedSearch
import ir.solina.files.core.ninepatch.NinePatch
import ir.solina.files.core.ninepatch.Insets
import ir.solina.files.core.image.PngChunks
import ir.solina.files.core.media.FontInfoReader
import ir.solina.files.core.native.ElfFile
import ir.solina.files.core.native.Arm64Disassembler
import ir.solina.files.core.apk.Il2CppMetadataParser
import ir.solina.files.core.archive.PayloadBin
import java.security.MessageDigest
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import ir.solina.files.core.pdf.PdfNativeObjects
import ir.solina.files.core.pdf.PdfNativeIndex
import ir.solina.files.core.pdf.PdfFile
import ir.solina.files.core.pdf.PdfWriter
import ir.solina.files.core.pdf.PdfObject
import ir.solina.files.core.docs.OfficePreview
import ir.solina.files.core.docs.SvgPathCodec
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import ir.solina.files.core.pdf.PdfLexer
import ir.solina.files.core.pdf.BytesSource
import ir.solina.files.core.pdf.Token
import ir.solina.files.core.pdf.PdfFilters
import ir.solina.files.core.res.AxmlDecoder
import ir.solina.files.core.sys.BootImage
import ir.solina.files.core.text.LineEnding
import ir.solina.files.core.text.TextEncoding
import ir.solina.files.core.text.TextPager
import ir.solina.files.core.text.TextLiteral
import ir.solina.files.core.text.TextBatch
import ir.solina.files.core.text.MergeInput
import ir.solina.files.core.text.TextPage
import ir.solina.files.core.pdf.view.PdfSearch
import ir.solina.files.core.pdf.view.PdfBidiOrder
import ir.solina.files.core.pdf.view.PdfTextLayout
import ir.solina.files.core.pdf.view.SearchOptions
import ir.solina.files.core.pdf.view.PageChars
import ir.solina.files.core.image.ImageGeometry
import ir.solina.files.core.docs.JsonTool
import ir.solina.files.core.docs.JsonNative
import ir.solina.files.core.docs.JsonObjectNode
import ir.solina.files.core.docs.JsonValueNode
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

    @Before fun host() {
        if (System.getProperty("solina.requireNative") == "true") assertTrue("Native JNI failed to load", NativeBridge.available)
        assumeTrue("Requires native host JNI", NativeBridge.available)
    }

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
    @Test fun arm64NativeBatchMatchesKotlin() {
        val known = intArrayOf(0xd503201f.toInt(), 0xd65f03c0.toInt(), 0x14000002, 0,
            0xf9400020.toInt(), 0xa9bf7bfd.toInt(), 0x1ac00800, 0x5a800c00)
        val rng = Random(81)
        val words = IntArray(100_000) { i -> known.getOrNull(i) ?: rng.nextInt() }
        val base = Long.MAX_VALUE - 200
        val input = ByteBuffer.allocate(8 + words.size * 4).order(ByteOrder.LITTLE_ENDIAN).putLong(base)
        words.forEach { input.putInt(it) }
        val p = NativeTooling.packet(NativeBridge.tryToolBytes(16, input.array())!!)
        for (i in words.indices) {
            val length = p.int
            val got = if (length == -1) null else String(ByteArray(length).also { p.get(it) }, Charsets.US_ASCII)
            assertEquals("word ${words[i].toUInt().toString(16)}",
                Arm64Disassembler.decode(words[i], base + i.toLong() * 4), got)
        }
        assertFalse(p.hasRemaining())
        val bytes = input.array().copyOfRange(8, input.capacity())
        val disassembled = Arm64Disassembler.disassemble(bytes, base, maxCount = 100, symbols = mapOf(base to "entry"))
        assertEquals(100, disassembled.size)
        assertEquals("entry", disassembled.first().label)
        assertEquals("NOP", disassembled.first().text)
        assertEquals(".word 0x00000000", disassembled[3].text)
    }

    private fun tokenValue(t: Token): String = when (t) {
        is Token.Str -> "str:${t.hex}:${t.bytes.joinToString(",")}"
        else -> t.toString()
    }

    @Test fun pdfLexerNativeTokensAndPositionsMatch() {
        val rng = Random(11)
        val examples = listOf(
            "% comment\r\n /N#61me (x\\053(y)\\\r\nz) <A f 1> -2.0 .2 > > [ true ] << /L 30 >> ",
            "(a\\(b\\)c\\n\\777\r\n) 12 0 R /#x /#A /#FF ) @ stream ",
            "  % a comment without newline",
        )
        val fixtures = examples.map { it.toByteArray(Charsets.ISO_8859_1) } +
            List(300) { ByteArray(rng.nextInt(300)).also(rng::nextBytes) }
        for (data in fixtures) {
            val packet = NativeBridge.tryToolBytes(17, data, 1)!!
            val p = NativeTooling.packet(packet)
            val expected = PdfLexer(BytesSource(data), native = false)
            while (p.hasRemaining()) {
                assertEquals(expected.position, p.int.toLong())
                val end = p.int.toLong()
                val kind = p.int
                val value = ByteArray(p.int).also { p.get(it) }
                val got = when (kind) {
                    1 -> Token.Num(String(value, Charsets.ISO_8859_1))
                    2 -> Token.Name(String(value, Charsets.ISO_8859_1))
                    3, 4 -> Token.Str(value, kind == 4)
                    5 -> Token.Word(String(value, Charsets.ISO_8859_1))
                    6 -> Token.DictOpen
                    7 -> Token.DictClose
                    8 -> Token.ArrayOpen
                    9 -> Token.ArrayClose
                    10 -> Token.End
                    else -> error("bad token")
                }
                assertEquals(tokenValue(expected.nextToken()), tokenValue(got))
                assertEquals(expected.position, end)
            }
        }
        // A token extending beyond native window falls back; seek and rewind
        // across cached ranges must not change token text or absolute offsets.
        val doc = (examples[0].repeat(900) + "(" + "x".repeat(70_000) + ")  /Last").toByteArray()
        val jvm = PdfLexer(BytesSource(doc), native = false)
        val rust = PdfLexer(BytesSource(doc))
        while (true) {
            val start = jvm.position
            val a = jvm.nextToken()
            val b = rust.nextToken()
            assertEquals(tokenValue(a), tokenValue(b))
            assertEquals(jvm.position, rust.position)
            if (a == Token.End) break
            if (start % 127 == 0L) {
                rust.position = start
                assertEquals(tokenValue(a), tokenValue(rust.nextToken()))
                assertEquals(jvm.position, rust.position)
            }
        }
    }

    @Test fun legacyBootHeadersMatchJvm() {
        for (version in 0..2) {
            val b = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)
            b.put("ANDROID!".toByteArray()).putInt(8, 0xfffffff0.toInt()).putInt(12, 0x1234)
                .putInt(16, 512).putInt(20, 0x4321).putInt(24, 80).putInt(36, 4096)
                .putInt(40, if (version == 0) 300 else version).putInt(44, 0x128011)
            if (version == 1) b.putInt(1644, 1648)
            if (version == 2) b.putInt(1644, 1660).putInt(1648, 125)
            b.position(48); b.put("Solina".toByteArray())
            b.position(64); b.put("command".toByteArray())
            b.position(608); b.put("extra".toByteArray())
            val f = temp.newFile().apply { writeBytes(b.array()) }
            assertNotNull(NativeBridge.tryToolBytes(19, b.array()))
            assertEquals(BootImage.parse(f, native = false), BootImage.parse(f))
            assertEquals(version, BootImage.parse(f).headerVersion)
        }
    }

    @Test fun nativeExactDiffAndLimits() {
        val rng=Random(81)
        val alphabet=listOf("", "فارسی", "汉字", "\uD800", "A", "B", "🙂")
        repeat(500) {
            val left=List(rng.nextInt(35)) { alphabet[rng.nextInt(alphabet.size)] }.joinToString("\n")
            val right=List(rng.nextInt(35)) { alphabet[rng.nextInt(alphabet.size)] }.joinToString("\r\n")
            val a=ir.solina.files.core.compare.TextDiffEngine.diff(left,right,false)
            val b=ir.solina.files.core.compare.TextDiffEngine.diff(left,right,true)
            assertEquals(a,b)
        }
        val raw=ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putInt(2)
            .putInt(1).putInt(2).putInt(2).putInt(1).array()
        assertArrayEquals(byteArrayOf(2,0,1),NativeBridge.tryToolBytes(NativeTooling.TEXT_DIFF,raw))
        val large="same\n".repeat(90_000)
        assertEquals(90_000,ir.solina.files.core.compare.TextDiffEngine.diff(large,large).size)
        assertTrue(runCatching {ir.solina.files.core.compare.TextDiffEngine.diff("a\n".repeat(9000),"b\n".repeat(9000))}.isFailure)
    }

    @Test fun rawLineDiffMatchesJvm() {
        val engine = ir.solina.files.core.compare.TextDiffEngine
        val random = kotlin.random.Random(94)
        val fragments = listOf("", "\r", "\n", "\r\n", "سلام", "😀", "\uD800", "A", "A\n")
        fun sample() = buildString { repeat(random.nextInt(150)) { append(fragments.random(random)) } }
        repeat(250) {
            val a = sample()
            val b = sample()
            assertEquals(engine.diff(a, b, false), requireNotNull(engine.nativeLines(a, b)))
        }
        val prefix = "الف\r\n".repeat(2000)
        val a = prefix + "الف\nب\nالف"
        val b = prefix + "ب\nالف\nالف"
        assertEquals(engine.diff(a, b, false), engine.diff(a, b, true))
        assertNull(engine.nativeLines("\n".repeat(200001), ""))
    }

    @Test fun archiveMetadataComparisonMatchesJvm() {
        fun zip(vararg entries:Pair<String,String>):java.io.File = temp.newFile().also { f ->
            ZipOutputStream(f.outputStream()).use { out ->
                for ((name,value) in entries) {
                    out.putNextEntry(ZipEntry(name));out.write(value.toByteArray());out.closeEntry()
                }
            }
        }
        val a=zip("dir/" to "", "dir/فارسی.txt" to "same", "😀" to "old", "gone" to "x", "same-size" to "aaa", "\uE000" to "x")
        val b=zip("dir/فارسی.txt" to "same", "😀" to "new", "added" to "x", "same-size" to "bbb", "\uE000" to "x")
        fun verifyOrder(left: java.io.File, right: java.io.File) {
            val packet = NativeTooling.packet(requireNotNull(NativeBridge.tryToolArchiveDiff(left.path, right.path)))
            val names = List(packet.int) {
                val name = ByteArray(packet.int).also(packet::get).toString(Charsets.UTF_8)
                packet.position(packet.position() + 17)
                name
            }
            assertFalse(packet.hasRemaining())
            val jvm = ir.solina.files.core.compare.ArchiveDiffEngine.compare(left, right, false)
            assertEquals(jvm.map { it.path }, names)
            assertEquals(jvm, ir.solina.files.core.compare.ArchiveDiffEngine.compare(left, right))
        }
        verifyOrder(a, b)
        verifyOrder(b, a)
        val labels = listOf("سلام", "😀", "\uE000", "A", "a", "پوشه/سند", "📁/فایل")
        val many = Array(1024) { i -> labels[i % labels.size] + i to i.toString() }
        val mixed = zip(*many.reversedArray())
        val subset = zip(*many.filterIndexed { i, _ -> i % 3 == 0 }.toTypedArray())
        verifyOrder(mixed, subset)
        verifyOrder(subset, mixed)
        val expected=ir.solina.files.core.compare.ArchiveDiffEngine.compare(a,b,false)
        assertEquals(expected,ir.solina.files.core.compare.ArchiveDiffEngine.compare(a,b))
        assertEquals(4,expected.count {it.diff!=ir.solina.files.core.compare.EntryDiff.SAME})
        assertNull(NativeBridge.tryToolArchiveDiff(a.path,temp.newFile().path))
    }

    @Test fun nativeSmaliGraphMatchesJvmAndKeepsDefaultEdges() {
        val text="""
            .method public f()V
              .locals 2
              .line 13
              const-string v0, "v7 # p8 فارسی" # v9
              sparse-switch v0, :payload
            :default
              return-void
            :case
              goto :default
            :payload
              # payload label deliberately has no _data suffix
              .sparse-switch
                0x1 -> :case
              .end sparse-switch
            .end method
        """.trimIndent()
        val lines=text.lines()
        val direct=NativeBridge.tryToolBytes(NativeTooling.SMALI_FLOW,lines.joinToString("\n") {it.trim()}.toByteArray())
        assertNotNull(direct)
        val actual=ir.solina.files.core.dex.SmaliFlow.parseMethodLines(lines,"f",40)
        assertEquals(ir.solina.files.core.dex.SmaliFlow.parseMethodLines(lines,"f",40,false),actual)
        assertEquals(4,actual.instructionCount)
        assertEquals(listOf("v0"),actual.blocks.first().lines.first().registers)
        assertEquals(listOf("case","default"),actual.blocks.first().successors)
        val loop=listOf(":entry","goto :entry",":loop_data","goto :loop_data",":arr",".array-data 1","0x01t",".end array-data")
        assertEquals(ir.solina.files.core.dex.SmaliFlow.parseMethodLines(loop,"loop",1,false),
            ir.solina.files.core.dex.SmaliFlow.parseMethodLines(loop,"loop",1))
        assertEquals(listOf("loop_data"),ir.solina.files.core.dex.SmaliFlow.parseMethodLines(loop,"loop",1).blocks.last().successors)
    }

    @Test fun bootReconstructionKeepsComponentsAndRejectsBrokenInputs() {
        for (v in 0..4) {
            val page = 4096
            val sizes = intArrayOf(1632, 1648, 1660, 1580, 1584)
            val h = ByteBuffer.allocate(sizes[v]).order(ByteOrder.LITTLE_ENDIAN)
            h.put("ANDROID!".toByteArray()).putInt(8, if (v == 4) 0 else 7)
            h.putInt(40, v)
            val os = (13 shl 25) or (2 shl 18) or (3 shl 11) or (24 shl 4) or 11
            if (v >= 3) {
                h.putInt(12, 9).putInt(16, os).putInt(20, sizes[v])
                if (v == 4) h.putInt(1580, 32)
            } else {
                h.putInt(16, 9).putInt(24, 11).putInt(36, page).putInt(44, os)
                if (v > 0) h.putInt(1632, 13).putLong(1636, 5L * page).putInt(1644, sizes[v])
                if (v == 2) h.putInt(1648, 17)
            }
            val image = temp.newFile()
            val bytes = ByteArray(7 * page)
            h.array().copyInto(bytes)
            for (p in 1..6) bytes.fill(p.toByte(), p*page, (p+1)*page)
            image.writeBytes(bytes)
            val nativeDir = java.io.File(temp.root,"n$v")
            val jvmDir = java.io.File(temp.root,"j$v")
            assertNotNull(NativeBridge.tryToolBytes(NativeTooling.BOOT_LAYOUT, h.array()))
            assertEquals(BootImage.parse(image,false), BootImage.parse(image))
            val info = BootImage.parse(image)
            assertEquals("13.2.3",info.osVersion); assertEquals("2024-11",info.osPatchLevel)
            val extraction = temp.newFolder()
            assertEquals(0,NativeBridge.tryToolBootUnpack(image.path,extraction.path,bytes.copyOf(1660)))
            val stale = temp.newFolder()
            val wrongHeader=bytes.copyOf(1660).apply {this[48]=(this[48].toInt() xor 1).toByte()}
            assertEquals(-1,NativeBridge.tryToolBootUnpack(image.path,stale.path,wrongHeader))
            assertTrue(stale.listFiles()!!.isEmpty())
            assertEquals(-1,NativeBridge.tryToolBootUnpack(image.path,extraction.path,bytes.copyOf(1660)))
            val nativeParts = BootImage.unpack(image,nativeDir)
            val jvmParts = BootImage.unpack(image,jvmDir,false)
            assertEquals(jvmParts.map { it.name }, nativeParts.map { it.name })
            nativeParts.zip(jvmParts).forEach { (a,b) -> assertArrayEquals(a.file.readBytes(),b.file.readBytes()); assertArrayEquals(a.file.readBytes(),java.io.File(extraction,a.name).readBytes()) }
            if (v == 2) {
                assertArrayEquals(ByteArray(13){5},java.io.File(nativeDir,"recovery_dtbo").readBytes())
                assertArrayEquals(ByteArray(17){6},java.io.File(nativeDir,"dtb").readBytes())
            }
            val n = java.io.File(temp.root,"n$v.img")
            val j = java.io.File(temp.root,"j$v.img")
            val direct = java.io.File(temp.root,"direct$v.img")
            assertEquals(0, NativeBridge.tryToolBootRepack(nativeDir.path,direct.path))
            assertEquals(BootImage.repack(jvmDir,j,false),BootImage.repack(nativeDir,n))
            assertArrayEquals(j.readBytes(),n.readBytes()); assertArrayEquals(direct.readBytes(),n.readBytes())
            assertEquals(0L,BootImage.parse(n).signatureSize)
            if (v == 2) assertEquals(4L * page,BootImage.parse(n).recoveryDtboOffset)
            assertTrue(runCatching { BootImage.unpack(image,nativeDir) }.isFailure)
            val truncated = temp.newFile().apply { writeBytes(bytes.copyOf(page + 1)) }
            val bad = java.io.File(temp.root,"bad$v")
            assertTrue(runCatching { BootImage.unpack(truncated,bad) }.isFailure)
            assertFalse(bad.exists())
            val before = n.readBytes()
            java.io.File(nativeDir,"ramdisk").delete()
            assertTrue(runCatching { BootImage.repack(nativeDir,n) }.isFailure)
            assertArrayEquals(before,n.readBytes())
            assertTrue(runCatching { BootImage.repack(nativeDir,n,false) }.isFailure)
            assertArrayEquals(before,n.readBytes())
        }
    }

    @Test fun axmlScannerHandlesScopedNamespacesAndAttributeStrides() {
        val strings = listOf("root","child","p","urn:outer","urn:inner","a","فارسی &")
        val poolData = ByteArrayOutputStream()
        val offsets = strings.map { value ->
            val start = poolData.size(); val bytes = value.toByteArray()
            poolData.write(value.length); poolData.write(bytes.size); poolData.write(bytes); poolData.write(0); start
        }
        val poolSize = 28 + strings.size*4 + poolData.size()
        val b = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(3).putShort(8).putInt(0)
        b.putShort(1).putShort(28).putInt(poolSize).putInt(strings.size).putInt(0).putInt(0x100).putInt(28+4*strings.size).putInt(0)
        offsets.forEach { b.putInt(it) }; b.put(poolData.toByteArray())
        fun node(kind: Int, size: Int) { b.putShort(kind.toShort()).putShort(16).putInt(size).putInt(1).putInt(-1) }
        fun ns(kind: Int, uri: Int) { node(kind,24); b.putInt(2).putInt(uri) }
        fun elem(name: Int, uri: Int, typed: Boolean = false) {
            node(0x102,if (typed) 64 else 36)
            b.putInt(uri).putInt(name).putShort(if (typed) 24 else 20).putShort(if (typed) 24 else 20)
            b.putShort(if (typed) 1 else 0).putShort(0).putShort(0).putShort(0)
            if (typed) b.putInt(0).putInt(uri).putInt(5).putInt(-1).putShort(8).put(0).put(5).putInt(12 shl 8 or 1).putInt(0)
        }
        fun end(name: Int,uri: Int) { node(0x103,24); b.putInt(uri).putInt(name) }
        ns(0x100,3); elem(0,3)
        ns(0x100,4); elem(1,4,true)
        node(0x104,28); b.putInt(6).putShort(8).put(0).put(3).putInt(6)
        end(1,4); ns(0x101,4); elem(1,3); end(1,3); end(0,3); ns(0x101,3)
        b.putInt(4,b.position())
        val data = b.array().copyOf(b.position())
        assertNotNull(NativeBridge.tryToolBytes(NativeTooling.AXML_EVENTS,data))
        val xml = AxmlDecoder.decode(data)
        assertEquals(xml, NativeBridge.tryToolBytes(80, data)!!.toString(Charsets.UTF_8))
        assertEquals(AxmlDecoder.decode(data,false),xml)
        assertTrue(xml.contains("<p:root xmlns:p=\"urn:outer\""))
        assertTrue(xml.contains("<p:child xmlns:p=\"urn:inner\" p:a=\"12dip\">فارسی &amp;</p:child>"))
        assertTrue(xml.contains("<p:child />"))
        val broken = data.copyOf(data.size-24)
        ByteBuffer.wrap(broken).order(ByteOrder.LITTLE_ENDIAN).putInt(4,broken.size)
        assertNull(NativeBridge.tryToolBytes(NativeTooling.AXML_EVENTS,broken))
        assertTrue(runCatching { AxmlDecoder.decode(broken) }.isFailure)
        assertTrue(runCatching { AxmlDecoder.decode(broken,false) }.isFailure)
    }

    @Test fun il2cppNativeTablesMatchAcrossLayouts() {
        for (layout in listOf(240, 241, 27, 28, 29)) {
            val legacy = layout >= 240
            val old = layout == 240
            val bytes = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
            bytes.putInt(0xfab11baf.toInt()).putInt(if (legacy) 24 else layout)
            var cursor = 512
            fun section(index: Int, size: Int, fill: (Int) -> Unit): Int {
                val at = cursor
                cursor += size
                bytes.putInt(8 + index * 8, at).putInt(12 + index * 8, size)
                fill(at)
                return at
            }
            val strings = byteArrayOf(0) + "Type\u0000Ns\u0000Run\u0000Image\u0000Field\u0000Asm\u0000Param\u0000".toByteArray()
            section(2, strings.size) { bytes.position(it); bytes.put(strings) }
            val shift = if (old) 16 else if (legacy) 12 else 0
            val pre = if (old) 8 else if (legacy) 4 else 0
            val typeSize = if (old) 104 else if (legacy) 96 else 88
            val typeAt = section(19, typeSize) { at ->
                bytes.putInt(at, 1).putInt(at+4, 6)
                bytes.putInt(at+8+(if (old) 4 else 0), 42)
                bytes.putInt(at+12+pre, -1).putInt(at+16+pre, -1)
                bytes.putInt(at+24+shift, -1).putInt(at+28+shift, 6)
                bytes.putShort(at+64+shift, 1).putShort(at+68+shift, 1)
            }
            val methodSize = if (old) 56 else if (legacy) 52 else 36
            val methodAt = section(5, methodSize) { at ->
                bytes.putInt(at, 9).putInt(at+8, 42)
                val flags = if (old) 48 else if (legacy) 44 else 24
                bytes.putShort(at+flags, 0x16).putShort(at+flags+6, 1)
            }
            section(10, if (old) 16 else 12) { at -> bytes.putInt(at, 29).putInt(at+(if (old) 12 else 8), 42) }
            section(11, if (old) 16 else 12) { at -> bytes.putInt(at, 19).putInt(at+4, 42) }
            section(if (legacy) 22 else 20, if (old) 32 else 40) { at ->
                bytes.putInt(at, 13).putInt(at+12, 1).putInt(at+28, if (old) 1 else 2)
            }
            section(if (legacy) 23 else 21, if (legacy) 68 else 64) { at -> bytes.putInt(at+16, 25) }
            assertNotNull(NativeBridge.tryToolBytes(18, bytes.array().copyOfRange(typeAt, typeAt+typeSize), 3, layout))
            assertNotNull(NativeBridge.tryToolBytes(18, bytes.array().copyOfRange(methodAt, methodAt+methodSize), 4, layout))
            val expected = Il2CppMetadataParser.parse(bytes.array(), native = false)
            val got = Il2CppMetadataParser.parse(bytes.array())
            assertEquals(expected, got)
            assertEquals("Ns.Type", got.images.single().types.single().qualifiedName)
            assertEquals("Run", got.images.single().types.single().methods.single().name)
            assertEquals(1, got.fieldCount)
        }
    }

    @Test fun otaV2PayloadManifestAndExtraction() {
        fun varint(n: Long): ByteArray {
            var v = n
            val out = ByteArrayOutputStream()
            while (v and -128L != 0L) { out.write((v.toInt() and 127) or 128); v = v ushr 7 }
            out.write(v.toInt())
            return out.toByteArray()
        }
        fun field(n: Int, v: Long) = varint((n shl 3).toLong()) + varint(v)
        fun blob(n: Int, b: ByteArray) = varint(((n shl 3) or 2).toLong()) + varint(b.size.toLong()) + b
        val plain = ByteArray(4096).also { Random(23).nextBytes(it) }
        val compressedBz = ByteArrayOutputStream().also { out ->
            BZip2CompressorOutputStream(out).use { it.write(plain) }
        }.toByteArray()
        val compressedXz = ByteArrayOutputStream().also { out ->
            XZCompressorOutputStream(out).use { it.write(plain) }
        }.toByteArray()
        fun op(type: Int, offset: Long, data: ByteArray, start: Long, badHash: Boolean = false): ByteArray =
            field(1, type.toLong()) + field(2, offset) + field(3, data.size.toLong()) +
                blob(6, field(1, start) + field(2, 1)) +
                if (data.isEmpty()) byteArrayOf() else
                    blob(8, if (badHash) ByteArray(32) else MessageDigest.getInstance("SHA-256").digest(data))
        fun part(name: String, size: Long, operations: List<ByteArray>): ByteArray =
            blob(13, blob(1, name.toByteArray()) + blob(7, field(1, size)) +
                operations.fold(byteArrayOf()) { a, b -> a + blob(8, b) })
        fun make(name: String, metadata: ByteArray, content: ByteArray): java.io.File {
            val signature = byteArrayOf(1, 2, 3, 4)
            val h = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
                .put("CrAU".toByteArray()).putLong(2).putLong(metadata.size.toLong()).putInt(signature.size)
            return temp.newFile(name).apply { writeBytes(h.array() + metadata + signature + content) }
        }
        val data = plain + compressedBz + compressedXz
        val ops = listOf(
            op(PayloadBin.OP_REPLACE, 0, plain, 0),
            op(PayloadBin.OP_REPLACE_BZ, plain.size.toLong(), compressedBz, 1),
            op(PayloadBin.OP_REPLACE_XZ, (plain.size + compressedBz.size).toLong(), compressedXz, 2),
            op(PayloadBin.OP_ZERO, 0, byteArrayOf(), 3),
        )
        val meta = field(3, 4096) + part("system", 16384, ops) +
            part("delta", 4096, listOf(op(PayloadBin.OP_SOURCE_COPY, 0, byteArrayOf(), 0)))
        val file = make("payload.bin", meta, data)
        assertNotNull(NativeBridge.tryToolBytes(20, meta))
        val pure = PayloadBin.parse(file, native = false)
        val native = PayloadBin.parse(file)
        assertEquals(28L + meta.size, native.dataBaseOffset)
        // ByteArray equality in data classes is referential; compare hashes separately.
        fun withoutHashes(m: ir.solina.files.core.archive.PayloadManifest) = m.copy(partitions =
            m.partitions.map { p -> p.copy(operations = p.operations.map { it.copy(dataSha256 = null) }) })
        assertEquals(withoutHashes(pure), withoutHashes(native))
        pure.partitions.zip(native.partitions).forEach { (a,b) ->
            a.operations.zip(b.operations).forEach { (x,y) -> assertArrayEquals(x.dataSha256, y.dataSha256) }
        }
        assertFalse(native.partitions[1].fullExtractable)
        val dir = temp.newFolder()
        val out = PayloadBin.extract(file, native.partitions.first(), dir)
        assertArrayEquals(plain + plain + plain + ByteArray(4096), out.readBytes())
        assertTrue(runCatching { PayloadBin.extract(file, native.partitions.first(), dir) }.isFailure)
        assertArrayEquals(plain + plain + plain + ByteArray(4096), out.readBytes())

        val broken = make("broken.bin", field(3,4096) + part("broken",4096,
            listOf(op(PayloadBin.OP_REPLACE, 0, plain, 0, badHash = true))), plain)
        val badDir = temp.newFolder()
        assertTrue(runCatching { PayloadBin.extract(broken, PayloadBin.parse(broken).partitions.single(), badDir) }.isFailure)
        assertTrue(badDir.listFiles()!!.isEmpty())
        val traversal = make("traversal.bin", field(3,4096) + part("../outside",4096, listOf(ops[0])), plain)
        assertTrue(runCatching { PayloadBin.parse(traversal) }.isFailure)
        val outOfBounds = make("bounds.bin", field(3,4096) + part("bad",4096,
            listOf(op(PayloadBin.OP_REPLACE, 4000, plain, 0))), plain)
        assertTrue(runCatching { PayloadBin.parse(outOfBounds) }.isFailure)
    }


    @Test fun pdfObjectTreesAndWriterMatchJvm() {
        fun encode(value: PdfObject): ByteArray = PdfNativeObjects.encode(value)!!
        val rng = Random(53)
        val inputs = listOf(
            "<< /Type /Catalog /Pages 2 0 R /X [1 -2.0 .3 true false null (A\\nB) <F F 3>] /X /Last >>",
            "[1 0 R 10 -2 R << /A /#FF /B (escaped\\053) >>]",
            "<< /A [1 2 stream", "[] endobj", "/#41#20B", "1 2 R", "1 endobj", "(unfinished"
        ).map { it.toByteArray(Charsets.ISO_8859_1) } + List(300) {
            ByteArray(rng.nextInt(300)).also(rng::nextBytes)
        }
        for (input in inputs) {
            val jvm = PdfLexer(BytesSource(input), native = false)
            val a = jvm.readObject()
            val raw = NativeBridge.tryToolBytes(21, input, 1)
            assertNotNull("native object packet", raw)
            val b = PdfNativeObjects.decode(raw!!, input.size)!!
            assertEquals(jvm.position, b.consumed.toLong())
            assertArrayEquals(encode(a), encode(b.value))
            val direct = NativeBridge.tryToolBytes(22, encode(a))!!
            val body = ByteArrayOutputStream().also { out ->
                val w = PdfWriter(out, native = false)
                w.write(1, a)
                w.finish(1, 2, byteArrayOf())
            }.toByteArray()
            val start = "1 0 obj\n".length
            assertArrayEquals(body.copyOfRange(start, start + direct.size), direct)
            assertEquals("\nendobj\n", String(body.copyOfRange(start + direct.size, start + direct.size + 8), Charsets.US_ASCII))
        }
        fun doc(native: Boolean): ByteArray {
            val out = ByteArrayOutputStream()
            val w = PdfWriter(out, native)
            fun write(n: Int, value: String) = w.write(n, PdfLexer(BytesSource(value.toByteArray()), native = false).readObject())
            w.header("1.7")
            write(1, "<< /Type /Catalog /Pages 2 0 R >>")
            write(2, "<< /Type /Pages /Kids [3 0 R] /Count 1 /MediaBox [0 0 612 792] >>")
            write(3, "<< /Type /Page /Parent 2 0 R >>")
            w.finish(1, 5, byteArrayOf(123, -1))
            return out.toByteArray()
        }
        val pdf = doc(false)
        assertArrayEquals(pdf, doc(true))
        val broken = String(pdf, Charsets.ISO_8859_1).replace(Regex("startxref\\n[0-9]+"), "startxref\n0").toByteArray(Charsets.ISO_8859_1)
        for (file in listOf(pdf, broken)) {
            for (native in listOf(false, true)) {
                PdfFile.open(BytesSource(file), native = native).use {
                    val page = it.pages().single()
                    assertEquals(3, page.ref.number)
                    assertArrayEquals(encode(PdfLexer(BytesSource("[0 0 612 792]".toByteArray()), native = false).readObject()),
                        encode(page.dictionary["MediaBox"]!!))
                }
            }
        }
        assertEquals(listOf(PdfNativeIndex.Row(1, 1, 42, 0), PdfNativeIndex.Row(2, 2, 9, 3)),
            PdfNativeIndex.stream(listOf(1, 2, 1), listOf(0, 3), byteArrayOf(0,0,0,-1,1,0,42,0,2,0,9,3)))
        assertEquals("0000000042 00000 n\r\n0000000000 65535 f\r\n",
            String(PdfNativeIndex.classic(longArrayOf(42, -1))!!, Charsets.US_ASCII))
        val repair = "a12 0 obj 3 2 object 4\r\n5 obj trailer"
        val rows = PdfNativeIndex.repair(repair.toByteArray(), repair.length)!!
        assertEquals(listOf(12,4), rows.rows.map { it.number })
        assertEquals(listOf(repair.indexOf("trailer")), rows.trailers)
    }

    @Test fun officePreviewNativeMatchesJvm() {
        val props = "<r><title>سولینا &amp; PDF</title><creator>A</creator></r>"
        val doc = "<w:document xmlns:w='urn:w'><w:p><w:t>سلام &amp; 🙂</w:t><w:tab/><w:t>A</w:t></w:p><w:p><![CDATA[second]]></w:p></w:document>"
        val shared = "<sst><si><t>سلام</t></si><si><t>🙂</t></si></sst>"
        val sheet = "<sheet><c><v>99</v></c><row><c t='s'><v>0</v></c><c><v>42</v></c></row><row><c t='s'><v>1</v></c></row></sheet>"
        val slide = "<p:sld xmlns:p='urn:p' xmlns:a='urn:a'><a:p><a:r><a:t>سلام</a:t></a:r></a:p></p:sld>"
        val odf = "<office:document xmlns:office='urn:office' xmlns:text='urn:text'><text:p>سلام &amp; A</text:p><text:p>دوم</text:p></office:document>"
        fun file(ext: String, entries: Map<String,String>): java.io.File = temp.newFile("example.$ext").also { f ->
            ZipOutputStream(f.outputStream()).use { z ->
                for ((name, value) in entries + ("docProps/core.xml" to props)) {
                    z.putNextEntry(ZipEntry(name)); z.write(value.toByteArray()); z.closeEntry()
                }
            }
        }
        val fixtures = listOf(
            file("docx", mapOf("word/document.xml" to doc)) to listOf("سلام & 🙂\tA", "second"),
            file("xlsx", mapOf("xl/sharedStrings.xml" to shared, "xl/worksheets/sheet1.xml" to sheet)) to listOf("سلام\t42", "🙂"),
            file("pptx", mapOf("ppt/slides/slide1.xml" to slide)) to listOf("سلام"),
        ) + listOf("odt","ods","odp").map { file(it, mapOf("content.xml" to odf)) to listOf("سلام & A","دوم") }
        for ((f, expected) in fixtures) {
            val a = OfficePreview.read(f, native = false)
            val b = OfficePreview.read(f)
            assertNull(a.note); assertEquals(expected, a.textLines); assertEquals(a, b)
            assertEquals("سولینا & PDF", b.title)
        }
        for ((xml, mode) in listOf(props to 0, doc to 1, shared to 2, slide to 4, odf to 5))
            assertNotNull(NativeBridge.tryToolBytes(26, xml.toByteArray(), mode))
        // XPP3's old host parser truncates supplementary numeric references.
        // Test the correct Unicode scalar directly on real JNI, independently.
        val numeric = NativeBridge.tryToolBytes(26, "<r><p>&#x1F642;</p></r>".toByteArray(), 1)!!
        val packet = NativeTooling.packet(numeric)
        assertEquals(1, packet.int)
        assertEquals("🙂", String(ByteArray(packet.int).also { packet.get(it) }, Charsets.UTF_8))
        val x = "<!DOCTYPE x [<!ENTITY z 'x'>]><x>&z;</x>"
        assertNull(NativeBridge.tryToolBytes(26, x.toByteArray(), 1))
        assertNull(NativeBridge.tryToolBytes(26, "<x><p></x>".toByteArray(), 1))
    }

    @Test fun svgPathNativeParityAndArcs() {
        val rng = Random(8)
        val paths = listOf("M1,2 3,4 l5-6 H9 v10 Q5,6 7,8 t2,3 C1,2 3,4 5,6 s3,4 5,6 z",
            "m0 0 l1e2 -.5 L3.2.7 z") + List(200) {
            "M 0 0 " + List(20) {
                val n = rng.nextInt(100) - 50
                "l$n $n h$n v$n q$n $n $n $n t$n $n "
            }.joinToString("") + "z"
        }
        for (path in paths) {
            assertNotNull(NativeBridge.tryToolBytes(27, path.toByteArray()))
            val a = SvgPathCodec.parse(path, linkedSetOf(), native = false)
            val b = SvgPathCodec.parse(path, linkedSetOf())
            assertEquals(a.map { it.cmd }, b.map { it.cmd })
            a.zip(b).forEach { (x,y) -> assertArrayEquals(x.pts, y.pts, 0f) }
        }
        val arc = "M 10 0 A 10 10 0 0 1 0 10"
        assertNotNull(NativeBridge.tryToolBytes(27, arc.toByteArray()))
        val warnings = linkedSetOf<String>()
        val b = SvgPathCodec.parse(arc, warnings)
        assertTrue(warnings.isEmpty()); assertEquals(listOf('M','C'), b.map { it.cmd })
        assertArrayEquals(floatArrayOf(10f, 5.522847f, 5.522847f, 10f, 0f, 10f), b.last().pts, 0.0001f)
        assertEquals('L', SvgPathCodec.parse(arc, warnings, native = false).last().cmd)
        assertFalse(warnings.isEmpty())
    }


    @Test fun strictNativeTextCodecsAndEditorPagesMatchJvm() {
        val text = "سلام 🙂 日本語\r\n\uFEFF".repeat(4096)
        for ((id, cs) in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE, Charsets.ISO_8859_1).withIndex()) {
            val value = if (id == 3) (0..255).map { it.toChar() }.joinToString("").repeat(32) else text
            val le = ByteBuffer.allocate(value.length * 2).order(ByteOrder.LITTLE_ENDIAN).apply { asCharBuffer().put(value) }.array()
            val expected = value.toByteArray(cs)
            assertArrayEquals(expected, NativeBridge.tryToolBytes(29, le, id))
            assertArrayEquals(le, NativeBridge.tryToolBytes(28, expected, id))
            for (bom in listOf(false, true)) {
                val a = TextEncoding.encode(value, cs, bom, native = false)
                val b = TextEncoding.encode(value, cs, bom)
                assertArrayEquals(a, b)
                assertEquals(TextEncoding.decode(a, cs, native = false), TextEncoding.decode(b, cs))
            }
            assertEquals(TextPager.decode(expected, cs, native = false), TextPager.decode(expected, cs))
        }
        val invalid = ByteArray(4096) { 0xff.toByte() }
        assertNull(NativeBridge.tryToolBytes(28, invalid, 0))
        assertEquals(TextEncoding.decode(invalid, Charsets.UTF_8, false), TextEncoding.decode(invalid, Charsets.UTF_8))
        val badText = "سلام\uD800".repeat(2000)
        assertArrayEquals(badText.toByteArray(Charsets.UTF_8), TextEncoding.encode(badText, Charsets.UTF_8, false))
        val interior = ("\uFEFFhello".repeat(2000)).toByteArray(Charsets.UTF_16LE)
        assertTrue(TextPager.decode(interior, Charsets.UTF_16LE).text.startsWith("\uFEFF"))
        assertTrue(TextPager.decode(interior, Charsets.UTF_16LE).lossless)
        val f = temp.newFile().apply { writeBytes(byteArrayOf(1,2,3)) }
        assertTrue(runCatching {
            Files.newByteChannel(f.toPath()).use { channel ->
                TextPager.assemble(channel, listOf(TextPage(0, 7, 0, 0)), byteArrayOf(), ByteArrayOutputStream()) { null }
            }
        }.isFailure)
    }

    @Test fun pdfTextMatchingAndReadingOrderWithMixedScripts() {
        val rng = Random(82)
        val alphabet = charArrayOf('a','ب','ی','\uD800','\uDC00',' ','A','1')
        repeat(500) {
            val hay = CharArray(rng.nextInt(2048)) { alphabet[rng.nextInt(alphabet.size)] }.concatToString()
            val needle = CharArray(1 + rng.nextInt(5)) { alphabet[rng.nextInt(alphabet.size)] }.concatToString()
            val actual = TextLiteral.nativePositions(hay, needle)
            assertNotNull(actual)
            assertEquals(TextLiteral.positions(hay, needle, false).toList(), actual!!.toList())
        }
        val text = "عَلي كِتاب ۱۲۳ test🙂\n علی کتاب 123 TEST ".repeat(200)
        for (case in listOf(false,true)) for (word in listOf(false,true)) for (exact in listOf(false,true)) {
            val opt = SearchOptions(case,word,exact)
            val folded = PdfSearch.fold(text,opt)
            val query = PdfSearch.fold("علی کتاب",opt)
            assertEquals(PdfSearch.find(1,text,folded,query,opt,false), PdfSearch.find(1,text,folded,query,opt))
        }
        repeat(1500) {
            val n = rng.nextInt(384)
            val kinds = CharArray(n) { "RLDN"[rng.nextInt(4)] }
            val sep = BooleanArray(n) { rng.nextBoolean() }
            for (rtl in listOf(false,true)) {
                val native = PdfBidiOrder.nativeOrder(kinds,sep,rtl)
                assertNotNull(native)
                assertArrayEquals(PdfBidiOrder.order(kinds,sep,rtl,false), native)
            }
        }
        val line = "سلام [ABC 12.34] فارسی English"
        val chars = FloatArray(line.length * PageChars.STRIDE)
        line.forEachIndexed { i,c ->
            val at = i * PageChars.STRIDE
            val x = i * 7f
            chars[at] = c.code.toFloat(); chars[at+2] = x; chars[at+3] = 10f
            chars[at+4] = x+6; chars[at+5] = 20f; chars[at+6] = x; chars[at+7] = 20f
            chars[at+8] = 10f; chars[at+9] = 1f
        }
        val a = PdfTextLayout.build(PageChars(chars),native=false)
        val b = PdfTextLayout.build(PageChars(chars))
        assertEquals(a.text,b.text)
        assertArrayEquals(a.lineStarts,b.lineStarts)
        assertArrayEquals(a.lineRtl,b.lineRtl)
        assertEquals((0 until a.length).map(a::box),(0 until b.length).map(b::box))
    }

    @Test fun pdfNativeGeometryMatchesComplexPages() {
        val rng = Random(230)
        val alphabet = listOf(0x0628,0x0644,0x0627,0x064e,0x0650,0x062a,0x1f642,65,66,49,32,0x20,0x2d,0x28,0x29,0x200b)
        repeat(160) { example ->
            val count = 10 + rng.nextInt(160)
            val chars = FloatArray(count * PageChars.STRIDE)
            val rtl = example % 2 == 0
            val vertical = example % 5 == 0
            for (i in 0 until count) {
                val at = i * PageChars.STRIDE
                val slot = i % 23
                val line = i / 23
                val offset = (if (rtl) 22-slot else slot)*8f
                val x = if (vertical) line*18f else offset
                val y = if (vertical) offset else line*18f
                chars[at] = alphabet[rng.nextInt(alphabet.size)].toFloat()
                chars[at+1] = if (i%37==0) PageChars.GENERATED.toFloat() else if (i%17==0) PageChars.HYPHEN.toFloat() else 0f
                chars[at+2]=x;chars[at+3]=y;chars[at+4]=x+6;chars[at+5]=y+10
                chars[at+6]=x;chars[at+7]=y+10;chars[at+8]=if (i%19==0) Float.NaN else 10f
                chars[at+9]=if (vertical) 0f else 1f
                chars[at+10]=if (vertical) 1f else 0f
                if (i>0 && i%13==0) {
                    // Same-box cluster, not a byte-for-byte identical glyph.
                    for (j in 2..10) chars[at+j]=chars[at-PageChars.STRIDE+j]
                }
            }
            val page = PageChars(chars)
            val expected = PdfTextLayout.build(page,false)
            val actual = PdfTextLayout.nativePage(page)
            assertNotNull("native geometry path $example",actual)
            assertEquals("text $example",expected.text, actual!!.text)
            assertArrayEquals(expected.lineStarts,actual.lineStarts)
            assertArrayEquals(expected.lineRtl,actual.lineRtl)
            assertArrayEquals(expected.softHyphens,actual.softHyphens)
            assertEquals("rects $example",(0 until expected.length).map(expected::box),(0 until actual.length).map(actual::box))
        }
        // Ligature with two glyphs occupying the same rectangle.
        val chars=FloatArray(2*PageChars.STRIDE)
        for ((i,cp) in listOf(0x0644,0x0627).withIndex()) {
            val at=i*PageChars.STRIDE
            chars[at]=cp.toFloat();chars[at+4]=9f;chars[at+5]=10f;chars[at+7]=10f;chars[at+8]=10f;chars[at+9]=1f
        }
        assertEquals(PdfTextLayout.build(PageChars(chars),false).text,PdfTextLayout.nativePage(PageChars(chars))!!.text)
        chars[2]=Float.POSITIVE_INFINITY
        assertNull(PdfTextLayout.nativePage(PageChars(chars)))
    }

    @Test fun pdfNativePageTreeAndReferenceRemapping() {
        fun obj(text:String)=PdfLexer(BytesSource(text.toByteArray()),native=false).readObject()
        val objs=mapOf(
            1 to obj("<< /Type /Pages /Kids [2 0 R 4 0 R 3 7 R] /MediaBox [0 0 612 792] /Resources 5 0 R >>"),
            2 to obj("<< /Type /Pages /Kids [1 0 R 3 6 R 999 0 R] /MediaBox [0 0 320 480] /Rotate 90 >>"),
            3 to obj("<< /Type /Page /Resources null >>"),
            4 to obj("<< /Type /Page >>"),
        )
        val plan=ir.solina.files.core.pdf.PdfPageTree.nativePlan(ir.solina.files.core.pdf.PdfReference(1,0)) {
            if (it is ir.solina.files.core.pdf.PdfReference) objs[it.number] else it
        }
        assertNotNull(plan)
        assertEquals(setOf(1,2),plan!!.tree)
        assertEquals(listOf(3,4),plan.pages.map {it.ref.number})
        assertEquals(6,plan.pages.first().ref.generation)
        assertEquals(ir.solina.files.core.pdf.PdfNull,plan.pages.first().dictionary["Resources"])
        assertEquals(ir.solina.files.core.pdf.PdfNumber(90),plan.pages.first().dictionary["Rotate"])
        assertEquals(ir.solina.files.core.pdf.PdfReference(5,0),plan.pages.last().dictionary["Resources"])
        val source=obj("<< /X [4 2 R 2 0 R 4 0 R] /Y (literal 2 0 R) /Z 9 0 R >>")
        val calls=ArrayList<Int>()
        val mapped=PdfNativeObjects.remapReferences(source) { old ->
            calls+=old
            if (old==2) ir.solina.files.core.pdf.PdfNull else ir.solina.files.core.pdf.PdfReference(old+10,0)
        }
        assertNotNull(mapped)
        assertEquals(listOf(4,2,9),calls)
        val expected=obj("<< /X [14 0 R null 14 0 R] /Y (literal 2 0 R) /Z 19 0 R >>")
        assertArrayEquals(PdfNativeObjects.encode(expected),PdfNativeObjects.encode(mapped!!))
    }

    @Test fun mergePdfPublishesOnlyCompleteOutput() = kotlinx.coroutines.runBlocking {
        fun document(text:String):java.io.File {
            val f=temp.newFile()
            f.outputStream().use { out ->
                val w=PdfWriter(out)
                fun write(n:Int,value:String)=w.write(n,PdfLexer(BytesSource(value.toByteArray()),native=false).readObject())
                w.header("1.7")
                write(1,"<< /Type /Catalog /Pages 2 0 R >>")
                write(2,"<< /Type /Pages /Kids [3 0 R] /Count 1 /MediaBox [0 0 612 792] /Resources << /Font << /F1 5 0 R >> >> >>")
                write(3,"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>")
                val bytes="BT /F1 12 Tf ($text) Tj ET".toByteArray()
                w.writeStream(4,ir.solina.files.core.pdf.PdfDictionary(),bytes.size.toLong()) {it.write(bytes)}
                write(5,"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
                w.finish(1,6,byteArrayOf(1,2))
            }
            return f
        }
        val a=document("hello")
        val b=document("world")
        val output=java.io.File(temp.root,"merged.pdf")
        val progress=ArrayList<ir.solina.files.core.fs.OpProgress>()
        ir.solina.files.core.pdf.PdfMerger.merge(listOf(a.path,b.path),output.path).collect {progress+=it}
        assertTrue(progress.last() is ir.solina.files.core.fs.OpProgress.Finished)
        PdfFile.open(BytesSource(output.readBytes())).use { doc ->
            val pages=doc.pages()
            assertEquals(2,pages.size)
            val contents=pages.map { page ->
                val stream=doc.resolve(page.dictionary["Contents"]) as ir.solina.files.core.pdf.PdfStream
                doc.streamBytes(stream).toString(Charsets.UTF_8)
            }
            assertTrue(contents[0].contains("hello"))
            assertTrue(contents[1].contains("world"))
        }
        val broken=temp.newFile().apply {writeText("%PDF-1.7\nbroken")}
        val bad=java.io.File(temp.root,"bad.pdf")
        assertTrue(runCatching {ir.solina.files.core.pdf.PdfMerger.merge(listOf(a.path,broken.path),bad.path).collect {}}.isFailure)
        assertFalse(bad.exists())
        assertFalse(temp.root.listFiles()!!.any {it.name.startsWith(".solina-")})
        val before=output.readBytes()
        assertTrue(runCatching {ir.solina.files.core.pdf.PdfMerger.merge(listOf(a.path,b.path),output.path).collect {}}.isFailure)
        assertArrayEquals(before,output.readBytes())
    }

    @Test fun nativeOrthogonalGeometryIsExact() {
        val rng = Random(38)
        repeat(60) {
            val w = 1 + rng.nextInt(45); val h = 1 + rng.nextInt(60)
            val pix = IntArray(w*h) { rng.nextInt() }
            for (quarter in 0..3) for (flipH in listOf(false,true)) for (flipV in listOf(false,true)) {
                val dw = if (quarter % 2 == 0) w else h
                val dh = if (quarter % 2 == 0) h else w
                val expected = IntArray(dw*dh) { i ->
                    val x = if (flipH) dw-1-i%dw else i%dw
                    val y = if (flipV) dh-1-i/dw else i/dw
                    val (u,v) = when (quarter) {
                        0 -> x to y
                        1 -> y to (h-1-x)
                        2 -> (w-1-x) to (h-1-y)
                        else -> (w-1-y) to x
                    }
                    pix[v*w+u]
                }
                val got = ImageGeometry.nativeTransform(pix,w,h,quarter,flipH,flipV)!!
                assertEquals(dw,got.width); assertEquals(dh,got.height); assertArrayEquals(expected,got.pixels)
            }
        }
        assertNull(NativeBridge.tryToolImageGeometry(intArrayOf(1),2,1,1,0))
        assertNull(NativeBridge.tryToolImageGeometry(intArrayOf(1),1,1,4,0))
    }

    @Test fun jsonNativeTreeAndFormattingAreLossless() {
        val ordinary = """{"name":"سولینا","array":[1,true,false,null,{"a":"🙂"}],"empty":{}}"""
        assertNotNull(JsonNative.parse(ordinary))
        // The old Android-compatible host jar has unordered object keys.
        // Match semantic members and explicitly verify Rust's source order.
        val jvm = JsonTool.parse(ordinary,false).getOrThrow() as JsonObjectNode
        val rust = JsonTool.parse(ordinary).getOrThrow() as JsonObjectNode
        assertEquals(jvm.children.associateBy { it.key }, rust.children.associateBy { it.key })
        assertEquals(listOf("name", "array", "empty"), rust.children.map { it.key })
        val exact = """{"number":-123456789012345678901.2300e+999,"unicode":"\uD83D\uDE42","key.a":1,"key":{"a":2}}"""
        val compact = JsonTool.minify(exact).getOrThrow()
        assertTrue(compact.contains("-123456789012345678901.2300e+999"))
        val tree = JsonTool.parse(exact).getOrThrow() as JsonObjectNode
        assertEquals("🙂",(tree.children[1] as JsonValueNode).value)
        val other = tree.children[3] as JsonObjectNode
        assertNotEquals(tree.children[2].path,other.children[0].path)
        assertEquals(tree,JsonTool.parse(JsonTool.pretty(exact).getOrThrow()).getOrThrow())
        assertEquals("\"سلام\"",JsonTool.minify("\"سلام\"").getOrThrow())
        assertEquals("\"سلام\"",JsonTool.minify("\"سلام\"",false).getOrThrow())
        assertNull(NativeBridge.tryToolBytes(32,"1 2".toByteArray(),0))
        assertNotNull(JsonTool.validate("1 2"))
        assertNotNull(JsonTool.validate("[".repeat(130)+"0"+"]".repeat(130)))
        assertNull(JsonTool.validate("{legacy:'value'}"))
    }

    @Test fun textBatchStagesAndDoesNotClobberExistingFile() {
        val dir = temp.newFolder()
        val invalid = temp.newFile("binary.dat").apply { writeBytes(byteArrayOf(0,1,2)) }
        val a = temp.newFile("a.txt").apply { writeText("سلام\r\nA") }
        val b = temp.newFile("b.txt").apply { writeBytes("B🙂\n".toByteArray(Charsets.UTF_16LE)) }
        val old = java.io.File(dir,"merged.txt").apply { writeText("keep") }
        val result = TextBatch.merge(listOf(MergeInput(invalid),MergeInput(a),MergeInput(b,Charsets.UTF_16LE)),old,
            separator="---", addHeaders=false,lineEnding=LineEnding.CRLF)
        assertEquals("keep",old.readText())
        assertEquals("merged (2).txt",result.output.name)
        assertEquals(listOf("binary.dat"),result.skipped)
        assertEquals("سلام\r\nA\r\n---B🙂\r\n",TextEncoding.decode(result.output.readBytes()).text)
        assertEquals(2,result.files)
        val big = temp.newFile("large.txt")
        java.io.RandomAccessFile(big,"rw").use { it.setLength(16L*1024*1024+1) }
        val converted = TextBatch.transcode(listOf(MergeInput(a),MergeInput(big)),dir,Charsets.UTF_16BE,".utf16")
        assertNotNull(converted[0].output); assertNull(converted[1].output)
        assertEquals("سلام\r\nA",converted[0].output!!.readText(Charsets.UTF_16BE))
        assertTrue(runCatching { TextBatch.merge(listOf(MergeInput(invalid)),java.io.File(dir,"empty.txt")) }.isFailure)
        assertFalse(java.io.File(dir,"empty.txt").exists())
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test fun splitMergeNativeAndCompatibilityRoundTrip() = kotlinx.coroutines.runBlocking {
        val split = ir.solina.files.core.tools.FileSplitter
        val bySize = ir.solina.files.core.tools.SplitMethod.BySize(200_000)
        val local = ir.solina.files.core.fs.LocalFileAccess
        assertTrue(NativeBridge.supportsFileParts())
        assertEquals(Long.MAX_VALUE / 2 + 1, split.partSize(Long.MAX_VALUE, ir.solina.files.core.tools.SplitMethod.ByCount(2)))
        assertEquals(2, split.partCount(Long.MAX_VALUE, Long.MAX_VALUE / 2 + 1))
        val data = ByteArray(400_123).also(Random(493)::nextBytes)
        val src = temp.newFile("نمونه😀.bin").apply { writeBytes(data) }
        val compatibility = object : ir.solina.files.core.fs.FileAccess by local {}
        for (access in listOf(local, compatibility)) {
            val dir = temp.newFolder()
            val events = ArrayList<ir.solina.files.core.fs.OpProgress>()
            split.split(src.path, dir.path, bySize, from = access, to = access).collect { events += it }
            val finish = events.last() as ir.solina.files.core.fs.OpProgress.Finished
            assertEquals(3, finish.okCount)
            val parts = finish.created.map { java.io.File(it) }
            assertEquals(listOf(200_000L,200_000L,123L), parts.map { it.length() })
            var at = 0
            for (file in parts) {
                val n = file.length().toInt()
                assertArrayEquals(data.copyOfRange(at, at+n), file.readBytes())
                at += n
            }
            val out = java.io.File(dir, "joined.bin")
            split.merge(finish.created, out.path, access, access).collect {}
            assertArrayEquals(data, out.readBytes())
            assertArrayEquals(data, src.readBytes())
            assertTrue(runCatching { split.merge(finish.created, out.path, access, access).collect {} }.isFailure)
            assertArrayEquals(data, out.readBytes())
            assertTrue(dir.listFiles()!!.none { it.name.endsWith(".parts") })
        }
        // A compatibility stream ending early must not expose a partial file.
        val short = object : ir.solina.files.core.fs.FileAccess by local {
            override fun openInput(file: java.io.File): java.io.InputStream =
                java.io.ByteArrayInputStream(byteArrayOf(1))
        }
        val failed = temp.newFolder()
        assertTrue(runCatching {
            split.split(src.path,failed.path,bySize,from=short,to=local).collect {}
        }.isFailure)
        assertTrue(failed.listFiles()!!.isEmpty())
    }

    @Test fun nativeFilePartsCancellationAndConflictAreNotReplayed() {
        val dir = temp.newFolder()
        val src = java.io.File(dir,"source").apply { writeBytes(ByteArray(300_000) { 5 }) }
        val a = java.io.File(dir,"a")
        val b = java.io.File(dir,"b")
        val lengths = longArrayOf(200_000,100_000)
        val paths = arrayOf(a.path,b.path)
        val cancel = kotlinx.coroutines.CancellationException("cancelled")
        val failure = runCatching {
            NativeBridge.runFileParts(arrayOf(src.path),paths,lengths,true,".solina-test.parts",
                java.util.function.LongConsumer { if (it >= 128 * 1024) throw cancel })
        }.exceptionOrNull()
        assertSame(cancel,failure)
        assertFalse(a.exists()); assertFalse(b.exists())
        assertFalse(java.io.File(dir,".solina-test.parts").exists())
        var injected = false
        val result = NativeBridge.runFileParts(arrayOf(src.path),paths,lengths,true,".solina-test.parts",
            java.util.function.LongConsumer { if (it >= 128 * 1024 && !injected) {
                injected=true; b.writeText("do not overwrite")
            } })
        assertEquals(2,result)
        assertEquals("do not overwrite",b.readText())
        assertFalse(a.exists())
        assertFalse(java.io.File(dir,".solina-test.parts").exists())
    }

    @Test fun hexNativeEditPlansPreserveDocumentAndUndoSemantics() {
        val rng = Random(783)
        val original = ByteArray(32_768) { (it % 7).toByte() }
        val a = temp.newFile("native.hex").apply { writeBytes(original) }
        val b = temp.newFile("jvm.hex").apply { writeBytes(original) }
        val pattern = byteArrayOf(0,1,2)
        val replacement = byteArrayOf(9,8,7)
        val engine = ir.solina.files.core.hex.HexEditNative
        val expected = (0..original.size-pattern.size).filter { i -> pattern.indices.all { j -> original[i+j] == pattern[j] } }.toIntArray()
        assertArrayEquals(expected,engine.matches(original,pattern,Int.MAX_VALUE))
        ir.solina.files.core.hex.HexDocument(ir.solina.files.core.hex.FileChannelByteSource(a)).use { rust ->
            ir.solina.files.core.hex.HexDocument(ir.solina.files.core.hex.FileChannelByteSource(b),native=false).use { jvm ->
                fun equal() {
                    assertEquals(jvm.modifiedCount,rust.modifiedCount)
                    assertArrayEquals(jvm.read(0,original.size),rust.read(0,original.size))
                    assertEquals(jvm.modifiedOffsets(0,original.size.toLong()),rust.modifiedOffsets(0,original.size.toLong()))
                    assertEquals(jvm.canUndo,rust.canUndo); assertEquals(jvm.canRedo,rust.canRedo)
                }
                val bytes = ByteArray(10_000).also(rng::nextBytes)
                assertEquals(jvm.write(2000,bytes),rust.write(2000,bytes))
                equal()
                assertEquals(jvm.undo(),rust.undo()); equal()
                assertEquals(jvm.redo(),rust.redo()); equal()
                assertEquals(jvm.replaceAll(pattern,replacement),rust.replaceAll(pattern,replacement)); equal()
                repeat(8) { assertEquals(jvm.undo(),rust.undo()) }; equal()
                repeat(3) { assertEquals(jvm.redo(),rust.redo()) }; equal()
                assertTrue(rust.modifiedCount>4096)
                assertEquals(jvm.save(),rust.save())
                equal()
                assertArrayEquals(b.readBytes(),a.readBytes())
            }
        }
        val sparse = sortedMapOf(0L to 1.toByte(),1L to 2.toByte(),(Long.MAX_VALUE-1) to 3.toByte())
        val runs = engine.runs(sparse.entries.toList())!!
        assertEquals(listOf(0L,Long.MAX_VALUE-1),runs.map { it.offset })
        assertArrayEquals(byteArrayOf(1,2),runs[0].bytes)
        assertArrayEquals(byteArrayOf(3),runs[1].bytes)
        assertArrayEquals(byteArrayOf(0b00000101),engine.delta(byteArrayOf(1,2,3),byteArrayOf(0,2,4)))
    }

    @Test fun markdownNativeMatchesJvmAndPreservesUnicode() {
        val links = ir.solina.files.core.markdown.MarkdownLinks
        val base = "/docs/فارسی/😀"
        val samples = listOf("", "#", "#a%20b", "HTTPS://example.org/a#b", "mailto:a@b",
            "javascript:alert(0)", "file:///a/../x?q#م", "FiLe://a/😀", "?a#b",
            "../😀/%D8%A7%20b.png#%23", "a%00b", "a%G0", "a%20😀", "/../../b", "//x/y",
            "رابط#%D8%B3%D9%84%D8%A7%D9%85", "路径/ü", "C:/file")
        for (link in samples) {
            assertEquals(link,links.resolveJvm(base,link),links.nativeResolve(base,link))
            assertEquals(links.resolveJvm(base,link),links.resolve(base,link))
        }
        val r = Random(71)
        val pieces = listOf("a","😀","فارسی","/","..","%20","%2f","%G4","#","?","+",".")
        repeat(1500) {
            val link = buildString { repeat(r.nextInt(20)) { append(pieces[r.nextInt(pieces.size)]) } }
            assertEquals(link,links.resolveJvm(base,link),links.nativeResolve(base,link))
        }
        assertNull(links.nativeResolve(base,"%FF"))
        assertEquals(links.resolveJvm(base,"%FF"),links.resolve(base,"%FF"))
        assertNull(links.nativeResolve(base,"\uD800"))
    }

    @Test fun imageNativeColorMatrixMatchesScalarReference() {
        val identity = floatArrayOf(1f,0f,0f,0f,0f, 0f,1f,0f,0f,0f,
            0f,0f,1f,0f,0f, 0f,0f,0f,1f,0f)
        val rng = Random(57)
        val pixels = IntArray(4096) { rng.nextInt() or 0xff000000.toInt() }
        assertArrayEquals(pixels,ImageGeometry.nativeFilter(pixels,identity))
        repeat(20) {
            val m = identity.copyOf()
            for (j in 0 until 15) m[j] = if (j % 5 == 4) rng.nextFloat()*128-64 else rng.nextFloat()*2-0.8f
            val got = ImageGeometry.nativeFilter(pixels,m)!!
            for (i in pixels.indices) {
                val c = pixels[i]
                val rgb = IntArray(3) { k -> c ushr (16-8*k) and 255 }
                for (j in 0..2) {
                    val o=j*5
                    val expected = (m[o]*rgb[0]+m[o+1]*rgb[1]+m[o+2]*rgb[2]+m[o+3]*255f+m[o+4]).coerceIn(0f,255f)
                    val value = got[i] ushr (16-8*j) and 255
                    assertTrue(kotlin.math.abs(Math.round(expected)-value)<=1)
                }
                assertEquals(255,got[i] ushr 24)
            }
        }
        assertNull(ImageGeometry.nativeFilter(intArrayOf(0x00112233),identity))
        assertNull(ImageGeometry.nativeFilter(pixels,identity.copyOf().apply { this[0]=Float.NaN }))
    }

    @Test fun queueRecordRustIsByteCompatibleWithJava() {
        val codec = ir.solina.files.core.fs.QueueCodec
        val base = temp.newFolder()
        val src = java.io.File(base,"مبدأ😀").apply { mkdir() }
        val dst = java.io.File(base,"مقصد").apply { mkdir() }
        val files = listOf("سلام😀","中文","plain").map { name ->
            java.io.File(src,name).apply { writeText(name) }.let { ir.solina.files.core.model.FileItem.of(it) }
        }
        val r = ir.solina.files.core.fs.TransferRequest(files,src.path,dst.path,true,
            ir.solina.files.core.fs.Conflict.OVERWRITE,true)
        val native = codec.nativeEncode(r)!!
        assertArrayEquals(codec.encode(r,false),native)
        assertEquals(r.copy(items=files.drop(1)),codec.nativeDecode(native,r.id,1))
        assertEquals(r,codec.decode(native,r.id,0,false))
        val arbitrary = r.copy(source="/a/\u0000\uD800")
        assertArrayEquals(codec.encode(arbitrary,false),codec.nativeEncode(arbitrary))
        repeat(300) { i ->
            val custom = r.copy(items=files.map { file ->
                file.copy(path=file.path + "ا😀".repeat(i%40),size=Long.MAX_VALUE-i, lastModified= -i.toLong())
            })
            assertArrayEquals(codec.encode(custom,false),codec.nativeEncode(custom))
        }
        for (i in listOf(0,1,123,Int.MAX_VALUE)) {
            val cursor=codec.cursor(i,false)
            assertArrayEquals(cursor,codec.cursor(i,true))
            assertEquals(i,codec.cursor(cursor,true))
        }
        val damaged=native.copyOf().apply { this[10]=(this[10].toInt() xor 1).toByte() }
        assertNull(codec.nativeDecode(damaged,r.id,0))
        assertTrue(runCatching { codec.decode(damaged,r.id,0,true) }.isFailure)
        val dir=temp.newFolder()
        val store=ir.solina.files.core.fs.QueueJournal(dir,true)
        store.save(r);store.checkpoint(r.id,1)
        assertEquals(listOf(r.copy(items=files.drop(1))),ir.solina.files.core.fs.QueueJournal(dir,false).load { fail() })
        java.io.File(dir,r.id+".cursor").appendText("corrupt")
        var errors=0
        assertTrue(store.load { errors++ }.isEmpty())
        assertEquals(1,errors)
        assertTrue(runCatching { store.save(r.copy(id="../bad")) }.isFailure)
        store.remove(r.id)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun queueRecoveryRejectsChangesLinksDuplicatesAndOutOfScope() {
        val base=temp.newFolder()
        val src=java.io.File(base,"src").apply { mkdir() }
        val dst=java.io.File(base,"dst").apply { mkdir() }
        val safe=java.io.File(src,"safe😀").apply { writeText("safe") }
        val changed=java.io.File(src,"changed").apply { writeText("old") }
        val busy=java.io.File(src,"busy").apply { writeText("original") }
        val folder=java.io.File(src,"folder").apply { mkdir() }
        val outside=java.io.File(base,"outside").apply { writeText("outside") }
        val link=java.io.File(src,"link")
        Files.createSymbolicLink(link.toPath(),safe.toPath())
        val files=listOf(safe,changed,busy,folder,outside,link,safe).map { ir.solina.files.core.model.FileItem.of(it) }
        java.io.File(dst,"busy").writeText("keep")
        changed.appendText("new")
        val r=ir.solina.files.core.fs.TransferRequest(files,src.path,dst.path,true,ir.solina.files.core.fs.Conflict.OVERWRITE,true)
        val packet=ir.solina.files.core.fs.QueueCodec.nativePacket(r)!!
        assertArrayEquals(intArrayOf(0),NativeBridge.tryQueueRecovery(packet))
        assertEquals(listOf(files[0]),r.recoverable(true))
        assertEquals(r.recoverable(false),r.recoverable(true))
        val copying=r.copy(move=false)
        assertEquals(listOf(files[0],files[3]),copying.recoverable(true))
        assertEquals(copying.recoverable(false),copying.recoverable(true))
        assertTrue(r.copy(fromRoot=true).recoverable().isEmpty())
        assertEquals("keep",java.io.File(dst,"busy").readText())
        assertTrue(safe.exists() && changed.exists() && outside.exists())
    }

    @Test fun verifiedNativeDirectoryCopyMatchesCompatibilityAndFailsSafely() {
        val source=temp.newFolder()
        val nested=java.io.File(source,"nested").apply { mkdir() }
        java.io.File(source,"empty").mkdir()
        val content=ByteArray(380_111).also(Random(493)::nextBytes)
        val file=java.io.File(nested,"بایت😀").apply { writeBytes(content) }
        java.io.File(source,"small").writeText("سلام")
        assertTrue(file.setLastModified(1_710_000_000_000L))
        val outputs=(0..1).map { java.io.File(temp.newFolder(),"tree") }
        assertTrue(NativeBridge.supportsCopyTree())
        val statuses=outputs.mapIndexed { i,dst ->
            val results=mutableListOf<ir.solina.files.core.fs.CopyResult>()
            var bytes=0L
            assertTrue(ir.solina.files.core.fs.VerifiedCopy.tree(source,dst,false,true,results,{ bytes+=it },native=i==0))
            assertEquals(content.size.toLong()+ "سلام".toByteArray().size,bytes)
            assertArrayEquals(content,java.io.File(dst,"nested/بایت😀").readBytes())
            assertTrue(java.io.File(dst,"empty").isDirectory)
            assertEquals(file.lastModified(),java.io.File(dst,"nested/بایت😀").lastModified())
            results.associate { java.io.File(it.source).name to it.status }
        }
        assertEquals(statuses[0],statuses[1])
        val dst=outputs.first()
        val copied=java.io.File(dst,"nested/بایت😀").apply { writeText("existing") }
        val results=mutableListOf<ir.solina.files.core.fs.CopyResult>()
        assertFalse(ir.solina.files.core.fs.VerifiedCopy.tree(source,dst,false,true,results,{}))
        assertEquals("existing",copied.readText())
        assertTrue(ir.solina.files.core.fs.VerifiedCopy.tree(source,dst,true,true,results,{}))
        assertArrayEquals(content,copied.readBytes())

        val interrupted=java.io.File(temp.newFolder(),"abort")
        val cancel=kotlinx.coroutines.CancellationException("cancel copy")
        val failure=runCatching {
            NativeBridge.runCopyTree(source.path,interrupted.path,".solina-test.part",false,false,
                java.util.function.LongConsumer { if (it>0) throw cancel })
        }.exceptionOrNull()
        assertSame(cancel,failure)
        assertTrue(interrupted.walkTopDown().none { it.name.endsWith(".part") || it.isFile })
        assertArrayEquals(content,file.readBytes())
        // A symlink at the destination must not be treated as a directory.
        val outside=temp.newFolder()
        val alias=java.io.File(temp.newFolder(),"alias")
        Files.createSymbolicLink(alias.toPath(),outside.toPath())
        assertFalse(ir.solina.files.core.fs.VerifiedCopy.tree(source,alias,true,true,mutableListOf(),{}))
        assertTrue(outside.listFiles()!!.isEmpty())
    }

    @Test fun nativeStagedPublicationNeverClobbersCompetingName() {
        val dir=temp.newFolder()
        val stage=java.io.File(dir,".solina-test.part").apply { writeText("complete") }
        val dest=java.io.File(dir,"out").apply { writeText("competing") }
        assertEquals(false,NativeBridge.tryPublishNewFile(stage.path,dest.path))
        assertEquals("competing",dest.readText())
        assertEquals("complete",stage.readText())
        assertTrue(dest.delete())
        assertEquals(true,NativeBridge.tryPublishNewFile(stage.path,dest.path))
        assertEquals("complete",dest.readText())
        assertFalse(stage.exists())
    }

}
