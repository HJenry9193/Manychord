package com.music.manychord.data.lyrics

import com.music.manychord.platform.HttpRequest
import com.music.manychord.platform.NetHttp
import com.music.manychord.platform.currentTimeMillis
import com.music.manychord.platform.hmacSha256
import com.music.manychord.platform.ioDispatcher
import com.music.manychord.platform.languageOf
import com.music.manychord.platform.normalizeNfd
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.takeFrom
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/**
 * Rich word timing, line-synced fallback, and crowd-curated translations from Musixmatch,
 * shared across Android, Desktop JVM, and iOS (`commonMain`).
 */
object Musixmatch {

    data class TranslatedLyrics(
        val lines: List<LyricLine>,
        val sourceLanguage: String,
        val sameLanguage: Boolean,
    )

    private const val MOBILE_API = "https://apic-appmobile.musixmatch.com/ws/1.1"
    private const val MOBILE_APP_ID = "mac-ios-v2.0"
    private const val MOBILE_APP_VERSION = "10.1.1"
    private const val MOBILE_USER_AGENT = "Musixmatch/2025120901 CFNetwork/3860.300.31 Darwin/25.2.0"

    private const val WEB_BASE = "https://apic.musixmatch.com/ws/1.1"
    private const val WEB_APP_ID = "mxm-com-v1.0"
    private const val SEARCH_PAGE = "https://www.musixmatch.com/search"
    private const val BROWSER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val FALLBACK_SIGNING_SECRET = "f41b12816fd30cb985386b2cd8950872"

    private const val TOKEN_LIFETIME_MS = 55L * 60L * 1000L

    private val tokenMutex = Mutex()
    private val mobileToken = AtomicReference<String?>(null)
    @Volatile
    private var mobileTokenExpiresAtMs: Long = 0L

    private val webTokenMutex = Mutex()
    private val cachedSecret = AtomicReference<String?>(null)
    private val cachedWebToken = AtomicReference<String?>(null)
    private val processGuid = Uuid.random().toString()

    private const val MAX_REMEMBERED_TRACKS = 64
    private val cacheLock = SynchronizedObject()
    private val commontrackByTrackKey = LinkedHashMap<String, Long>()
    private val translationsByCommontrackAndLang = LinkedHashMap<String, List<CrowdTranslation>>()
    private val recentTracks = LinkedHashMap<String, List<Track>>()

    private fun <V> lruGet(map: LinkedHashMap<String, V>, key: String): V? = synchronized(cacheLock) {
        map.remove(key)?.also { map[key] = it }
    }

    private fun <V> lruPut(map: LinkedHashMap<String, V>, key: String, value: V) = synchronized(cacheLock) {
        map.remove(key)
        map[key] = value
        while (map.size > MAX_REMEMBERED_TRACKS) {
            map.remove(map.keys.first())
        }
    }

    suspend fun prewarmCommontrack(
        title: String,
        artist: String,
        durationMs: Long,
        isrc: String? = null,
    ): Long? = withContext(ioDispatcher) {
        val cleanTitle = title.forLyricsSearch().ifBlank { title.trim() }
        val cleanArtist = artist.artistForLyricsSearch().ifBlank { artist.trim() }
        rememberedCommontrack(title, artist)?.let { return@withContext it }
        rememberedCommontrack(cleanTitle, cleanArtist)?.let { return@withContext it }

        getMobileToken(forceRefresh = false)
        if (!isrc.isNullOrBlank()) {
            val byIsrc = trackByIsrc(isrc)?.commontrackId?.takeIf { it > 0L }
            if (byIsrc != null) {
                noteCommontrack(title, artist, byIsrc)
                noteCommontrack(cleanTitle, cleanArtist, byIsrc)
                return@withContext byIsrc
            }
        }
        for ((qTitle, qArtist) in searchQueriesFor(title, artist).take(3)) {
            val matched = matchCommontrack(qTitle, qArtist, durationMs)
            if (matched != null && matched > 0L) {
                noteCommontrack(title, artist, matched)
                noteCommontrack(cleanTitle, cleanArtist, matched)
                noteCommontrack(qTitle, qArtist, matched)
                return@withContext matched
            }
        }
        null
    }

    fun noteCommontrack(title: String, artist: String, commontrackId: Long?) {
        if (commontrackId == null || commontrackId <= 0L) return
        val key = trackCacheKey(title, artist)
        if (key.isNotEmpty()) lruPut(commontrackByTrackKey, key, commontrackId)
    }

    private fun rememberedCommontrack(title: String, artist: String): Long? {
        val key = trackCacheKey(title, artist)
        return lruGet(commontrackByTrackKey, key)?.takeIf { it > 0L }
    }

    private fun trackCacheKey(title: String, artist: String): String =
        "${lineKey(title)}|${lineKey(artist)}"

    // ---- Lyrics loading (`macro.subtitles.get`) ----

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(ioDispatcher) {
        val queries = searchQueriesFor(title, artist)
        for ((qTitle, qArtist) in queries) {
            fetchMacroLyrics(qTitle, qArtist, album, durationMs, title, artist)?.let { return@withContext it }
        }

        val seconds = (durationMs / 1000).toInt()
        val track = bestTrack(title, artist, seconds) ?: return@withContext null
        noteCommontrack(title, artist, track.commontrackId)

        if (track.hasRichSync != 0) {
            val rich = fetchRichSync(track.trackId)
                ?.let(::parseRichSyncBody)
                ?.takeIf { lines -> lines.any { it.isWordSynced } }
            if (rich != null) return@withContext rich
        }

        val subtitle = if (track.hasSubtitles != 0) fetchSubtitle(track.trackId) else null
        val lrc = subtitle?.let(::subtitleToLrc)?.takeIf { it.isNotBlank() }
        if (lrc != null) {
            return@withContext LrcLib.parseLrc(lrc).takeIf { it.isNotEmpty() }
        }

        fetchPlainLyrics(track.trackId, track.commontrackId)
            ?.let(::parsePlainLyrics)
            ?.takeIf { it.isNotEmpty() }
    }

    private suspend fun fetchMacroLyrics(
        queryTitle: String,
        queryArtist: String,
        album: String?,
        durationMs: Long,
        matchTitle: String,
        matchArtist: String,
    ): List<LyricLine>? {
        val params = LinkedHashMap<String, String>().apply {
            put("namespace", "lyrics_richsynched")
            put("subtitle_format", "mxm")
            put("optional_calls", "track.richsync")
            put("richsync_compact_type", "words")
            put("q_track", queryTitle)
            put("q_artist", queryArtist)
            if (!album.isNullOrBlank()) put("q_album", album)
            val seconds = (durationMs / 1000L).toInt()
            if (seconds > 0) put("q_duration", seconds.toString())
        }
        val body = mobileCall("macro.subtitles.get", params) ?: return null
        val calls = (body["macro_calls"] as? JsonObject) ?: return null

        val matchedTrack = callBody(calls, "matcher.track.get")?.get("track") as? JsonObject ?: return null
        val trackName = matchedTrack.string("track_name")
        val artistName = matchedTrack.string("artist_name")
        val trackLength = matchedTrack.int("track_length") ?: 0
        val durationCheckMs = if (trackLength > 0) durationMs else 0L
        if (!LrcRed.matchesTitleAndArtist(trackName, artistName, matchTitle, matchArtist)) {
            return null
        }
        if (durationCheckMs > 0L && abs(trackLength * 1000L - durationCheckMs) > 8_000L) {
            return null
        }

        val commontrackId = matchedTrack.long("commontrack_id")
        noteCommontrack(matchTitle, matchArtist, commontrackId)
        noteCommontrack(queryTitle, queryArtist, commontrackId)

        if (matchedTrack.int("instrumental") == 1) return null

        val richBody = (callBody(calls, "track.richsync.get")?.get("richsync") as? JsonObject)
            ?.string("richsync_body")
        if (!richBody.isNullOrBlank()) {
            val rich = parseRichSyncBody(richBody)
            if (rich.isNotEmpty()) return rich
        }

        val subtitleList = callBody(calls, "track.subtitles.get")?.get("subtitle_list") as? JsonArray
        val firstSub = (subtitleList?.firstOrNull() as? JsonObject)?.get("subtitle") as? JsonObject
        val subtitleBody = firstSub?.string("subtitle_body")
        if (!subtitleBody.isNullOrBlank()) {
            val lrc = subtitleToLrc(subtitleBody)
            if (lrc.isNotBlank()) {
                val parsed = LrcLib.parseLrc(lrc)
                if (parsed.isNotEmpty()) return parsed
            }
        }

        val plainBody = (callBody(calls, "track.lyrics.get")?.get("lyrics") as? JsonObject)
            ?.string("lyrics_body")
        if (!plainBody.isNullOrBlank()) {
            val plain = parsePlainLyrics(plainBody)
            if (plain.isNotEmpty()) return plain
        }

        return null
    }

    private fun callBody(calls: JsonObject, name: String): JsonObject? {
        val call = (calls[name] as? JsonObject)?.get("message") as? JsonObject ?: return null
        val status = (call["header"] as? JsonObject)?.int("status_code") ?: 0
        return if (status == 200) call["body"] as? JsonObject else null
    }

    // ---- Translation loading & 4-pass matching ----

