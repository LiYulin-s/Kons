@file:JvmName("MainUIDispatcher_awtKt")
@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package org.jetbrains.skiko

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import java.util.PriorityQueue
import kotlin.coroutines.CoroutineContext
import uk.yurin.wlroots.WlrootsBackend
import kotlin.coroutines.resume

/** Offscreen test event loop; native integration tests retain their real dispatcher. */
val MainUIDispatcher: CoroutineDispatcher
    get() = try {
        WlrootsBackend.currentDispatcher
    } catch (_: IllegalStateException) {
        SceneDispatcher
    }

object SceneDispatcher : CoroutineDispatcher(), Delay {
    private data class Scheduled(val time: Long, val block: Runnable, var cancelled: Boolean = false)
    private val tasks = PriorityQueue<Scheduled>(compareBy { it.time })
    private var now = 0L
    override fun isDispatchNeeded(context: CoroutineContext) = false
    override fun dispatch(context: CoroutineContext, block: Runnable) { block.run() }
    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val handle = invokeOnTimeout(timeMillis, Runnable { continuation.resume(Unit) }, continuation.context)
        continuation.invokeOnCancellation { handle.dispose() }
    }
    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val task = Scheduled(now + timeMillis, block)
        tasks.add(task)
        return DisposableHandle { task.cancelled = true }
    }
    fun advanceTo(timeMillis: Long) {
        require(timeMillis >= now)
        while (tasks.peek()?.time?.let { it <= timeMillis } == true) {
            val task = tasks.remove()
            now = task.time
            if (!task.cancelled) task.block.run()
        }
        now = timeMillis
    }
    fun reset() { tasks.clear(); now = 0 }
}
