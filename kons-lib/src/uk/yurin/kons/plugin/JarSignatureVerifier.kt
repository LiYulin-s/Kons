package uk.yurin.kons.plugin

import androidx.compose.runtime.Immutable
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Clock
import java.time.Instant
import java.util.jar.JarFile
import java.util.jar.Manifest
import javax.naming.ldap.LdapName

/** Extracted metadata from a verified X.509 signing certificate. */
@Immutable
data class SignerCertificateInfo(
    val sha256Fingerprint: String,
    val subject: String,
    val commonName: String?,
    val issuer: String,
    val notBeforeEpochMillis: Long,
    val notAfterEpochMillis: Long,
    val selfSigned: Boolean,
) {
    val displayName: String
        get() = commonName?.takeIf { it.isNotBlank() } ?: subject.ifBlank { shortFingerprint }

    val shortFingerprint: String
        get() = JarSignatureVerifier.formatFingerprint(sha256Fingerprint).take(23)

    val formattedFingerprint: String
        get() = JarSignatureVerifier.formatFingerprint(sha256Fingerprint)
}

/** Optional plugin metadata read from `META-INF/MANIFEST.MF` without loading any plugin bytecode. */
@Immutable
data class JarManifestMetadata(
    val id: String?,
    val name: String?,
    val version: String?,
    val description: String?,
    val author: String?,
    val apiVersion: Int?,
)

@Immutable
sealed interface SignatureStatus {
    /** Every content entry is validly signed by at least one common currently-valid X.509 certificate. */
    data class Valid(val signers: List<SignerCertificateInfo>) : SignatureStatus

    /** Cryptographically intact, but all common signing certificates are outside their validity period. */
    data class Expired(val signers: List<SignerCertificateInfo>) : SignatureStatus

    /** Valid JAR archive with no signature blocks. */
    data object Unsigned : SignatureStatus

    /** Tampered digest, partial signature, inconsistent signers, or corrupt archive. Never loadable. */
    data class Invalid(val reason: String) : SignatureStatus
}

@Immutable
data class JarInspection(
    val jarPath: Path,
    val fileName: String,
    val jarSha256: String,
    val fileSizeBytes: Long,
    val lastModifiedEpochMillis: Long,
    val manifest: JarManifestMetadata,
    val signature: SignatureStatus,
)

/**
 * Inspects plugin JAR files and performs complete JCA JAR signature verification
 * without creating a classloader or executing any bytecode.
 */