    suspend fun translate(
        title: String,
        artist: String,
        durationMs: Long,
        lines: List<LyricLine>,
        targetLanguageTag: String,
        isrc: String? = null,
    ): TranslatedLyrics? = withContext(ioDispatcher) {
        if (lines.isEmpty() || targetLanguageTag.isBlank()) return@withContext null
        val seconds = (durationMs / 1000).toInt()
        val cleanTitle = title.forLyricsSearch().ifBlank { title.trim() }
        val cleanArtist = artist.artistForLyricsSearch().ifBlank { artist.trim() }
        val canonicalTarget = canonicalLanguage(targetLanguageTag)
        val nonGapLineCount = lines.count { !it.isGap && it.text.isNotBlank() && !Genius.isSectionHeader(it.text) }.coerceAtLeast(1)
        val enoughThreshold = maxOf(1, minOf(10, (nonGapLineCount + 2) / 3))

        val triedCommontrackIds = HashSet<Long>()
        var bestPartialResult: TranslatedLyrics? = null
        var bestPartialChangedCount = 0

        suspend fun evaluateCommontrack(cid: Long?): TranslatedLyrics? {
            if (cid == null || cid <= 0L || !triedCommontrackIds.add(cid)) return null
            val paged = fetchPagedTranslationsByCommontrack(cid, targetLanguageTag)
            if (paged.isEmpty()) return null
            val mapped = mapTranslationsToLines(lines, paged) ?: return null
            val changedCount = mapped.zip(lines).count { (t, o) -> !o.isGap && t.text != o.text }
            val candidateResult = buildTranslatedLyrics(lines, mapped, paged, canonicalTarget)
            if (changedCount >= enoughThreshold) {
                noteCommontrack(title, artist, cid)
                noteCommontrack(cleanTitle, cleanArtist, cid)
                return candidateResult
            }
            if (changedCount > bestPartialChangedCount) {
                bestPartialChangedCount = changedCount
                bestPartialResult = candidateResult
            }
            return null
        }

        evaluateCommontrack(rememberedCommontrack(title, artist))?.let { return@withContext it }
        evaluateCommontrack(rememberedCommontrack(cleanTitle, cleanArtist))?.let { return@withContext it }

        if (!isrc.isNullOrBlank()) {
            val isrcCid = trackByIsrc(isrc)?.commontrackId
            evaluateCommontrack(isrcCid)?.let { return@withContext it }
        }

        val searchPairs = searchQueriesFor(title, artist)
        if (searchPairs.isNotEmpty()) {
            val (firstTitle, firstArtist) = searchPairs.first()
            val primaryCid = matchCommontrack(firstTitle, firstArtist, durationMs)
            evaluateCommontrack(primaryCid)?.let { return@withContext it }
        }

        val sampleLyrics = lines
            .asSequence()
            .filter { !it.isGap && it.text.isNotBlank() && !Genius.isSectionHeader(it.text) }
            .map { it.text.trim() }
            .filter { it.length >= 8 }
            .distinct()
            .sortedByDescending { it.length }
            .take(3)
            .toList()

        val parallelCids = coroutineScope {
            val jobs = buildList {
                for ((qTitle, qArtist) in searchPairs.drop(1).take(3)) {
                    add(async { matchCommontrack(qTitle, qArtist, durationMs)?.let(::listOf).orEmpty() })
                }
                add(async { fallbackSearchCommontracks(cleanTitle, cleanArtist) })
                if (cleanTitle != title || cleanArtist != artist) {
                    add(async { fallbackSearchCommontracks(title, artist) })
                }
                sampleLyrics.firstOrNull()?.let { firstSample ->
                    add(
                        async {
                            searchTrackByLyrics(firstSample, title = "", artist = cleanArtist, seconds = seconds)
                                .mapNotNull { it.commontrackId?.takeIf { cid -> cid > 0L } }
                        },
                    )
                }
            }
            jobs.awaitAll().flatten().distinct()
        }

        for (cid in parallelCids) {
            evaluateCommontrack(cid)?.let { return@withContext it }
        }

        bestPartialResult
    }

    private fun buildTranslatedLyrics(
        original: List<LyricLine>,
        mapped: List<LyricLine>,
        translations: List<CrowdTranslation>,
        canonicalTarget: String,
    ): TranslatedLyrics {
        val sourceLang = translations.firstOrNull { it.languageFrom.isNotBlank() }?.languageFrom
            ?: translations.firstOrNull { it.language.isNotBlank() }?.language
            ?: "und"
        val allUnchanged = mapped.zip(original).all { (trans, orig) ->
            comparableText(trans.text) == comparableText(orig.text) &&
                comparableText(trans.background?.text.orEmpty()) == comparableText(orig.background?.text.orEmpty())
        }
        val isSameLang = (sourceLang != "und" && canonicalLanguage(sourceLang) == canonicalTarget) || allUnchanged
        return TranslatedLyrics(
            lines = mapped,
            sourceLanguage = sourceLang,
            sameLanguage = isSameLang,
        )
    }

    private suspend fun matchCommontrack(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): Long? {
        if (title.isBlank() && artist.isBlank()) return null
        val params = LinkedHashMap<String, String>().apply {
            put("q_track", title)
            put("q_artist", artist)
            if (!album.isNullOrBlank()) put("q_album", album)
            val seconds = (durationMs / 1000L).toInt()
            if (seconds > 0) put("q_duration", seconds.toString())
        }
        val body = mobileCall("matcher.track.get", params)
        return (body?.get("track") as? JsonObject)?.long("commontrack_id")?.takeIf { it > 0L }
    }

    private suspend fun fallbackSearchCommontracks(title: String, artist: String): List<Long> {
        val cleanTitle = stripParentheses(title).substringBefore(" - ").trim()
        val leadArtist = artist.split(LEAD_ARTIST_SPLITTER).firstOrNull()?.trim().orEmpty()
        val searchTitle = cleanTitle.ifEmpty { title.trim() }
        val searchArtist = leadArtist.ifEmpty { artist.trim() }
        if (searchTitle.isEmpty()) return emptyList()

        val wantedTitle = lineKey(searchTitle)
        val result = ArrayList<Long>()

        for (candidateArtist in listOf(searchArtist, artist.trim()).distinct().filter { it.isNotEmpty() }) {
            val body = mobileCall(
                "track.search",
                mapOf(
                    "q_track" to searchTitle,
                    "q_artist" to candidateArtist,
                    "page_size" to "5",
                    "page" to "1",
                    "s_track_rating" to "desc",
                ),
            )
            val trackList = body?.get("track_list") as? JsonArray
            if (trackList != null) {
                for (item in trackList) {
                    val t = (item as? JsonObject)?.get("track") as? JsonObject ?: continue
                    val cid = t.long("commontrack_id") ?: continue
                    if (cid <= 0L) continue
                    val tName = lineKey(stripParentheses(t.string("track_name")))
                    if (wantedTitle.isNotEmpty() && tName.isNotEmpty() &&
                        tName != wantedTitle && !tName.contains(wantedTitle) && !wantedTitle.contains(tName)
                    ) {
                        continue
                    }
                    if (cid !in result) result.add(cid)
                }
            }
            if (result.isNotEmpty()) break
        }
        return result
    }

    private fun codesFor(tag: String): List<String> {
        val normalized = tag.trim().replace('_', '-')
        val lower = normalized.lowercase()
        if (lower.startsWith("zh")) {
            val isHant = lower.contains("hant") || lower.contains("tw") || lower.contains("hk") || lower.contains("mo")
            return if (isHant) listOf("z1", "zh_tw", "zh") else listOf("zh", "zh_cn")
        }
        val base = lower.substringBefore('-')
        if (base == "nb") return listOf("nb", "no")
        if (base == "fil" || base == "tl") return listOf("tl", "fil")
        if (base == "he" || base == "iw") return listOf("he", "iw")
        if (base == "id" || base == "in") return listOf("id", "in")
        return if (base == lower) listOf(lower) else listOf(normalized.replace('-', '_'), base)
    }

    fun lineKey(line: String?): String {
        if (line.isNullOrBlank()) return ""
        val folded = normalizeNfd(line)
            .replace(COMBINING_MARKS, "")
            .replace('ł', 'l')
            .replace('Ł', 'l')
            .replace('ø', 'o')
            .replace('Ø', 'o')
            .lowercase()
        val words = ArrayList<String>()
        var start = -1
        for (i in folded.indices) {
            val ch = folded[i]
            if (ch.isLetterOrDigit()) {
                if (start < 0) start = i
            } else if (start >= 0) {
                words.add(folded.substring(start, i))
                start = -1
            }
        }
        if (start >= 0) words.add(folded.substring(start))
        return words.joinToString(" ")
    }

