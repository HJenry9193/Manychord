package com.music.manychord.data.innertube

import com.music.manychord.platform.HttpRequest
import com.music.manychord.platform.NetHttp
import com.music.manychord.platform.ioDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

data class TrackMetadata(val title: String, val artist: String)

private val YOUTUBE_VIDEO_ID_REGEX = Regex("""[A-Za-z0-9_-]{11}""")
private const val MUSIC_BASE = "https://music.youtube.com/youtubei/v1"
private const val MUSIC_ORIGIN = "https://music.youtube.com"
private const val WEB_REMIX_CLIENT_ID = "67"
private const val WEB_REMIX_VERSION = "1.20250101.01.00"
private const val ANDROID_MUSIC_CLIENT_ID = "21"
private const val ANDROID_MUSIC_VERSION = "7.21.50"
private const val WEB_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private val metadataJson = Json { ignoreUnknownKeys = true; isLenient = true }

private val cacheLock = SynchronizedObject()
private val englishMetadataCache = LinkedHashMap<String, TrackMetadata>()

/**
 * Fetches YouTube Music's official English-localized (`hl="en"`, `gl="US"`) track title and artist
 * via `/youtubei/v1/next` using the configured YouTube route (`bypassProxy = false`), so every
 * lyrics & translation lookup can search both the localized (e.g. Korean) and official English names.
 */
suspend fun Innertube.englishTrackMetadata(videoId: String): TrackMetadata? = withContext(ioDispatcher) {
    val trimmed = videoId.trim()
    if (!YOUTUBE_VIDEO_ID_REGEX.matches(trimmed)) return@withContext null
    synchronized(cacheLock) {
        englishMetadataCache.remove(trimmed)?.also { englishMetadataCache[trimmed] = it }
    }?.let { return@withContext it }

    val payload = buildJsonObject {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", "WEB_REMIX")
                put("clientVersion", WEB_REMIX_VERSION)
                put("hl", "en")
                put("gl", "US")
            }
            putJsonObject("user") {
                put("lockedSafetyMode", false)
            }
            putJsonObject("request") {
                put("useSsl", true)
            }
        }
        put("videoId", trimmed)
        put("isAudioOnly", true)
    }.toString()

    val raw = runCatching {
        val resp = NetHttp.execute(
            HttpRequest(
                url = "$MUSIC_BASE/next?prettyPrint=false&hl=en&gl=US",
                method = "POST",
                headers = mapOf(
                    "X-Origin" to MUSIC_ORIGIN,
                    "Origin" to MUSIC_ORIGIN,
                    "Referer" to "$MUSIC_ORIGIN/",
                    "X-YouTube-Client-Name" to WEB_REMIX_CLIENT_ID,
                    "X-YouTube-Client-Version" to WEB_REMIX_VERSION,
                    "Accept-Language" to "en-US,en;q=0.9",
                    "User-Agent" to WEB_USER_AGENT,
                ),
                body = payload.encodeToByteArray(),
                contentType = "application/json; charset=utf-8",
                callTimeoutMs = 2_500L,
                connectTimeoutMs = 2_000L,
                bypassProxy = false,
            ),
        )
        if (resp.isSuccessful) resp.text() else null
    }.getOrNull() ?: return@withContext null

    val root = runCatching {
        val body = raw.substringAfter(")]}'", raw).trim()
        metadataJson.parseToJsonElement(body) as? JsonObject
    }.getOrNull() ?: return@withContext null

    val parsed = extractTrackMetadataFromNext(root, trimmed) ?: return@withContext null
    synchronized(cacheLock) {
        englishMetadataCache.remove(trimmed)
        englishMetadataCache[trimmed] = parsed
        if (englishMetadataCache.size > 128) {
            englishMetadataCache.remove(englishMetadataCache.keys.first())
        }
    }
    parsed
}

