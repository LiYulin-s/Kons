import org.gradle.api.tasks.SourceSetContainer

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
    implementation(project(":kons-api"))
    implementation(project(":kons-base"))
    implementation(project(":kons-lib"))
    implementation(libs.compose.runtime)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(compose.components.resources)
    implementation(libs.logback.classic)
    implementation(libs.materialkolor.material3)
    implementation(libs.materialkolor.palette)
    implementation(libs.navigation3.ui)
    implementation(libs.navigation3.runtime)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}
