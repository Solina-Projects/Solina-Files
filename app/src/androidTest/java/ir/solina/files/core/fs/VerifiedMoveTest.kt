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

class VerifiedMoveTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun mergeKeepsUnrelatedFilesAndEmptyDirectories() {
        for (native in listOf(true, false)) {
            val src = temp.newFolder()
            val dst = temp.newFolder()
            src.resolve("empty").mkdir()
            src.resolve("نسخه").writeText("new")
            dst.resolve("نسخه").writeText("old")
            dst.resolve("other").writeText("stay")
            assertTrue(VerifiedMove.run(src, dst, true, {}, native))
            assertFalse(src.exists())
            assertTrue(dst.resolve("empty").isDirectory)
            assertEquals("new", dst.resolve("نسخه").readText())
            assertEquals("stay", dst.resolve("other").readText())
        }
    }

    @Test fun changedDestinationAndCancellationKeepSource() {
        for (native in listOf(true, false)) for (cancel in listOf(false, true)) {
            val src = temp.newFolder()
            val dst = temp.newFolder()
            src.resolve("file").writeText("safe")
            val target = dst.resolve("file")
            var changed = false
            try {
                val moved = VerifiedMove.run(src, dst, true, {
                    if (target.exists() && !changed) {
                        changed = true
                        if (cancel) throw CancellationException()
                        target.writeText("late")
                    }
                }, native)
                assertFalse(cancel)
                assertFalse(moved)
            } catch (_: CancellationException) { assertTrue(cancel) }
            assertTrue(changed)
            assertEquals("safe", src.resolve("file").readText())
        }
    }

    @Test fun renameAndQueuedSourceCheck() = runBlocking {
        val src = temp.newFile().apply { writeText("first") }
        val dst = temp.newFolder()
        val item = FileItem.of(src)
        src.appendText("change")
        val stale = FileOperations.move(listOf(item), dst.path).last() as OpProgress.Finished
        assertEquals(0, stale.okCount)
        assertTrue(src.exists())
        val target = dst.resolve(src.name)
        assertEquals(1, NativeBridge.tryMoveLocal(src.path, target.path, ".part", false) {})
        assertEquals("firstchange", target.readText())
        assertFalse(src.exists())
    }

    @Test fun mergeIsNotReversibleAsAWhole() = runBlocking {
        val src = temp.newFolder()
        val dst = temp.newFolder()
        src.resolve("new").writeText("new")
        val merged = dst.resolve(src.name).apply { mkdir() }
        merged.resolve("old").writeText("original")
        val done = FileOperations.move(listOf(FileItem.of(src)), dst.path, Conflict.OVERWRITE).last() as OpProgress.Finished
        assertTrue(done.replacedExisting)
        assertEquals(1, done.okCount)
        assertEquals("original", merged.resolve("old").readText())
        assertEquals("new", merged.resolve("new").readText())
        assertFalse(src.exists())
    }

    @Test fun keepBothAndSkip() = runBlocking {
        val src = temp.newFile().apply { writeText("new") }
        val dst = temp.newFolder()
        val original = dst.resolve(src.name).apply { writeText("original") }
        val items = listOf(FileItem.of(src))
        val skipped = FileOperations.move(items, dst.path, Conflict.SKIP).last() as OpProgress.Finished
        assertEquals(listOf(src.name), skipped.skipped)
        val moved = FileOperations.move(items, dst.path, Conflict.KEEP_BOTH).last() as OpProgress.Finished
        assertFalse(moved.replacedExisting)
        assertEquals(setOf(src.path), moved.completedSources)
        assertEquals("original", original.readText())
        assertEquals("new", java.io.File(moved.created.single()).readText())
        assertFalse(src.exists())
    }
}
