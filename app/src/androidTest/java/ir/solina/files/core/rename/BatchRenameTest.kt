package ir.solina.files.core.rename

import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BatchRenameTest {
    @get:Rule val temp = TemporaryFolder()

    private fun item(dir: File, name: String) = FileItem.of(dir.resolve(name).apply { writeText(name) })

    @Test fun previewDetectsDuplicatesOccupiedCaseVariantAndCycles() {
        val dir = temp.newFolder()
        val files = listOf(item(dir, "2"), item(dir, "1"))
        val plan = BatchRename.plan(files, RenameRule(replace = "{1}"), listOf("1", "2"))
        assertTrue(plan.canApply && plan.entries.all { it.message != null })
        assertEquals(2, BatchRename.plan(files, RenameRule(replace = "same"), emptyList()).conflicts)
        val a = item(dir, "a")
        assertFalse(BatchRename.plan(listOf(a), RenameRule(replace = "A"), listOf("a", "A")).canApply)
        assertFalse(BatchRename.plan(listOf(a), RenameRule(replace = "../b"), emptyList()).canApply)
    }

    @Test fun threeWayCycleAndCaseChange() = runBlocking {
        for (native in listOf(true, false)) {
            val dir = temp.newFolder()
            val files = listOf("3", "1", "2").map { item(dir, it) }
            val plan = BatchRename.plan(files, RenameRule(replace = "{1}"), dir.list()!!.toList())
            val result = BatchRename.apply(plan, native = native).last() as OpProgress.Finished
            assertEquals(3, result.okCount)
            assertEquals(listOf("3","1","2"), listOf("1","2","3").map { dir.resolve(it).readText() })
            val case = BatchRename.plan(listOf(item(dir, "test")), RenameRule(replace = "TEST"), listOf("test"))
            assertEquals(1, (BatchRename.apply(case, native = native).last() as OpProgress.Finished).okCount)
            assertEquals("test", dir.resolve("TEST").readText())
            assertFalse(dir.list()!!.any { it.startsWith(".solina-rename-") })
        }
    }

    @Test fun lateCollisionRollsBackChainAndIndependentGroupSucceeds() = runBlocking {
        for (native in listOf(true, false)) {
            val dir = temp.newFolder()
            val entries = listOf("a" to "b", "b" to "c", "س" to "ص").map { (src, dst) ->
                RenamePreview(item(dir, src), dst, RenameStatus.OK)
            }
            item(dir, "c")
            val result = BatchRename.apply(RenamePlan(entries), native = native).last() as OpProgress.Finished
            assertEquals(1, result.okCount)
            assertEquals(listOf("a","b"), result.renameFailures)
            assertEquals(setOf(dir.resolve("س").path), result.completedSources)
            assertEquals("س", dir.resolve("ص").readText())
            for (name in listOf("a","b","c")) assertEquals(name, dir.resolve(name).readText())
            assertEquals(4, dir.list()!!.size)
        }
    }

    @Test fun independentFailuresAreListedInHistory() = runBlocking {
        val dir = temp.newFolder()
        val files = listOf("a", "b", "c").map { item(dir, it) }
        val plan = BatchRename.plan(files, RenameRule(replace = "{1}"), dir.list()!!.toList())
        item(dir, "1")
        item(dir, "3")
        val result = BatchRename.apply(plan).last() as OpProgress.Finished
        val log = ir.solina.files.feature.explorer.OperationLog()
        log.record("rename", result)
        assertEquals(listOf("a", "c"), log.history.value.single().renameFailures)
        assertEquals("b", dir.resolve("2").readText())
        assertEquals("1", dir.resolve("1").readText())
        assertEquals("3", dir.resolve("3").readText())
    }

    @Test fun nativeChainAndStaleSource() = runBlocking {
        val dir = temp.newFolder()
        val a = item(dir,"a")
        item(dir,"b")
        val paths = listOf("a","b",".1","b","c",".2").map { dir.resolve(it).path }.toTypedArray()
        assertArrayEquals(intArrayOf(1,1), requireNotNull(NativeBridge.tryRenameGroup(paths, false)))
        assertEquals("a", dir.resolve("b").readText())
        assertEquals("b", dir.resolve("c").readText())
        dir.resolve("a").writeText("changed")
        val old = RenamePlan(listOf(RenamePreview(a, "d", RenameStatus.OK)))
        assertEquals(0, (BatchRename.apply(old).last() as OpProgress.Finished).okCount)
        assertEquals("changed", dir.resolve("a").readText())
    }
}