    private val CONTRACTION_MAP: Map<String, List<String>> = mapOf(
        "im" to listOf("i", "am"),
        "ive" to listOf("i", "have"),
        "id" to listOf("i", "would"),
        "ill" to listOf("i", "will"),
        "youre" to listOf("you", "are"),
        "youve" to listOf("you", "have"),
        "youd" to listOf("you", "would"),
        "youll" to listOf("you", "will"),
        "hes" to listOf("he", "is"),
        "hed" to listOf("he", "would"),
        "hell" to listOf("he", "will"),
        "shes" to listOf("she", "is"),
        "shed" to listOf("she", "would"),
        "shell" to listOf("she", "will"),
        "its" to listOf("it", "is"),
        "itll" to listOf("it", "will"),
        "were" to listOf("we", "are"),
        "weve" to listOf("we", "have"),
        "wed" to listOf("we", "would"),
        "well" to listOf("we", "will"),
        "theyre" to listOf("they", "are"),
        "theyve" to listOf("they", "have"),
        "theyd" to listOf("they", "would"),
        "theyll" to listOf("they", "will"),
        "thats" to listOf("that", "is"),
        "thatll" to listOf("that", "will"),
        "thatd" to listOf("that", "would"),
        "theres" to listOf("there", "is"),
        "therell" to listOf("there", "will"),
        "heres" to listOf("here", "is"),
        "whats" to listOf("what", "is"),
        "whatre" to listOf("what", "are"),
        "whos" to listOf("who", "is"),
        "whore" to listOf("who", "are"),
        "wheres" to listOf("where", "is"),
        "whens" to listOf("when", "is"),
        "whys" to listOf("why", "is"),
        "hows" to listOf("how", "is"),
        "dont" to listOf("do", "not"),
        "doesnt" to listOf("does", "not"),
        "didnt" to listOf("did", "not"),
        "cant" to listOf("can", "not"),
        "cannot" to listOf("can", "not"),
        "couldnt" to listOf("could", "not"),
        "wouldnt" to listOf("would", "not"),
        "shouldnt" to listOf("should", "not"),
        "wont" to listOf("will", "not"),
        "isnt" to listOf("is", "not"),
        "arent" to listOf("are", "not"),
        "wasnt" to listOf("was", "not"),
        "werent" to listOf("were", "not"),
        "havent" to listOf("have", "not"),
        "hasnt" to listOf("has", "not"),
        "hadnt" to listOf("had", "not"),
        "aint" to listOf("is", "not"),
        "gonna" to listOf("going", "to"),
        "wanna" to listOf("want", "to"),
        "gotta" to listOf("got", "to"),
        "hafta" to listOf("have", "to"),
        "hasta" to listOf("has", "to"),
        "oughta" to listOf("ought", "to"),
        "outta" to listOf("out", "of"),
        "kinda" to listOf("kind", "of"),
        "sorta" to listOf("sort", "of"),
        "lotta" to listOf("lot", "of"),
        "lemme" to listOf("let", "me"),
        "gimme" to listOf("give", "me"),
        "gotcha" to listOf("got", "you"),
        "betcha" to listOf("bet", "you"),
        "whatcha" to listOf("what", "are", "you"),
        "tryna" to listOf("trying", "to"),
        "finna" to listOf("fixing", "to"),
        "coulda" to listOf("could", "have"),
        "woulda" to listOf("would", "have"),
        "shoulda" to listOf("should", "have"),
        "musta" to listOf("must", "have"),
        "mighta" to listOf("might", "have"),
        "needa" to listOf("need", "to"),
        "usedta" to listOf("used", "to"),
        "supposta" to listOf("supposed", "to"),
        "cmon" to listOf("come", "on"),
        "cause" to listOf("because"),
        "cuz" to listOf("because"),
        "cos" to listOf("because"),
        "coz" to listOf("because"),
        "bout" to listOf("about"),
        "til" to listOf("until"),
        "till" to listOf("until"),
        "em" to listOf("them"),
        "ya" to listOf("you"),
        "yall" to listOf("you", "all"),
        "maam" to listOf("madam"),
        "oer" to listOf("over"),
        "neer" to listOf("never"),
        "eer" to listOf("ever"),
        "lil" to listOf("little"),
        "n" to listOf("and"),
        "ok" to listOf("okay"),
        "alright" to listOf("all", "right"),
    )

    private val JAPANESE_TE_IRU_REGEX = Regex("""([てで])いる""")
    private val JAPANESE_TE_IKU_REGEX = Regex("""([てで])いく""")
    private val JAPANESE_TE_SHIMAU_REGEX = Regex("""てしまう""")
    private val JAPANESE_DE_SHIMAU_REGEX = Regex("""でしまう""")
    private val JAPANESE_SAMA_REGEX = Regex("""様""")
    private val JAPANESE_KODOMO_REGEX = Regex("""子ども""")
    private val ENGLISH_APOSTROPHE_S_REGEX = Regex("""\b([a-z]{3,})['\u2019\u2018\u02BC]s\b""", RegexOption.IGNORE_CASE)

    private fun normalizeJapaneseOrthography(text: String): String =
        text.replace(JAPANESE_TE_IRU_REGEX, "$1る")
            .replace(JAPANESE_TE_IKU_REGEX, "$1く")
            .replace(JAPANESE_TE_SHIMAU_REGEX, "ちゃう")
            .replace(JAPANESE_DE_SHIMAU_REGEX, "じゃう")
            .replace(JAPANESE_SAMA_REGEX, "さま")
            .replace(JAPANESE_KODOMO_REGEX, "子供")

    private fun canonicalWords(line: String?): List<String> {
        if (line.isNullOrBlank()) return emptyList()
        val squashed = line.replace("'", "")
            .replace("\u2019", "")
            .replace("\u2018", "")
            .replace("\u02BC", "")
        val baseKey = lineKey(squashed)
        if (baseKey.isEmpty()) return emptyList()
        val rawWords = baseKey.split(' ')
        val out = ArrayList<String>(rawWords.size + 2)
        val lowerOrig = line.lowercase()
        for (w in rawWords) {
            if (w.isEmpty()) continue
            val exp = CONTRACTION_MAP[w]
            if (exp != null) {
                out.addAll(exp)
            } else if (w.length > 4 && w.endsWith("in") && !w.endsWith("ing") &&
                (lowerOrig.contains("$w'") || lowerOrig.contains("$w\u2019"))
            ) {
                out.add(w + "g")
            } else if (w.length > 4 && w.endsWith("s") &&
                (lowerOrig.contains("${w.dropLast(1)}'s") || lowerOrig.contains("${w.dropLast(1)}\u2019s"))
            ) {
                out.add(w.dropLast(1))
                out.add("is")
            } else {
                out.add(w)
            }
        }
        return out
    }

    private fun canonicalKey(line: String?): String = canonicalWords(line).joinToString(" ")

    private fun stemCanonicalKey(line: String?): String {
        if (line.isNullOrBlank()) return ""
        val withoutPossessive = ENGLISH_APOSTROPHE_S_REGEX.replace(line, "$1")
        return canonicalWords(withoutPossessive).joinToString(" ")
    }

    private fun stripParentheses(s: String?): String {
        if (s.isNullOrBlank()) return ""
        val out = StringBuilder(s.length)
        var depth = 0
        for (c in s) {
            when (c) {
                '(', '[', '（', '【' -> depth++
                ')', ']', '）', '】' -> if (depth > 0) depth--
                else -> if (depth == 0) out.append(c)
            }
        }
        return out.toString()
    }

    private fun isUnspacedCjkScript(text: String): Boolean = text.any { ch ->
        val code = ch.code
        code in 0x3040..0x309F ||
            code in 0x30A0..0x30FF ||
            code in 0x4E00..0x9FFF ||
            code in 0x3400..0x4DBF
    }

    private fun compactKey(line: String?): String =
        lineKey(line).replace(" ", "")

    private fun compactJaKey(line: String?): String =
        lineKey(normalizeJapaneseOrthography(line.orEmpty())).replace(" ", "")

    private fun indexTranslationPair(source: String?, text: String?, into: MutableMap<String, String>) {
        val src = source?.trim().orEmpty()
        val dst = text?.trim().orEmpty()
        if (src.isEmpty() || dst.isEmpty()) return

        fun putAllKeys(s: String, d: String) {
            val k1 = lineKey(s)
            if (k1.isNotEmpty() && k1 !in into) into[k1] = d
            val k2 = canonicalKey(s)
            if (k2.isNotEmpty() && k2 !in into) into[k2] = d
            val k3 = stemCanonicalKey(s)
            if (k3.isNotEmpty() && k3 !in into) into[k3] = d
            if (isUnspacedCjkScript(s)) {
                val ck = compactKey(s)
                if (ck.isNotEmpty() && ck !in into) into[ck] = d
                val cjkNorm = compactJaKey(s)
                if (cjkNorm.isNotEmpty() && cjkNorm !in into) into[cjkNorm] = d
            }
        }

        putAllKeys(src, dst)

        val strippedSrc = stripParentheses(src)
        if (strippedSrc.isNotEmpty() && strippedSrc != src) {
            val strippedTrans = stripParentheses(dst).trim().ifEmpty { dst }
            putAllKeys(strippedSrc, strippedTrans)
        }

        val splitSrc = splitParenthetical(src)
        if (splitSrc != null) {
            val (srcLead, srcBack) = splitSrc
            val splitDst = splitParenthetical(dst)
            if (splitDst != null) {
                val (dstLead, dstBack) = splitDst
                putAllKeys(srcLead, dstLead)
                putAllKeys(srcBack, dstBack)
            }
        }

        if (src.contains('\n') && dst.contains('\n')) {
            val cleanSL = src.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val cleanTL = dst.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (cleanSL.size > 1 && cleanSL.size == cleanTL.size) {
                for (i in cleanSL.indices) {
                    putAllKeys(cleanSL[i], cleanTL[i])
                }
            }
        }
    }

