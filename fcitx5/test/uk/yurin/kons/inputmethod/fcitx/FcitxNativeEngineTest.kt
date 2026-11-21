// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.CapabilityFlag
import uk.yurin.kons.inputmethod.CapabilityFlags
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputCandidates
import uk.yurin.kons.inputmethod.InputKeySource
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.inputmethod.InputMethodEvent
import uk.yurin.kons.inputmethod.InputMethodMessage
import uk.yurin.kons.inputmethod.InputMethodOperation
import uk.yurin.kons.inputmethod.InputMethodRequest
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputPurpose
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.inputmethod.TargetInputMethodOperation

/** Real staged helper tests: no compositor, native-UI opt-in, system daemon, or mock dictionary. */
@Timeout(120)
class FcitxNativeEngineTest {
    @TempDir lateinit var directory: Path

    @Test
    fun freshProfileUsesRealPinyinCandidatesAndCommitsNihaoExactlyOnce() = runBlocking {
        val session = NativeSession.open(directory)
        try {
            val methods = session.methods()
            assertEquals(listOf("keyboard-us", "pinyin"), methods.enabled)
            assertEquals("keyboard-us", methods.current)
            session.success(GlobalInputMethodOperation.SetCurrentInputMethod("pinyin"))
            session.activate()
            session.typeNihao()
            val candidates = session.awaitNihaoCandidates()
            assertEquals("你好", candidates.items.first().text)
            val before = session.commits.size
            session.success(TargetInputMethodOperation.SelectCandidate(candidates.candidateRevision, candidates.mode, candidates.items.first().index))
            assertEquals(listOf("你好"), session.commits.drop(before))
            assertTrue(session.events.filterIsInstance<InputMethodEvent.Edit>().any { it.preedit?.text?.isNotEmpty() == true })
            assertFalse(session.events.filterIsInstance<InputMethodEvent.ForwardKey>().any { it.keysym in listOf(110L, 105L, 104L, 97L, 111L) })
        } finally {
            session.shutdown()
        }
    }

    @Test
    fun globalSelectionAndEnabledOrderingPersistWithoutADummyContext() = runBlocking {
        NativeSession.open(directory).let { session ->
            try {
                val ids = listOf("keyboard-us", "pinyin", "shuangpin", "wbx")
                assertTrue(session.methods().available.map { it.id }.containsAll(ids))
                session.success(GlobalInputMethodOperation.SetEnabledInputMethods(ids))
                for (id in ids) {
                    session.success(GlobalInputMethodOperation.SetCurrentInputMethod(id))
                    assertEquals(id, session.methods().current)
                }
                // The preceding global requests create no context; the first real activation inherits wbx.
                session.activate()
                assertEquals("wbx", session.methods().current)
            } finally {
                session.shutdown()
            }
        }
        NativeSession.open(directory).let { session ->
            try {
                assertEquals(listOf("keyboard-us", "pinyin", "shuangpin", "wbx"), session.methods().enabled)
                assertEquals("wbx", session.methods().current)
            } finally {
                session.shutdown()
            }
        }
    }

    @Test
    fun caretOnlyUpdatesDoNotInvalidateTheDisplayedCandidateSelection() = runBlocking {
        val session = NativeSession.open(directory)
        try {
            session.success(GlobalInputMethodOperation.SetCurrentInputMethod("pinyin"))
            session.activate()
            session.typeNihao()
            val displayed = session.awaitNihaoCandidates()
            session.success(TargetInputMethodOperation.UpdateContext(
                null, InputPurpose.Normal, 0,
                CapabilityFlags(CapabilityFlag.Preedit, CapabilityFlag.ClientSideInputPanel, CapabilityFlag.ReportKeyRepeat).toLong(),
                uk.yurin.kons.inputmethod.InputRect(40f, 120f, 1f, 20f), false,
            ))
            assertEquals(displayed.candidateRevision, session.candidates?.candidateRevision)
            session.success(TargetInputMethodOperation.SelectCandidate(displayed.candidateRevision, displayed.mode, displayed.items.first().index))
            assertEquals(listOf("你好"), session.commits)
        } finally { session.shutdown() }
    }

