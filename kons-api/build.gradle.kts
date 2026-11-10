plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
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
        }
    }
}

dependencies {
    api(libs.compose.runtime)
    api(libs.compose.ui)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.core)

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}
