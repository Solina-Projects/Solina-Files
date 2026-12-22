package ir.solina.files.core.remote

import ir.solina.files.core.nativebridge.NativeBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.security.MessageDigest

class RemoteStreamTest {
    private val payload = ByteArray(170_123) { (it * 31).toByte() }
    private fun modes() = listOf(false, true)
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    @Test fun exactAndUnknownNativeParity() {
        assertTrue("native stream JNI is missing", NativeBridge.supportsRemoteStream())
        for (native in modes()) for (expected in listOf(-1L, 0L, payload.size.toLong())) {
            val data = if (expected == 0L) byteArrayOf() else payload
            val out = ByteArrayOutputStream()
            val progress = mutableListOf<Long>()
            val receipt = RemoteStreamPump.copy(data.inputStream(), out, expected, true, native) { progress += it }
            assertArrayEquals(data, out.toByteArray())
            assertEquals(RemoteReceipt(data.size.toLong(), digest(data)), receipt)
            assertEquals(0L, progress.first())
            assertEquals(data.size.toLong(), progress.last())
            assertTrue(progress.zipWithNext().all { (a,b) -> a <= b })
        }
    }

    @Test fun missingExtraAndStalledBytesRejected() {
        for (native in modes()) {
            for (size in listOf(payload.size - 1L, payload.size + 1L, 0L)) {
                val out = ByteArrayOutputStream()
                assertThrows(IOException::class.java) {
                    RemoteStreamPump.copy(payload.inputStream(), out, size, true, native)
                }
                assertTrue(out.size().toLong() <= size)
            }
            val stalled = object : InputStream() {
                override fun read(): Int = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int = 0
            }
            assertThrows(IOException::class.java) {
                RemoteStreamPump.copy(stalled, RemoteStreamPump.discard, -1, false, native)
            }
        }
    }

    @Test fun outputFailureAndCancellationAreNotReplayed() {
        for (native in modes()) {
            var writes = 0
            val failure = IOException("write failed")
            val sink = object : OutputStream() {
                override fun write(b: Int) = error("unexpected")
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (++writes == 2) throw failure
                }
            }
            assertSame(failure, assertThrows(IOException::class.java) {
                RemoteStreamPump.copy(payload.inputStream(), sink, -1, true, native)
            })
            assertEquals(2, writes)
            val out = ByteArrayOutputStream()
            assertThrows(CancellationException::class.java) {
                RemoteStreamPump.copy(payload.inputStream(), out, -1, true, native) {
                    if (it > 0) throw CancellationException("stopped")
                }
            }
            assertEquals(RemoteStreamPump.CHUNK, out.size())
        }
    }

    @Test fun unsafeListingsRejected() {
        for (name in listOf("", ".", "..", "../file", "a/b", "a\\b", "a\r\nDELE /x", "a\u0000")) {
            assertFalse(RemotePaths.validChild(name))
            assertThrows(IOException::class.java) { RemotePaths.checkedChild("/folder", name) }
        }
        val good = RemoteEntry("فایل.txt", "/folder/فایل.txt", false, 1, 0)
        assertEquals(listOf(good), RemotePaths.checkedListing("/folder", listOf(good)))
        assertThrows(IOException::class.java) { RemotePaths.checkedListing("/folder", listOf(good, good)) }
        assertThrows(IOException::class.java) { RemotePaths.checkedListing("/folder", listOf(good.copy(path = "/other/file"))) }
        assertThrows(IOException::class.java) { RemotePaths.commandPath("/file\r\nDELE /other") }
    }

    @Test fun sessionsOnlyReplayReadOnlyBlocks() = runBlocking {
        var opened = 0
        var closed = 0
        val sessions = RemoteSessions({ RemoteConnection(it, "fixture", RemoteProtocol.FTP, "localhost", anonymous = true) },
            factory = { opened++; object : RemoteFileSystem {
                override fun connect() = Unit
                override fun close() { closed++ }
                override fun list(path: String) = emptyList<RemoteEntry>()
                override fun stat(path: String): RemoteEntry? = null
                override fun openInput(path: String) = ByteArrayInputStream(byteArrayOf())
                override fun download(path: String, into: OutputStream, onBytes: (Long) -> Unit) = Unit
                override fun upload(from: InputStream, path: String, onBytes: (Long) -> Unit) = Unit
                override fun mkdir(path: String) = Unit
                override fun delete(path: String, recursive: Boolean) = Unit
                override fun rename(from: String, to: String) = Unit
            } })
        var writes = 0
        try {
            sessions.use("fixture") { writes++; throw SocketException("dropped") }
            fail("expected socket exception")
        } catch (_: SocketException) {}
        assertEquals(1, writes)
        assertEquals(1, opened)
        assertEquals(1, closed)
        var reads = 0
        assertEquals("ok", sessions.read("fixture") {
            if (++reads == 1) throw SocketException("dropped")
            "ok"
        })
        assertEquals(2, reads)
        assertEquals(3, opened)
        sessions.closeAll()
        assertEquals(3, closed)
    }
}
