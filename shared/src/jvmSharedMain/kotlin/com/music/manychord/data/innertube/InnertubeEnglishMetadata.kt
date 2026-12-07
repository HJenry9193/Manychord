package com.music.manychord.data.innertube

import com.music.manychord.data.Http
import kotlinx.coroutines.Dispatchers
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Collections
import java.util.concurrent.TimeUnit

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
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

private val englishMetadataCache: MutableMap<String, TrackMetadata> = Collections.synchronizedMap(
    object : LinkedHashMap<String, TrackMetadata>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, TrackMetadata>) = size > 128
    },
)

private val directMetadataHttp by lazy {
    Http.directClient.newBuilder()
        .proxy(java.net.Proxy.NO_PROXY)
        .callTimeout(2_500, TimeUnit.MILLISECONDS)
        .connectTimeout(2_000, TimeUnit.MILLISECONDS)
        .readTimeout(2_500, TimeUnit.MILLISECONDS)
        .build()
}

/**
 * Fetches YouTube Music's official English-localized (`hl="en"`, `gl="US"`) track title and artist
 * via `/youtubei/v1/next` over a direct (proxy-bypassing) connection, so every lyrics & translation
 * lookup can search both the localized (e.g. Korean) and official English names.
 */
suspend fun Innertube.englishTrackMetadata(videoId: String): TrackMetadata? = withContext(Dispatchers.IO) {
    val trimmed = videoId.trim()
    if (!YOUTUBE_VIDEO_ID_REGEX.matches(trimmed)) return@withContext null
    englishMetadataCache[trimmed]?.let { return@withContext it }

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
        val req = Request.Builder()
            .url("$MUSIC_BASE/next?prettyPrint=false&hl=en&gl=US")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("X-Origin", MUSIC_ORIGIN)
            .header("Origin", MUSIC_ORIGIN)
            .header("Referer", "$MUSIC_ORIGIN/")
            .header("X-YouTube-Client-Name", WEB_REMIX_CLIENT_ID)
            .header("X-YouTube-Client-Version", WEB_REMIX_VERSION)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("User-Agent", WEB_USER_AGENT)
            .build()
        directMetadataHttp.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.string() else null
        }
    }.getOrNull() ?: return@withContext null

    val root = runCatching {
        val body = raw.substringAfter(")]}'", raw).trim()
        metadataJson.parseToJsonElement(body) as? JsonObject
    }.getOrNull() ?: return@withContext null

    val parsed = extractTrackMetadataFromNext(root, trimmed) ?: return@withContext null
    englishMetadataCache[trimmed] = parsed
    parsed
}

suspend fun Innertube.browseMobile(browseId: String, params: String? = null): JsonObject = withContext(Dispatchers.IO) {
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

    val req = Request.Builder()
        .url("$MUSIC_BASE/browse?prettyPrint=false")
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .header("X-YouTube-Client-Name", ANDROID_MUSIC_CLIENT_ID)
        .header("X-YouTube-Client-Version", ANDROID_MUSIC_VERSION)
        .header("User-Agent", "com.google.android.apps.youtube.music/$ANDROID_MUSIC_VERSION (Linux; U; Android 14)")
        .build()

    val raw = directMetadataHttp.newCall(req).execute().use { resp ->
        if (resp.isSuccessful) resp.body?.string() else null
    } ?: error("browseMobile failed")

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
