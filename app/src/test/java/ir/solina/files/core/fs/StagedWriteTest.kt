package ir.solina.files.core.fs

import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StagedWriteTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun failedWriterPreservesExistingFileAndCleansUp() {
        val file = folder.newFile().apply { writeText("old") }
        try {
            LocalFileAccess.stagedWrite(file) { it.write(42); throw IOException("full") }
            fail()
        } catch (_: IOException) {
            assertEquals("old", file.readText())
            assertEquals(1, folder.root.listFiles()!!.size)
        }
    }

    @Test fun successfulWriteReplacesFile() {
        val file = folder.newFile().apply { writeText("old") }
        LocalFileAccess.stagedWrite(file) { it.write("new".toByteArray()) }
        assertEquals("new", file.readText())
    }

    @Test fun changedDestinationIsPreserved() {
        val file = folder.newFile().apply { writeText("old") }
        val stamp = file.lastModified() to file.length()
        val result = runCatching {
            LocalFileAccess.stagedWrite(file, expected = stamp) { file.writeText("modified") }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals("modified", file.readText())
    }

    @Test fun missingDestinationCannotMatchZeroStamp() {
        val file = folder.root.resolve("gone")
        val failure = runCatching {
            LocalFileAccess.stagedWrite(file, expected = 0L to 0L) { it.write(1) }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun competingCreatorWinsWithoutReplacement() {
        val file = folder.root.resolve("late")
        val failure = runCatching {
            LocalFileAccess.stagedWrite(file, replace = false) { it.write(1); file.writeText("other") }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("other", file.readText())
        assertEquals(1, folder.root.listFiles()!!.size)
    }

    @Test fun cancelledVerificationKeepsOriginal() {
        val file = folder.newFile().apply { writeText("original") }
        val failure = runCatching {
            LocalFileAccess.stagedWrite(file, verify = { throw java.util.concurrent.CancellationException() }) { it.write(1) }
        }.exceptionOrNull()
        assertTrue(failure is java.util.concurrent.CancellationException)
        assertEquals("original", file.readText())
        assertEquals(1, folder.root.listFiles()!!.size)
    }

    @Test(timeout = 5000) fun pausedWorkerResumesAndHonoursCancellation() {
        for (cancel in listOf(false, true)) {
            val control = TransferControl()
            val job = kotlinx.coroutines.Job()
            control.paused.value = true
            val result = java.util.concurrent.FutureTask<Boolean> {
                try { control.checkpoint(job); true }
                catch (_: java.util.concurrent.CancellationException) { false }
            }
            kotlin.concurrent.thread(isDaemon = true) { result.run() }
            try {
                while (!job.children.any() && !result.isDone) Thread.sleep(1)
                assertFalse(result.isDone)
                if (cancel) job.cancel() else control.paused.value = false
                assertEquals(!cancel, result.get())
            } finally { job.cancel(); control.paused.value = false }
        }
    }
}
