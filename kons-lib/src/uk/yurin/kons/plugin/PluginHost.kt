package uk.yurin.kons.plugin

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.ServiceLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.launcher.LauncherSpec
import uk.yurin.kons.layout.LayoutSpec
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.wallpaper.WallpaperSpec

@Immutable
data class OwnedPluginKeybind(
    val pluginId: String,
    val ownerId: String,
    val spec: KeybindSpec,
)

@Immutable
data class PluginContributionSummary(
    val appletLabels: List<String> = emptyList(),
    val layoutLabels: List<String> = emptyList(),
    val launcherLabels: List<String> = emptyList(),
    val wallpaperLabels: List<String> = emptyList(),
    val keybindLabels: List<String> = emptyList(),
) {
    val totalCount: Int
        get() = appletLabels.size + layoutLabels.size + launcherLabels.size + wallpaperLabels.size + keybindLabels.size
}

@Immutable
sealed interface PluginLoadState {
    data object Loaded : PluginLoadState
    data object Disabled : PluginLoadState
    data object BlockedByTrust : PluginLoadState
    data class Failed(val reason: String) : PluginLoadState
}

@Immutable
data class PluginRecord(
    val pluginId: String,
    val displayName: String,
    val version: String,
    val description: String,
    val author: String,
    val inspection: JarInspection,
    val trustDecision: TrustDecision,
    val enabled: Boolean,
    val state: PluginLoadState,
    val summary: PluginContributionSummary = PluginContributionSummary(),
    val warnings: List<String> = emptyList(),
) {
    val jarPath: Path get() = inspection.jarPath
}

data class ReservedComponentIds(
    val applets: Set<String> = emptySet(),
    val layouts: Set<String> = emptySet(),
    val launchers: Set<String> = emptySet(),
    val wallpapers: Set<String> = emptySet(),
    val keybinds: Set<String> = emptySet(),
)

/**
 * Owns JAR plugin discovery, signature/trust evaluation, hot-load/unload lifecycles,
 * and reactive extension inventories.
 *
 * Security invariant: untrusted JARs are never passed to a [PluginClassLoader] or
 * [ServiceLoader]. Metadata shown before trust comes strictly from `META-INF/MANIFEST.MF`.
 */
