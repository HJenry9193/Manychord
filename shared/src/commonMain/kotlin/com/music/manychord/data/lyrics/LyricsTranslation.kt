package com.music.manychord.data.lyrics

import com.music.manychord.data.innertube.Innertube
import com.music.manychord.data.innertube.englishTrackMetadata
import com.music.manychord.platform.HttpException
import com.music.manychord.platform.HttpRequest
import com.music.manychord.platform.NetHttp
import com.music.manychord.platform.ioDispatcher
import com.music.manychord.platform.languageOf
import com.music.manychord.platform.sha256
import com.music.manychord.platform.transliterateToLatin
import io.ktor.http.formUrlEncode
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okio.FileSystem
import okio.GzipSink
import okio.GzipSource
import okio.Path
import okio.buffer
import okio.use
import kotlin.concurrent.Volatile

/**
 * Lightweight, on-demand lyric translation and pronunciation/romanization across
 * Android, Desktop JVM, and iOS (`commonMain`).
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
    private const val CACHE_VERSION = 9
    private const val CACHE_DIRECTORY = "lyrics_translation_v9"
    private const val MAX_CACHE_BYTES = 2L * 1024L * 1024L
    private const val MAX_BATCH_CHARS = 3_500
    private const val MAX_PARALLEL_REQUESTS = 2
    private val markerRegex = Regex("\\uE000[^\\uE000\\uE001]*[\\uE000\\uE001]")

    internal fun splitMarked(body: String): List<String> = body.split(markerRegex).map(String::trim)

    private val json = Json { ignoreUnknownKeys = true }
    private val diskMutex = Mutex()
    private val memory = object {
        private val lock = SynchronizedObject()
        private val entries = LinkedHashMap<String, CachedTranslation>()

        fun get(key: String): CachedTranslation? = synchronized(lock) {
            entries.remove(key)?.also { entries[key] = it }
        }

        fun put(key: String, value: CachedTranslation) = synchronized(lock) {
            entries.remove(key)
            entries[key] = value
            while (entries.size > 12) {
                entries.remove(entries.keys.first())
            }
        }
    }

    /**
     * Multiplatform Okio cache directory (`cacheDir.toOkioPath()` on Android/Desktop,
     * `NSCachesDirectory.toPath()` on iOS). Null keeps entries in memory only.
     */
    @Volatile
    var cacheDir: Path? = null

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

        // Only short-circuit as SameLanguage("ko") when >= 80% of letters are Hangul, so bilingual
        // K-pop tracks that are 40-65% English still translate their English verses into Korean!
        val targetCanon = canonicalLanguage(target)
        if (targetCanon == "ko" && isPredominantlyHangul(slots)) {
            return Result.SameLanguage("ko")
        }
        // SpicyLyrics carries untagged English annotations; only use them when English is requested.
        val ttmlTranslated = TtmlLyrics.translateFromAnnotations(lines, target)
            ?: SpicyLyrics.translateFromAnnotations(lines).takeIf { targetCanon == "en" }

        val mxm = Musixmatch.translate(
            title = resolvedTitle,
            artist = resolvedArtist,
            durationMs = resolvedDurationMs,
            lines = lines,
            targetLanguageTag = target,
            isrc = resolvedIsrc,
        )

        if (mxm != null) {
            if (mxm.sameLanguage && ttmlTranslated == null) {
                return Result.SameLanguage(mxm.sourceLanguage)
            }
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
            val finalLines = if (translatedSlots.size == slots.size) {
                val filledTexts = fillUntranslatedSlots(slots, translatedSlots.map { it.text }, target)
                val entry = CachedTranslation(
                    sourceLanguage = mxm.sourceLanguage,
                    targetLanguage = target,
                    texts = filledTexts,
                )
                memory.put(cacheKey, entry)
                writeCache(cacheKey, entry)
                rebuild(lines, slots, filledTexts)
            } else {
                mergedLines
            }

            return Result.Translated(
                lines = finalLines,
                sourceLanguage = mxm.sourceLanguage,
                fromCache = false,
            )
        }

        if (ttmlTranslated != null) {
            val translatedSlots = flatten(ttmlTranslated)
            val finalLines = if (translatedSlots.size == slots.size) {
                val filledTexts = fillUntranslatedSlots(slots, translatedSlots.map { it.text }, target)
                val entry = CachedTranslation(
                    sourceLanguage = "und",
                    targetLanguage = target,
                    texts = filledTexts,
                )
                memory.put(cacheKey, entry)
                writeCache(cacheKey, entry)
                rebuild(lines, slots, filledTexts)
            } else {
                ttmlTranslated
            }
            return Result.Translated(
                lines = finalLines,
                sourceLanguage = "und",
                fromCache = false,
            )
        }

        // Fallback to direct batch translation via Google Translate when neither Musixmatch nor TTML
        // has a community translation for this song/language.
        val gtx = translateSlotsViaGtx(slots, target)
        if (gtx != null) {
            if (sameLanguage(gtx.second, target)) {
                return Result.SameLanguage(gtx.second)
            }
            val entry = CachedTranslation(
                sourceLanguage = gtx.second,
                targetLanguage = target,
                texts = gtx.first,
            )
            memory.put(cacheKey, entry)
            writeCache(cacheKey, entry)
            return Result.Translated(
                lines = rebuild(lines, slots, gtx.first),
                sourceLanguage = gtx.second,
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
                            val hasNonHangulNonLatin = origText.anyCodePoint { cp ->
                                cp.isUnicodeLetter() &&
                                    cp.lyricScript() != LyricScript.HANGUL &&
                                    cp.lyricScript() != LyricScript.LATIN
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

    private suspend fun fillUntranslatedSlots(
        slots: List<TextSlot>,
        currentTexts: List<String>,
        target: String,
    ): List<String> {
        val missingIndices = slots.indices.filter { idx ->
            !slots[idx].sectionHeader && comparable(currentTexts[idx]) == comparable(slots[idx].text)
        }
        if (missingIndices.isEmpty()) return currentTexts
        val missingSlots = missingIndices.map { slots[it] }
        val filled = translateSlotsViaGtx(missingSlots, target)?.first ?: return currentTexts
        if (filled.size != missingIndices.size) return currentTexts
        val out = currentTexts.toMutableList()
        missingIndices.forEachIndexed { i, slotIdx -> out[slotIdx] = filled[i] }
        return out
    }

    private suspend fun translateSlotsViaGtx(slots: List<TextSlot>, target: String): Pair<List<String>, String>? {
        val out = ArrayList<String>(slots.size)
        var detectedSource = ""
        for (batch in batches(slots)) {
            val answer = requestTranslationBatch(batch, target) ?: return null
            out += answer.translations
            if (detectedSource.isBlank() && answer.sourceLanguage.isNotBlank()) detectedSource = answer.sourceLanguage
        }
        if (out.size != slots.size) return null
        if (unchangedWeight(slots, out) == slots.sumOf { it.text.length }) return null
        return out to detectedSource.ifBlank { "und" }
    }

    private suspend fun requestTranslationBatch(batch: Batch, target: String): BatchAnswer? {
        val form = listOf(
            "client" to "gtx",
            "sl" to "auto",
            "tl" to target,
            "dt" to "t",
            "q" to batch.payload,
        )
        val response = try {
            withContext(ioDispatcher) {
                val r = NetHttp.execute(
                    HttpRequest(
                        url = ENDPOINT,
                        method = "POST",
                        headers = mapOf(
                            "User-Agent" to "Manychord/1.0",
                            "Accept" to "application/json",
                        ),
                        body = form.formUrlEncode().encodeToByteArray(),
                        contentType = "application/x-www-form-urlencoded",
                        callTimeoutMs = 12_000L,
                        connectTimeoutMs = 5_000L,
                        bypassProxy = true,
                    ),
                )
                if (r.isSuccessful) r.text() else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: HttpException) {
            null
        } ?: return null

        return runCatching {
            val root = json.parseToJsonElement(response).jsonArray
            val translatedBody = root[0].jsonArray.joinToString(separator = "") { segment ->
                segment.jsonArray.getOrNull(0)?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            val source = root.getOrNull(2)?.jsonPrimitive?.contentOrNull.orEmpty()
            val parts = splitMarked(translatedBody).map { it.trim().trim(',') }
            if (parts.size != batch.slots.size || parts.any { it.isBlank() }) return@runCatching null
            BatchAnswer(parts, source, batch.payload.length)
        }.getOrNull()
    }

    private suspend fun requestRomanizationBatch(batch: Batch, target: String): BatchAnswer? {
        val form = listOf(
            "client" to "dict-chrome-ex",
            "sl" to "auto",
            "tl" to target,
            "dt" to "rm",
            "q" to batch.payload,
        )
        val response = try {
            withContext(ioDispatcher) {
                val r = NetHttp.execute(
                    HttpRequest(
                        url = ENDPOINT,
                        method = "POST",
                        headers = mapOf(
                            "User-Agent" to "Manychord/1.0",
                            "Accept" to "application/json",
                        ),
                        body = form.formUrlEncode().encodeToByteArray(),
                        contentType = "application/x-www-form-urlencoded",
                        callTimeoutMs = 12_000L,
                        connectTimeoutMs = 5_000L,
                        bypassProxy = true,
                    ),
                )
                if (r.isSuccessful) r.text() else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: HttpException) {
            null
        } ?: return null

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

    private fun hasNonLatinLetters(slots: List<TextSlot>): Boolean = slots.any { slot ->
        containsNonLatinLetters(slot.text)
    }

    private fun containsNonLatinLetters(text: String): Boolean = text.anyCodePoint { cp ->
        cp.isUnicodeLetter() && cp.lyricScript() != LyricScript.LATIN
    }

    private fun songContainsKana(slots: List<TextSlot>): Boolean = slots.any { slot ->
        HangulPronunciation.containsKana(slot.text)
    }

    /**
     * Multiplatform offline transliteration (`transliterateToLatin` via Android ICU / iOS `CFStringTransform`,
     * plus pure-Kotlin Kana-to-Romaji fallback on Desktop JVM when ICU isn't on the classpath).
     */
    internal fun offlineRomanizeLine(line: String, japanese: Boolean): String? {
        if (line.isEmpty() || !containsNonLatinLetters(line)) return null
        val hasHan = line.anyCodePoint { cp -> cp.lyricScript() == LyricScript.HAN }
        val platformTranslit = transliterateToLatin(line, keepToneMarks = hasHan && !japanese)
        if (!platformTranslit.isNullOrBlank() && platformTranslit != line) {
            return platformTranslit
        }
        if (HangulPronunciation.containsKana(line)) {
            val kanaRomaji = HangulPronunciation.kanaToRomaji(line).trim()
            if (kanaRomaji.isNotEmpty() && kanaRomaji != line) return kanaRomaji
        }
        return null
    }

    private fun hasNonHangulLetters(slots: List<TextSlot>): Boolean = slots.any { slot ->
        slot.text.anyCodePoint { cp ->
            cp.isUnicodeLetter() && cp.lyricScript() != LyricScript.HANGUL
        }
    }

    private fun isPredominantlyHangul(slots: List<TextSlot>): Boolean {
        var hangul = 0
        var totalLetters = 0
        slots.forEach { slot ->
            if (slot.sectionHeader) return@forEach
            slot.text.forEachCodePoint { cp ->
                if (cp.isUnicodeLetter()) {
                    totalLetters++
                    if (cp.lyricScript() == LyricScript.HANGUL) {
                        hangul++
                    }
                }
            }
        }
        return totalLetters > 0 && hangul * 100 / totalLetters >= 80
    }

    private fun hasNonHangulNonLatinLetters(slots: List<TextSlot>): Boolean = slots.any { slot ->
        slot.text.anyCodePoint { cp ->
            cp.isUnicodeLetter() &&
                cp.lyricScript() != LyricScript.HANGUL &&
                cp.lyricScript() != LyricScript.LATIN
        }
    }

    private fun unchangedWeight(slots: List<TextSlot>, transformed: List<String>): Int =
        slots.zip(transformed).sumOf { (slot, text) ->
            if (comparable(slot.text) == comparable(text)) slot.text.length else 0
        }

    private fun comparable(text: String): String = text
        .trim()
        .lowercase()
        .replace(Regex("\\s+"), " ")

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

    private fun retimeWords(source: LyricLine, translated: String): List<LyricWord> {
        if (source.words.isEmpty()) return emptyList()
        if (translated.isEmpty()) return emptyList()
        val start = source.words.first().startMs
        return listOf(LyricWord(start, source.words.last().endMs, translated))
    }

    private fun canonicalLanguage(tag: String): String = when (
        val language = languageOf(tag.replace('_', '-')).lowercase()
    ) {
        "iw" -> "he"
        "in" -> "id"
        "ji" -> "yi"
        else -> language
    }

    private fun sameLanguage(first: String, second: String): Boolean =
        canonicalLanguage(first) == canonicalLanguage(second)

    private fun cacheKey(trackId: String, target: String, slots: List<TextSlot>): String {
        val source = buildString {
            append(trackId).append('\u0000').append(target)
            slots.forEach { append('\u0000').append(it.text) }
        }
        return sha256(source.encodeToByteArray())
            .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    private val fs get() = FileSystem.SYSTEM

    private suspend fun readCache(key: String): CachedTranslation? =
        withContext(ioDispatcher) {
            diskMutex.withLock {
                val root = cacheDir ?: return@withLock null
                val file = root / CACHE_DIRECTORY / "$key.json.gz"
                if (!fs.exists(file)) return@withLock null
                runCatching {
                    val value = GzipSource(fs.source(file)).buffer().use {
                        json.decodeFromString<CachedTranslation>(it.readUtf8())
                    }
                    value.takeIf { it.version == CACHE_VERSION }?.also { store(root, key, it) }
                }.getOrNull()
            }
        }

    private suspend fun writeCache(key: String, value: CachedTranslation) =
        withContext(ioDispatcher) {
            diskMutex.withLock {
                val root = cacheDir ?: return@withLock
                store(root, key, value)
            }
        }

    private fun store(root: Path, key: String, value: CachedTranslation) {
        val directory = root / CACHE_DIRECTORY
        val destination = directory / "$key.json.gz"
        val temporary = directory / "$key.tmp"
        runCatching {
            fs.createDirectories(directory)
            GzipSink(fs.sink(temporary)).buffer().use { it.writeUtf8(json.encodeToString(value)) }
            fs.atomicMove(temporary, destination)
            trimCache(directory)
        }.onFailure { runCatching { fs.delete(temporary) } }
    }

    private fun trimCache(directory: Path) {
        val files = fs.list(directory)
            .filter { it.name.endsWith(".gz") }
            .mapNotNull { file -> fs.metadataOrNull(file)?.let { file to it } }
            .sortedByDescending { it.second.lastModifiedAtMillis ?: 0L }
        var kept = 0L
        files.forEach { (file, meta) ->
            kept += meta.size ?: 0L
            if (kept > MAX_CACHE_BYTES) fs.delete(file)
        }
    }
}
