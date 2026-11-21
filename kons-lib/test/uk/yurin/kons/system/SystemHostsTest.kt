// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

class SystemHostsTest {
    @Test
    fun pipeWireParserHandlesSplitFramesCubicVolumeAndRemovals() {
        val frameBuffer = JsonArrayFrameBuffer()
        val frame = """
            [
              {
                "id": 10,
                "type": "PipeWire:Interface:Metadata",
                "props": { "metadata.name": "default" },
                "metadata": [
                  { "key": "default.audio.sink", "value": { "name": "alsa_output.pci" } },
                  { "key": "default.audio.source", "value": { "name": "alsa_input.usb" } }
                ]
              },
              {
                "id": 42,
                "type": "PipeWire:Interface:Node",
                "info": {
                  "props": {
                    "media.class": "Audio/Sink",
                    "node.name": "alsa_output.pci",
                    "node.description": "Speakers [Built-in]"
                  },
                  "params": {
                    "Props": [
                      { "mute": false, "channelVolumes": [0.125, 0.125] }
                    ]
                  }
                }
              },
              {
                "id": 55,
                "type": "PipeWire:Interface:Node",
                "info": {
                  "props": {
                    "media.class": "Audio/Source",
                    "node.name": "alsa_input.usb",
                    "node.description": "USB Mic"
                  },
                  "params": {
                    "Props": [
                      { "mute": true, "channelVolumes": [1.0] }
                    ]
                  }
                }
              }
            ]
        """.trimIndent()

        // Split mid-string and inside arrays to exercise JsonArrayFrameBuffer escaping & depth tracking.
        val firstHalf = frame.substring(0, frame.length / 2)
        val secondHalf = frame.substring(frame.length / 2)
        assertTrue(frameBuffer.appendChunk(firstHalf).isEmpty())
        val frames = frameBuffer.appendChunk(secondHalf)
        assertEquals(1, frames.size)

        val parser = PipeWireGraphParser()
        val state = assertNotNull(parser.applyFrame(frames.single()))
        assertTrue(state.available)
        assertEquals(42, state.defaultSinkId)
        assertFalse(state.outputMuted)
        // cbrt(0.125) == 0.5
        assertTrue(abs(state.outputVolume - 0.5f) < 0.01f, "Expected ~0.5 volume, got ${state.outputVolume}")
        assertEquals(1, state.sinks.size)
        assertEquals("Speakers [Built-in]", state.sinks.single().description)

        assertEquals(55, state.defaultSourceId)
        assertTrue(state.inputMuted)
        assertTrue(abs(state.inputVolume - 1.0f) < 0.01f)

        // Incremental removal of sink 42 ("info": null).
        val next = assertNotNull(parser.applyFrame("""[{"id": 42, "info": null}]"""))
        assertTrue(next.sinks.isEmpty())
        assertNull(next.defaultSinkId)
        assertEquals(1, next.sources.size)
    }

    @Test
    fun pipeWireAudioHostClampsAndDispatchesWpctlCommands() = runBlocking {
        val commands = CopyOnWriteArrayList<List<String>>()
        val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val host = PipeWireAudioHost(
            parentScope = parentScope,
            commandRunner = { args ->
                commands += args
                Result.success("")
            },
            enableMonitor = false,
        )
        try {
            host.applyRawDumpForTest(
                """
                [
                  {
                    "id": 77,
                    "type": "PipeWire:Interface:Node",
                    "info": {
                      "props": {
                        "media.class": "Audio/Sink",
                        "node.name": "hdmi",
                        "node.description": "HDMI"
                      },
                      "params": { "Props": [ { "mute": false, "channelVolumes": [1.0] } ] }
                    }
                  },
                  {
                    "id": 88,
                    "type": "PipeWire:Interface:Node",
                    "info": {
                      "props": {
                        "media.class": "Audio/Source",
                        "node.name": "mic",
                        "node.description": "Mic"
                      },
                      "params": { "Props": [ { "mute": false, "channelVolumes": [0.125] } ] }
                    }
                  }
                ]
                """.trimIndent(),
            )
            assertNull(host.setOutputVolume(2.0f)) // Clamps to 1.500
            assertNull(host.adjustOutputVolume(-0.25f)) // Current 1.0 - 0.25 = 0.750
            assertNull(host.toggleOutputMute())
            assertNull(host.setDefaultSink(77))
            assertNull(host.setInputVolume(2.0f)) // Clamps to 1.000
            assertNull(host.setInputMuted(true))
            assertNull(host.setDefaultSource(88))

            assertEquals(
                listOf(
                    listOf("wpctl", "set-volume", "77", "1.500"),
                    listOf("wpctl", "set-volume", "77", "0.750"),
                    listOf("wpctl", "set-mute", "77", "toggle"),
                    listOf("wpctl", "set-default", "77"),
                    listOf("wpctl", "set-volume", "88", "1.000"),
                    listOf("wpctl", "set-mute", "88", "1"),
                    listOf("wpctl", "set-default", "88"),
                ),
                commands.toList(),
            )
        } finally {
            host.close()
            host.awaitClosed()
            parentScope.cancel()
        }
    }

    @Test
    fun systemControlsDegradeGracefullyWhenBusUnavailable() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val busProvider = SystemBusProvider { error("no system bus in unit test") }
        val system = SystemControlsHost(scope, busProvider)
        try {
            system.start()
            val netErr = system.network.setWifiEnabled(true)
            val btErr = system.bluetooth.setPowered(true)
            val powerErr = system.power.setPowerProfile("balanced")

            assertNotNull(netErr)
            assertNotNull(btErr)
            assertNotNull(powerErr)
            assertFalse(system.network.state.value.available)
            assertFalse(system.bluetooth.state.value.available)
            assertFalse(system.power.state.value.available)
        } finally {
            system.close()
            system.awaitClosed()
            scope.cancel()
        }
    }
}
