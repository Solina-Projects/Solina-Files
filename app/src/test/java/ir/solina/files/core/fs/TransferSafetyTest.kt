package ir.solina.files.core.fs

import ir.solina.files.core.model.FileItem
import ir.solina.files.feature.explorer.OperationLog
import ir.solina.files.feature.explorer.knownSelectionSize
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferSafetyTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun changedSourceSurvivesCleanup() {
        val root = folder.newFolder()
        val src = root.resolve("report").apply { writeText("old") }
        val inventory = MoveInventory().apply { capture(root) }
        src.writeText("modified")
        assertFalse(inventory.removeUnchanged())
        assertEquals("modified", src.readText())
    }

    @Test fun lateFileIsNeverDeleted() {
        val root = folder.newFolder()
        val inventory = MoveInventory().apply { capture(root) }
        val late = root.resolve("new").apply { writeText("new") }
        assertFalse(inventory.removeUnchanged())
        assertTrue(late.exists())
    }

    @Test fun detectsEqualContentInsteadOfSizeAlone() = runBlocking {
        val a = folder.newFile().apply { writeText("ab") }
        val b = folder.newFile().apply { writeText("ab") }
        val c = folder.newFile().apply { writeText("cd") }
        assertEquals(listOf(listOf(a, b)), findDuplicates(listOf(a, b, c)).groups)
    }

    @Test fun recordsOnlyCompletedSourcePaths() = runBlocking {
        val a = folder.newFile("a").apply { writeText("one") }
        val b = folder.newFile("b").apply { writeText("two") }
        val target = folder.newFolder()
        target.resolve("a").writeText("preserve")
        val sources = listOf(a, b).map { FileItem(it.name, it.path, false, it.length(), it.lastModified(), false, true) }
        val done = FileOperations.copy(sources, target.path, Conflict.SKIP).last() as OpProgress.Finished
        assertEquals(setOf(b.path), done.completedSources)
        assertEquals("preserve", target.resolve("a").readText())
        assertEquals("two", target.resolve("b").readText())
    }

    @Test fun unknownFolderSizesAreNotReportedAsZero() {
        val item = FileItem("folder", "/folder", true, 0, 0, false, true)
        assertNull(knownSelectionSize(listOf(item), emptyMap()))
        assertEquals(100L, knownSelectionSize(listOf(item), mapOf(item.path to (100L to 1))))
    }

    @Test fun operationLogIsBoundedAndClearable() {
        val log = OperationLog()
        repeat(40) { log.record(it.toString(), OpProgress.Finished(1, emptyList())) }
        assertEquals(30, log.history.value.size)
        assertEquals("39", log.history.value.first().title)
        log.clear()
        assertTrue(log.history.value.isEmpty())
    }
}
