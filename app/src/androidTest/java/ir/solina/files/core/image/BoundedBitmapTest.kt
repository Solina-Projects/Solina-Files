package ir.solina.files.core.image

import org.junit.Assert.*
import org.junit.Test

class BoundedBitmapTest {
    @Test fun bitmapDecodeNeverExceedsRequestedSideOrPixels() {
        val w = 1025
        val h = 513
        val png = PngChunks.encode(IntArray(w * h) { 0xff224466.toInt() }, w, h)
        val bitmap = requireNotNull(BoundedImages.decode(png, 256, 65_536))
        try {
            assertTrue(ImageLimits.fits(bitmap.width, bitmap.height, 256, 65_536))
            assertEquals(0xff224466.toInt(), bitmap.getPixel(0, 0))
            assertNull(BoundedImages.decode(png, 256, 65_536, maxBytes = 2))
        } finally { bitmap.recycle() }
    }
}
