package uk.yurin.kons.lyrics.host

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import uk.yurin.kons.lyrics.provider.TitleMatcher
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

@Serializable
data class CachedLyricsRecord(
    val version: Int = 1,
    val found: Boolean,
    val rawLyrics: String? = null,
    val provider: String? = null,
    val offsetMs: Int = 0,
    val fetchedAtEpochMs: Long,
)

class LyricsCacheStore(
    val baseDir: Path,
    val negativeTtlMs: Long = DEFAULT_NEGATIVE_TTL_MS,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun cacheKey(
        title: String,
        artist: String,
        durationMs: Long,
    ): String {
        val normTitle = TitleMatcher.normalizeTitle(title)
        val normArtist = TitleMatcher.normalizeName(artist)
        val bucketMs = (durationMs.coerceAtLeast(0L) / DURATION_BUCKET_MS) * DURATION_BUCKET_MS
        val raw = "$normTitle|$normArtist|$bucketMs"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun read(
        key: String,
        nowEpochMs: Long = System.currentTimeMillis(),
        allowExpiredNegative: Boolean = false,
    ): CachedLyricsRecord? {
        val file = recordPath(key)
        if (!Files.isRegularFile(file)) return null
        val record = runCatching {
            json.decodeFromString(CachedLyricsRecord.serializer(), Files.readString(file, Charsets.UTF_8))
        }.getOrNull() ?: return null
        if (!record.found && !allowExpiredNegative) {
            val ageMs = nowEpochMs - record.fetchedAtEpochMs
            if (ageMs < 0L || ageMs >= negativeTtlMs) return null
        }
        return record
    }

    fun write(
        key: String,
        record: CachedLyricsRecord,
    ) {
        Files.createDirectories(baseDir)
        val target = recordPath(key)
        val tmp = Files.createTempFile(baseDir, ".$key.", ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(CachedLyricsRecord.serializer(), record), Charsets.UTF_8)
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    fun updateOffset(
        key: String,
        offsetMs: Int,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): CachedLyricsRecord? {
        val existing = read(key, nowEpochMs = nowEpochMs, allowExpiredNegative = true) ?: return null
        val updated = existing.copy(offsetMs = offsetMs)
        write(key, updated)
        return updated
    }

    private fun recordPath(key: String): Path {
        val safeKey = key.filter { it in 'a'..'f' || it in '0'..'9' }.ifEmpty { "invalid" }
        return baseDir.resolve("$safeKey.json")
    }

    companion object {
        const val DEFAULT_NEGATIVE_TTL_MS: Long = 7L * 24L * 60L * 60L * 1000L
        private const val DURATION_BUCKET_MS: Long = 2_000L

        fun default(): LyricsCacheStore {
            val cacheHome = System.getenv("XDG_CACHE_HOME")
                ?.takeIf { it.isNotBlank() }
                ?.let { Path.of(it) }
                ?: Path.of(System.getProperty("user.home"), ".cache")
            return LyricsCacheStore(cacheHome.resolve("kons").resolve("lyrics"))
        }
    }
}
