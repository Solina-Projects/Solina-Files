package ir.solina.files.core.search

import androidx.test.platform.app.InstrumentationRegistry
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import org.junit.Test

class SearchParityTest {
    @Test fun smartNamesKeepOriginalPaths() = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = File(cache, "smart-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val original = "كي‌ف١۲3.pdf"
            val typo = "گزارش.pdf"
            for (file in listOf(original, typo, "کمد.txt", "ab")) root.resolve(file).writeText("a")
            val q = SearchQuery(root.path, namePattern = "کیف۱۲۳", nameMode = NameMatchMode.PLAIN)
            val folded = q.copy(persianNames = true, ignoreZwnj = true)
            val fuzzy = q.copy(fuzzyNames = true)
            suspend fun verify(query: SearchQuery, expected: String? = null) {
                val wanted = listOfNotNull(expected?.let { root.resolve(it).path })
                for (native in listOf(false, true)) {
                    val paths = SearchEngine.search(query, native).toList()
                        .filterIsInstance<SearchEvent.Found>().map { it.result.item.path }
                    check(paths == wanted) { "Incorrect paths $paths for $query native=$native" }
                }
            }
            verify(q)
            verify(q.copy(persianNames = true))
            verify(q.copy(ignoreZwnj = true))
            verify(folded, original)
            verify(folded.copy(namePattern = "كی‌ف123.*", nameMode = NameMatchMode.GLOB), original)
            verify(folded.copy(nameMode = NameMatchMode.REGEX))
            verify(fuzzy.copy(namePattern = "گزاررش"), typo)
            verify(fuzzy.copy(namePattern = "گزارس"), typo)
            verify(fuzzy.copy(namePattern = "گزرش"), typo)
            verify(fuzzy.copy(namePattern = "گبرسش"))
            verify(fuzzy.copy(namePattern = "abc"))
            verify(fuzzy.copy(namePattern = "گزارس", nameMode = NameMatchMode.GLOB))
            var nativeHit = false
            check(NativeSearch.walk(folded, root.path, emptyList(), null) { _, item, matched ->
                if (item != null) {
                    check(item.name == original && matched)
                    nativeHit = true
                }
                true
            })
            check(nativeHit)
        } finally {
            check(root.deleteRecursively())
        }
    }

    @Test fun compareSearch() = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = File(cache, "search-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val child = root.resolve("سلام")
            check(child.mkdirs())
            val nested = child.resolve("nested")
            check(nested.mkdir())
            nested.resolve("test.TXT").writeText("needle")
            root.resolve(".hidden").writeText("needle")
            repeat(550) { root.resolve("file-$it.txt").writeText("a") }
            val q = SearchQuery(root.absolutePath)
            check(NativeBridge.available)
            var seen = 0
            check(NativeSearch.walk(q, q.root, emptyList(), null) { n, _, _ -> seen = n; true })
            check(seen == 553)
            val glob = q.copy(namePattern = "test.???")
            var verified = 0
            check(NativeSearch.walk(glob, q.root, emptyList(), SearchEngine.compileNameRegex(glob)) { _, item, matched ->
                if (item != null) {
                    check(matched && item.name == "test.TXT")
                    verified++
                }
                true
            })
            check(verified == 1)
            root.resolve("İ.txt").writeText("case")
            root.resolve("file[1].txt").writeText("literal")
            root.resolve("نام۱.txt").writeText("unicode")
            for (query in listOf(
                q, q.copy(onlyDirs = true), q.copy(includeHidden = true),
                q.copy(onlyFiles = true, size = SizeFilter(2, 8)),
                q.copy(date = DateFilter(before = 1)), q.copy(maxDepth = 1),
                q.copy(includeSubdirs = false), q.copy(excludePaths = listOf(child.path)),
                q.copy(namePattern = "*.txt"), q.copy(namePattern = "سلام", nameMode = NameMatchMode.PLAIN),
                q.copy(namePattern = "file-[12]", nameMode = NameMatchMode.REGEX),
                glob, glob.copy(namePattern = "*.TXT", caseSensitive = true),
                glob.copy(namePattern = "file[1].txt"), glob.copy(namePattern = "نام?.txt"),
                q.copy(namePattern = "i.", nameMode = NameMatchMode.PLAIN),
                q.copy(namePattern = "TEST.", nameMode = NameMatchMode.PLAIN, caseSensitive = true),
                q.copy(namePattern = "^file-[0-9]+[.]txt$", nameMode = NameMatchMode.REGEX),
                q.copy(namePattern = "(?<=file-)12", nameMode = NameMatchMode.REGEX),
                q.copy(namePattern = "(.)\\1", nameMode = NameMatchMode.REGEX),
                q.copy(namePattern = "[", nameMode = NameMatchMode.REGEX),
                q.copy(namePattern = "(?i)test", nameMode = NameMatchMode.REGEX),
                q.copy(namePattern = "*.txt", maxResults = 5),
                q.copy(content = "needle"), q.copy(maxResults = 3),
            )) {
                val native = SearchEngine.search(query, true).toList()
                val jvm = SearchEngine.search(query, false).toList()
                fun List<SearchEvent>.rows() = filterIsInstance<SearchEvent.Found>().sortedBy { it.result.item.path }
                check(native.rows() == jvm.rows()) { "Search mismatch for $query" }
                check(native.last() == jvm.last())
                check(native.filterIsInstance<SearchEvent.Progress>().last().scanned ==
                    jvm.filterIsInstance<SearchEvent.Progress>().last().scanned)
            }
            check(SearchEngine.search(q, true).take(1).toList().size == 1)
        } finally {
            check(root.deleteRecursively())
        }
    }
}
