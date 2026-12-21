package ir.solina.files.core.compare

import ir.solina.files.core.model.FileItem
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PanelComparisonTest {
    @get:Rule val temp = TemporaryFolder()

    private fun list(dir: File) = dir.listFiles()!!.map { FileItem.of(it) }

    @Test fun comparesByContentBeforeTimestampAndReversesDirection() = runBlocking {
        val a = temp.newFolder()
        val b = temp.newFolder()
        for (root in listOf(a, b)) {
            root.resolve("same").writeText("same")
            root.resolve("نسخه").writeText(if (root == a) "A" else "B")
            root.resolve("folder").mkdir()
            root.resolve("folder/item").writeText(if (root == a) "1" else "2")
            for (file in listOf("same", "نسخه")) {
                assertTrue(root.resolve(file).setLastModified(if (root == a) 1700000010000 else 1700000000000))
            }
        }
        a.resolve(".hidden").createNewFile()
        a.resolve("only").createNewFile()
        assertTrue(PanelComparison.rows(list(a), list(b), false, null).all { it.status == PanelStatus.PENDING && !it.transferable })
        suspend fun compare(src: File, dst: File) = PanelComparison.rows(
            list(src), list(dst), false, FolderCompare.compare(src, dst),
        ).associateBy { it.name }
        val forward = compare(a, b)
        val reverse = compare(b, a)
        assertFalse(".hidden" in forward)
        assertEquals(PanelStatus.SAME, forward.getValue("same").status)
        assertEquals(PanelStatus.SOURCE_NEWER, forward.getValue("نسخه").status)
        assertEquals(PanelStatus.TARGET_NEWER, reverse.getValue("نسخه").status)
        assertEquals(PanelStatus.DIFFERENT, forward.getValue("folder").status)
        assertEquals(PanelStatus.SOURCE_ONLY, forward.getValue("only").status)
        assertEquals(PanelStatus.TARGET_ONLY, reverse.getValue("only").status)
        assertFalse(reverse.getValue("only").transferable)
        val chosen = forward.values.filter { it.transferable }
        assertTrue(PanelComparison.valid(a.path, b.path, chosen))
        b.resolve("only").createNewFile()
        assertFalse(PanelComparison.valid(a.path, b.path, chosen))
    }

    @Test fun blocksUnknownSubtreesAndRecursiveDestinations() {
        val root = temp.newFolder()
        val dir = root.resolve("dir").apply { mkdir() }
        val changes = listOf(ArchiveEntryDiff("dir/unknown", EntryDiff.UNREADABLE, -1, -1),
            ArchiveEntryDiff("dir/file", EntryDiff.REMOVED, 5, -1))
        val row = PanelComparison.rows(list(root), emptyList(), true, changes).single()
        assertEquals(PanelStatus.UNREADABLE, row.status)
        assertFalse(row.transferable)
        val known = row.copy(status = PanelStatus.SOURCE_ONLY)
        assertFalse(PanelComparison.valid(root.path, dir.path, listOf(known)))
        assertFalse(PanelComparison.valid(root.path, root.path, listOf(known)))
    }
}