    @Test
    fun nativeUtilityActionsCompleteDisplayedPreeditWithoutSelectingACandidate() = runBlocking {
        val session = NativeSession.open(directory)
        try {
            session.success(GlobalInputMethodOperation.SetCurrentInputMethod("pinyin"))
            session.activate()
            for (icon in listOf("kons-quickphrase", "kons-unicode")) {
                session.typeNihao()
                session.awaitNihaoCandidates()
                val displayed = assertNotNull(session.events.filterIsInstance<InputMethodEvent.Edit>()
                    .last { it.preedit != null }.preedit).text
                assertTrue(displayed.isNotEmpty())
                val actions = assertIs<InputMethodValue.Actions>(
                    session.success(TargetInputMethodOperation.StatusActions)).items
                val action = actions.single { it.icon == icon }
                val before = session.commits.size
                session.success(TargetInputMethodOperation.ActivateStatusAction(action.id))
                assertEquals(listOf(displayed), session.commits.drop(before))
                session.success(TargetInputMethodOperation.Reset)
            }
        } finally { session.shutdown() }
    }

    @Test
    fun staleCandidateRevisionCannotSelectOrTriggerAnActionInANewerList() = runBlocking {
        val session = NativeSession.open(directory)
        try {
            session.success(GlobalInputMethodOperation.SetCurrentInputMethod("pinyin"))
            session.activate()
            session.typeNihao()
            val first = session.awaitNihaoCandidates()
            val actions = assertIs<InputMethodValue.Actions>(session.success(TargetInputMethodOperation.CandidateActions(first.candidateRevision, first.mode, first.items.first().index))).items
            assertTrue(actions.isNotEmpty(), "the pinned Pinyin candidate implementation exposes real candidate actions")
            val actionId = actions.first { !it.isSeparator }.id
            session.success(TargetInputMethodOperation.CandidateAction(first.candidateRevision, first.mode, first.items.first().index, actionId))
            session.success(TargetInputMethodOperation.Reset)
            assertEquals(InputMethodErrorCode.StaleCandidates, assertIs<InputMethodResult.Failure>(session.request(TargetInputMethodOperation.SelectCandidate(first.candidateRevision, first.mode, first.items.first().index))).error.code)
            assertEquals(InputMethodErrorCode.StaleCandidates, assertIs<InputMethodResult.Failure>(session.request(TargetInputMethodOperation.CandidateAction(first.candidateRevision, first.mode, first.items.first().index, actionId))).error.code)
            session.typeNihao()
            val current = session.awaitNihaoCandidates()
            session.success(TargetInputMethodOperation.SetCandidateMode(CandidateMode.Bulk))
            val bulk = assertNotNull(session.candidates)
            val range = assertIs<InputMethodValue.Candidates>(session.success(TargetInputMethodOperation.Candidates(bulk.candidateRevision, CandidateMode.Bulk, 0, 16))).candidates
            assertTrue(range.items.size <= 16)
            assertTrue(range.items.zipWithNext().all { (left, right) -> left.index < right.index })
            assertEquals(InputMethodErrorCode.StaleCandidates, assertIs<InputMethodResult.Failure>(session.request(TargetInputMethodOperation.SelectCandidate(current.candidateRevision, current.mode, current.items.first().index))).error.code)
            if (range.tabs.isNotEmpty()) {
                session.success(TargetInputMethodOperation.CandidateTab(range.candidateRevision, range.mode, range.tabs.first().id))
                session.success(TargetInputMethodOperation.Reset)
                assertEquals(InputMethodErrorCode.StaleCandidates, assertIs<InputMethodResult.Failure>(session.request(TargetInputMethodOperation.CandidateTab(range.candidateRevision, range.mode, range.tabs.first().id))).error.code)
            } else {
                assertTrue(range.tabs.isEmpty(), "engines without tabs must keep the wire list empty")
            }
        } finally {
            session.shutdown()
        }
    }

