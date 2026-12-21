package ir.solina.files.core.fs

import androidx.test.platform.app.InstrumentationRegistry
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test

class DuplicateParityTest {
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
            check(findDuplicates(files, native = true) == expected)
            check(findDuplicates(files, native = false) == expected)
            check(findDuplicates(listOf(a, a)).groups.isEmpty())
            check(different.readBytes().contentEquals(data))
        } finally {
            check(root.deleteRecursively())
        }
    }
}
