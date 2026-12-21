package ir.solina.files.core.fs

import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferQueueTest {
    @get:Rule val temp = TemporaryFolder()

    private fun request(): TransferRequest {
        val src = temp.newFolder()
        val dst = temp.newFolder()
        val items = listOf("اول", "2", "3", "4").map {
            val file = src.resolve(it)
            file.writeText("a")
            FileItem.of(file)
        }
        return TransferRequest(items, src.path, dst.path, true, Conflict.OVERWRITE, true)
    }

    @Test fun journalChecksCorruptionAndReadsBothWriters() {
        val dir = temp.newFolder()
        assertTrue(NativeBridge.trySaveQueueRecord(dir.resolve("probe").path, byteArrayOf(1)) == true)
        val r = request()
        for (native in listOf(false, true)) {
            val store = QueueJournal(dir, native)
            store.save(r)
            store.checkpoint(r.id, 1)
            assertEquals(r.items.drop(1), QueueJournal(dir, !native).load { fail() }.single().items)
            dir.resolve(r.id + ".job").appendText("corrupt")
            var errors = 0
            assertTrue(store.load { errors++ }.isEmpty())
            assertEquals(1, errors)
            store.remove(r.id)
        }
    }

    @Test fun recoveryRequiresApprovalAndNeverReplaysOverwrite() = runBlocking {
        val store = QueueJournal(temp.newFolder())
        val r = request()
        store.save(r)
        store.checkpoint(r.id, 1)
        File(r.destination, "2").writeText("previous result")
        File(r.source, "3").appendText("changed")
        val queue = TransferQueue(this, store, {}, { fail() })
        val recovered = withTimeout(5000) { queue.recovery.first { it.isNotEmpty() } }.single()
        assertNull(queue.take())
        var skipped = 0
        queue.resolve(recovered, true, { skipped = it }) {}
        withTimeout(5000) { queue.waiting.first { it.isNotEmpty() } }
        val safe = requireNotNull(queue.take()).request
        assertEquals(Conflict.SKIP, safe.conflict)
        assertEquals(2, skipped)
        assertEquals(listOf("4"), safe.items.map { it.name })
        assertEquals("previous result", File(r.destination, "2").readText())
        assertTrue(safe.recovered)
    }

    @Test fun waitingRequestsAreFifoAndCanBeCancelled() = runBlocking {
        val store = QueueJournal(temp.newFolder())
        val queue = TransferQueue(this, store, {}, { fail() })
        val jobs = List(3) { request() }
        jobs.forEach { queue.add(it) {} }
        withTimeout(5000) { queue.waiting.first { it.size == 3 } }
        queue.cancel(jobs[1].id)
        assertEquals(jobs[0], queue.take()?.request)
        assertEquals(jobs[2], queue.take()?.request)
        assertNull(queue.take())
        coroutineContext.job.children.toList().joinAll()
        assertFalse(store.load { fail() }.any { it.id == jobs[1].id })
    }

    @Test fun pauseResumeAndConflictDuringRealCopy() = runBlocking {
        val r = request()
        val target = File(r.destination, "2").apply { writeText("keep") }
        val control = TransferControl()
        val positions = mutableListOf<Int>()
        val firstDone = CompletableDeferred<Unit>()
        control.beforeItem = { i ->
            positions += i
            if (i == 1) {
                control.paused.value = true
                firstDone.complete(Unit)
            }
        }
        val worker = async(control) {
            FileOperations.copy(r.items, r.destination, Conflict.SKIP).last() as OpProgress.Finished
        }
        withTimeout(5000) { firstDone.await() }
        assertTrue(File(r.destination, "اول").exists())
        assertFalse(File(r.destination, "3").exists())
        control.paused.value = false
        val done = withTimeout(5000) { worker.await() }
        assertEquals(listOf(0, 1, 2, 3), positions)
        assertEquals(3, done.okCount)
        assertEquals(listOf("2"), done.skipped)
        assertEquals("keep", target.readText())
        assertEquals("a", File(r.destination, "4").readText())
    }

    @Test fun estimatesResetAfterPause() {
        val m = TransferMeter()
        assertEquals(0L, m.sample(0, 0))
        assertEquals(1000L, m.sample(1000, 1_000_000_000))
        assertEquals(3L, m.eta(2501))
        m.reset()
        assertNull(m.eta(2000))
        assertEquals(0L, m.sample(1000, 80_000_000_000))
        assertEquals(2000L, m.sample(3000, 81_000_000_000))
    }

    @Test fun pausedWorkerRemainsCancellable() = runBlocking {
        val control = TransferControl()
        control.paused.value = true
        val entered = CompletableDeferred<Unit>()
        val worker = launch(Dispatchers.IO + control) {
            entered.complete(Unit)
            control.checkpoint(currentCoroutineContext())
            fail()
        }
        entered.await()
        withTimeout(2000) { worker.cancelAndJoin() }
        assertTrue(worker.isCancelled)
    }
}
