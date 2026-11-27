import org.gradle.api.GradleException
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.application.CreateStartScripts
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.process.CommandLineArgumentProvider
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.jetbrains.compose)
    application
}

// Compose Multiplatform resources (kotlinlang.org/docs/multiplatform/compose-multiplatform-resources-setup.html).
// Material Symbols (Rounded, 24px) are vendored as Android vector drawables in
// composeResources/drawable, with Android resource references removed as the
// library requires. Accessors: uk.yurin.kons.resources.Res.drawable.*
compose.resources {
    packageOfResClass = "uk.yurin.kons.resources"
    customDirectory(
        sourceSetName = "main",
        directoryProvider = provider { layout.projectDirectory.dir("composeResources") },
    )
}

kotlin {
    jvmToolchain(27)

    sourceSets {
        getByName("main") {
            kotlin.srcDir("src")
            kotlin.exclude("test/**")
        }
        getByName("test") {
            kotlin.srcDir("test")
            kotlin.srcDir("src/test")
            // Offscreen Compose uses a deterministic test-only UI dispatcher.
            kotlin.srcDir("../kons-base/test/org")
        }
    }
}

extensions.getByType<SourceSetContainer>().named("main").configure {
    resources.srcDir("resources")
}

val konsRuntimeJvmArgs = listOf(
    "-XX:+UseG1GC",
    "-Xmx512m",
    "--enable-native-access=ALL-UNNAMED",
    "-Djava.awt.headless=true",
)

application {
    mainClass = "uk.yurin.kons.MainKt"
    applicationDefaultJvmArgs = konsRuntimeJvmArgs
}

dependencies {
    implementation(project(":ime"))
    implementation(project(":fcitx5"))
    implementation(project(":kons-api"))
    implementation(project(":kons-base"))
    implementation(project(":kons-lib"))
    implementation(libs.compose.runtime)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(compose.components.resources)
    implementation(libs.logback.classic)
    implementation(libs.commandline.ktx)
    implementation(libs.materialkolor.material3)
    implementation(libs.materialkolor.palette)
    implementation(libs.navigation3.ui)
    implementation(libs.navigation3.runtime)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.datastore.core)
    testImplementation(libs.datastore.preferences.core)
    testImplementation(libs.dbus.java.core)
    testImplementation(libs.ktor.client.mock)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}

// The helper is a private native distribution, never a system Fcitx daemon.
// Development JVMs use an explicit prefix; installed JVMs resolve libexec next
// to their JAR directory, so no build-machine path enters the launcher scripts.
val fcitxRuntime = project(":fcitx5").layout.buildDirectory.dir("runtime")
val fcitxSourcesArchive = project(":fcitx5").layout.buildDirectory.file("distributions/kons-fcitx5-sources.tar.gz")
val wlrootsLicense = project(":wlroots").layout.buildDirectory.file("prefix/share/licenses/wlroots/LICENSE")
val extraPluginsDir = project(":extra").layout.buildDirectory.dir("staged-plugins")
val extraPluginsCert = project(":extra").layout.buildDirectory.file("dev-signing/dev-plugins.pem")
tasks.withType<Test>().configureEach {
    dependsOn(":fcitx5:stageFcitxRuntime", ":extra:stagePlugins")
    inputs.dir(fcitxRuntime)
    inputs.dir(extraPluginsDir)
    systemProperty("kons.fcitx.home", fcitxRuntime.get().asFile.absolutePath)
    systemProperty("kons.extra.plugins.dir", extraPluginsDir.get().asFile.absolutePath)
    systemProperty("kons.extra.plugins.cert", extraPluginsCert.get().asFile.absolutePath)
}
// OpenJDK 27 AOTCache (JEP 483/514/515/516):
// - Requires a JAR-only classpath (no class/resource directories) and matching
//   JAR order and modification times between training and execution.
// - Stage the runtime JARs once with their original source timestamps so one
//   trained archive serves `:kons-shell:run`, `installDist`, `distTar`,
//   `distZip`, and relocated `installPortal` prefixes.
val aotCacheEnabled = providers.gradleProperty("konsAotCache")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(true)
val javaLauncher27 = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(27))
}
val aotDir = layout.buildDirectory.dir("aot")
val aotLibsDir = aotDir.map { it.dir("lib") }
val aotCacheFile = aotDir.map { it.file("kons-shell.aot") }
val appJar = tasks.named<Jar>("jar")
val appRuntimeClasspath = configurations.named("runtimeClasspath")
val startScriptsTask = tasks.named<CreateStartScripts>("startScripts")

