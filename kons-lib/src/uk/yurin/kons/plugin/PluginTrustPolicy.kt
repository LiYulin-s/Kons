package uk.yurin.kons.plugin

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import uk.yurin.kons.preferences.PreferenceKey

@Immutable
@Serializable
data class TrustedSigner(
    val sha256Fingerprint: String,
    val label: String,
    val subject: String = "",
    val trustedAtEpochMillis: Long = 0L,
)

@Immutable
@Serializable
data class TrustedJarHash(
    val sha256: String,
    val fileName: String,
    val pluginId: String? = null,
    val trustedAtEpochMillis: Long = 0L,
)

/**
 * Persistent plugin trust and enablement policy stored in the shared [uk.yurin.kons.preferences.PreferenceStore].
 * Strict signed-only mode is active by default ([allowUnsignedByHash] == false).
 */
@Immutable
@Serializable
data class PluginTrustConfig(
    val allowUnsignedByHash: Boolean = false,
    val trustedSigners: List<TrustedSigner> = emptyList(),
    val trustedUnsignedJars: Map<String, TrustedJarHash> = emptyMap(),
    val disabledPluginIds: Set<String> = emptySet(),
) {
    fun normalized(): PluginTrustConfig {
        val normalizedSigners = LinkedHashMap<String, TrustedSigner>()
        for (signer in trustedSigners) {
            val fp = normalizeHex(signer.sha256Fingerprint) ?: continue
            normalizedSigners.putIfAbsent(fp, signer.copy(sha256Fingerprint = fp))
        }
        val normalizedJars = LinkedHashMap<String, TrustedJarHash>()
        for ((key, entry) in trustedUnsignedJars) {
            val hash = normalizeHex(entry.sha256.ifBlank { key }) ?: continue
            normalizedJars.putIfAbsent(hash, entry.copy(sha256 = hash))
        }
        val normalizedDisabled = disabledPluginIds.mapNotNullTo(LinkedHashSet()) { id ->
            id.trim().takeIf { it.isNotEmpty() }
        }
        return copy(
            trustedSigners = normalizedSigners.values.toList(),
            trustedUnsignedJars = normalizedJars,
            disabledPluginIds = normalizedDisabled,
        )
    }

    companion object {
        private val Sha256Regex = Regex("[0-9a-f]{64}")

        internal fun normalizeHex(raw: String): String? {
            val cleaned = raw.lowercase().replace(":", "").replace(" ", "").trim()
            return cleaned.takeIf { Sha256Regex.matches(it) }
        }
    }
}

enum class TrustSource {
    UserStore,
    CertDirectory,
}

@Immutable
sealed interface TrustDecision {
    val isTrusted: Boolean

    data class TrustedBySigner(
        val signer: SignerCertificateInfo,
        val source: TrustSource,
    ) : TrustDecision {
        override val isTrusted: Boolean get() = true
    }

    data class TrustedByHash(val sha256: String) : TrustDecision {
        override val isTrusted: Boolean get() = true
    }

    data class UntrustedSigner(val signers: List<SignerCertificateInfo>) : TrustDecision {
        override val isTrusted: Boolean get() = false
    }

    data object UnsignedDisallowed : TrustDecision {
        override val isTrusted: Boolean get() = false
    }

    data class UntrustedHash(val sha256: String) : TrustDecision {
        override val isTrusted: Boolean get() = false
    }

    data class ExpiredSignature(val signers: List<SignerCertificateInfo>) : TrustDecision {
        override val isTrusted: Boolean get() = false
    }

    data class InvalidSignature(val reason: String) : TrustDecision {
        override val isTrusted: Boolean get() = false
    }
}

val PluginTrustPreferenceKey: PreferenceKey<PluginTrustConfig> = PreferenceKey(
    key = "plugins.trust",
    serializer = PluginTrustConfig.serializer(),
    default = { PluginTrustConfig() },
    normalize = PluginTrustConfig::normalized,
)

fun evaluateTrust(
    inspection: JarInspection,
    config: PluginTrustConfig,
    directoryTrustedSigners: Map<String, SignerCertificateInfo> = emptyMap(),
): TrustDecision = when (val sig = inspection.signature) {
    is SignatureStatus.Invalid -> TrustDecision.InvalidSignature(sig.reason)
    is SignatureStatus.Expired -> TrustDecision.ExpiredSignature(sig.signers)
    is SignatureStatus.Valid -> {
        val userTrusted = config.trustedSigners.mapTo(HashSet()) { it.sha256Fingerprint }
        val matchedUser = sig.signers.firstOrNull { it.sha256Fingerprint in userTrusted }
        if (matchedUser != null) {
            TrustDecision.TrustedBySigner(matchedUser, TrustSource.UserStore)
        } else {
            val matchedDir = sig.signers.firstOrNull { it.sha256Fingerprint in directoryTrustedSigners }
            if (matchedDir != null) {
                TrustDecision.TrustedBySigner(matchedDir, TrustSource.CertDirectory)
            } else {
                TrustDecision.UntrustedSigner(sig.signers)
            }
        }
    }
    SignatureStatus.Unsigned -> when {
        !config.allowUnsignedByHash -> TrustDecision.UnsignedDisallowed
        inspection.jarSha256 in config.trustedUnsignedJars -> TrustDecision.TrustedByHash(inspection.jarSha256)
        else -> TrustDecision.UntrustedHash(inspection.jarSha256)
    }
}