    @Test
    fun canonicalConfigPreservesUnknownTreesAndReplacesKnownListsThroughSaveAndRestart() = runBlocking {
        val session = NativeSession.open(directory)
        try {
            val cfg = session.configuration().cfg.deepCopy()
            cfg.getOrCreate("KonsUnknownRoot").value = "保留😀"
            cfg["Behavior"].getOrCreate("KonsUnknownNested").value = "nested-value"
            cfg["Behavior"]["DefaultPageSize"].value = "6"
            cfg["Hotkey"]["NextPage"].subItems = arrayOf(RawConfig("0", "Down"), RawConfig("1", "equal"), RawConfig("2", "Return"))
            val first = assertIs<FcitxConfigValue.Configuration>(session.success(FcitxConfigOperation.SetConfig(InputConfigScope.Global, cfg = cfg)))
            val reordered = first.cfg.deepCopy()
            reordered["Hotkey"]["NextPage"].subItems = arrayOf(RawConfig("0", "equal"), RawConfig("1", "Down"))
            val persisted = assertIs<FcitxConfigValue.Configuration>(session.success(FcitxConfigOperation.SetConfig(InputConfigScope.Global, cfg = reordered)))
            assertEquals(listOf("equal", "Down"), persisted.cfg["Hotkey"]["NextPage"].subItems!!.filter { it.name.toIntOrNull() != null }.map { it.value })
            assertTrue(Files.readString(configFile(directory)).contains("KonsUnknownRoot=保留😀"), "the ACK must follow a real persisted cfg, not just getConfig from memory")
            val before = Files.readAllBytes(configFile(directory))
            val invalid = persisted.cfg.deepCopy().apply { this["Behavior"]["DefaultPageSize"].value = "999999" }
            val rejected = assertIs<InputMethodResult.Failure>(session.request(FcitxConfigOperation.SetConfig(InputConfigScope.Global, cfg = invalid)))
            assertEquals(InputMethodErrorCode.InvalidConfig, rejected.error.code)
            assertContentEquals(before, Files.readAllBytes(configFile(directory)))
            assertEquals("6", session.configuration().cfg["Behavior"]["DefaultPageSize"].value)
            session.success(GlobalInputMethodOperation.Save)
        } finally {
            session.shutdown()
        }
        val restarted = NativeSession.open(directory)
        try {
            val cfg = restarted.configuration().cfg
            assertEquals("保留😀", cfg["KonsUnknownRoot"].value)
            assertEquals("nested-value", cfg["Behavior"]["KonsUnknownNested"].value)
            assertEquals("6", cfg["Behavior"]["DefaultPageSize"].value)
            assertEquals(listOf("equal", "Down"), cfg["Hotkey"]["NextPage"].subItems!!.filter { it.name.toIntOrNull() != null }.map { it.value })
        } finally {
            restarted.shutdown()
        }
    }

