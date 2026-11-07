import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.gradle.api.tasks.bundling.Jar
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

group = "uk.yurin.skiko"
version = "0.150.2-kons.1"

kotlin {
    jvmToolchain(25)

    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
        // The Skia bindings use the internal interop marker for their raw
        // pointer entry points.
        freeCompilerArgs.add("-opt-in=org.jetbrains.skiko.InternalSkikoApi")
    }

    sourceSets {
        getByName("main") {
            kotlin.srcDirs("src/jvmMain/kotlin", "src/wlrootsMain/kotlin")
        }
    }
}

dependencies {
    // Public API exposes Kotlin, coroutine and native compositor-core types.
    api(kotlin("stdlib"))
    api(libs.kotlinx.coroutines.core)
    api(project(":wlroots"))

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// ---------------------------------------------------------------------------
// Pinned Skia native SDK
// ---------------------------------------------------------------------------

val skiaRelease = "m150-1f14f1166a"
val skiaArchiveName = "Skia-$skiaRelease-linux-Release-x64.zip"
val skiaUrl = "https://github.com/JetBrains/skia/releases/download/$skiaRelease/$skiaArchiveName"
val skiaSha256 = "19bbab6a96472afd2a4cc97614ef8a6e9e26eb8e2bcb78d7f825c07d7dc1cfa9"

val cachedSkiaArchive = layout.projectDirectory.file("dependencies/skia/$skiaRelease/$skiaArchiveName")
val skiaRoot = layout.buildDirectory.dir("skia/$skiaRelease/Skia-$skiaRelease-linux-Release-x64")
val nativeBuildDir = layout.buildDirectory.dir("native-cmake")
val nativeLibrary = layout.buildDirectory.file("native/libskiko-linux-x64.so")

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

val prepareSkia by tasks.registering {
    group = "native"
    description = "Extracts the pinned JetBrains Skia $skiaRelease Linux x64 SDK."

    inputs.property("skiaSha256", skiaSha256)
    outputs.dir(skiaRoot)

    doLast {
        val outputDir = skiaRoot.get().asFile
        val expectedLibrary = outputDir.resolve("out/Release-linux-x64/libskia.a")

        val archive = cachedSkiaArchive.asFile
        val sourceArchive = if (archive.exists()) {
            archive
        } else {
            val downloadDir = project.layout.buildDirectory.dir("downloads").get().asFile
            downloadDir.mkdirs()
            val downloaded = downloadDir.resolve(skiaArchiveName)
            if (!downloaded.exists()) {
                logger.lifecycle("Downloading $skiaUrl")
                URI(skiaUrl).toURL().openStream().use { input ->
                    Files.copy(input, downloaded.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            downloaded
        }

        val actualSha = sha256(sourceArchive)
        require(actualSha == skiaSha256) {
            "Skia archive SHA-256 mismatch: expected $skiaSha256, got $actualSha for $sourceArchive"
        }

        outputDir.mkdirs()
        project.sync {
            from(project.zipTree(sourceArchive))
            into(outputDir)
        }
        require(expectedLibrary.exists()) {
            "Skia extraction did not produce $expectedLibrary"
        }
    }
}

val configureSkikoNative by tasks.registering(Exec::class) {
    group = "native"
    description = "Configures the Skia JNI library with CMake/Ninja."

    dependsOn(prepareSkia)
    val sourceDir = project.layout.projectDirectory.dir("src/jvmMain/cpp").asFile
    val buildDir = nativeBuildDir.get().asFile
    val outputDir = nativeLibrary.get().asFile.parentFile
    val javaHome = project.javaToolchains
        .launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
        .get()
        .metadata
        .installationPath
        .asFile
        .absolutePath

    inputs.dir(sourceDir)
    inputs.dir(skiaRoot)
    inputs.property("javaHome", javaHome)
    outputs.file(nativeBuildDir.map { it.file("build.ninja") })

    doFirst {
        buildDir.mkdirs()
        outputDir.mkdirs()
    }

    commandLine(
        "cmake",
        "-S", sourceDir.absolutePath,
        "-B", buildDir.absolutePath,
        "-G", "Ninja",
        "-DCMAKE_BUILD_TYPE=Release",
        "-DCMAKE_CXX_COMPILER=g++",
        "-DSKIA_DIR=${skiaRoot.get().asFile.absolutePath}",
        "-DJAVA_HOME=$javaHome",
        "-DSKIKO_OUTPUT_DIR=${outputDir.absolutePath}",
    )
}

val compileSkikoNative by tasks.registering(Exec::class) {
    group = "native"
    description = "Compiles and links libskiko-linux-x64.so from the checked-in JNI sources."

    dependsOn(configureSkikoNative)
    val sourceDir = project.layout.projectDirectory.dir("src/jvmMain/cpp").asFile
    val buildDir = nativeBuildDir.get().asFile

    inputs.dir(sourceDir)
    inputs.dir(skiaRoot)
    outputs.file(nativeLibrary)

    commandLine(
        "cmake",
        "--build", buildDir.absolutePath,
        "--target", "skiko-linux-x64",
        "--parallel", "4",
    )
}

tasks.processResources {
    dependsOn(compileSkikoNative)
    from(nativeLibrary) {
        into("META-INF/native/linux-x64")
    }
}

tasks.named<Jar>("jar") {
    dependsOn(compileSkikoNative)
    manifest {
        attributes(
            "Implementation-Title" to "skiko",
            "Implementation-Version" to project.version,
        )
    }
}
