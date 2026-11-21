import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.testing.Test
import java.nio.file.Path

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
    jvmToolchain(25)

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

application {
    mainClass = "uk.yurin.kons.MainKt"
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        "-Djava.awt.headless=true",
    )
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
tasks.withType<Test>().configureEach {
    dependsOn(":fcitx5:stageFcitxRuntime")
    inputs.dir(fcitxRuntime)
    systemProperty("kons.fcitx.home", fcitxRuntime.get().asFile.absolutePath)
}
tasks.named<JavaExec>("run") {
    dependsOn(":fcitx5:stageFcitxRuntime")
    systemProperty("kons.fcitx.home", fcitxRuntime.get().asFile.absolutePath)
}
distributions {
    main {
        contents {
            from(fcitxRuntime) {
                into("libexec/kons-fcitx5")
            }
            from(rootProject.files("LICENSE", "THIRD_PARTY_NOTICES")) {
                into("share/licenses/kons")
            }
            from(fcitxSourcesArchive) {
                into("share/kons/source")
            }
        }
    }
}
for (taskName in listOf("installDist", "distZip", "distTar")) {
    tasks.named(taskName) {
        dependsOn(":fcitx5:stageFcitxRuntime", ":fcitx5:sourceDist")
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
}
