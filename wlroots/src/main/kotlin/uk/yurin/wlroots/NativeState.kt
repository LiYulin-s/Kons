package uk.yurin.wlroots

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Copied state for asynchronous observation, with synchronous owner-thread adapters. */
internal class NativeState<T>(
    initial: T,
    private val assertOwner: () -> Unit,
    private val onFailure: (Throwable) -> Unit,
) {
    private val mutable = MutableStateFlow(initial)
    val flow: StateFlow<T> = mutable.asStateFlow()
    val value: T get() = mutable.value
    private val observers = ArrayList<Observer<T>>()
    private var publishing = 0

    /** Registration and initial replay are atomic with respect to native dispatch. */
    fun observe(listener: (T) -> Unit): AutoCloseable {
        assertOwner()
        val observer = Observer(listener)
        observers.add(observer)
        try {
            listener(value)
        } catch (failure: Throwable) {
            observer.active = false
            compact()
            throw failure
        }
        return AutoCloseable {
            assertOwner()
            observer.active = false
            compact()
        }
    }

    fun update(next: T) {
        assertOwner()
        if (next == value) return
        publishing++
        try {
            mutable.value = next
            val end = observers.size
            var index = 0
            while (index < end && value == next) {
                val observer = observers[index++]
                if (!observer.active) continue
                try {
                    observer.listener(next)
                } catch (failure: Throwable) {
                    onFailure(failure)
                }
            }
        } finally {
            publishing--
            compact()
        }
    }

    /** Call after publishing the terminal snapshot, without completing the StateFlow. */
    fun clearObservers() {
        assertOwner()
        for (observer in observers) observer.active = false
        compact()
    }

    private fun compact() {
        if (publishing == 0) observers.removeAll { !it.active }
    }

    private class Observer<T>(val listener: (T) -> Unit) {
        var active = true
    }
}
