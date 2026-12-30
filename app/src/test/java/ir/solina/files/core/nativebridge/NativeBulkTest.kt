package ir.solina.files.core.nativebridge

import ir.solina.files.core.archive.ArchiveEntry
import ir.solina.files.core.archive.NativeArchiveTree
import ir.solina.files.core.pdf.*
import ir.solina.files.core.fs.*
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.sync.*
import ir.solina.files.feature.editor.EditorLogic
import ir.solina.files.core.vault.NativeVaultLogic
import ir.solina.files.core.vault.VaultEntry
import ir.solina.files.core.dex.DexLogicNative
import ir.solina.files.core.rename.BatchRename
import ir.solina.files.core.rename.RenamePreview
import ir.solina.files.core.rename.RenameStatus
import ir.solina.files.core.remote.NativeRemoteInventory
import ir.solina.files.core.remote.RemoteEntry
import java.nio.file.Files
import ir.solina.files.core.pdf.view.*
import ir.solina.files.core.dex.SmaliText
import ir.solina.files.core.dex.DexClass
import ir.solina.files.core.dex.DexOrder
import ir.solina.files.core.dex.DexTree
import ir.solina.files.core.res.ArscResource
import ir.solina.files.core.res.ArscValue
import ir.solina.files.core.res.AxmlLiteralText
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class NativeBulkTest {
    @Test fun replacementBoundsAndUnicode() {
        assertFalse(EditorLogic.fitsReplacement(100000, 1, 100000, 100000))
        assertTrue(EditorLogic.fitsReplacement(8000000, 1, 1, 1))
        assertFalse(EditorLogic.fitsReplacement(8000000, 1, 2, 1))
        assertNull(EditorLogic.replaceAll("x".repeat(8192), "x", "z".repeat(1024), true, false))
        for (n in listOf(10, 20000)) {
            val text = "سلام ".repeat(n)
            val plan = requireNotNull(EditorLogic.replaceAll(text, "سلام", "درود", true, false))
            assertEquals(n, plan.count)
            assertEquals("درود ".repeat(n), plan.text)
        }
    }

    @Test fun settingsImportRejectsFloatOverflow() {
        val values = List(16) { NativeSettingsRemote.Value("unknown$it", 0) }
        fun imported(x: Double) = requireNotNull(NativeSettingsRemote.backupImport(
            values + NativeSettingsRemote.Value("editor_text_size", 4, fbits = x.toRawBits())
        ))
        for (bad in listOf(1e300, -1e300, Double.NaN, Double.POSITIVE_INFINITY)) assertTrue(imported(bad).isEmpty())
        assertEquals(14f, Float.fromBits(imported(14.0).single().fbits.toInt()))
    }

    @Test fun syncBatchThresholdParity() {
        val entry = SyncEntry(SyncKind.FILE, 5, 6, "a".repeat(64))
        val local = (0 until 256).associate { "فایل$it" to entry }
        val remote = local.toMutableMap()
        remote["فایل5"] = entry.copy(sha256 = "b".repeat(64))
        for (direction in SyncDirection.values()) for (mirror in listOf(false, true)) {
            val expected = SyncPlanner.calculate(local, remote, direction, mirror, local, false)
            assertEquals(expected, requireNotNull(SyncPlanner.nativeCalculate(local, remote, direction, mirror, local)))
        }
        assertNull(SyncPlanner.nativeCalculate(local, remote - "فایل1", SyncDirection.UPLOAD, false, local))
        val largeEntry = entry.copy(sha256 = "x".repeat(70000))
        val oversized = local.mapValues { largeEntry }
        assertNull(SyncPlanner.nativeCalculate(oversized, remote, SyncDirection.UPLOAD, false, emptyMap()))
    }

    @Test fun vaultAndDexBridgesReturnRealPlans() {
        val dirs = List(32) { VaultEntry("/dir$it", dir = true) }
        assertEquals(32, requireNotNull(NativeVaultLogic.summary(dirs, null)).folders)
        val types = List(256) { "Lpkg/Name$it;" }
        val names = requireNotNull(DexLogicNative.descriptors(types))
        assertEquals(types.map { DexClass(it).fqcn }, names.map { it.fqcn })
    }

    @Test fun textPairParityAcrossEncodingsAndLimits() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("solina-pair").toFile()
        try {
            val a = root.resolve("اول")
            val b = root.resolve("دوم")
            val engine = ir.solina.files.core.compare.FileCompare
            a.writeText("سلام😀")
            for (data in listOf(byteArrayOf(), "سلام😀".toByteArray(), "متن".toByteArray(Charsets.UTF_16),
                ByteArray(8193) { if (it == 8192) 0 else 65 }, byteArrayOf(65,0,66))) {
                b.writeBytes(data)
                val packet = requireNotNull(NativeBridge.tryTextPair(a.path,b.path))
                assertEquals(if (ir.solina.files.core.text.TextEncoding.looksBinary(data)) 0 else 1, packet[0].toInt())
                assertEquals(engine.textPair(a,b,false), engine.textPair(a,b,true))
            }
            java.io.RandomAccessFile(b,"rw").use { it.setLength(engine.TEXT_LIMIT + 1) }
            assertNull(engine.textPair(a,b,true))
            assertNull(engine.textPair(a,b,false))
            b.delete()
            assertTrue(runCatching { engine.textPair(a,b,true) }.exceptionOrNull() is java.io.IOException)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun binarySnapshotsKeepSizesAndRejectInvalidInput() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("solina-binary").toFile()
        try {
            val engine = ir.solina.files.core.compare.FileCompare
            val left = root.resolve("اول")
            val right = root.resolve("دوم")
            val content = ByteArray(131073) { it.toByte() }
            left.writeBytes(content)
            for (length in listOf(0, 1, 65535, 65536, 65537, content.size)) {
                right.writeBytes(content.copyOf(length))
                val snapshot = engine.snapshot(left, right, true)
                assertEquals(engine.snapshot(left, right, false), snapshot)
                assertEquals(length == content.size, snapshot.result.identical)
                assertEquals(content.size.toLong(), snapshot.leftSize)
                assertEquals(length.toLong(), snapshot.rightSize)
                right.writeBytes(byteArrayOf())
                assertEquals(length.toLong(), snapshot.rightSize)
            }
            right.delete()
            assertArrayEquals(byteArrayOf(2), NativeBridge.tryCompare(left.path, right.path, false))
            assertTrue(runCatching { engine.binary(left, right, true) }.exceptionOrNull() is java.io.IOException)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun folderComparisonHandlesLinksAndDifferentLengths() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("solina-entry").toFile()
        try {
            val left = root.resolve("left").apply { mkdir() }
            val right = root.resolve("right").apply { mkdir() }
            val original = left.resolve("equal").apply { writeBytes(ByteArray(65537) { 42 }) }
            Files.createLink(right.resolve("equal").toPath(), original.toPath())
            Files.createSymbolicLink(left.resolve("broken").toPath(), root.resolve("absent").toPath())
            left.resolve("size").writeBytes(ByteArray(65536))
            right.resolve("size").writeBytes(ByteArray(65537))
            left.resolve("kind").mkdir()
            right.resolve("kind").writeText("file")
            val engine = ir.solina.files.core.compare.FolderCompare
            for ((a,b) in listOf(left to right, right to left)) {
                val rows = engine.decode(requireNotNull(NativeBridge.tryCompare(a.path, b.path, true)))
                assertEquals(listOf("broken", "equal", "kind", "size"), rows.map { it.path })
                assertEquals(listOf("UNREADABLE", "SAME", "CHANGED", "CHANGED"), rows.map { it.diff.name })
                assertEquals(engine.compare(a, b, false), rows)
                assertEquals(ir.solina.files.core.compare.FileCompare.binary(a.resolve("size"), b.resolve("size"), false),
                    ir.solina.files.core.compare.FileCompare.binary(a.resolve("size"), b.resolve("size"), true))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun folderDiffMatchesJvmAcrossNestedPaths() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("solina-folders").toFile()
        try {
            val left = root.resolve("left").apply { mkdir() }
            val right = root.resolve("right").apply { mkdir() }
            val engine = ir.solina.files.core.compare.FolderCompare
            val names = listOf("a/z", "a-", "a0", "a/سند", "😀", "\uE000", "a/b/c", "line\nbreak")
            for ((i, name) in names.withIndex()) {
                if (i != 1) left.resolve(name).apply { parentFile.mkdirs(); writeText("a") }
                if (i != 2) right.resolve(name).apply { parentFile.mkdirs(); writeText(if (i == 3) "b" else "a") }
            }
            left.resolve("empty").mkdir()
            right.resolve("only/empty").mkdirs()
            for ((a,b) in listOf(left to right, right to left)) {
                val packet = requireNotNull(NativeBridge.tryCompare(a.path, b.path, true))
                val actual = engine.decode(packet)
                assertEquals((names + listOf("empty", "only/empty")).sorted(), actual.map { it.path })
                assertEquals(engine.compare(a,b,false), actual)
                assertTrue(runCatching { engine.decode(packet + packet) }.isFailure)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun analysisListingPreservesRealEmptinessAndTraversal() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("solina-analysis").toFile()
        try {
            suspend fun scan(query: String, hidden: Boolean = false) =
                requireNotNull(NativeBridge.analysisListing(root.path, hidden, query))
            assertTrue(scan("txt").physicallyEmpty)
            root.resolve(".hidden.txt").writeText("hidden")
            root.resolve("unrelated.jpg").writeText("skip")
            Files.createSymbolicLink(root.resolve("link.txt").toPath(), root.resolve("missing").toPath())
            val filtered = scan("txt")
            assertFalse(filtered.physicallyEmpty)
            assertTrue(filtered.rows.isEmpty())
            assertEquals(listOf(".hidden.txt"), scan("txt", true).rows.map { it.name })
            root.resolve("nested").mkdir()
            root.resolve("FILE.TXT").writeText("data")
            root.resolve("سند").writeText("data")
            assertEquals(setOf("nested", "FILE.TXT"), scan("txt").rows.map { it.name }.toSet())
            root.resolve("گزارش‌سال۱۴۰۵.PDF").writeText("data")
            root.resolve("الكتاب").writeText("data")
            assertEquals(setOf("nested", "سند"), scan("سند").rows.map { it.name }.toSet())
            assertEquals(setOf("nested", "گزارش‌سال۱۴۰۵.PDF"),
                scan("سال۱۴۰۵.pdf").rows.map { it.name }.toSet())
            assertEquals(setOf("nested", "الكتاب"), scan("كتاب").rows.map { it.name }.toSet())
            root.resolve("ı.txt").writeText("data")
            root.resolve("😀.jpg").writeText("data")
            for (query in listOf("سند", "   ", "txt", "NO_MATCH", "I", "😀", "سال۱۴۰۵.pdf", "كتاب", "‌")) {
                val expected = requireNotNull(NativeBridge.analysisDirectory(root.path))
                    .filter { !it.isHidden && !it.isSymlink }
                val accepted: (NativeBridge.DirEntry) -> Boolean = {
                    it.isDirectory || query.isBlank() || it.name.contains(query, ignoreCase = true)
                }
                assertEquals(expected.filter(accepted).map { it.name }.toSet(),
                    scan(query).rows.filter(accepted).map { it.name }.toSet())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun duplicatePathsAndHardLinksAreAccountedSeparately() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("solina-duplicate").toFile()
        try {
            val content = ByteArray(150000) { (it % 213).toByte() }
            val first = root.resolve("اول").apply { writeBytes(content) }
            val copy = root.resolve("copy").apply { writeBytes(content) }
            val alias = Files.createLink(root.resolve("alias").toPath(), copy.toPath()).toFile()
            val absent = root.resolve("missing")
            val rows = listOf(first, copy, absent, copy, absent, first)
            val ids = requireNotNull(NativeBridge.duplicateIds(rows.map { it.absolutePath }.toTypedArray()))
            assertArrayEquals(intArrayOf(1, 1, -1, 0, 0, 0), ids)
            val report = findDuplicates(rows, true)
            assertEquals(0L, report.recoverable)
            assertEquals(findDuplicates(rows, false), report.copy(recoverable = null))
            val complete = findDuplicates(rows + alias, true)
            assertEquals(listOf(listOf(first, copy, alias)), complete.groups)
            assertEquals(1, complete.unreadable)
            assertEquals(findDuplicates(rows + alias, false), complete.copy(recoverable = null))
            assertTrue(findDuplicates(List(512) { first }, true).groups.isEmpty())
            assertArrayEquals(content, alias.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun folderTotalsIgnoreVisiblePrefixAndPreserveEmptyBatches() {
        fun folder(path: String) = FileItem(path.substringAfterLast('/'), path, true, 0, 0, false, true)
        val dirs = listOf("/a/فرزند", "/ab", "/a", "/a/فرزند/sub", "/a/empty").map(::folder)
        val files = List(4097) { i ->
            val owner = when (i) {
                0 -> "/"
                in 1..1024 -> dirs[0].path
                in 1025..2048 -> dirs[1].path
                in 2049..3072 -> dirs[2].path
                else -> dirs[3].path
            }
            FileItem("f$i", "$owner/f$i", false, if (i == 0) Long.MAX_VALUE else i.toLong() - 3, 0, false, true)
        }
        val ends = listOf(1025, 2049, 3073, 4097, 4097)
        val expected = dirs.map { dir ->
            files.drop(1).filter { it.path.startsWith(dir.path + "/") }.sumOf { it.size.coerceAtLeast(0L) }
        }.toLongArray()
        assertArrayEquals(expected, requireNotNull(StorageReport.subtreeSizes(dirs, files, 1, ends)))
        assertNull(StorageReport.subtreeSizes(dirs, files, 1, ends.reversed()))
        assertNull(StorageReport.subtreeSizes(dirs, files, 1, ends.dropLast(1)))
        assertNull(StorageReport.subtreeSizes(dirs + dirs.first(), files, 1, ends + files.size))
        assertNull(StorageReport.subtreeSizes(dirs, files, 0, ends))
    }

    private enum class Kind { IMAGE, TEXT, OTHER }

    @Test fun storageReportMatchesStableJvmAnalysis() {
        val rng = Random(92)
        val kinds = Kind.values()
        fun kind(item: FileItem) = kinds[item.name.length % kinds.size]
        fun partial(item: FileItem) = item.path.endsWith("3")
        val files = List(8192) { i ->
            FileItem("سند$i", "/$i", false, rng.nextLong(-1, 150) * 1024 * 1024,
                rng.nextLong(-1, 12), false, true)
        }
        val dirs = files.take(300).map { it.copy(isDirectory = true) }
        val actual = requireNotNull(StorageReport.analyze(files, dirs, 10, ::kind, ::partial))
        val sorted = files.sortedByDescending { it.size }
        assertEquals(sorted, actual.files)
        assertEquals(dirs.sortedByDescending { it.size }, actual.folders)
        assertEquals(sorted.filter { it.lastModified in 1L..10L }.sortedBy { it.lastModified }, actual.old)
        assertEquals(sorted.filter(::partial), actual.partial)
        assertEquals(sorted.count { it.size >= 100L * 1024 * 1024 }, actual.largeCount)
        assertEquals(sorted.sumOf { it.size.coerceAtLeast(0L) }, actual.total)
        assertEquals(sorted.groupBy(::kind).map { (k, rows) ->
            Triple(k, rows, rows.sumOf { it.size.coerceAtLeast(0L) })
        }.sortedByDescending { it.third }, actual.categories)
        assertNull(StorageReport.analyze(List(2) { files.first().copy(size = Long.MAX_VALUE) },
            emptyList(), 10, ::kind, ::partial))
    }

    @Test fun groupedRowsPreserveKeysOrderAndCurrentValues() {
        val labels = listOf("سلام", "", "a", "A", "😀", "a/b", "İ", "i", "آ", "é", "é")
        val rows = List(8192) { ArscResource(it, labels[it % labels.size], "name$it", emptyList()) }
        val groups = requireNotNull(NativeGroups.native(rows, { it.type }, { it.id }))
        assertEquals(labels, groups.keys.toList())
        assertEquals(rows.groupBy({ it.type }, { it.id }), groups)
        val current = rows.associateBy { it.id }.toMutableMap()
        current[0] = rows[0].copy(name = "edited")
        assertEquals("edited", current.getValue(groups.getValue("سلام").first()).name)
        val entries = rows.map { ArchiveEntry(it.type + "/" + it.name, false, 1) }
        assertEquals(entries.groupBy { it.parent }, NativeGroups.group(entries, { it.parent }, { it }))
        assertNull(NativeGroups.native(listOf("x".repeat(65536)), { it }, { it }))
    }

    @Test fun renamePreviewMatchesJvmForCyclesConflictsAndUnchangedNames() {
        val random = Random(89)
        fun row(i: Int, target: String, status: RenameStatus = RenameStatus.OK): RenamePreview {
            val name = "سندA$i"
            return RenamePreview(FileItem(name, "/tmp/$name", false, 1, 1, false, true), target, status)
        }
        fun checkPlan(rows: List<RenamePreview>, existing: List<String>) {
            val expected = BatchRename.jvmPreview(rows, existing)
            val actual = requireNotNull(BatchRename.nativePreview(rows, existing))
            assertEquals(expected, actual)
            assertEquals(expected.canApply, actual.canApply)
        }
        val ring = List(4096) { row(it, "سندa" + ((it + 1) % 4096)) }
        checkPlan(ring, ring.map { it.item.name })
        checkPlan(ring, ring.map { it.item.name } + "سندa0")
        repeat(30) {
            val rows = List(512) { i ->
                when (random.nextInt(10)) {
                    0 -> row(i, "سندA$i", RenameStatus.UNCHANGED)
                    1 -> row(i, "/", RenameStatus.INVALID)
                    2 -> row(i, "İ")
                    else -> row(i, "سندa" + random.nextInt(650))
                }
            }
            checkPlan(rows, rows.map { it.item.name } + listOf("سندa1", "i\u0307"))
        }
        assertNull(BatchRename.nativePreview(ring.take(1) + ring.take(1), emptyList()))
        assertNull(BatchRename.nativePreview(listOf(row(1, "x".repeat(65536))), emptyList()))
    }

    @Test fun dexOrderingMatchesJvmAcrossPackagesAndClasses() {
        val labels = listOf("سلام", "A", "a", "İ", "😀", "ΣΟΣ", "ز", "آ", "é", "Ｅ", "ABC", "abc")
        val classes = List(4096) {
            val pkg = if (it % 2 == 0) "common" else "p$it"
            DexClass("L$pkg/" + labels[it % labels.size] + ";")
        }
        val expected = classes.sortedWith(compareBy<DexClass> { it.fqcn.lowercase() }.thenBy { it.fqcn })
        val order = requireNotNull(DexOrder.indices(classes) { it.fqcn })
        assertEquals(expected, order.map { classes[it] })
        val jvm = DexTree(classes, false)
        val native = DexTree(classes, true)
        assertNotNull(native.plan)
        for (pkg in listOf("", "common")) assertEquals(jvm.children(pkg), native.children(pkg))
        assertNull(DexOrder.indices(listOf("a".repeat(65536))) { it })
    }

    @Test fun archiveOrderingAndOverlappingSelections() {
        val names = listOf("سلام", "A", "a", "İ", "😀", "ΣΟΣ", "ز", "آ", "é", "Ｅ")
        val entries = List(4096) { ArchiveEntry("root/" + names[it % names.size], it % 3 == 0, it.toLong()) }
        val expected = entries.sortedWith(compareBy<ArchiveEntry>({ !it.isDirectory }, { it.name.lowercase() }))
        assertEquals(expected, NativeArchiveTree.ordered(entries))
        assertEquals(expected, NativeArchiveTree.sorted(entries))
        assertNull(NativeArchiveTree.ordered(listOf(ArchiveEntry("a".repeat(65536), false, 1))))
        val paths = List(4096) { "root/$it/file" }
        val selected = (0..4095 step 3).map { "root/$it" } + "root/0/file"
        assertEquals(paths.filterIndexed { i, _ -> i % 3 == 0 }, NativeArchiveTree.matching(paths, selected, true))
    }

    @Before fun requireNative() {
        if (System.getProperty("solina.requireNative") == "true") assertTrue(NativeBridge.available)
        assumeTrue(NativeTooling.enabled)
    }

    @Test fun packedSamples() {
        val random = Random(71)
        for (bits in listOf(1, 2, 4, 16)) for (colors in 1..8) for (columns in 1..40) {
            val row = (columns * colors * bits + 7) / 8
            val data = random.nextBytes(row * 3)
            assertArrayEquals(PdfCompression.samples(data, columns, colors, bits, false),
                NativeTooling.bytes(NativeTooling.PDF_PACKED_TIFF, data, columns, colors * 256 + bits))
        }
    }

    @Test fun lzwWidths() {
        for (early in 0..1) {
            val stream = StringBuilder()
            fun code(n: Int, width: Int) { stream.append(n.toString(2).padStart(width, '0')) }
            code(256, 9)
            repeat(4100) { i ->
                code(i % 256, when {
                    i < 255 - early -> 9
                    i < 767 - early -> 10
                    i < 1791 - early -> 11
                    else -> 12
                })
            }
            code(256, 12)
            listOf(65, 66, 258, 260, 257).forEach { code(it, 9) }
            val packed = stream.chunked(8).map { it.padEnd(8, '0').toInt(2).toByte() }.toByteArray()
            val expected = ByteArray(4100) { it.toByte() } + "ABABABA".toByteArray()
            assertArrayEquals(expected, PdfCompression.lzw(packed, early, false))
            assertArrayEquals(expected, NativeTooling.bytes(NativeTooling.PDF_LZW, packed, early))
            val dict = PdfDictionary().apply {
                this["Filter"] = PdfName("LZWDecode")
                this["DecodeParms"] = PdfDictionary().apply { this["EarlyChange"] = PdfNumber(early.toLong()) }
            }
            assertArrayEquals(expected, PdfFilters.decode(packed, dict) { it })
        }
    }

    @Test fun chainedFiltersAndRecovery() {
        val data = "FE 41 80>".toByteArray()
        val names = listOf("ASCIIHexDecode", "RL")
        val expected = "AAA".toByteArray()
        assertArrayEquals(expected, PdfCompression.pipeline(data, names, emptyList()) { it })
        val dict = PdfDictionary().apply { this["Filter"] = PdfArray(names.mapTo(ArrayList()) { PdfName(it) }) }
        assertArrayEquals(expected, PdfFilters.decode(data, dict) { it })
        assertArrayEquals(expected, PdfCompression.runs(byteArrayOf(-2, 65, -128), false))
        assertTrue(runCatching { PdfCompression.runs(byteArrayOf(123)) }.exceptionOrNull() is PdfException)
        assertTrue(runCatching { PdfCompression.lzw(byteArrayOf(0), 0) }.exceptionOrNull() is PdfException)
        val compressed = ByteArrayOutputStream().also { out ->
            DeflaterOutputStream(out).use { it.write(byteArrayOf(0x12, 0x34, 0x56)) }
        }.toByteArray()
        val params = PdfDictionary().apply {
            this["Predictor"] = PdfNumber(2L)
            this["BitsPerComponent"] = PdfNumber(4L)
            this["Columns"] = PdfNumber(3L)
            this["Colors"] = PdfNumber(2L)
        }
        assertArrayEquals(byteArrayOf(0x12, 0x46, 0x9c.toByte()), PdfCompression.pipeline(compressed, listOf("Fl"), listOf(params)) { it })
    }

    @Test fun classicAndCompressedObjectIndices() {
        val rows = " 0000000000 65535 f\r\n9000000000 00001 n\r\ntrailer".toByteArray()
        val batch = requireNotNull(PdfNativeIndex.table(rows, 2))
        assertEquals(0L, batch.rows.long)
        assertEquals(65535, batch.rows.int)
        assertEquals(9000000000L, batch.rows.long)
        assertEquals(1, batch.rows.int)
        assertEquals("\r\ntrailer", String(rows, batch.consumed, rows.size - batch.consumed))
        val data = "1 0 2 3 abc123".toByteArray()
        val (numbers, offsets) = requireNotNull(PdfNativeIndex.objectPairs(data, 8, 2))
        assertArrayEquals(intArrayOf(1, 2), numbers)
        assertArrayEquals(intArrayOf(0, 3), offsets)
        assertNull(PdfNativeIndex.objectPairs(data, 8, 3))
        assertEquals(99L, PdfNativeIndex.startOffset("startxref\n10\n%%EOF\nstartxref\n99\n%%EOF".toByteArray()))
    }

    @Test fun crossReferenceAcrossBatchBoundary() {
        val output = ByteArrayOutputStream()
        val writer = PdfWriter(output)
        writer.header("1.7")
        fun write(n: Int, text: String) = writer.write(n, PdfLexer(BytesSource(text.toByteArray())).readObject())
        write(1, "<< /Type /Catalog /Pages 8192 0 R >>")
        write(8192, "<< /Type /Pages /Kids [8193 0 R] /Count 1 >>")
        write(8193, "<< /Type /Page /Parent 8192 0 R /MediaBox [0 0 300 500] >>")
        writer.finish(1, 8194, byteArrayOf(1, 2))
        for (native in listOf(true, false)) PdfFile.open(BytesSource(output.toByteArray()), native = native).use {
            assertEquals(8193, it.pages().single().ref.number)
        }
    }

    @Test fun readerLayout() {
        val random = Random(77)
        repeat(100) {
            val sizes = FloatArray(512) { random.nextFloat() * 900 + 10 }
            val ref = DocLayout(sizes, 1234f, 4.5f, 12f, 35f, 7f, false)
            val actual = DocLayout(sizes, 1234f, 4.5f, 12f, 35f, 7f)
            assertNotNull(actual.nativeLayout())
            assertEquals(ref.contentHeight, actual.contentHeight, 0f)
            assertEquals(ref.scale, actual.scale, 0f)
            for (p in 0 until actual.pageCount) {
                assertEquals(ref.top(p), actual.top(p), 0f)
                assertEquals(ref.bottom(p), actual.bottom(p), 0f)
                assertEquals(ref.width(p), actual.width(p), 0f)
                val top = ref.top(p) - 5f
                assertEquals(ref.visible(top, top + 900f), actual.visible(top, top + 900f))
            }
        }
        assertEquals(0, DocLayout(floatArrayOf(), 1f, 0f, 0f).position(Viewport(1f,0f,0f)).first)
    }

    @Test fun cachedLineSelectionAndBrackets() {
        val source = ")سلام(\n\n[abc[\n»متن«"
        val starts = intArrayOf(0, 7, 8, 14)
        val directions = booleanArrayOf(true, false, false, true)
        val boxes = FloatArray(source.length * 4)
        for (i in source.indices) {
            if (source[i] == '\n') continue
            val y = 16f * starts.indexOfLast { it <= i }
            val x = i * 4f
            floatArrayOf(x, y, x + 3f, y + 10f).copyInto(boxes, i * 4)
        }
        val ref = PageText(source, boxes, starts, directions, intArrayOf())
        val actual = requireNotNull(PdfTextLayout.prepareNative(source, boxes, starts, directions, intArrayOf()))
        assertEquals("(سلام)\n\n[abc]\n«متن»", actual.text)
        for (x in -3..90) for (y in -3..70) {
            assertEquals(ref.indexAt(x.toFloat(), y.toFloat(), 3f), actual.indexAt(x.toFloat(), y.toFloat(), 3f))
        }
    }

    @Test fun resourceAndSmaliEscapes() {
        val random = Random(76)
        val entries = listOf("سلام", "😀", "&#x1F600;", "&amp;lt;", "&#999999999;", "&apos;", "<>", "\n", "\t", "'")
        repeat(100) {
            val text = List(400) { entries.random(random) }.joinToString(" ")
            for (quote in listOf('"', '\'')) {
                val encoded = NativeTooling.text(NativeTooling.XML_ESCAPE, text, quote.code)!!.concatToString()
                assertEquals(AxmlLiteralText.escapeJvm(text, quote), encoded)
                assertEquals(text, AxmlLiteralText.unescape(encoded))
            }
            assertEquals(AxmlLiteralText.unescapeJvm(text), NativeTooling.text(NativeTooling.XML_UNESCAPE, text)!!.concatToString())
        }
        val smali = "const-string v0, \"\\u06CC \\uD83D\\uDE00 \\u200F \\u0000 \\uD800\" # \\u06CC\n".repeat(90)
        assertEquals(SmaliText.readableJvm(smali), SmaliText.readableNative(smali))
        assertEquals(SmaliText.unescapeJvm(smali), NativeTooling.text(NativeTooling.SMALI_UNESCAPE, smali)!!.concatToString())
    }

    @Test fun queueReplacementAndRepeatedRestart() {
        val root = Files.createTempDirectory("queue-identity").toFile()
        try {
            val src = root.resolve("src").apply { mkdir() }
            val dst = root.resolve("dst").apply { mkdir() }
            val items = (0..5).map { FileItem.of(src.resolve("سند$it").apply { writeText("original") }) }
            val job = TransferRequest(items, src.path, dst.path, true, Conflict.OVERWRITE, true)
            val store = QueueJournal(root.resolve("journal"), true)
            store.save(job)
            store.checkpoint(job.id, 1)
            val original = src.resolve("سند2")
            val time = original.lastModified()
            assertTrue(original.renameTo(root.resolve("old")))
            original.writeText("modified")
            assertTrue(original.setLastModified(time))
            dst.resolve("سند4").writeText("already copied")
            val request = store.load { fail() }.single()
            assertNotNull(request.stamps)
            val kept = request.recoverable()
            assertEquals(listOf(items[1], items[3], items[5]), kept)
            val next = QueueCodec.resumed(request, kept)
            assertArrayEquals(intArrayOf(1,3,5), next.originalIndices)
            assertEquals(kept, next.recoverable())
            store.checkpoint(job.id, next.originalIndices!![1])
            val again = store.load { fail() }.single()
            assertEquals(listOf(items[3], items[5]), again.recoverable())
            assertTrue(dst.renameTo(root.resolve("old-target")))
            assertTrue(dst.mkdir())
            assertTrue(again.recoverable().isEmpty())
            assertTrue(next.recoverable().isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test fun dexAndResourceQueries() {
        val scope = List(500) { DexClass("Lcom/sample/Name$it;") }
        val matches = requireNotNull(NativeSourceSearch.classes(scope, "nAme", false, false, 50))
        assertEquals(51, matches.size)
        assertEquals("Name", matches[0].name.substring(matches[0].start, matches[0].end))
        assertTrue(requireNotNull(NativeSourceSearch.classes(scope, "name", false, true, 10)).isEmpty())
        val rows = List(500) { i ->
            ArscResource(0x7f000000 + i, if (i%2 == 0) "string" else "array", "key$i",
                listOf(ArscValue("", "string", "Document", true), ArscValue("fa", "string", "سند$i", true)))
        }
        for (type in listOf(null,"string","array")) for (q in listOf("0x7f00", "سند1", "key0", "doc", "missing", "KEY4")) {
            val expected = rows.filter { r -> (type == null || type == r.type) &&
                (r.name.contains(q,true) || r.hexId.contains(q,true) || r.values.any { it.text.contains(q,true) }) }
            assertEquals(expected, NativeSourceSearch.resources(rows,type,q))
        }
        val smali = ".method public make()V\r\n   const-string v0, \"\\u06CC\"\n.field private data:I"
        for ((mode, q, number) in listOf(Triple(0,"ی",2),Triple(2,"make",1),Triple(3,"data",3),Triple(4,"const",2))) {
            val hit = requireNotNull(NativeSourceSearch.lines(smali,q,mode,false,false)).single()
            assertEquals(number, hit.line)
            val source = smali.substring(hit.from, hit.until)
            assertEquals(smali.lines()[number-1],source)
            assertEquals(q,SmaliText.unescape(source.substring(hit.start, hit.end)))
        }
    }

    @Test fun explorerMembershipAndReveal() {
        val random = Random(84)
        val rows = List(1200) { i -> FileItem("سند$i","remote://test/سند$i",false,1,1,false,true) }
        repeat(40) {
            val selected = rows.shuffled(random).take(300).map { it.path }.toSet() + "/gone"
            val visible = rows.shuffled(random).take(800)
            val paths = visible.map { it.path }
            assertEquals(paths.toSet(), ExplorerSets.selectAll(paths + paths))
            assertEquals(paths.toSet() - selected, ExplorerSets.invert(paths, selected))
            assertEquals(selected.intersect(paths.toSet()), ExplorerSets.retain(visible, selected))
            assertEquals(visible.filter { it.path in selected }, ExplorerSets.items(visible, selected))
            assertEquals(visible.filterNot { it.path in selected }, ExplorerSets.items(visible, selected, true))
            assertEquals(visible.indexOfFirst { it.path in selected }, ExplorerSets.firstVisible(visible, selected))
            assertEquals(paths.filter { it in selected }, ExplorerSets.conflicts(paths, selected))
        }
    }

    @Test fun remoteConflictPolicies() {
        val names = listOf("سند.txt", "سند (1).txt", "سند (3).txt", ".profile", "a.b")
        val rows = names.map { RemoteEntry(it,"/dst/$it",it == "a.b",1,0) }
        for (name in names + "new") for (policy in Conflict.entries) {
            val expected = NativeRemoteInventory.destination("/dst", rows, name, name == "a.b", policy, false)
            assertEquals(expected, NativeRemoteInventory.destination("/dst", rows, name, name == "a.b", policy, true))
        }
        for (enabled in listOf(false,true)) {
            val unsafe = rows.first().copy(isSymlink = true)
            assertThrows(java.io.IOException::class.java) {
                NativeRemoteInventory.destination("/dst", listOf(unsafe), unsafe.name, false, Conflict.OVERWRITE, enabled)
            }
        }
    }
}