suspend fun Innertube.browseMobile(browseId: String, params: String? = null): JsonObject = withContext(ioDispatcher) {
    val payload = buildJsonObject {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", "ANDROID_MUSIC")
                put("clientVersion", ANDROID_MUSIC_VERSION)
                put("hl", currentLanguage)
                put("gl", currentRegion)
            }
            putJsonObject("user") {
                put("lockedSafetyMode", false)
            }
            putJsonObject("request") {
                put("useSsl", true)
            }
        }
        put("browseId", browseId)
        params?.let { put("params", it) }
    }.toString()

    val resp = NetHttp.execute(
        HttpRequest(
            url = "$MUSIC_BASE/browse?prettyPrint=false",
            method = "POST",
            headers = mapOf(
                "X-YouTube-Client-Name" to ANDROID_MUSIC_CLIENT_ID,
                "X-YouTube-Client-Version" to ANDROID_MUSIC_VERSION,
                "User-Agent" to "com.google.android.apps.youtube.music/$ANDROID_MUSIC_VERSION (Linux; U; Android 14)",
            ),
            body = payload.encodeToByteArray(),
            contentType = "application/json; charset=utf-8",
            callTimeoutMs = 4_000L,
            connectTimeoutMs = 2_500L,
            bypassProxy = false,
        ),
    )
    val raw = if (resp.isSuccessful) resp.text() else error("browseMobile failed")
    val body = raw.substringAfter(")]}'", raw).trim()
    metadataJson.parseToJsonElement(body) as JsonObject
}

internal fun extractTrackMetadataFromNext(root: JsonObject, videoId: String): TrackMetadata? {
    val renderers = findObjectsNamed(root, "playlistPanelVideoRenderer").toList()
    val panelItem = renderers.firstOrNull {
        (it["videoId"] as? JsonPrimitive)?.contentOrNull == videoId
    } ?: renderers.firstOrNull()

    if (panelItem != null) {
        val title = runsText(panelItem["title"])?.trim().orEmpty()
        val bylineRuns = ((panelItem["longBylineText"] as? JsonObject)?.get("runs") as? JsonArray)
            ?: ((panelItem["shortBylineText"] as? JsonObject)?.get("runs") as? JsonArray)
        val artist = extractArtistsFromBylineRuns(bylineRuns).ifBlank {
            runsText(panelItem["shortBylineText"])?.substringBefore(" • ")?.trim().orEmpty()
        }
        if (title.isNotBlank()) {
            return TrackMetadata(title = title, artist = artist)
        }
    }

    val videoDetails = findObjectsNamed(root, "videoDetails").firstOrNull()
    if (videoDetails != null) {
        val title = (videoDetails["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val author = (videoDetails["author"] as? JsonPrimitive)?.contentOrNull
            ?.removeSuffix(" - Topic")?.trim().orEmpty()
        if (title.isNotBlank()) {
            return TrackMetadata(title = title, artist = author)
        }
    }
    return null
}

private fun extractArtistsFromBylineRuns(runs: JsonArray?): String {
    if (runs == null) return ""
    val artistParts = mutableListOf<String>()
    for (element in runs) {
        val run = element as? JsonObject ?: continue
        val text = (run["text"] as? JsonPrimitive)?.contentOrNull ?: continue
        if (text.contains("•") || text.trim() == "·") break
        artistParts += text
    }
    return artistParts.joinToString("").trim()
}

private fun runsText(element: JsonElement?): String? {
    val obj = element as? JsonObject ?: return (element as? JsonPrimitive)?.contentOrNull
    (obj["simpleText"] as? JsonPrimitive)?.contentOrNull?.let { return it }
    val runs = obj["runs"] as? JsonArray ?: return null
    return runs.mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }
        .joinToString("")
        .takeIf { it.isNotEmpty() }
}

private fun findObjectsNamed(element: JsonElement, name: String): Sequence<JsonObject> = sequence {
    when (element) {
        is JsonObject -> for ((k, v) in element) {
            if (k == name && v is JsonObject) yield(v)
            yieldAll(findObjectsNamed(v, name))
        }
        is JsonArray -> for (v in element) yieldAll(findObjectsNamed(v, name))
        else -> Unit
    }
}
