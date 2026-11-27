package uk.yurin.kons

import App
import com.joelromanpr.commandline.ktx.Parser
import com.joelromanpr.commandline.ktx.annotations.Application
import com.joelromanpr.commandline.ktx.annotations.Option
import com.joelromanpr.commandline.ktx.annotations.OptionGroup
import com.joelromanpr.commandline.ktx.core.ParserResult
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import uk.yurin.kons.portal.control.activateRunningKonsPortal
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.runAotTraining
import uk.yurin.kons.shell.runtime.session.runDesktopSession

fun main(args: Array<String>) {
    val parser = Parser.Default
    val options = when (val parsed = parser.parseArguments<KonsOptions>(args)) {
        is ParserResult.Parsed -> parsed.value
        is ParserResult.NotParsed -> {
            parsed.errors.forEach { System.err.println(it.message) }
            System.err.println("Use --help for usage.")
            exitProcess(2)
        }
    }
    when {
        options.help -> println(parser.generateHelpText<KonsOptions>())
        options.session -> {
            val status = try {
                runDesktopSession()
            } catch (error: Exception) {
                System.err.println("Kons session failed: ${error.message}")
                1
            }
            exitProcess(status)
        }
        options.activatePortal -> {
            val result = runBlocking { activateRunningKonsPortal() }
            result.exceptionOrNull()?.let { error ->
                System.err.println("Kons portal activation failed: ${error.message}")
                exitProcess(1)
            }
        }
        options.aotTrain -> runAotTraining()
        else -> runCompose { App(ShellPreview.fromEnvironment()) }
    }
}

@Application(name = "kons-shell", version = "", description = "Wayland compositor and desktop session")
@OptionGroup(name = "mode", helpText = "Choose at most one startup mode; no mode starts the compositor directly.")
internal data class KonsOptions(
    @Option(longName = "session", group = "mode", helpText = "Start the installed desktop session and portal frontend.")
    var session: Boolean = false,
    @Option(longName = "activate-portal", group = "mode", helpText = "Activate the portal backend in an existing Kons process.")
    var activatePortal: Boolean = false,
    @Option(longName = "aot-train", group = "mode", helpText = "Run a short headless training cycle and exit cleanly for JVM AOTCache generation.")
    var aotTrain: Boolean = false,
    @Option(shortName = 'h', longName = "help", helpText = "Show command-line usage.")
    var help: Boolean = false,
)
