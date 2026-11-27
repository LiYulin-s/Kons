package uk.yurin.kons.plugin

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal object TestJarSignerTool {
    private fun jdkTool(name: String): String {
        val bin = File(System.getProperty("java.home"), "bin/$name")
        return if (bin.exists()) bin.absolutePath else name
    }

    private fun run(vararg args: String) {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()
        check(exit == 0) { "Tool failed ($exit): ${args.joinToString(" ")}\n$output" }
    }

    data class SigningKey(val keystore: Path, val certPem: Path, val alias: String, val password: String)

    fun createKeystore(dir: Path, cn: String = "Kons Test Signer", validityDays: Int = 365): SigningKey {
        val keystore = dir.resolve("test-signer.p12")
        val certPem = dir.resolve("test-signer.pem")
        val alias = "testkey"
        val password = "changeit"
        run(
            jdkTool("keytool"),
            "-genkeypair",
            "-alias", alias,
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-sigalg", "SHA256withRSA",
            "-validity", validityDays.toString(),
            "-dname", "CN=$cn, O=KonsTest, C=GB",
            "-storetype", "PKCS12",
            "-keystore", keystore.toAbsolutePath().toString(),
            "-storepass", password,
            "-keypass", password,
        )
        run(
            jdkTool("keytool"),
            "-exportcert",
            "-rfc",
            "-alias", alias,
            "-keystore", keystore.toAbsolutePath().toString(),
            "-storepass", password,
            "-file", certPem.toAbsolutePath().toString(),
        )
        return SigningKey(keystore, certPem, alias, password)
    }

    fun signJar(jar: Path, key: SigningKey) {
        run(
            jdkTool("jarsigner"),
            "-keystore", key.keystore.toAbsolutePath().toString(),
            "-storepass", key.password,
            "-keypass", key.password,
            "-sigalg", "SHA256withRSA",
            "-digestalg", "SHA-256",
            jar.toAbsolutePath().toString(),
            key.alias,
        )
    }

    fun writeJar(
        target: Path,
        manifestAttrs: Map<String, String> = emptyMap(),
        entries: Map<String, ByteArray>,
    ) {
        val manifest = Manifest()
        manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        for ((k, v) in manifestAttrs) {
            manifest.mainAttributes.putValue(k, v)
        }
        JarOutputStream(Files.newOutputStream(target), manifest).use { jos ->
            for ((name, bytes) in entries) {
                jos.putNextEntry(JarEntry(name))
                jos.write(bytes)
                jos.closeEntry()
            }
        }
    }
}

class JarSignatureVerifierTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun inspectsUnsignedJarAndManifestMetadata() {
        val jar = tempDir.resolve("unsigned.jar")
        TestJarSignerTool.writeJar(
            target = jar,
            manifestAttrs = mapOf(
                PluginManifestAttributes.PluginId to "test.unsigned",
                PluginManifestAttributes.PluginName to "Unsigned Sample",
                PluginManifestAttributes.PluginVersion to "0.2.0",
                PluginManifestAttributes.ApiVersion to "1",
            ),
            entries = mapOf("hello.txt" to "hello world".toByteArray()),
        )