    private fun findMatch(text: String?, lookup: Map<String, String>): String? {
        if (text.isNullOrBlank()) return null

        fun lookupSingle(s: String): String? {
            val k1 = lineKey(s)
            if (k1.isNotEmpty()) lookup[k1]?.let { return it }
            val k2 = canonicalKey(s)
            if (k2.isNotEmpty()) lookup[k2]?.let { return it }
            val k3 = stemCanonicalKey(s)
            if (k3.isNotEmpty()) lookup[k3]?.let { return it }
            if (isUnspacedCjkScript(s)) {
                val ck = k1.replace(" ", "")
                if (ck.isNotEmpty()) lookup[ck]?.let { return it }
                val cjkNorm = compactJaKey(s)
                if (cjkNorm.isNotEmpty()) lookup[cjkNorm]?.let { return it }
            }
            return null
        }

        lookupSingle(text)?.let { return it }
        val stripped = stripParentheses(text)
        if (stripped.isNotEmpty() && stripped != text) {
            lookupSingle(stripped)?.let { return it }
        }
        return null
    }

    private val KOREAN_CLAUSE_ENDINGS = listOf(
        "는데", "지만", "니까", "잖아", "거든", "면서", "여서",
        "아서", "어서", "하고", "이고", "으며", "다면", "으면", "건만",
    )

    private val CLAUSE_BREAK_CHARS = setOf(
        ',', '.', '!', '?', ';', ':', '~', '…', '—', '-', ')', '】', '」', '』', '"', '\'',
        '،', '、', '。', '！', '？', '；', '：',
    )

    private fun isClauseBreakToken(tok: String): Boolean {
        if (tok.isEmpty()) return false
        if (tok.last() in CLAUSE_BREAK_CHARS) return true
        if (tok.length >= 2) {
            for (ending in KOREAN_CLAUSE_ENDINGS) {
                if (tok.endsWith(ending)) return true
            }
        }
        return false
    }

    internal fun splitTranslation(trans: String, weights: List<Int>): List<String> {
        val k = weights.size
        if (k == 0) return emptyList()
        val trimmed = trans.trim()
        if (k == 1 || trimmed.isEmpty()) {
            return List(k) { if (it == 0) trimmed else "" }
        }

        if (trimmed.contains('\n')) {
            val cleanLines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (cleanLines.size == k) return cleanLines
        }

        val tokens = trimmed.split(WHITESPACE).filter { it.isNotEmpty() }
        val m = tokens.size
        var totalWeight = weights.sum().toDouble()
        if (totalWeight <= 0.0) totalWeight = k.toDouble()

        if (m >= k) {
            val cuts = IntArray(k + 1)
            cuts[0] = 0
            cuts[k] = m
            var cumWeight = 0.0
            for (i in 1 until k) {
                cumWeight += weights[i - 1].coerceAtLeast(1)
                var target = ((cumWeight / totalWeight) * m).roundToInt()
                val minCut = cuts[i - 1] + 1
                val maxCut = m - (k - i)
                if (maxCut < minCut) {
                    cuts[i] = minCut.coerceAtMost(m)
                    continue
                }
                target = target.coerceIn(minCut, maxCut)

                var bestCut = target
                var bestDist = 999
                val lo = maxOf(minCut, target - 2)
                val hi = minOf(maxCut, target + 2)
                for (c in lo..hi) {
                    if (isClauseBreakToken(tokens[c - 1])) {
                        val dist = abs(c - target)
                        if (dist < bestDist) {
                            bestDist = dist
                            bestCut = c
                        }
                    }
                }
                cuts[i] = bestCut
            }

            return List(k) { i ->
                val start = cuts[i]
                val end = cuts[i + 1]
                if (end > start && start < m) {
                    val rawPart = tokens.subList(start, end.coerceAtMost(m)).joinToString(" ")
                    cleanSplitBoundary(rawPart, isFirst = i == 0, isLast = i == k - 1)
                } else {
                    ""
                }
            }
        }

        val chars = ArrayList<String>()
        trimmed.forEachCodePoint { cp ->
            chars.add(codePointToString(cp))
        }
        val cLen = chars.size
        if (cLen >= k) {
            val out = ArrayList<String>(k)
            var prev = 0
            var cumW = 0.0
            for (i in 0 until k) {
                cumW += weights[i].coerceAtLeast(1)
                var next = if (i == k - 1) cLen else ((cumW / totalWeight) * cLen).roundToInt()
                val minNext = prev + 1
                val maxNext = cLen - (k - 1 - i)
                if (next < minNext) next = minNext
                if (next > maxNext) next = maxNext
                val rawPart = chars.subList(prev, next).joinToString("").trim()
                out.add(cleanSplitBoundary(rawPart, isFirst = i == 0, isLast = i == k - 1))
                prev = next
            }
            return out
        }

        return List(k) { if (it == 0) trimmed else "" }
    }

    private fun cleanSplitBoundary(part: String, isFirst: Boolean, isLast: Boolean): String {
        var s = part.trim()
        if (!isFirst) {
            s = s.trimStart(',', '，', '、', ';', ' ').trimStart()
        }
        if (!isLast) {
            s = s.trimEnd(',', '，', '、', ';', ' ').trimEnd()
        }
        return s
    }

    suspend fun mapTranslationsToLines(
        lines: List<LyricLine>,
        translations: List<CrowdTranslation>,
        subtitleLinesProvider: suspend () -> List<SubtitleLine> = { emptyList() },
    ): List<LyricLine>? {
        val valid = translations.filter { it.description.isNotBlank() }
        if (valid.isEmpty() || lines.isEmpty()) return null

        val lookup = LinkedHashMap<String, String>()
        for (item in valid) {
            val desc = item.description.trim()
            if (desc.isEmpty()) continue
            indexTranslationPair(item.snippet, desc, lookup)
            indexTranslationPair(item.matchedLine, desc, lookup)
            indexTranslationPair(item.subtitleMatchedLine, desc, lookup)
        }
        if (lookup.isEmpty()) return null

        val n = lines.size
        val rawTexts = ArrayList<String>(n)
        val fullTexts = ArrayList<String>(n)
        val lineCanonWords = ArrayList<List<String>>(n)
        val lineWordCounts = IntArray(n)

        for (i in 0 until n) {
            val line = lines[i]
            val raw = if (line.isGap || Genius.isSectionHeader(line.text)) "" else line.text.trim()
            rawTexts.add(raw)
            val bgText = line.background?.text?.trim().orEmpty()
            val full = if (bgText.isNotEmpty() && raw.isNotEmpty()) {
                val wrapped = if (bgText.startsWith("(")) bgText else "($bgText)"
                "$raw $wrapped"
            } else {
                raw
            }
            fullTexts.add(full)
            val cw = canonicalWords(raw)
            lineCanonWords.add(cw)
            lineWordCounts[i] = cw.size.coerceAtLeast(1)
        }

        val assigned = arrayOfNulls<String>(n)
        val bgAssigned = arrayOfNulls<String>(n)

        for (i in 0 until n) {
            val line = lines[i]
            val bg = line.background ?: continue
            if (bg.text.isNotBlank()) {
                findMatch(bg.text, lookup)?.let { rawBgTrans ->
                    bgAssigned[i] = if (bg.text.trim().startsWith("(") && !rawBgTrans.startsWith("(")) {
                        "($rawBgTrans)"
                    } else {
                        rawBgTrans
                    }
                }
            }
        }

        // ---- PASS 1: Direct 1-to-1 line match ----
        for (i in 0 until n) {
            if (rawTexts[i].isEmpty()) continue
            var match = findMatch(rawTexts[i], lookup)
            if (match == null && fullTexts[i] != rawTexts[i]) {
                val fullHit = findMatch(fullTexts[i], lookup)
                if (fullHit != null) {
                    val splitHit = splitParenthetical(fullHit)
                    if (splitHit != null && bgAssigned[i] == null) {
                        match = splitHit.first
                        bgAssigned[i] = "(${splitHit.second})"
                    } else {
                        match = fullHit
                    }
                }
            }
            if (match != null) {
                assigned[i] = match
                continue
            }

            val words = lineCanonWords[i]
            if (words.size >= 4) {
                for (split in 2..(words.size - 2)) {
                    val leftKey = words.subList(0, split).joinToString(" ")
                    val rightKey = words.subList(split, words.size).joinToString(" ")
                    val leftTrans = lookup[leftKey]
                    val rightTrans = lookup[rightKey]
                    if (leftTrans != null && rightTrans != null) {
                        assigned[i] = "$leftTrans $rightTrans"
                        break
                    }
                }
            }
        }

        // ---- PASS 2: Multi-line combination (2..5 consecutive unassigned karaoke lines) ----
        var idx = 0
        while (idx < n) {
            if (assigned[idx] != null || rawTexts[idx].isEmpty()) {
                idx++
                continue
            }
            var matchedSpan = 0
            var matchedTrans: String? = null
            val maxSpan = minOf(5, n - idx)
            for (span in maxSpan downTo 2) {
                var validSpan = true
                val combined = StringBuilder()
                for (k in 0 until span) {
                    if (assigned[idx + k] != null || rawTexts[idx + k].isEmpty()) {
                        validSpan = false
                        break
                    }
                    if (k > 0) combined.append(' ')
                    combined.append(rawTexts[idx + k])
                }
                if (!validSpan) continue
                val combinedStr = combined.toString()
                val combMatch = findMatch(combinedStr, lookup)
                    ?: findMatch(deduplicateTrailingWords(combinedStr), lookup)
                if (combMatch != null) {
                    matchedSpan = span
                    matchedTrans = combMatch
                    break
                }
            }
            if (matchedSpan >= 2 && matchedTrans != null) {
                val weights = (0 until matchedSpan).map { k -> lineWordCounts[idx + k] }
                val parts = splitTranslation(matchedTrans, weights)
                for (k in 0 until matchedSpan) {
                    val part = parts.getOrNull(k).orEmpty()
                    if (part.isNotEmpty()) assigned[idx + k] = part
                }
                idx += matchedSpan
                continue
            }

            if (idx > 0 && rawTexts[idx - 1].isNotEmpty() && assigned[idx - 1] != null) {
                val combinedWithPrev = "${rawTexts[idx - 1]} ${rawTexts[idx]}"
                val prevPlusCurrMatch = findMatch(combinedWithPrev, lookup)
                    ?: findMatch(deduplicateTrailingWords(combinedWithPrev), lookup)
                if (prevPlusCurrMatch != null) {
                    val prevKey = canonicalKey(rawTexts[idx - 1])
                    val currKey = canonicalKey(rawTexts[idx])
                    if (currKey.isNotEmpty() && prevKey.endsWith(currKey)) {
                        val tokens = prevPlusCurrMatch.trim().split(WHITESPACE).filter { it.isNotEmpty() }
                        assigned[idx] = if (tokens.size >= 2) {
                            tokens.takeLast(minOf(2, tokens.size)).joinToString(" ")
                        } else {
                            prevPlusCurrMatch
                        }
                        idx++
                        continue
                    }
                    val weights = listOf(lineWordCounts[idx - 1], lineWordCounts[idx])
                    val parts = splitTranslation(prevPlusCurrMatch, weights)
                    if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
                        assigned[idx - 1] = parts[0]
                        assigned[idx] = parts[1]
                        idx++
                        continue
                    }
                }
            }
            idx++
        }

