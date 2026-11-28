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
    archiveBaseName.set("kons-extra-wallpapers")
    manifest {
        attributes(
            "Kons-Plugin-Id" to "uk.yurin.kons.extra.wallpapers",
            "Kons-Plugin-Name" to "Extra Wallpapers",
            "Kons-Plugin-Version" to "1.1.0",
            "Kons-Plugin-Description" to "Adds Gradient Studio procedural wallpapers and local folder Slideshow wallpaper with Monet accent extraction.",
            "Kons-Plugin-Author" to "Kons Extra",
            "Kons-Plugin-Api-Version" to "1",
        )
    }
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}
