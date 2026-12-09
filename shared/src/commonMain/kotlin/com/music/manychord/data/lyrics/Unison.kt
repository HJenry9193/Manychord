package com.music.manychord.data.lyrics

import com.music.manychord.platform.ioDispatcher
import io.ktor.http.URLBuilder
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * Community-submitted lyrics database (`unison.boidu.dev`).
 */
object Unison {

    private const val BASE = "https://unison.boidu.dev/lyrics"

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(ioDispatcher) {
        searchQueriesFor(title, artist).firstNotNullOfOrNull { (qTitle, qArtist) ->
            val url = URLBuilder(BASE)
                .apply {
                    param("song", qTitle)
                    param("artist", qArtist)
                    if (!album.isNullOrBlank()) param("album", album)
                    val seconds = durationMs / 1000
                    if (seconds > 0) param("duration", seconds.toString())
                }
                .buildString()

            val body = lyricsGet(url) ?: return@firstNotNullOfOrNull null
            val response = runCatching { lyricsJson.decodeFromString<Response>(body) }.getOrNull()
                ?: return@firstNotNullOfOrNull null
            if (response.success != true) return@firstNotNullOfOrNull null
            linesOf(response.data ?: return@firstNotNullOfOrNull null)
        }
    }

    fun linesOf(data: Entry): List<LyricLine>? {
        val text = data.lyrics?.takeIf { it.isNotBlank() } ?: return null
        val lines = when {
            data.format.equals(TTML, ignoreCase = true) -> TtmlLyrics.parse(text)
            data.syncType.equals(PLAIN, ignoreCase = true) -> plain(text)
            else -> EnhancedLrc.parse(text).takeIf { it.isNotEmpty() } ?: LrcLib.parseLrc(text)
        }
        return lines.takeIf { it.isNotEmpty() }
    }

    private fun plain(text: String): List<LyricLine> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { LyricLine(timeMs = 0, text = it) }
        .toList()

    private const val TTML = "ttml"
    private const val PLAIN = "plain"

    @Serializable
    data class Response(
        val success: Boolean? = null,
        val data: Entry? = null,
    )

    @Serializable
    data class Entry(
        val song: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val lyrics: String? = null,
        val format: String? = null,
        val syncType: String? = null,
        val confidence: String? = null,
        val voteCount: Int? = null,
    )
}
