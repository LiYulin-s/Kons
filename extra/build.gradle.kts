import java.io.File
import java.nio.file.Files
import java.nio.file.Path

val pluginSubprojects = listOf(
    ":extra:appindicator",
    ":extra:layouts",
    ":extra:wallpapers",
    ":extra:launcher",
)

val customKeystore = providers.gradleProperty("konsPluginKeystore").orNull
val storePass = providers.gradleProperty("konsPluginStorePass").orElse("kons-dev-plugins")
val keyAlias = providers.gradleProperty("konsPluginKeyAlias").orElse("kons-extra-dev")
val keyPass = providers.gradleProperty("konsPluginKeyPass").orElse(storePass)

val devSigningDir = layout.buildDirectory.dir("dev-signing")
val devKeystoreFile = devSigningDir.map { it.file("dev-plugins.p12") }
val devCertPemFile = devSigningDir.map { it.file("dev-plugins.pem") }
val stagedPluginsDir = layout.buildDirectory.dir("staged-plugins")

fun jdkTool(name: String): String {
    val bin = File(System.getProperty("java.home"), "bin/$name")
    return if (bin.exists()) bin.absolutePath else name
}

fun runTool(vararg args: String) {
    val process = ProcessBuilder(*args).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val exit = process.waitFor()
    if (exit != 0) {
        throw GradleException("Command failed (exit $exit): ${args.joinToString(" ")}\n$output")
    }
}

val generateDevSigningKeystore = tasks.register("generateDevSigningKeystore") {
    group = "plugins"
    description = "Generates a local development PKCS12 signing keystore and exports its X.509 PEM certificate."
    onlyIf { customKeystore == null }
    outputs.files(devKeystoreFile, devCertPemFile)
    doLast {
        val keystore = devKeystoreFile.get().asFile
        val certPem = devCertPemFile.get().asFile
        keystore.parentFile.mkdirs()
        if (!keystore.exists()) {
            runTool(
                jdkTool("keytool"),
                "-genkeypair",
                "-alias", keyAlias.get(),
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-sigalg", "SHA256withRSA",
                "-validity", "3650",
                "-dname", "CN=Kons Extra Dev Plugins, O=Kons, C=GB",
                "-storetype", "PKCS12",
                "-keystore", keystore.absolutePath,
                "-storepass", storePass.get(),
                "-keypass", keyPass.get(),
            )
        }
        if (!certPem.exists()) {
            runTool(
                jdkTool("keytool"),
                "-exportcert",
                "-rfc",
                "-alias", keyAlias.get(),
                "-keystore", keystore.absolutePath,
                "-storepass", storePass.get(),
                "-file", certPem.absolutePath,
            )
        }
    }
}

val stagePlugins = tasks.register("stagePlugins") {
    group = "plugins"
    description = "Builds and signs all :extra plugin JARs into extra/build/staged-plugins."
    dependsOn(pluginSubprojects.map { "$it:jar" })
    if (customKeystore == null) {
        dependsOn(generateDevSigningKeystore)
    }
    val jarProviders = pluginSubprojects.map { path ->
        project(path).tasks.named<Jar>("jar").flatMap { it.archiveFile }
    }
    inputs.files(jarProviders)
    if (customKeystore != null) {
        inputs.file(customKeystore)
    } else {
        inputs.file(devKeystoreFile)
    }
    outputs.dir(stagedPluginsDir)

    doLast {
        val outDir = stagedPluginsDir.get().asFile
        outDir.deleteRecursively()
        outDir.mkdirs()
        val keystorePath = customKeystore ?: devKeystoreFile.get().asFile.absolutePath
        for (jarProvider in jarProviders) {
            val source = jarProvider.get().asFile
            val target = File(outDir, source.name)
            source.copyTo(target, overwrite = true)
            runTool(
                jdkTool("jarsigner"),
                "-keystore", keystorePath,
                "-storepass", storePass.get(),
                "-keypass", keyPass.get(),
                "-sigalg", "SHA256withRSA",
                "-digestalg", "SHA-256",
                target.absolutePath,
                keyAlias.get(),
            )
        }
    }
}

tasks.register("installUserPlugins") {
    group = "plugins"
    description = "Copies signed :extra plugin JARs into \$XDG_DATA_HOME/kons/plugins."
    dependsOn(stagePlugins)
    doLast {
        val dataHome = System.getenv("XDG_DATA_HOME")
            ?.takeIf { it.startsWith("/") }
            ?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), ".local/share")
        val targetDir = dataHome.resolve("kons/plugins")
        Files.createDirectories(targetDir)
        stagedPluginsDir.get().asFile.listFiles { file -> file.extension == "jar" }?.forEach { jar ->
            jar.copyTo(targetDir.resolve(jar.name).toFile(), overwrite = true)
        }
        logger.lifecycle("Installed :extra plugins to $targetDir")
    }
}