@Stable
class PluginHost(
    private val parentScope: CoroutineScope,
    private val store: PreferenceStore? = null,
    private val dirs: XdgDirs = XdgDirs(),
    val searchDirs: List<Path> = PluginDiscovery.defaultSearchDirs(dirs),
    private val trustedCertDirs: List<Path> = PluginDiscovery.defaultTrustedCertDirs(dirs),
    private val reservedIds: ReservedComponentIds = ReservedComponentIds(),
    private val clock: Clock = Clock.systemUTC(),
    private val verifier: JarSignatureVerifier = JarSignatureVerifier(clock),
    private val parentClassLoader: ClassLoader = PluginHost::class.java.classLoader,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(PluginHost::class.java)
    private val mutex = Mutex()
    private val closingJob = SupervisorJob()
    private val closingScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + closingJob)
    private val stopped = CompletableDeferred<Unit>()
    private var closed = false
    private var hydrated = store == null

    private val loadedByPath = LinkedHashMap<Path, LoadedPluginInstance>()

    var trustConfig: PluginTrustConfig by mutableStateOf(PluginTrustConfig())
        private set
    var directoryTrustedSigners: Map<String, SignerCertificateInfo> by mutableStateOf(emptyMap())
        private set
    var records: List<PluginRecord> by mutableStateOf(emptyList())
        private set
    var activeApplets: List<AppletSpec<*>> by mutableStateOf(emptyList())
        private set
    var activeLayouts: List<LayoutSpec<*>> by mutableStateOf(emptyList())
        private set
    var activeLaunchers: List<LauncherSpec<*>> by mutableStateOf(emptyList())
        private set
    var activeWallpapers: List<WallpaperSpec<*>> by mutableStateOf(emptyList())
        private set
    var activeKeybinds: List<OwnedPluginKeybind> by mutableStateOf(emptyList())
        private set
    var scanning: Boolean by mutableStateOf(false)
        private set
    var message: String? by mutableStateOf(null)
        private set

    val userPluginsDir: Path get() = searchDirs.firstOrNull() ?: dirs.dataHome.resolve("kons/plugins")

    suspend fun hydrateAndScan() {
        mutex.withLock {
            if (closed) return
            if (!hydrated) {
                try {
                    store?.loadOrNull(PluginTrustPreferenceKey)?.let { trustConfig = it }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    logger.warn("Failed to load plugin trust preferences; using defaults", error)
                    message = "Plugin trust settings could not be loaded; using strict defaults."
                }
                hydrated = true
            }
            scanAndReconcileLocked()
        }
    }

    suspend fun rescan() {
        mutex.withLock {
            if (closed) return
            message = null
            scanAndReconcileLocked()
        }
    }

    suspend fun setAllowUnsignedByHash(allowed: Boolean) {
        updateTrustConfig { it.copy(allowUnsignedByHash = allowed) }
    }

    suspend fun trustSigner(signer: SignerCertificateInfo, label: String = signer.displayName) {
        updateTrustConfig { config ->
            val existing = config.trustedSigners.filterNot { it.sha256Fingerprint == signer.sha256Fingerprint }
            config.copy(
                trustedSigners = existing + TrustedSigner(
                    sha256Fingerprint = signer.sha256Fingerprint,
                    label = label.ifBlank { signer.displayName },
                    subject = signer.subject,
                    trustedAtEpochMillis = clock.millis(),
                ),
            )
        }
    }

    suspend fun importTrustedCertificate(certPath: Path): Result<SignerCertificateInfo> {
        val parsed = withContext(Dispatchers.IO) {
            runCatching { Files.readAllBytes(certPath) }.mapCatching { bytes ->
                verifier.parseCertificate(bytes).getOrThrow()
            }
        }
        val info = parsed.getOrElse { error ->
            message = "Unable to import certificate: ${error.message ?: error::class.simpleName}"
            return Result.failure(error)
        }
        trustSigner(info)
        message = "Trusted certificate ${info.displayName} (${info.shortFingerprint})"
        return Result.success(info)
    }

    suspend fun revokeSigner(sha256Fingerprint: String) {
        val normalized = PluginTrustConfig.normalizeHex(sha256Fingerprint) ?: sha256Fingerprint.lowercase()
        updateTrustConfig { config ->
            config.copy(trustedSigners = config.trustedSigners.filterNot { it.sha256Fingerprint == normalized })
        }
    }

    suspend fun trustUnsignedJar(record: PluginRecord): Boolean {
        if (!trustConfig.allowUnsignedByHash) {
            message = "Enable 'Allow unsigned plugins (pin by SHA-256)' first."
            return false
        }
        if (record.inspection.signature != SignatureStatus.Unsigned) {
            message = "Only unsigned valid JARs can be pinned by file hash."
            return false
        }
        val sha256 = record.inspection.jarSha256
        updateTrustConfig { config ->
            config.copy(
                trustedUnsignedJars = config.trustedUnsignedJars + (
                    sha256 to TrustedJarHash(
                        sha256 = sha256,
                        fileName = record.inspection.fileName,
                        pluginId = record.pluginId,
                        trustedAtEpochMillis = clock.millis(),
                    )
                ),
            )
        }
        return true
    }

    suspend fun revokeUnsignedJar(sha256: String) {
        val normalized = PluginTrustConfig.normalizeHex(sha256) ?: sha256.lowercase()
        updateTrustConfig { config ->
            config.copy(trustedUnsignedJars = config.trustedUnsignedJars - normalized)
        }
    }

    suspend fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        updateTrustConfig { config ->
            val nextDisabled = if (enabled) config.disabledPluginIds - pluginId else config.disabledPluginIds + pluginId
            config.copy(disabledPluginIds = nextDisabled)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        closingScope.launch {
            try {
                mutex.withLock {
                    for (instance in loadedByPath.values.toList()) {
                        unloadInstance(instance)
                    }
                    loadedByPath.clear()
                    publishState(emptyList())
                }
                stopped.complete(Unit)
            } catch (error: Throwable) {
                stopped.completeExceptionally(error)
            } finally {
                closingJob.complete()
            }
        }
    }

    suspend fun awaitClosed() {
        check(closed) { "Close PluginHost before awaiting shutdown" }
        stopped.await()
    }

    private suspend fun updateTrustConfig(transform: (PluginTrustConfig) -> PluginTrustConfig) {
        mutex.withLock {
            if (closed) return
            val next = transform(trustConfig).normalized()
            trustConfig = next
            message = null
            try {
                store?.save(PluginTrustPreferenceKey, next)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                logger.warn("Failed to persist plugin trust configuration", error)
                message = "Trust setting applied for this session but failed to save: ${error.message}"
            }
            scanAndReconcileLocked()
        }
    }

    private suspend fun scanAndReconcileLocked() {
        scanning = true
        try {
            val (dirSigners, inspections) = withContext(Dispatchers.IO) {
                val signers = verifier.loadTrustedCertDirectory(trustedCertDirs)
                val jars = PluginDiscovery.discoverJars(searchDirs)
                signers to jars.map(verifier::inspect)
            }
            directoryTrustedSigners = dirSigners
            reconcileLocked(inspections, dirSigners)
        } finally {
            scanning = false
        }
    }

    private suspend fun reconcileLocked(
        inspections: List<JarInspection>,
        dirSigners: Map<String, SignerCertificateInfo>,
    ) {
        val currentPaths = inspections.mapTo(HashSet()) { it.jarPath }

        // 1. Unload JARs removed from disk.
        for (path in loadedByPath.keys.toList()) {
            if (path !in currentPaths) {
                loadedByPath.remove(path)?.let { unloadInstance(it) }
            }
        }

        val usedPluginIds = HashSet<String>()
        val usedAppletIds = HashSet<String>(reservedIds.applets)
        val usedLayoutIds = HashSet<String>(reservedIds.layouts)
        val usedLauncherIds = HashSet<String>(reservedIds.launchers)
        val usedWallpaperIds = HashSet<String>(reservedIds.wallpapers)
        val usedKeybindIds = HashSet<String>(reservedIds.keybinds)

        val nextRecords = ArrayList<PluginRecord>(inspections.size)

        for (inspection in inspections) {
            val trustDecision = evaluateTrust(inspection, trustConfig, dirSigners)
            val existing = loadedByPath[inspection.jarPath]
            val preliminaryId = existing?.metadata?.id
                ?: inspection.manifest.id
                ?: fallbackPluginId(inspection)
            val enabled = preliminaryId !in trustConfig.disabledPluginIds

            // Unload existing instance if untrusted, disabled, or modified on disk.
            if (existing != null) {
                val changedOnDisk = existing.jarSha256 != inspection.jarSha256
                val stillEnabled = existing.metadata.id !in trustConfig.disabledPluginIds
                if (!trustDecision.isTrusted || !stillEnabled || changedOnDisk) {
                    loadedByPath.remove(inspection.jarPath)
                    unloadInstance(existing)
                }
            }

            val retained = loadedByPath[inspection.jarPath]
            if (!trustDecision.isTrusted) {
                nextRecords += buildRecord(
                    inspection = inspection,
                    trustDecision = trustDecision,
                    pluginId = preliminaryId,
                    metadata = null,
                    enabled = enabled,
                    state = PluginLoadState.BlockedByTrust,
                )
                continue
            }

            if (!enabled) {
                nextRecords += buildRecord(
                    inspection = inspection,
                    trustDecision = trustDecision,
                    pluginId = preliminaryId,
                    metadata = null,
                    enabled = false,
                    state = PluginLoadState.Disabled,
                )
                continue
            }

            val instance = if (retained != null) {
                retained
            } else {
                when (val loaded = loadPluginInstance(inspection)) {
                    is LoadOutcome.Success -> loaded.instance
                    is LoadOutcome.Failure -> {
                        nextRecords += buildRecord(
                            inspection = inspection,
                            trustDecision = trustDecision,
                            pluginId = preliminaryId,
                            metadata = null,
                            enabled = true,
                            state = PluginLoadState.Failed(loaded.reason),
                        )
                        continue
                    }
                }
            }

            // Re-check disable flag against actual runtime pluginId if manifest lacked Kons-Plugin-Id.
            if (instance.metadata.id in trustConfig.disabledPluginIds) {
                loadedByPath.remove(inspection.jarPath)
                unloadInstance(instance)
                nextRecords += buildRecord(
                    inspection = inspection,
                    trustDecision = trustDecision,
                    pluginId = instance.metadata.id,
                    metadata = instance.metadata,
                    enabled = false,
                    state = PluginLoadState.Disabled,
                )
                continue
            }

            val conflict = validateCollisions(
                instance = instance,
                usedPluginIds = usedPluginIds,
                usedAppletIds = usedAppletIds,
                usedLayoutIds = usedLayoutIds,
                usedLauncherIds = usedLauncherIds,
                usedWallpaperIds = usedWallpaperIds,
                usedKeybindIds = usedKeybindIds,
            )
            if (conflict != null) {
                loadedByPath.remove(inspection.jarPath)
                unloadInstance(instance)
                nextRecords += buildRecord(
                    inspection = inspection,
                    trustDecision = trustDecision,
                    pluginId = instance.metadata.id,
                    metadata = instance.metadata,
                    enabled = true,
                    state = PluginLoadState.Failed(conflict),
                )
                continue
            }

            reserveInstanceIds(
                instance = instance,
                usedPluginIds = usedPluginIds,
                usedAppletIds = usedAppletIds,
                usedLayoutIds = usedLayoutIds,
                usedLauncherIds = usedLauncherIds,
                usedWallpaperIds = usedWallpaperIds,
                usedKeybindIds = usedKeybindIds,
            )
            loadedByPath[inspection.jarPath] = instance
            nextRecords += buildRecord(
                inspection = inspection,
                trustDecision = trustDecision,
                pluginId = instance.metadata.id,
                metadata = instance.metadata,
                enabled = true,
                state = PluginLoadState.Loaded,
                summary = instance.summary,
            )
        }

        publishState(nextRecords)
    }

    private suspend fun loadPluginInstance(inspection: JarInspection): LoadOutcome {
        val manifestApi = inspection.manifest.apiVersion
        if (manifestApi != null && manifestApi != KONS_PLUGIN_API_VERSION) {
            return LoadOutcome.Failure(
                "Incompatible plugin API version $manifestApi (host supports $KONS_PLUGIN_API_VERSION)",
            )
        }

        var classLoader: PluginClassLoader? = null
        var pluginJob: Job? = null
        try {
            val loaded = withContext(Dispatchers.IO) {
                val loader = PluginClassLoader(inspection.jarPath, parentClassLoader)
                classLoader = loader
                val providers = ServiceLoader.load(KonsPlugin::class.java, loader).toList()
                loader to providers
            }
            val loader = loaded.first
            val providers = loaded.second
            if (providers.isEmpty()) {
                loader.close()
                return LoadOutcome.Failure("No KonsPlugin provider declared in META-INF/services/${KonsPlugin::class.java.name}")
            }
            if (providers.size > 1) {
                loader.close()
                return LoadOutcome.Failure("Plugin JAR declares ${providers.size} KonsPlugin providers; expected exactly 1")
            }
            val plugin = providers.single()
            val metadata = plugin.metadata
            if (metadata.apiVersion != KONS_PLUGIN_API_VERSION) {
                loader.close()
                return LoadOutcome.Failure(
                    "Incompatible plugin API version ${metadata.apiVersion} (host supports $KONS_PLUGIN_API_VERSION)",
                )
            }
            val manifestId = inspection.manifest.id
            if (manifestId != null && manifestId != metadata.id) {
                loader.close()
                return LoadOutcome.Failure(
                    "Manifest Kons-Plugin-Id '$manifestId' does not match plugin metadata id '${metadata.id}'",
                )
            }

            val job = SupervisorJob(parentScope.coroutineContext[Job])
            pluginJob = job
            val pluginScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + job)
            val safeDirName = metadata.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val context = object : PluginContext {
                override val pluginId: String = metadata.id
                override val coroutineScope: CoroutineScope = pluginScope
                override val dataDir: Path = dirs.dataHome.resolve("kons/plugin-data/$safeDirName")
                override val configDir: Path = dirs.configHome.resolve("kons/plugins/$safeDirName")
            }

            val contributions = collectPluginContributions(plugin, context)
            return LoadOutcome.Success(
                LoadedPluginInstance(
                    jarPath = inspection.jarPath,
                    jarSha256 = inspection.jarSha256,
                    metadata = metadata,
                    plugin = plugin,
                    contributions = contributions,
                    classLoader = loader,
                    scope = pluginScope,
                ),
            )
        } catch (cancellation: CancellationException) {
            pluginJob?.cancel()
            runCatching { classLoader?.close() }
            throw cancellation
        } catch (error: Throwable) {
            logger.warn("Failed to load plugin JAR {}", inspection.jarPath, error)
            pluginJob?.cancel()
            runCatching { classLoader?.close() }
            return LoadOutcome.Failure(error.message ?: error::class.simpleName ?: "Plugin failed to load")
        }
    }

    private fun unloadInstance(instance: LoadedPluginInstance) {
        instance.scope.cancel()
        for (hook in instance.contributions.unloadHooks.asReversed()) {
            try {
                hook()
            } catch (error: Throwable) {
                logger.warn("Plugin '{}' unload hook failed", instance.metadata.id, error)
            }
        }
        try {
            instance.plugin.onUnload()
        } catch (error: Throwable) {
            logger.warn("Plugin '{}' onUnload() failed", instance.metadata.id, error)
        }
        try {
            instance.classLoader.close()
        } catch (error: Throwable) {
            logger.warn("Failed to close classloader for plugin '{}'", instance.metadata.id, error)
        }
    }

    private fun validateCollisions(
        instance: LoadedPluginInstance,
        usedPluginIds: Set<String>,
        usedAppletIds: Set<String>,
        usedLayoutIds: Set<String>,
        usedLauncherIds: Set<String>,
        usedWallpaperIds: Set<String>,
        usedKeybindIds: Set<String>,
    ): String? {
        if (instance.metadata.id in usedPluginIds) {
            return "Duplicate plugin id '${instance.metadata.id}'"
        }
        val localApplets = HashSet<String>()
        for (spec in instance.contributions.applets) {
            if (!localApplets.add(spec.id) || spec.id in usedAppletIds) {
                return "Duplicate applet id '${spec.id}'"
            }
        }
        val localLayouts = HashSet<String>()
        for (spec in instance.contributions.layouts) {
            if (!localLayouts.add(spec.id) || spec.id in usedLayoutIds) {
                return "Duplicate layout id '${spec.id}'"
            }
        }
        val localLaunchers = HashSet<String>()
        for (spec in instance.contributions.launchers) {
            if (!localLaunchers.add(spec.id) || spec.id in usedLauncherIds) {
                return "Duplicate launcher id '${spec.id}'"
            }
        }
        val localWallpapers = HashSet<String>()
        for (spec in instance.contributions.wallpapers) {
            if (!localWallpapers.add(spec.id) || spec.id in usedWallpaperIds) {
                return "Duplicate wallpaper id '${spec.id}'"
            }
        }
        val localKeybinds = HashSet<String>()
        for (spec in instance.contributions.keybinds) {
            if (!localKeybinds.add(spec.id) || spec.id in usedKeybindIds) {
                return "Duplicate keybind id '${spec.id}'"
            }
        }
        return null
    }

    private fun reserveInstanceIds(
        instance: LoadedPluginInstance,
        usedPluginIds: MutableSet<String>,
        usedAppletIds: MutableSet<String>,
        usedLayoutIds: MutableSet<String>,
        usedLauncherIds: MutableSet<String>,
        usedWallpaperIds: MutableSet<String>,
        usedKeybindIds: MutableSet<String>,
    ) {
        usedPluginIds += instance.metadata.id
        instance.contributions.applets.forEach { usedAppletIds += it.id }
        instance.contributions.layouts.forEach { usedLayoutIds += it.id }
        instance.contributions.launchers.forEach { usedLauncherIds += it.id }
        instance.contributions.wallpapers.forEach { usedWallpaperIds += it.id }
        instance.contributions.keybinds.forEach { usedKeybindIds += it.id }
    }

    private fun publishState(nextRecords: List<PluginRecord>) {
        val loaded = loadedByPath.values.toList()
        records = nextRecords
        activeApplets = loaded.flatMap { it.contributions.applets }
        activeLayouts = loaded.flatMap { it.contributions.layouts }
        activeLaunchers = loaded.flatMap { it.contributions.launchers }
        activeWallpapers = loaded.flatMap { it.contributions.wallpapers }
        activeKeybinds = loaded.flatMap { instance ->
            val ownerId = pluginKeybindOwnerId(instance.metadata.id)
            instance.contributions.keybinds.map { spec ->
                OwnedPluginKeybind(instance.metadata.id, ownerId, spec)
            }
        }
    }

    private fun buildRecord(
        inspection: JarInspection,
        trustDecision: TrustDecision,
        pluginId: String,
        metadata: PluginMetadata?,
        enabled: Boolean,
        state: PluginLoadState,
        summary: PluginContributionSummary = PluginContributionSummary(),
    ): PluginRecord = PluginRecord(
        pluginId = pluginId,
        displayName = metadata?.name
            ?: inspection.manifest.name
            ?: inspection.fileName.removeSuffix(".jar"),
        version = metadata?.version ?: inspection.manifest.version ?: "unknown",
        description = metadata?.description ?: inspection.manifest.description.orEmpty(),
        author = metadata?.author ?: inspection.manifest.author.orEmpty(),
        inspection = inspection,
        trustDecision = trustDecision,
        enabled = enabled,
        state = state,
        summary = summary,
    )

    private fun fallbackPluginId(inspection: JarInspection): String =
        inspection.fileName.removeSuffix(".jar").ifBlank { inspection.jarSha256.take(12) }

    private sealed interface LoadOutcome {
        data class Success(val instance: LoadedPluginInstance) : LoadOutcome
        data class Failure(val reason: String) : LoadOutcome
    }

    private class LoadedPluginInstance(
        val jarPath: Path,
        val jarSha256: String,
        val metadata: PluginMetadata,
        val plugin: KonsPlugin,
        val contributions: PluginContributions,
        val classLoader: PluginClassLoader,
        val scope: CoroutineScope,
    ) {
        val summary: PluginContributionSummary = PluginContributionSummary(
            appletLabels = contributions.applets.map { it.label },
            layoutLabels = contributions.layouts.map { it.label },
            launcherLabels = contributions.launchers.map { it.label },
            wallpaperLabels = contributions.wallpapers.map { it.label },
            keybindLabels = contributions.keybinds.map { it.label },
        )
    }

    companion object {
        fun pluginKeybindOwnerId(pluginId: String): String = "plugin.$pluginId"
    }
}
