package ir.solina.files.core.nativebridge

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal object ScanBatches {
    const val SIZE = 16
    private const val WORKERS = 2
    private const val QUEUED = 16
    private const val INTERVAL_MS = 150L
    private val slots = Semaphore(WORKERS)

    /** Share IO slots across panes. Backpressure bounds both queues even for a slow UI. */
    suspend fun <T, V> run(
        items: Sequence<T>,
        scan: suspend (List<T>) -> Map<String, V>,
        publish: (Map<String, V>) -> Boolean,
    ) = coroutineScope {
        val results = channelFlow<Map<String, V>> {
            val input = Channel<List<T>>(WORKERS)
            launch(Dispatchers.Default) {
                try {
                    for (batch in items.chunked(SIZE)) input.send(batch)
                } finally {
                    input.close()
                }
            }
            repeat(WORKERS) {
                launch(Dispatchers.IO) {
                    for (batch in input) {
                        val values = slots.withPermit {
                            ensureActive()
                            scan(batch)
                        }
                        if (values.isNotEmpty()) send(values)
                    }
                }
            }
        }.buffer(QUEUED).produceIn(this)

        var last: Long? = null
        for (first in results) {
            last?.let {
                val elapsed = (System.nanoTime() - it) / 1_000_000L
                if (elapsed < INTERVAL_MS) delay(INTERVAL_MS - elapsed)
            }
            val ready = LinkedHashMap(first)
            if (last != null) {
                for (i in 1 until QUEUED) ready.putAll(results.tryReceive().getOrNull() ?: break)
            }
            ensureActive()
            if (!publish(ready)) {
                results.cancel()
                break
            }
            last = System.nanoTime()
        }
    }
}
