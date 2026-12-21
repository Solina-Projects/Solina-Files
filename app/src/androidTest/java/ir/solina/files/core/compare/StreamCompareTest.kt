package ir.solina.files.core.compare

import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StreamCompareTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun comparesBeyondBlockAndHashesBothTails() = runBlocking {
        val a = temp.newFile()
        val b = temp.newFile()
        val content = ByteArray(131073) { it.toByte() }
        a.writeBytes(content)
        for (other in listOf(content, content.copyOf().apply { this[65536] = 7 }, content.copyOf(65536), byteArrayOf())) {
            b.writeBytes(other)
            val expected = FileCompare.Binary(content.contentEquals(other), FileCompare.sha256(a), FileCompare.sha256(b))
            assertEquals(65, requireNotNull(NativeBridge.tryCompare(a.path, b.path, false)).size)
            assertEquals(expected, FileCompare.binary(a, b, true))
            assertEquals(expected, FileCompare.binary(a, b, false))
        }
    }

    @Test fun deniedSubtreeDoesNotImplyDeletion() = runBlocking {
        val a = temp.newFolder()
        val b = temp.newFolder()
        for (root in listOf(a, b)) {
            root.resolve("private").mkdir()
            root.resolve("private/child").writeText("hidden by permissions")
            root.resolve("public").writeText("visible")
        }
        val denied = b.resolve("private")
        try {
            org.junit.Assume.assumeTrue(denied.setReadable(false, false) && denied.listFiles() == null)
            val native = FolderCompare.decode(requireNotNull(NativeBridge.tryCompare(a.path, b.path, true)))
            assertEquals(native, FolderCompare.compare(a, b, false))
            assertEquals(mapOf("private" to EntryDiff.UNREADABLE, "public" to EntryDiff.SAME),
                native.associate { it.path to it.diff })
        } finally {
            denied.setReadable(true, true)
        }
    }

    @Test fun recursivePathsAndUnreadableRoot() = runBlocking {
        val a = temp.newFolder()
        val b = temp.newFolder()
        for (root in listOf(a, b)) {
            root.resolve("زیر").mkdir()
            root.resolve("زیر/a\nb").writeText("same")
            root.resolve("zero").createNewFile()
        }
        a.resolve("زیر/x").writeText("01")
        b.resolve("زیر/x").writeText("02")
        a.resolve("x").writeText("1")
        b.resolve("x").writeText("123")
        a.resolve("only").writeText("a")
        b.resolve("sub").mkdir()
        b.resolve("sub/only").writeText("b")
        b.resolve("empty").mkdir()
        a.resolve("conflict").mkdir()
        b.resolve("conflict").createNewFile()
        suspend fun both(left: File): List<ArchiveEntryDiff> {
            val result = FolderCompare.decode(requireNotNull(NativeBridge.tryCompare(left.path, b.path, true)))
            assertEquals(result, FolderCompare.compare(left, b, false))
            return result
        }
        assertEquals(mapOf(
            "زیر/a\nb" to EntryDiff.SAME, "zero" to EntryDiff.SAME, "زیر/x" to EntryDiff.CHANGED,
            "x" to EntryDiff.CHANGED, "only" to EntryDiff.REMOVED, "sub/only" to EntryDiff.ADDED,
            "empty" to EntryDiff.ADDED, "conflict" to EntryDiff.CHANGED,
        ), both(a).associate { it.path to it.diff })
        assertEquals(EntryDiff.UNREADABLE, both(a.resolve("absent")).single().diff)
        assertTrue(both(b).all { it.diff == EntryDiff.SAME })
    }
}