        val inspection = JarSignatureVerifier().inspect(jar)
        assertIs<SignatureStatus.Unsigned>(inspection.signature)
        assertEquals("test.unsigned", inspection.manifest.id)
        assertEquals("Unsigned Sample", inspection.manifest.name)
        assertEquals("0.2.0", inspection.manifest.version)
        assertEquals(1, inspection.manifest.apiVersion)
        assertEquals(64, inspection.jarSha256.length)
    }

    @Test
    fun verifiesValidSignedJarAndParsesExportedPemCertificate() {
        val key = TestJarSignerTool.createKeystore(tempDir, cn = "Kons Official QA")
        val jar = tempDir.resolve("signed.jar")
        TestJarSignerTool.writeJar(
            target = jar,
            manifestAttrs = mapOf(PluginManifestAttributes.PluginId to "test.signed"),
            entries = mapOf(
                "META-INF/services/uk.yurin.kons.plugin.KonsPlugin" to "test.FakePlugin\n".toByteArray(),
                "payload.txt" to "verified-content".toByteArray(),
            ),
        )
        TestJarSignerTool.signJar(jar, key)

        val verifier = JarSignatureVerifier()
        val inspection = verifier.inspect(jar)
        val valid = assertIs<SignatureStatus.Valid>(inspection.signature)
        assertEquals(1, valid.signers.size)
        assertEquals("Kons Official QA", valid.signers.single().commonName)

        val parsedPem = verifier.parseCertificate(Files.readAllBytes(key.certPem)).getOrThrow()
        assertEquals(valid.signers.single().sha256Fingerprint, parsedPem.sha256Fingerprint)

        val certDir = tempDir.resolve("trusted-certs")
        Files.createDirectories(certDir)
        Files.copy(key.certPem, certDir.resolve("qa.pem"))
        val dirLoaded = verifier.loadTrustedCertDirectory(listOf(certDir))
        assertTrue(parsedPem.sha256Fingerprint in dirLoaded)
    }

    @Test
    fun rejectsTamperedSignedJar() {
        val key = TestJarSignerTool.createKeystore(tempDir)
        val signedJar = tempDir.resolve("signed.jar")
        TestJarSignerTool.writeJar(
            target = signedJar,
            entries = mapOf("payload.txt" to "original-bytes".toByteArray()),
        )
        TestJarSignerTool.signJar(signedJar, key)

        val tamperedJar = tempDir.resolve("tampered.jar")
        rewriteZip(signedJar, tamperedJar) { name, bytes ->
            if (name == "payload.txt") "tampered-bytes".toByteArray() else bytes
        }

        val inspection = JarSignatureVerifier().inspect(tamperedJar)
        assertIs<SignatureStatus.Invalid>(inspection.signature)
    }

    @Test
    fun rejectsPartiallySignedJarWithInjectedUnsignedEntry() {
        val key = TestJarSignerTool.createKeystore(tempDir)
        val signedJar = tempDir.resolve("signed.jar")
        TestJarSignerTool.writeJar(
            target = signedJar,
            entries = mapOf("payload.txt" to "signed-content".toByteArray()),
        )
        TestJarSignerTool.signJar(signedJar, key)

        val partialJar = tempDir.resolve("partial.jar")
        rewriteZip(signedJar, partialJar, extraEntries = mapOf("injected.class" to byteArrayOf(1, 2, 3, 4))) { _, bytes -> bytes }

        val inspection = JarSignatureVerifier().inspect(partialJar)
        val invalid = assertIs<SignatureStatus.Invalid>(inspection.signature)
        assertTrue(invalid.reason.contains("Partially signed", ignoreCase = true))
    }

    @Test
    fun detectsExpiredSigningCertificate() {
        val key = TestJarSignerTool.createKeystore(tempDir, validityDays = 1)
        val jar = tempDir.resolve("expiring.jar")
        TestJarSignerTool.writeJar(
            target = jar,
            entries = mapOf("payload.txt" to "ok".toByteArray()),
        )
        TestJarSignerTool.signJar(jar, key)

        val farFutureClock = Clock.fixed(Instant.now().plusSeconds(86_400L * 30), ZoneOffset.UTC)
        val inspection = JarSignatureVerifier(farFutureClock).inspect(jar)
        assertIs<SignatureStatus.Expired>(inspection.signature)
    }

    @Test
    fun rejectsCorruptArchive() {
        val corrupt = tempDir.resolve("corrupt.jar")
        Files.writeString(corrupt, "not a zip archive")
        val inspection = JarSignatureVerifier().inspect(corrupt)
        assertIs<SignatureStatus.Invalid>(inspection.signature)
    }

    private fun rewriteZip(
        source: Path,
        target: Path,
        extraEntries: Map<String, ByteArray> = emptyMap(),
        transform: (String, ByteArray) -> ByteArray,
    ) {
        ZipFile(source.toFile()).use { input ->
            ZipOutputStream(Files.newOutputStream(target)).use { output ->
                val entries = input.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val bytes = input.getInputStream(entry).use { it.readAllBytes() }
                    output.putNextEntry(ZipEntry(entry.name))
                    if (!entry.isDirectory) {
                        output.write(transform(entry.name, bytes))
                    }
                    output.closeEntry()
                }
                for ((name, bytes) in extraEntries) {
                    output.putNextEntry(ZipEntry(name))
                    output.write(bytes)
                    output.closeEntry()
                }
            }
        }
    }
}
