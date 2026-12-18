package ir.solina.files.core.remote

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadListingTest {
    @Test(expected = IOException::class)
    fun unreadableDirectoryStopsUpload() {
        requireUploadListing(null) { "unreadable" }
    }

    @Test
    fun emptyDirectoryIsValid() {
        assertTrue(requireUploadListing(emptyArray()) { error("unexpected") }.isEmpty())
    }

    @Test
    fun keepsEveryChildInNameOrder() {
        val children = arrayOf(File("b"), File("a"))
        assertEquals(listOf(File("a"), File("b")), requireUploadListing(children) { error("unexpected") })
    }
}
