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
}
