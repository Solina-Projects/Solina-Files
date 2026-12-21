package ir.solina.files.core.fs

import androidx.test.platform.app.InstrumentationRegistry
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test

class DuplicateParityTest {
    @Test fun recursiveScopeRespectsVisibleRootsAndHiddenFiles() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, UUID.randomUUID().toString())
        check(root.mkdir())
        try {
            val child = root.resolve("child")
            val nested = child.resolve("nested")
            check(nested.mkdirs())
            val a = root.resolve("a.txt").apply { writeText("same") }
            val b = nested.resolve("b.txt").apply { writeText("same") }
            nested.resolve(".hidden").writeText("same")
            nested.resolve("z.bin").writeText("same")
            root.resolve("excluded").writeText("same")
            val visible = listOf(a, child).map { ir.solina.files.core.model.FileItem.of(it) }
            check(analysisScope(visible, false, false, "").files.single().path == a.path)
            val tree = analysisScope(visible, true, false, ".txt")
            check(tree.files.map { it.path } == listOf(a.path, b.path))
            check(tree.total == 8L)
            check(analysisScope(visible, true, false, "").files.size == 3)
            check(analysisScope(visible, true, true, "").files.size == 4)
        } finally {
            check(root.deleteRecursively())
        }
    }

    @Test fun visibleFilesOnlyAndStableGroupOrder() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, UUID.randomUUID().toString())
        check(root.mkdir())
        try {
            val data = ByteArray(256 * 1024) { 42 }
            val a = root.resolve("گزارش").apply { writeBytes(data) }
            val b = root.resolve("copy").apply { writeBytes(data) }
            root.resolve("not-selected").writeBytes(data)
            data[65537] = 4
            val different = root.resolve("different").apply { writeBytes(data) }
            val empty = root.resolve("empty").apply { createNewFile() }
            val blank = root.resolve("blank").apply { createNewFile() }
            val missing = root.resolve("missing")
            val files = listOf(b, empty, missing, different, a, b, blank)
            val expected = DuplicateReport(listOf(listOf(b, a), listOf(empty, blank)), 1)
            val ids = checkNotNull(NativeBridge.duplicateIds(arrayOf(b.path, different.path, a.path)))
            check(ids.contentEquals(intArrayOf(1, 0, 1)))
            val report = findDuplicates(files, native = true)
            check(report.copy(recoverable = null) == expected)
            check(checkNotNull(report.recoverable) >= 0)
            check(findDuplicates(files, native = false) == expected)
            check(findDuplicates(listOf(a, a)).groups.isEmpty())
            check(different.readBytes().contentEquals(data))
        } finally {
            check(root.deleteRecursively())
        }
    }
}
