/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Adapted for Kons (trimmed from Metrolist BoundedResponse.kt, LyricsResponse.kt, ScrobbleHttp.kt).
 */

package uk.yurin.kons.lyrics.provider

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.io.readByteArray

fun createLyricsHttpClient(): HttpClient = HttpClient(CIO) {
    expectSuccess = false
    install(HttpTimeout) {
        requestTimeoutMillis = 12_000L
        connectTimeoutMillis = 10_000L
        socketTimeoutMillis = 10_000L
    }
}

suspend fun HttpResponse.bodyAsTextLimited(maxBytes: Int): String? =
    bodyAsBytesLimited(maxBytes)?.decodeToString()

suspend fun HttpResponse.bodyAsBytesLimited(maxBytes: Int): ByteArray? {
    require(maxBytes > 0)
    val channel = bodyAsChannel()
    try {
        if (headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { it > maxBytes } == true) return null
        val bytes = channel.readBuffer(maxBytes + 1L).readByteArray()
        if (bytes.size > maxBytes) return null
        return bytes
    } finally {
        channel.cancel(null)
    }
}

internal data class TextResponse(
    val status: HttpStatusCode,
    val headers: Headers,
    val body: String?,
)

internal suspend fun HttpStatement.readTextLimited(maxBytes: Int): TextResponse =
    execute { response -> TextResponse(response.status, response.headers, response.bodyAsTextLimited(maxBytes)) }

internal fun HttpRequestBuilder.expectMissingLyrics() {
    // No-op in Kons; providers read status explicitly via HttpStatement.readLyricsText.
}

internal class LyricsHttpStatusException(
    val statusCode: Int,
) : IllegalStateException("Lyrics request failed with HTTP $statusCode")

internal suspend fun HttpStatement.readLyricsText(maxBytes: Int = 1024 * 1024): String? {
    var waitedMs = 0L
    for (attempt in 0..2) {
        val response = readTextLimited(maxBytes)
        if (response.status == HttpStatusCode.ServiceUnavailable && attempt < 2) {
            val retryAfter = response.headers[HttpHeaders.RetryAfter]
            val seconds = retryAfter?.trim()?.toLongOrNull()
            val requestedDelay =
                if (seconds != null) {
                    if (seconds !in 0..5) throw LyricsHttpStatusException(response.status.value)
                    seconds * 1_000L
                } else {
                    if (!retryAfter.isNullOrBlank() && retryAfter.all { it.isDigit() }) {
                        throw LyricsHttpStatusException(response.status.value)
                    }
                    parseRetryAfter(retryAfter) ?: 0L
                }
            val waitMs = maxOf(500L shl attempt, requestedDelay)
            if (waitMs > 5_000L - waitedMs) throw LyricsHttpStatusException(response.status.value)
            delay(waitMs)
            waitedMs += waitMs
            continue
        }
        if (response.status == HttpStatusCode.NotFound || response.status == HttpStatusCode.NoContent) return null
        if (!response.status.isSuccess()) throw LyricsHttpStatusException(response.status.value)
        return checkNotNull(response.body) { "Lyrics response exceeds size limit" }
    }
    error("Lyrics retry budget exhausted")
}

internal fun parseRetryAfter(value: String?): Long? {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return null
    text.toLongOrNull()?.let { return it.coerceAtLeast(0L) * 1000L }
    val targetMs = runCatching {
        ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull() ?: return null
    return (targetMs - Instant.now().toEpochMilli()).coerceAtLeast(0L)
}
