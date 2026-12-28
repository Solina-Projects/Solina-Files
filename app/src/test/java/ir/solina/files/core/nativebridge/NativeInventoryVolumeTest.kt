package ir.solina.files.core.nativebridge

import ir.solina.files.core.archive.ArchiveVolumes
import ir.solina.files.core.download.DownloadCheckpoint
import ir.solina.files.core.download.PublicationIntegrity
import ir.solina.files.core.download.ResumePolicy
import ir.solina.files.core.archive.NativeArchiveVolumes
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.MoveInventory
import ir.solina.files.core.remote.NativeRemoteInventory
import ir.solina.files.core.remote.RemoteTransfers
import ir.solina.files.core.remote.RemoteSessions
import ir.solina.files.core.remote.RemoteConnection
import ir.solina.files.core.remote.RemoteProtocol
import ir.solina.files.core.remote.Place
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.fs.Conflict
import ir.solina.files.core.fs.OpProgress
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.last
import ir.solina.files.core.remote.RemoteEntry
import ir.solina.files.core.remote.RemoteFileSystem
import ir.solina.files.core.remote.RemoteMoveInventory
import ir.solina.files.core.remote.RemotePaths
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

class NativeInventoryVolumeTest {
    private fun temp(block: (File) -> Unit) {
        if (System.getProperty("solina.requireNative") == "true") assertTrue(NativeBridge.available)
        assumeTrue(NativeBridge.available)
        val root = Files.createTempDirectory("solina-inventory").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }

    @Test fun moveInventorySingleFileAndCallback() = temp { root ->
        val file = File(root,"سلام").apply { writeText("data") }
        val checked = ArrayList<File>()
        val inventory = MoveInventory().apply { capture(file) }
        assertFalse(inventory.removeUnchanged { false })
        assertTrue(file.exists())
        assertTrue(inventory.removeUnchanged { checked += it; true })
        assertEquals(listOf(file,file),checked)
        assertFalse(file.exists())
    }

    @Test fun moveInventoryIdentityAndSymlink() = temp { root ->
        val source = File(root,"source").apply { mkdir() }
        val file = File(source,"same").apply { writeText("old") }
        val old = File(root,"old")
        val stamp = file.lastModified()
        val inventory = MoveInventory().apply { capture(source) }
        assertTrue(file.renameTo(old))
        file.writeText("new"); file.setLastModified(stamp)
        assertFalse(inventory.removeUnchanged())
        assertEquals("new",file.readText())
        val second = MoveInventory().apply { capture(source) }
        assertTrue(file.delete())
        Files.createSymbolicLink(file.toPath(),old.toPath())
        assertFalse(second.removeUnchanged())
        assertEquals("old",old.readText())
    }

    @Test fun volumeResolutionAndJoin() = temp { root ->
        val a = File(root,"pack.zip.001").apply { writeText("first") }
        val b = File(root,"pack.ZIP.002").apply { writeText("second") }
        val p = NativeArchiveVolumes.plan(b, root.listFiles()!!)!!
        assertEquals(2,p.kind)
        assertEquals(listOf(a,b),p.parts)
        var merged: File? = null
        ArchiveVolumes.resolve(b,LocalFileAccess).use {
            merged = it.file
            assertEquals("firstsecond",it.file.readText())
            assertEquals(listOf(a,b),it.originals)
        }
        assertFalse(merged!!.exists())
        assertTrue(a.isFile && b.isFile)
        File(root,"pack.zip.004").writeText("gap")
        assertEquals(0,NativeArchiveVolumes.plan(a, root.listFiles()!!)!!.kind)
        assertThrows(IOException::class.java) { ArchiveVolumes.resolve(a,LocalFileAccess) }
    }

