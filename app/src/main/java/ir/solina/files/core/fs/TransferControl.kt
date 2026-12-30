package ir.solina.files.core.fs

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow

/** Used only by the blocking local IO worker. A paused worker wakes on resume or cancellation. */
internal class TransferControl : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TransferControl>
    val paused = MutableStateFlow(false)
    var beforeItem: ((Int) -> Unit)? = null

    fun checkpoint(context: CoroutineContext) {
        if (paused.value) {
            // Inherit cancellation, never the dispatcher of the blocked IO worker.
            runBlocking(context[Job] ?: EmptyCoroutineContext) { paused.first { !it } }
        }
        context.ensureActive()
    }
}

internal class TransferMeter {
    private var lastTime: Long? = null
    private var lastBytes = 0L
    private var rate = 0.0

    fun reset() {
        lastTime = null
        rate = 0.0
    }

    fun sample(bytes: Long, now: Long = System.nanoTime()): Long {
        val previous = lastTime
        if (previous == null || bytes < lastBytes) {
            rate = 0.0
        } else {
            val elapsed = now - previous
            if (elapsed < 250_000_000L) return rate.toLong()
            val instant = (bytes - lastBytes) * 1e9 / elapsed
            rate = if (rate == 0.0) instant else 0.7 * rate + 0.3 * instant
        }
        lastTime = now
        lastBytes = bytes
        return rate.toLong()
    }

    fun eta(remaining: Long): Long? =
        if (rate >= 1 && remaining > 0) kotlin.math.ceil(remaining / rate).toLong() else null
}
