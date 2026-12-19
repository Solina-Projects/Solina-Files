package ir.solina.files.core.nativebridge

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ScanBatchesTest {
    @Test fun boundedParallelStreaming() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val published = mutableListOf<Int>()
        val times = mutableListOf<Long>()
        withTimeout(5000) {
            ScanBatches.run((1..513).asSequence(), { batch ->
                assertTrue(batch.size <= 16)
                val count = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, count) }
                if (count == 2) release.complete(Unit)
                release.await()
                delay(1)
                active.decrementAndGet()
                batch.associateBy { it.toString() }
            }) {
                times.add(System.nanoTime())
                published.addAll(it.values)
                true
            }
        }
        assertEquals(2, peak.get())
        assertEquals((1..513).toList(), published.sorted())
        assertTrue(times.size >= 3)
        assertTrue(times.zipWithNext().all { (a, b) -> b - a >= 140_000_000L })
    }

    @Test fun stalePaneStopsInfiniteSource() = runBlocking {
        val consumed = AtomicInteger()
        var updates = 0
        withTimeout(5000) {
            ScanBatches.run(generateSequence { consumed.incrementAndGet() }, { batch ->
                batch.associateBy { it.toString() }
            }) {
                updates++
                false
            }
        }
        assertEquals(1, updates)
        assertTrue(consumed.get() <= 16 * 26)
    }

    @Test fun emptyInputDoesNotPublish() = runBlocking {
        ScanBatches.run<Int, Int>(emptySequence(), { error("unexpected scan") }, { error("unexpected update") })
    }
}
