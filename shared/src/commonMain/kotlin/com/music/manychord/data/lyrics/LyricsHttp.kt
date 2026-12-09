package com.music.manychord.data.lyrics

import com.music.manychord.platform.HttpRequest
import com.music.manychord.platform.NetHttp
import kotlinx.serialization.json.Json

/**
 * Shared plumbing for the lyric providers.
 *
 * They are all raced against each other by [LyricsRepository], so a provider
 * that hangs holds up the whole lookup. [LYRICS_TIMEOUT_MS] is deliberately
 * far shorter than stream-oriented timeouts: a lyric that arrives after the
 * second chorus is of no use to anyone, and the fallbacks behind it are the
 * better answer.
 */
private const val LYRICS_TIMEOUT_MS = 6_000L
private const val LYRICS_CONNECT_TIMEOUT_MS = 3_000L

internal const val LYRICS_AGENT = "Manychord (https://github.com/HJenry9193/Manychord)"

val lyricsJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** Body of a successful GET, or null for any failure at all. */
internal fun lyricsGet(url: String): String? = runCatching {
    val response = NetHttp.execute(
        HttpRequest(
            url = url,
            headers = mapOf(
                "User-Agent" to LYRICS_AGENT,
                "Accept" to "application/json",
            ),
            callTimeoutMs = LYRICS_TIMEOUT_MS,
            connectTimeoutMs = LYRICS_CONNECT_TIMEOUT_MS,
            bypassProxy = true,
        ),
    )
    if (response.isSuccessful) response.text() else null
}.getOrNull()

/** Body of an authenticated provider GET without service-specific browser headers. */
internal fun lyricsGetBearer(url: String, bearer: String): String? = runCatching {
    if (bearer.isBlank()) return null
    val response = NetHttp.execute(
        HttpRequest(
            url = url,
            headers = mapOf(
                "User-Agent" to LYRICS_AGENT,
                "Accept" to "application/json, text/plain, */*",
                "Authorization" to "Bearer $bearer",
            ),
            callTimeoutMs = 15_000L,
            connectTimeoutMs = 10_000L,
            bypassProxy = true,
        ),
    )
    if (response.isSuccessful) response.text() else null
}.getOrNull()

/**
 * [lyricsGet], with a bearer token and the headers Apple's own web player
 * sends alongside one — `amp-api.music.apple.com` answers a token with no
 * `Origin` at all the same way it answers a wrong one, with a 403.
 */
internal fun lyricsGetAuthorized(url: String, bearer: String): String? = runCatching {
    val response = NetHttp.execute(
        HttpRequest(
            url = url,
            headers = mapOf(
                "User-Agent" to LYRICS_AGENT,
                "Accept" to "application/json",
                "Authorization" to "Bearer $bearer",
                "Origin" to "https://music.apple.com",
                "Referer" to "https://music.apple.com/",
            ),
            callTimeoutMs = LYRICS_TIMEOUT_MS,
            connectTimeoutMs = LYRICS_CONNECT_TIMEOUT_MS,
            bypassProxy = true,
        ),
    )
    if (response.isSuccessful) response.text() else null
}.getOrNull()
