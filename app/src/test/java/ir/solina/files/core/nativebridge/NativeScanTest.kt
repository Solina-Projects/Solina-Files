package ir.solina.files.core.nativebridge

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NativeScanTest {
    @Test fun distinguishesSuccessFailureAndCancellation() = runBlocking {
        val finished = mutableListOf<Long>()
        val scans = NativeScan({ true }, { fail() }, { finished.add(it) })
        assertTrue(scans.run { 1 })
        assertFalse(scans.run { 0 })
        try {
            scans.run { -1 }
            fail("Cancellation must not trigger fallback")
        } catch (_: CancellationException) {
            // Expected.
        }
        assertEquals(listOf(1L, 2L, 3L), finished)
    }

    @Test fun unavailableLibrarySkipsScan() = runBlocking {
        val scans = NativeScan({ throw UnsatisfiedLinkError() }, { fail() }, { fail() })
        assertFalse(scans.run { error("Unexpected JNI call") })
    }

    @Test fun exceptionReleasesToken() = runBlocking {
        var finished = false
        val scans = NativeScan({ true }, { fail() }, { finished = true })
        try {
            scans.run { error("Scan failed") }
            fail()
        } catch (_: IllegalStateException) {
            assertTrue(finished)
        }
    }

    @Test fun cancellingBlockedScanDoesNotRetry() = runBlocking {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        var finished = 0L
        var retried = false
        val scans = NativeScan({ true }, { cancelled.countDown() }, { finished = it })
        val job = launch(Dispatchers.IO) {
            val ok = scans.run {
                started.countDown()
                check(cancelled.await(5, TimeUnit.SECONDS))
                0
            }
            if (!ok) retried = true
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertFalse(retried)
        assertEquals(1L, finished)
    }
}
