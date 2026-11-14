package uk.yurin.kons.dbus

import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.freedesktop.dbus.FileDescriptor
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.newsclub.net.unix.FileDescriptorCast
import uk.yurin.kons.portal.support.PrivatePortalBus

class DesktopBusOutgoingFdTest {
    @TempDir lateinit var directory: Path

    @Test
    fun externalLibdbusReadsNestedReplyAndSignalDescriptorsAfterProducerClosesThem() = runBlocking {
        withTimeout(30_000) {
            val bus = PrivatePortalBus.start()
            val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val job = SupervisorJob()
            val scope = CoroutineScope(dispatcher + job)
            val released = CompletableDeferred<Unit>()
            val streams = ArrayList<FileInputStream>()
            var process: Process? = null
            val first = Files.writeString(directory.resolve("first"), "first descriptor 有 空格")
            val second = Files.writeString(directory.resolve("second"), "second descriptor")
            fun descriptor(path: Path): Pair<FileInputStream, FileDescriptor> {
                val stream = FileInputStream(path.toFile()).also(streams::add)
                val raw = FileDescriptorCast.using(stream.fd).`as`(Int::class.javaObjectType)
                return stream to FileDescriptor(raw)
            }
            try {
                val server = bus.connect()
                bus.own(server.export(ObjectPath, scope.coroutineContext, listOf(DbusInterface(Interface,
                    methods = listOf(
                        DbusMethod("Files", "", "a{sv}") {
                            val one = descriptor(first)
                            val two = descriptor(second)
                            DbusReply("a{sv}", listOf(mapOf("files" to Variant(listOf(
                                Variant(one.second, "h"), Variant(two.second, "h"), Variant(one.second, "h"),
                            ), "av")))).apply {
                                releaseReceived = {
                                    one.first.close(); two.first.close(); released.complete(Unit)
                                }
                            }
                        },
                        DbusMethod("ReplyReleased", "", "") { released.await(); DbusReply() },
                        DbusMethod("SignalFile", "", "") { call ->
                            val (stream, fd) = descriptor(first)
                            try {
                                server.emit(ObjectPath, Interface, "File", "a{sv}", listOf(mapOf(
                                    "file" to Variant(NamedDescriptor("image", Variant(fd, "h")), "(sv)"),
                                )), destination = call.sender)
                            } finally { stream.close() }
                            DbusReply()
                        },
                    ), signals = listOf(DbusSignalSpec("File", "a{sv}")),
                ))))
                val errors = directory.resolve("python.log")
                process = ProcessBuilder("/usr/bin/python", "-c", Python, bus.address, server.uniqueName)
                    .redirectError(errors.toFile()).start()
                val peer = process
                val output = withContext(Dispatchers.IO) {
                    check(peer.waitFor(20, TimeUnit.SECONDS)) { "External FD reader did not finish" }
                    peer.inputStream.bufferedReader().use { it.readText() }
                }
                assertEquals(0, peer.exitValue(), Files.readString(errors))
                assertTrue(output.contains("nested-descriptors-readable-after-close"), output)
                assertTrue(streams.all { !it.fd.valid() }, "Producer handles must be explicitly closed")
            } finally {
                withContext(NonCancellable) {
                    process?.let { peer -> withContext(Dispatchers.IO) {
                        if (peer.isAlive) peer.destroy()
                        if (!peer.waitFor(5, TimeUnit.SECONDS)) { peer.destroyForcibly(); peer.waitFor(5, TimeUnit.SECONDS) }
                        peer.inputStream.close(); peer.errorStream.close(); peer.outputStream.close()
                    } }
                    withContext(dispatcher) { streams.forEach(FileInputStream::close) }
                    job.cancelAndJoin()
                    dispatcher.close()
                    withContext(Dispatchers.IO) { bus.close() }
                }
            }
        }
    }

    private class NamedDescriptor(
        @field:Position(0) val name: String,
        @field:Position(1) val descriptor: Variant<*>,
    ) : Struct()

    private companion object {
        const val ObjectPath = "/uk/yurin/kons/FdTest"
        const val Interface = "uk.yurin.kons.FdTest"
        val Python = """
            import os, sys, dbus
            from dbus.mainloop.glib import DBusGMainLoop
            from gi.repository import GLib
            DBusGMainLoop(set_as_default=True)
            bus = dbus.bus.BusConnection(sys.argv[1])
            destination = sys.argv[2]
            path = '/uk/yurin/kons/FdTest'
            interface = 'uk.yurin.kons.FdTest'
            def invoke(member):
                return bus.call_blocking(destination, path, interface, member, '', (), timeout=15)
            def contents(value):
                fd = value.take()
                try:
                    return os.pread(fd, 4096, 0).decode('utf-8')
                finally:
                    os.close(fd)
            values = invoke('Files')
            invoke('ReplyReleased')
            assert [contents(fd) for fd in values['files']] == [
                'first descriptor 有 空格', 'second descriptor', 'first descriptor 有 空格']
            pending = []
            loop = GLib.MainLoop()
            def receive(values):
                pending.append(values)
                loop.quit()
            subscription = bus.add_signal_receiver(receive, signal_name='File', dbus_interface=interface,
                                                   bus_name=destination, path=path)
            bus.call_blocking('org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus', 'GetId', '', ())
            invoke('SignalFile')
            if not pending:
                GLib.timeout_add_seconds(10, lambda: loop.quit())
                loop.run()
            assert len(pending) == 1
            name, fd = pending[0]['file']
            assert str(name) == 'image'
            assert contents(fd) == 'first descriptor 有 空格'
            subscription.remove()
            bus.close()
            print('nested-descriptors-readable-after-close')
        """.trimIndent()
    }
}
