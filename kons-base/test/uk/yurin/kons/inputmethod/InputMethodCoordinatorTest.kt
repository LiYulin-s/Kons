// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class InputMethodCoordinatorTest {
    @Test
    fun editBeforeReplyIsAppliedBeforeUnconsumedKeyResumes() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        var pending = false
        val platform = InputMethodCoordinator(scope, {}, { pending = it })
        val engine = DelayedEngine()
        try {
            platform.bind(engine)
            val target = BufferTarget()
            platform.activate(target)
            var textWhenResumed: String? = null
            assertTrue(platform.offerKey(key()) { textWhenResumed = target.text })
            assertTrue(pending)
            val request = withTimeout(1_000) { engine.keys.receive() }
            engine.emit(InputMethodMessage.Event(request.requestId, request.target,
                InputMethodEvent.Edit(null, commit = InputCommit("你好"))))
            engine.replyKey(request, false)
            assertEquals("你好", textWhenResumed)
            assertFalse(pending)
        } finally { platform.close(); platform.awaitClosed(); scope.coroutineContext[Job]!!.cancel() }
    }

    @Test
    fun focusChangeRevokesDelayedEditsAndOldGestureCommands() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val platform = InputMethodCoordinator(scope, {}, {})
        val engine = DelayedEngine()
        try {
            platform.bind(engine)
            val first = BufferTarget()
            val oldLease = platform.activate(first)
            val oldToken = platform.uiState.value.target!!
            assertTrue(platform.offerKey(key()) {})
            val request = withTimeout(1_000) { engine.keys.receive() }
            val second = BufferTarget()
            platform.activate(second)
            oldLease.close()
            assertNotEquals(oldToken, platform.uiState.value.target)
            engine.emit(InputMethodMessage.Event(request.requestId, request.target,
                InputMethodEvent.Edit(null, commit = InputCommit("wrong target"))))
            engine.replyKey(request, true)
            assertEquals("", first.text)
            assertEquals("", second.text)
            val stale = platform.execute(InputMethodCommand.CommitLiteral(oldToken, "👩‍💻"))
            assertEquals(InputMethodErrorCode.StaleContext, assertIs<InputMethodResult.Failure>(stale).error.code)
            platform.execute(InputMethodCommand.CommitLiteral(platform.uiState.value.target!!, "👩‍💻"))
            assertEquals("👩‍💻", second.text)
        } finally { platform.close(); platform.awaitClosed(); scope.coroutineContext[Job]!!.cancel() }
    }

    @Test
    fun protectedTargetNeverSerializesContextKeyOrSurrounding() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val platform = InputMethodCoordinator(scope, {}, {})
        val engine = DelayedEngine()
        try {
            platform.bind(engine)
            val target = BufferTarget(protected = true)
            platform.activate(target)
            assertFalse(platform.offerKey(key()) {})
            platform.execute(InputMethodCommand.CommitLiteral(platform.uiState.value.target!!, "secret😀"))
            assertEquals("secret😀", target.text)
            assertTrue(engine.sent.all { it.target.contextId == 0L })
            val operation = TargetInputMethodOperation.UpdateContext(
                InputSurrounding("secret😀", 10, 10, 1), InputPurpose.Password, 0, 0, null, false,
            )
            assertIs<InputMethodResult.Failure>(platform.execute(
                InputMethodCommand.Targeted(platform.uiState.value.target!!, operation)))
            assertTrue(engine.sent.all { it.target.contextId == 0L })
        } finally { platform.close(); platform.awaitClosed(); scope.coroutineContext[Job]!!.cancel() }
    }

    @Test
    fun touchesOnInputUiUpdateOutputPositionWithoutBecomingNewFocusActivations() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val platform = InputMethodCoordinator(scope, {}, {})
        try {
            platform.bindUiHitTest { x, _ -> x >= 1000f }
            platform.pointerActivated(InputSource.Touch, 20f, 30f)
            val external = platform.interaction.value
            platform.pointerActivated(InputSource.Touch, 1500f, 70f)
            assertEquals(external.copy(x = 1500f, y = 70f), platform.interaction.value)
            platform.physicalKeyActivated()
            val physical = platform.interaction.value
            platform.pointerActivated(InputSource.Touch, 1600f, 80f)
            assertEquals(physical.copy(x = 1600f, y = 80f), platform.interaction.value)
        } finally { platform.close(); platform.awaitClosed(); scope.coroutineContext[Job]!!.cancel() }
    }

    private fun key() = TargetInputMethodOperation.Key(InputKeySource.Physical, 1, 1, 49, 110, 110, 0, true, false, 1)

    private class DelayedEngine : InputMethodEngine {
        private val incoming = Channel<InputMethodMessage>(Channel.UNLIMITED)
        override val messages = incoming.receiveAsFlow()
        val keys = Channel<InputMethodRequest>(Channel.UNLIMITED)
        val sent = ArrayList<InputMethodRequest>()
        override suspend fun send(request: InputMethodRequest) {
            sent.add(request)
            if (request.operation is TargetInputMethodOperation.Key) { keys.send(request); return }
            val value = if (request.operation == GlobalInputMethodOperation.Hello)
                InputMethodValue.Hello(1, "eb5b50216e70484a009933d9519db76005f1faf3", InputMethodAvailability.Ready)
            else InputMethodValue.Empty
            incoming.send(InputMethodMessage.Reply(request.requestId, request.target, "control", InputMethodResult.Success(value)))
        }
        suspend fun emit(message: InputMethodMessage) { incoming.send(message) }
        suspend fun replyKey(request: InputMethodRequest, consumed: Boolean) {
            emit(InputMethodMessage.Reply(request.requestId, request.target, "key", InputMethodResult.Success(InputMethodValue.Key(consumed))))
        }
        override fun close() { incoming.close(); keys.close() }
        override suspend fun awaitClosed() = Unit
    }

    private class BufferTarget(protected: Boolean = false) : TextInputTarget {
        var text = ""
        override val appId = "coordinator-regression"
        override val contentType = InputContentType(protected = protected)
        override val capabilities = 0L
        override val surrounding get() = InputSurrounding(text, text.toByteArray().size, text.toByteArray().size, 1)
        override val caret: InputRect? = null
        override val isAlive = true
        override fun refresh() = false
        override fun apply(edit: InputMethodEvent.Edit): Boolean { edit.commit?.let { text += it.text }; return true }
        override fun clearPreedit() = Unit
        override fun commitLiteral(text: String) { this.text += text }
        override fun fallbackKey(key: TargetInputMethodOperation.Key) = false
    }
}
