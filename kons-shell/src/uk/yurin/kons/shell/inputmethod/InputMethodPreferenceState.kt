// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.inputmethod

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import uk.yurin.kons.preferences.PreferenceKey
import uk.yurin.kons.preferences.PreferenceStore

private val inputMethodPreferenceJson = Json { ignoreUnknownKeys = true }

private val InputMethodPreferenceKey = PreferenceKey(
    key = "input-method",
    serializer = InputMethodPreferences.serializer(),
    default = { InputMethodPreferences() },
)

/** Only explicit mode changes persist; session UI state never reaches this store. */
@Stable
internal class InputMethodPreferenceState(
    private val store: PreferenceStore,
    scope: CoroutineScope,
) : AutoCloseable {
    var value by mutableStateOf(InputMethodPreferences())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var saving by mutableStateOf(false)
        private set

    private var closed = false
    private val writer = Mutex()
    private val loadJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            // loadOrNull deliberately conflates absent and malformed values.
            // Read the raw value here so damaged preferences remain visible.
            store.raw(InputMethodPreferenceKey.key)?.let { encoded ->
                value = inputMethodPreferenceJson.decodeFromString(InputMethodPreferences.serializer(), encoded)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            error = "Unable to load on-screen keyboard preferences: ${failure.message ?: failure.javaClass.simpleName}"
        } finally {
            loading = false
        }
    }

    suspend fun awaitLoaded() = loadJob.join()

    suspend fun setMode(mode: OskMode): Boolean {
        currentCoroutineContext().ensureActive()
        awaitLoaded()
        return writer.withLock {
            if (closed) return@withLock false
            saving = true
            try {
                val next = InputMethodPreferences(mode)
                // As with SettingsHost, an irreversible DataStore transaction
                // finishes before cancellation or compositor teardown proceeds.
                withContext(NonCancellable) {
                    store.save(InputMethodPreferenceKey, next)
                    value = next
                    error = null
                }
                true
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                error = "Unable to save on-screen keyboard preferences: ${failure.message ?: failure.javaClass.simpleName}"
                false
            } finally {
                saving = false
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        loadJob.cancel()
    }

    suspend fun awaitClosed() {
        check(closed) { "Close input method preferences before awaiting shutdown" }
        loadJob.join()
        writer.withLock { }
    }
}

internal val LocalInputMethodPreferences = staticCompositionLocalOf<InputMethodPreferenceState> {
    error("Input method settings require the session preference state")
}
