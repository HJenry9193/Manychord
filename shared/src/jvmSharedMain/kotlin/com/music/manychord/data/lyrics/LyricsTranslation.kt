package com.music.manychord.data.lyrics

import com.music.manychord.data.Http
import com.music.manychord.data.innertube.Innertube
import com.music.manychord.data.innertube.englishTrackMetadata
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * Lightweight, on-demand lyric translation.
 *
 * Translation models are deliberately not installed on the device. A model for
 * every app language would cost tens of megabytes each; translated lyric text
 * is normally only a few kilobytes. Requests are batched and the compact result
 * is kept in a bounded cache under [Context.getCacheDir], so Android may reclaim
 * it and the feature can never grow without limit.
 */
object LyricsTranslation {
    sealed interface Result {
        data class Translated(
            val lines: List<LyricLine>,
            val sourceLanguage: String,
            val fromCache: Boolean,
        ) : Result

        data class SameLanguage(val language: String) : Result
        data object Unavailable : Result
    }

    sealed interface RomanizationResult {
        data class Romanized(
            val lines: List<LyricLine>,
            val sourceLanguage: String,
            val fromCache: Boolean,
        ) : RomanizationResult

        data object AlreadyRomanized : RomanizationResult
        data object Unavailable : RomanizationResult
    }

    private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"
    // Version 8 invalidates answers cached before WireGuard proxy bypass and regex multi-line alignment.
    private const val CACHE_VERSION = 8
    private const val CACHE_DIRECTORY = "lyrics_translation_v8"
    private const val MAX_CACHE_BYTES = 2L * 1024L * 1024L
    private const val MAX_BATCH_CHARS = 3_500
    private const val MAX_PARALLEL_REQUESTS = 2
    // Input Tools changes ASCII digits to the destination script, so match the
    // private-use wrapper rather than assuming the counter remains ASCII.
    // Either private-use character closes it: a Chinese answer (zh-CN, zh-TW)
    // comes back with the closing U+E001 turned into a second U+E000, and a
    // marker that never closed left the whole song as one part, so every
    // translation into Chinese came back Unavailable.
    private val markerRegex = Regex("\\uE000[^\\uE000\\uE001]*[\\uE000\\uE001]")

