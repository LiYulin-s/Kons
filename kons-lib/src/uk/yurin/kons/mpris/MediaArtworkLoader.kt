// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.mpris

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import uk.yurin.kons.lyrics.provider.bodyAsBytesLimited

private const val MAX_ARTWORK_BYTES = 4 * 1024 * 1024
private const val ARTWORK_CACHE_CAPACITY = 16

/**
 * Loads MPRIS `mpris:artUrl` artwork from local `file://` paths or HTTP(S) URLs
 * and decodes them with Skia into Compose [ImageBitmap]s, bounded by an LRU cache.
 */
class MediaArtworkLoader(
    private val httpClient: HttpClient,
) {
    private val cacheLock = Any()
    private val fetchMutex = Mutex()
    private val cache = object : LinkedHashMap<String, ImageBitmap>(ARTWORK_CACHE_CAPACITY, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean =
            size > ARTWORK_CACHE_CAPACITY
    }

    suspend fun load(artUrl: String?): ImageBitmap? {
        val url = artUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        synchronized(cacheLock) {
            cache[url]?.let { return it }
        }
        return fetchMutex.withLock {
            synchronized(cacheLock) {
                cache[url]?.let { return it }
            }
            val bytes = readBytes(url) ?: return@withLock null
            val bitmap = decodeImage(bytes) ?: return@withLock null
            synchronized(cacheLock) {
                cache[url] = bitmap
            }
            bitmap
        }
    }

    private suspend fun readBytes(url: String): ByteArray? = when {
        url.startsWith("file://", ignoreCase = true) -> withContext(Dispatchers.IO) {
            runCatching {
                val path = Path.of(URI.create(url))
                if (!Files.isRegularFile(path) || Files.size(path) > MAX_ARTWORK_BYTES) return@runCatching null
                Files.readAllBytes(path)
            }.getOrNull()
        }

        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> {
            try {
                httpClient.prepareGet(url).execute { response ->
                    if (response.status.value !in 200..299) null
                    else response.bodyAsBytesLimited(MAX_ARTWORK_BYTES)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
        }

        else -> null
    }

    private fun decodeImage(bytes: ByteArray): ImageBitmap? = runCatching {
        Image.makeFromEncoded(bytes).use { it.toComposeImageBitmap() }
    }.getOrNull()
}
