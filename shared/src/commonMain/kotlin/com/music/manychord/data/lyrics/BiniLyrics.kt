package com.music.manychord.data.lyrics

import com.music.manychord.platform.ioDispatcher
import io.ktor.http.URLBuilder
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Apple Music TTML from BiniLyrics, indexed by ISRC and track/artist metadata.
 */
object BiniLyrics {

    private const val BASE = "https://lyrics-api.binimum.org/"

    data class Match(val isrc: String?, val lines: List<LyricLine>)

    internal suspend fun identify(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        isrc: String? = null,
    ): Hit? = withContext(ioDispatcher) {
        if (!isrc.isNullOrBlank()) {
            return@withContext identifySingle(title, artist, durationMs, album, isrc, title, artist)
        }
        searchQueriesFor(title, artist).firstNotNullOfOrNull { (qTitle, qArtist) ->
            identifySingle(qTitle, qArtist, durationMs, album, null, title, artist)
        } ?: LrcRed.searchByArtistAndDuration(artist, title, durationMs)?.let { lrcHit ->
            val docUrl = lrcHit.isrc?.let(LrcRed::documentUrl) ?: return@let null
            Hit(
                trackName = lrcHit.title,
                artistName = lrcHit.artist,
                albumName = lrcHit.album,
                duration = lrcHit.duration?.toInt(),
                isrc = lrcHit.isrc,
                timingType = "word",
                lyricsUrl = docUrl,
            )
        }
    }

    private fun identifySingle(
        queryTitle: String,
        queryArtist: String,
        durationMs: Long,
        album: String?,
        isrc: String?,
        matchTitle: String,
        matchArtist: String,
    ): Hit? {
        val url = URLBuilder(BASE)
            .apply {
                if (!isrc.isNullOrBlank()) {
                    param("isrc", isrc)
                } else {
                    param("track", queryTitle)
                    param("artist", queryArtist)
                    if (!album.isNullOrBlank()) param("album", album)
                    val seconds = durationMs / 1000
                    if (seconds > 0) param("duration", seconds.toString())
                }
            }
            .buildString()

        val body = lyricsGet(url) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<Response>(body) }.getOrNull()
            ?: return null
        val results = response.results.orEmpty()
        return if (!isrc.isNullOrBlank()) results.firstOrNull() else best(results, matchTitle, matchArtist, durationMs)
    }

    fun best(results: List<Hit>, title: String, artist: String, durationMs: Long): Hit? {
        val asLrcRed = results.map {
            LrcRed.Hit(isrc = it.isrc, title = it.trackName, artist = it.artistName, duration = it.duration?.toDouble())
        }
        val match = LrcRed.best(asLrcRed, title, artist, durationMs) ?: return null
        return results.firstOrNull { it.isrc == match.isrc }
    }

    suspend fun lyricsFor(
        hit: Hit,
        get: suspend (String) -> String? = { lyricsGet(it) },
    ): Match? = withContext(ioDispatcher) {
        val document = hit.lyricsUrl?.takeIf { it.isNotBlank() } ?: return@withContext null
        val ttml = get(document) ?: return@withContext null
        val lines = TtmlLyrics.parse(ttml).takeIf { it.isNotEmpty() } ?: return@withContext null
        Match(hit.isrc?.takeIf { it.isNotBlank() }, lines)
    }

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        isrc: String? = null,
        get: suspend (String) -> String? = { lyricsGet(it) },
    ): Match? = identify(title, artist, durationMs, album, isrc)?.let { lyricsFor(it, get) }

    @Serializable
    data class Response(
        val total: Int? = null,
        val source: String? = null,
        val results: List<Hit>? = null,
    )

    @Serializable
    data class Hit(
        @SerialName("track_name") val trackName: String? = null,
        @SerialName("artist_name") val artistName: String? = null,
        @SerialName("album_name") val albumName: String? = null,
        val duration: Int? = null,
        val isrc: String? = null,
        @SerialName("timing_type") val timingType: String? = null,
        val lyricsUrl: String? = null,
    )
}
