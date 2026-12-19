package ir.solina.files.core.nativebridge

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

/** Runs a blocking JNI scan on the caller's IO dispatcher. Only failure permits fallback. */
internal class NativeScan(
    private val begin: (Long) -> Boolean,
    private val cancel: (Long) -> Unit,
    private val finish: (Long) -> Unit,
) {
    private val tokens = AtomicLong(1)

    suspend fun run(scan: (Long) -> Int): Boolean {
        currentCoroutineContext().ensureActive()
        val token = tokens.getAndIncrement()
        val registered = try {
            begin(token)
        } catch (_: UnsatisfiedLinkError) {
            false // Older native library without the scan lifecycle API.
        }
        if (!registered) return false
        val status = try {
            suspendCancellableCoroutine<Int> { continuation ->
                continuation.invokeOnCancellation { cancel(token) }
                if (continuation.isActive) {
                    continuation.resumeWith(runCatching { scan(token) })
                }
            }
        } finally {
            finish(token)
        }
        currentCoroutineContext().ensureActive()
        return when (status) {
            1 -> true
            -1 -> throw CancellationException("Native scan cancelled")
            else -> false
        }
    }
}
