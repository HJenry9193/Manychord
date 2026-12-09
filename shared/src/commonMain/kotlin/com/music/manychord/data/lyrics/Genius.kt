package com.music.manychord.data.lyrics

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.TextNode
import com.music.manychord.platform.HttpRequest
import com.music.manychord.platform.NetHttp
import com.music.manychord.platform.ioDispatcher
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Web scraper for Genius.com lyrics (multiplatform via Ksoup + NetHttp).
 */
object Genius {

    private const val USER_AGENT = "Manychord"
    private val json by lazy { Json { ignoreUnknownKeys = true; isLenient = true } }

    suspend fun lyrics(title: String, artist: String): List<LyricLine>? = withContext(ioDispatcher) {
        runCatching {
            scrapeLyrics(title, artist)
        }.getOrNull()
    }

    private fun scrapeLyrics(title: String, artist: String): List<LyricLine>? {
        val cleanTitle = cleanQuery(title)
        val cleanArtist = cleanQuery(artist)

        val titleParts = if (cleanTitle.contains(TITLE_SEPARATOR)) {
            cleanTitle.split(TITLE_SEPARATOR, limit = 2)
        } else null

        val extractedTitle = when {
            titleParts != null && titleParts[0].trim().equals(cleanArtist, ignoreCase = true) -> titleParts[1].trim()
            titleParts != null && titleParts[1].trim().equals(cleanArtist, ignoreCase = true) -> titleParts[0].trim()
            titleParts != null && titleParts[0].isNotBlank() && titleParts[1].isNotBlank() -> titleParts[1].trim()
            else -> cleanTitle
        }

        val extractedArtist = when {
            titleParts != null && titleParts[0].trim().equals(cleanArtist, ignoreCase = true) -> cleanArtist
            titleParts != null && titleParts[1].trim().equals(cleanArtist, ignoreCase = true) -> cleanArtist
            titleParts != null && cleanArtist.isBlank() -> titleParts[0].trim()
            else -> cleanArtist
        }

        val titleWithoutBrackets = extractedTitle
            .replace(BRACKETED_CONTENT, " ")
            .replace(NON_ALPHANUMERIC, " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val searchAttempts = mutableListOf<SearchAttempt>()

        for ((candTitle, candArtist) in searchQueriesFor(extractedTitle, extractedArtist)) {
            if (candArtist.isNotBlank() && candTitle.isNotBlank()) {
                searchAttempts.add(SearchAttempt("$candArtist $candTitle".trim(), candTitle, candArtist))
            }
        }

        if (extractedArtist.isNotBlank() && extractedTitle.isNotBlank()) {
            searchAttempts.add(SearchAttempt("$extractedArtist $extractedTitle".trim(), extractedTitle, extractedArtist))
        }

        if (extractedArtist.isNotBlank() && titleWithoutBrackets.isNotBlank() && titleWithoutBrackets != extractedTitle) {
            searchAttempts.add(SearchAttempt("$extractedArtist $titleWithoutBrackets".trim(), titleWithoutBrackets, extractedArtist))
        }

        if (cleanTitle != extractedTitle) {
            searchAttempts.add(SearchAttempt("$cleanArtist $cleanTitle".trim(), cleanTitle, cleanArtist))
            searchAttempts.add(SearchAttempt(cleanTitle, extractedTitle, extractedArtist))
        }

        if (titleWithoutBrackets.isNotBlank()) {
            searchAttempts.add(SearchAttempt(titleWithoutBrackets, titleWithoutBrackets, extractedArtist))
        } else if (extractedTitle.isNotBlank()) {
            searchAttempts.add(SearchAttempt(extractedTitle, extractedTitle, extractedArtist))
        }

        val distinctAttempts = searchAttempts.distinctBy { it.query }

        val songUrl = distinctAttempts.asSequence()
            .mapNotNull { attempt -> searchSongUrl(attempt.query, attempt.title, attempt.artist) }
            .firstOrNull() ?: return null

        val html = fetchHtml(songUrl)
        if (html.isNullOrBlank()) return null

        val lines = parseHtml(html)
        if (lines.isNullOrEmpty()) return null
        return lines
    }

    internal fun searchSongUrl(cleanTitle: String, cleanArtist: String): String? {
        return searchSongUrl("$cleanArtist $cleanTitle".trim(), cleanTitle, cleanArtist)
    }

    private fun searchSongUrl(query: String, targetTitle: String, targetArtist: String): String? {
        val url = "https://genius.com/api/search/multi?q=${query.encodeURLParameter(spaceToPlus = true)}"
        val responseBody = httpGet(url) ?: return null

        return runCatching {
            val root = json.parseToJsonElement(responseBody).jsonObject
            val responseObj = root["response"]?.jsonObject ?: return null
            val sections = responseObj["sections"]?.jsonArray ?: return null

            val songSection = sections.firstOrNull {
                (it as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "song"
            }?.jsonObject ?: return null

            val hits = songSection["hits"]?.jsonArray ?: return null
            val candidates = hits.mapNotNull { (it as? JsonObject)?.get("result")?.jsonObject }

            val best = bestMatch(candidates, targetTitle, targetArtist)
            best?.get("url")?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    private fun bestMatch(
        candidates: List<JsonObject>,
        targetTitle: String,
        targetArtist: String,
    ): JsonObject? {
        if (candidates.isEmpty()) return null
        val targetTitles = targetTitle.titleCandidatesForLyricsSearch()
            .map { it.lowercase() }
            .filter { it.isNotBlank() }
            .ifEmpty { listOf(targetTitle.lowercase()) }
        val targetArtists = targetArtist.artistCandidatesForLyricsSearch()
            .map { it.lowercase() }
            .filter { it.isNotBlank() }
            .ifEmpty { listOf(targetArtist.lowercase()) }
        val normTitle = targetTitle.lowercase()

        val scored = candidates.mapNotNull { item ->
            val title = item["title"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: ""
            val artist = item["artist_names"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: ""
            val itemTitles = title.titleCandidatesForLyricsSearch()
                .map { it.lowercase() }
                .filter { it.isNotBlank() }
                .ifEmpty { listOf(title) }
            val itemArtists = artist.artistCandidatesForLyricsSearch()
                .map { it.lowercase() }
                .filter { it.isNotBlank() }
                .ifEmpty { listOf(artist) }
            var score = 0

            val exactTitle = itemTitles.any { it in targetTitles }
            val titleMatches = exactTitle || itemTitles.any { itTitle ->
                targetTitles.any { tTitle -> tTitle.isNotBlank() && (itTitle.contains(tTitle) || tTitle.contains(itTitle)) }
            }
            val exactArtist = itemArtists.any { it in targetArtists }
            val artistMatches = exactArtist || itemArtists.any { itArtist ->
                targetArtists.any { tArtist -> tArtist.isNotBlank() && (itArtist.contains(tArtist) || tArtist.contains(itArtist)) }
            }

            if (!titleMatches && !artistMatches) return@mapNotNull null

            if (exactTitle) score += 50
            else if (titleMatches) score += 25

            if (artistMatches) {
                if (exactArtist) score += 40
                else score += 20
            }

            val path = item["path"]?.jsonPrimitive?.contentOrNull ?: ""
            if (path.contains("translation", ignoreCase = true) && !normTitle.contains("translation")) score -= 30
            if (path.contains("türkçe", ignoreCase = true) || path.contains("polskie-tlumaczenie", ignoreCase = true)) score -= 40
            if (path.contains("tracklist", ignoreCase = true) || path.contains("album-art", ignoreCase = true)) score -= 50

            if (score <= 0) return@mapNotNull null

            Pair(item, score)
        }
        return scored.maxByOrNull { it.second }?.first
    }

    fun parseHtml(html: String): List<LyricLine>? {
        return runCatching {
            parseHtmlUnsafe(html)
        }.getOrNull()
    }

    private fun parseHtmlUnsafe(html: String): List<LyricLine>? {
        val doc = Ksoup.parse(html)

        var containers = doc.select("div[data-lyrics-container=true]")
        if (containers.isEmpty()) {
            containers = doc.select("div.lyrics")
        }
        if (containers.isEmpty()) return null

        val fullTextBuilder = StringBuilder()

        for (container in containers) {
            container.select(
                "[data-exclude-from-selection=true], " +
                    ".LyricsHeader__Container, " +
                    ".SongBioPreview__Container, " +
                    ".InreadAd__Container, " +
                    "button, " +
                    "script, " +
                    "style",
            ).remove()

            container.select("br").forEach { it.replaceWith(TextNode("\n")) }
            container.select("p").forEach { it.prepend("\n") }

            val text = container.wholeText()
            if (text.isNotBlank()) {
                fullTextBuilder.append(text).append("\n")
            }
        }

        val rawLyrics = fullTextBuilder.toString()
        if (rawLyrics.isBlank()) return null

        val cleaned = stripArtifacts(rawLyrics)
        return textToLyricLines(cleaned).takeIf { it.isNotEmpty() }
    }

    fun stripArtifacts(raw: String): String {
        return raw
            .replace('\u00A0', ' ')
            .replace('\u200B', ' ')
            .replace('\uFEFF', ' ')
            .replace(YOU_MIGHT_ALSO_LIKE, "")
            .trim()
            .replace(TRAILING_EMBED, "")
            .trim()
    }

    fun textToLyricLines(text: String): List<LyricLine> {
        val lines = text.lines()
        val result = mutableListOf<LyricLine>()
        var lastWasGap = false

        for (rawLine in lines) {
            val line = rawLine.trim().replace(TRAILING_EMBED, "").trim()
            if (line.isEmpty()) {
                if (!lastWasGap && result.isNotEmpty()) {
                    result.add(LyricLine(timeMs = 0L, text = ""))
                    lastWasGap = true
                }
            } else {
                result.add(LyricLine(timeMs = 0L, text = line))
                lastWasGap = false
            }
        }

        while (result.isNotEmpty() && result.first().isGap) result.removeAt(0)
        while (result.isNotEmpty() && result.last().isGap) result.removeAt(result.lastIndex)

        return result
    }

    fun isSectionHeader(text: String): Boolean = isGeniusSectionHeader(text)

    private fun cleanQuery(text: String): String {
        val cleaned = text
            .replace(DECORATIVE_CHARS, " ")
            .replace(NOISE, " ")
            .replace(PRODUCER_TAGS, " ")
            .substringBefore(" | ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.ifBlank { text.trim() }
    }

    private data class SearchAttempt(
        val query: String,
        val title: String,
        val artist: String,
    )

    private fun httpGet(url: String): String? = runCatching {
        val response = NetHttp.execute(
            HttpRequest(
                url = url,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,application/json,*/*;q=0.8",
                    "Accept-Language" to "en-US,en;q=0.9",
                ),
                callTimeoutMs = 8_000L,
                connectTimeoutMs = 4_000L,
                bypassProxy = true,
            ),
        )
        if (response.isSuccessful) response.text() else null
    }.getOrNull()

    private fun fetchHtml(url: String): String? = httpGet(url)

    private val TITLE_SEPARATOR by lazy { Regex("""\s*[-–—:]\s*""") }
    private val DECORATIVE_CHARS by lazy { Regex("""[♪♫★☆【】《》「」~_]""") }
    private val PRODUCER_TAGS by lazy {
        Regex("""(?i)\b(?:prod(?:uced)?\.?(?:\s+by)?)\s+.*$""")
    }
    private val NOISE by lazy {
        Regex(
            """\s*[(\[]\s*(?:from|feat\.?|ft\.?|featuring|with|prod\.?|produced by|official|lyrical|video|audio|remix|music video|visualizer|mv|hd|4k|hq|full song)[^)\]]*[)\]]|""" +
                """\s*\b(?:official\s+(?:music\s+)?(?:video|audio)|lyrical(?:\s+video)?|full\s+song|4k\s+video|hd\s+video|music\s+video)\b""",
            RegexOption.IGNORE_CASE,
        )
    }
    private val BRACKETED_CONTENT by lazy { Regex("""\s*[\(\[].*?[\)\]]""") }
    private val NON_ALPHANUMERIC by lazy { Regex("[^\\p{L}\\p{N}\\s]") }
    private val YOU_MIGHT_ALSO_LIKE by lazy { Regex("""\d*You might also like""", RegexOption.IGNORE_CASE) }
    private val TRAILING_EMBED by lazy { Regex("""\d*Embed\s*$""", RegexOption.IGNORE_CASE) }
}
