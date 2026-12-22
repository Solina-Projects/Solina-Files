package ir.solina.files.core.download

import okhttp3.Call
import okhttp3.Request
import okhttp3.Protocol
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import javax.net.ssl.SSLException

/** HTTP representation and private-part contract, independent of Android UI/publication. */
internal class HttpDownload(private val client: Call.Factory) {
    fun receive(
        url: String,
        journal: DownloadJournal,
        registerCall: (Call) -> Unit,
        active: () -> Unit,
        progress: (Long, Long) -> Unit,
    ): DownloadCheckpoint {
        active()
        val prior = journal.read()
        val digest = journal.verifiedDigest(prior, active)
        if (prior?.complete == true) return prior
        val offset = prior?.offset ?: 0
        if (offset > 0 && prior?.etag == null) throw RestartRequired()
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
        if (offset > 0) request.header("Range", "bytes=$offset-").header("If-Range", requireNotNull(prior?.etag))
        val call = client.newCall(request.build())
        registerCall(call)
        val response = network { call.execute() }
        response.use {
            active()
            val code = response.code
            if (code in listOf(408, 429, 500, 502, 503, 504)) {
                val wait = ResumePolicy.retryDelay(0, response.header("Retry-After"))
                if (wait != null) throw RetryableDownload(wait)
                throw DownloadHttpError(code)
            }
            if (code !in listOf(200, 206, 416)) throw DownloadHttpError(code)
            // OkHttp leaves encoding as identity when we explicitly request it.
            val body = response.body
            if (listOf("ETag", "Content-Range", "Content-Encoding", "Content-Length").any { response.headers.values(it).size > 1 })
                throw UnverifiableResponse()
            // EOF alone cannot distinguish a real end from a dropped connection
            // in a close-delimited HTTP/1.x response. Require a framed end.
            if (code == 200 && body.contentLength() < 0 &&
                response.protocol in listOf(Protocol.HTTP_1_0, Protocol.HTTP_1_1) &&
                !response.header("Transfer-Encoding").equals("chunked", ignoreCase = true))
                throw UnverifiableResponse()
            val accepted = ResumePolicy.accept(prior, code, body.contentLength(), response.header("Content-Range"),
                response.header("ETag"), response.request.url.toString(), response.header("Content-Encoding"))
            var written = offset
            var committed = offset
            var checkpoint = DownloadCheckpoint(offset, accepted.total, accepted.tag, accepted.resource,
                journal.snapshot(digest, offset, active))
            // Establish the validator before writing the first byte.
            journal.save(checkpoint)
            progress(written, accepted.total)
            journal.open(offset).use { output ->
                fun commit(complete: Boolean = false) {
                    output.fd.sync()
                    val sha = journal.snapshot(digest, written)
                    checkpoint = checkpoint.copy(offset = written, sha256 = sha, complete = complete,
                        total = if (complete) written else accepted.total)
                    journal.save(checkpoint)
                    committed = written
                }
                if (!accepted.alreadyComplete) {
                    val input = body.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    var reported = 0L
                    var lastCommit = System.nanoTime()
                    try {
                        while (true) {
                            active()
                            val n = network { input.read(buffer) }
                            if (n < 0) break
                            if (n == 0) continue
                            active()
                            if (written > Long.MAX_VALUE - n ||
                                (accepted.total >= 0 && n.toLong() > accepted.total - written)) throw RestartRequired()
                            output.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            written += n
                            val now = System.nanoTime()
                            if (written - committed >= 8L * 1024 * 1024 || now - lastCommit >= 2_000_000_000L) {
                                commit()
                                lastCommit = now
                            }
                            if (now - reported >= 200_000_000L) { progress(written, accepted.total); reported = now }
                        }
                    } catch (e: Exception) {
                        // Only persist fully written chunks. A disk write may
                        // have left a tail; the next verified open trims it.
                        if (written > committed && output.length() == written) commit()
                        throw e
                    }
                    if (accepted.total >= 0 && written != accepted.total) {
                        commit()
                        throw RetryableDownload()
                    }
                }
                commit(complete = true)
                active()
                progress(written, written)
            }
            return checkpoint
        }
    }

    private inline fun <T> network(block: () -> T): T = try { block() }
    catch (e: SSLException) { throw e }
    catch (e: IOException) { throw RetryableDownload(cause = e) }
}

/** Fair, cancellable limit shared by downloads including final publication. */
internal class DownloadLimiter(maxActive: Int = 2) {
    private val slots = Semaphore(maxActive)
    suspend fun <T> run(block: suspend () -> T): T = slots.withPermit { block() }
}
