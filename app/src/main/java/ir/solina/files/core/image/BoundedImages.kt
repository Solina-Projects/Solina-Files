package ir.solina.files.core.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/** Use Android's codecs (color, formats, decoding) with a preflight and a
 * postcondition. Never retry a bitmap decode at full size after rejection. */
internal object BoundedImages {
    const val MAX_ARTWORK_BYTES = 16 * 1024 * 1024

    data class Decoded(val bitmap: Bitmap, val originalWidth: Int, val originalHeight: Int)

    fun decodeFile(file: File, maxSide: Int, maxPixels: Long): Decoded? =
        decode(maxSide, maxPixels) { BitmapFactory.decodeFile(file.path, it) }

    fun decode(file: File, maxSide: Int, maxPixels: Long): Bitmap? =
        decodeFile(file, maxSide, maxPixels)?.bitmap

    fun decode(bytes: ByteArray, maxSide: Int, maxPixels: Long, maxBytes: Int = MAX_ARTWORK_BYTES): Bitmap? {
        if (bytes.isEmpty() || bytes.size > maxBytes) return null
        return decode(maxSide, maxPixels) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }?.bitmap
    }

    private fun decode(maxSide: Int, maxPixels: Long, decoder: (BitmapFactory.Options) -> Bitmap?): Decoded? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decoder(bounds)
        val sample = ImageLimits.sample(bounds.outWidth, bounds.outHeight, maxSide, maxPixels)
        if (sample <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = decoder(opts) ?: return null
        if (!ImageLimits.fits(bitmap.width, bitmap.height, maxSide, maxPixels) ||
            bitmap.allocationByteCount.toLong() > maxPixels * 4L) {
            bitmap.recycle()
            return null
        }
        return Decoded(bitmap, bounds.outWidth, bounds.outHeight)
    }

    fun preview(source: Bitmap, side: Int = ImageLimits.PREVIEW_SIDE): Bitmap {
        val (w, h) = requireNotNull(ImageLimits.fit(source.width.toDouble(), source.height.toDouble(), side, side.toLong() * side))
        return if (w == source.width && h == source.height) source
            else Bitmap.createScaledBitmap(source, w, h, true)
    }
}
