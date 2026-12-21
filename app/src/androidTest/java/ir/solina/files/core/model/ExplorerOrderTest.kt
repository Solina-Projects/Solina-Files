package ir.solina.files.core.model

import org.junit.Assert.*
import org.junit.Test

class ExplorerOrderTest {
    private fun file(name: String, dir: Boolean = false, size: Long = 1) =
        FileItem(name, "/$name", dir, size, -size, name.startsWith("."), true)

    private val files = listOf(
        file("فایل۱۰", size = 8), file("فایل٢"), file("فایل2"), file("فایل۰۲"),
        file("پوشه", true), file(".فایل۲"), file("#.txt"), file("A2.z۱۰"), file("a۲.Z2"),
        file("A1٢.۳"), file("A12.10"), file("x" + "9".repeat(90)), file("x1" + "0".repeat(90)),
    )
    private val labels = setOf("/پوشه", "/فایل2")

    @Test fun stableNumbersAndOriginalReferences() {
        for (native in listOf(false, true)) {
            fun result(query: String, desc: Boolean = false) =
                ExplorerOrder.visible(files, SortOrder(descending = desc), false, query, labels, native)
            assertEquals(listOf(1, 2, 3, 0), result("فایل").map { files.indexOf(it) })
            assertEquals(listOf(0, 1, 2, 3), result("فایل", true).map { files.indexOf(it) })
            assertSame(files[2], result("فایل۲")[1])
            assertEquals(listOf(files[4], files[6]), result("#"))
            assertEquals(files.slice(9..10), result("a۱۲."))
            assertEquals(listOf(files[6], files[11], files[12]), result("X"))
            assertEquals(result(""), result("  "))
        }
    }

    @Test fun nativeMatchesFallbackAcrossOptions() {
        val flags = listOf(true, false)
        for (by in SortBy.entries) for (desc in flags) for (dirs in flags) for (hidden in flags) {
            val order = SortOrder(by, desc, dirs)
            for (query in listOf("", "#", "۲", "a", ".", "missing")) {
                val expected = ExplorerOrder.visible(files, order, hidden, query, labels, false)
                val indices = requireNotNull(ExplorerOrder.nativeIndices(files, order, hidden, query, labels))
                assertEquals("$order hidden=$hidden query=$query", expected, indices.map { files[it] })
            }
        }
    }
}
