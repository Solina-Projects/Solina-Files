package ir.solina.files.core.download

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DownloadLimiterTest {
    @Test fun queuedTasksNeverExceedTwoActiveOperations() = runBlocking {
        val limiter = DownloadLimiter(2)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val done = AtomicInteger()
        List(12) {
            launch(Dispatchers.Default) {
                limiter.run {
                    val count = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, count) }
                    try { delay(25); done.incrementAndGet() } finally { active.decrementAndGet() }
                }
            }
        }.joinAll()
        assertEquals(2, peak.get())
        assertEquals(12, done.get())
        assertEquals(0, active.get())
    }

    @Test fun cancellingQueuedOrRunningWorkDoesNotLeakPermit() = runBlocking {
        val limiter = DownloadLimiter(1)
        val entered = CompletableDeferred<Unit>()
        val first = launch {
            limiter.run { entered.complete(Unit); awaitCancellation() }
        }
        entered.await()
        val waiting = launch { limiter.run { fail("cancelled queue entered") } }
        waiting.cancelAndJoin()
        first.cancelAndJoin()
        assertEquals("next", withTimeout(1_000) { limiter.run { "next" } })
    }
}
