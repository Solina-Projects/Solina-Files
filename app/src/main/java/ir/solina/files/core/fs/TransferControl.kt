package ir.solina.files.core.fs

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow

/** Used only by the blocking local IO worker. A cancelled job leaves the wait within 80 ms. */
internal class TransferControl : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TransferControl>
    val paused = MutableStateFlow(false)

    fun checkpoint(context: CoroutineContext) {
        while (paused.value) {
            context.ensureActive()
            Thread.sleep(80)
        }
        context.ensureActive()
    }
}
