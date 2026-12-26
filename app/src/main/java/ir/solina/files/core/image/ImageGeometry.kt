package ir.solina.files.core.image

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge

/** Input is a tightly packed, already cropped, sRGB opaque pixel rectangle. */
internal object ImageGeometry {
    const val MAX_PIXELS = 2_097_152
    val enabled: Boolean get() = BuildConfig.NATIVE_IMAGE && NativeBridge.available
    data class Result(val width: Int, val height: Int, val pixels: IntArray)

    fun nativeFilter(pixels: IntArray, matrix: FloatArray): IntArray? {
        if (!enabled || pixels.isEmpty() || pixels.size > MAX_PIXELS || matrix.size != 20) return null
        return NativeBridge.tryToolImageFilter(pixels, matrix)?.takeIf { it.size == pixels.size }
    }

    fun nativeTransform(pixels: IntArray, w: Int, h: Int, quarter: Int, flipH: Boolean, flipV: Boolean): Result? {
        if (!enabled || w <= 0 || h <= 0 || w.toLong() * h != pixels.size.toLong() ||
            pixels.size > MAX_PIXELS || quarter !in 0..3) return null
        val flip = (if (flipH) 1 else 0) or (if (flipV) 2 else 0)
        val out = NativeBridge.tryToolImageGeometry(pixels, w, h, quarter, flip) ?: return null
        if (out.size != pixels.size) return null
        return if (quarter % 2 == 0) Result(w, h, out) else Result(h, w, out)
    }
}