fun preserveJarTimestamps(sourceFiles: Iterable<File>, targetDir: Path) {
    for (source in sourceFiles) {
        val target = targetDir.resolve(source.name)
        if (source.isFile && Files.isRegularFile(target)) {
            Files.setLastModifiedTime(target, Files.getLastModifiedTime(source.toPath()))
        }
    }
}

val stageAotLibs = tasks.register<Sync>("stageAotLibs") {
    group = "build"
    description = "Stages the JAR-only runtime classpath with preserved timestamps for AOTCache training and execution."
    from(appJar)
    from(appRuntimeClasspath)
    into(aotLibsDir)
    doLast {
        preserveJarTimestamps(
            appJar.get().outputs.files.files + appRuntimeClasspath.get().files,
            aotLibsDir.get().asFile.toPath(),
        )
    }
}

val generateAotCache = tasks.register("generateAotCache") {
    group = "build"
    description = "Trains and creates the OpenJDK 27 AOTCache (kons-shell.aot) via a headless compositor run."
    onlyIf { aotCacheEnabled.get() }
    dependsOn(stageAotLibs, ":fcitx5:stageFcitxRuntime")
    inputs.dir(aotLibsDir)
    inputs.dir(fcitxRuntime)
    inputs.property("javaHome", javaLauncher27.map { it.metadata.installationPath.asFile.absolutePath })
    inputs.property("javaVersion", javaLauncher27.map { it.metadata.jvmVersion })
    inputs.property("runtimeJvmArgs", konsRuntimeJvmArgs)
    outputs.file(aotCacheFile)

    doLast {
        val output = aotCacheFile.get().asFile
        output.parentFile.mkdirs()
        output.delete()
        File("${output.absolutePath}.config").delete()

        val stagedDir = aotLibsDir.get().asFile
        val orderedJars = startScriptsTask.get().classpath!!.files.map { jar ->
            stagedDir.resolve(jar.name).also { staged ->
                check(staged.isFile) { "Expected staged JAR for AOT training: $staged" }
            }
        }
        val trainingHome = Files.createTempDirectory("kons-aot-train-")
        try {
            val configDir = Files.createDirectories(trainingHome.resolve("config"))
            val dataDir = Files.createDirectories(trainingHome.resolve("data"))
            val cacheDir = Files.createDirectories(trainingHome.resolve("cache"))
            val stateDir = Files.createDirectories(trainingHome.resolve("state"))
            val runtimeDir = Files.createDirectories(
                trainingHome.resolve("runtime"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )

            val javaBin = javaLauncher27.get().executablePath.asFile.absolutePath
            val command = buildList {
                add(javaBin)
                add("-XX:AOTCacheOutput=${output.absolutePath}")
                addAll(konsRuntimeJvmArgs)
                add("-Dkons.fcitx.home=${fcitxRuntime.get().asFile.absolutePath}")
                add("-classpath")
                add(orderedJars.joinToString(File.pathSeparator) { it.absolutePath })
                add("uk.yurin.kons.MainKt")
                add("--aot-train")
            }
            val processBuilder = ProcessBuilder(command).redirectErrorStream(true)
            val env = processBuilder.environment()
            for (key in listOf(
                "DISPLAY", "WAYLAND_DISPLAY", "WAYLAND_SOCKET",
                "DBUS_SESSION_BUS_ADDRESS", "DBUS_SESSION_BUS_PID",
                "DBUS_STARTER_ADDRESS", "DBUS_STARTER_BUS_TYPE",
                "KONS_PLUGIN_DIRS", "KONS_SHELL_PREVIEW", "KONS_SESSION_READY_FILE",
                "KONS_DISABLE_AOT_CACHE", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS",
            )) {
                env.remove(key)
            }
            env["WLR_BACKENDS"] = "headless"
            env["WLR_HEADLESS_OUTPUTS"] = "1"
            env["WLR_RENDERER"] = "gles2"
            env["XDG_CONFIG_HOME"] = configDir.toString()
            env["XDG_DATA_HOME"] = dataDir.toString()
            env["XDG_CACHE_HOME"] = cacheDir.toString()
            env["XDG_STATE_HOME"] = stateDir.toString()
            env["XDG_RUNTIME_DIR"] = runtimeDir.toString()

            val process = processBuilder.start()
            val log = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            if (exitCode != 0 || !output.isFile || output.length() == 0L) {
                output.delete()
                throw GradleException(
                    "OpenJDK AOTCache generation failed (exit $exitCode). " +
                        "Pass -PkonsAotCache=false to build without an AOT cache.\n$log"
                )
            }
            logger.lifecycle("Generated OpenJDK AOTCache: ${output.absolutePath} (${output.length() / (1024 * 1024)} MiB)")
        } finally {
            trainingHome.toFile().deleteRecursively()
        }
    }
}

startScriptsTask.configure {
    doLast {
        val script = unixScript
        val content = script.readText()
        val setMarker = "set -- \\\n        -classpath \"${'$'}CLASSPATH\" \\"
        val execMarker = """exec "${'$'}JAVACMD" "${'$'}@""""
        check(setMarker in content) { "Unexpected Gradle Unix start script classpath setup in $script" }
        check(execMarker in content) { "Unexpected Gradle Unix start script exec marker in $script" }
        val modeSnippet = """
            |# Inspect application mode before Gradle prepends JVM and classpath arguments.
            |KONS_AOT_SKIP=0
            |KONS_AOT_ALLOW_RETRAIN=1
            |for _kons_arg do
            |    case "${'$'}_kons_arg" in
            |        --aot-train) KONS_AOT_SKIP=1; KONS_AOT_ALLOW_RETRAIN=0 ;;
            |        -h|--help|--activate-portal) KONS_AOT_ALLOW_RETRAIN=0 ;;
            |    esac
            |done
            |
            |$setMarker
        """.trimMargin()
        val aotSnippet = """
            |# Resolve OpenJDK AOTCache, automatically retraining into ${'$'}{XDG_CACHE_HOME:-${'$'}HOME/.cache}/Kons/<hash> when stale or absent.
            |if [ -r "${'$'}APP_HOME/libexec/kons-aot.sh" ]; then
            |    . "${'$'}APP_HOME/libexec/kons-aot.sh"
            |elif [ -z "${'$'}{KONS_DISABLE_AOT_CACHE:-}" ] && [ "${'$'}{KONS_AOT_SKIP:-0}" != "1" ] && [ -f "${'$'}APP_HOME/lib/kons-shell.aot" ]; then
            |    case " ${'$'}DEFAULT_JVM_OPTS ${'$'}JAVA_OPTS ${'$'}KONS_SHELL_OPTS " in
            |        *"-XX:AOTCache"*|*"-XX:AOTCacheOutput"*|*"-XX:AOTMode=off"*|*"-XX:AOTMode=record"*|*"-XX:AOTMode=create"*) ;;
            |        *) set -- "-XX:AOTCache=${'$'}APP_HOME/lib/kons-shell.aot" "${'$'}@" ;;
            |    esac
            |fi
            |
            |$execMarker
        """.trimMargin()
        script.writeText(
            content
                .replace(setMarker, modeSnippet)
                .replace(execMarker, aotSnippet)
        )
    }
}

tasks.named<JavaExec>("run") {
    dependsOn(":fcitx5:stageFcitxRuntime", stageAotLibs)
    if (aotCacheEnabled.get()) {
        dependsOn(generateAotCache)
    }
    classpath = files(
        provider {
            val stagedDir = aotLibsDir.get().asFile
            startScriptsTask.get().classpath!!.files.map { stagedDir.resolve(it.name) }
        }
    )
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        val cache = aotCacheFile.get().asFile
        if (aotCacheEnabled.get() && System.getenv("KONS_DISABLE_AOT_CACHE").isNullOrEmpty() && cache.isFile) {
            listOf("-XX:AOTCache=${cache.absolutePath}")
        } else {
            emptyList()
        }
    })
    systemProperty("kons.fcitx.home", fcitxRuntime.get().asFile.absolutePath)
}
distributions {
    main {
        contents {
            if (aotCacheEnabled.get()) {
                from(generateAotCache) {
                    into("lib")
                }
            }
            from(fcitxRuntime) {
                into("libexec/kons-fcitx5")
            }
            from(rootProject.files("LICENSE", "THIRD_PARTY_NOTICES")) {
                into("share/licenses/kons")
            }
            from(wlrootsLicense) {
                into("share/licenses/kons")
                rename { "wlroots-LICENSE" }
            }
            from(fcitxSourcesArchive) {
                into("share/kons/source")
            }
        }
    }
}
for (taskName in listOf("installDist", "distZip", "distTar")) {
    tasks.named(taskName) {
        dependsOn(":wlroots:compileWlrootsNative", ":fcitx5:stageFcitxRuntime", ":fcitx5:sourceDist")
    }
}
for (taskName in listOf("distZip", "distTar")) {
    tasks.named<AbstractArchiveTask>(taskName) {
        // OpenJDK AOTCache validates classpath file modification times.
        isPreserveFileTimestamps = true
    }
}

