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

class PhysicalStatsFixtureTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun physicalFilesMatchNativeAndCleanUp(): Unit = runBlocking {
        assumeTrue(NativeBridge.available)
        assumeTrue(temp.root.usableSpace > 1100L * PhysicalStatsFixture.MIB)
        val unrelated = temp.newFile("must-remain").apply { writeText("unchanged") }
        val lines = mutableListOf<String>()
        PhysicalStatsFixture.run(temp.root, 3, 2, { it.length() }, lines::add)
        assertTrue(lines.any { it.startsWith("physical_stats bytes=3145728 files=2 ") && it.contains("equal=true") })
        assertTrue(lines.last().contains("cleanup=true"))
        assertEquals(listOf("must-remain"), temp.root.list()!!.toList())
        assertEquals("unchanged", unrelated.readText())
    }

    @Test fun stoppingPhysicalFixturePreservesOtherFiles(): Unit = runBlocking {
        assumeTrue(NativeBridge.available)
        assumeTrue(temp.root.usableSpace > 1100L * PhysicalStatsFixture.MIB)
        val unrelated = temp.newFile("must-remain").apply { writeText("unchanged") }
        var reached = false
        val job = async(Dispatchers.IO) {
            val context = currentCoroutineContext()
            PhysicalStatsFixture.run(temp.root, 3, 2, { it.length() }) { line ->
                if (line.startsWith("physical_stats_prepare")) {
                    reached = true
                    context.cancel()
                }
            }
        }
        try {
            job.await()
            fail("Cancellation ignored")
        } catch (_: CancellationException) {}
        assertTrue(reached)
        assertEquals(listOf("must-remain"), temp.root.list()!!.toList())
        assertEquals("unchanged", unrelated.readText())
    }
}