        // ---- PASS 3: Word-stream alignment for cross-line enjambment ----
        var hasUnassigned = false
        for (i in 0 until n) {
            if (rawTexts[i].isNotEmpty() && assigned[i] == null) {
                hasUnassigned = true
                break
            }
        }

        if (hasUnassigned) {
            val streamWords = ArrayList<String>()
            val streamLines = ArrayList<Int>()
            for (i in 0 until n) {
                for (w in lineCanonWords[i]) {
                    streamWords.add(w)
                    streamLines.add(i)
                }
            }
            val totalW = streamWords.size
            if (totalW > 0) {
                data class SnippetEntry(val words: List<String>, val trans: String)
                val snippets = lookup.entries.mapNotNull { (k, v) ->
                    if (!k.contains(' ')) return@mapNotNull null
                    val sw = k.split(' ').filter { it.isNotEmpty() }
                    if (sw.size >= 2) SnippetEntry(sw, v) else null
                }.sortedByDescending { it.words.size }

                for (snip in snippets) {
                    val sw = snip.words
                    val sTrans = snip.trans
                    val m = sw.size
                    if (m > totalW) continue

                    var pos = 0
                    while (pos + m <= totalW) {
                        var matched = 0
                        for (j in 0 until m) {
                            if (streamWords[pos + j] == sw[j]) matched++
                        }
                        val isMatch = (matched == m) ||
                            (m >= 5 && matched + 1 >= m && streamWords[pos] == sw[0] && streamWords[pos + m - 1] == sw[m - 1])
                        if (!isMatch) {
                            pos++
                            continue
                        }

                        var startPos = pos
                        var endPos = pos + m - 1
                        val firstLine = streamLines[startPos]
                        val lastLine = streamLines[endPos]

                        if (lastLine > firstLine && assigned[lastLine] != null) {
                            var onLast = 0
                            for (j in startPos..endPos) {
                                if (streamLines[j] == lastLine) onLast++
                            }
                            if (onLast == 1 && endPos > startPos) endPos--
                        }
                        if (streamLines[endPos] > firstLine && assigned[firstLine] != null) {
                            var onFirst = 0
                            for (j in startPos..endPos) {
                                if (streamLines[j] == firstLine) onFirst++
                            }
                            if (onFirst == 1 && startPos < endPos) startPos++
                        }

                        val touchedLines = ArrayList<Int>()
                        val touchedCounts = ArrayList<Int>()
                        for (j in startPos..endPos) {
                            val li = streamLines[j]
                            if (touchedLines.isEmpty() || touchedLines.last() != li) {
                                touchedLines.add(li)
                                touchedCounts.add(1)
                            } else {
                                touchedCounts[touchedCounts.lastIndex] = touchedCounts.last() + 1
                            }
                        }

                        val allFree = touchedLines.all { li -> assigned[li] == null && rawTexts[li].isNotEmpty() }
                        if (allFree && touchedLines.isNotEmpty()) {
                            val parts = splitTranslation(sTrans, touchedCounts)
                            for (t in touchedLines.indices) {
                                val part = parts.getOrNull(t).orEmpty()
                                if (part.isNotEmpty()) assigned[touchedLines[t]] = part
                            }
                            pos = endPos + 1
                            continue
                        }
                        pos++
                    }
                }
            }
        }

        // ---- PASS 4: Fuzzy & partial-slice matching ----
        var fIdx = 0
        while (fIdx + 1 < n) {
            if (assigned[fIdx] != null || rawTexts[fIdx].isEmpty()) {
                fIdx++
                continue
            }
            val maxSpan = minOf(3, n - fIdx)
            var matchedSpan = 0
            var bestTrans: String? = null
            var bestScore = 0.0

            for (span in maxSpan downTo 2) {
                var ok = true
                val spanWords = ArrayList<String>()
                for (k in 0 until span) {
                    if (assigned[fIdx + k] != null || rawTexts[fIdx + k].isEmpty()) {
                        ok = false
                        break
                    }
                    spanWords.addAll(lineCanonWords[fIdx + k])
                }
                if (!ok || spanWords.size < 4) continue
                val spanSet = spanWords.toSet()

                for ((candKey, candVal) in lookup) {
                    val cw = candKey.split(' ').filter { it.isNotEmpty() }
                    if (cw.size < 4) continue
                    val candSet = cw.toSet()
                    val common = spanSet.count { it in candSet }
                    val denom = maxOf(spanSet.size, candSet.size).toDouble()
                    val score = common.toDouble() / denom
                    if (score >= 0.68 && score > bestScore) {
                        bestScore = score
                        bestTrans = candVal
                        matchedSpan = span
                    }
                }
                if (matchedSpan >= 2) break
            }

            if (matchedSpan >= 2 && bestTrans != null) {
                val weights = (0 until matchedSpan).map { k -> lineWordCounts[fIdx + k] }
                val parts = splitTranslation(bestTrans, weights)
                for (k in 0 until matchedSpan) {
                    val part = parts.getOrNull(k).orEmpty()
                    if (part.isNotEmpty()) assigned[fIdx + k] = part
                }
                fIdx += matchedSpan
            } else {
                fIdx++
            }
        }

        for (i in 0 until n) {
            if (assigned[i] != null || rawTexts[i].isEmpty()) continue
            val lKey = canonicalKey(rawTexts[i]).ifEmpty { lineKey(rawTexts[i]) }
            if (lKey.length < 4) continue

            var bestCandKey: String? = null
            var bestRatio = 0.0
            for (candKey in lookup.keys) {
                if (candKey.length < 4) continue
                if (candKey.contains(lKey) || lKey.contains(candKey)) {
                    val shorter = minOf(lKey.length, candKey.length).toDouble()
                    val longer = maxOf(lKey.length, candKey.length).toDouble()
                    val ratio = shorter / longer
                    if (ratio >= 0.40 && ratio > bestRatio) {
                        bestRatio = ratio
                        bestCandKey = candKey
                    }
                }
            }

            if (bestCandKey != null) {
                val fullTrans = lookup[bestCandKey].orEmpty()
                if (bestCandKey.length > lKey.length && bestRatio < 0.78) {
                    val rStart = bestCandKey.indexOf(lKey)
                    if (rStart >= 0) {
                        val prefixLen = rStart
                        val matchLen = lKey.length
                        val suffixLen = bestCandKey.length - (rStart + matchLen)
                        val w1 = (prefixLen / 4).coerceAtLeast(1)
                        val w2 = (matchLen / 4).coerceAtLeast(1)
                        val w3 = (suffixLen / 4).coerceAtLeast(1)
                        when {
                            prefixLen <= 2 && suffixLen > 2 -> {
                                val parts = splitTranslation(fullTrans, listOf(w2, w3))
                                assigned[i] = parts.firstOrNull().orEmpty().ifEmpty { fullTrans }
                            }
                            suffixLen <= 2 && prefixLen > 2 -> {
                                val parts = splitTranslation(fullTrans, listOf(w1, w2))
                                assigned[i] = parts.lastOrNull().orEmpty().ifEmpty { fullTrans }
                            }
                            prefixLen > 2 && suffixLen > 2 -> {
                                val parts = splitTranslation(fullTrans, listOf(w1, w2, w3))
                                assigned[i] = parts.getOrNull(1).orEmpty().ifEmpty { fullTrans }
                            }
                            else -> assigned[i] = fullTrans
                        }
                    } else {
                        assigned[i] = fullTrans
                    }
                } else {
                    assigned[i] = fullTrans
                }
                continue
            }

            val lWords = lineCanonWords[i]
            if (lWords.size >= 3) {
                val lSet = lWords.toSet()
                var bestFuzzy: String? = null
                var bestFuzzyScore = 0.0
                for ((candKey, candVal) in lookup) {
                    val cw = candKey.split(' ').filter { it.isNotEmpty() }
                    if (cw.size < 2) continue
                    val cSet = cw.toSet()
                    val common = lSet.count { it in cSet }
                    if (common < 2) continue
                    val score = common.toDouble() / maxOf(lSet.size, cSet.size).toDouble()
                    if (score >= 0.55 && score > bestFuzzyScore) {
                        bestFuzzyScore = score
                        bestFuzzy = candVal
                    }
                }
                if (bestFuzzy != null) {
                    assigned[i] = bestFuzzy
                }
            }
        }

