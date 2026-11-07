import java.io.File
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
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

kotlin {
    jvmToolchain(25)

    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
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

// pkg-config is the source of truth for the include search path, so the
// bindings work on another distro/prefix without editing the build script.
// The provider is resolved as a task input.
val wlrootsIncludes = providers.exec {
    commandLine(
        "pkg-config",
        "--cflags",
        "wlroots-0.21",
        "wayland-server",
        "xkbcommon",
        "egl",
        "glesv2",
        "pixman-1",
    )
}.standardOutput.asText.map { cflags ->
    cflags.split(Regex("\\s+"))
        .filter { it.startsWith("-I") }
        .map { flag -> layout.dir(providers.provider { File(flag.removePrefix("-I")) }).get() }
}


jextract.libraries {
    val wlroots = register("wlroots") {
        header = layout.projectDirectory.file("src/main/c/wlroots.h")
        headerClassName = "WlrootsNative"
        targetPackage = "uk.yurin.wlroots.ffm.generated"

        // The jar has no bundled native libraries; the generated header class
        // loads the exact system sonames listed in the curated arg file.
        // Leaving the plugin library stream empty avoids its system-loading
        // mode, which would map names through lib*.so (libc.so is a linker
        // script, not a loadable object).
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
        "Generates direct-FFM bindings from the installed wlroots, Wayland, xkbcommon, EGL/GLES2, pixman and libc headers."
}

// Kotlin helpers and native core import generated Java, so both compilers must
// wait for the generation task rather than only JavaCompile.
tasks.named("compileKotlin") {
    dependsOn(tasks.named("generateWlrootsBindings"))
}
tasks.named("compileJava") {
    dependsOn(tasks.named("generateWlrootsBindings"))
}
