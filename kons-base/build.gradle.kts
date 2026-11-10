plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    `java-library`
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