        var timedTranslations: List<Pair<Long, String>>? = null
        suspend fun ensureTimedTranslations(): List<Pair<Long, String>> {
            timedTranslations?.let { return it }
            val built = subtitleLinesProvider().mapNotNull { sub ->
                val subText = sub.text.trim()
                if (subText.isEmpty()) return@mapNotNull null
                val trans = findMatch(subText, lookup) ?: return@mapNotNull null
                secondsToMs(sub.time.total) to trans
            }
            timedTranslations = built
            return built
        }

        for (i in 0 until n) {
            if (assigned[i] != null || rawTexts[i].isEmpty() || lines[i].timeMs <= 0L) continue
            val timed = ensureTimedTranslations()
            if (timed.isNotEmpty()) {
                val closest = timed.minByOrNull { abs(it.first - lines[i].timeMs) }
                if (closest != null && abs(closest.first - lines[i].timeMs) <= 1_800L) {
                    assigned[i] = closest.second
                }
            }
        }

        var matchedCount = 0
        val mapped = lines.mapIndexed { i, line ->
            if (line.isGap || (line.text.isBlank() && line.background == null)) return@mapIndexed line
            val leadTrans = assigned[i]?.takeIf { it.isNotBlank() }
            val bgTrans = bgAssigned[i]?.takeIf { it.isNotBlank() }
            if (leadTrans != null || bgTrans != null) matchedCount++

            val finalLead = leadTrans ?: line.text
            val bg = line.background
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

    private val DEDUPLICATE_TRAILING_PHRASE = Regex("""\b(\w+(?:\s+\w+){0,2})(?:\s+\1)+\s*$""", RegexOption.IGNORE_CASE)

    private fun deduplicateTrailingWords(text: String): String =
        DEDUPLICATE_TRAILING_PHRASE.replace(text, "$1")

    private fun splitParenthetical(text: String): Pair<String, String>? {
        val match = TRAILING_PARENS.matchEntire(text.trim()) ?: return null
        val lead = match.groupValues[1].trim()
        val back = match.groupValues[2].trim()
        return if (lead.isNotEmpty() && back.isNotEmpty()) lead to back else null
    }

    private fun comparableText(text: String): String =
        text.trim().lowercase().replace(WHITESPACE, " ")

    private fun canonicalLanguage(tag: String): String = when (
        val language = languageOf(tag.replace('_', '-')).lowercase()
    ) {
        "iw" -> "he"
        "in" -> "id"
        "ji" -> "yi"
        else -> language
    }

    // ---- Mobile iOS API Client (`apic-appmobile.musixmatch.com/ws/1.1`) ----

    private suspend fun mobileCall(
        method: String,
        params: Map<String, String>,
        allowRefresh: Boolean = true,
    ): JsonObject? {
        val token = getMobileToken(forceRefresh = false) ?: return null
        val response = executeMobileGet(method, params, token)
        if (response != null) {
            val header = (response["message"] as? JsonObject)?.get("header") as? JsonObject
            val status = header?.int("status_code") ?: 0
            if (status == 200) {
                return (response["message"] as? JsonObject)?.get("body") as? JsonObject
            }
            if ((status == 401 || status == 402) && allowRefresh) {
                val freshToken = getMobileToken(forceRefresh = true) ?: return null
                val retry = executeMobileGet(method, params, freshToken)
                val retryHeader = (retry?.get("message") as? JsonObject)?.get("header") as? JsonObject
                if (retryHeader?.int("status_code") == 200) {
                    return (retry["message"] as? JsonObject)?.get("body") as? JsonObject
                }
            }
        }
        return null
    }

    private suspend fun getMobileToken(forceRefresh: Boolean): String? {
        val now = currentTimeMillis()
        if (!forceRefresh) {
            val existing = mobileToken.load()
            if (!existing.isNullOrBlank() && now < mobileTokenExpiresAtMs) return existing
        }
        return tokenMutex.withLock {
            val current = mobileToken.load()
            val checkNow = currentTimeMillis()
            if (!forceRefresh && !current.isNullOrBlank() && checkNow < mobileTokenExpiresAtMs) {
                return@withLock current
            }
            if (forceRefresh) {
                mobileToken.store(null)
                mobileTokenExpiresAtMs = 0L
            }
            fetchMobileToken()?.also { fetched ->
                mobileToken.store(fetched)
                mobileTokenExpiresAtMs = currentTimeMillis() + TOKEN_LIFETIME_MS
            }
        }
    }

    private fun fetchMobileToken(): String? = runCatching {
        val url = URLBuilder("$MOBILE_API/token.get")
            .apply {
                param("app_id", MOBILE_APP_ID)
                param("user_language", "en")
                param("format", "json")
                param("guid", Uuid.random().toString())
            }
            .buildString()
        val resp = NetHttp.execute(
            HttpRequest(
                url = url,
                headers = mapOf(
                    "Accept" to "application/json",
                    "x-mxm-app-version" to MOBILE_APP_VERSION,
                    "X-User-Agent" to MOBILE_USER_AGENT,
                    "User-Agent" to MOBILE_USER_AGENT,
                ),
                callTimeoutMs = 15_000L,
                connectTimeoutMs = 6_000L,
                bypassProxy = true,
            ),
        )
        val body = if (resp.isSuccessful) resp.text() else return null
        val root = lyricsJson.parseToJsonElement(body) as? JsonObject ?: return null
        val msg = root["message"] as? JsonObject ?: return null
        val status = (msg["header"] as? JsonObject)?.int("status_code") ?: 0
        if (status != 200) return null
        val token = (msg["body"] as? JsonObject)?.string("user_token").orEmpty()
        token.takeIf { it.isNotBlank() && !it.contains("UpgradeOnly") && !it.all { ch -> ch == '0' } }
    }.getOrNull()

    private fun executeMobileGet(
        method: String,
        params: Map<String, String>,
        token: String,
    ): JsonObject? = runCatching {
        val url = URLBuilder("$MOBILE_API/$method")
            .apply {
                param("app_id", MOBILE_APP_ID)
                param("format", "json")
                param("usertoken", token)
                for ((k, v) in params) param(k, v)
            }
            .buildString()
        val resp = NetHttp.execute(
            HttpRequest(
                url = url,
                headers = mapOf(
                    "Accept" to "application/json",
                    "x-mxm-app-version" to MOBILE_APP_VERSION,
                    "X-User-Agent" to MOBILE_USER_AGENT,
                    "User-Agent" to MOBILE_USER_AGENT,
                ),
                callTimeoutMs = 15_000L,
                connectTimeoutMs = 6_000L,
                bypassProxy = true,
            ),
        )
        val raw = if (resp.isSuccessful) resp.text() else return null
        lyricsJson.parseToJsonElement(raw) as? JsonObject
    }.getOrNull()

    // ---- Secondary Track Search & RichSync Parsing ----

    private suspend fun bestTrack(title: String, artist: String, seconds: Int): Track? =
        candidateTracks(title, artist, seconds).firstOrNull()

    private suspend fun candidateTracks(title: String, artist: String, seconds: Int): List<Track> {
        val key = "${title.trim().lowercase()}|${artist.trim().lowercase()}"
        lruGet(recentTracks, key)?.takeIf { it.isNotEmpty() }?.let { return it }

        val queries = searchQueriesFor(title, artist)
        val found = mutableListOf<Track>()
        for ((qTitle, qArtist) in queries) {
            val searched = searchTrack(qTitle, qArtist).orEmpty()
            val matched = if (searched.isEmpty()) listOfNotNull(matcherTrack(qTitle, qArtist)) else emptyList()
            val batch = (searched + matched)
                .distinctBy { it.trackId }
                .sortedByDescending { score(it, title, artist, seconds) }
            found += batch
            val top = batch.firstOrNull()
            if (top != null && score(top, title, artist, seconds) >= 110.0) break
        }
        val combined = found
            .distinctBy { it.trackId }
            .sortedByDescending { score(it, title, artist, seconds) }
        if (combined.isNotEmpty()) {
            lruPut(recentTracks, key, combined)
        }
        return combined
    }

    private suspend fun fetchPagedTranslationsByCommontrack(
        commontrackId: Long,
        languageTag: String,
    ): List<CrowdTranslation> {
        val codes = codesFor(languageTag)
        for (code in codes) {
            val cacheKey = "$commontrackId|$code"
            lruGet(translationsByCommontrackAndLang, cacheKey)?.let { return it }

            val collected = ArrayList<CrowdTranslation>()
            val seenKeys = HashSet<String>()
            var mobileAnswered = false
            for (page in 1..15) {
                val pageItems = fetchMobileTranslationPage(commontrackId, code, page)
                if (pageItems == null) break
                mobileAnswered = true
                var addedAny = false
                for (item in pageItems) {
                    if (item.description.isBlank()) continue
                    val dedupKey = "${item.snippet}|${item.matchedLine}|${item.subtitleMatchedLine}|${item.description}"
                    if (seenKeys.add(dedupKey)) {
                        collected.add(item)
                        addedAny = true
                    }
                }
                if (pageItems.size < 90 || !addedAny) break
            }
            if (collected.isNotEmpty()) {
                lruPut(translationsByCommontrackAndLang, cacheKey, collected)
                return collected
            }
            if (!mobileAnswered) {
                val webPaged = fetchPagedCrowdTranslations(trackId = null, commontrackId = commontrackId, selectedLanguage = code)
                if (webPaged.isNotEmpty()) {
                    lruPut(translationsByCommontrackAndLang, cacheKey, webPaged)
                    return webPaged
                }
            }
        }
        return emptyList()
    }

    private suspend fun fetchMobileTranslationPage(
        commontrackId: Long,
        code: String,
        page: Int,
    ): List<CrowdTranslation>? {
        val body = mobileCall(
            "crowd.track.translations.get",
            mapOf(
                "commontrack_id" to commontrackId.toString(),
                "selected_language" to code,
                "comment_format" to "text",
                "part" to "user",
                "translation_fields_set" to "minimal",
                "page" to page.toString(),
                "page_size" to "100",
            ),
        ) ?: return null
        val list = body["translations_list"] as? JsonArray ?: return emptyList()
        return list.mapNotNull { el ->
            val t = (el as? JsonObject)?.get("translation") as? JsonObject ?: return@mapNotNull null
            val desc = t.string("description").trim()
            if (desc.isEmpty()) return@mapNotNull null
            CrowdTranslation(
                description = desc,
                matchedLine = t.string("matched_line"),
                subtitleMatchedLine = t.string("subtitle_matched_line"),
                snippet = t.string("snippet"),
                language = t.string("language"),
                languageFrom = t.string("language_from"),
                selectedLanguage = t.string("selected_language"),
            )
        }
    }

    private suspend fun fetchPagedCrowdTranslations(
        trackId: Long?,
        commontrackId: Long?,
        selectedLanguage: String,
    ): List<CrowdTranslation> {
        val collected = ArrayList<CrowdTranslation>()
        val seenKeys = HashSet<String>()
        for (page in 1..15) {
            val pageItems = fetchCrowdTranslations(trackId, commontrackId, selectedLanguage, page)
            if (pageItems.isEmpty()) break
            var addedAny = false
            for (item in pageItems) {
                if (item.description.isBlank()) continue
                val dedupKey = "${item.snippet}|${item.matchedLine}|${item.subtitleMatchedLine}|${item.description}"
                if (seenKeys.add(dedupKey)) {
                    collected.add(item)
                    addedAny = true
                }
            }
            if (pageItems.size < 20 || !addedAny) break
        }
        return collected
    }

    private suspend fun fetchCrowdTranslations(
        trackId: Long?,
        commontrackId: Long?,
        selectedLanguage: String,
        page: Int = 1,
    ): List<CrowdTranslation> {
        val response = signedGet { token ->
            URLBuilder("$WEB_BASE/crowd.track.translations.get")
                .apply {
                    param("app_id", WEB_APP_ID)
                    param("format", "json")
                    param("comment_format", "text")
                    param("part", "user")
                    param("translation_fields_set", "minimal")
                    param("page", page.toString())
                    param("page_size", "100")
                    param("selected_language", selectedLanguage)
                    if (trackId != null) param("track_id", trackId.toString())
                    if (commontrackId != null) param("commontrack_id", commontrackId.toString())
                    param("usertoken", token)
                }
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
            URLBuilder("$WEB_BASE/matcher.track.get")
                .apply {
                    param("app_id", WEB_APP_ID)
                    param("format", "json")
                    param("q_track", title)
                    param("q_artist", artist)
                    param("usertoken", token)
                }
                .build()
        } ?: return null
        return runCatching {
            lyricsJson.decodeFromString<Envelope<TrackWrapper>>(response)
        }.getOrNull()?.message?.body?.track
    }

    private suspend fun trackByIsrc(isrc: String): Track? {
        if (isrc.isBlank()) return null
        val mobileBody = mobileCall("track.get", mapOf("track_isrc" to isrc.trim()))
        return (mobileBody?.get("track") as? JsonObject)?.toTrack()
    }

    private suspend fun searchTrackByLyrics(
        lyricLine: String,
        title: String,
        artist: String,
        seconds: Int,
    ): List<Track> {
        val params = LinkedHashMap<String, String>().apply {
            put("q_lyrics", lyricLine)
            if (title.isNotBlank()) put("q_track", title)
            if (artist.isNotBlank()) put("q_artist", artist)
            put("f_has_lyrics", "1")
            put("s_track_rating", "desc")
            put("quorum_factor", "1")
            put("page_size", "5")
            put("page", "1")
        }
        val mobileTracks = (mobileCall("track.search", params)?.get("track_list") as? JsonArray)
            ?.mapNotNull { ((it as? JsonObject)?.get("track") as? JsonObject)?.toTrack() }
            .orEmpty()

        val webTracks = signedGet { token ->
            URLBuilder("$WEB_BASE/track.search")
                .apply {
                    param("app_id", WEB_APP_ID)
                    param("format", "json")
                    param("q_lyrics", lyricLine)
                    if (title.isNotBlank()) param("q_track", title)
                    if (artist.isNotBlank()) param("q_artist", artist)
                    param("f_has_lyrics", "1")
                    param("s_track_rating", "desc")
                    param("quorum_factor", "1")
                    param("page_size", "5")
                    param("page", "1")
                    param("usertoken", token)
                }
                .build()
        }?.let { response ->
            runCatching {
                lyricsJson.decodeFromString<Envelope<TrackSearchBody>>(response)
            }.getOrNull()?.message?.body?.trackList?.map { it.track }
        }.orEmpty()

        return (mobileTracks + webTracks)
            .distinctBy { it.trackId }
            .sortedByDescending { score(it, title, artist, seconds) }
    }

    private fun score(track: Track, title: String, artist: String, seconds: Int): Double {
        var score = 0.0
        val trackTitleVariants = track.trackName.titleCandidatesForLyricsSearch()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(track.trackName.trim().lowercase()) }
        val targetTitleVariants = title.titleCandidatesForLyricsSearch()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(title.trim().lowercase()) }

