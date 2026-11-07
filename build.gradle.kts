import org.gradle.api.tasks.testing.Test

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
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
}
