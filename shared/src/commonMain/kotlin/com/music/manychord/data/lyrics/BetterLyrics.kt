package com.music.manychord.data.lyrics

import com.music.manychord.platform.ioDispatcher
import io.ktor.http.URLBuilder
import kotlinx.coroutines.withContext

/**
 * Word-timed lyrics from BetterLyrics — the backend behind the YouTube Music
 * browser extension of the same name.
 */
object BetterLyrics {

    private const val BASE = "https://lyrics-api.boidu.dev/getLyrics"
    private const val PORTATO = "https://lyrics-api.boidu.dev/qq/getLyrics"

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = fetch(BASE, title, artist, durationMs, album)

    /** QQ Music's karaoke timings through BetterLyrics' Portato endpoint. */
    suspend fun portato(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = fetch(PORTATO, title, artist, durationMs, album)

    private suspend fun fetch(
        endpoint: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
    ): List<LyricLine>? = withContext(ioDispatcher) {
        searchQueriesFor(title, artist).firstNotNullOfOrNull { (qTitle, qArtist) ->
            val url = URLBuilder(endpoint)
                .apply {
                    param("s", qTitle)
                    param("a", qArtist)
                    val seconds = durationMs / 1000
                    if (seconds > 0) param("d", seconds.toString())
                    if (!album.isNullOrBlank()) param("al", album)
                }
                .buildString()

            lyricsGet(url)?.let(ProviderLyrics::parse)?.takeIf { it.isNotEmpty() }
        }
    }
}
