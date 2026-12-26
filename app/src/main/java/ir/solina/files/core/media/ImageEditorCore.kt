package ir.solina.files.core.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import ir.solina.files.core.image.BoundedImages
import ir.solina.files.core.image.ImageLimits
import ir.solina.files.core.image.ImageGeometry

// Batch C: image editor + EXIF editing core. Android framework only, plus the
// androidx.exifinterface dependency the app already ships. No new dependency.

enum class ImageFilter {
    NONE, GRAY, SEPIA, WARM, COOL
}

enum class CropPreset(val aspect: Float?) {
    FREE(null),
    SQUARE(1f),
    RATIO_4_3(4f / 3f),
    RATIO_16_9(16f / 9f),
}

data class ExifInfo(
    val make: String?,
    val model: String?,
    val dateTime: String?,
    val description: String?,
    val artist: String?,
    val orientation: Int,
    val latitude: Double?,
    val longitude: Double?,
    val width: Int,
    val height: Int,
)

data class ImageEdit(
    val rotationDegrees: Int = 0,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
    val crop: CropPreset = CropPreset.FREE,
    val brightness: Int = 0,
    val contrast: Int = 0,
    val filter: ImageFilter = ImageFilter.NONE,
) {
    val isIdentity: Boolean
        get() = rotationDegrees % 360 == 0 && !flipHorizontal && !flipVertical &&
            crop == CropPreset.FREE && brightness == 0 && contrast == 0 && filter == ImageFilter.NONE
}

object ImageEditorCore {

    internal fun loadForEdit(file: File, maxDim: Int = 4096): BoundedImages.Decoded? =
        BoundedImages.decodeFile(file, maxDim, ImageLimits.EDIT_PIXELS)

    fun loadBitmap(file: File, maxDim: Int = 4096): Bitmap? = loadForEdit(file, maxDim)?.bitmap

    fun previewSource(source: Bitmap): Bitmap = BoundedImages.preview(source)

