import groovy.json.JsonSlurper
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.gradle.api.GradleException
import org.gradle.api.tasks.bundling.Jar
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    // The plugin owns the jextract toolchain: it selects the jextract release
    // matching the Java toolchain, downloads it from the official distribution
    // (with the plugin's bundled checksums) into .gradle/jextract, caches it,
    // and wires the generated sources into the main source set.
    id("de.infolektuell.jextract") version "1.5.0"
}

group = "uk.yurin.wlroots"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(27))
    }
}

kotlin {
    jvmToolchain(27)

    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_26)
    }
}

dependencies {
    // The compositor dispatcher/event bridge is part of the binding's public
    // surface; consumers therefore need these types transitively. No Skia or
    // Compose dependency belongs here.
    api(kotlin("stdlib"))
    api(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// ---------------------------------------------------------------------------
// Pinned private wlroots build (Meson/Ninja)
// ---------------------------------------------------------------------------

@Suppress("UNCHECKED_CAST")
val wlrootsLock = (JsonSlurper().parse(file("sources.lock.json")) as Map<String, Any>)["wlroots"] as Map<String, Any>
val wlrootsCommit = wlrootsLock.getValue("commit") as String
val wlrootsArchiveUrl = wlrootsLock.getValue("archiveUrl") as String
val wlrootsSha256 = wlrootsLock.getValue("sha256") as String
val wlrootsSoname = wlrootsLock.getValue("soname") as String
val wlrootsIncludeSubdir = wlrootsLock.getValue("includeSubdir") as String
val wlrootsArchiveName = "wlroots-$wlrootsCommit.tar.gz"

val externalWlrootsSourceDir = providers.gradleProperty("wlrootsSourceDir").orNull
val wlrootsNativeJobs = providers.gradleProperty("wlrootsNativeJobs")
    .orElse(Runtime.getRuntime().availableProcessors().coerceIn(1, 8).toString())

val cachedWlrootsArchive = layout.projectDirectory.file("dependencies/wlroots/$wlrootsArchiveName")
val wlrootsDownloadsDir = layout.buildDirectory.dir("downloads")
val extractedWlrootsSourceDir = layout.buildDirectory.dir("sources/wlroots-$wlrootsCommit")
val wlrootsSourceDir = if (externalWlrootsSourceDir != null) {
    layout.dir(providers.provider { File(externalWlrootsSourceDir).canonicalFile })
} else {
    extractedWlrootsSourceDir
}
val wlrootsMesonBuildDir = layout.buildDirectory.dir("native-meson")
val wlrootsPrefix = layout.buildDirectory.dir("prefix")
val wlrootsLibrary = wlrootsPrefix.map { it.file("lib/$wlrootsSoname") }
val wlrootsIncludeDir = wlrootsPrefix.map { it.dir("include/$wlrootsIncludeSubdir") }
val wlrootsLicenseFile = wlrootsPrefix.map { it.file("share/licenses/wlroots/LICENSE") }

fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 20)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

fun runNativeCommand(vararg command: String, workDir: File? = null) {
    val process = ProcessBuilder(*command)
        .apply {
            if (workDir != null) directory(workDir)
            // Keep outer packaging DESTDIR from redirecting private meson install prefixes.
            environment().remove("DESTDIR")
        }
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().readText()
    val exit = process.waitFor()
    if (exit != 0) {
        throw GradleException(
            "Command failed (exit $exit): ${command.joinToString(" ")}\n$output"
        )
    }
}

val prepareWlrootsSource = tasks.register("prepareWlrootsSource") {
    group = "native"
    description = "Fetches and verifies the pinned wlroots source archive."
    inputs.file(layout.projectDirectory.file("sources.lock.json"))
    inputs.property("externalSourceDir", externalWlrootsSourceDir ?: "")
    outputs.dir(wlrootsSourceDir)

    doLast {
        if (externalWlrootsSourceDir != null) {
            val dir = wlrootsSourceDir.get().asFile
            require(dir.resolve("meson.build").isFile) {
                "wlrootsSourceDir does not contain meson.build: $dir"
            }
            return@doLast
        }

        val localCache = cachedWlrootsArchive.asFile
        val archive = if (localCache.isFile) {
            localCache
        } else {
            val downloadDir = wlrootsDownloadsDir.get().asFile
            downloadDir.mkdirs()
            val target = downloadDir.resolve(wlrootsArchiveName)
            if (!target.isFile) {
                logger.lifecycle("Downloading $wlrootsArchiveUrl")
                val partial = downloadDir.resolve("$wlrootsArchiveName.part")
                URI(wlrootsArchiveUrl).toURL().openStream().use { input ->
                    Files.copy(input, partial.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            target
        }

        val actualSha = sha256(archive)
        require(actualSha == wlrootsSha256) {
            "wlroots archive SHA-256 mismatch: expected $wlrootsSha256, got $actualSha for $archive"
        }

        val extractRoot = layout.buildDirectory.dir("sources").get().asFile
        val outputDir = extractedWlrootsSourceDir.get().asFile
        outputDir.deleteRecursively()
        extractRoot.mkdirs()
        runNativeCommand("tar", "-xzf", archive.absolutePath, "-C", extractRoot.absolutePath)
        require(outputDir.resolve("meson.build").isFile) {
            "Extracting $archive did not produce ${outputDir.resolve("meson.build")}"
        }
    }
}

val wlrootsMesonOptions = listOf(
    "--buildtype=release",
    "--libdir=lib",
    "--wrap-mode=nodownload",
    "-Dbackends=drm,libinput",
    "-Drenderers=gles2",
    "-Dallocators=gbm,udmabuf",
    "-Dsession=enabled",
    "-Dxwayland=disabled",
    "-Dxcb-errors=disabled",
    "-Dcolor-management=disabled",
    "-Dlibliftoff=auto",
    "-Dexamples=false",
    "-Dtests=false",
    "-Dwerror=false",
)

val configureWlrootsNative = tasks.register("configureWlrootsNative") {
    group = "native"
    description = "Configures the pinned private wlroots build with Meson."
    dependsOn(prepareWlrootsSource)
    inputs.file(layout.projectDirectory.file("sources.lock.json"))
    inputs.dir(wlrootsSourceDir)
    inputs.property("mesonOptions", wlrootsMesonOptions)
    inputs.property("prefix", wlrootsPrefix.map { it.asFile.absolutePath })
    outputs.file(wlrootsMesonBuildDir.map { it.file("build.ninja") })

    doLast {
        val buildDir = wlrootsMesonBuildDir.get().asFile
        val sourceDir = wlrootsSourceDir.get().asFile
        val prefixDir = wlrootsPrefix.get().asFile
        buildDir.deleteRecursively()
        val command = buildList {
            add("meson")
            add("setup")
            add(buildDir.absolutePath)
            add(sourceDir.absolutePath)
            add("--prefix=${prefixDir.absolutePath}")
            addAll(wlrootsMesonOptions)
        }
        runNativeCommand(*command.toTypedArray())
    }
}

val compileWlrootsNative = tasks.register("compileWlrootsNative") {
    group = "native"
    description = "Compiles and installs the private libwlroots-0.21.so and headers into wlroots/build/prefix."
    dependsOn(configureWlrootsNative)
    inputs.file(wlrootsMesonBuildDir.map { it.file("build.ninja") })
    inputs.dir(wlrootsSourceDir)
    inputs.property("nativeJobs", wlrootsNativeJobs)
    outputs.file(wlrootsLibrary)
    outputs.dir(wlrootsIncludeDir)
    outputs.file(wlrootsLicenseFile)

    doLast {
        val buildDir = wlrootsMesonBuildDir.get().asFile
        val prefixDir = wlrootsPrefix.get().asFile
        prefixDir.deleteRecursively()
        runNativeCommand("meson", "compile", "-C", buildDir.absolutePath, "-j", wlrootsNativeJobs.get())
        runNativeCommand("meson", "install", "-C", buildDir.absolutePath, "--no-rebuild")

        val sourceLicense = wlrootsSourceDir.get().asFile.resolve("LICENSE")
        require(sourceLicense.isFile) { "Missing upstream wlroots LICENSE at $sourceLicense" }
        val targetLicense = wlrootsLicenseFile.get().asFile
        targetLicense.parentFile.mkdirs()
        sourceLicense.copyTo(targetLicense, overwrite = true)

        require(wlrootsLibrary.get().asFile.isFile) {
            "Expected compiled wlroots library at ${wlrootsLibrary.get().asFile}"
        }
        require(wlrootsIncludeDir.get().asFile.resolve("wlr/version.h").isFile) {
            "Expected installed wlroots headers in ${wlrootsIncludeDir.get().asFile}"
        }
    }
}

// ---------------------------------------------------------------------------
// jextract direct-FFM bindings
// ---------------------------------------------------------------------------

// System pkg-config provides Wayland/EGL/GLES2/xkbcommon/pixman/libdrm include
// directories; wlroots headers always come from this module's private build.
val systemIncludes = providers.exec {
    commandLine(
        "pkg-config",
        "--cflags",
        "wayland-server",
        "xkbcommon",
        "egl",
        "glesv2",
        "pixman-1",
        "libdrm",
        "libinput",
    )
}.standardOutput.asText.map { cflags ->
    cflags.split(Regex("\\s+"))
        .filter { it.startsWith("-I") }
        .distinct()
        .map { flag -> layout.dir(providers.provider { File(flag.removePrefix("-I")) }).get() }
}

val wlrootsIncludes = wlrootsIncludeDir.zip(systemIncludes) { ownInclude, sysIncludes ->
    listOf(ownInclude) + sysIncludes
}

// The jextract 1.5.0 plugin bundles releases up to jextract 25 and falls back
// to 22 for any toolchain version other than 25; pin it to 25 (standard FFM).
jextract.installation.javaLanguageVersion.set(JavaLanguageVersion.of(25))

jextract.libraries {
    val wlroots = register("wlroots") {
        header = layout.projectDirectory.file("src/main/c/wlroots.h")
        headerClassName = "WlrootsNative"
        targetPackage = "uk.yurin.wlroots.ffm.generated"

        // System Wayland/GLES/xkbcommon/pixman/libc sonames are listed in the
        // curated arg file; libwlroots-0.21.so is bundled in this JAR and
        // loaded via WlrootsLibrary.load() -> SymbolLookup.loaderLookup().
        libraries.set(emptyList<String>())
        useSystemLoadLibrary.set(false)

        includes.set(wlrootsIncludes)
        definedMacros.add("WLR_USE_UNSTABLE")
        whitelist {
            argFile = layout.projectDirectory.file("src/main/c/jextract.args")
        }
    }

    sourceSets.main {
        jextract.libraries.addLater(wlroots)
    }
}

tasks.named("generateWlrootsBindings") {
    group = "build"
    description =
        "Generates direct-FFM bindings from the private wlroots build and installed Wayland, xkbcommon, EGL/GLES2, pixman and libc headers."
    dependsOn(compileWlrootsNative)
}

// Kotlin helpers and native core import generated Java, so both compilers must
// wait for the generation task rather than only JavaCompile.
tasks.named("compileKotlin") {
    dependsOn(tasks.named("generateWlrootsBindings"))
}
tasks.named("compileJava") {
    dependsOn(tasks.named("generateWlrootsBindings"))
}

tasks.processResources {
    dependsOn(compileWlrootsNative)
    from(wlrootsLibrary) {
        into("META-INF/native/linux-x64")
    }
}

tasks.named<Jar>("jar") {
    dependsOn(compileWlrootsNative)
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
