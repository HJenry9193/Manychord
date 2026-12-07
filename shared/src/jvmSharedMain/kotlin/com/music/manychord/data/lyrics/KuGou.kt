package com.music.manychord.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.Base64
import kotlin.math.abs
import kotlin.math.min

/**
 * Line-synced lyrics from KuGou's public mobile/lyrics endpoints — a Chinese
 * catalogue, but one that also carries a great many English and Hindi tracks
 * that the other four sources simply don't have.
 *
 * Three unauthenticated calls, chained: search the song to get its audio
 * fingerprint (`hash`), search lyrics candidates against that hash, then
 * download the winning candidate. A search by keyword alone (skipping the
 * hash) is kept as the fallback that catches everything the first two miss.
 */
object KuGou {

    private const val DURATION_TOLERANCE_SECONDS = 8

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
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

    /**
     * Song hashes worth trying, restricted to cuts within
     * [DURATION_TOLERANCE_SECONDS] of the track being played AND matching the
     * requested title and artist — otherwise the first result for a common
     * title (e.g. "회전목마") is a completely different song by another artist.
     */
    private fun searchSongs(
        keyword: Keyword,
        matchTitle: String,
        matchArtist: String,
        seconds: Int,
    ): List<String>? {
        val url = "https://mobileservice.kugou.com/api/v3/search/song".toHttpUrl().newBuilder()
            .addQueryParameter("version", "9108")
            .addQueryParameter("plat", "0")
            .addQueryParameter("pagesize", "8")
            .addQueryParameter("showtype", "0")
            .addQueryParameter("keyword", keyword.query)
            .build()
        val body = lyricsGet(url.toString()) ?: return null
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
        val builder = "https://lyrics.kugou.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("ver", "1")
            .addQueryParameter("man", "yes")
            .addQueryParameter("client", "pc")
        when {
            hash != null -> builder.addQueryParameter("hash", hash)
            keyword != null -> {
                builder.addQueryParameter("keyword", keyword.query)
                if (seconds > 0) builder.addQueryParameter("duration", (seconds * 1000).toString())
            }
            else -> return null
        }
        val body = lyricsGet(builder.build().toString()) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<SearchLyricsResponse>(body) }.getOrNull()
        return response?.candidates
    }

    private fun download(id: String, accessKey: String): String? {
        val url = "https://lyrics.kugou.com/download".toHttpUrl().newBuilder()
            .addQueryParameter("fmt", "lrc")
            .addQueryParameter("charset", "utf8")
            .addQueryParameter("client", "pc")
            .addQueryParameter("ver", "1")
            .addQueryParameter("id", id)
            .addQueryParameter("accesskey", accessKey)
            .build()
        val body = lyricsGet(url.toString()) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<DownloadResponse>(body) }.getOrNull()
            ?: return null
        val decoded = runCatching {
            Base64.getDecoder().decode(response.content).toString(Charsets.UTF_8)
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

    /**
     * KuGou's lyric files open and close with uncredited lines — songwriter,
     * composer, arranger — that carry a real timestamp and would otherwise be
     * sung as the first and last lines of the song. Cut the same way the
     * source client does: from either end, up to the first/last line matching
     * "label: value", and only within the first and last 30 lines so a legit
     * lyric that happens to contain a colon deep in the song is left alone.
     */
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

    /**
     * For a song it has no words for, KuGou still hands back a "lyric" — a
     * single stamped "纯音乐，请欣赏" ("pure music, please enjoy") or a longer
     * variant of it. Treat a file made of nothing but that notice as no lyrics
     * at all, so the next source gets a turn instead of the notice being sung.
     */
    fun String.isInstrumentalNotice(): Boolean {
        val lines = lineSequence().map { it.replace(STAMP, "").trim() }.filter { it.isNotEmpty() }.toList()
        return lines.isNotEmpty() && lines.all { INSTRUMENTAL.containsMatchIn(it) }
    }

    /**
     * The same notice once parsed, from whichever source relays KuGou's or
     * QQ's catalogue (BetterLyrics Portato is QQ's): [LyricsRepository] asks
     * this of every answer, so none of them sings it.
     */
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
