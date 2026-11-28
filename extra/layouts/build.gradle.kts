plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(27)
    sourceSets {
        getByName("main") {
            kotlin.srcDir("src")
            kotlin.exclude("test/**")
        }
        getByName("test") {
            kotlin.srcDir("test")
        }
    }
}

sourceSets {
    named("main") {
        resources.srcDir("resources")
    }
}

dependencies {
    compileOnly(project(":kons-api"))
    compileOnly(libs.compose.foundation)
    compileOnly(libs.compose.material3)

    testImplementation(project(":kons-api"))
    testImplementation(libs.compose.foundation)
    testImplementation(libs.compose.material3)
    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.jar {
    archiveBaseName.set("kons-extra-layouts")
    manifest {
        attributes(
            "Kons-Plugin-Id" to "uk.yurin.kons.extra.layouts",
            "Kons-Plugin-Name" to "Extra Layouts",
            "Kons-Plugin-Version" to "1.1.0",
            "Kons-Plugin-Description" to "Adds full-featured Monocle (with deck peek & stack navigation) and Centered Master tiling layouts.",
            "Kons-Plugin-Author" to "Kons Extra",
            "Kons-Plugin-Api-Version" to "1",
        )
    }
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}
