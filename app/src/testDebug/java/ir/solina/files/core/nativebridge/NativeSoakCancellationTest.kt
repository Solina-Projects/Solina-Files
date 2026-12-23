package ir.solina.files.core.nativebridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeSoakCancellationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun stoppingDuringCopyClearsOnlyTestFiles(): Unit = runBlocking {
        assumeTrue("Requires native host JNI", NativeBridge.available)
        assumeTrue("Requires disposable test space", temp.root.usableSpace > 800L * 1024 * 1024)
        val unrelated = temp.newFile("must-remain").apply { writeText("unchanged") }
        var reachedCopy = false
        var passed = false
        val job = async(Dispatchers.IO) {
            val context = currentCoroutineContext()
            NativeSoak.run(temp.root, NativeSoak.Profile(100, 1, 1, 4, 1), false, { null }) { line ->
                if (line.startsWith("copy_large_progress")) {
                    reachedCopy = true
                    context.cancel()
                }
                if (line.startsWith("PASS")) passed = true
            }
        }
        try {
            job.await()
            fail("Stop was swallowed")
        } catch (_: CancellationException) {}
        assertTrue(reachedCopy)
        assertFalse(passed)
        assertEquals(listOf("must-remain"), temp.root.list()!!.toList())
        assertEquals("unchanged", unrelated.readText())
    }
}
