// SPDX-License-Identifier: GPL-3.0-or-later
import groovy.json.JsonSlurper
import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar
import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
}

kotlin {
    jvmToolchain(27)
    sourceSets {
        getByName("main") {
            kotlin.srcDir("src")
            // The C++ helper sources are CMake inputs, never Kotlin/Java roots.
            kotlin.exclude("main/cpp/**", "test/**")
        }
        getByName("test") {
            kotlin.srcDir("test")
            kotlin.srcDir("src/test")
            // test/config holds the C++ helper tests built by CMake.
            kotlin.exclude("config/**")
        }
    }
}

dependencies {
    api(project(":ime"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

val nativeCmake = layout.buildDirectory.dir("native-cmake")
val nativeProjects = layout.buildDirectory.dir("native-projects")
val nativeSources = layout.buildDirectory.dir("sources")
val nativeDownloads = layout.buildDirectory.dir("downloads")
val nativePrefix = layout.buildDirectory.dir("prefix")
val nativeRuntime = layout.buildDirectory.dir("runtime")
val nativeJobs = providers.gradleProperty("fcitxNativeJobs").orElse("4")
val nativeInputs = files(
    "CMakeLists.txt",
    "sources.lock.json",
    "SOURCE",
    fileTree("cmake"),
    fileTree("patches"),
    fileTree("licenses"),
    fileTree("protocol"),
    fileTree("src/main/cpp"),
)
val sourceLock = JsonSlurper().parse(file("sources.lock.json")) as Map<*, *>
val dataArchives = (sourceLock["data"] as List<*>).map { entry ->
    (entry as Map<*, *>)["file"] as String
}

val configureFcitxNative by tasks.registering(Exec::class) {
    group = "native"
    description = "Configures the pinned, private Fcitx/LibIME/Chinese addon superbuild."
    inputs.files(nativeInputs)
    inputs.property("nativeJobs", nativeJobs)
    outputs.file(nativeCmake.map { it.file("build.ninja") })
    outputs.file(nativeCmake.map { it.file("StageRuntime.cmake") })

    commandLine(
        "cmake",
        "-S", projectDir.absolutePath,
        "-B", nativeCmake.get().asFile.absolutePath,
        "-G", "Ninja",
        "-DCMAKE_BUILD_TYPE=Release",
        "-DCMAKE_C_COMPILER=gcc",
        "-DCMAKE_CXX_COMPILER=g++",
        "-DKONS_SOURCE_ROOT=${nativeSources.get().asFile.absolutePath}",
        "-DKONS_DOWNLOAD_ROOT=${nativeDownloads.get().asFile.absolutePath}",
        "-DKONS_PROJECT_BUILD_ROOT=${nativeProjects.get().asFile.absolutePath}",
        "-DKONS_NATIVE_PREFIX=${nativePrefix.get().asFile.absolutePath}",
        "-DKONS_RUNTIME_PREFIX=${nativeRuntime.get().asFile.absolutePath}",
        "-DKONS_NATIVE_JOBS=${nativeJobs.get()}",
    )
}

val compileFcitxNative by tasks.registering(Exec::class) {
    group = "native"
    description = "Builds and privately installs the fixed native input-method dependency closure."
    dependsOn(configureFcitxNative)
    inputs.files(nativeInputs)
    inputs.files(fileTree(nativeSources) {
        exclude("**/.git/**", "**/.git")
    })
    inputs.property("nativeJobs", nativeJobs)
    outputs.dir(nativePrefix)

    // External projects build sequentially; each inner Ninja invocation has the
    // same bounded parallelism. No host installation or daemon is used.
    // Clear DESTDIR so packaging invocations such as `DESTDIR=... ./gradlew :kons-shell:installPortal`
    // never redirect the private internal prefix into the outer staging root.
    doFirst {
        environment.remove("DESTDIR")
    }
    commandLine("cmake", "--build", nativeCmake.get().asFile.absolutePath, "--parallel", nativeJobs.get())
}

val stageFcitxRuntime by tasks.registering(Exec::class) {
    group = "native"
    description = "Stages bin/lib/share, allowlisted addons, relocatable data and retained license notices."
    dependsOn(compileFcitxNative)
    inputs.dir(nativePrefix)
    inputs.files(nativeInputs)
    inputs.files(rootProject.file("LICENSE"), rootProject.file("THIRD_PARTY_NOTICES"))
    inputs.files(rootProject.file("skiko/LICENSE"), rootProject.file("skiko/NOTICE"))
    outputs.dir(nativeRuntime)

    // Calling the staging script directly avoids a second forced external build
    // after compileFcitxNative has completed.
    commandLine("cmake", "-P", nativeCmake.get().file("StageRuntime.cmake").asFile.absolutePath)
}

val sourceDist by tasks.registering(Tar::class) {
    group = "distribution"
    description = "Packages complete Kons/native corresponding sources and the original pinned data archives."
    dependsOn(stageFcitxRuntime)
    archiveFileName.set("kons-fcitx5-sources.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    compression = Compression.GZIP
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true

    from(rootProject.layout.projectDirectory) {
        into("Kons")
        include(
            "*.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat",
            "gradle/**", "LICENSE", "THIRD_PARTY_NOTICES", "README.md", ".gitignore",
            "tools/**", "kons-api/**", "kons-base/**", "kons-lib/**", "kons-shell/**",
            "ime/**",
            "wlroots/**", "skiko/**", "fcitx5/**",
        )
        exclude(
            "**/build/**", "**/.git/**", "**/.git", "**/.gradle/**", "**/.kotlin/**",
            "**/__pycache__/**", "**/*.pyc", "**/*.hprof", "skiko/dependencies/**",
        )
    }
    // Keep exact applied sources (including KenLM), not just upstream URLs.
    from(nativeSources) {
        into("Kons/fcitx5/build/sources")
        include("fcitx5/**", "libime/**", "chinese-addons/**")
        exclude("**/.git/**", "**/.git")
    }
    from(nativeDownloads) {
        into("Kons/fcitx5/build/downloads")
        include(dataArchives)
    }
    from(nativeRuntime.map { it.file("share/kons/fcitx5/system-dependencies.json") }) {
        into("Kons/fcitx5/build/metadata")
    }
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}

// Real helper contract tests use the same fully staged resources as the shell.
tasks.withType<Test>().configureEach {
    dependsOn(stageFcitxRuntime)
    inputs.dir(nativeRuntime)
    systemProperty("kons.fcitx.home", nativeRuntime.get().asFile.absolutePath)
}

tasks.named("assemble") {
    dependsOn(stageFcitxRuntime)
}
