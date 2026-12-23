package ir.solina.files.core.fs

import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** No fallback in timed calls: a missing native engine must fail the comparison. */
internal object LocalReadBenchmark {
    suspend fun run(cache: File, report: (String) -> Unit) = withContext(Dispatchers.IO) {
        check(NativeBridge.available) { "Build and package solina_native first" }
        check(cache.isDirectory && cache.canWrite() && cache.usableSpace >= 128L * 1024 * 1024) { "Insufficient free space" }
        val root = File(cache, "solina-bench-${java.util.UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val names = (0..15).map { "پوشه-$it" }
            val dirs = names.map { File(root, it).apply { check(mkdir()) } }
            val wide = dirs.first()
            val payload = ByteArray(32)
            repeat(10_000) { i ->
                if (i % 128 == 0) ensureActive()
                val prefix = if (i % 25 == 0) ".مخفی" else "file-ی"
                File(wide, "$prefix-$i").writeBytes(payload)
            }
            val nested = File(dirs[1], "nested")
            check(nested.mkdir())
            File(nested, "empty").writeBytes(byteArrayOf())
            val children = checkNotNull(LocalReads.kotlinList(root))
            check(children.size == names.size)
            val baseline = LocalReads.stats(root.path, children, false)
            check(baseline.size == 16 && baseline[wide.path] == (320_000L to 10_000))
            check(baseline[dirs[1].path] == (0L to 1))
            check(LocalReads.stats(root.path, children, true) == baseline)
            check(LocalReads.list(dirs.last(), false)?.isEmpty() == true)
            check(LocalReads.list(dirs.last(), true)?.isEmpty() == true)
            check(LocalReads.list(File(root, "gone"), true) == null)
            compare("listing", report, { native ->
                checkNotNull(if (native) LocalReads.nativeList(wide) else LocalReads.kotlinList(wide))
            }) { a, b ->
                check(a.size == 10_000 && b.size == a.size)
                check(a.sortedBy { it.name } == b.sortedBy { it.name }) { "File metadata mismatch" }
            }
            compare("stats", report, { native ->
                if (native) {
                    checkNotNull(NativeBridge.folderStatsBatch(root.path, names))
                } else {
                    names.associateWith { checkNotNull(LocalReads.kotlinStats(File(root, it).path)) }
                }
            }) { a, b ->
                check(a == b && a.size == names.size) { "Folder statistics mismatch" }
            }
        } finally {
            check(root.deleteRecursively()) { "Could not remove benchmark fixture" }
        }
    }

    private suspend fun <T> compare(
        label: String,
        report: (String) -> Unit,
        read: suspend (Boolean) -> T,
        verify: (T, T) -> Unit,
    ) {
        val samples = listOf(mutableListOf<Long>(), mutableListOf<Long>())
        suspend fun timed(native: Boolean, record: Boolean): T {
            currentCoroutineContext().ensureActive()
            val start = System.nanoTime()
            val result = read(native)
            val elapsed = System.nanoTime() - start
            if (record) samples[if (native) 1 else 0].add(elapsed)
            return result
        }
        repeat(12) { round ->
            val first = round % 2 == 0
            verify(timed(first, round >= 2), timed(!first, round >= 2))
        }
        samples.forEachIndexed { index, times ->
            val sorted = times.sorted()
            val medianMs = (sorted[4] + sorted[5]) / 2_000_000.0
            val engine = if (index == 0) "Kotlin" else "Rust"
            report("$label $engine medianMs=$medianMs samplesNs=$times")
        }
    }
}