        score += when {
            trackTitleVariants.any { t -> targetTitleVariants.any { w -> t == w } } -> 80.0
            trackTitleVariants.any { t -> targetTitleVariants.any { w -> t.contains(w) || w.contains(t) } } -> 40.0
            else -> 0.0
        }

        val trackArtistVariants = track.artistName.artistCandidatesForLyricsSearch()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(track.artistName.trim().lowercase()) }
        val targetArtistVariants = artist.artistCandidatesForLyricsSearch()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(artist.trim().lowercase()) }

        if (trackArtistVariants.any { ta -> targetArtistVariants.any { wa -> ta == wa || ta.contains(wa) || wa.contains(ta) } }) {
            score += 40.0
        }
        if (seconds > 0) {
            track.trackLength?.let { length ->
                val diff = abs(length - seconds)
                score += when {
                    diff <= 2 -> 30.0
                    diff <= 5 -> 15.0
                    diff <= 10 -> 5.0
                    else -> -20.0
                }
            }
        }
        if (track.hasTranslations == 1) {
            score += 25.0
        } else if (track.hasTranslations == 0) {
            score -= 30.0
        }
        track.numFavourite?.takeIf { it > 0 }?.let { fav ->
            score += ln(fav.toDouble() + 1.0).coerceAtMost(18.0)
        }
        return score
    }

    private suspend fun searchTrack(title: String, artist: String): List<Track>? {
        val mobileBody = mobileCall(
            "track.search",
            mapOf(
                "q_track" to title,
                "q_artist" to artist,
                "f_has_lyrics" to "1",
                "s_track_rating" to "desc",
                "quorum_factor" to "1",
                "page_size" to "10",
                "page" to "1",
            ),
        )
        val mobileTracks = (mobileBody?.get("track_list") as? JsonArray)
            ?.mapNotNull { ((it as? JsonObject)?.get("track") as? JsonObject)?.toTrack() }
        if (!mobileTracks.isNullOrEmpty()) return mobileTracks

        val response = signedGet { token ->
            URLBuilder("$WEB_BASE/track.search")
                .apply {
                    param("app_id", WEB_APP_ID)
                    param("format", "json")
                    param("q_track", title)
                    param("q_artist", artist)
                    param("f_has_lyrics", "1")
                    param("s_track_rating", "desc")
                    param("quorum_factor", "1")
                    param("page_size", "10")
                    param("page", "1")
                    param("usertoken", token)
                }
                .build()
        } ?: return null
        val body = runCatching {
            lyricsJson.decodeFromString<Envelope<TrackSearchBody>>(response)
        }.getOrNull() ?: return null
        return body.message.body?.trackList?.map { it.track }
    }

    private suspend fun fetchSubtitle(trackId: Long): String? {
        val mobileBody = mobileCall(
            "track.subtitle.get",
            mapOf("track_id" to trackId.toString(), "subtitle_format" to "mxm"),
        )
        val mobileSub = (mobileBody?.get("subtitle") as? JsonObject)?.string("subtitle_body")
        if (!mobileSub.isNullOrBlank()) return mobileSub

        val response = signedGet { token ->
            URLBuilder("$WEB_BASE/track.subtitle.get")
                .apply {
                    param("app_id", WEB_APP_ID)
                    param("format", "json")
                    param("track_id", trackId.toString())
                    param("subtitle_format", "mxm")
                    param("usertoken", token)
                }
                .build()
        } ?: return null
        return runCatching {
            lyricsJson.decodeFromString<Envelope<SubtitleBody>>(response)
        }.getOrNull()?.message?.body?.subtitle?.subtitleBody
    }

    private suspend fun fetchRichSync(trackId: Long): String? {
        val mobileBody = mobileCall("track.richsync.get", mapOf("track_id" to trackId.toString()))
        val mobileRich = (mobileBody?.get("richsync") as? JsonObject)?.string("richsync_body")
        if (!mobileRich.isNullOrBlank()) return mobileRich

        val response = signedGet { token ->
            URLBuilder("$WEB_BASE/track.richsync.get")
                .apply {
                    param("app_id", WEB_APP_ID)
                    param("format", "json")
                    param("track_id", trackId.toString())
                    param("usertoken", token)
                }
                .build()
        } ?: return null
        return runCatching {
            lyricsJson.decodeFromString<Envelope<RichSyncBody>>(response)
        }.getOrNull()?.message?.body?.richsync?.richsyncBody
    }

    private suspend fun fetchPlainLyrics(trackId: Long, commontrackId: Long?): String? {
        val params = if (commontrackId != null && commontrackId > 0L) {
            mapOf("commontrack_id" to commontrackId.toString())
        } else {
            mapOf("track_id" to trackId.toString())
        }
        val mobileBody = mobileCall("track.lyrics.get", params)
        val mobilePlain = (mobileBody?.get("lyrics") as? JsonObject)?.string("lyrics_body")
        if (!mobilePlain.isNullOrBlank()) return mobilePlain

        val response = signedGet { token ->
            URLBuilder("$WEB_BASE/track.lyrics.get")
                .apply {
                    param("app_id", WEB_APP_ID)
                    param("format", "json")
                    if (commontrackId != null && commontrackId > 0L) {
                        param("commontrack_id", commontrackId.toString())
                    } else {
                        param("track_id", trackId.toString())
                    }
                    param("usertoken", token)
                }
                .build()
        } ?: return null
        return runCatching {
            lyricsJson.decodeFromString<Envelope<LyricsBody>>(response)
        }.getOrNull()?.message?.body?.lyrics?.lyricsBody
    }

    private fun parsePlainLyrics(raw: String): List<LyricLine> =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("*******") && !it.startsWith("(1409") && !it.startsWith("...") }
            .map { LyricLine(timeMs = 0L, text = it) }
            .toList()

    fun parseRichSyncBody(body: String): List<LyricLine> {
        val entries = runCatching {
            lyricsJson.decodeFromString<List<RichSyncEntry>>(body)
        }.getOrNull() ?: return emptyList()

        return entries.mapNotNull { entry ->
            val lineStart = secondsToMs(entry.startSeconds)
            val lineEnd = maxOf(lineStart, secondsToMs(entry.endSeconds))
            var previousStart = lineStart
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
                    "[${minutes.pad(2)}:${seconds.pad(2)}.${millis.pad(3)}]${line.text}",
                )
            }
        }.trim()
    }

    private fun Long.pad(width: Int) = toString().padStart(width, '0')

    private fun secondsToMs(seconds: Double): Long = (seconds * 1_000.0).toLong()

    // ---- Secondary Web Signed Client Fallback ----

    private suspend fun signedGet(buildUrl: (token: String) -> Url): String? {
        val secret = getSecret(forceScrape = false)
        val token = getWebToken(secret) ?: run {
            cachedWebToken.store(null)
            cachedSecret.store(null)
            val scrapedSecret = getSecret(forceScrape = true)
            getWebToken(scrapedSecret)
        } ?: return null
        val activeSecret = cachedSecret.load() ?: secret
        val first = apiGet(sign(buildUrl(token).toString(), activeSecret))
        if (first != null && !looksUnauthorized(first)) return first

        cachedWebToken.store(null)
        cachedSecret.store(null)
        val freshSecret = getSecret(forceScrape = true)
        val freshToken = getWebToken(freshSecret) ?: return null
        return apiGet(sign(buildUrl(freshToken).toString(), freshSecret))
    }

    private fun looksUnauthorized(body: String): Boolean =
        runCatching { lyricsJson.decodeFromString<Envelope<kotlinx.serialization.json.JsonElement>>(body) }
            .getOrNull()?.message?.header?.statusCode?.let { it == 401 || it == 402 || it == 403 } ?: false

    private suspend fun getWebToken(secret: String): String? = cachedWebToken.load() ?: webTokenMutex.withLock {
        cachedWebToken.load() ?: fetchWebToken(secret)?.also(cachedWebToken::store)
    }

    private fun fetchWebToken(secret: String): String? {
        val url = URLBuilder("$WEB_BASE/token.get")
            .apply {
                param("app_id", WEB_APP_ID)
                param("guid", processGuid)
                param("format", "json")
            }
            .buildString()
        val body = apiGet(sign(url, secret)) ?: return null
        val parsed = runCatching {
            lyricsJson.decodeFromString<Envelope<TokenBody>>(body)
        }.getOrNull() ?: return null
        if (parsed.message.header.statusCode != 200) return null
        return parsed.message.body?.userToken?.takeIf { it.isNotBlank() && !it.all { ch -> ch == '0' } }
    }

    private fun getSecret(forceScrape: Boolean = false): String {
        if (!forceScrape) {
            cachedSecret.load()?.let { return it }
            cachedSecret.store(FALLBACK_SIGNING_SECRET)
            return FALLBACK_SIGNING_SECRET
        }
        return runCatching {
            val page = browserGet(SEARCH_PAGE, "text/html,application/xhtml+xml")
                ?: error("search page unavailable")
            val scripts = APP_SCRIPT.findAll(page).map { it.groupValues[1] }.toList()
            var foundSecret: String? = null
            for (script in scripts) {
                val scriptUrl = runCatching { URLBuilder(SEARCH_PAGE).takeFrom(script).buildString() }.getOrNull() ?: continue
                val javascript = browserGet(scriptUrl, "*/*") ?: continue
                val encoded = ENCODED_SECRET.find(javascript)?.groupValues?.get(1) ?: continue
                val decoded = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)
                    .decode(encoded.reversed())
                    .decodeToString()
                    .takeIf { it.isNotBlank() }
                if (decoded != null) {
                    foundSecret = decoded
                    break
                }
            }
            foundSecret ?: error("signing key not found")
        }.getOrElse { FALLBACK_SIGNING_SECRET }.also(cachedSecret::store)
    }

    private fun sign(url: String, secret: String): String {
        val normalized = url.replace("%20", "+").replace(" ", "+")
        val raw = hmacSha256(secret.encodeToByteArray(), "$normalized${utcDate()}".encodeToByteArray())
        val signature = Base64.Default.encode(raw)
        return "$normalized&signature=${signature.encodeURLParameter()}" +
            "&signature_protocol=sha256"
    }

    private fun utcDate(): String {
        val z = currentTimeMillis().floorDiv(86_400_000L) + 719_468
        val era = z.floorDiv(146_097L)
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = doy - (153 * mp + 2) / 5 + 1
        val month = if (mp < 10) mp + 3 else mp - 9
        val year = yoe + era * 400 + if (month <= 2) 1 else 0
        return "$year${month.pad(2)}${day.pad(2)}"
    }

    private fun apiGet(url: String): String? = request(url, "application/json, text/plain, */*")

    private fun browserGet(url: String, accept: String): String? =
        request(url, accept, cookie = "mxm_bab=AB")

    private fun request(url: String, accept: String, cookie: String? = null): String? = runCatching {
        val headers = mutableMapOf(
            "User-Agent" to BROWSER_AGENT,
            "Accept" to accept,
            "Accept-Language" to "en-US,en;q=0.9",
        )
        if (cookie != null) headers["Cookie"] = cookie
        val response = NetHttp.execute(
            HttpRequest(
                url = url,
                headers = headers,
                callTimeoutMs = 15_000L,
                connectTimeoutMs = 6_000L,
                bypassProxy = true,
            ),
        )
        if (response.isSuccessful) response.text() else null
    }.getOrNull()

    private fun JsonObject.string(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.toTrack(): Track? {
        val id = long("track_id") ?: return null
        return Track(
            trackId = id,
            commontrackId = long("commontrack_id"),
            trackName = string("track_name"),
            artistName = string("artist_name"),
            trackLength = int("track_length"),
            hasSubtitles = int("has_subtitles"),
            hasRichSync = int("has_richsync"),
            hasTranslations = int("has_translations"),
            numFavourite = int("num_favourite"),
            trackRating = int("track_rating"),
        )
    }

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
        @SerialName("has_translations") val hasTranslations: Int? = null,
        @SerialName("num_favourite") val numFavourite: Int? = null,
        @SerialName("track_rating") val trackRating: Int? = null,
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
        @SerialName("language_from") val languageFrom: String = "",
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
    private data class LyricsBody(val lyrics: PlainLyrics? = null)

    @Serializable
    private data class PlainLyrics(@SerialName("lyrics_body") val lyricsBody: String? = null)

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
        """src=["']([^"']*/_next/static/chunks/[^"']+\.js)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val ENCODED_SECRET = Regex("""from\(\s*["']([^"']+)["']\s*\.split""")
    private val TRAILING_PARENS = Regex("""^(.*?)\s*\(([^()]+)\)\s*$""")
    private val LEAD_ARTIST_SPLITTER = Regex("""\s*(?:,|&|;|/|\s+and\s+|\s+x\s+|\s+with\s+|\s+feat\.?\s+|\s+ft\.?\s+)\s*""", RegexOption.IGNORE_CASE)
    private val COMBINING_MARKS = Regex("""\p{Mn}+""")
    private val WHITESPACE = Regex("""\s+""")
}
