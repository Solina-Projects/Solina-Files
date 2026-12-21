package ir.solina.files.core.fs

import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VerifiedCopyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun bothEnginesVerifyAndPreserveOldTargetOnCancellation() {
        val src = temp.newFile().apply { writeBytes(ByteArray(300001) { it.toByte() }) }
        val dir = temp.newFolder()
        val dst = dir.resolve("فایل")
        assertEquals(0, NativeBridge.tryVerifiedCopy(src.path, dst.path, dir.resolve("probe").path, false) {})
        for (native in listOf(false, true)) {
            dst.writeText("old")
            try {
                VerifiedCopy.file(src, dst, true, { if (it == 0L) throw CancellationException() }, native)
                fail()
            } catch (_: CancellationException) {}
            assertEquals("old", dst.readText())
            assertEquals(1, dir.listFiles()!!.size)
            var copied = 0L
            assertEquals(CopyStatus.VERIFIED, VerifiedCopy.file(src, dst, true, { copied += it }, native))
            assertEquals(src.length(), copied)
            assertArrayEquals(src.readBytes(), dst.readBytes())
        }
    }

    @Test fun recursiveResultsAndConflicts() = runBlocking {
        val dir = temp.newFolder()
        val src = temp.newFolder()
        src.resolve("empty").createNewFile()
        src.resolve("sub").mkdir()
        src.resolve("sub/فایل").writeText("data")
        val item = FileItem.of(src)
        suspend fun copy() = FileOperations.copy(listOf(item), dir.path, Conflict.SKIP).last() as OpProgress.Finished
        val first = copy()
        assertEquals(2, first.copies.size)
        assertTrue(first.copies.all { it.status == CopyStatus.VERIFIED })
        assertEquals("data", dir.resolve(src.name + "/sub/فایل").readText())
        assertEquals(CopyStatus.SKIPPED, copy().copies.single().status)
    }

    @Test fun changedSourceIsNotPublished() {
        for (native in listOf(true, false)) {
            val src = temp.newFile().apply { writeText("original") }
            val dst = temp.newFile().apply { writeText("preserve") }
            val result = VerifiedCopy.file(src, dst, true, { if (it > 0) src.appendText("!") }, native)
            assertEquals(CopyStatus.INVALID, result)
            assertEquals("preserve", dst.readText())
        }
    }
}
