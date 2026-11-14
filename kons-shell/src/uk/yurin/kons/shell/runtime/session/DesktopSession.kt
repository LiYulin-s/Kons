package uk.yurin.kons.shell.runtime.session

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import uk.yurin.kons.dbus.DesktopBus

/** Installed session entry: owns the compositor and official portal frontend, never the session bus. */
internal fun runDesktopSession(): Int {
    val environment = System.getenv().toMutableMap()
    val address = requireNotNull(environment["DBUS_SESSION_BUS_ADDRESS"]?.takeIf(String::isNotBlank)) {
        "An existing dedicated session bus is required"
    }
    val runtime = Path.of(requireNotNull(environment["XDG_RUNTIME_DIR"]) { "XDG_RUNTIME_DIR is required" })
    require(runtime.isAbsolute && Files.isDirectory(runtime)) { "XDG_RUNTIME_DIR must identify the session runtime directory" }
    val location = Path.of(SessionProcesses::class.java.protectionDomain.codeSource.location.toURI())
    val prefix = location.parent.parent
    val executable = prefix.resolve("bin/kons-shell")
    check(Files.isExecutable(executable) && Files.isRegularFile(prefix.resolve("share/xdg-desktop-portal/portals/kons.portal"))) {
        "Run --session from the installed Kons distribution"
    }
    val frontend = portalExecutable(environment["PATH"].orEmpty())
    environment["XDG_CURRENT_DESKTOP"] = "Kons"
    environment["XDG_DATA_DIRS"] = "$prefix/share:${environment["XDG_DATA_DIRS"]?.takeIf(String::isNotEmpty) ?: "/usr/local/share:/usr/share"}"

    return DesktopBus.connect(address).use { bus ->
        for (name in listOf(FrontendName, "org.freedesktop.Notifications", "uk.yurin.kons.Shell", "org.freedesktop.impl.portal.desktop.kons")) {
            check(!bus.nameHasOwner(name)) { "Refusing existing session owner: $name" }
        }
        val directory = Files.createTempDirectory(runtime, "kons-session-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val processes = SessionProcesses(directory)
        val shutdown = Thread(processes::close, "kons-session-shutdown")
        Runtime.getRuntime().addShutdownHook(shutdown)
        try {
            environment["KONS_SESSION_READY_FILE"] = processes.readyFile.toString()
            val compositor = processes.start(executable, environment)
            awaitSessionReady("Compositor service readiness", listOf(compositor)) { Files.isRegularFile(processes.readyFile) }
            val socket = Regex("([A-Za-z0-9_.-]+)\n").matchEntire(Files.readString(processes.readyFile))?.groupValues?.get(1)
            check(socket != null && socket != "." && socket != "..") { "Invalid compositor readiness socket name" }
            val mode = Files.getAttribute(runtime.resolve(socket), "unix:mode") as Int
            check(mode and 0xf000 == 0xc000) { "Published Wayland socket does not exist" }
            val activationEnvironment = mapOf(
                "WAYLAND_DISPLAY" to socket,
                "XDG_CURRENT_DESKTOP" to "Kons",
                "XDG_DATA_DIRS" to environment.getValue("XDG_DATA_DIRS"),
                "DISPLAY" to "",
            )
            bus.callBlocking(BrokerName, BrokerPath, BrokerName, "UpdateActivationEnvironment", "a{ss}", listOf(activationEnvironment)).close()
            check(!bus.nameHasOwner(FrontendName)) { "A portal frontend appeared during compositor startup" }
            environment.putAll(activationEnvironment)
            environment.remove("DISPLAY")
            environment.remove("KONS_SESSION_READY_FILE")
            val portal = processes.start(frontend, environment)
            awaitSessionReady("Portal frontend readiness", listOf(compositor, portal)) {
                val owner = bus.getNameOwner(FrontendName) ?: return@awaitSessionReady false
                val pid = bus.callBlocking(BrokerName, BrokerPath, BrokerName, "GetConnectionUnixProcessID", "s", listOf(owner)).use {
                    (it.values.single() as Number).toLong()
                }
                check(pid == portal.pid()) { "Portal frontend ownership belongs to another process" }
                true
            }
            println("KONS_SESSION_READY=$socket")
            val exited = CompletableFuture.anyOf(compositor.onExit(), portal.onExit()).join() as Process
            exited.exitValue()
        } finally {
            try {
                processes.close()
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown)
                } catch (_: IllegalStateException) {
                    // JVM termination is already draining the same owned processes.
                }
            }
        }
    }
}

private fun portalExecutable(path: String): Path {
    for (directory in path.split(':')) {
        val candidate = Path.of(directory.ifEmpty { "." }).resolve("xdg-desktop-portal")
        if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate.toAbsolutePath()
    }
    for (candidate in listOf(Path.of("/usr/libexec/xdg-desktop-portal"), Path.of("/usr/lib/xdg-desktop-portal"))) {
        if (Files.isExecutable(candidate)) return candidate
    }
    error("The official xdg-desktop-portal frontend is required")
}

private fun awaitSessionReady(label: String, processes: List<Process>, ready: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (true) {
        check(processes.all(Process::isAlive)) { "$label failed: an owned process exited" }
        if (ready()) return
        check(System.nanoTime() < deadline) { "$label timed out after 30 seconds" }
        Thread.sleep(50)
    }
}

/** Serializes launch against JVM shutdown so a child cannot escape the cleanup snapshot. */
private class SessionProcesses(private val directory: Path) : AutoCloseable {
    val readyFile: Path = directory.resolve("ready")
    private val children = ArrayList<Process>(2)
    private var closed = false

    @Synchronized
    fun start(executable: Path, environment: Map<String, String>): Process {
        check(!closed) { "Session is stopping" }
        return ProcessBuilder(executable.toString()).apply {
            environment().clear()
            environment().putAll(environment)
            inheritIO()
        }.start().also(children::add)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            for (child in children.asReversed()) child.destroy()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            for (child in children.asReversed()) {
                if (!child.waitFor((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)) {
                    child.destroyForcibly()
                    child.waitFor()
                }
            }
        } catch (interrupted: InterruptedException) {
            for (child in children) if (child.isAlive) child.destroyForcibly()
            Thread.currentThread().interrupt()
            throw interrupted
        } finally {
            Files.deleteIfExists(readyFile)
            Files.deleteIfExists(directory)
        }
    }
}

private const val BrokerName = "org.freedesktop.DBus"
private const val BrokerPath = "/org/freedesktop/DBus"
private const val FrontendName = "org.freedesktop.portal.Desktop"
