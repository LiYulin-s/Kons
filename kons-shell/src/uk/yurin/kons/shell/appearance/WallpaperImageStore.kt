package uk.yurin.kons.shell.appearance

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.portal.wallpaper.PortalWallpaperImage
import uk.yurin.kons.portal.wallpaper.WallpaperPortalCapabilities
import uk.yurin.kons.shell.settings.SettingsHost

/** This capability is session-owned and starts no jobs; the request and settings actor own all work. */
internal class ShellWallpaperPortal(
    private val settings: SettingsHost,
    dataHome: Path = XdgDirs().dataHome,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val directory = dataHome.resolve("kons/wallpapers").toAbsolutePath()
    // A same-hash request cannot observe a copy while its creator is deciding whether to remove it.
    private val transaction = Mutex()
    val capabilities = WallpaperPortalCapabilities(::prepareWallpaperImage, ::applyImage)

    private suspend fun applyImage(image: PortalWallpaperImage): Result<Unit> = transaction.withLock {
        currentCoroutineContext().ensureActive()
        var copy: ManagedCopy? = null
        var failure: Throwable? = null
        try {
            settings.hydrate()
            currentCoroutineContext().ensureActive()
            // Assign inside the non-cancellable region, so cancellation cannot lose ownership of a new copy.
            withContext(NonCancellable) { copy = withContext(io) { copyImage(image) } }
            currentCoroutineContext().ensureActive()
            val path = checkNotNull(copy).path.toString()
            settings.applyWallpaper(settings.state.wallpaperKind.copy(imagePath = path))
        } catch (cancellation: CancellationException) {
            failure = cancellation
            throw cancellation
        } catch (error: Exception) {
            failure = error
            Result.failure(error)
        } finally {
            val written = copy
            if (written != null && written.created && !settings.referencesWallpaper(written.path.toString())) {
                withContext(NonCancellable + io) {
                    try {
                        Files.deleteIfExists(written.path)
                    } catch (error: Exception) {
                        val original = failure
                        if (original != null) original.addSuppressed(error) else throw error
                    }
                }
            }
        }
    }

    private fun copyImage(image: PortalWallpaperImage): ManagedCopy {
        require(image.extension.isNotEmpty() && image.extension.all { it in 'a'..'z' || it in '0'..'9' }) { "Invalid detected image format" }
        val hash = MessageDigest.getInstance("SHA-256").digest(image.encoded)
        Files.createDirectories(directory)
        val target = directory.resolve("${HexFormat.of().formatHex(hash)}.${image.extension}")
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            requireExistingImage(target, hash)
            return ManagedCopy(target, false)
        }
        val temporary = Files.createTempFile(directory, ".wallpaper-", ".tmp")
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val bytes = ByteBuffer.wrap(image.encoded)
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE)
            return ManagedCopy(target, true)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun requireExistingImage(path: Path, expectedHash: ByteArray) {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Stored wallpaper is not a regular file" }
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), digest).use {
            it.transferTo(java.io.OutputStream.nullOutputStream())
        }
        require(digest.digest().contentEquals(expectedHash)) { "Stored wallpaper has changed" }
    }

    private data class ManagedCopy(val path: Path, val created: Boolean)
}
