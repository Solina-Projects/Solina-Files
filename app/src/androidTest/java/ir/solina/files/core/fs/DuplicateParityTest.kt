package ir.solina.files.core.fs

import androidx.test.platform.app.InstrumentationRegistry
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test

class DuplicateParityTest {
    @Test fun analysisCategoriesAndRealEmptyFolders() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, UUID.randomUUID().toString())
        check(root.mkdir())
        try {
            val parent = root.resolve("parent").apply { mkdir() }
            val nested = parent.resolve("nested").apply { mkdir() }
            val empty = parent.resolve("empty").apply { mkdir() }
            val hidden = parent.resolve("hidden").apply { mkdir() }
            hidden.resolve(".keep").writeText("hidden")
            nested.resolve("test.mp3").writeText("1234")
            parent.resolve("test.jpg").writeText("12")
            val now = 1_800_000_000_000L
            val cutoff = now - 365L * 86_400_000L
            val large = 100L * 1024 * 1024
            fun item(name: String, size: Long, time: Long) =
                ir.solina.files.core.model.FileItem(name, root.resolve(name).path, false, size, time, false, true)
            val visible = listOf(ir.solina.files.core.model.FileItem.of(parent),
                item("video.mp4", large, cutoff), item("small.mp4", large - 1, cutoff + 1),
                item("active.part", 1, 0), item("lost.CRDOWNLOAD", 1, 0), item("failed.pdf", 1, 0))
            val report = analysisScope(visible, true, false, "", mapOf(
                root.resolve("active.part").path to false, root.resolve("failed.pdf").path to true,
            ), now)
            check(report.large.single().name == "video.mp4")
            check(report.old.single().name == "video.mp4")
            check(report.empty.single().path == empty.path)
            check(report.partial.map { it.name }.toSet() == setOf("lost.CRDOWNLOAD", "failed.pdf"))
            check(report.folders.map { it.size } == listOf(6L, 4L))
            check(report.categories.sumOf { it.third } == report.total)
            check(report.categories.first().third == large * 2 - 1)
        } finally {
            check(root.deleteRecursively())
        }
    }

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