    @Test
    fun invalidExistingIniKnownOptionAndProfilesAreNotReplacedAtStartupOrExit() = runBlocking {
        val cases = listOf(
            "config" to "not an INI assignment\n",
            "config" to "[Behavior]\nDefaultPageSize=999999\n",
            "conf/pinyin.conf" to "[Bad\n",
            "profile" to "[Groups/0]\nName=\nDefault Layout=us\nDefaultIM=pinyin\n[Groups/0/Items/0]\nName=pinyin\n[GroupOrder]\n0=\n",
            "profile" to "[Groups/0]\nName=Default\nDefault Layout=us\nDefaultIM=missing-engine\n[Groups/0/Items/0]\nName=missing-engine\n[GroupOrder]\n0=Default\n",
        )
        for ((index, entry) in cases.withIndex()) {
            val root = directory.resolve(index.toString())
            val inherited = privateTestEnvironment(root)
            val file = root.resolve("config/kons/input-method/fcitx5").resolve(entry.first)
            Files.createDirectories(file.parent)
            val original = entry.second.toByteArray()
            Files.write(file, original)
            val owner = SupervisorJob()
            val engine = FcitxProcessEngine.start(CoroutineScope(owner + Dispatchers.IO), inherited)
            try {
                runCatching { engine.send(InputMethodRequest(1, InputTargetToken.Global, GlobalInputMethodOperation.Hello)) }
                val messages = withTimeout(30_000) { engine.messages.let { flow ->
                    val result = mutableListOf<InputMethodMessage>()
                    flow.collect { result += it }
                    result
                } }
                assertTrue(messages.any { message ->
                    (message is InputMethodMessage.Reply && (message.result as? InputMethodResult.Failure)?.error?.code == InputMethodErrorCode.InvalidConfig) ||
                        (message is InputMethodMessage.Event && (message.event as? InputMethodEvent.Availability)?.error?.code == InputMethodErrorCode.InvalidConfig)
                }, "the helper must identify bad private configuration, not report Ready or silently create defaults")
                engine.awaitClosed()
                assertContentEquals(original, Files.readAllBytes(file))
            } finally {
                engine.close()
                engine.awaitClosed()
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun aRealSaveFailureLatchesUnavailableAndRestartReadsTheOriginalDiskValue() = runBlocking {
        val session = NativeSession.open(directory)
        val configDirectory = configFile(directory).parent
        try {
            val cfg = session.configuration().cfg.deepCopy()
            cfg["Behavior"]["DefaultPageSize"].value = "6"
            val canonical = assertIs<FcitxConfigValue.Configuration>(session.success(FcitxConfigOperation.SetConfig(InputConfigScope.Global, cfg = cfg))).cfg
            val before = Files.readAllBytes(configFile(directory))
            Files.setPosixFilePermissions(configDirectory, PosixFilePermissions.fromString("r-x------"))
            assertFalse(Files.isWritable(configDirectory), "this scenario requires effective Unix write-permission enforcement")
            val draft = canonical.deepCopy().apply { this["Behavior"]["DefaultPageSize"].value = "7" }
            val reply = assertIs<InputMethodResult.Failure>(session.request(FcitxConfigOperation.SetConfig(InputConfigScope.Global, cfg = draft)))
            assertEquals(InputMethodErrorCode.IoError, reply.error.code)
            withTimeout(5_000) { session.engine.awaitClosed(); session.collector.join() }
            session.drainEvents()
            assertTrue(session.events.filterIsInstance<InputMethodEvent.Availability>().any { it.state == InputMethodAvailability.Unavailable })
            assertContentEquals(before, Files.readAllBytes(configFile(directory)))
        } finally {
            Files.setPosixFilePermissions(configDirectory, PosixFilePermissions.fromString("rwx------"))
            session.abort()
        }
        val restarted = NativeSession.open(directory)
        try {
            assertEquals("6", restarted.configuration().cfg["Behavior"]["DefaultPageSize"].value)
        } finally {
            restarted.shutdown()
        }
    }

    private fun configFile(root: Path): Path = root.resolve("config/kons/input-method/fcitx5/config")
}

private class NativeSession private constructor(
    private val owner: kotlinx.coroutines.CompletableJob,
    val engine: FcitxProcessEngine,
) {
    private val messages = Channel<InputMethodMessage>(Channel.UNLIMITED)
    val events = mutableListOf<InputMethodEvent>()
    val commits = mutableListOf<String>()
    var candidates: InputCandidates? = null
        private set
    private val target = InputTargetToken(1, 1)
    private var nextId = 1L
    private var sequence = 1L
    val collector = CoroutineScope(owner + Dispatchers.Unconfined).launch {
        try {
            engine.messages.collect { message -> messages.send(message) }
        } finally {
            messages.close()
        }
    }

    suspend fun request(operation: InputMethodOperation): InputMethodResult {
        val id = nextId++
        val destination = if (operation is GlobalInputMethodOperation) InputTargetToken.Global else target
        engine.send(InputMethodRequest(id, destination, operation))
        return withTimeout(30_000) {
            var message = receive()
            while (message !is InputMethodMessage.Reply) message = receive()
            assertEquals(id, message.requestId, "no second request/reply consumer is allowed")
            message.result
        }
    }

    suspend fun success(operation: InputMethodOperation): InputMethodValue {
        val result = request(operation)
        return assertIs<InputMethodResult.Success>(result, "Native ${operation::class.simpleName}: $result").value
    }
    suspend fun methods(): InputMethodValue.Methods = assertIs(success(GlobalInputMethodOperation.ListInputMethods))
    suspend fun configuration(): FcitxConfigValue.Configuration = assertIs(success(FcitxConfigOperation.GetConfig(InputConfigScope.Global)))

    suspend fun activate() {
        success(TargetInputMethodOperation.CreateContext("uk.yurin.kons.test"))
        success(TargetInputMethodOperation.UpdateContext(null, InputPurpose.Normal, 0, CapabilityFlags(CapabilityFlag.Preedit, CapabilityFlag.ClientSideInputPanel, CapabilityFlag.ReportKeyRepeat).toLong(), null, false))
        success(TargetInputMethodOperation.ActivateContext)
    }

    suspend fun typeNihao() {
        for ((character, code) in listOf('n' to 49, 'i' to 23, 'h' to 35, 'a' to 30, 'o' to 24)) {
            val id = sequence++
            success(TargetInputMethodOperation.Key(InputKeySource.Physical, id, 1, code, character.code.toLong(), character.code, 0, true, false, id * 20))
            success(TargetInputMethodOperation.Key(InputKeySource.Physical, id, 1, code, character.code.toLong(), character.code, 0, false, false, id * 20 + 1))
        }
    }

    suspend fun awaitNihaoCandidates(): InputCandidates = withTimeout(30_000) {
        while (candidates?.items?.firstOrNull()?.text != "你好") receive()
        val current = assertNotNull(candidates)
        assertIs<InputMethodValue.Candidates>(success(TargetInputMethodOperation.Candidates(current.candidateRevision, current.mode, 0, 16))).candidates
    }

    private suspend fun receive(): InputMethodMessage = messages.receive().also(::apply)

    private fun apply(message: InputMethodMessage) {
        if (message is InputMethodMessage.Event) {
            events += message.event
            when (val event = message.event) {
                is InputMethodEvent.Candidates -> candidates = event.candidates
                is InputMethodEvent.Edit -> event.commit?.let { commits += it.text }
                else -> Unit
            }
        }
    }

    fun drainEvents() {
        while (true) apply(messages.tryReceive().getOrNull() ?: break)
    }

    suspend fun shutdown() {
        try {
            success(GlobalInputMethodOperation.Shutdown)
            withTimeout(5_000) { engine.awaitClosed(); collector.join() }
            drainEvents()
        } finally {
            abort()
        }
    }

    suspend fun abort() {
        engine.close()
        engine.awaitClosed()
        collector.cancelAndJoin()
        owner.cancelAndJoin()
    }

    companion object {
        suspend fun open(root: Path): NativeSession {
            val owner = SupervisorJob()
            val engine = try {
                FcitxProcessEngine.start(CoroutineScope(owner + Dispatchers.IO), privateTestEnvironment(root))
            } catch (error: Throwable) {
                owner.cancelAndJoin()
                throw error
            }
            val session = NativeSession(owner, engine)
            try {
                val hello = assertIs<InputMethodValue.Hello>(session.success(GlobalInputMethodOperation.Hello))
                assertEquals(InputMethodAvailability.Ready, hello.state)
                assertEquals(FCITX_SOURCE_PIN, hello.pin)
                return session
            } catch (error: Throwable) {
                session.abort()
                throw error
            }
        }
    }
}