class JarSignatureVerifier(
    private val clock: Clock = Clock.systemUTC(),
) {
    fun inspect(jarPath: Path): JarInspection {
        val normalized = jarPath.toAbsolutePath().normalize()
        val fileName = normalized.fileName?.toString().orEmpty()
        val fileSize = runCatching { Files.size(normalized) }.getOrDefault(0L)
        val lastModified = runCatching { Files.getLastModifiedTime(normalized).toMillis() }.getOrDefault(0L)
        val jarSha256 = runCatching { sha256File(normalized) }.getOrElse { error ->
            return JarInspection(
                jarPath = normalized,
                fileName = fileName,
                jarSha256 = "",
                fileSizeBytes = fileSize,
                lastModifiedEpochMillis = lastModified,
                manifest = EmptyManifestMetadata,
                signature = SignatureStatus.Invalid("Unable to read JAR: ${error.message ?: error::class.simpleName}"),
            )
        }

        var manifestMetadata = EmptyManifestMetadata
        val status = try {
            JarFile(normalized.toFile(), true).use { jar ->
                manifestMetadata = jar.manifest?.let(::readManifestMetadata) ?: EmptyManifestMetadata
                verifyEntries(jar, clock.instant())
            }
        } catch (security: SecurityException) {
            SignatureStatus.Invalid(security.message ?: "JAR signature verification failed")
        } catch (error: Throwable) {
            SignatureStatus.Invalid("Invalid JAR archive: ${error.message ?: error::class.simpleName}")
        }

        return JarInspection(
            jarPath = normalized,
            fileName = fileName,
            jarSha256 = jarSha256,
            fileSizeBytes = fileSize,
            lastModifiedEpochMillis = lastModified,
            manifest = manifestMetadata,
            signature = status,
        )
    }

    fun parseCertificate(bytes: ByteArray): Result<SignerCertificateInfo> = runCatching {
        val factory = CertificateFactory.getInstance("X.509")
        val cert = ByteArrayInputStream(bytes).use { stream ->
            factory.generateCertificate(stream) as? X509Certificate
                ?: throw IllegalArgumentException("File does not contain an X.509 certificate")
        }
        cert.toSignerInfo()
    }

    fun loadTrustedCertDirectory(dirs: List<Path>): Map<String, SignerCertificateInfo> {
        val trusted = LinkedHashMap<String, SignerCertificateInfo>()
        for (dir in dirs) {
            if (!Files.isDirectory(dir)) continue
            val entries = runCatching {
                Files.list(dir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter { path ->
                            val lower = path.fileName.toString().lowercase()
                            lower.endsWith(".pem") || lower.endsWith(".crt") || lower.endsWith(".cer") || lower.endsWith(".der")
                        }
                        .sorted()
                        .toList()
                }
            }.getOrDefault(emptyList())
            for (path in entries) {
                val bytes = runCatching { Files.readAllBytes(path) }.getOrNull() ?: continue
                parseCertificate(bytes).getOrNull()?.let { info ->
                    trusted.putIfAbsent(info.sha256Fingerprint, info)
                }
            }
        }
        return trusted
    }

    private fun verifyEntries(jar: JarFile, now: Instant): SignatureStatus {
        val buffer = ByteArray(8192)
        var contentEntryCount = 0
        var signedEntryCount = 0
        var commonFingerprints: MutableSet<String>? = null
        val certByFingerprint = LinkedHashMap<String, X509Certificate>()

        val entries = jar.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            // Fully drain every entry so JCA verifies digests and populates codeSigners.
            jar.getInputStream(entry).use { stream ->
                while (stream.read(buffer) >= 0) {
                    // Drain stream to EOF to trigger digest verification.
                }
            }
            if (isSignatureMetadataEntry(entry.name)) continue
            contentEntryCount++

            val codeSigners = entry.codeSigners
            if (codeSigners.isNullOrEmpty()) {
                continue
            }
            val entryCerts = codeSigners.mapNotNull { signer ->
                signer.signerCertPath?.certificates?.firstOrNull() as? X509Certificate
            }
            if (entryCerts.isEmpty()) {
                continue
            }
            signedEntryCount++

            val entryFingerprints = LinkedHashSet<String>()
            for (cert in entryCerts) {
                val fp = sha256Hex(cert.encoded)
                entryFingerprints += fp
                certByFingerprint.putIfAbsent(fp, cert)
            }
            val common = commonFingerprints
            if (common == null) {
                commonFingerprints = entryFingerprints
            } else {
                common.retainAll(entryFingerprints)
            }
        }

        if (contentEntryCount == 0) {
            return SignatureStatus.Invalid("JAR contains no content entries")
        }
        if (signedEntryCount == 0) {
            return SignatureStatus.Unsigned
        }
        if (signedEntryCount < contentEntryCount) {
            return SignatureStatus.Invalid(
                "Partially signed JAR ($signedEntryCount of $contentEntryCount entries signed)",
            )
        }
        val shared = commonFingerprints.orEmpty()
        if (shared.isEmpty()) {
            return SignatureStatus.Invalid("Inconsistent signers across JAR entries")
        }

        val commonCerts = shared.mapNotNull { certByFingerprint[it] }
        val validNow = ArrayList<SignerCertificateInfo>()
        val allSigners = ArrayList<SignerCertificateInfo>(commonCerts.size)
        for (cert in commonCerts) {
            val info = cert.toSignerInfo()
            allSigners += info
            val notBefore = cert.notBefore.toInstant()
            val notAfter = cert.notAfter.toInstant()
            if (!now.isBefore(notBefore) && !now.isAfter(notAfter)) {
                validNow += info
            }
        }
        return if (validNow.isNotEmpty()) {
            SignatureStatus.Valid(validNow)
        } else {
            SignatureStatus.Expired(allSigners)
        }
    }

    private fun readManifestMetadata(manifest: Manifest): JarManifestMetadata {
        val attrs = manifest.mainAttributes
        fun attr(name: String): String? = attrs.getValue(name)?.trim()?.takeIf { it.isNotEmpty() }
        return JarManifestMetadata(
            id = attr(PluginManifestAttributes.PluginId),
            name = attr(PluginManifestAttributes.PluginName),
            version = attr(PluginManifestAttributes.PluginVersion),
            description = attr(PluginManifestAttributes.PluginDescription),
            author = attr(PluginManifestAttributes.PluginAuthor),
            apiVersion = attr(PluginManifestAttributes.ApiVersion)?.toIntOrNull(),
        )
    }

    companion object {
        private val EmptyManifestMetadata = JarManifestMetadata(null, null, null, null, null, null)

        internal fun isSignatureMetadataEntry(name: String): Boolean {
            val upper = name.uppercase()
            if (!upper.startsWith("META-INF/")) return false
            val remainder = upper.removePrefix("META-INF/")
            // Only direct children of META-INF/ are JAR signature metadata; META-INF/services/* must be signed.
            if ('/' in remainder) return false
            return remainder == "MANIFEST.MF" ||
                remainder.endsWith(".SF") ||
                remainder.endsWith(".DSA") ||
                remainder.endsWith(".RSA") ||
                remainder.endsWith(".EC") ||
                remainder.startsWith("SIG-")
        }

        fun sha256File(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            Files.newInputStream(path).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().toLowerHex()
        }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

        fun formatFingerprint(hex: String): String =
            hex.lowercase().chunked(2).joinToString(":") { it.uppercase() }

        private fun X509Certificate.toSignerInfo(): SignerCertificateInfo {
            val subjectName = subjectX500Principal.name
            val issuerName = issuerX500Principal.name
            return SignerCertificateInfo(
                sha256Fingerprint = sha256Hex(encoded),
                subject = subjectName,
                commonName = extractCommonName(subjectName),
                issuer = issuerName,
                notBeforeEpochMillis = notBefore.time,
                notAfterEpochMillis = notAfter.time,
                selfSigned = subjectX500Principal == issuerX500Principal,
            )
        }

        private fun extractCommonName(dn: String): String? = runCatching {
            LdapName(dn).rdns.firstOrNull { it.type.equals("CN", ignoreCase = true) }?.value?.toString()
        }.getOrNull()

        private fun ByteArray.toLowerHex(): String = buildString(size * 2) {
            for (byte in this@toLowerHex) {
                val value = byte.toInt() and 0xFF
                append(HexChars[value ushr 4])
                append(HexChars[value and 0x0F])
            }
        }

        private const val HexChars = "0123456789abcdef"
    }
}
