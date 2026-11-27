package uk.yurin.kons.shell.lock

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import uk.yurin.kons.system.AuthResult
import uk.yurin.kons.system.PamAuthenticator
import uk.yurin.kons.system.SessionAuthenticator

/** Composition local triggering session lock from applets (e.g. Power) and Settings. */
internal val LocalLockSession = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Owns the built-in lock screen state machine and PAM password verification lifecycle.
 */
@Stable
internal class LockScreenController(
    private val scope: CoroutineScope,
    private val authenticator: SessionAuthenticator = PamAuthenticator(),
    val username: String = System.getProperty("user.name")?.takeIf { it.isNotBlank() } ?: "user",
    private val onLockStateChanged: (Boolean) -> Unit = {},
) {
    var locked by mutableStateOf(false)
        private set
    var authenticating by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set
    var failedAttemptTick by mutableIntStateOf(0)
        private set

    private var authJob: Job? = null

    fun lock() {
        if (locked) return
        errorMessage = null
        authenticating = false
        locked = true
        onLockStateChanged(true)
    }

    /** Unlocks immediately (used for `org.freedesktop.login1.Session.Unlock`). */
    fun unlockImmediate() {
        authJob?.cancel()
        authJob = null
        authenticating = false
        errorMessage = null
        if (locked) {
            locked = false
            onLockStateChanged(false)
        }
    }

    fun clearError() {
        errorMessage = null
    }

    fun submitPassword(password: String) {
        if (!locked || authenticating) return
        if (password.isEmpty()) {
            errorMessage = "Enter your password"
            failedAttemptTick++
            return
        }
        authenticating = true
        errorMessage = null
        val chars = password.toCharArray()
        authJob?.cancel()
        authJob = scope.launch {
            try {
                when (val result = authenticator.authenticate(username, chars)) {
                    AuthResult.Success -> {
                        authenticating = false
                        errorMessage = null
                        locked = false
                        onLockStateChanged(false)
                    }
                    is AuthResult.Failure -> {
                        authenticating = false
                        errorMessage = result.message.ifBlank { "Incorrect password" }
                        failedAttemptTick++
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                authenticating = false
                errorMessage = "Authentication failed"
                failedAttemptTick++
            } finally {
                chars.fill('\u0000')
            }
        }
    }
}
