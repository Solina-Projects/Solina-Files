/*
 * Optional host JVM benchmark (not an Android-device benchmark).
 * Compile with the same Kotlin compiler and classpath as ImagePreviewTest
 * plus this source; run with the RELEASE solina_native library on java.library.path.
 * Thread allocations measure JVM heap only, not Rust heap or total RSS.
 */
import ir.solina.files.core.image.PngChunks
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.system.measureNanoTime

// Baseline from the old algorithm: whole raw image, level 9, single IDAT.
private fun legacy(pixels: IntArray, w: Int, h: Int): ByteArray {
    fun be(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    val raw = ByteArray(h * (1 + w * 4))
    var i = 0
    repeat(h) { y ->
        raw[i++] = 0
        repeat(w) { x ->
            val p = pixels[y * w + x]
            raw[i++] = (p ushr 16).toByte(); raw[i++] = (p ushr 8).toByte()
            raw[i++] = p.toByte(); raw[i++] = (p ushr 24).toByte()
        }
    }
    val compressed = ByteArrayOutputStream()
    val deflater = Deflater(Deflater.BEST_COMPRESSION)
    try {
        deflater.setInput(raw); deflater.finish()
        val tmp = ByteArray(64 * 1024)
        while (!deflater.finished()) compressed.write(tmp, 0, deflater.deflate(tmp))
    } finally { deflater.end() }
    val png = ByteArrayOutputStream()
    fun chunk(kind: String, data: ByteArray) {
        val code = kind.toByteArray(Charsets.US_ASCII)
        png.write(be(data.size)); png.write(code); png.write(data)
        png.write(be(CRC32().apply { update(code); update(data) }.value.toInt()))
    }
    png.write(PngChunks.SIGNATURE)
    val ihdr = ByteArrayOutputStream().apply { write(be(w)); write(be(h)); write(byteArrayOf(8,6,0,0,0)) }.toByteArray()
    chunk("IHDR", ihdr); chunk("IDAT", compressed.toByteArray()); chunk("IEND", byteArrayOf())
    return png.toByteArray()
}

fun main() {
    val w = 1024
    val h = 1024
    val random = Random(299)
    val cases = listOf(
        "pattern" to IntArray(w * h) { (0xff000000.toInt() or (((it / w / 32) * 5) shl 16) or ((it % w / 32) * 7 shl 8) or 60) },
        "noise" to IntArray(w * h) { random.nextInt() },
    )
    val mx = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean::class.java)
    if (mx.isThreadAllocatedMemorySupported && !mx.isThreadAllocatedMemoryEnabled) mx.isThreadAllocatedMemoryEnabled = true
    val thread = Thread.currentThread().id
    for ((label, pixels) in cases) {
        val engines = listOf<Pair<String, () -> ByteArray>>(
            "legacy" to { legacy(pixels, w, h) },
            "kotlin" to { PngChunks.encode(pixels, w, h, native = false) },
            "rust" to { PngChunks.encode(pixels, w, h, native = true) },
        )
        engines.forEach { (_, encode) -> repeat(2) { encode() } }
        val results = Array(3) { mutableListOf<Triple<Long, Long, Int>>() }
        repeat(5) { round ->
            repeat(3) { step ->
                val index = (round + step) % 3
                val before = mx.getThreadAllocatedBytes(thread)
                var output = byteArrayOf()
                val elapsed = measureNanoTime { output = engines[index].second() }
                val allocated = mx.getThreadAllocatedBytes(thread) - before
                results[index] += Triple(elapsed, allocated, output.size)
            }
        }
        engines.forEachIndexed { index, (name, _) ->
            val values = results[index]
            println("$label $name median_ms=${values.map { it.first }.sorted()[2] / 1e6} jvm_alloc_bytes=${values.map { it.second }.sorted()[2]} png_bytes=${values[0].third}")
        }
    }
}
