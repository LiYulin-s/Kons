import java.io.File

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    `java-library`
    id("de.infolektuell.jextract") version "1.5.0"
}

kotlin {
    jvmToolchain(25)

    sourceSets {
        getByName("main") {
            kotlin.srcDir("src")
            // Test sources must never join the production compilation.
            kotlin.exclude("test/**")
        }
        getByName("test") {
            kotlin.srcDir("test")
            kotlin.srcDir("src/test")
        }
    }
}

dependencies {
    api(project(":ime"))

    api(project(":kons-api"))
    api(libs.compose.runtime)
    api(libs.compose.foundation)
    api(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.core)

    // Protocol/seat APIs are directly consumable without the Skia renderer.
    api(project(":wlroots"))
    api(project(":skiko"))

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}

val pipeWireIncludes = providers.exec {
    commandLine("pkg-config", "--cflags", "libpipewire-0.3", "libspa-0.2")
}.standardOutput.asText.map { cflags ->
    cflags.split(Regex("\\s+"))
        .filter { it.startsWith("-I") }
        .map { flag -> layout.dir(providers.provider { File(flag.removePrefix("-I")) }).get() }
}

jextract.libraries {
    val pipewire = register("pipewire") {
        header = layout.projectDirectory.file("src/main/c/pipewire.h")
        headerClassName = "PipeWireNative"
        targetPackage = "uk.yurin.kons.pipewire.generated"
        libraries.set(emptyList<String>())
        useSystemLoadLibrary.set(false)
        includes.set(pipeWireIncludes)
        whitelist {
            argFile = layout.projectDirectory.file("src/main/c/pipewire.args")
        }
    }
    sourceSets.main {
        jextract.libraries.addLater(pipewire)
    }
}

tasks.named("generatePipewireBindings") {
    group = "build"
    description = "Generates direct-FFM PipeWire and SPA bindings from the installed media headers."
}
tasks.named("compileKotlin") {
    dependsOn(tasks.named("generatePipewireBindings"))
}
tasks.named("compileJava") {
    dependsOn(tasks.named("generatePipewireBindings"))
}
