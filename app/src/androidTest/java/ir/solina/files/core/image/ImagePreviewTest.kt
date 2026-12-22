package ir.solina.files.core.image

import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.pdf.view.Pdfium
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Random
import java.util.zip.InflaterInputStream

class ImagePreviewTest {
    @Test fun sampleNativeMatchesKotlinAndNeverOverflows() {
        val fixed = listOf(1 to 1, 4097 to 1, 6000 to 4000, 4096 to 4096, 65536 to 2,
            65536 to 65536, 0 to 32, -1 to 32, Int.MAX_VALUE to 1)
        val rng = Random(23)
        val dimensions = fixed + List(500) { rng.nextInt(70_000) to rng.nextInt(70_000) }
        for ((w, h) in dimensions) for (side in listOf(1, 512, 2048, 4096)) {
            val kotlin = ImageLimits.sample(w, h, side, 4_194_304L, native = false)
            assertEquals(kotlin, NativeBridge.tryPreviewSample(w, h, side, 4_194_304L))
            if (kotlin > 0) {
                assertEquals(1, Integer.bitCount(kotlin))
                val sw = ((w.toLong() + kotlin - 1) / kotlin).toInt()
                val sh = ((h.toLong() + kotlin - 1) / kotlin).toInt()
                assertTrue(ImageLimits.fits(sw, sh, side, 4_194_304L))
            }
        }
        assertEquals(0, ImageLimits.sample(32, 32, 0, 1, native = false))
        assertEquals(2, ImageLimits.sample(4096, 4096, 4096, ImageLimits.EDIT_PIXELS, native = false))
    }

    // Decode raw scanlines independently of Android, native and the encoder.
    private fun rgba(png: ByteArray, width: Int, height: Int): Pair<ByteArray, Int> {
        val idat = ByteArrayOutputStream()
        var at = 8
        var blocks = 0
        while (at < png.size) {
            val count = PngChunks.int(png, at)
            val kind = String(png, at + 4, 4, Charsets.US_ASCII)
            if (kind == "IDAT") { idat.write(png, at + 8, count); blocks++ }
            at += count + 12
        }
        val raw = InflaterInputStream(idat.toByteArray().inputStream()).use { it.readBytes() }
        assertEquals((width * 4 + 1) * height, raw.size)
        val result = ByteArray(width * height * 4)
        repeat(height) { y ->
            val start = y * (width * 4 + 1)
            assertEquals(0, raw[start].toInt())
            raw.copyInto(result, y * width * 4, start + 1, start + 1 + width * 4)
        }
        return result to blocks
    }

    @Test fun nativeAndFallbackPreserveEveryPixelAndNinePatchChunks() {
        val w = 512
        val h = 257
        val rng = Random(123)
        val pixels = IntArray(w * h) { rng.nextInt() }
        val extra = listOf(PngChunks.Chunk("npTc", byteArrayOf(1, 2, 3)), PngChunks.Chunk("npLb", byteArrayOf(4, 5)))
        val packed = ByteArrayOutputStream().apply {
            extra.forEach { write(it.type.toByteArray()); write(PngChunks.be(it.data.size)); write(it.data) }
        }.toByteArray()
        val native = requireNotNull(NativeBridge.tryEncodePreviewPng(pixels, w, h, packed))
        val fallback = PngChunks.encode(pixels, w, h, extra, native = false)
        val expected = ByteArray(pixels.size * 4)
        for ((i, c) in pixels.withIndex()) {
            expected[i * 4] = (c ushr 16).toByte()
            expected[i * 4 + 1] = (c ushr 8).toByte()
            expected[i * 4 + 2] = c.toByte()
            expected[i * 4 + 3] = (c ushr 24).toByte()
        }
        for (png in listOf(native, fallback)) {
            val meta = PngChunks.metadata(png)
            assertEquals(w, meta.width)
            assertEquals(h, meta.height)
            assertEquals(extra.map { it.type }, meta.chunks.map { it.type })
            extra.zip(meta.chunks).forEach { (a,b) -> assertArrayEquals(a.data, b.data) }
            val (decoded, blocks) = rgba(png, w, h)
            assertTrue(blocks > 1)
            assertArrayEquals(expected, decoded)
            assertTrue(PngChunks.hasNpTc(png.inputStream()))
        }
    }

    @Test fun boundsAndMalformedFilesFailBeforeDecoding() {
        assertThrows(IllegalArgumentException::class.java) { PngChunks.encode(IntArray(1), Int.MAX_VALUE, 2) }
        assertThrows(IllegalArgumentException::class.java) { PngChunks.encode(IntArray(1), 2, 2) }
        assertThrows(IllegalArgumentException::class.java) { PngChunks.encode(IntArray(1), 1, 1, listOf(PngChunks.Chunk("IHDR", byteArrayOf()))) }
        assertNull(NativeBridge.tryEncodePreviewPng(IntArray(1), 8192, 8192, byteArrayOf()))
        assertNull(NativeBridge.tryEncodePreviewPng(IntArray(1), 1, 1, byteArrayOf(1,2)))
        val png = PngChunks.encode(intArrayOf(-1), 1, 1, native = false)
        val damaged = png.copyOf().apply { this[16] = (this[16].toInt() xor 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) { PngChunks.metadata(damaged) }
        assertThrows(IllegalStateException::class.java) { PngChunks.metadata(png.copyOf(png.size - 12)) }
        val fake = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        assertThrows(IllegalArgumentException::class.java) { PngChunks.readBounded(fake) }
    }

    @Test fun pdfNativeRejectsOversizeAndShortBuffersBeforeEngine() {
        assertTrue(NativeBridge.available)
        val buffer = ByteBuffer.allocateDirect(4)
        assertEquals(-1, Pdfium.nRender(0, 0, buffer, Int.MAX_VALUE, 2, 0, 0, 1, 1, 0))
        assertEquals(-1, Pdfium.nRender(0, 0, buffer, 4096, 4096, 0, 0, 4096, 4096, 0))
        assertEquals(-1, Pdfium.nRender(0, 0, buffer, 1, 1, Int.MIN_VALUE, 0, 1, 1, 0))
        assertEquals(-1, Pdfium.nRender(0, 0, buffer, 2, 2, 0, 0, 2, 2, 0))
    }

    @Test fun pdfTargetsRespectAspectAndBothMemoryBudgets() {
        assertNull(ImageLimits.fit(Double.NaN, 10.0, 4096, ImageLimits.PDF_PIXELS))
        val (w, h) = requireNotNull(ImageLimits.fit(4096.0, 8192.0, 4096, ImageLimits.PDF_PIXELS))
        assertTrue(ImageLimits.fits(w, h, 4096, ImageLimits.PDF_PIXELS))
        assertTrue(kotlin.math.abs(h - w * 2) <= 1)
        val (longWidth, heights) = requireNotNull(ImageLimits.longLayout(DoubleArray(400) { 1.414 }, 1600))
        assertEquals(400, heights.size)
        assertTrue(heights.all { it > 0 })
        assertTrue(heights.sum() <= ImageLimits.MAX_LONG_SIDE)
        assertTrue(heights.sum().toLong() * longWidth <= ImageLimits.LONG_PIXELS)
        assertNull(ImageLimits.longLayout(DoubleArray(16_385) { 1.0 }, 1080))
        assertNull(ImageLimits.longLayout(doubleArrayOf(Double.POSITIVE_INFINITY), 1080))
    }
}
