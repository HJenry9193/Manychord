package com.music.manychord.data.lyrics

import com.music.manychord.platform.HttpRequest
import com.music.manychord.platform.NetHttp
import com.music.manychord.platform.ioDispatcher
import io.ktor.http.URLBuilder
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

/**
 * Lyrics from LRCLIB — a free, key-less, community lyrics database.
 */
object LrcLib {

    private const val BASE = "https://lrclib.net/api"
    private const val AGENT = "Manychord (https://github.com/HJenry9193/Manychord)"

    private val json = Json { ignoreUnknownKeys = true }

    /** Synced lyrics for a track, or null when nothing usable is published. */
    suspend fun lyrics(title: String, artist: String, durationMs: Long): List<LyricLine>? =
        withContext(ioDispatcher) {
            val seconds = (durationMs / 1000).toInt()
            val queries = searchQueriesFor(title, artist)

            val exact = queries.firstNotNullOfOrNull { (qTitle, qArtist) ->
                runCatching { exactMatch(qTitle, qArtist, seconds) }.getOrNull()
            }
            val synced = exact ?: queries.firstNotNullOfOrNull { (qTitle, qArtist) ->
                runCatching { bestSearchHit(qTitle, qArtist, title, artist, seconds) }.getOrNull()
            }
            synced?.let(::parseLrc)?.takeIf { it.isNotEmpty() }
        }

    private fun exactMatch(title: String, artist: String, seconds: Int): String? {
        val url = URLBuilder("$BASE/get")
            .apply {
                param("track_name", title)
                param("artist_name", artist)
                param("duration", seconds.toString())
            }
            .buildString()
        val body = get(url) ?: return null
        return (json.parseToJsonElement(body) as? JsonObject)
            ?.get("syncedLyrics")?.jsonPrimitive?.contentOrNull
    }

    private fun bestSearchHit(
        queryTitle: String,
        queryArtist: String,
        matchTitle: String,
        matchArtist: String,
        seconds: Int,
    ): String? {
        val url = URLBuilder("$BASE/search")
            .apply {
                param("track_name", queryTitle)
                param("artist_name", queryArtist)
            }
            .buildString()
        val body = get(url) ?: return null
        val hits = json.parseToJsonElement(body) as? JsonArray ?: return null
        val candidates = hits.mapNotNull { it as? JsonObject }
            .filter { it["syncedLyrics"]?.jsonPrimitive?.contentOrNull?.isNotBlank() == true }
        val matching = candidates.filter { hit ->
            val hitTitle = hit["trackName"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val hitArtist = hit["artistName"]?.jsonPrimitive?.contentOrNull.orEmpty()
            LrcRed.matchesTitleAndArtist(hitTitle, hitArtist, matchTitle, matchArtist)
        }
        return matching
            .filter {
                val d = it["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                seconds <= 0 || d <= 0.0 || abs(d - seconds) <= 6.0
            }
            .minByOrNull {
                val d = it["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                abs(d - seconds)
            }
            ?.get("syncedLyrics")?.jsonPrimitive?.contentOrNull
    }

    private fun get(url: String): String? = runCatching {
        val response = NetHttp.execute(
            HttpRequest(
                url = url,
                headers = mapOf("User-Agent" to AGENT),
                callTimeoutMs = 6_000L,
                connectTimeoutMs = 3_000L,
                bypassProxy = true,
            ),
        )
        if (response.isSuccessful) response.text() else null
    }.getOrNull()

    fun parseLrc(lrc: String): List<LyricLine> {
        val all = lrc.lineSequence().flatMap { line ->
            val stamps = generateSequence(STAMP.find(line)) { previous ->
                STAMP.find(line, previous.range.last + 1)?.takeIf {
                    line.substring(previous.range.last + 1, it.range.first).isBlank()
                }
            }.toList()
            if (stamps.isEmpty()) return@flatMap emptySequence()
            val body = line.substring(stamps.last().range.last + 1)
            val (text, alignment) = stripAlignmentMarker(body)
            stamps.asSequence().map { match ->
                val (minutes, seconds, fraction) = match.destructured
                val fractionMs = when (fraction.length) {
                    2 -> fraction.toLong() * 10
                    3 -> fraction.toLong()
                    else -> 0L
                }
                LyricLine(
                    timeMs = minutes.toLong() * 60_000 + seconds.toLong() * 1_000 + fractionMs,
                    text = text.replace(WORD_STAMP, "").trim(),
                    words = parseWordRuns(text),
                    alignment = alignment,
                )
            }
        }.sortedBy { it.timeMs }.toList()

        // Bilingual LRC files place the original sung lyric and its translation on consecutive
        // lines with the exact same timestamp (`[00:15.20]Original\n[00:15.20]Translation`).
        // Coalesce duplicate-timestamp non-gap lines (keeping the first / word-synced original line)
        // so `indexOfLast { it.timeMs <= pos }` above the player scrubber always shows the original lyric.
        val deduped = ArrayList<LyricLine>(all.size)
        for (line in all) {
            val prev = deduped.lastOrNull()
            if (prev != null && !prev.isGap && !line.isGap && prev.timeMs == line.timeMs) {
                if (prev.words.isEmpty() && line.words.isNotEmpty()) {
                    deduped[deduped.lastIndex] = line
                }
                continue
            }
            deduped += line
        }

        val kept = deduped.filterIndexed { index, line ->
            if (!line.isGap) return@filterIndexed true
            val next = deduped.getOrNull(index + 1) ?: return@filterIndexed true
            next.timeMs - line.timeMs >= MIN_GAP_MS
        }

        val first = kept.firstOrNull() ?: return kept
        return if (!first.isGap && first.timeMs >= MIN_GAP_MS) {
            listOf(LyricLine(0L, "")) + kept
        } else {
            kept
        }
    }

    private fun stripAlignmentMarker(body: String): Pair<String, LyricAlignment> {
        if (body.startsWith(ALIGNMENT_MARKER)) {
            return body.substringAfter(ALIGNMENT_MARKER) to LyricAlignment.End
        }
        return body to LyricAlignment.Start
    }

    private const val ALIGNMENT_MARKER = "<R>"

    private fun parseWordRuns(body: String): List<LyricWord> {
        val marks = WORD_STAMP.findAll(body).toList()
        if (marks.isEmpty()) return emptyList()
        val runs = marks.mapIndexed { index, mark ->
            val until = marks.getOrNull(index + 1)?.range?.first ?: body.length
            msOf(mark) to body.substring(mark.range.last + 1, until)
        }
        return wordsFromRuns(
            runs.mapIndexed { index, (startMs, text) ->
                TimedRun(startMs, runs.getOrNull(index + 1)?.first ?: startMs, text)
            },
        )
    }

    private fun msOf(mark: MatchResult): Long {
        val (minutes, seconds, fraction) = mark.destructured
        val fractionMs = when (fraction.length) {
            2 -> fraction.toLong() * 10
            3 -> fraction.toLong()
            else -> 0L
        }
        return minutes.toLong() * 60_000 + seconds.toLong() * 1_000 + fractionMs
    }

    private val STAMP = Regex("""\[(\d{1,2}):(\d{2})[.:](\d{2,3})]""")
    private val WORD_STAMP = Regex("""<(\d{1,3}):(\d{2})[.:](\d{2,3})>""")
}
