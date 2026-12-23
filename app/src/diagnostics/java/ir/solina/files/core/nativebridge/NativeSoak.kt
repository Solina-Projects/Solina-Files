package ir.solina.files.core.nativebridge

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking

/**
 * Opt-in stress test, shared by Android instrumentation and the Linux JVM runner.
 * Uses ONLY newly-created files under a dedicated random test directory. No native
 * fallback: failures must be visible. Timings are fixture-specific, not UI benchmarks.
 */
internal object NativeSoak {
    data class Profile(val width: Int, val groups: Int, val smallCopies: Int, val largeMiB: Int, val rounds: Int) {
        init {
            require(width in 100..10_000 && groups in 1..10)
            require(smallCopies in 1..width * groups && largeMiB in 1..10_240 && rounds in 1..200)
        }
        companion object {
            fun named(name: String): Profile = when (name) {
                "smoke" -> Profile(1_000, 10, 200, 32, 3)
                "stress" -> Profile(10_000, 10, 20_000, 512, 5)
                "full" -> Profile(10_000, 10, 20_000, 10_240, 20)
                else -> error("Expected smoke, stress or full")
            }
        }
    }

    private const val MIB = 1024L * 1024
    private const val PAYLOAD_BYTES = 32
    private fun payload(group: Int, index: Int): ByteArray = ByteArray(PAYLOAD_BYTES) { it.toByte() }.also {
        ByteBuffer.wrap(it).putInt(group).putInt(index)
    }
    private val options = longArrayOf(8, 1, 1, 0, Long.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE)
    private fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000.0
    private fun filename(i: Int) = if (i % 1000 == 0) ".هدف-📁-$i.txt" else "فایل-$i.txt"
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun sha(file: File, active: () -> Unit): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val b = ByteArray(128 * 1024)
        file.inputStream().use { input ->
            while (true) {
                active()
                val n = input.read(b)
                if (n < 0) break
                hash.update(b, 0, n)
            }
        }
        return hex(hash.digest())
    }

    private fun snapshot(): String {
        val status = runCatching { File("/proc/self/status").readLines() }.getOrDefault(emptyList())
        val proc = status.filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") }
            .joinToString(" ") { it.trim().replace(Regex("\\s+"), " ") }
        val heap = Runtime.getRuntime()
        return "$proc javaUsedBytes=${heap.totalMemory() - heap.freeMemory()} fd=${descriptors() ?: "unavailable"}"
    }

    private fun descriptors(): Int? = File("/proc/self/fd").list()?.size

    private data class SearchResult(val paths: Set<String>, val scanned: Int, val firstMs: Double?)

    private suspend fun nativeSearch(root: File): SearchResult {
        val paths = HashSet<String>()
        val start = System.nanoTime()
        var scanned = 0
        var first: Double? = null
        check(NativeBridge.searchPages(root.path, emptyArray(), options, "هدف-", 1, true) { page ->
            val input = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
            val count = input.int
            check(count >= scanned)
            scanned = count
            while (input.hasRemaining()) {
                val ordinal = input.int
                val flags = input.get().toInt()
                val size = input.long
                input.long // modification time
                val length = input.short.toInt() and 0xffff
                val utf8 = ByteArray(length).also { input.get(it) }
                val path = String(utf8, Charsets.UTF_8)
                check(ordinal in 1..scanned && flags and 16 != 0 && size == PAYLOAD_BYTES.toLong())
                check(paths.add(path)) { "Duplicate search result: $path" }
                if (first == null) first = elapsed(start)
            }
            true
        }) { "Native search unavailable" }
        return SearchResult(paths, scanned, first)
    }

    private suspend fun jvmSearch(root: File): SearchResult {
        val paths = HashSet<String>()
        val start = System.nanoTime()
        var scanned = 0
        var first: Double? = null
        val context = currentCoroutineContext()
        root.walkTopDown().onFail { _, e -> throw e }.forEach { file ->
            if (scanned % 128 == 0) context.ensureActive()
            if (file != root) {
                scanned++
                if (file.isFile && file.name.contains("هدف-")) {
                    check(file.length() == PAYLOAD_BYTES.toLong())
                    check(paths.add(file.path))
                    if (first == null) first = elapsed(start)
                }
            }
        }
        return SearchResult(paths, scanned, first)
    }

    private fun nativeListing(dir: File): Map<String, Long> =
        checkNotNull(NativeBridge.listDirectory(dir.path)).let { rows ->
            check(rows.all { !it.isDirectory && it.isHidden == it.name.startsWith('.') })
            rows.associate { it.name to it.size }.also { check(it.size == rows.size) }
        }

    private fun jvmListing(dir: File): Map<String, Long> =
        checkNotNull(dir.listFiles()).associate { it.name to it.length() }

    private suspend fun cursorChurn(root: File, cycles: Int) {
        coroutineScope {
            List(4) { worker ->
                async(Dispatchers.IO) {
                    repeat(cycles) { i ->
                        currentCoroutineContext().ensureActive()
                        var pages = 0
                        if ((worker + i) % 2 == 0) {
                            check(NativeBridge.searchPages(root.path, emptyArray(), options, "", 0, false) {
                                pages++; false
                            })
                        } else {
                            try {
                                NativeBridge.searchPages(root.path, emptyArray(), options, "", 0, false) {
                                    pages++; throw IOException("Injected consumer failure")
                                }
                                error("Consumer failure swallowed")
                            } catch (e: IOException) {
                                check(e.message == "Injected consumer failure")
                            }
                        }
                        check(pages == 1)
                    }
                }
            }.awaitAll()
        }
        // A real cancelled coroutine with a live cursor; the next iteration checks
        // cancellation and the wrapper closes the cursor in finally.
        coroutineScope {
            val scan = async(Dispatchers.IO) {
                val context = currentCoroutineContext()
                NativeBridge.searchPages(root.path, emptyArray(), options, "", 0, false) {
                    context[kotlinx.coroutines.Job]!!.cancel()
                    true
                }
            }
            try { scan.await(); error("Cancellation ignored") } catch (_: CancellationException) {}
            check(scan.isCancelled)
        }
    }

    private fun generatedLarge(file: File, bytes: Long, active: () -> Unit): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(MIB.toInt()).also { Random(42).nextBytes(it) }
        file.outputStream().buffered().use { output ->
            var offset = 0L
            while (offset < bytes) {
                active()
                ByteBuffer.wrap(block).putLong(offset)
                val n = minOf(block.size.toLong(), bytes - offset).toInt()
                output.write(block, 0, n)
                hash.update(block, 0, n)
                offset += n
            }
        }
        return hex(hash.digest())
    }

    private fun copyAndFaults(root: File, largeBytes: Long, active: () -> Unit, report: (String) -> Unit) {
        val source = root.resolve("حجیم.bin")
        val target = root.resolve("destination.bin")
        val part = root.resolve(".temporary.part")
        val old = "keep previous target".toByteArray()
        report("copy_large_prepare bytes=$largeBytes")
        val expected = generatedLarge(source, largeBytes, active)
        check(source.length() == largeBytes)
        target.writeBytes(old)
        val startCancel = System.nanoTime()
        var transferred = 0L
        try {
            NativeBridge.tryVerifiedCopy(source.path, target.path, part.path, true) {
                active()
                transferred += it
                if (transferred >= minOf(largeBytes / 2, 8 * MIB)) throw CancellationException("soak")
            }
            error("Copy cancellation ignored")
        } catch (_: CancellationException) {}
        // Propagate external cancellation instead of treating it as the injected fault.
        active()
        check(!part.exists() && target.readBytes().contentEquals(old) && source.length() == largeBytes)
        report("copy_cancel bytes=$transferred ms=${elapsed(startCancel)} old_target_preserved=true")

        // Modify a separate source after actual writing. The old destination must
        // survive invalidation, with no second attempt or orphan staged file.
        val changed = root.resolve("changed.bin").apply { writeBytes(ByteArray(300_000) { 1 }) }
        var injected = false
        val status = NativeBridge.tryVerifiedCopy(changed.path, target.path, part.path, true) { n ->
            active()
            if (n > 0 && !injected) { changed.appendBytes(byteArrayOf(2)); injected = true }
        }
        check(injected && status == 3 && !part.exists() && target.readBytes().contentEquals(old))
        check(changed.delete())

        val start = System.nanoTime()
        var copied = 0L
        val step = minOf(128 * MIB, maxOf(MIB, largeBytes / 10))
        var next = step
        check(NativeBridge.tryVerifiedCopy(source.path, target.path, part.path, true) {
            active()
            copied += it
            if (copied >= next) {
                report("copy_large_progress bytes=$copied total=$largeBytes")
                next = copied + step
                active()
            }
        } == 0)
        val ms = elapsed(start)
        check(copied == largeBytes && target.length() == largeBytes && !part.exists())
        // Stream both hashes in Kotlin so an explicit stop is checked between blocks.
        check(sha(target, active) == expected && sha(source, active) == expected)
        report("copy_large bytes=$copied ms=$ms MiBps=${copied / MIB.toDouble() / (ms / 1000)} sha256_ok=true")
        check(target.delete() && source.delete())
    }

    private fun smallCopies(root: File, groups: List<File>, profile: Profile, active: () -> Unit, report: (String) -> Unit) {
        val out = root.resolve("copies").apply { check(mkdir()) }
        val part = out.resolve(".temporary.part")
        val start = System.nanoTime()
        var bytes = 0L
        repeat(profile.smallCopies) { index ->
            active()
            val src = groups[index / profile.width].resolve(filename(index % profile.width))
            val dst = out.resolve("$index.txt")
            check(NativeBridge.tryVerifiedCopy(src.path, dst.path, part.path, false) { active(); bytes += it } == 0) {
                "Small-file copy failed at $index"
            }
            check(dst.readBytes().contentEquals(payload(index / profile.width, index % profile.width)) && !part.exists())
            if ((index + 1) % 1000 == 0) report("copy_small_progress files=${index + 1} total=${profile.smallCopies}")
        }
        check(out.list()!!.size == profile.smallCopies && bytes == profile.smallCopies * PAYLOAD_BYTES.toLong())
        report("copy_small files=${profile.smallCopies} bytes=$bytes ms=${elapsed(start)} all_verified=true")
        check(out.deleteRecursively())
    }

    /** Test 64-bit accounting without consuming 50 GiB. Never run on a non-sparse volume. */
    private suspend fun sparseStats(root: File, allocatedBytes: (File) -> Long?, report: (String) -> Unit) {
        val dir = root.resolve("logical").apply { check(mkdir()) }
        val probe = dir.resolve("probe")
        RandomAccessFile(probe, "rw").use { it.setLength(16 * MIB); it.seek(16 * MIB - 1); it.write(1) }
        val blocks = allocatedBytes(probe)
        check(probe.delete())
        if (blocks == null || blocks > MIB) {
            report("logical_50GiB SKIPPED: sparse allocation not supported or not measurable")
        } else {
            repeat(10) { i ->
                currentCoroutineContext().ensureActive()
                RandomAccessFile(dir.resolve("$i.bin"), "rw").use {
                    it.setLength(5L * 1024 * MIB)
                    it.seek(it.length() - 1)
                    it.write(i)
                }
            }
            val start = System.nanoTime()
            val expected = 50L * 1024 * MIB
            check(NativeBridge.folderStats(dir.path) == (expected to 10))
            report("logical_stats bytes=$expected files=10 ms=${elapsed(start)} (sparse, not physical storage analysis)")
            // Exercise the real ENOSPC preflight without filling the volume.
            val oversized = dir.resolve("no-space")
            val needed = dir.usableSpace + 8 * MIB
            if (needed in 1..64L * 1024 * MIB) {
                RandomAccessFile(oversized, "rw").use { it.setLength(needed) }
                check((allocatedBytes(oversized) ?: Long.MAX_VALUE) <= MIB) { "Expected sparse file" }
                val old = dir.resolve("old").apply { writeText("keep") }
                val part = dir.resolve(".part")
                check(NativeBridge.tryVerifiedCopy(oversized.path, old.path, part.path, true) {
                    // If free space changed, abort immediately rather than filling disk.
                    throw CancellationException("No-space preflight did not reject")
                } == 2)
                check(old.readText() == "keep" && !part.exists() && oversized.length() == needed)
                report("copy_no_space rejected=true old_target_preserved=true")
            } else report("copy_no_space SKIPPED: free space outside bounded sparse probe")

        }
        check(dir.deleteRecursively())
    }

    suspend fun run(
        parent: File,
        profile: Profile,
        logical: Boolean,
        allocatedBytes: (File) -> Long?,
        report: (String) -> Unit,
    ) {
        check(NativeBridge.available)
        val largeBytes = profile.largeMiB * MIB
        // Reserve headroom for 100k directory entries/small copies and two real
        // large files; never intentionally fill the user's volume.
        check(parent.isDirectory && parent.canWrite() && parent.usableSpace >= 2 * largeBytes + 768 * MIB) {
            "Insufficient free space; use a smaller profile (need ${2 * largeBytes + 768 * MIB} bytes)"
        }
        val root = File(parent, "solina-soak-${UUID.randomUUID()}")
        check(root.mkdir())
        val start = System.nanoTime()
        try {
            report("START profile=$profile native=${NativeBridge.nativeVersion()} freeBytes=${parent.usableSpace} ${snapshot()}")
            val tree = root.resolve("tree").apply { check(mkdir()) }
            val groups = List(profile.groups) { g -> tree.resolve("پوشه-$g").apply { check(mkdir()) } }
            val expected = HashSet<String>()
            for ((group, dir) in groups.withIndex()) repeat(profile.width) { i ->
                if (i % 128 == 0) currentCoroutineContext().ensureActive()
                val f = dir.resolve(filename(i))
                f.writeBytes(payload(group, i))
                if (i % 1000 == 0) expected.add(f.path)
                if ((i + 1) % 10_000 == 0) report("fixture_progress files=${group * profile.width + i + 1}")
            }
            val totalFiles = profile.width * profile.groups
            report("fixture files=$totalFiles matching=${expected.size} setupMs=${elapsed(start)}")
            // A missing/unmounted search root is a failure, not a successful
            // empty result. Never restart a cursor automatically.
            try {
                check(NativeBridge.searchPages(root.resolve("missing").path, emptyArray(), options, "", 0, false) { true })
                error("Missing search directory was reported as successful")
            } catch (_: IOException) {
                report("missing_search_root rejected=true")
            }

            val denied = root.resolve("permission").apply { check(mkdir()); resolve("file").writeText("data") }
            try {
                if (denied.setReadable(false, false) && !denied.canRead()) {
                    check(NativeBridge.listDirectory(denied.path) == null)
                    check(NativeBridge.folderStats(denied.path) == null)
                    try {
                        check(NativeBridge.searchPages(denied.path, emptyArray(), options, "", 0, false) { true })
                        error("Inaccessible search directory reported success")
                    } catch (_: IOException) {}
                    report("permission_denied rejected=true")
                } else report("permission_denied SKIPPED: mode bits not enforced for test process")
            } finally {
                denied.setReadable(true, true)
                check(denied.deleteRecursively())
            }
            // One warm-up for class loading. No claim about cold OS page caches.
            nativeListing(groups.first())
            nativeSearch(tree)
            cursorChurn(tree, 2)
            val fdBefore = descriptors()
            report("warmup ${snapshot()}")
            repeat(profile.rounds) { round ->
                currentCoroutineContext().ensureActive()
                var kotlinListMs = 0.0
                var rustListMs = 0.0
                var kotlinSearchMs = 0.0
                var rustSearchMs = 0.0
                var jvmFirst: Double? = null
                var rustFirst: Double? = null
                var jvmList: Map<String, Long> = emptyMap()
                var rustList: Map<String, Long> = emptyMap()
                suspend fun runEngine(native: Boolean) {
                    var tick = System.nanoTime()
                    if (native) { rustList = nativeListing(groups.first()); rustListMs = elapsed(tick) }
                    else { jvmList = jvmListing(groups.first()); kotlinListMs = elapsed(tick) }
                    tick = System.nanoTime()
                    val found = if (native) nativeSearch(tree) else jvmSearch(tree)
                    val ms = elapsed(tick)
                    check(found.scanned == totalFiles + profile.groups && found.paths == expected)
                    if (native) { rustSearchMs = ms; rustFirst = found.firstMs }
                    else { kotlinSearchMs = ms; jvmFirst = found.firstMs }
                }
                runEngine(round % 2 == 0)
                runEngine(round % 2 != 0)
                check(jvmList == rustList && rustList.size == profile.width)
                val statsStart = System.nanoTime()
                check(NativeBridge.folderStats(tree.path) == (totalFiles * PAYLOAD_BYTES.toLong() to totalFiles))
                val statsMs = elapsed(statsStart)
                cursorChurn(tree, 25)
                report("round=${round + 1} listingJvmMs=$kotlinListMs listingRustMs=$rustListMs " +
                    "searchJvmMs=$kotlinSearchMs searchRustMs=$rustSearchMs firstJvmMs=$jvmFirst firstRustMs=$rustFirst " +
                    "statsRustMs=$statsMs ${snapshot()}")
            }
            val fdAfter = descriptors()
            if (fdBefore != null && fdAfter != null) check(fdAfter <= fdBefore + 8) { "Open descriptors grew: $fdBefore -> $fdAfter" }
            report("cursor_churn calls=${profile.rounds * 101} fdBefore=$fdBefore fdAfter=$fdAfter")
            if (logical) sparseStats(root, allocatedBytes, report)
            val context = currentCoroutineContext()
            copyAndFaults(root, largeBytes, { context.ensureActive() }, report)
            smallCopies(root, groups, profile, { context.ensureActive() }, report)
            report("workload_complete elapsedMs=${elapsed(start)} ${snapshot()}")
        } finally {
            check(root.deleteRecursively()) { "Test cleanup failed: ${root.name}" }
        }
        report("PASS cleanup=true elapsedMs=${elapsed(start)} ${snapshot()}")
    }

    /** Linux host entry point; the Android framework is not loaded. */
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        require(args.size in 2..4) { "NativeSoak <disposable parent> <smoke|stress|full> [rounds] [largeMiB]" }
        val named = Profile.named(args[1])
        val profile = named.copy(rounds = args.getOrNull(2)?.toInt() ?: named.rounds,
            largeMiB = args.getOrNull(3)?.toInt() ?: named.largeMiB)
        run(File(args[0]).canonicalFile, profile, true, { file ->
            runCatching {
                val p = ProcessBuilder("stat", "-c", "%b", file.path).start()
                val blocks = p.inputStream.bufferedReader().use { it.readText().trim().toLong() }
                check(p.waitFor() == 0)
                blocks * 512L
            }.getOrNull()
        }, ::println)
    }
}
