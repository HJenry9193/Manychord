package com.music.manychord.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.Collections
import java.util.Locale
import kotlin.math.abs

/**
 * Word-synced and line-synced lyrics from Spicy Lyrics (`api.spicylyrics.org`).
 *
 * Uses the publishable client key to resolve tracks via `/v1/tracks/search`
 * (or directly via ISRC / track ID at `/v1/lyrics/{id}`) and converts the
 * structured Syllable/Line/Static payload into Apple-style TTML parsed by
 * [TtmlLyrics], preserving word/syllable sweeps, backing vocals and duet sides.
 *
 * Also extracts embedded line translations (`TranslatedText`) and syllable/line
 * romanizations (`TransliteratedText`) when present in the SpicyLyrics payload,
 * caching them by normalized line text so [LyricsTranslation] can use them
 * before falling back to Musixmatch or Google Translate.
 */
object SpicyLyrics {

    data class NativeAnnotations(
        val translations: Map<String, String>,
        val romanizations: Map<String, String>,
    )

    private const val BASE = "https://api.spicylyrics.org/v1"
    private const val DEFAULT_CLIENT_KEY = "sl_pk_DCWmYCN9Jwjn8eW8X8gxZ53IBOGniGt7q5C0zmviPMw"
    private const val MAX_FIELD = 200
    private const val SAME_RECORDING_DURATION_MS = 2_500L
    private const val MAX_ALTERNATES = 3
    private const val MAX_ANNOTATION_CACHE = 48

    private val ISRC = Regex("""[A-Z]{2}[A-Z0-9]{3}\d{7}""")