val portalPrefix = providers.gradleProperty("portalPrefix").orElse("/usr/local").map {
    Path.of(it).normalize().also { prefix ->
        require(prefix.isAbsolute && '\n' !in it && '\r' !in it) {
            "portalPrefix must be an absolute path without line breaks"
        }
    }
}
val portalDestination = portalPrefix.zip(providers.environmentVariable("DESTDIR").orElse("")) { prefix, staging ->
    if (staging.isEmpty()) prefix else Path.of(staging).resolve(prefix.toString().removePrefix("/"))
}
val applicationInstall = tasks.named<Sync>("installDist")
applicationInstall.configure {
    dependsOn(stageAotLibs)
    doLast {
        preserveJarTimestamps(
            aotLibsDir.get().asFile.listFiles { file -> file.isFile }?.asList().orEmpty(),
            destinationDir.toPath().resolve("lib"),
        )
    }
}
tasks.register<Copy>("installPortal") {
    group = "distribution"
    description = "Copies the Kons distribution and desktop integration files into the installation prefix."
    dependsOn(applicationInstall)
    from(applicationInstall.map { it.destinationDir })
    into(portalDestination)
    exclude("bin/kons-shell.bat")
    inputs.property("portalPrefix", portalPrefix.map(Path::toString))
    filteringCharset = "UTF-8"
    filesMatching("share/dbus-1/services/org.freedesktop.impl.portal.desktop.kons.service") {
        val executable = portalPrefix.get().resolve("bin/kons-shell").toString()
            .replace("\\", "\\\\").replace("\"", "\\\"")
        filter { line -> line.replace("@KONS_EXEC@", "\"$executable\"") }
    }
    doLast {
        val sourceLib = applicationInstall.get().destinationDir.toPath().resolve("lib")
        preserveJarTimestamps(
            sourceLib.toFile().listFiles { file -> file.isFile && file.name != "kons-shell.aot" }?.asList().orEmpty(),
            portalDestination.get().resolve("lib"),
        )
    }
}