    private fun e(path: String, dir: Boolean, bytes: Long = 0) = RemoteEntry(path.substringAfterLast('/'),path,dir,bytes,1)
    @Test fun nativeInventoryMatchesFallbackAndRejectsBadTree() = temp {
        val root = e("/root",true)
        val dir = e("/root/سلام",true)
        val file = e("/root/سلام/file",false,19)
        val rows = listOf(root,dir,file)
        assertEquals(NativeRemoteInventory.plan("/root",rows,false),NativeRemoteInventory.plan("/root",rows,true))
        assertEquals(listOf(2,1,0),NativeRemoteInventory.plan("/root",rows,true).removalOrder)
        assertEquals(listOf(dir),RemotePaths.checkedListing("/root",listOf(dir)))
        assertThrows(IOException::class.java) { RemotePaths.checkedListing("/root", listOf(dir,dir)) }
        assertThrows(IOException::class.java) { NativeRemoteInventory.plan("/root",listOf(root,file),true) }
        assertThrows(IOException::class.java) { NativeRemoteInventory.plan("/root",listOf(root,dir.copy(isSymlink=true)),true) }
        val surrogate = e("/root/\uD800",false)
        assertEquals(listOf(surrogate),RemotePaths.checkedListing("/root",listOf(surrogate)))
    }

    @Test fun indexedRemoteChildrenMatchJvmAndRejectWrongParents() {
        val rows = mutableListOf(e("/root", true), e("/root/a", true), e("/root/ab", true))
        repeat(4096) { i ->
            val dir = if (i % 2 == 0) "a" else "ab"
            rows.add(e("/root/$dir/سند$i", false, i.toLong()))
        }
        val plan = NativeRemoteInventory.plan("/root", rows, true)
        assertEquals(NativeRemoteInventory.plan("/root", rows, false), plan)
        val children = plan.children(rows)
        val expected = rows.drop(1).groupBy { RemotePaths.parent(it.path) }
        for (i in 0..2) assertEquals(expected.getValue(rows[i].path).associateBy { it.path }, children[i])
        val wrong = plan.parents.toMutableList()
        wrong[2] = 2
        assertThrows(IOException::class.java) { plan.copy(parents = wrong).children(rows) }
        assertThrows(IOException::class.java) { plan.children(rows.dropLast(1)) }
        assertTrue(NativeRemoteInventory.plan("/root", rows.take(1), true).children(rows.take(1)).isEmpty())
    }

    @Test fun remoteOrderingRespectsDisplayAndUploadContracts() {
        for (labels in listOf(listOf("b", "A", "B", "a", "10", "2"),
            listOf("سلام", "سند", "I", "ı", "İ", "Σ", "ς", "σ", "é", "É", "ß"))) {
            val rows = List(4096) { i ->
                val label = labels[i % labels.size]
                RemoteEntry(label, "/$label", i % 3 == 0, i.toLong(), 0)
            }
            val expected = rows.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            assertEquals(expected, NativeRemoteInventory.ordered(rows, true, { it.name }, { it.isDirectory }))
            assertEquals(expected, NativeRemoteInventory.display(rows))
            val files = rows.mapIndexed { i, row -> java.io.File("/$i/" + row.name) }.toTypedArray()
            assertEquals(files.sortedBy { it.name }, NativeRemoteInventory.uploads(files))
        }
        val emoji = List(300) { e("/😀$it", false) }
        assertNull(NativeRemoteInventory.ordered(emoji, true, { it.name }, { it.isDirectory }))
        assertEquals(emoji.sortedBy { it.name }, NativeRemoteInventory.display(emoji))
    }

    private class FakeRemote(override val nonRecursiveDirectoryDelete: Boolean = true): RemoteFileSystem {
        val rows = linkedMapOf("/root" to RemoteEntry("root","/root",true,0,1),
            "/root/a" to RemoteEntry("a","/root/a",false,3,1))
        val data = mutableMapOf("/root/a" to "abc".toByteArray())
        val deleted = ArrayList<String>()
        override val exactFileSizes = true
        override fun connect() = Unit
        override fun close() = Unit
        override fun list(path: String) = rows.values.filter { it.path != path && RemotePaths.parent(it.path) == path }
        override fun stat(path: String) = rows[path]
        override fun openInput(path: String): InputStream = ByteArrayInputStream(data.getValue(path))
        override fun download(path: String, into: OutputStream, onBytes: (Long) -> Unit) {
            val b = data.getValue(path)
            into.write(b); onBytes(b.size.toLong())
        }
        var corruptUpload = false
        override fun upload(from: InputStream, path: String, onBytes: (Long) -> Unit) {
            val bytes = from.readBytes()
            data[path] = if (corruptUpload) ByteArray(bytes.size) else bytes
            rows[path] = RemoteEntry(path.substringAfterLast('/'),path,false,bytes.size.toLong(),1)
            onBytes(bytes.size.toLong())
        }
        override fun mkdir(path: String) = error("not used")
        override fun rename(from: String, to: String) = error("not used")
        override fun delete(path: String, recursive: Boolean) {
            assertFalse(recursive)
            assertTrue(list(path).isEmpty())
            deleted += path; rows.remove(path); data.remove(path)
        }
    }

