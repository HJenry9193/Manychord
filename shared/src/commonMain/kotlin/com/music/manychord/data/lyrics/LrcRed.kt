package com.music.manychord.data.lyrics

import com.music.manychord.platform.ioDispatcher
import com.music.manychord.platform.normalizeNfd
import io.ktor.http.URLBuilder
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlin.math.abs

/**
 * lrc.red — Apple Music TTML, per-syllable, filed by ISRC.
 */
object LrcRed {

    private const val BASE = "https://lrc.red/"
    private const val DURATION_TOLERANCE_SECONDS = 3.0
    private val ISRC = Regex("""[A-Z]{2}[A-Z0-9]{3}\d{7}""")

    fun documentUrl(isrc: String): String? =
        isrc.trim().uppercase().takeIf { ISRC.matches(it) }?.let { "${BASE}s/$it.ttml" }

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        isrc: String? = null,
        get: suspend (String) -> String? = { lyricsGet(it) },
    ): List<LyricLine>? = withContext(ioDispatcher) {
        val known = isrc?.let(::documentUrl)
        if (known != null) document(known, get)?.let { return@withContext it }

        val queries = searchQueriesFor(title, artist)
        val hit = queries.firstNotNullOfOrNull { (qTitle, qArtist) ->
            search(qTitle, qArtist, title, artist, durationMs)
        } ?: searchByArtistAndDuration(artist, title, durationMs)
            ?: return@withContext null
        val found = hit.isrc?.let(::documentUrl)?.takeIf { it != known } ?: return@withContext null
        document(found, get)
    }

    private suspend fun document(url: String, get: suspend (String) -> String?): List<LyricLine>? =
        get(url)?.let(TtmlLyrics::parse)?.takeIf { it.isNotEmpty() }

    private fun search(
        queryTitle: String,
        queryArtist: String,
        matchTitle: String,
        matchArtist: String,
        durationMs: Long,
    ): Hit? {
        val url = URLBuilder("${BASE}search.json")
            .apply { param("q", "$queryTitle $queryArtist".trim()) }
            .buildString()
        val body = lyricsGet(url) ?: return null
        val hits = runCatching { lyricsJson.decodeFromString<Response>(body) }.getOrNull()?.hits
            ?: return null
        return best(hits, matchTitle, matchArtist, durationMs)
    }

    internal fun searchByArtistAndDuration(
        artist: String,
        wantedTitle: String,
        durationMs: Long,
    ): Hit? {
        if (durationMs <= 0L) return null
        val hasNonLatinTitle = wantedTitle.anyCodePoint { cp ->
            cp.isUnicodeLetter() && cp.lyricScript() != LyricScript.LATIN
        }
        if (!hasNonLatinTitle) return null

        val wantedArtists = artist.artistCandidatesForLyricsSearch()
            .flatMap(::artistsOf)
            .toSet()
        if (wantedArtists.isEmpty()) return null
        val wantedVersion = versionOf(wantedTitle)
        val seconds = durationMs / 1000.0

        for (candidateArtist in artist.artistCandidatesForLyricsSearch()) {
            if (candidateArtist.isBlank()) continue
            val url = URLBuilder("${BASE}search.json")
                .apply { param("q", candidateArtist.trim()) }
                .buildString()
            val body = lyricsGet(url) ?: continue
            val hits = runCatching { lyricsJson.decodeFromString<Response>(body) }.getOrNull()?.hits
                ?: continue

            val matchingArtistAndDuration = hits.filter { hit ->
                val name = hit.title ?: return@filter false
                val dur = hit.duration ?: return@filter false
                val hitArtists = hit.artist.orEmpty().artistCandidatesForLyricsSearch()
                    .flatMap(::artistsOf)
                    .toSet()
                hit.isrc?.let(::documentUrl) != null &&
                    hitArtists.any { it in wantedArtists } &&
                    versionOf(name) == wantedVersion &&
                    abs(dur - seconds) <= 2.5
            }
            if (matchingArtistAndDuration.size == 1) {
                return matchingArtistAndDuration.single()
            }
        }
        return null
    }

    fun best(hits: List<Hit>, title: String, artist: String, durationMs: Long): Hit? {
        val seconds = durationMs / 1000.0

        fun distance(hit: Hit): Double =
            if (durationMs > 0 && hit.duration != null) abs(hit.duration - seconds) else 0.0

        return hits
            .filter { hit ->
                val name = hit.title ?: return@filter false
                hit.isrc?.let(::documentUrl) != null &&
                    matchesTitleAndArtist(name, hit.artist.orEmpty(), title, artist) &&
                    distance(hit) <= DURATION_TOLERANCE_SECONDS
            }
            .minByOrNull(::distance)
    }

    internal fun matchesTitleAndArtist(
        candidateTitle: String,
        candidateArtist: String,
        wantedTitle: String,
        wantedArtist: String,
    ): Boolean {
        val wantedTitles = wantedTitle.titleCandidatesForLyricsSearch()
            .map(::coreOf)
            .filter { it.isNotEmpty() }
            .toSet()
            .ifEmpty { setOf(coreOf(wantedTitle)) }
        val candidateTitles = candidateTitle.titleCandidatesForLyricsSearch()
            .map(::coreOf)
            .filter { it.isNotEmpty() }
            .toSet()
            .ifEmpty { setOf(coreOf(candidateTitle)) }
        val wantedVersion = versionOf(wantedTitle)
        val wantedArtists = wantedArtist.artistCandidatesForLyricsSearch(fromTitle = wantedTitle)
            .flatMap(::artistsOf)
            .toSet()
        val candidateArtists = candidateArtist.artistCandidatesForLyricsSearch(fromTitle = candidateTitle)
            .flatMap(::artistsOf)
            .toSet()

        return candidateTitles.any { it in wantedTitles } &&
            versionOf(candidateTitle) == wantedVersion &&
            (wantedArtists.isEmpty() || candidateArtists.any { it in wantedArtists })
    }

    private fun coreOf(title: String): String =
        normalized(title.replace(BRACKETED, " ").substringBefore(" - "))
            .ifEmpty { normalized(title) }

    private fun versionOf(title: String): Set<String> {
        val primary = title.substringBefore(MULTI_CANDIDATE_SEPARATOR).ifBlank { title }
        val extras = BRACKETED.findAll(primary).joinToString(" ") { it.value } +
            " " + primary.substringAfter(" - ", "")
        return normalized(extras).split(' ').filter { it in VERSION_WORDS }.toSet()
    }

    private fun artistsOf(artist: String): Set<String> =
        artist.split(ARTIST_SEPARATORS).map(::normalized).filter { it.isNotEmpty() }.toSet()

    private fun normalized(value: String): String =
        normalizeNfd(value)
            .replace(COMBINING_MARKS, "")
            .lowercase()
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .replace(WHITESPACE, " ")
            .trim()

    private val BRACKETED = Regex("""[(\[][^)\]]*[)\]]""")
    private val COMBINING_MARKS = Regex("""\p{Mn}+""")
    private val WHITESPACE = Regex("""\s+""")
    private val ARTIST_SEPARATORS = Regex(
        """\s*(?:,|&|;|/|\s+and\s+|\s+x\s+|\s+with\s+|\s+feat\.?\s+|\s+ft\.?\s+)\s*""",
        RegexOption.IGNORE_CASE,
    )

    private val VERSION_WORDS = setOf(
        "live", "remix", "remixed", "mix", "acoustic", "unplugged", "instrumental",
        "karaoke", "cappella", "acapella", "demo", "edit", "version", "cover",
        "sped", "slowed", "reverb", "nightcore", "lofi", "orchestral", "extended",
    )

    @Serializable
    data class Response(
        val hits: List<Hit>? = null,
        val next: String? = null,
    )

    @Serializable
    data class Hit(
        val isrc: String? = null,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val year: Int? = null,
        val duration: Double? = null,
    )
}