    private val annotationCache: MutableMap<String, NativeAnnotations> = Collections.synchronizedMap(
        object : LinkedHashMap<String, NativeAnnotations>(MAX_ANNOTATION_CACHE, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, NativeAnnotations>) = size > MAX_ANNOTATION_CACHE
        },
    )

    @Volatile
    private var clientKey: String = DEFAULT_CLIENT_KEY

    fun setClientKey(value: String) {
        val trimmed = value.trim()
        clientKey = if (trimmed.isNotEmpty() && !trimmed.startsWith("sl_sk_")) trimmed else DEFAULT_CLIENT_KEY
    }

    /**
     * Applies cached SpicyLyrics native translations to [lines] when available.
     */
    fun translateFromAnnotations(lines: List<LyricLine>): List<LyricLine>? {
        val key = signatureOf(lines)
        val annotations = annotationCache[key] ?: return null
        if (annotations.translations.isEmpty()) return null
        return applyMapToLines(lines, annotations.translations)
    }

    /**
     * Applies cached SpicyLyrics native romanizations (`TransliteratedText`) to [lines] when available.
     */
    fun romanizeFromAnnotations(lines: List<LyricLine>): List<LyricLine>? {
        val key = signatureOf(lines)
        val annotations = annotationCache[key] ?: return null
        if (annotations.romanizations.isEmpty()) return null
        return applyMapToLines(lines, annotations.romanizations)
    }

    private fun applyMapToLines(lines: List<LyricLine>, mapping: Map<String, String>): List<LyricLine>? {
        var matched = 0
        val mapped = lines.map { line ->
            if (line.isGap || (line.text.isBlank() && line.background == null)) return@map line
            val leadTrans = mapping[normalizeText(line.text)]
            val bg = line.background
            val bgTrans = bg?.let { mapping[normalizeText(it.text)] }
            if (leadTrans != null || bgTrans != null) matched++
            val finalLead = leadTrans ?: line.text
            line.copy(
                text = finalLead,
                words = if (line.words.isEmpty() || finalLead.isEmpty()) emptyList()
                else listOf(LyricWord(line.words.first().startMs, line.words.last().endMs, finalLead)),
                timingSource = line.takeIf { it.isWordSynced },
                background = bg?.let { sourceBg ->
                    val finalBg = bgTrans?.let { raw ->
                        if (sourceBg.text.trim().startsWith("(") && !raw.startsWith("(")) "($raw)" else raw
                    } ?: sourceBg.text
                    sourceBg.copy(
                        text = finalBg,
                        words = if (sourceBg.words.isEmpty() || finalBg.isEmpty()) emptyList()
                        else listOf(LyricWord(sourceBg.words.first().startMs, sourceBg.words.last().endMs, finalBg)),
                        timingSource = sourceBg.takeIf { it.isWordSynced },
                    )
                },
            )
        }
        return mapped.takeIf { matched > 0 }
    }

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        isrc: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val key = clientKey.ifBlank { DEFAULT_CLIENT_KEY }
        val normalizedIsrc = isrc?.trim()?.uppercase(Locale.ROOT)?.takeIf { ISRC.matches(it) }
        if (normalizedIsrc != null) {
            fetchById(normalizedIsrc, key)?.let { return@withContext it }
        }

        val ids = searchTrackIds(title, artist, durationMs, album, key)
        if (ids.isEmpty()) return@withContext null
        if (ids.size == 1) return@withContext fetchById(ids.single(), key)

        val results = coroutineScope {
            val tasks = ids.map { id -> async { fetchById(id, key) } }
            val first = tasks.first().await()
            if (first != null && first.any { it.isWordSynced }) {
                tasks.drop(1).forEach { it.cancel() }
                return@coroutineScope listOf(first)
            }
            listOf(first) + tasks.drop(1).awaitAll()
        }.filterNotNull()

        results.firstOrNull { lines -> lines.any { it.isWordSynced } }
            ?: results.firstOrNull { lines -> lines.any { it.timeMs > 0L } }
            ?: results.firstOrNull()
    }

    private fun searchTrackIds(
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        key: String,
    ): List<String> {
        val queries = searchQueriesFor(title, artist)
        for ((qTitle, qArtist) in queries) {
            if (qTitle.isBlank() || qArtist.isBlank()) continue
            val url = "$BASE/tracks/search".toHttpUrl().newBuilder()
                .addQueryParameter("title", qTitle.take(MAX_FIELD))
                .addQueryParameter("artist", qArtist.take(MAX_FIELD))
                .apply {
                    if (!album.isNullOrBlank()) addQueryParameter("album", album.take(MAX_FIELD))
                    if (durationMs > 0L) addQueryParameter("duration", (durationMs / 1_000.0).toString())
                }
                .build()
            val body = lyricsGetBearer(url.toString(), key) ?: continue
            val matched = parseSearchIds(body, title, artist, durationMs)
            if (matched.isNotEmpty()) return matched
        }
        return emptyList()
    }

    internal fun parseSearchIds(
        raw: String,
        wantedTitle: String,
        wantedArtist: String,
        wantedDurationMs: Long,
    ): List<String> {
        val root = runCatching { lyricsJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return emptyList()
        val results = ((root["Body"] as? JsonObject)?.get("results") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
        if (results.isEmpty()) return emptyList()

        val exacts = results.filter { it.string("tier") == "exact" }
        val pool = exacts.ifEmpty {
            results.filter { candidate ->
                val tier = candidate.string("tier")
                (tier == "likely" || tier == null) &&
                    matchesCandidate(candidate, wantedTitle, wantedArtist, wantedDurationMs)
            }
        }
        val best = pool.firstOrNull() ?: return emptyList()
        val winnerId = best.string("id") ?: return emptyList()
        val winnerDurationMs = best.durationMs()

        val variants = (best["variants"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.string("id") }
            .orEmpty()
        val otherCopies = pool.drop(1)
            .filter {
                val dur = it.durationMs()
                winnerDurationMs <= 0L || dur <= 0L || abs(dur - winnerDurationMs) <= SAME_RECORDING_DURATION_MS
            }
            .mapNotNull { it.string("id") }

        return (listOf(winnerId) + (variants + otherCopies).distinct().filter { it != winnerId }.take(MAX_ALTERNATES))
    }

    private fun matchesCandidate(
        candidate: JsonObject,
        wantedTitle: String,
        wantedArtist: String,
        wantedDurationMs: Long,
    ): Boolean {
        val cTitle = candidate.string("title").orEmpty()
        val cArtists = (candidate["artists"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.joinToString(", ")
            ?: candidate.string("artist").orEmpty()
        val cDurationMs = candidate.durationMs()
        if (wantedDurationMs > 0L && cDurationMs > 0L && abs(cDurationMs - wantedDurationMs) > 4_000L) {
            return false
        }
        return LrcRed.matchesTitleAndArtist(cTitle, cArtists, wantedTitle, wantedArtist)
    }

    private fun fetchById(trackId: String, key: String): List<LyricLine>? {
        val url = "$BASE/lyrics".toHttpUrl().newBuilder()
            .addPathSegment(trackId)
            .build()
        val raw = lyricsGetBearer(url.toString(), key) ?: return null
        return parseLyricsResponse(raw)
    }

    fun parseLyricsResponse(raw: String): List<LyricLine>? {
        val root = runCatching { lyricsJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return null
        val status = (root["Status"] as? JsonPrimitive)?.intOrNull
        if (status != null && status != 200) return null
        val body = (root["Body"] as? JsonObject) ?: root

        val translations = LinkedHashMap<String, String>()
        val romanizations = LinkedHashMap<String, String>()

        val content = body["Content"] as? JsonArray
        if (content != null && content.isNotEmpty()) {
            collectContentAnnotations(content, translations, romanizations)
            val ttml = convertContentToTtml(content)
            if (ttml != null) {
                val parsed = TtmlLyrics.parse(ttml)
                if (parsed.isNotEmpty()) {
                    rememberAnnotations(parsed, translations, romanizations)
                    return parsed
                }
            }
        }

        val lines = (body["Lines"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        if (lines.isNotEmpty()) {
            val plain = lines.mapNotNull { item ->
                val text = item.string("Text")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                item.string("TranslatedText")?.trim()?.takeIf(String::isNotEmpty)?.let { trans ->
                    translations.putIfAbsent(normalizeText(text), trans)
                }
                item.string("TransliteratedText")?.trim()?.takeIf(String::isNotEmpty)?.let { rom ->
                    romanizations.putIfAbsent(normalizeText(text), rom)
                }
                text
            }
            if (plain.isNotEmpty()) {
                val built = plain.map { LyricLine(timeMs = 0L, text = it) }
                rememberAnnotations(built, translations, romanizations)
                return built
            }
        }

        return ProviderLyrics.parse(raw)
    }

    private fun collectContentAnnotations(
        content: JsonArray,
        translations: MutableMap<String, String>,
        romanizations: MutableMap<String, String>,
    ) {
        for (element in content) {
            val item = element as? JsonObject ?: continue
            if (item.string("Type").equals("Interlude", ignoreCase = true)) continue
            val lead = item["Lead"] as? JsonObject
            if (lead == null) {
                val text = item.string("Text")?.trim()?.takeIf(String::isNotEmpty) ?: continue
                item.string("TranslatedText")?.trim()?.takeIf(String::isNotEmpty)?.let {
                    translations.putIfAbsent(normalizeText(text), it)
                }
                item.string("TransliteratedText")?.trim()?.takeIf(String::isNotEmpty)?.let {
                    romanizations.putIfAbsent(normalizeText(text), it)
                }
                continue
            }

            val leadSyllables = (lead["Syllables"] as? JsonArray)
            val leadText = joinSyllablesText(leadSyllables, "Text")
            if (leadText.isNotEmpty()) {
                val leadTrans = lead.string("TranslatedText") ?: item.string("TranslatedText")
                if (!leadTrans.isNullOrBlank()) {
                    translations.putIfAbsent(normalizeText(leadText), leadTrans.trim())
                }
                val leadRom = joinSyllablesText(leadSyllables, "TransliteratedText")
                    .ifEmpty { lead.string("TransliteratedText") ?: item.string("TransliteratedText") ?: "" }
                if (leadRom.isNotBlank() && normalizeText(leadRom) != normalizeText(leadText)) {
                    romanizations.putIfAbsent(normalizeText(leadText), leadRom.trim())
                }
            }

            val backgrounds = item["Background"] as? JsonArray ?: continue
            for (bgEl in backgrounds) {
                val bg = bgEl as? JsonObject ?: continue
                val bgSyllables = bg["Syllables"] as? JsonArray
                val bgText = joinSyllablesText(bgSyllables, "Text")
                if (bgText.isEmpty()) continue
                bg.string("TranslatedText")?.trim()?.takeIf(String::isNotEmpty)?.let {
                    translations.putIfAbsent(normalizeText(bgText), it)
                }
                val bgRom = joinSyllablesText(bgSyllables, "TransliteratedText")
                    .ifEmpty { bg.string("TransliteratedText") ?: "" }
                if (bgRom.isNotBlank() && normalizeText(bgRom) != normalizeText(bgText)) {
                    romanizations.putIfAbsent(normalizeText(bgText), bgRom.trim())
                }
            }
        }
    }

    private fun joinSyllablesText(array: JsonArray?, field: String): String {
        val items = array ?: return ""
        val sb = StringBuilder()
        var count = 0
        for (index in 0 until items.size) {
            val word = items[index] as? JsonObject ?: continue
            val value = word.string(field) ?: return ""
            val attached = index > 0 &&
                ((items[index - 1] as? JsonObject)?.get("IsPartOfWord") as? JsonPrimitive)?.booleanOrNull == true
            if (count > 0 && !attached) sb.append(' ')
            sb.append(value)
            count++
        }
        return sb.toString().trim()
    }

    private fun rememberAnnotations(
        lines: List<LyricLine>,
        translations: Map<String, String>,
        romanizations: Map<String, String>,
    ) {
        if (translations.isEmpty() && romanizations.isEmpty()) return
        val withBg = lines.withBackgroundVocals()
        val annotation = NativeAnnotations(translations.toMap(), romanizations.toMap())
        annotationCache[signatureOf(lines)] = annotation
        annotationCache[signatureOf(withBg)] = annotation
    }

    private fun signatureOf(lines: List<LyricLine>): String =
        lines.filter { !it.isGap && it.text.isNotBlank() }
            .take(8)
            .joinToString("|") { "${it.timeMs}:${normalizeText(it.text)}" }

    private fun normalizeText(text: String): String =
        text.trim()
            .removePrefix("(")
            .removeSuffix(")")
            .lowercase(Locale.ROOT)
            .replace(Regex("""\s+"""), " ")
            .trim()

    internal fun convertContentToTtml(content: JsonArray): String? {
        val items = content.mapNotNull { it as? JsonObject }
        val defaultAgent = items.firstNotNullOfOrNull {
            it.string("Agent") ?: (it["Lead"] as? JsonObject)?.string("Agent")
        }
        var wordTimed = false
        val paragraphs = buildList {
            items.forEachIndexed { _, item ->
                if (item.string("Type").equals("Interlude", ignoreCase = true)) return@forEachIndexed
                val lead = item["Lead"] as? JsonObject
                val rawAgent = item.string("Agent") ?: lead?.string("Agent")
                val opposite = (item["OppositeAligned"] as? JsonPrimitive)?.booleanOrNull
                    ?: (rawAgent != null && defaultAgent != null && rawAgent != defaultAgent)
                val agent = when {
                    opposite -> "v2"
                    rawAgent != null -> "v1"
                    else -> null
                }
                val key = "L${size + 1}"
                if (lead == null) {
                    lineParagraph(key, item, agent)?.let(::add)
                    return@forEachIndexed
                }
                wordTimed = true
                syllableParagraph(key, lead, item["Background"] as? JsonArray, agent)?.let(::add)
            }
        }
        if (paragraphs.isEmpty()) return null
        return buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""")
            append("""<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="${if (wordTimed) "Word" else "Line"}">""")
            append("""<head><metadata><ttm:agent xml:id="v1" type="person"/><ttm:agent xml:id="v2" type="person"/></metadata></head>""")
            append("<body><div>")
            paragraphs.forEach(::append)
            append("</div></body></tt>")
        }
    }

    private fun lineParagraph(key: String, item: JsonObject, agent: String?): String? {
        val text = item.string("Text")?.takeIf(String::isNotBlank) ?: return null
        val start = item.number("StartTime") ?: return null
        val end = item.number("EndTime") ?: return null
        val agentAttr = agent?.let { """ ttm:agent="${xml(it)}"""" }.orEmpty()
        return """<p begin="${seconds(start)}" end="${seconds(end)}" itunes:key="$key"$agentAttr>${xml(text)}</p>"""
    }

    private fun syllableParagraph(
        key: String,
        lead: JsonObject,
        backgrounds: JsonArray?,
        agent: String?,
    ): String? {
        val leadSpans = spans(lead["Syllables"] as? JsonArray)
        val bgGroups = backgrounds?.mapNotNull { el ->
            val group = el as? JsonObject ?: return@mapNotNull null
            spans(group["Syllables"] as? JsonArray).takeIf { it.isNotEmpty() }
        }.orEmpty()
        if (leadSpans.isEmpty() && bgGroups.isEmpty()) return null
        val all = leadSpans + bgGroups.flatten()
        val start = lead.number("StartTime") ?: all.minOf { it.start }
        val end = lead.number("EndTime") ?: all.maxOf { it.end }
        val bgXml = bgGroups.joinToString("") { group ->
            """<span ttm:role="x-bg">${group.joinToString("") { it.xmlSpan() }}</span>"""
        }
        val agentAttr = agent?.let { """ ttm:agent="${xml(it)}"""" }.orEmpty()
        return """<p begin="${seconds(start)}" end="${seconds(end)}" itunes:key="$key"$agentAttr>${leadSpans.joinToString("") { it.xmlSpan() }}$bgXml</p>"""
    }

    private fun spans(array: JsonArray?): List<TimedText> {
        val items = array ?: return emptyList()
        return items.mapIndexedNotNull { index, element ->
            val word = element as? JsonObject ?: return@mapIndexedNotNull null
            val text = word.string("Text") ?: return@mapIndexedNotNull null
            val start = word.number("StartTime") ?: return@mapIndexedNotNull null
            val end = word.number("EndTime") ?: return@mapIndexedNotNull null
            val attached = index > 0 &&
                ((items[index - 1] as? JsonObject)?.get("IsPartOfWord") as? JsonPrimitive)?.booleanOrNull == true
            TimedText(text, start, end, attached)
        }
    }

    private data class TimedText(
        val text: String,
        val start: Double,
        val end: Double,
        val attached: Boolean,
    ) {
        fun xmlSpan(): String =
            """<span begin="${seconds(start)}" end="${seconds(end)}">${if (!attached) " " else ""}${xml(text)}</span>"""
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

    private fun JsonObject.number(name: String): Double? =
        (this[name] as? JsonPrimitive)?.doubleOrNull

    private fun JsonObject.durationMs(): Long =
        number("duration")?.let { (it * 1_000.0).toLong() } ?: 0L

    private fun seconds(value: Double): String =
        "${"%.3f".format(Locale.ROOT, value)}s"

    private fun xml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