    /** A batch's answer, cut back into one string per line it was sent. */
    internal fun splitMarked(body: String): List<String> = body.split(markerRegex).map(String::trim)
    private val json = Json { ignoreUnknownKeys = true }
    private val diskMutex = Mutex()
    private val memory = object {
        private val entries = object : LinkedHashMap<String, CachedTranslation>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, CachedTranslation>) = size > 12
        }

        @Synchronized fun get(key: String): CachedTranslation? = entries[key]

        @Synchronized fun put(key: String, value: CachedTranslation) {
            entries[key] = value
        }
    }

    /**
     * Where translated lyrics are kept between runs — the phone's cache
     * directory, the desktop's media cache. Null keeps them in memory only.
     */
    @Volatile
    var cacheDir: File? = null
    private val client by lazy {
        Http.directClient.newBuilder()
            .proxy(java.net.Proxy.NO_PROXY)
            .callTimeout(12, TimeUnit.SECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @Serializable
    private data class CachedTranslation(
        val version: Int = CACHE_VERSION,
        val sourceLanguage: String,
        val targetLanguage: String,
        val texts: List<String>,
    )

    private data class TextSlot(
        val lineIndex: Int,
        val background: Boolean,
        val text: String,
        val sectionHeader: Boolean,
    )

    private data class Batch(
        val slots: List<TextSlot>,
        val payload: String,
    )

    private data class BatchAnswer(
        val translations: List<String>,
        val sourceLanguage: String,
        val sourceWeight: Int,
    )

    suspend fun translate(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
        title: String = "",
        artist: String = "",
        durationMs: Long = 0L,
    ): Result {
        val target = targetLanguageTag.trim()
        if (target.isBlank() || lines.isEmpty()) return Result.Unavailable

        val slots = flatten(lines)
        if (slots.isEmpty()) return Result.Unavailable
        val cacheKey = cacheKey(trackId, target, slots)
        val cached = memory.get(cacheKey) ?: readCache(cacheKey)?.also {
            memory.put(cacheKey, it)
        }
        if (cached != null && cached.version == CACHE_VERSION && cached.texts.size == slots.size) {
            return if (sameLanguage(cached.sourceLanguage, target)) {
                Result.SameLanguage(cached.sourceLanguage)
            } else {
                Result.Translated(
                    lines = rebuild(lines, slots, cached.texts),
                    sourceLanguage = cached.sourceLanguage,
                    fromCache = true,
                )
            }
        }

        val trackMeta = LyricsRepository.trackFor(trackId)
        val englishMeta = if (trackId.isNotBlank() && trackMeta == null) {
            withTimeoutOrNull(1_800L) {
                runCatching { Innertube.englishTrackMetadata(trackId) }.getOrNull()
            }
        } else {
            null
        }
        val baseTitle = combineBilingualMetadata(title, trackMeta?.title)
        val baseArtist = combineBilingualMetadata(artist, trackMeta?.artist)
        val resolvedTitle = combineBilingualMetadata(baseTitle, englishMeta?.title).ifBlank { title }
        val resolvedArtist = combineBilingualMetadata(baseArtist, englishMeta?.artist).ifBlank { artist }
        val resolvedDurationMs = durationMs.takeIf { it > 0L } ?: trackMeta?.durationMs ?: 0L
        val resolvedIsrc = LyricsRepository.isrcFor(trackId)

        // Fast short-circuit: if the target language is Korean (`ko`) and the song's lyrics are already
        // predominantly Hangul (>= 35% of letters are Hangul, e.g. K-pop songs like "옥탑방", "APT."),
        // skip the network round-trip to Musixmatch for Korean-to-Korean translation unless embedded
        // TTML translations exist.
        val ttmlTranslated = TtmlLyrics.translateFromAnnotations(lines, target)
            ?: SpicyLyrics.translateFromAnnotations(lines)
        if (canonicalLanguage(target) == "ko" && ttmlTranslated == null && isPredominantlyHangul(slots)) {
            return Result.SameLanguage("ko")
        }

        // 1. Query Musixmatch crowd-curated human translation (with 4-pass line matching & multi-line splitting).
        val mxm = Musixmatch.translate(
            title = resolvedTitle,
            artist = resolvedArtist,
            durationMs = resolvedDurationMs,
            lines = lines,
            targetLanguageTag = target,
            isrc = resolvedIsrc,
        )

        if (mxm != null) {
            // Merge any lines that Musixmatch left untranslated with embedded TTML translations if present.
            val mergedLines = if (ttmlTranslated != null && ttmlTranslated.size == mxm.lines.size) {
                mxm.lines.mapIndexed { idx, mxmLine ->
                    val origLine = lines.getOrNull(idx) ?: return@mapIndexed mxmLine
                    val ttmlLine = ttmlTranslated[idx]
                    val useTtmlLead = comparable(mxmLine.text) == comparable(origLine.text) &&
                        comparable(ttmlLine.text) != comparable(origLine.text)
                    if (useTtmlLead) ttmlLine else mxmLine
                }
            } else {
                mxm.lines
            }

            val translatedSlots = flatten(mergedLines)
            if (translatedSlots.size == slots.size) {
                val translatedTexts = translatedSlots.map { it.text }
                val entry = CachedTranslation(
                    sourceLanguage = mxm.sourceLanguage,
                    targetLanguage = target,
                    texts = translatedTexts,
                )
                memory.put(cacheKey, entry)
                writeCache(cacheKey, entry)
            }

            return if (mxm.sameLanguage && ttmlTranslated == null) {
                Result.SameLanguage(mxm.sourceLanguage)
            } else {
                Result.Translated(
                    lines = mergedLines,
                    sourceLanguage = mxm.sourceLanguage,
                    fromCache = false,
                )
            }
        }

        if (ttmlTranslated != null) {
            val translatedSlots = flatten(ttmlTranslated)
            if (translatedSlots.size == slots.size) {
                val translatedTexts = translatedSlots.map { it.text }
                val entry = CachedTranslation(
                    sourceLanguage = "und",
                    targetLanguage = target,
                    texts = translatedTexts,
                )
                memory.put(cacheKey, entry)
                writeCache(cacheKey, entry)
            }
            return Result.Translated(
                lines = ttmlTranslated,
                sourceLanguage = "und",
                fromCache = false,
            )
        }

        return Result.Unavailable
    }

    suspend fun romanize(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
    ): RomanizationResult {
        if (lines.isEmpty()) return RomanizationResult.Unavailable
        val slots = flatten(lines)
        if (slots.isEmpty()) return RomanizationResult.Unavailable
        val target = targetLanguageTag.trim().ifBlank { "en" }
        val targetBase = canonicalLanguage(target).ifBlank { "en" }
        val isKoreanTarget = targetBase == "ko"

        if (isKoreanTarget) {
            if (!hasNonHangulLetters(slots)) return RomanizationResult.AlreadyRomanized
        } else {
            if (!hasNonLatinLetters(slots)) return RomanizationResult.AlreadyRomanized
        }

        val cacheKey = cacheKey(trackId, "romanize:$targetBase", slots)
        val cached = memory.get(cacheKey) ?: readCache(cacheKey)?.also {
            memory.put(cacheKey, it)
        }
        if (cached != null && cached.version == CACHE_VERSION && cached.texts.size == slots.size) {
            return RomanizationResult.Romanized(
                lines = rebuild(lines, slots, cached.texts),
                sourceLanguage = cached.sourceLanguage,
                fromCache = true,
            )
        }

        // 1. Prefer embedded TTML <head><transliterations> (SGTTML.m) or SpicyLyrics TransliteratedText (SpicyLyrics.m).
        // When the target/app language is Korean (isKoreanTarget), only use embedded Latin transliterations for
        // non-Hangul lines (e.g. Japanese Kanji/Kana -> Romaji -> Hangul). If a line is ALREADY in Hangul
        // (e.g. "옥탑방 (Rooftop)", "아파트 아파트"), converting Apple Music's ko-Latn romanization ("apateu")
        // back to Hangul produces gibberish ("어 패 테어") instead of preserving the original Hangul!
        val embeddedRomanized = TtmlLyrics.romanizeFromAnnotations(lines)
            ?: SpicyLyrics.romanizeFromAnnotations(lines)
        if (embeddedRomanized != null) {
            val romanizedSlots = flatten(embeddedRomanized)
            if (romanizedSlots.size == slots.size) {
                val isJa = songContainsKana(slots)
                val finalTexts = romanizedSlots.mapIndexed { idx, rSlot ->
                    val origSlot = slots[idx]
                    val origText = origSlot.text
                    when {
                        origSlot.sectionHeader -> origText
                        isKoreanTarget -> {
                            // If this line has no non-Hangul/non-Latin characters (or is already Hangul + English),
                            // convert the original line directly so Hangul stays intact and only foreign words are transcribed.
                            val hasNonHangulNonLatin = origText.codePoints().anyMatch { cp ->
                                Character.isLetter(cp) &&
                                    Character.UnicodeScript.of(cp) != Character.UnicodeScript.HANGUL &&
                                    Character.UnicodeScript.of(cp) != Character.UnicodeScript.LATIN
                            }
                            if (!hasNonHangulNonLatin) {
                                HangulPronunciation.toHangulLine(origText, "en")
                            } else {
                                val baseRom = if (comparable(rSlot.text) == comparable(origText)) {
                                    offlineRomanizeLine(origText, isJa) ?: rSlot.text
                                } else {
                                    rSlot.text
                                }
                                HangulPronunciation.toHangulLine(baseRom, if (isJa) "ja" else "und")
                            }
                        }
                        else -> {
                            if (comparable(rSlot.text) == comparable(origText)) {
                                offlineRomanizeLine(origText, isJa) ?: rSlot.text
                            } else {
                                rSlot.text
                            }
                        }
                    }
                }
                if (unchangedWeight(slots, finalTexts) < slots.sumOf { it.text.length }) {
                    val entry = CachedTranslation(
                        sourceLanguage = if (isJa) "ja" else "und",
                        targetLanguage = targetBase,
                        texts = finalTexts,
                    )
                    memory.put(cacheKey, entry)
                    writeCache(cacheKey, entry)
                    return RomanizationResult.Romanized(
                        lines = rebuild(lines, slots, finalTexts),
                        sourceLanguage = if (isJa) "ja" else "und",
                        fromCache = false,
                    )
                }
            }
        }

        // 2. When the target/app language is Korean and the lyrics contain only Hangul and/or Latin letters
        // (no Kanji, Kana, Cyrillic, Arabic, etc.), convert any Latin tokens directly into Korean Hangul
        // pronunciation while preserving existing Hangul characters untouched.
        if (isKoreanTarget && !hasNonHangulNonLatinLetters(slots)) {
            val hangulTexts = slots.map { slot ->
                if (slot.sectionHeader) slot.text else HangulPronunciation.toHangulLine(slot.text, "en")
            }
            if (unchangedWeight(slots, hangulTexts) == slots.sumOf { it.text.length }) {
                return RomanizationResult.AlreadyRomanized
            }
            val entry = CachedTranslation(
                sourceLanguage = "en",
                targetLanguage = targetBase,
                texts = hangulTexts,
            )
            memory.put(cacheKey, entry)
            writeCache(cacheKey, entry)
            return RomanizationResult.Romanized(
                lines = rebuild(lines, slots, hangulTexts),
                sourceLanguage = "en",
                fromCache = false,
            )
        }

        val isJapaneseSong = songContainsKana(slots)
        val batches = batches(slots)
        val answers = coroutineScope {
            batches.chunked(MAX_PARALLEL_REQUESTS).flatMap { group ->
                group.map { batch -> async { requestRomanizationBatch(batch, target) } }.awaitAll()
            }
        }
        val complete = answers.filterNotNull()
        val source = complete
            .groupBy { canonicalLanguage(it.sourceLanguage) }
            .maxByOrNull { (_, values) -> values.sumOf { it.sourceWeight } }
            ?.key
            .orEmpty()
            .ifBlank { if (isJapaneseSong) "ja" else "" }
        val rawRomanized = if (answers.none { it == null }) {
            complete.flatMap { it.translations }
        } else {
            emptyList()
        }

        // 3. Apply `.example/tweak/Sources/Shared/Lyrics/Romanise.m` offline ICU transliteration fallback
        // (`Any-Latin; Latin-ASCII` / `Any-Latin; [[:P:][:Zs:]] Latin-ASCII`) whenever `dt=rm` is unavailable
        // or left non-Latin characters untransliterated.
        val latinBase = slots.mapIndexed { idx, slot ->
            val candidate = rawRomanized.getOrNull(idx)?.takeIf { it.isNotBlank() }
            if (slot.sectionHeader) {
                slot.text
            } else if (candidate != null && !containsNonLatinLetters(candidate)) {
                candidate
            } else {
                offlineRomanizeLine(candidate ?: slot.text, isJapaneseSong) ?: candidate ?: slot.text
            }
        }

        val romanized = if (isKoreanTarget) {
            latinBase.mapIndexed { idx, text ->
                if (slots[idx].sectionHeader) slots[idx].text
                else HangulPronunciation.toHangulLine(text, source)
            }
        } else {
            latinBase
        }

        if (romanized.size != slots.size) return RomanizationResult.Unavailable
        if (unchangedWeight(slots, romanized) == slots.sumOf { it.text.length }) {
            return RomanizationResult.Unavailable
        }

        val resolvedSource = source.ifBlank { "und" }
        val entry = CachedTranslation(
            sourceLanguage = resolvedSource,
            targetLanguage = targetBase,
            texts = romanized,
        )
        memory.put(cacheKey, entry)
        writeCache(cacheKey, entry)
        return RomanizationResult.Romanized(
            lines = rebuild(lines, slots, romanized),
            sourceLanguage = resolvedSource,
            fromCache = false,
        )
    }

    private fun flatten(lines: List<LyricLine>): List<TextSlot> = buildList {
        lines.forEachIndexed { index, line ->
            if (line.text.isNotBlank()) {
                val header = Genius.isSectionHeader(line.text)
                add(
                    TextSlot(
                        lineIndex = index,
                        background = false,
                        text = if (header) line.text.removePrefix("[").removeSuffix("]").trim() else line.text,
                        sectionHeader = header,
                    ),
                )
            }
            line.background?.takeIf { it.text.isNotBlank() }?.let { background ->
                add(TextSlot(index, background = true, background.text, sectionHeader = false))
            }
        }
    }

    private fun batches(slots: List<TextSlot>): List<Batch> {
        val result = mutableListOf<Batch>()
        var current = mutableListOf<TextSlot>()
        var length = 0

        fun flush() {
            if (current.isEmpty()) return
            result += Batch(current.toList(), payload(current))
            current = mutableListOf()
            length = 0
        }

        slots.forEach { slot ->
            val added = slot.text.length + if (current.isEmpty()) 0 else 8
            if (current.isNotEmpty() && length + added > MAX_BATCH_CHARS) flush()
            current += slot
            length += added
        }
        flush()
        return result
    }

    private fun payload(slots: List<TextSlot>): String = buildString {
        slots.forEachIndexed { index, slot ->
            if (index > 0) append('\n').append(marker(index)).append('\n')
            append(slot.text)
        }
    }

    private fun marker(index: Int): String = "\uE000${index.toString().padStart(4, '0')}\uE001"

    private suspend fun requestRomanizationBatch(batch: Batch, target: String): BatchAnswer? {
        val body = FormBody.Builder()
            .add("client", "dict-chrome-ex")
            .add("sl", "auto")
            .add("tl", target)
            .add("dt", "rm")
            .add("q", batch.payload)
            .build()
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("User-Agent", "Manychord/1.0")
            .header("Accept", "application/json")
            .post(body)
            .build()
        val response = try {
            client.newCall(request).awaitBody()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            return null
        }
        return runCatching {
            val root = json.parseToJsonElement(response).jsonArray
            val romanizedBody = root[0].jsonArray.joinToString(separator = "") { segment ->
                segment.jsonArray.getOrNull(3)?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            val source = root.getOrNull(2)?.jsonPrimitive?.contentOrNull.orEmpty()
            val parts = splitMarked(romanizedBody)
            if (source.isBlank() || parts.size != batch.slots.size || parts.any { it.isBlank() }) {
                return@runCatching null
            }
            BatchAnswer(parts, source, batch.payload.length)
        }.getOrNull()
    }

    private fun predominantlyLatin(slots: List<TextSlot>): Boolean {
        var latin = 0
        var other = 0
        slots.forEach { slot ->
            slot.text.codePoints().forEach { codePoint ->
                if (Character.isLetter(codePoint)) {
                    if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.LATIN) latin++
                    else other++
                }
            }
        }
        return latin > 0 && latin >= other * 4
    }

    private fun hasNonLatinLetters(slots: List<TextSlot>): Boolean = slots.any { slot ->
        containsNonLatinLetters(slot.text)
    }

    private fun containsNonLatinLetters(text: String): Boolean =
        text.codePoints().anyMatch { codePoint ->
            Character.isLetter(codePoint) &&
                Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.LATIN
        }

    private fun songContainsKana(slots: List<TextSlot>): Boolean = slots.any { slot ->
        slot.text.any { ch ->
            val code = ch.code
            code in 0x3040..0x309F || code in 0x30A0..0x30FF
        }
    }

    /**
     * Port of `SGLyricsRomanised(NSString *line, BOOL japanese)` from
     * `.example/tweak/Sources/Shared/Lyrics/Romanise.m`:
     * Uses Android/ICU `Transliterator` (`Any-Latin; [[:P:][:Zs:]] Latin-ASCII` for Han so Pinyin tone
     * marks survive, or `Any-Latin; Latin-ASCII` otherwise) when available on the runtime, falling back
     * to Kana-to-Romaji conversion on plain JVM tests.
     */
    internal fun offlineRomanizeLine(line: String, japanese: Boolean): String? {
        if (line.isEmpty() || !containsNonLatinLetters(line)) return null
        val hasHan = line.codePoints().anyMatch { cp ->
            Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
        }
        val transformId = if (hasHan && !japanese) {
            "Any-Latin; [[:P:][:Zs:]] Latin-ASCII"
        } else {
            "Any-Latin; Latin-ASCII"
        }
        val icuResult = runCatching {
            val clazz = Class.forName("android.icu.text.Transliterator")
            val getInstance = clazz.getMethod("getInstance", String::class.java)
            val transliterator = getInstance.invoke(null, transformId)
            val transliterate = clazz.getMethod("transliterate", String::class.java)
            (transliterate.invoke(transliterator, line) as? String)?.trim()
        }.getOrNull()
        if (!icuResult.isNullOrBlank() && icuResult != line) {
            return icuResult
        }
        return null
    }

    private fun hasNonHangulLetters(slots: List<TextSlot>): Boolean = slots.any { slot ->
        slot.text.codePoints().anyMatch { codePoint ->
            Character.isLetter(codePoint) &&
                Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.HANGUL
        }
    }

    private fun isPredominantlyHangul(slots: List<TextSlot>): Boolean {
        var hangul = 0
        var totalLetters = 0
        slots.forEach { slot ->
            if (slot.sectionHeader) return@forEach
            slot.text.codePoints().forEach { cp ->
                if (Character.isLetter(cp)) {
                    totalLetters++
                    if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HANGUL) {
                        hangul++
                    }
                }
            }
        }
        return totalLetters > 0 && hangul * 100 / totalLetters >= 35
    }

    private fun hasNonHangulNonLatinLetters(slots: List<TextSlot>): Boolean = slots.any { slot ->
        slot.text.codePoints().anyMatch { codePoint ->
            Character.isLetter(codePoint) &&
                Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.HANGUL &&
                Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.LATIN
        }
    }

    private fun unchangedWeight(slots: List<TextSlot>, transformed: List<String>): Int =
        slots.zip(transformed).sumOf { (slot, text) ->
            if (comparable(slot.text) == comparable(text)) slot.text.length else 0
        }

    private fun comparable(text: String): String = text
        .trim()
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ")

    private suspend fun Call.awaitBody(): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val body = if (it.isSuccessful) it.body?.string() else null
                    if (!continuation.isActive) return
                    if (body != null) continuation.resume(body)
                    else continuation.resumeWithException(IOException("Translation HTTP ${it.code}"))
                }
            }
        })
    }

    private fun rebuild(
        original: List<LyricLine>,
        slots: List<TextSlot>,
        translated: List<String>,
    ): List<LyricLine> {
        val byLine = slots.zip(translated).groupBy { it.first.lineIndex }
        return original.mapIndexed { index, line ->
            val entries = byLine[index].orEmpty()
            val lead = entries.firstOrNull { !it.first.background }
            val backing = entries.firstOrNull { it.first.background }
            val leadText = lead?.let { (slot, text) -> if (slot.sectionHeader) "[$text]" else text }
                ?: line.text
            line.copy(
                text = leadText,
                words = retimeWords(line, leadText),
                timingSource = line.takeIf { it.isWordSynced },
                background = line.background?.let { source ->
                    val text = backing?.second ?: source.text
                    source.copy(
                        text = text,
                        words = retimeWords(source, text),
                        timingSource = source.takeIf { it.isWordSynced },
                    )
                },
            )
        }
    }

    /**
     * Keep the source vocal bounds without inventing translated word timings.
     * LyricLine.timingSource projects the original non-uniform character sweep
     * onto the new text, preserving holds, pauses and the original glow envelope.
     */
    private fun retimeWords(source: LyricLine, translated: String): List<LyricWord> {
        if (source.words.isEmpty()) return emptyList()
        if (translated.isEmpty()) return emptyList()
        val start = source.words.first().startMs
        return listOf(LyricWord(start, source.words.last().endMs, translated))
    }

    private fun canonicalLanguage(tag: String): String = when (
        Locale.forLanguageTag(tag.replace('_', '-')).language.lowercase(Locale.ROOT)
    ) {
        "iw" -> "he"
        "in" -> "id"
        "ji" -> "yi"
        else -> Locale.forLanguageTag(tag.replace('_', '-')).language.lowercase(Locale.ROOT)
    }

    private fun sameLanguage(first: String, second: String): Boolean =
        canonicalLanguage(first) == canonicalLanguage(second)

    private fun cacheKey(trackId: String, target: String, slots: List<TextSlot>): String {
        val source = buildString {
            append(trackId).append('\u0000').append(target)
            slots.forEach { append('\u0000').append(it.text) }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private suspend fun readCache(key: String): CachedTranslation? =
        withContext(Dispatchers.IO) {
            diskMutex.withLock {
                val root = cacheDir ?: return@withLock null
                val file = File(File(root, CACHE_DIRECTORY), "$key.json.gz")
                if (!file.isFile) return@withLock null
                runCatching {
                    val value = GZIPInputStream(FileInputStream(file)).bufferedReader().use {
                        json.decodeFromString<CachedTranslation>(it.readText())
                    }
                    file.setLastModified(System.currentTimeMillis())
                    value.takeIf { it.version == CACHE_VERSION }
                }.getOrNull()
            }
        }

    private suspend fun writeCache(key: String, value: CachedTranslation) =
        withContext(Dispatchers.IO) {
            diskMutex.withLock {
                val root = cacheDir ?: return@withLock
                val directory = File(root, CACHE_DIRECTORY)
                if (!directory.exists() && !directory.mkdirs()) return@withLock
                val destination = File(directory, "$key.json.gz")
                val temporary = File(directory, "$key.tmp")
                runCatching {
                    GZIPOutputStream(FileOutputStream(temporary)).bufferedWriter().use {
                        it.write(json.encodeToString(value))
                    }
                    if (!temporary.renameTo(destination)) {
                        temporary.copyTo(destination, overwrite = true)
                        temporary.delete()
                    }
                    trimCache(directory)
                }.onFailure { temporary.delete() }
            }
        }

    private fun trimCache(directory: File) {
        val files = directory.listFiles { file -> file.extension == "gz" }
            ?.sortedByDescending(File::lastModified)
            .orEmpty()
        var kept = 0L
        files.forEach { file ->
            kept += file.length()
            if (kept > MAX_CACHE_BYTES) file.delete()
        }
    }
}
