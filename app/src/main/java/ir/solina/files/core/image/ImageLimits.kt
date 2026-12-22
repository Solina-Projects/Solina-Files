package ir.solina.files.core.image

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/** Shared limits for user-controlled raster dimensions, before allocation. */
internal object ImageLimits {
    const val MAX_SOURCE_SIDE = 65_536
    const val MAX_SOURCE_PIXELS = 256L * 1024 * 1024
    const val EDIT_PIXELS = 8L * 1024 * 1024
    const val PREVIEW_SIDE = 1280
    const val THUMB_SIDE = 512
    const val PDF_SIDE = 4096
    const val PDF_PIXELS = 4L * 1024 * 1024
    const val MAX_LONG_SIDE = 16_384
    const val LONG_PIXELS = 8L * 1024 * 1024

    fun sample(width: Int, height: Int, side: Int, pixels: Long, native: Boolean = BuildConfig.NATIVE_IMAGE): Int {
        if (native) NativeBridge.tryPreviewSample(width, height, side, pixels)?.let { return it }
        if (width !in 1..MAX_SOURCE_SIDE || height !in 1..MAX_SOURCE_SIDE ||
            width.toLong() * height > MAX_SOURCE_PIXELS || side <= 0 || pixels <= 0) return 0
        var sample = 1L
        while (true) {
            val w = (width + sample - 1) / sample
            val h = (height + sample - 1) / sample
            if (w <= side && h <= side && w * h <= pixels) return sample.toInt()
            sample *= 2
        }
    }

    /** Test returned dimensions too: a codec may round sample sizes differently. */
    fun fits(width: Int, height: Int, side: Int, pixels: Long): Boolean =
        width in 1..side && height in 1..side && width.toLong() * height <= pixels

    /** PDF sizes are floating point; preserve the aspect ratio with no integer overflow. */
    fun fit(width: Double, height: Double, side: Int, pixels: Long): Pair<Int, Int>? {
        if (!width.isFinite() || !height.isFinite() || width <= 0 || height <= 0 || side <= 0 || pixels <= 0) return null
        val ratio = height / width
        if (!ratio.isFinite() || ratio <= 0) return null
        val w = floor(minOf(width, side.toDouble(), side / ratio, sqrt(pixels.toDouble() / ratio))).coerceAtLeast(1.0)
        val h = floor(w * ratio).coerceIn(1.0, side.toDouble())
        val result = w.toInt() to h.toInt()
        return result.takeIf { fits(it.first, it.second, side, pixels) }
    }

    /** Largest uniform page width fitting all pages in a bounded long image.
     * Each page gets at least one row; no truncation or hidden pages.
     */
    fun longLayout(aspects: DoubleArray, maxWidth: Int): Pair<Int, IntArray>? {
        if (aspects.isEmpty() || aspects.size > MAX_LONG_SIDE || maxWidth <= 0 ||
            aspects.any { !it.isFinite() || it <= 0 }) return null
        fun layout(width: Int): IntArray? {
            var total = 0L
            val heights = IntArray(aspects.size)
            for (i in aspects.indices) {
                val h = floor(width * aspects[i]).coerceAtLeast(1.0)
                if (!h.isFinite() || h > PDF_SIDE || h * width > PDF_PIXELS) return null
                heights[i] = h.toInt()
                total += heights[i]
                if (total > MAX_LONG_SIDE || total * width > LONG_PIXELS) return null
            }
            return heights
        }
        var lo = 1
        var hi = min(maxWidth, PDF_SIDE)
        var best: Pair<Int, IntArray>? = null
        while (lo <= hi) {
            val mid = lo + (hi - lo) / 2
            val heights = layout(mid)
            if (heights == null) hi = mid - 1 else { best = mid to heights; lo = mid + 1 }
        }
        return best
    }
}
