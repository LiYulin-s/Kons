package uk.yurin.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Comparator
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative
import uk.yurin.wlroots.ffm.generated.wl_event_loop_fd_func_t
import uk.yurin.wlroots.ffm.generated.wl_event_loop_timer_func_t

/**
 * Single-owner dispatcher for the compositor thread.
 *
 * All loop-native work (eventfd callbacks, timer arming and delayed task
 * execution) happens on the thread that created the dispatcher and that later
 * runs the Wayland event loop. [post] and [defer] are safe to call from any
 * thread and only enqueue Kotlin work.
 *
 * The dispatcher owns one nonblocking `eventfd` and one `wl_event_source`
 * timer. There is no polling thread and no timer thread: pending work wakes
 * the Wayland loop through the eventfd, and coroutine delays are rounded up to
 * the single wlroots event-loop timer. No AWT/Swing dispatcher is involved.
 *
 * [close] must be called on the owner thread, after native callback dispatch
 * has returned (usually immediately after `WlrootsBackend.run`). The eventfd
 * and upcall arenas stay valid until then.
 */
@OptIn(InternalCoroutinesApi::class)
public class CompositorDispatcher(
    private val eventLoop: MemorySegment,
    private val onFailure: (Throwable) -> Unit,
) : CoroutineDispatcher(), Delay, AutoCloseable {

    private val ownerThread: Thread = Thread.currentThread()
    private val stateLock = Any()
    private val timerLock = Any()

    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var nativeClosed: Boolean = false

    private val queue = ConcurrentLinkedQueue<Runnable>()
    private val lateDeferred = ConcurrentLinkedQueue<Runnable>()
    private val timerQueue = PriorityQueue<TimerTask>(TIMER_ORDER)
    private var timerSequence: Long = 0L

    private val arena = Arena.ofShared()
    private val readBuffer = arena.allocate(ValueLayout.JAVA_LONG)
    private val writeBuffer = arena.allocate(ValueLayout.JAVA_LONG)
    private var eventFd: Int = -1
    private var fdSource: MemorySegment? = null
    private var timerSource: MemorySegment? = null

    init {
        var openedFd = -1
        try {
            openedFd = WlrootsNative.eventfd(0, EVENTFD_CLOEXEC or EVENTFD_NONBLOCK)
            check(openedFd >= 0) {
                "eventfd(EFD_CLOEXEC|EFD_NONBLOCK) failed for the compositor dispatcher"
            }
            writeBuffer.set(ValueLayout.JAVA_LONG, 0L, 1L)

            val fdFunction = object : wl_event_loop_fd_func_t.Function {
                override fun apply(fd: Int, mask: Int, data: MemorySegment): Int =
                    handleFdEvent(fd, mask)
            }
            val timerFunction = object : wl_event_loop_timer_func_t.Function {
                override fun apply(data: MemorySegment): Int = handleTimerEvent()
            }

            val fdStub = wl_event_loop_fd_func_t.allocate(fdFunction, arena)
            val timerStub = wl_event_loop_timer_func_t.allocate(timerFunction, arena)

            val addedFd = WlrootsNative.wl_event_loop_add_fd(
                eventLoop,
                openedFd,
                WlrootsNative.WL_EVENT_READABLE(),
                fdStub,
                MemorySegment.NULL,
            )
            check(!addedFd.isNullAddress()) {
                "wl_event_loop_add_fd() failed for the compositor dispatcher eventfd"
            }
            fdSource = addedFd

            val addedTimer = WlrootsNative.wl_event_loop_add_timer(
                eventLoop,
                timerStub,
                MemorySegment.NULL,
            )
            check(!addedTimer.isNullAddress()) {
                "wl_event_loop_add_timer() failed for the compositor dispatcher"
            }
            timerSource = addedTimer
            eventFd = openedFd
        } catch (error: Throwable) {
            fdSource?.let { WlrootsNative.wl_event_source_remove(it) }
            if (openedFd >= 0) WlrootsNative.close(openedFd)
            fdSource = null
            timerSource = null
            eventFd = -1
            arena.close()
            throw error
        }
    }

    /** Throws unless the current thread owns this dispatcher. */
    fun assertThread() {
        val current = Thread.currentThread()
        check(current === ownerThread) {
            "CompositorDispatcher is owned by ${ownerThread.name}, called from ${current.name}"
        }
    }

    /** True when the current thread is the single compositor owner thread. */
    internal fun isDispatchThread(): Boolean = Thread.currentThread() === ownerThread

    /**
     * Queues [task] for execution on the compositor thread.
     * Rejects work after close instead of leaving a coroutine suspended forever.
     */
    fun post(task: Runnable) {
        synchronized(stateLock) {
            if (closed || nativeClosed) {
                throw RejectedExecutionException("CompositorDispatcher is closed")
            }
            queue.add(task)
            signalWake()
        }
    }

    /**
     * Queues [task] without ever running it synchronously. This is the safe
     * form for cleanup that must happen after a native callback has returned.
     * Before close the task runs through the event loop. After close it is
     * retained in a late-cleanup queue and released by
     * [drainDeferredAfterClose], never inline inside a native callback.
     */
    fun defer(task: Runnable) {
        synchronized(stateLock) {
            if (closed || nativeClosed) {
                lateDeferred.add(task)
            } else {
                queue.add(task)
                signalWake()
            }
        }
    }

    /**
     * Runs all currently queued tasks on the owner thread. Tasks queued while
     * draining are also executed, preserving ordering.
     */
    fun drain() {
        assertThread()
        drainQueue()
    }

    /** Wakes the Wayland event loop without scheduling Kotlin work. */
    fun wake() {
        synchronized(stateLock) {
            if (!closed && !nativeClosed) signalWake()
        }
    }

    /**
     * Runs cleanup queued through [defer] after [close] has removed the event
     * sources. The owner thread must call this once native destruction has
     * finished so listener arenas queued by late destroy callbacks are freed
     * outside any native upcall.
     */
    fun drainDeferredAfterClose() {
        assertThread()
        while (true) {
            val task = lateDeferred.poll() ?: return
            runTask(task)
        }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        post(block)
    }

    override fun scheduleResumeAfterDelay(
        timeMillis: Long,
        continuation: CancellableContinuation<Unit>,
    ) {
        val scheduled = scheduleTimerTask(
            timeMillis,
            Runnable { continuation.resume(Unit) },
        )
        if (scheduled == null) {
            continuation.cancel(CancellationException("CompositorDispatcher is closed"))
        } else {
            continuation.invokeOnCancellation {
                synchronized(timerLock) {
                    timerQueue.remove(scheduled)
                }
                wake()
            }
        }
    }

    override fun invokeOnTimeout(
        timeMillis: Long,
        block: Runnable,
        context: CoroutineContext,
    ): DisposableHandle {
        val scheduled = scheduleTimerTask(timeMillis, block)
        return DisposableHandle {
            if (scheduled != null) {
                synchronized(timerLock) {
                    timerQueue.remove(scheduled)
                }
                wake()
            }
        }
    }

    override fun close() {
        if (closed) return
        assertThread()
        synchronized(stateLock) {
            if (closed) return
            closed = true
        }

        // First release Kotlin work, including SignalListener arenas queued by
        // destroy callbacks. Native sources are still registered at this point.
        drainQueue()

        synchronized(timerLock) {
            timerQueue.clear()
        }

        if (nativeClosed) return
        nativeClosed = true

        fdSource?.let { WlrootsNative.wl_event_source_remove(it) }
        fdSource = null
        timerSource?.let { WlrootsNative.wl_event_source_remove(it) }
        timerSource = null

        if (eventFd >= 0) {
            WlrootsNative.close(eventFd)
            eventFd = -1
        }
        drainDeferredAfterClose()
        arena.close()
    }

    override fun toString(): String =
        "CompositorDispatcher(owner=${ownerThread.name}, closed=$closed)"

    private fun signalWake() {
        if (eventFd < 0) return
        // The eventfd is nonblocking; a full counter only means work is already
        // pending and the loop will observe it.
        WlrootsNative.write(eventFd, writeBuffer, VALUE_BYTES)
    }

    private fun drainEventFd() {
        if (eventFd < 0) return
        // One read resets the eventfd counter regardless of how many wakeups
        // were coalesced into it.
        WlrootsNative.read(eventFd, readBuffer, VALUE_BYTES)
    }

    private fun handleFdEvent(fd: Int, mask: Int): Int {
        try {
            val errorMask = WlrootsNative.WL_EVENT_ERROR() or WlrootsNative.WL_EVENT_HANGUP()
            if ((mask and errorMask) != 0) {
                reportFailure(
                    IllegalStateException(
                        "wl_event_loop reported error/hangup (mask=$mask) for the dispatcher eventfd",
                    ),
                )
            }
            drainEventFd()
            drainQueue()
            rescheduleTimer()
        } catch (error: Throwable) {
            reportFailure(error)
        }
        return 0
    }

    private fun handleTimerEvent(): Int {
        try {
            processDueTimers()
            rescheduleTimer()
        } catch (error: Throwable) {
            reportFailure(error)
        }
        return 0
    }

    private fun drainQueue() {
        while (true) {
            val task = queue.poll() ?: return
            runTask(task)
        }
    }

    private fun runTask(task: Runnable) {
        try {
            task.run()
        } catch (error: Throwable) {
            reportFailure(error)
        }
    }

    private fun scheduleTimerTask(timeMillis: Long, block: Runnable): TimerTask? {
        var task: TimerTask? = null
        synchronized(timerLock) {
            if (closed || nativeClosed) return null
            val delayMillis = timeMillis.coerceAtLeast(0L).coerceAtMost(MAX_DELAY_MILLIS)
            val delayNanos = delayMillis * NANOS_PER_MILLI
            val now = System.nanoTime()
            val deadline = if (now > Long.MAX_VALUE - delayNanos) Long.MAX_VALUE else now + delayNanos
            val created = TimerTask(
                deadlineNanos = deadline,
                sequence = timerSequence++,
                block = block,
            )
            task = created
            timerQueue.add(created)
        }
        val scheduled = task ?: return null
        wake()
        return scheduled
    }

    private fun processDueTimers() {
        while (true) {
            val task = synchronized(timerLock) {
                val first = timerQueue.peek() ?: return
                if (first.deadlineNanos > System.nanoTime()) return
                timerQueue.poll()
            }
            runTask(task.block)
        }
    }

    /**
     * Arms the one shared timer for the earliest live deadline. `0` disarms;
     * a deadline that is already due is armed for 1ms rather than 0 so it can
     * never be silently dropped.
     */
    private fun rescheduleTimer() {
        if (closed || nativeClosed) return
        val source = timerSource ?: return
        var delayMillis = -1
        synchronized(timerLock) {
            val head = timerQueue.peek()
            if (head != null) {
                val remaining = head.deadlineNanos - System.nanoTime()
                delayMillis = if (remaining <= 0L) {
                    1
                } else {
                    val wholeMillis = remaining / NANOS_PER_MILLI
                    val rounded = wholeMillis + if (remaining % NANOS_PER_MILLI == 0L) 0L else 1L
                    rounded.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                }
            }
        }
        WlrootsNative.wl_event_source_timer_update(source, if (delayMillis < 0) 0 else delayMillis)
    }

    private fun reportFailure(error: Throwable) {
        try {
            onFailure(error)
        } catch (handlerFailure: Throwable) {
            System.err.println("CompositorDispatcher.onFailure handler failed")
            handlerFailure.printStackTrace(System.err)
        }
    }

    private class TimerTask(
        val deadlineNanos: Long,
        val sequence: Long,
        val block: Runnable,
    )

    private companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val VALUE_BYTES = 8L
        private const val MAX_DELAY_MILLIS = Long.MAX_VALUE / NANOS_PER_MILLI / 2L

        // Linux UAPI values from <sys/eventfd.h>. They are ABI constants, not
        // generated structure offsets.
        private const val EVENTFD_CLOEXEC = 0x80000 // EFD_CLOEXEC (02000000)
        private const val EVENTFD_NONBLOCK = 0x800 // EFD_NONBLOCK (04000)

        private val TIMER_ORDER = Comparator<TimerTask> { left, right ->
            val byDeadline = left.deadlineNanos.compareTo(right.deadlineNanos)
            if (byDeadline != 0) byDeadline else left.sequence.compareTo(right.sequence)
        }
    }
}
