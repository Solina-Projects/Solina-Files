package ir.solina.files.core.download

import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import ir.solina.files.core.nativebridge.NativeBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Device-specific publication/recovery; only uses UUID-named test data. */
class DownloadPublicationTest {
    @Test fun mediaStoreKeepsExistingFileAndRecoversAlreadyPublishedRow() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.noBackupFilesDir, "download-test-${UUID.randomUUID()}")
        val name = "Solina-test-${UUID.randomUUID()}.bin"
        val rows = mutableSetOf<Uri>()
        fun prepared(data: ByteArray): Triple<DownloadItem, DownloadJournal, DownloadCheckpoint> {
            val id = UUID.randomUUID().toString()
            val journal = DownloadJournal(dir, id) { file, bytes ->
                check(NativeBridge.trySaveQueueRecord(file.path, bytes) == true)
            }
            journal.open(0).use { it.write(data); it.fd.sync() }
            val hash = ResumePolicy.sha(MessageDigest.getInstance("SHA-256").digest(data))
            val point = DownloadCheckpoint(data.size.toLong(), data.size.toLong(), "\"test\"", ResumePolicy.resource("https://example.test/a"), hash, true)
            journal.save(point)
            val item = DownloadItem(id, "https://example.test/a", name, DownloadStatus.FINALIZING,
                point.offset, point.total, null, null, null, System.currentTimeMillis())
            return Triple(item, journal, point)
        }
        try {
            val publisher = DownloadPublication(context, DownloadEngine.downloadsFolder())
            val (first, a, ap) = prepared(byteArrayOf(1, 2, 3))
            val published = publisher.publish(first, a, ap, {}) { rows += Uri.parse(it.destUri!!) }
            val firstUri = Uri.parse(published.destUri!!)
            assertArrayEquals(byteArrayOf(1, 2, 3), context.contentResolver.openInputStream(firstUri)!!.use { it.readBytes() })
            val (second, b, bp) = prepared(byteArrayOf(4, 5, 6))
            val other = publisher.publish(second, b, bp, {}) { rows += Uri.parse(it.destUri!!) }
            assertNotEquals(published.destUri, other.destUri)
            assertArrayEquals(byteArrayOf(1, 2, 3), context.contentResolver.openInputStream(firstUri)!!.use { it.readBytes() })
            assertArrayEquals(byteArrayOf(4, 5, 6), context.contentResolver.openInputStream(Uri.parse(other.destUri))!!.use { it.readBytes() })
            // Simulate process death after publishing but before DONE metadata.
            assertEquals(other.destUri, publisher.publish(other, b, bp, {}) { fail("unexpected new row") }.destUri)
            publisher.removePending(published)
            context.contentResolver.query(firstUri, arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        } finally {
            rows.forEach { context.contentResolver.delete(it, null, null) }
            dir.deleteRecursively()
        }
    }
}