    @Test fun remoteMoveVerifiesBytesAndNeverRecursivelyDeletes() = temp { root ->
        val local = File(root,"copy").apply { mkdir() }
        val file = File(local,"a").apply { writeText("bad") }
        val fs = FakeRemote()
        val inventory = RemoteMoveInventory.capture(fs,"/root",true,0){}
        assertThrows(IOException::class.java) { inventory.remove(fs,local){} }
        assertTrue(fs.deleted.isEmpty())
        file.writeText("abc")
        fs.rows["/root/late"] = e("/root/late",false,1)
        assertThrows(IOException::class.java) { inventory.remove(fs,local){} }
        assertTrue(fs.deleted.isEmpty())
        fs.rows.remove("/root/late")
        inventory.remove(fs,local){}
        assertEquals(listOf("/root/a","/root"),fs.deleted)
        assertTrue(local.isDirectory)
        assertThrows(IOException::class.java) { RemoteMoveInventory.capture(FakeRemote(false),"/root",true,0){} }
    }
    @Test fun productionTransferKeepsSourceOnCorruptUpload() = temp { root ->
        val fs = FakeRemote().apply { corruptUpload = true }
        val connection = RemoteConnection("test","test",RemoteProtocol.FTP,"example",anonymous=true)
        val sessions = RemoteSessions({ connection }, factory = { fs })
        val file = File(root,"local").apply { writeText("keep") }
        val result = runBlocking {
            RemoteTransfers.transfer(listOf(FileItem.of(file)), Place.Remote("test","/root"),true,
                Conflict.SKIP,sessions,root).last() as OpProgress.Finished
        }
        assertTrue(file.exists())
        assertTrue(result.failed.isNotEmpty())
        assertEquals("keep",file.readText())
    }

    @Test fun productionTransferRemoteDirectoryToLocal() = temp { root ->
        val fs = FakeRemote()
        val connection = RemoteConnection("test","test",RemoteProtocol.SFTP,"example",anonymous=true)
        val sessions = RemoteSessions({ connection }, factory = { fs })
        val item = FileItem("root","remote://test/root",true,0,1,false,true)
        val result = runBlocking {
            RemoteTransfers.transfer(listOf(item), Place.Local(root.path),true,
                Conflict.SKIP,sessions,root).last() as OpProgress.Finished
        }
        assertTrue(result.failed.isEmpty())
        assertEquals("abc",File(root,"root/a").readText())
        assertEquals(listOf("/root/a","/root"),fs.deleted)
    }
    @Test fun publicationChecksDigestAndLength() = temp {
        val bytes = ByteArray(150_017) { (it * 31).toByte() }
        val digest = ResumePolicy.sha(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
        val expected = DownloadCheckpoint(bytes.size.toLong(),bytes.size.toLong(),null,"test",digest,true)
        val out = java.io.ByteArrayOutputStream()
        PublicationIntegrity.copy(bytes.inputStream(),out,expected){}
        assertArrayEquals(bytes,out.toByteArray())
        assertTrue(PublicationIntegrity.matches(bytes.inputStream(),expected){})
        assertFalse(PublicationIntegrity.matches(bytes.copyOf(bytes.size-1).inputStream(),expected){})
        assertFalse(PublicationIntegrity.matches((bytes+byteArrayOf(1)).inputStream(),expected){})
        assertThrows(IOException::class.java) {
            PublicationIntegrity.copy(bytes.copyOf().apply { this[0]=1 }.inputStream(),java.io.ByteArrayOutputStream(),expected){}
        }
    }
}
