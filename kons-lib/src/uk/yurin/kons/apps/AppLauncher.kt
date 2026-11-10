package uk.yurin.kons.apps

import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Starts desktop applications.
 *
 * [configureEnvironment] runs on the child environment after it is inherited
 * from this process, so each consumer decides its own Wayland socket and
 * whether an X11 fallback must be removed.
 */
class AppLauncher(
    private val dirs: XdgDirs = XdgDirs(),
    private val configureEnvironment: (MutableMap<String, String>) -> Unit = {},
) {
    /** Command for [app]: expanded Exec, wrapped in a terminal when `Terminal=true`. */
    fun command(app: DesktopApp): List<String> {
        val args = DesktopEntries.expandFieldCodes(DesktopEntries.tokenizeExec(app.exec), app)
        require(args.isNotEmpty()) { "Exec of ${app.id} is empty after field-code expansion" }
        if (!app.terminal) return args
        val terminal = terminalCommand() ?: error("No terminal emulator found for ${app.name}")
        return terminal + args
    }

    internal fun buildProcess(app: DesktopApp): ProcessBuilder {
        val builder = ProcessBuilder(command(app))
        configureEnvironment(builder.environment())
        app.workingDirectory?.let(java.nio.file.Path::of)?.takeIf { it.isDirectory() }
            ?.let { builder.directory(it.toFile()) }
        // Merged stderr→stdout stays a pipe: launch() reads it for a failure
        // reason and drains it afterwards so the child never blocks.
        builder.redirectErrorStream(true)
        return builder
    }

    /**
     * Starts [app] detached from the compositor. Its merged output is read only
     * to report a start failure: a client that exits non-zero within
     * [EarlyExitMillis] (missing library, bad argument) is reported instead of
     * silently vanishing.
     */
    suspend fun launch(app: DesktopApp): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val process = buildProcess(app).start()
            val output = process.inputStream
            // A blocking Process.waitFor() is not cancellable, so the timeout must
            // be the timed overload; otherwise this would hang until the client exits.
            val exited = process.waitFor(EarlyExitMillis, TimeUnit.MILLISECONDS)
            if (!exited) {
                // Still running: keep draining so the child never blocks on a full pipe.
                drainInBackground(output)
                return@runCatching
            }
            val status = process.exitValue()
            if (status != 0) {
                val reason = runCatching { output.bufferedReader().readText().trim().lines().lastOrNull() }.getOrNull()
                error(reason?.takeIf { it.isNotEmpty() } ?: "exited with status $status")
            }
        }
    }

    private fun drainInBackground(stream: java.io.InputStream) {
        Thread({ runCatching { stream.copyTo(java.io.OutputStream.nullOutputStream()) } }, "kons-launch-drain").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Prefix that runs a command in a terminal: `$TERMINAL -e`, else the first
     * installed known emulator with its own "execute" convention.
     */
    internal fun terminalCommand(): List<String>? {
        dirs["TERMINAL"]?.takeIf { it.isNotBlank() }?.let { return listOf(it, "-e") }
        for ((program, prefix) in KnownTerminals) {
            if (onPath(program)) return listOf(program) + prefix
        }
        return null
    }

    private fun onPath(program: String) =
        dirs.pathDirs.any { it.resolve(program).let { p -> p.isRegularFile() && p.isExecutable() } }

    private companion object {
        /** A client still running after this window counts as started. */
        const val EarlyExitMillis = 1_500L

        val KnownTerminals = listOf(
            "foot" to emptyList(),
            "kitty" to emptyList(),
            "konsole" to listOf("-e"),
            "alacritty" to listOf("-e"),
            "wezterm" to listOf("start", "--"),
            "gnome-terminal" to listOf("--"),
            "xterm" to listOf("-e"),
        )
    }
}
