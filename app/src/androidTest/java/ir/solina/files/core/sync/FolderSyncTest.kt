package ir.solina.files.core.sync

import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.remote.RemoteEntry
import ir.solina.files.core.remote.RemoteFileSystem
import ir.solina.files.core.remote.RemotePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class FolderSyncTest {
    @get:Rule val temp = TemporaryFolder()

    private class Server : RemoteFileSystem {
        val records = linkedMapOf("/" to RemoteEntry("/", "/", true, 0, 0))
        val bodies = linkedMapOf<String, ByteArray>()
        var writes = 0
        var failList: String? = null
        var wrongListing: List<RemoteEntry>? = null
        var truncate = false
        var afterRead: (() -> Unit)? = null
        var cancel = false

        fun dir(path: String) {
            records[path] = RemoteEntry(RemotePaths.name(path), path, true, 0, 0)
        }
        fun file(path: String, data: String, time: Long = 1_000L) {
            val bytes = data.toByteArray()
            records[path] = RemoteEntry(RemotePaths.name(path), path, false, bytes.size.toLong(), time)
            bodies[path] = bytes
        }
        override fun connect() {}
        override fun close() {}
        override fun list(path: String): List<RemoteEntry> {
            if (path == failList) throw IOException("offline")
            if (wrongListing != null) return wrongListing!!
            return records.values.filter { it.path != path && RemotePaths.parent(it.path) == path }
        }
        override fun stat(path: String): RemoteEntry? = records[path]
        override fun openInput(path: String): InputStream = ByteArrayInputStream(bodies.getValue(path))
        override fun download(path: String, into: OutputStream, onBytes: (Long) -> Unit) {
            if (cancel) throw CancellationException("cancelled")
            val input = bodies.getValue(path)
            val bytes = if (truncate) input.copyOf((input.size - 1).coerceAtLeast(0)) else input
            into.write(bytes)
            afterRead?.invoke()
            onBytes(bytes.size.toLong())
        }
        override fun upload(from: InputStream, path: String, onBytes: (Long) -> Unit) {
            writes++
            file(path, from.readBytes().toString(Charsets.UTF_8))
        }
        override fun mkdir(path: String) { writes++; dir(path) }
        override fun delete(path: String, recursive: Boolean) { writes++; bodies.remove(path); records.remove(path) }
        override fun rename(from: String, to: String) = error("not used")
    }

    private fun local(path: String, text: String, time: Long = 1_000L): File =
        temp.root.resolve(path).apply { parentFile?.mkdirs(); writeText(text); setLastModified(time) }
    private suspend fun plan(server: Server, direction: SyncDirection = SyncDirection.TWO_WAY, mirror: Boolean = false) =
        FolderSyncEngine.plan(temp.root, server, "/", direction, mirror)
    private fun SyncPlan.action(path: String) = items.single { it.relativePath == path }.action

    @Test fun contentNotClocksAndNoWrites() = runBlocking {
        local("فارسی.txt", "a")
        local("same", "ok", 50_000L)
        local("local-only", "local")
        temp.newFolder("empty")
        val server = Server().apply {
            file("/فارسی.txt", "b")
            file("/same", "ok")
            file("/remote-only", "remote")
            dir("/remote-empty")
        }
        val preview = plan(server)
        assertEquals(SyncAction.CONFLICT, preview.action("فارسی.txt"))
        assertTrue(preview.items.single { it.relativePath == "فارسی.txt" }.canResolve)
        assertEquals(SyncAction.UPLOAD, preview.action("local-only"))
        assertEquals(SyncAction.DOWNLOAD, preview.action("remote-only"))
        assertEquals(SyncAction.CREATE_REMOTE_DIR, preview.action("empty"))
        assertEquals(SyncAction.CREATE_LOCAL_DIR, preview.action("remote-empty"))
        assertEquals(1, preview.matched)
        assertEquals(0, server.writes)
        assertEquals("a", temp.root.resolve("فارسی.txt").readText())
        assertFalse(temp.root.resolve("remote-only").exists())
    }

    @Test fun mirroringIsOptInAndNeverDeletesDirectories() = runBlocking {
        local("local", "l")
        val server = Server().apply { file("/remote", "r"); dir("/extra-dir") }
        val upload = plan(server, SyncDirection.UPLOAD)
        assertEquals(SyncAction.KEEP_EXTRA, upload.action("remote"))
        val mirror = plan(server, SyncDirection.UPLOAD, true)
        assertEquals(SyncAction.DELETE_REMOTE, mirror.action("remote"))
        assertEquals(SyncAction.KEEP_EXTRA, mirror.action("extra-dir"))
        val download = plan(server, SyncDirection.DOWNLOAD, true)
        assertEquals(SyncAction.DELETE_LOCAL, download.action("local"))
        assertEquals(0, server.writes)
    }

    @Test fun unreadableMissingAndInvalidListingsAbort() = runBlocking {
        local("target", "preserve")
        val server = Server().apply { dir("/folder"); failList = "/folder" }
        assertThrows(IOException::class.java) { runBlocking { plan(server, SyncDirection.DOWNLOAD, true) } }
        server.failList = null
        server.wrongListing = listOf(RemoteEntry("../escape", "/escape", false, 0, 0))
        assertThrows(IOException::class.java) { runBlocking { plan(server) } }
        server.wrongListing = listOf(RemoteEntry("duplicate", "/duplicate", false, 0, 0), RemoteEntry("duplicate", "/duplicate", false, 0, 0))
        assertThrows(IOException::class.java) { runBlocking { plan(server) } }
        assertThrows(IOException::class.java) { runBlocking { FolderSyncEngine.plan(temp.root, server, "/../x", SyncDirection.UPLOAD) } }
        assertThrows(IOException::class.java) { runBlocking { FolderSyncEngine.plan(temp.root.resolve("missing"), server, "/", SyncDirection.UPLOAD) } }
        assertEquals("preserve", temp.root.resolve("target").readText())
        assertEquals(0, server.writes)
    }

    @Test fun linksTypeAndCaseCollisionsBlockSubtrees() = runBlocking {
        local("node/child", "local")
        local("Mixed", "one")
        val outside = temp.newFolder("outside")
        outside.resolve("data").writeText("protected")
        val link = temp.root.resolve("link")
        ir.solina.files.core.fs.LocalFileAccess.createSymlink(link, outside.path)
        val server = Server().apply {
            file("/node", "remote")
            file("/mixed", "two")
            records["/remote-link"] = RemoteEntry("remote-link", "/remote-link", true, 0, 0, isSymlink = true)
        }
        val plan = plan(server, SyncDirection.UPLOAD, true)
        for (path in listOf("link", "node", "node/child", "Mixed", "mixed", "remote-link"))
            assertEquals(path, SyncAction.BLOCKED, plan.action(path))
        assertTrue(plan.items.none { it.relativePath.startsWith("link/") })
        assertEquals(0, server.writes)
    }

    @Test fun partialReadsAndChangedOrCancelledInventoryAreNotPlans() = runBlocking {
        val server = Server().apply { file("/file", "abc"); truncate = true }
        assertThrows(IOException::class.java) { runBlocking { plan(server) } }
        server.truncate = false
        server.afterRead = { server.file("/file", "xyz", 2000L) }
        assertThrows(IOException::class.java) { runBlocking { plan(server) } }
        server.afterRead = null
        server.cancel = true
        assertThrows(CancellationException::class.java) { runBlocking { plan(server) } }
        assertEquals(0, server.writes)
    }

    @Test fun staleApprovalCannotWriteEvenWhenSizeAndTimeMatch() = runBlocking {
        local("file", "aaa")
        val server = Server().apply { file("/file", "bbb") }
        val old = plan(server)
        server.file("/file", "ccc")
        assertThrows(IOException::class.java) {
            runBlocking { FolderSyncEngine.apply(server, old, mapOf("file" to SyncAction.UPLOAD)) }
        }
        assertEquals(0, server.writes)
        assertEquals("aaa", temp.root.resolve("file").readText())
    }

    @Test fun explicitConflictResolutionAndNestedFolders() = runBlocking {
        local("file", "aaa")
        val server = Server().apply { file("/file", "bbb"); dir("/new"); file("/new/sub", "new") }
        val preview = plan(server)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { FolderSyncEngine.apply(server, preview, emptyMap()) } }
        assertEquals(0, server.writes)
        val result = FolderSyncEngine.apply(server, preview, mapOf("file" to SyncAction.DOWNLOAD))
        assertEquals(2, result.copied)
        assertEquals(1, result.directories)
        assertEquals(emptyList<String>(), result.failed)
        assertEquals("bbb", temp.root.resolve("file").readText())
        assertEquals("new", temp.root.resolve("new/sub").readText())
        assertEquals(0, server.writes)
    }

    @Test fun nativeAndFallbackPlannerAgreeIncludingHistory() {
        assertTrue(NativeBridge.available)
        val a = SyncEntry(SyncKind.FILE, 1, 1000, "sha-a")
        val b = a.copy(sha256 = "sha-b")
        val dir = SyncEntry(SyncKind.DIRECTORY, 0, 0)
        val special = SyncEntry(SyncKind.UNSAFE, 0, 0)
        val local = linkedMapOf("new" to a, "same" to a, "edited" to b, "conflict" to a, "conflict-dir" to dir,
            "conflict-dir/file" to a, "removed" to a, "link" to special, "Alias" to a)
        val remote = linkedMapOf("remote" to b, "same" to a.copy(modified = 0), "edited" to a,
            "conflict" to b, "conflict-dir" to b, "alias" to a)
        val history = mapOf("edited" to a, "removed" to a)
        for (d in SyncDirection.entries) for (mirror in listOf(false, true)) {
            val native = SyncPlanner.calculate(local, remote, d, mirror, history, true)
            val fallback = SyncPlanner.calculate(local, remote, d, mirror, history, false)
            assertEquals(fallback, native)
        }
        val actual = NativeBridge.tryPlanSync(intArrayOf(5, 1, 4), 2, false)
        assertArrayEquals(byteArrayOf(7, 1, 2), actual)
        val rows = SyncPlanner.calculate(local, remote, SyncDirection.TWO_WAY, false, history)
        assertEquals(SyncAction.UPLOAD, rows.single { it.relativePath == "edited" }.action)
        assertEquals(SyncAction.CONFLICT, rows.single { it.relativePath == "removed" }.action)
    }
}
