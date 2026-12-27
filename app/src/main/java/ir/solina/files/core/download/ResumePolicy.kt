package ir.solina.files.core.download

import java.io.IOException
import java.security.MessageDigest

internal class RestartRequired : IOException()
internal class RetryableDownload(val retryAfterMs: Long = 0, cause: Throwable? = null) : IOException(cause)
internal class DownloadHttpError(val code: Int) : IOException()
internal class UnverifiableResponse : IOException()

internal object ResumePolicy {
    private val range = Regex("""bytes (\d+)-(\d+)/(\d+)""")
    private val unsatisfied = Regex("""bytes \*/(\d+)""")
    // RFC strong, quoted entity tags only; weak tags and malformed/control bytes
    // are not usable in If-Range. Never infer identity from Last-Modified alone.
    fun validator(value: String?): String? = value?.takeIf {
        it.length in 2..4096 && it.first() == '"' && it.last() == '"' &&
            it.substring(1, it.lastIndex).all { c -> c == '\u0021' || c in '\u0023'..'\u007e' }
    }

    fun resource(url: String): String = sha(MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8)))
    fun sha(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    fun total(offset: Long, length: Long, contentRange: String?, expected: String?, actual: String?): Long {
        val fields = range.matchEntire(contentRange.orEmpty())?.groupValues
        val start = fields?.get(1)?.toLongOrNull()
        val end = fields?.get(2)?.toLongOrNull()
        val size = fields?.get(3)?.toLongOrNull()
        if (offset <= 0 || start != offset || size == null || size <= offset || end != size - 1 ||
            (length >= 0 && length != size - offset) || validator(expected) == null || expected != actual
        ) throw RestartRequired()
        return size
    }

    data class Accepted(val total: Long, val tag: String?, val resource: String, val alreadyComplete: Boolean = false)

    fun accept(
        before: DownloadCheckpoint?, code: Int, length: Long, contentRange: String?,
        etag: String?, effectiveUrl: String, encoding: String?,
    ): Accepted {
        NativeDownload.accept(before, code, length, contentRange, etag, effectiveUrl, encoding)?.let { return it }
        return acceptJvm(before, code, length, contentRange, etag, effectiveUrl, encoding)
    }

    internal fun acceptJvm(
        before: DownloadCheckpoint?, code: Int, length: Long, contentRange: String?,
        etag: String?, effectiveUrl: String, encoding: String?,
    ): Accepted {
        val offset = before?.offset ?: 0L
        val resource = resource(effectiveUrl)
        val tag = validator(etag)
        if (!encoding.isNullOrBlank() && !encoding.equals("identity", true)) throw RestartRequired()
        if (offset > 0) {
            if (tag == null || tag != before?.etag || resource != before.resource) throw RestartRequired()
            // 416 is success only when the exact, strongly identified resource
            // has the recorded final length and every byte is already verified.
            if (code == 416) {
                val size = unsatisfied.matchEntire(contentRange.orEmpty())?.groupValues?.get(1)?.toLongOrNull()
                if (size != offset || (before.total >= 0 && before.total != size)) throw RestartRequired()
                return Accepted(offset, tag, resource, true)
            }
            if (code != 206) throw RestartRequired()
            val size = total(offset, length, contentRange, before.etag, tag)
            if (before.total >= 0 && size != before.total) throw RestartRequired()
            return Accepted(size, tag, resource)
        }
        // An unsolicited 206, including bytes 0-n, is not a full download.
        if (code != 200 || contentRange != null || length < -1) throw RestartRequired()
        return Accepted(length, tag, resource)
    }

    fun retryDelay(attempt: Int, retryAfter: String?): Long? {
        // Do not disregard an explicit server wait longer than our retry window.
        val requested = retryAfter?.trim()?.toLongOrNull()
        if (retryAfter != null && (requested == null || requested !in 0L..30L)) return null
        return maxOf(1_000L shl attempt.coerceIn(0, 3), (requested ?: 0L) * 1000)
    }
}
