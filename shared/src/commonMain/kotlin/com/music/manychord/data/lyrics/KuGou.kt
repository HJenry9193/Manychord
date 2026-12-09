package com.music.manychord.data.lyrics

import com.music.manychord.platform.ioDispatcher
import io.ktor.http.URLBuilder
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.math.min

/**
 * Line-synced lyrics from KuGou's public mobile/lyrics endpoints.
 */
object KuGou {

    private const val DURATION_TOLERANCE_SECONDS = 8

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(ioDispatcher) {
        val seconds = (durationMs / 1000).toInt()
        val keywords = searchQueriesFor(title, artist)
            .map { (qTitle, qArtist) -> keyword(qTitle, qArtist, album) }
            .distinctBy { it.query }

        val candidate = keywords.firstNotNullOfOrNull { kw ->
            searchSongs(kw, title, artist, seconds)?.firstNotNullOfOrNull { hash ->
                searchLyrics(hash = hash)?.firstOrNull { cand ->
                    matchesCandidate(cand.song, cand.singer, title, artist)
                }
            } ?: searchLyrics(keyword = kw, seconds = seconds)?.firstOrNull { cand ->
                matchesCandidate(cand.song, cand.singer, title, artist) &&
                    (seconds <= 0 || cand.duration <= 0 || abs(cand.duration / 1000 - seconds) <= DURATION_TOLERANCE_SECONDS)
            }
        } ?: return@withContext null

        val lrc = download(candidate.id, candidate.accesskey) ?: return@withContext null
        LrcLib.parseLrc(lrc).takeIf { it.isNotEmpty() }
    }

    private fun searchSongs(
        keyword: Keyword,
        matchTitle: String,
        matchArtist: String,
        seconds: Int,
    ): List<String>? {
        val url = URLBuilder("https://mobileservice.kugou.com/api/v3/search/song")
            .apply {
                param("version", "9108")
                param("plat", "0")
                param("pagesize", "8")
                param("showtype", "0")
                param("keyword", keyword.query)
            }
            .buildString()
        val body = lyricsGet(url) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<SearchSongResponse>(body) }.getOrNull()
        return response?.data?.info.orEmpty()
            .filter { info ->
                (seconds <= 0 || abs(info.duration - seconds) <= DURATION_TOLERANCE_SECONDS) &&
                    matchesCandidate(info.songname, info.singername, matchTitle, matchArtist)
            }
            .sortedBy { abs(it.duration - seconds) }
            .map { it.hash }
    }

    private fun matchesCandidate(
        candidateTitle: String?,
        candidateArtist: String?,
        wantedTitle: String,
        wantedArtist: String,
    ): Boolean {
        if (candidateTitle.isNullOrBlank()) return false
        return LrcRed.matchesTitleAndArtist(
            candidateTitle = candidateTitle,
            candidateArtist = candidateArtist.orEmpty(),
            wantedTitle = wantedTitle,
            wantedArtist = wantedArtist,
        )
    }

    private fun searchLyrics(hash: String? = null, keyword: Keyword? = null, seconds: Int = -1): List<Candidate>? {
        val url = URLBuilder("https://lyrics.kugou.com/search")
            .apply {
                param("ver", "1")
                param("man", "yes")
                param("client", "pc")
                when {
                    hash != null -> param("hash", hash)
                    keyword != null -> {
                        param("keyword", keyword.query)
                        if (seconds > 0) param("duration", (seconds * 1000).toString())
                    }
                    else -> return null
                }
            }
            .buildString()
        val body = lyricsGet(url) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<SearchLyricsResponse>(body) }.getOrNull()
        return response?.candidates
    }

    private fun download(id: String, accessKey: String): String? {
        val url = URLBuilder("https://lyrics.kugou.com/download")
            .apply {
                param("fmt", "lrc")
                param("charset", "utf8")
                param("client", "pc")
                param("ver", "1")
                param("id", id)
                param("accesskey", accessKey)
            }
            .buildString()
        val body = lyricsGet(url) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<DownloadResponse>(body) }.getOrNull()
            ?: return null
        val decoded = runCatching {
            Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)
                .decode(response.content.trim())
                .decodeToString()
        }.getOrNull() ?: return null
        return decoded.stripCredits().takeUnless { it.isInstrumentalNotice() }
    }

    private fun keyword(title: String, artist: String, album: String?) = Keyword(
        buildString {
            append(title.stripParenthetical())
            append(" - ")
            append(artist.stripParenthetical())
            if (!album.isNullOrBlank()) {
                append(' ')
                append(album)
            }
        },
    )

    private fun String.stripParenthetical(): String =
        replace(Regex("""[(（].*?[)）]"""), "").trim().ifBlank { this }

    fun String.stripCredits(): String {
        val lines = lineSequence().filter { STAMPED.matches(it) }.toList()
        if (lines.isEmpty()) return ""
        val headLimit = min(30, lines.lastIndex)
        val headCut = (headLimit downTo 0).firstOrNull { CREDIT.matches(lines[it]) }?.let { it + 1 } ?: 0
        val body = lines.drop(headCut)
        val tailLimit = min(30, body.lastIndex)
        val tailCut = (0..tailLimit).firstOrNull { CREDIT.matches(body[body.lastIndex - it]) }?.let { it + 1 } ?: 0
        return body.dropLast(tailCut).joinToString("\n")
    }

    fun String.isInstrumentalNotice(): Boolean {
        val lines = lineSequence().map { it.replace(STAMP, "").trim() }.filter { it.isNotEmpty() }.toList()
        return lines.isNotEmpty() && lines.all { INSTRUMENTAL.containsMatchIn(it) }
    }

    fun isInstrumentalNotice(lines: List<LyricLine>): Boolean {
        val sung = lines.map { it.text.trim() }.filter { it.isNotEmpty() }
        return sung.isNotEmpty() && sung.all { INSTRUMENTAL.containsMatchIn(it) }
    }

    private val STAMP = Regex("""\[\d{2}:\d{2}\.\d{2,3}]""")
    private val INSTRUMENTAL = Regex("""纯音乐.*欣赏""")
    private val STAMPED = Regex("""\[\d{2}:\d{2}\.\d{2,3}].*""")
    private val CREDIT = Regex(""".+][^\[]+[:：].+""")

    private class Keyword(val query: String)

    @Serializable
    private data class SearchSongResponse(val data: Data? = null) {
        @Serializable
        data class Data(val info: List<Info> = emptyList())

        @Serializable
        data class Info(
            val hash: String,
            val duration: Int = -1,
            val songname: String? = null,
            val singername: String? = null,
        )
    }

    @Serializable
    private data class SearchLyricsResponse(val candidates: List<Candidate> = emptyList())

    @Serializable
    private data class Candidate(
        val id: String,
        val accesskey: String,
        val song: String? = null,
        val singer: String? = null,
        val duration: Int = -1,
    )

    @Serializable
    private data class DownloadResponse(val content: String = "")
}
