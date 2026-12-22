package ir.solina.files.core.download

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HttpDownloadTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var server: HttpServer
    private lateinit var downloader: HttpDownload
    private lateinit var journal: DownloadJournal
    private lateinit var url: String
    private val bytes = ByteArray(160_000) { (it * 17).toByte() }
    private val tag = "\"version-1\""

    @Before fun init() {
        journal = DownloadJournal(temp.root, UUID.randomUUID().toString()) { file, data ->
            val part = File(file.parentFile, file.name + ".tmp")
            part.writeBytes(data)
            check(part.renameTo(file))
        }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        url = "http://127.0.0.1:${server.address.port}/file"
        downloader = HttpDownload(OkHttpClient.Builder().retryOnConnectionFailure(false)
            .readTimeout(2, TimeUnit.SECONDS).build())
        server.start()
    }
    @After fun close() { server.stop(0) }

    private fun receive(address: String = url): DownloadCheckpoint =
        downloader.receive(address, journal, {}, {}, { _, _ -> })

    private fun HttpExchange.send(data: ByteArray, code: Int, etag: String? = tag, length: Long = data.size.toLong()) {
        etag?.let { responseHeaders.add("ETag", it) }
        sendResponseHeaders(code, length)
        try { responseBody.use { it.write(data) } } finally { close() }
    }

    private fun seed(count: Int, etag: String? = tag, complete: Boolean = false) {
        val prefix = bytes.copyOf(count)
        journal.part.writeBytes(prefix)
        journal.save(DownloadCheckpoint(count.toLong(), bytes.size.toLong(), etag, ResumePolicy.resource(url),
            ResumePolicy.sha(MessageDigest.getInstance("SHA-256").digest(prefix)), complete))
    }

    @Test fun connectionCutResumesExactRangeAndChecksFinalBytes() {
        val requests = AtomicInteger()
        server.createContext("/file") { exchange ->
            if (requests.getAndIncrement() == 0) {
                assertNull(exchange.requestHeaders.getFirst("Range"))
                runCatching { exchange.send(bytes.copyOf(50_000), 200, length = bytes.size.toLong()) }
            } else {
                val range = exchange.requestHeaders.getFirst("Range")
                val offset = range.removePrefix("bytes=").removeSuffix("-").toInt()
                assertEquals(tag, exchange.requestHeaders.getFirst("If-Range"))
                exchange.responseHeaders.add("Content-Range", "bytes $offset-${bytes.lastIndex}/${bytes.size}")
                exchange.send(bytes.copyOfRange(offset, bytes.size), 206)
            }
        }
        assertThrows(RetryableDownload::class.java) { receive() }
        val point = requireNotNull(journal.read())
        assertTrue(point.offset in 1L until bytes.size.toLong())
        assertEquals(point.offset, journal.part.length())
        val done = receive()
        assertTrue(done.complete)
        assertEquals(bytes.size.toLong(), done.offset)
        assertArrayEquals(bytes, journal.part.readBytes())
        assertEquals(2, requests.get())
        // A verified, finished private file may be republished without network.
        assertEquals(done, receive())
        assertEquals(2, requests.get())
    }

    @Test fun changedEntityOrIgnoredRangePreservesPrivatePrefix() {
        seed(4000)
        val before = journal.part.readBytes()
        server.createContext("/file") { x -> x.send(bytes, 200, "\"version-2\"") }
        assertThrows(RestartRequired::class.java) { receive() }
        assertArrayEquals(before, journal.part.readBytes())
        assertEquals(4000L, journal.read()?.offset)
    }

    @Test fun sameTagOnDifferentRedirectTargetCannotBeAppended() {
        seed(4000)
        server.createContext("/file") { x ->
            x.responseHeaders.add("Location", "/different")
            x.sendResponseHeaders(302, -1); x.close()
        }
        server.createContext("/different") { x ->
            x.responseHeaders.add("Content-Range", "bytes 4000-${bytes.lastIndex}/${bytes.size}")
            x.send(bytes.copyOfRange(4000, bytes.size), 206)
        }
        assertThrows(RestartRequired::class.java) { receive() }
        assertEquals(4000L, journal.part.length())
    }

    @Test fun invalidRangeLengthAndEncodingAreNeverAppended() {
        seed(4000)
        server.createContext("/file") { x ->
            x.responseHeaders.add("Content-Range", "bytes 3999-${bytes.lastIndex}/${bytes.size}")
            x.send(bytes.copyOfRange(3999, bytes.size), 206)
        }
        assertThrows(RestartRequired::class.java) { receive() }
        assertEquals(4000L, journal.part.length())
        assertThrows(RestartRequired::class.java) {
            ResumePolicy.accept(journal.read(), 206, bytes.size.toLong() - 4000,
                "bytes 4000-${bytes.lastIndex}/${bytes.size}", tag, url, "gzip")
        }
    }

    @Test fun interruptedFullLengthCanFinishOnlyWithVerified416() {
        seed(bytes.size)
        server.createContext("/file") { x ->
            x.responseHeaders.add("Content-Range", "bytes */${bytes.size}")
            x.responseHeaders.add("ETag", tag)
            x.sendResponseHeaders(416, -1); x.close()
        }
        val point = receive()
        assertTrue(point.complete)
        assertArrayEquals(bytes, journal.part.readBytes())
        assertThrows(RestartRequired::class.java) {
            ResumePolicy.accept(point.copy(complete = false), 416, 0,
                "bytes */${bytes.size}", null, url, null)
        }
    }

    @Test fun unsignedPartialIsNotResumedAndCorruptPrefixFailsClosed() {
        seed(4000, null)
        val calls = AtomicInteger()
        server.createContext("/file") { x -> calls.incrementAndGet(); x.send(bytes, 200) }
        assertThrows(RestartRequired::class.java) { receive() }
        assertEquals(0, calls.get())
        seed(4000)
        val changed = journal.part.readBytes().also { it[1] = 100.toByte() }
        journal.part.writeBytes(changed)
        assertThrows(RestartRequired::class.java) { receive() }
        assertEquals(0, calls.get())
        assertArrayEquals(changed, journal.part.readBytes())
    }

    @Test fun abruptProcessDeathTrimsOnlyUncommittedTail() {
        seed(4000)
        journal.part.appendBytes(ByteArray(230))
        server.createContext("/file") { x ->
            assertEquals("bytes=4000-", x.requestHeaders.getFirst("Range"))
            x.responseHeaders.add("Content-Range", "bytes 4000-${bytes.lastIndex}/${bytes.size}")
            x.send(bytes.copyOfRange(4000, bytes.size), 206)
        }
        assertTrue(receive().complete)
        assertArrayEquals(bytes, journal.part.readBytes())
    }

    @Test fun zeroByteAndUnknownLengthRepresentationsAreCompleted() {
        server.createContext("/file") { x -> x.sendResponseHeaders(200, -1); x.close() }
        assertEquals(0L, receive().offset)
        assertTrue(journal.read()!!.complete)
        journal.discard()
        server.removeContext("/file")
        server.createContext("/file") { x -> x.send(bytes, 200, null, 0) }
        val point = receive()
        assertEquals(bytes.size.toLong(), point.total)
        assertArrayEquals(bytes, journal.part.readBytes())
    }

    @Test fun rateLimitRespectsBoundedRetryAfter() {
        server.createContext("/file") { x ->
            x.responseHeaders.add("Retry-After", "3")
            x.sendResponseHeaders(429, -1); x.close()
        }
        assertEquals(3000L, assertThrows(RetryableDownload::class.java) { receive() }.retryAfterMs)
        assertNull(ResumePolicy.retryDelay(1, "120"))
        assertNull(ResumePolicy.retryDelay(1, "Wed, 21 Oct 2015 07:28:00 GMT"))
        assertEquals(4000L, ResumePolicy.retryDelay(2, null))
        assertNull(journal.read())
    }

    @Test fun cancellingAfterReceivingBytesLeavesUsableCheckpoint() {
        server.createContext("/file") { x ->
            val range = x.requestHeaders.getFirst("Range")
            if (range == null) x.send(bytes, 200) else {
                val offset = range.removePrefix("bytes=").removeSuffix("-").toInt()
                x.responseHeaders.add("Content-Range", "bytes $offset-${bytes.lastIndex}/${bytes.size}")
                x.send(bytes.copyOfRange(offset, bytes.size), 206)
            }
        }
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            downloader.receive(url, journal, {}, {}, { count, _ ->
                if (count > 0) throw kotlinx.coroutines.CancellationException("pause")
            })
        }
        assertTrue(journal.read()!!.offset in 1L until bytes.size.toLong())
        assertTrue(receive().complete)
        assertArrayEquals(bytes, journal.part.readBytes())
    }

    @Test fun checkpointFailureDoesNotWriteUnjournaledBytes() {
        val noStore = DownloadJournal(temp.root, UUID.randomUUID().toString()) { _, _ ->
            throw java.io.IOException("storage full")
        }
        server.createContext("/file") { x -> x.send(bytes, 200) }
        assertThrows(java.io.IOException::class.java) {
            downloader.receive(url, noStore, {}, {}, { _, _ -> })
        }
        assertFalse(noStore.part.exists())
    }
}