    fun readExif(file: File): ExifInfo? {
        return runCatching {
            val exif = ExifInterface(file.path)
            val latLong = exif.latLong
            val w = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
            val h = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
            ExifInfo(
                make = exif.getAttribute(ExifInterface.TAG_MAKE),
                model = exif.getAttribute(ExifInterface.TAG_MODEL),
                dateTime = exif.getAttribute(ExifInterface.TAG_DATETIME),
                description = exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION),
                artist = exif.getAttribute(ExifInterface.TAG_ARTIST),
                orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL),
                latitude = latLong?.get(0),
                longitude = latLong?.get(1),
                width = w,
                height = h,
            )
        }.getOrNull()
    }

    // Writes the editable EXIF fields in place. Returns false when the file
    // cannot be written (read-only file, unsupported format, no EXIF segment).
    fun writeExif(file: File, info: ExifInfo): Boolean {
        return runCatching {
            val exif = ExifInterface(file.path)
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, info.description)
            exif.setAttribute(ExifInterface.TAG_ARTIST, info.artist)
            exif.setAttribute(ExifInterface.TAG_DATETIME, info.dateTime)
            if (info.latitude != null && info.longitude != null) {
                exif.setLatLong(info.latitude, info.longitude)
            } else {
                exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, null)
                exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, null)
                exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, null)
                exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, null)
            }
            exif.saveAttributes()
            true
        }.getOrDefault(false)
    }

    // Removes the editable EXIF fields in place. Camera make/model and the
    // capture date are kept, because wiping the capture date breaks sorting
    // in galleries; only description, artist and location are cleared.
    fun clearLocationAndNotes(file: File): Boolean {
        return runCatching {
            val exif = ExifInterface(file.path)
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, null)
            exif.setAttribute(ExifInterface.TAG_ARTIST, null)
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, null)
            exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, null)
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, null)
            exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, null)
            exif.saveAttributes()
            true
        }.getOrDefault(false)
    }

    fun centeredCropRect(aspect: Float?, width: Int, height: Int): RectF {
        if (aspect == null || width <= 0 || height <= 0) return RectF(0f, 0f, width.toFloat(), height.toFloat())
        val imageAspect = width.toFloat() / height.toFloat()
        return if (imageAspect > aspect) {
            val cropW = height * aspect
            RectF((width - cropW) / 2f, 0f, (width + cropW) / 2f, height.toFloat())
        } else {
            val cropH = width / aspect
            RectF(0f, (height - cropH) / 2f, width.toFloat(), (height + cropH) / 2f)
        }
    }

    // Applies crop, rotate, flip, brightness, contrast and one color filter.
    // The caller owns the source bitmap; an identity edit may return that same bitmap.
    fun applyEdit(source: Bitmap, edit: ImageEdit): Bitmap {
        val rotation = ((edit.rotationDegrees % 360) + 360) % 360
        val cropRect = centeredCropRect(edit.crop.aspect, source.width, source.height)
        val crop = cropRect.width() < source.width || cropRect.height() < source.height
        val left = if (crop) cropRect.left.toInt().coerceIn(0, source.width - 1) else 0
        val top = if (crop) cropRect.top.toInt().coerceIn(0, source.height - 1) else 0
        val width = if (crop) cropRect.width().toInt().coerceIn(1, source.width - left) else source.width
        val height = if (crop) cropRect.height().toInt().coerceIn(1, source.height - top) else source.height
        val transform = rotation != 0 || edit.flipHorizontal || edit.flipVertical
        val nativeResult = if (transform && rotation % 90 == 0 && ImageGeometry.enabled &&
            source.config == Bitmap.Config.ARGB_8888 && !source.hasAlpha() &&
            (Build.VERSION.SDK_INT < 26 || source.colorSpace?.isSrgb == true) &&
            width.toLong() * height in 1L..ImageGeometry.MAX_PIXELS.toLong()) {
            val pixels = IntArray(width * height)
            source.getPixels(pixels, 0, width, left, top, width, height)
            ImageGeometry.nativeTransform(pixels, width, height, rotation / 90, edit.flipHorizontal, edit.flipVertical)?.let {
                Bitmap.createBitmap(it.width, it.height, Bitmap.Config.ARGB_8888).apply {
                    density = source.density
                    setHasAlpha(false)
                    setPixels(it.pixels, 0, it.width, 0, 0, it.width, it.height)
                }
            }
        } else null
        var current = nativeResult ?: run {
            var compat = if (crop) Bitmap.createBitmap(source, left, top, width, height) else source
            val matrix = Matrix()
            if (rotation != 0) matrix.postRotate(rotation.toFloat())
            val scaleX = if (edit.flipHorizontal) -1f else 1f
            val scaleY = if (edit.flipVertical) -1f else 1f
            if (scaleX < 0f || scaleY < 0f) matrix.postScale(scaleX, scaleY)
            if (!matrix.isIdentity) {
                val previous = compat
                compat = Bitmap.createBitmap(previous, 0, 0, previous.width, previous.height, matrix, true)
                if (previous !== source && compat !== previous) previous.recycle()
            }
            compat
        }
        val colorMatrix = buildColorMatrix(edit)
        if (colorMatrix != null) {
            val w = current.width
            val h = current.height
            val pixels = if (ImageGeometry.enabled && current.config == Bitmap.Config.ARGB_8888 &&
                !current.hasAlpha() && (Build.VERSION.SDK_INT < 26 || current.colorSpace?.isSrgb == true) &&
                w.toLong() * h in 1L..ImageGeometry.MAX_PIXELS.toLong()) {
                val input = IntArray(w * h)
                current.getPixels(input, 0, w, 0, 0, w, h)
                ImageGeometry.nativeFilter(input, colorMatrix.array)
            } else null
            val filtered = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            if (pixels != null) {
                filtered.density = current.density
                filtered.setHasAlpha(false)
                filtered.setPixels(pixels, 0, w, 0, 0, w, h)
            } else {
                val canvas = Canvas(filtered)
                val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(colorMatrix) }
                canvas.drawBitmap(current, 0f, 0f, paint)
            }
            if (filtered !== current && current !== source) current.recycle()
            current = filtered
        }
        return current
    }

    private fun buildColorMatrix(edit: ImageEdit): ColorMatrix? {
        var result: ColorMatrix? = null
        if (edit.brightness != 0 || edit.contrast != 0) {
            val contrastScale = 1f + edit.contrast / 100f
            val translate = (-0.5f * contrastScale + 0.5f) * 255f + edit.brightness * 2.55f
            val cm = ColorMatrix(
                floatArrayOf(
                    contrastScale, 0f, 0f, 0f, translate,
                    0f, contrastScale, 0f, 0f, translate,
                    0f, 0f, contrastScale, 0f, translate,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            result = cm
        }
        val filterMatrix: ColorMatrix? = when (edit.filter) {
            ImageFilter.NONE -> null
            ImageFilter.GRAY -> ColorMatrix().apply { setSaturation(0f) }
            ImageFilter.SEPIA -> ColorMatrix(
                floatArrayOf(
                    0.393f, 0.769f, 0.189f, 0f, 0f,
                    0.349f, 0.686f, 0.168f, 0f, 0f,
                    0.272f, 0.534f, 0.131f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            ImageFilter.WARM -> ColorMatrix(
                floatArrayOf(
                    1.1f, 0f, 0f, 0f, 8f,
                    0f, 1.0f, 0f, 0f, 0f,
                    0f, 0f, 0.9f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            ImageFilter.COOL -> ColorMatrix(
                floatArrayOf(
                    0.9f, 0f, 0f, 0f, 0f,
                    0f, 1.0f, 0f, 0f, 0f,
                    0f, 0f, 1.1f, 0f, 8f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
        }
        if (filterMatrix != null) {
            if (result == null) result = filterMatrix else result.postConcat(filterMatrix)
        }
        return result
    }

    // Saves the edited bitmap as a new JPEG next to the source file and
    // copies the editable EXIF fields over. The saved pixels already carry
    // the rotation, so orientation is stored as normal.
    fun saveEdited(source: File, bitmap: Bitmap, quality: Int = 92): File? {
        val base = source.nameWithoutExtension
        var candidate = File(source.parentFile, base + "_edited.jpg")
        var n = 2
        while (candidate.exists()) {
            candidate = File(source.parentFile, base + "_edited_" + n + ".jpg")
            n++
        }
        return runCatching {
            FileOutputStream(candidate).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            }
            val sourceExif = readExif(source)
            if (sourceExif != null) {
                val outExif = ExifInterface(candidate.path)
                outExif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, sourceExif.description)
                outExif.setAttribute(ExifInterface.TAG_ARTIST, sourceExif.artist)
                outExif.setAttribute(ExifInterface.TAG_DATETIME, sourceExif.dateTime)
                if (sourceExif.latitude != null && sourceExif.longitude != null) {
                    outExif.setLatLong(sourceExif.latitude, sourceExif.longitude)
                }
                outExif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                outExif.saveAttributes()
            }
            candidate
        }.getOrNull()
    }

    fun orientationLabel(orientation: Int): String = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> "90"
        ExifInterface.ORIENTATION_ROTATE_180 -> "180"
        ExifInterface.ORIENTATION_ROTATE_270 -> "270"
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> "flip-H"
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> "flip-V"
        else -> "0"
    }

    fun clampLat(value: Double): Double = value.coerceIn(-90.0, 90.0)

    fun clampLon(value: Double): Double = value.coerceIn(-180.0, 180.0)
}
