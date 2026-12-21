package ir.solina.files.core.trash

import ir.solina.files.core.fs.Conflict
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.model.FileItem
import java.io.File
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecycleBinTest {
    @get:Rule val temp = TemporaryFolder()

    private suspend fun trash(bin: RecycleBin, file: File) {
        val result = bin.moveToTrash(listOf(FileItem.of(file))).last() as OpProgress.Finished
        assertEquals(1, result.okCount)
        assertFalse(file.exists())
    }

    @Test fun restoreKeepsNewFileAndRestoresEmptyDirectory() = runBlocking {
        val base = temp.newFolder()
        val bin = RecycleBin.forStorage(base.path)
        val file = base.resolve("آزمون.txt").apply { writeText("old") }
        trash(bin, file)
        val entry = bin.list().single()
        assertEquals(3L, entry.info.size)
        file.writeText("new")
        assertEquals(1, (bin.restore(listOf(entry), Conflict.SKIP).last() as OpProgress.Finished).skipped.size)
        assertEquals(1, (bin.restore(listOf(entry)).last() as OpProgress.Finished).okCount)
        assertEquals("new", file.readText())
        assertTrue(base.listFiles()!!.any { it.isFile && it.readText() == "old" })
        val folder = base.resolve("folder").apply { mkdir(); resolve("empty").mkdir() }
        trash(bin, folder)
        bin.restore(bin.list()).last()
        assertTrue(folder.resolve("empty").isDirectory)
        assertTrue(bin.list().isEmpty())
    }

    @Test fun confirmedSnapshotExcludesLateArrivalsAndForgedPaths() = runBlocking {
        val base = temp.newFolder()
        val bin = RecycleBin.forStorage(base.path)
        val keep = base.resolve("keep").apply { writeText("untouched") }
        trash(bin, base.resolve("a").apply { writeText("first") })
        val confirmed = bin.list()
        val forged = confirmed.single().copy(stored = keep)
        assertEquals(0, (bin.purge(listOf(forged)).last() as OpProgress.Finished).okCount)
        assertEquals("untouched", keep.readText())
        trash(RecycleBin.forStorage(base.path), base.resolve("b").apply { writeText("second") })
        assertEquals(1, (bin.purge(confirmed).last() as OpProgress.Finished).okCount)
        assertEquals("b", bin.list().single().name)
    }

    @Test fun changedPayloadAndInvalidMetadataAreRejected() = runBlocking {
        val base = temp.newFolder()
        val bin = RecycleBin.forStorage(base.path)
        trash(bin, base.resolve("a").apply { writeText("first") })
        val entry = bin.list().single()
        entry.stored.writeText("changed payload")
        assertEquals(0, (bin.purge(listOf(entry)).last() as OpProgress.Finished).okCount)
        assertEquals(0, (bin.restore(listOf(entry)).last() as OpProgress.Finished).okCount)
        val record = bin.root.resolve("info/${entry.info.id}.json")
        record.writeText(record.readText().replace(entry.info.id, "../../outside"))
        assertTrue(bin.list().isEmpty())
        assertTrue(entry.stored.exists())
    }

    @Test fun incompleteRecordCanBeRestoredButDoesNotExpire() = runBlocking {
        val base = temp.newFolder()
        var now = 100L
        val bin = RecycleBin(base.resolve("bin")) { now }
        val original = base.resolve("report").apply { writeText("old") }
        trash(bin, original)
        val info = bin.list().single().info
        val record = bin.root.resolve("info/${info.id}.json")
        record.writeText(record.readText().replace("\"size\":3", "\"size\":-1"))
        now += 1000
        assertTrue(bin.list().single().pending)
        assertEquals(0, bin.purgeOlderThan(500))
        assertEquals(1, (bin.restore(bin.list()).last() as OpProgress.Finished).okCount)
        assertEquals("old", original.readText())
    }

    @Test fun retentionOnlyRemovesExpiredEntries() = runBlocking {
        val base = temp.newFolder()
        var now = 100L
        val bin = RecycleBin(base.resolve("bin")) { now }
        trash(bin, base.resolve("old").apply { writeText("old") })
        now += 1000
        trash(bin, base.resolve("recent").apply { writeText("recent") })
        assertEquals(0, bin.purgeOlderThan(0))
        assertEquals(1, bin.purgeOlderThan(500))
        assertEquals("recent", bin.list().single().name)
    }
}
