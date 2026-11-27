import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.jetbrains.compose) apply false
}

// The JVM Skia bindings and wlroots backend are built from the source project.
// Redirect Compose's Skiko coordinates so no AWT/native runtime from Maven
// can replace or duplicate that backend on the runtime classpath.
val composeVersion = libs.versions.compose.asProvider().get()

allprojects {
    configurations.configureEach {
        resolutionStrategy {
            // The custom skiko backend is compiled against the Compose 1.12.1
            // ABI; MaterialKolor 6 declares foundation/ui 1.12.2. Keep the
            // renderer and the Compose artifacts on the same release.
            force(
                "org.jetbrains.compose.foundation:foundation:$composeVersion",
                "org.jetbrains.compose.ui:ui:$composeVersion",
            )
        }
        resolutionStrategy.dependencySubstitution {
            substitute(module("org.jetbrains.skiko:skiko"))
                .using(project(":skiko"))
            substitute(module("org.jetbrains.skiko:skiko-awt"))
                .using(project(":skiko"))
            substitute(module("org.jetbrains.skiko:skiko-awt-runtime"))
                .using(project(":skiko"))
            substitute(module("org.jetbrains.skiko:skiko-awt-runtime-linux-x64"))
                .using(project(":skiko"))
            // Compose 1.12's JetBrains runtime JARs are empty forwarders to
            // AndroidX, with identical filenames. Resolve the implementation
            // directly instead of packaging both or discarding duplicates.
            for (name in listOf("runtime", "runtime-desktop", "runtime-saveable", "runtime-saveable-desktop")) {
                substitute(module("org.jetbrains.compose.runtime:$name"))
                    .using(module("androidx.compose.runtime:$name:${libs.versions.compose.asProvider().get()}"))
            }
        }
    }
}

subprojects {
    // Kotlin 2.4.21 caps bytecode output at JVM 26 while compiling and running
    // on the JDK 27 toolchain; align KotlinCompile and JavaCompile to 26 across
    // all modules.
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_26)
    }
    tasks.withType<JavaCompile>().configureEach { options.release.set(26) }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
}
