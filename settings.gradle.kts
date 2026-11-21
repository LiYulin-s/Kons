pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://repo1.maven.org/maven2")
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        maven("https://repo1.maven.org/maven2")
        google()
    }
}

rootProject.name = "Kons"

include(":wlroots")
include(":skiko")
include(":ime")
include(":fcitx5")
include(":kons-api")
include(":kons-base")
include(":kons-lib")
include(":kons-shell")
