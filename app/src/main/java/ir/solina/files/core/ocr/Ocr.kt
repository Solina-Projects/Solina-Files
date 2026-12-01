package ir.solina.files.core.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Batch D, gap 19: on-device text recognition (OCR) via ML Kit.
// The Play-Services model is used (com.google.android.gms
// play-services-mlkit-text-recognition), so the model is not bundled in
// the APK and Google Play Services must be present and up to date on the
// device; see isPlayServicesAvailable. The recognizer reads Latin-script
// text (plus Chinese, Devanagari, Japanese and Korean with their own
// artifacts, which are not bundled here). Persian and Arabic script are
// NOT supported by ML Kit on-device recognition, and no native Tesseract
// dependency was added, so the UI says so plainly instead of pretending
// otherwise.
object Ocr {

    fun isPlayServicesAvailable(context: Context): Boolean = runCatching {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }.getOrDefault(true)

    suspend fun recognize(bitmap: Bitmap): Result<String> = runCatching {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val result = suspendCancellableCoroutine<Text> { cont ->
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resumeWithException(it) }
            }
            result.textBlocks.joinToString("\n") { it.text }
        } finally {
            recognizer.close()
        }
    }

    // Decode an image file down to a size ML Kit handles comfortably.
    // Full-resolution camera photos would only waste memory and time.
    suspend fun decodeForRecognition(file: File, maxSide: Int = 2048): Bitmap? = withContext(Dispatchers.IO) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val (w, h) = bounds.outWidth to bounds.outHeight
        if (w <= 0 || h <= 0) return@withContext null
        val ratio = maxOf(w, h) / maxSide
        val sample = if (ratio <= 1) 1 else Integer.highestOneBit(ratio)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeFile(file.path, opts)
    }
}
