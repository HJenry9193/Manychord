package com.music.bitchord.data.lyrics

import com.music.bitchord.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/** Rich word timing, with line-synced fallback and crowd translations, from Musixmatch's web API. */
object Musixmatch {

    data class TranslatedLyrics(
        val lines: List<LyricLine>,
        val sourceLanguage: String,
        val sameLanguage: Boolean,
    )

    private const val BASE = "https://apic.musixmatch.com/ws/1.1"
    private const val APP_ID = "mobile-app-v1.0"
    private const val SEARCH_PAGE = "https://www.musixmatch.com/search"
    private const val BROWSER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // Used only if the public page serving the rotating key is briefly unavailable.
    private const val FALLBACK_SIGNING_SECRET = "f09016176ba43a1cfd1031fbd6b3d26c"

    private val tokenMutex = Mutex()
    private val cachedSecret = AtomicReference<String?>(null)
    private val cachedToken = AtomicReference<String?>(null)
    private val processGuid = UUID.randomUUID().toString()
    private const val MAX_REMEMBERED_TRACKS = 48
    private val recentTracks: MutableMap<String, List<Track>> = Collections.synchronizedMap(
        object : LinkedHashMap<String, List<Track>>(MAX_REMEMBERED_TRACKS, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, List<Track>>) = size > MAX_REMEMBERED_TRACKS
        },
    )

    private val client by lazy {
        Http.client.newBuilder()
            .callTimeout(8, TimeUnit.SECONDS)
            .connectTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val seconds = (durationMs / 1000).toInt()
        val track = bestTrack(title, artist, seconds) ?: return@withContext null

        // The subtitle endpoint is line-timed by design. Prefer the separate rich-sync
        // tier so tracks that have syllable data do not get flattened on ingestion.
        if (track.hasRichSync != 0) {
            val rich = fetchRichSync(track.trackId)
                ?.let(::parseRichSyncBody)
                ?.takeIf { lines -> lines.any { it.isWordSynced } }
            if (rich != null) return@withContext rich
        }

        val subtitle = if (track.hasSubtitles != 0) fetchSubtitle(track.trackId) else null
        val lrc = subtitle?.let(::subtitleToLrc)?.takeIf { it.isNotBlank() }
            ?: return@withContext null
        LrcLib.parseLrc(lrc).takeIf { it.isNotEmpty() }
    }

    private suspend fun bestTrack(title: String, artist: String, seconds: Int): Track? =
        candidateTracks(title, artist, seconds).firstOrNull()

    private suspend fun candidateTracks(title: String, artist: String, seconds: Int): List<Track> {
        val key = "${title.trim().lowercase(Locale.ROOT)}|${artist.trim().lowercase(Locale.ROOT)}"
        recentTracks[key]?.takeIf { it.isNotEmpty() }?.let { return it }

        val searched = searchTrack(title, artist).orEmpty()
        val matched = if (searched.isEmpty()) listOfNotNull(matcherTrack(title, artist)) else emptyList()
        val combined = (searched + matched)
            .distinctBy { it.trackId }
            .sortedByDescending { score(it, title, artist, seconds) }
        if (combined.isNotEmpty()) {
            recentTracks[key] = combined
        }
        return combined
    }

    suspend fun translate(
        title: String,
        artist: String,
        durationMs: Long,
        lines: List<LyricLine>,
        targetLanguageTag: String,
    ): TranslatedLyrics? = withContext(Dispatchers.IO) {
        if (lines.isEmpty() || targetLanguageTag.isBlank()) return@withContext null
        val seconds = (durationMs / 1000).toInt()
        val cleanTitle = title.forLyricsSearch().ifBlank { title.trim() }
        val cleanArtist = artist.artistForLyricsSearch().ifBlank { artist.trim() }

        val candidates = buildList {
            if (cleanTitle.isNotBlank() || cleanArtist.isNotBlank()) {
                addAll(candidateTracks(cleanTitle, cleanArtist, seconds))
            }
            if (cleanTitle != title.trim() || cleanArtist != artist.trim()) {
                addAll(candidateTracks(title.trim(), artist.trim(), seconds))
            }
            if (isEmpty()) {
                val sampleLyric = lines
                    .filter { !it.isGap && it.text.isNotBlank() && !Genius.isSectionHeader(it.text) }
                    .maxByOrNull { it.text.length }
                    ?.text
                    ?.trim()
                if (!sampleLyric.isNullOrBlank()) {
                    addAll(searchTrackByLyrics(sampleLyric, cleanTitle, cleanArtist, seconds))
                }
            }
        }.distinctBy { it.trackId }.take(4)

        if (candidates.isEmpty()) return@withContext null

        val targetCandidates = languageCandidatesFor(targetLanguageTag)
        val canonicalTarget = canonicalLanguage(targetLanguageTag)

        for (track in candidates) {
            val translations = fetchTranslationsForTrack(track, targetCandidates)
            if (translations.isNotEmpty()) {
                var cachedSubtitles: List<SubtitleLine>? = null
                val mapped = mapTranslationsToLines(
                    lines = lines,
                    translations = translations,
                    subtitleLinesProvider = {
                        cachedSubtitles ?: run {
                            val loaded = if (track.hasSubtitles != 0) {
                                fetchSubtitle(track.trackId)?.let(::parseSubtitleLines).orEmpty()
                            } else {
                                emptyList()
                            }
                            cachedSubtitles = loaded
                            loaded
                        }
                    },
                )
                if (mapped != null) {
                    val sourceLang = track.translationStatus
                        ?.firstOrNull()
                        ?.fromLanguage
                        ?.takeIf { it.isNotBlank() }
                        ?: "und"
                    val allUnchanged = mapped.zip(lines).all { (trans, orig) ->
                        comparableText(trans.text) == comparableText(orig.text) &&
                            comparableText(trans.background?.text.orEmpty()) == comparableText(orig.background?.text.orEmpty())
                    }
                    val isSameLang = (sourceLang != "und" && canonicalLanguage(sourceLang) == canonicalTarget) || allUnchanged
                    return@withContext TranslatedLyrics(
                        lines = mapped,
                        sourceLanguage = sourceLang,
                        sameLanguage = isSameLang,
                    )
                }
            }
        }
        null
    }

    private suspend fun fetchTranslationsForTrack(
        track: Track,
        languageCandidates: List<String>,
    ): List<CrowdTranslation> {
        for (lang in languageCandidates) {
            val byTrackId = fetchCrowdTranslations(trackId = track.trackId, commontrackId = null, selectedLanguage = lang)
            if (byTrackId.isNotEmpty()) return byTrackId
            val commonId = track.commontrackId
            if (commonId != null && commonId > 0L) {
                val byCommonId = fetchCrowdTranslations(trackId = null, commontrackId = commonId, selectedLanguage = lang)
                if (byCommonId.isNotEmpty()) return byCommonId
            }
        }
        return emptyList()
    }

    private suspend fun fetchCrowdTranslations(
        trackId: Long?,
        commontrackId: Long?,
        selectedLanguage: String,
    ): List<CrowdTranslation> {
        val response = signedGet { token ->
            "$BASE/crowd.track.translations.get".toHttpUrl().newBuilder()
                .addQueryParameter("app_id", APP_ID)
                .addQueryParameter("format", "json")
                .addQueryParameter("translation_fields_set", "minimal")
                .addQueryParameter("selected_language", selectedLanguage)
                .apply {
                    if (trackId != null) addQueryParameter("track_id", trackId.toString())
                    if (commontrackId != null) addQueryParameter("commontrack_id", commontrackId.toString())
                }
                .addQueryParameter("usertoken", token)
                .build()
        } ?: return emptyList()
        val body = runCatching {
            lyricsJson.decodeFromString<Envelope<TranslationsBody>>(response)
        }.getOrNull() ?: return emptyList()
        return body.message.body?.translationsList
            ?.mapNotNull { it.translation }
            ?.filter { it.description.isNotBlank() }
            .orEmpty()
    }

    private suspend fun matcherTrack(title: String, artist: String): Track? {
        if (title.isBlank() && artist.isBlank()) return null
        val response = signedGet { token ->
            "$BASE/matcher.track.get".toHttpUrl().newBuilder()
                .addQueryParameter("app_id", APP_ID)
                .addQueryParameter("format", "json")
                .addQueryParameter("q_track", title)
                .addQueryParameter("q_artist", artist)
                .addQueryParameter("usertoken", token)
                .build()
        } ?: return null
        return runCatching {
            lyricsJson.decodeFromString<Envelope<TrackWrapper>>(response)
        }.getOrNull()?.message?.body?.track
    }

    private suspend fun searchTrackByLyrics(
        lyricLine: String,
        title: String,
        artist: String,
        seconds: Int,
    ): List<Track> {
        val response = signedGet { token ->
            "$BASE/track.search".toHttpUrl().newBuilder()
                .addQueryParameter("app_id", APP_ID)
                .addQueryParameter("format", "json")
                .addQueryParameter("q_lyrics", lyricLine)
                .apply {
                    if (title.isNotBlank()) addQueryParameter("q_track", title)
                    if (artist.isNotBlank()) addQueryParameter("q_artist", artist)
                }
                .addQueryParameter("f_has_lyrics", "1")
                .addQueryParameter("s_track_rating", "desc")
                .addQueryParameter("quorum_factor", "1")
                .addQueryParameter("page_size", "5")
                .addQueryParameter("page", "1")
                .addQueryParameter("usertoken", token)
                .build()
        } ?: return emptyList()
        val tracks = runCatching {
            lyricsJson.decodeFromString<Envelope<TrackSearchBody>>(response)
        }.getOrNull()?.message?.body?.trackList?.map { it.track }.orEmpty()
        return tracks.sortedByDescending { score(it, title, artist, seconds) }
    }

    suspend fun mapTranslationsToLines(
        lines: List<LyricLine>,
        translations: List<CrowdTranslation>,
        subtitleLinesProvider: suspend () -> List<SubtitleLine> = { emptyList() },
    ): List<LyricLine>? {
        val valid = translations.filter { it.description.isNotBlank() }
        if (valid.isEmpty() || lines.isEmpty()) return null

        val exactMap = LinkedHashMap<String, String>()
        val normMap = LinkedHashMap<String, String>()

        for (item in valid) {
            val desc = item.description.trim()
            if (desc.isEmpty()) continue
            val sources = listOf(item.subtitleMatchedLine, item.matchedLine, item.snippet)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            for (src in sources) {
                exactMap.putIfAbsent(src.lowercase(Locale.ROOT), desc)
                val norm = normalizeForMatch(src)
                if (norm.isNotEmpty()) {
                    normMap.putIfAbsent(norm, desc)
                }
                val splitSrc = splitParenthetical(src)
                if (splitSrc != null) {
                    val (srcLead, srcBack) = splitSrc
                    val splitDesc = splitParenthetical(desc)
                    if (splitDesc != null) {
                        val (descLead, descBack) = splitDesc
                        exactMap.putIfAbsent(srcLead.lowercase(Locale.ROOT), descLead)
                        normMap.putIfAbsent(normalizeForMatch(srcLead), descLead)
                        exactMap.putIfAbsent(srcBack.lowercase(Locale.ROOT), descBack)
                        normMap.putIfAbsent(normalizeForMatch(srcBack), descBack)
                    } else {
                        exactMap.putIfAbsent(srcLead.lowercase(Locale.ROOT), desc)
                        normMap.putIfAbsent(normalizeForMatch(srcLead), desc)
                    }
                }
            }
        }

        var timedTranslations: List<Pair<Long, String>>? = null
        suspend fun ensureTimedTranslations(): List<Pair<Long, String>> {
            timedTranslations?.let { return it }
            val built = subtitleLinesProvider().mapNotNull { sub ->
                val subText = sub.text.trim()
                if (subText.isEmpty()) return@mapNotNull null
                val trans = exactMap[subText.lowercase(Locale.ROOT)]
                    ?: normMap[normalizeForMatch(subText)]
                    ?: return@mapNotNull null
                secondsToMs(sub.time.total) to trans
            }
            timedTranslations = built
            return built
        }

        suspend fun lookupText(text: String, timeMs: Long): String? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            if (Genius.isSectionHeader(trimmed)) return null
            exactMap[trimmed.lowercase(Locale.ROOT)]?.let { return it }
            val strippedParens = trimmed.removePrefix("(").removeSuffix(")").trim()
            if (strippedParens.isNotEmpty()) {
                exactMap[strippedParens.lowercase(Locale.ROOT)]?.let { return it }
            }
            val norm = normalizeForMatch(trimmed)
            if (norm.isNotEmpty()) {
                normMap[norm]?.let { return it }
                if (norm.length >= 4) {
                    var bestMatch: String? = null
                    var bestRatio = 0.0
                    for ((candidateKey, candidateTranslation) in normMap) {
                        if (candidateKey.length < 4) continue
                        if (candidateKey.contains(norm) || norm.contains(candidateKey)) {
                            val ratio = minOf(candidateKey.length, norm.length).toDouble() /
                                maxOf(candidateKey.length, norm.length).toDouble()
                            if (ratio >= 0.72 && ratio > bestRatio) {
                                bestRatio = ratio
                                bestMatch = candidateTranslation
                            }
                        }
                    }
                    if (bestMatch != null) return bestMatch
                }
            }
            if (timeMs > 0L) {
                val timed = ensureTimedTranslations()
                if (timed.isNotEmpty()) {
                    val closest = timed.minByOrNull { abs(it.first - timeMs) }
                    if (closest != null && abs(closest.first - timeMs) <= 1_800L) {
                        return closest.second
                    }
                }
            }
            return null
        }

        var matchedCount = 0
        val mapped = lines.map { line ->
            if (line.isGap || (line.text.isBlank() && line.background == null)) {
                return@map line
            }
            val bg = line.background
            var leadTrans: String? = null
            var bgTrans: String? = null

            if (bg != null && line.text.isNotBlank() && bg.text.isNotBlank()) {
                val bgWrapped = if (bg.text.trim().startsWith("(")) bg.text.trim() else "(${bg.text.trim()})"
                val combined = "${line.text.trim()} $bgWrapped"
                val combinedHit = exactMap[combined.lowercase(Locale.ROOT)]
                    ?: normMap[normalizeForMatch(combined)]
                if (combinedHit != null) {
                    val splitHit = splitParenthetical(combinedHit)
                    if (splitHit != null) {
                        leadTrans = splitHit.first
                        bgTrans = "(${splitHit.second})"
                    } else {
                        leadTrans = combinedHit
                    }
                }
            }

            if (leadTrans == null && line.text.isNotBlank()) {
                leadTrans = lookupText(line.text, line.timeMs)
            }
            if (bg != null && bgTrans == null && bg.text.isNotBlank()) {
                bgTrans = lookupText(bg.text, bg.timeMs)?.let { raw ->
                    if (bg.text.trim().startsWith("(") && !raw.startsWith("(")) "($raw)" else raw
                }
            }

            if (leadTrans != null || bgTrans != null) {
                matchedCount++
            }

            val finalLead = leadTrans ?: line.text
            line.copy(
                text = finalLead,
                words = retimeWords(line, finalLead),
                timingSource = line.takeIf { it.isWordSynced },
                background = bg?.let { sourceBg ->
                    val finalBg = bgTrans ?: sourceBg.text
                    sourceBg.copy(
                        text = finalBg,
                        words = retimeWords(sourceBg, finalBg),
                        timingSource = sourceBg.takeIf { it.isWordSynced },
                    )
                },
            )
        }

        if (matchedCount > 0) return mapped

        // Positional fallback when the number of translatable lines equals the translation count.
        val nonGapIndices = lines.indices.filter { idx ->
            val l = lines[idx]
            !l.isGap && l.text.isNotBlank() && !Genius.isSectionHeader(l.text)
        }
        if (nonGapIndices.size == valid.size) {
            val byIndex = nonGapIndices.zip(valid).toMap()
            return lines.mapIndexed { idx, line ->
                val item = byIndex[idx] ?: return@mapIndexed line
                val desc = item.description.trim()
                line.copy(
                    text = desc,
                    words = retimeWords(line, desc),
                    timingSource = line.takeIf { it.isWordSynced },
                )
            }
        }

        return null
    }

    private fun retimeWords(source: LyricLine, translated: String): List<LyricWord> {
        if (source.words.isEmpty() || translated.isEmpty()) return emptyList()
        return listOf(LyricWord(source.words.first().startMs, source.words.last().endMs, translated))
    }

    private fun splitParenthetical(text: String): Pair<String, String>? {
        val match = TRAILING_PARENS.matchEntire(text.trim()) ?: return null
        val lead = match.groupValues[1].trim()
        val back = match.groupValues[2].trim()
        return if (lead.isNotEmpty() && back.isNotEmpty()) lead to back else null
    }

    private fun normalizeForMatch(text: String): String =
        text.lowercase(Locale.ROOT)
            .replace(NON_LETTER_DIGIT, " ")
            .replace(WHITESPACE, " ")
            .trim()

    private fun comparableText(text: String): String =
        text.trim().lowercase(Locale.ROOT).replace(WHITESPACE, " ")

    private fun languageCandidatesFor(tag: String): List<String> {
        val normalized = tag.trim().replace('_', '-').lowercase(Locale.ROOT)
        return when {
            normalized == "zh-tw" || normalized == "zh-hant" || normalized == "zh-hk" ->
                listOf("zh_tw", "zh-tw", "zh")
            normalized.startsWith("zh") ->
                listOf("zh", "zh_cn", "zh-cn")
            normalized == "fil" || normalized == "tl" ->
                listOf("tl", "fil")
            normalized == "he" || normalized == "iw" ->
                listOf("he", "iw")
            normalized == "id" || normalized == "in" ->
                listOf("id", "in")
            else -> {
                val base = canonicalLanguage(tag)
                listOfNotNull(
                    normalized.replace('-', '_').takeIf { it != base },
                    base.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    private fun canonicalLanguage(tag: String): String = when (
        Locale.forLanguageTag(tag.replace('_', '-')).language.lowercase(Locale.ROOT)
    ) {
        "iw" -> "he"
        "in" -> "id"
        "ji" -> "yi"
        else -> Locale.forLanguageTag(tag.replace('_', '-')).language.lowercase(Locale.ROOT)
    }

    private fun parseSubtitleLines(subtitleBody: String): List<SubtitleLine> =
        runCatching { lyricsJson.decodeFromString<List<SubtitleLine>>(subtitleBody) }
            .getOrNull()
            .orEmpty()

    private fun score(track: Track, title: String, artist: String, seconds: Int): Double {
        var score = 0.0
        val name = track.trackName.trim().lowercase(Locale.ROOT)
        val targetTitle = title.trim().lowercase(Locale.ROOT)
        score += when {
            name == targetTitle -> 80.0
            name.contains(targetTitle) || targetTitle.contains(name) -> 40.0
            else -> 0.0
        }
        if (track.artistName.trim().lowercase(Locale.ROOT).contains(artist.trim().lowercase(Locale.ROOT))) {
            score += 40.0
        }
        track.trackLength?.let { length ->
            val diff = abs(length - seconds)
            score += when {
                diff <= 2 -> 30.0
                diff <= 5 -> 15.0
                diff <= 10 -> 5.0
                else -> -20.0
            }
        }
        return score
    }

    private suspend fun searchTrack(title: String, artist: String): List<Track>? {
        val response = signedGet { token ->
            "$BASE/track.search".toHttpUrl().newBuilder()
                .addQueryParameter("app_id", APP_ID)
                .addQueryParameter("format", "json")
                .addQueryParameter("q_track", title)
                .addQueryParameter("q_artist", artist)
                .addQueryParameter("f_has_lyrics", "1")
                .addQueryParameter("s_track_rating", "desc")
                .addQueryParameter("quorum_factor", "1")
                .addQueryParameter("page_size", "10")
                .addQueryParameter("page", "1")
                .addQueryParameter("usertoken", token)
                .build()
        } ?: return null
        val body = runCatching {
            lyricsJson.decodeFromString<Envelope<TrackSearchBody>>(response)
        }.getOrNull() ?: return null
        return body.message.body?.trackList?.map { it.track }
    }

    private suspend fun fetchSubtitle(trackId: Long): String? {
        val response = signedGet { token ->
            "$BASE/track.subtitle.get".toHttpUrl().newBuilder()
                .addQueryParameter("app_id", APP_ID)
                .addQueryParameter("format", "json")
                .addQueryParameter("track_id", trackId.toString())
                .addQueryParameter("subtitle_format", "mxm")
                .addQueryParameter("usertoken", token)
                .build()
        } ?: return null
        return runCatching {
            lyricsJson.decodeFromString<Envelope<SubtitleBody>>(response)
        }.getOrNull()?.message?.body?.subtitle?.subtitleBody
    }

    private suspend fun fetchRichSync(trackId: Long): String? {
        val response = signedGet { token ->
            "$BASE/track.richsync.get".toHttpUrl().newBuilder()
                .addQueryParameter("app_id", APP_ID)
                .addQueryParameter("format", "json")
                .addQueryParameter("track_id", trackId.toString())
                .addQueryParameter("usertoken", token)
                .build()
        } ?: return null
        return runCatching {
            lyricsJson.decodeFromString<Envelope<RichSyncBody>>(response)
        }.getOrNull()?.message?.body?.richsync?.richsyncBody
    }

    /**
     * Decodes rich-sync offsets without flattening them through line LRC.
     * Source order is retained because punctuation and syllable fragments may share a stamp.
     */
    fun parseRichSyncBody(body: String): List<LyricLine> {
        val entries = runCatching {
            lyricsJson.decodeFromString<List<RichSyncEntry>>(body)
        }.getOrNull() ?: return emptyList()

        return entries.mapNotNull { entry ->
            val lineStart = secondsToMs(entry.startSeconds)
            val lineEnd = maxOf(lineStart, secondsToMs(entry.endSeconds))
            var previousStart = lineStart
            // Fragments carry their own spacing, so a fragment with no space
            // after it is a syllable of a word that carries on — see
            // [wordsFromRuns].
            val runs = entry.fragments.mapIndexedNotNull { index, fragment ->
                if (fragment.text.isEmpty()) return@mapIndexedNotNull null
                val start = maxOf(
                    lineStart,
                    previousStart,
                    secondsToMs(entry.startSeconds + fragment.offsetSeconds),
                )
                val next = entry.fragments.getOrNull(index + 1)?.let {
                    secondsToMs(entry.startSeconds + it.offsetSeconds)
                } ?: lineEnd
                previousStart = start
                TimedRun(start, maxOf(start, minOf(lineEnd, next)), fragment.text)
            }
            val words = wordsFromRuns(runs, spacingIsExplicit = true)

            val text = entry.text.trim().ifEmpty { words.joinToString(" ") { it.text } }
            if (text.isEmpty()) return@mapNotNull null
            LyricLine(
                timeMs = minOf(lineStart, words.firstOrNull()?.startMs ?: lineStart),
                text = text,
                words = words,
                sungUntilMs = lineEnd.takeIf { it > lineStart },
            )
        }.sortedBy { it.timeMs }.withInstrumentalGaps()
    }

    /** Musixmatch's `mxm` subtitle JSON, converted only for the line-sync fallback. */
    private fun subtitleToLrc(subtitleBody: String): String {
        val lines = runCatching { lyricsJson.decodeFromString<List<SubtitleLine>>(subtitleBody) }
            .getOrNull() ?: return ""
        return buildString {
            for (line in lines) {
                if (line.text.isBlank()) continue
                val totalMs = secondsToMs(line.time.total)
                val minutes = totalMs / 1000 / 60
                val seconds = (totalMs / 1000) % 60
                val millis = totalMs % 1000
                appendLine(
                    "[" + "%02d:%02d.%03d".format(Locale.US, minutes, seconds, millis) + "]" + line.text,
                )
            }
        }.trim()
    }

    private fun secondsToMs(seconds: Double): Long = (seconds * 1_000.0).toLong()

    /** Signs and issues [buildUrl]; an auth failure refreshes both moving credentials once. */
    private suspend fun signedGet(buildUrl: (token: String) -> okhttp3.HttpUrl): String? {
        val secret = getSecret()
        val token = getToken(secret) ?: return null
        val first = apiGet(sign(buildUrl(token).toString(), secret))
        if (first != null && !looksUnauthorized(first)) return first

        cachedToken.set(null)
        cachedSecret.set(null)
        val freshSecret = getSecret()
        val freshToken = getToken(freshSecret) ?: return null
        return apiGet(sign(buildUrl(freshToken).toString(), freshSecret))
    }

    /** Musixmatch reports an expired token inside a successful HTTP response. */
    private fun looksUnauthorized(body: String): Boolean =
        runCatching { lyricsJson.decodeFromString<Envelope<kotlinx.serialization.json.JsonElement>>(body) }
            .getOrNull()?.message?.header?.statusCode?.let { it == 401 || it == 402 } ?: false

    private suspend fun getToken(secret: String): String? = cachedToken.get() ?: tokenMutex.withLock {
        cachedToken.get() ?: fetchToken(secret)?.also(cachedToken::set)
    }

    private fun fetchToken(secret: String): String? {
        val url = "$BASE/token.get".toHttpUrl().newBuilder()
            .addQueryParameter("app_id", APP_ID)
            .addQueryParameter("guid", processGuid)
            .addQueryParameter("format", "json")
            .build()
        val body = apiGet(sign(url.toString(), secret)) ?: return null
        return runCatching {
            lyricsJson.decodeFromString<Envelope<TokenBody>>(body)
        }.getOrNull()?.message?.body?.userToken
    }

    /** Reads the rotating signing key from the JavaScript linked by the current web client. */
    private fun getSecret(): String = cachedSecret.get() ?: runCatching {
        val page = browserGet(SEARCH_PAGE, "text/html,application/xhtml+xml")
            ?: error("search page unavailable")
        val script = APP_SCRIPT.find(page)?.groupValues?.get(1)
            ?: error("application script not found")
        val scriptUrl = SEARCH_PAGE.toHttpUrl().resolve(script)?.toString()
            ?: error("invalid application script URL")
        val javascript = browserGet(scriptUrl, "*/*") ?: error("application script unavailable")
        val encoded = ENCODED_SECRET.find(javascript)?.groupValues?.get(1)
            ?: error("signing key not found")
        String(Base64.getDecoder().decode(encoded.reversed()), Charsets.UTF_8)
            .takeIf { it.isNotBlank() }
            ?: error("empty signing key")
    }.getOrElse { FALLBACK_SIGNING_SECRET }.also(cachedSecret::set)

    /** Signs `<url><UTC yyyyMMdd>` with HMAC-SHA256, matching the current web client. */
    private fun sign(url: String, secret: String): String {
        val normalized = url.replace("%20", "+").replace(" ", "+")
        val date = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val raw = mac.doFinal("$normalized$date".toByteArray(Charsets.UTF_8))
        val signature = Base64.getEncoder().encodeToString(raw)
        return "$normalized&signature=${java.net.URLEncoder.encode(signature, "UTF-8")}" +
            "&signature_protocol=sha256"
    }

    private fun apiGet(url: String): String? = request(url, "application/json, text/plain, */*")

    private fun browserGet(url: String, accept: String): String? =
        request(url, accept, cookie = "mxm_bab=AB")

    private fun request(url: String, accept: String, cookie: String? = null): String? = runCatching {
        val request = Request.Builder().url(url)
            .header("User-Agent", BROWSER_AGENT)
            .header("Accept", accept)
            .header("Accept-Language", "en-US,en;q=0.9")
            .apply { if (cookie != null) header("Cookie", cookie) }
            .build()
        client.newCall(request).execute().use { response ->
            if (response.isSuccessful) response.body?.string() else null
        }
    }.getOrNull()

    @Serializable
    private data class Envelope<T>(val message: Message<T>)

    @Serializable
    private data class Message<T>(val header: Header, val body: T? = null)

    @Serializable
    private data class Header(@SerialName("status_code") val statusCode: Int = 0)

    @Serializable
    private data class TokenBody(@SerialName("user_token") val userToken: String)

    @Serializable
    private data class TrackSearchBody(
        @SerialName("track_list") val trackList: List<TrackWrapper> = emptyList(),
    )

    @Serializable
    private data class TrackWrapper(val track: Track)

    @Serializable
    private data class Track(
        @SerialName("track_id") val trackId: Long,
        @SerialName("commontrack_id") val commontrackId: Long? = null,
        @SerialName("track_name") val trackName: String = "",
        @SerialName("artist_name") val artistName: String = "",
        @SerialName("track_length") val trackLength: Int? = null,
        @SerialName("has_subtitles") val hasSubtitles: Int? = null,
        @SerialName("has_richsync") val hasRichSync: Int? = null,
        @SerialName("track_lyrics_translation_status") val translationStatus: List<TranslationStatus>? = null,
    )

    @Serializable
    private data class TranslationStatus(
        @SerialName("from") val fromLanguage: String = "",
        @SerialName("to") val toLanguage: String = "",
    )

    @Serializable
    private data class TranslationsBody(
        @SerialName("translations_list") val translationsList: List<TranslationWrapper> = emptyList(),
    )

    @Serializable
    private data class TranslationWrapper(
        val translation: CrowdTranslation? = null,
    )

    @Serializable
    data class CrowdTranslation(
        val description: String = "",
        @SerialName("matched_line") val matchedLine: String = "",
        @SerialName("subtitle_matched_line") val subtitleMatchedLine: String = "",
        val snippet: String = "",
        val language: String = "",
        @SerialName("selected_language") val selectedLanguage: String = "",
    )

    @Serializable
    private data class SubtitleBody(val subtitle: Subtitle? = null)

    @Serializable
    private data class Subtitle(@SerialName("subtitle_body") val subtitleBody: String)

    @Serializable
    data class SubtitleLine(val text: String, val time: SubtitleTime)

    @Serializable
    data class SubtitleTime(val total: Double)

    @Serializable
    private data class RichSyncBody(val richsync: RichSync? = null)

    @Serializable
    private data class RichSync(@SerialName("richsync_body") val richsyncBody: String? = null)

    @Serializable
    private data class RichSyncEntry(
        @SerialName("ts") val startSeconds: Double,
        @SerialName("te") val endSeconds: Double,
        @SerialName("l") val fragments: List<RichSyncFragment> = emptyList(),
        @SerialName("x") val text: String = "",
    )

    @Serializable
    private data class RichSyncFragment(
        @SerialName("c") val text: String,
        @SerialName("o") val offsetSeconds: Double,
    )

    private val APP_SCRIPT = Regex(
        """src=["']([^"']*/_next/static/chunks/pages/_app-[^"']+\.js)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val ENCODED_SECRET = Regex("""from\(\s*["']([^"']+)["']\s*\.split""")
    private val TRAILING_PARENS = Regex("""^(.*?)\s*\(([^()]+)\)\s*$""")
    private val NON_LETTER_DIGIT = Regex("""[^\p{L}\p{N}\s]""")
    private val WHITESPACE = Regex("""\s+""")
}
