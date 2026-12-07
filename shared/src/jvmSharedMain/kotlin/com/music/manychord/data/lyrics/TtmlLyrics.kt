package com.music.manychord.data.lyrics

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.StringReader
import java.util.Collections
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/**
 * Apple Music's word-timed lyric format.
 *
 * A document is `<p>` per sung line, each holding one `<span>` per syllable
 * with its own `begin`/`end`:
 *
 * ```xml
 * <p begin="27.395" end="28.960" ttm:agent="v1">
 *   <span begin="27.395" end="27.549">I</span>
 *   <span begin="27.549" end="27.740">been</span>
 * </p>
 * ```
 *
 * Syllables of one word are written as adjacent spans with no whitespace
 * between them ("e" + "nough"), so whitespace — not the span boundary — is
 * what separates words. That is the whole trick to reading this format.
 *
 * Also reads `<translations>` and `<transliterations>` from the TTML `<head>`
 * (matching `SGTTML.m` in `.example/tweak`), keyed by each `<p>`'s `itunes:key` /
 * `lrc:key` / `key` and `<text for="L1">`, and remembers them so
 * [LyricsTranslation] can use Apple Music's own human-curated pronunciation
 * and translations.
 *
 * Parsed with DOM rather than a pull parser so this stays plain JVM code and
 * can be unit tested off-device.
 */
object TtmlLyrics {

    data class HeadAnnotations(
        val translationsByLang: Map<String, Map<String, String>>,
        val transliterationsByKey: Map<String, String>,
        val transliterationsByText: Map<String, String>,
        val translationsByTextAndLang: Map<String, Map<String, String>>,
    )

    private const val MAX_ANNOTATION_CACHE = 48
    private val annotationCache: MutableMap<String, HeadAnnotations> = Collections.synchronizedMap(
        object : LinkedHashMap<String, HeadAnnotations>(MAX_ANNOTATION_CACHE, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, HeadAnnotations>) = size > MAX_ANNOTATION_CACHE
        },
    )

    /**
     * Roles that are not this line at all: translations and romanisations are
     * alternate renderings of the same words and would double the line up.
     */
    private val SKIPPED_ROLES = setOf("x-translation", "x-roman")

    /**
     * The answering vocal. It is this line, sung by a second voice over the
     * lead and often past the *next* line's stamp, so it is collected apart
     * and carried as [LyricLine.background] — run into the lead's own words it
     * dragged the sweep along and the tail of the line was skipped.
     */
    private const val BACKGROUND_ROLE = "x-bg"

    private data class ParsedParagraph(
        val line: LyricLine,
        val agent: String?,
        val key: String,
    )

    fun parse(ttml: String): List<LyricLine> = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            // The document declares four namespaces and we address attributes
            // by their qualified names (ttm:agent), so leave prefixes intact.
            isNamespaceAware = false
            // Lyrics arrive from a third-party host; refuse to resolve
            // anything the document asks us to go and fetch.
            //
            // Every one of these is optional, and asking a parser for a feature
            // it does not have is an exception rather than a no — Android's
            // Expat-backed factory rejects the Apache name outright, which
            // aborted the whole parse and left every Apple source on the device
            // returning nothing at all. So each is attempted on its own, and
            // the hardening is whatever the parser in hand will agree to.
            harden("http://apache.org/xml/features/disallow-doctype-decl")
            harden("http://xml.org/sax/features/external-general-entities", false)
            harden("http://xml.org/sax/features/external-parameter-entities", false)
            harden(XMLConstants.FEATURE_SECURE_PROCESSING)
            runCatching { isExpandEntityReferences = false }
        }
        val document = factory.newDocumentBuilder().parse(InputSource(StringReader(ttml)))
        val paragraphs = document.getElementsByTagName("p")

        // The line and the voice that sang it, kept together: which side of the
        // panel a line belongs on can only be worked out once they all are.
        val sung = ArrayList<ParsedParagraph>(paragraphs.length)
        val inlineTranslations = HashMap<String, String>()
        val inlineTransliterations = HashMap<String, String>()

        for (i in 0 until paragraphs.length) {
            val paragraph = paragraphs.item(i) as? Element ?: continue
            val line = lineFrom(paragraph, inlineTranslations, inlineTransliterations) ?: continue
            val agent = paragraph.qualified("ttm:agent").takeIf { it.isNotEmpty() }
            val key = paragraph.qualified("itunes:key")
                .ifEmpty { paragraph.qualified("lrc:key") }
                .ifEmpty { paragraph.getAttribute("key") }
            sung += ParsedParagraph(line, agent, key)
        }
        sung.sortBy { it.line.timeMs }

        val sides = lineAlignments(sung.map { it.agent }, agentTypes(document))
        val aligned = sung.mapIndexed { index, item -> item.line.copy(alignment = sides[index]) }
        val finalLines = aligned.withInstrumentalGaps()

        collectHeadAnnotations(document, sung, finalLines, inlineTranslations, inlineTransliterations)
        finalLines
    }.getOrDefault(emptyList())

    /**
     * Applies cached TTML `<head><transliterations>` (or inline `ttm:role="x-roman"`)
     * to [lines] when available, matching `SGTTML.m`'s pronunciation extraction.
     */
    fun romanizeFromAnnotations(lines: List<LyricLine>): List<LyricLine>? {
        val annotations = annotationCache[signatureOf(lines)] ?: return null
        if (annotations.transliterationsByText.isEmpty()) return null
        return applyTextMapToLines(lines, annotations.transliterationsByText)
    }

    /**
     * Applies cached TTML `<head><translations>` for [targetLanguageTag] to [lines],
     * matching `SGTTML.m`'s `bestLanguage` selection (`zh-Hans`/`zh-Hant` script matching
     * or base language prefix matching).
     */
    fun translateFromAnnotations(lines: List<LyricLine>, targetLanguageTag: String): List<LyricLine>? {
        val annotations = annotationCache[signatureOf(lines)] ?: return null
        if (annotations.translationsByTextAndLang.isEmpty()) return null
        val bestLang = bestLanguage(annotations.translationsByTextAndLang.keys, targetLanguageTag) ?: return null
        val map = annotations.translationsByTextAndLang[bestLang] ?: return null
        if (map.isEmpty()) return null
        return applyTextMapToLines(lines, map)
    }

    private fun bestLanguage(available: Set<String>, preferred: String): String? {
        if (available.isEmpty() || preferred.isBlank()) return null
        val prefNorm = preferred.trim().replace('_', '-')
        available.firstOrNull { it.equals(prefNorm, ignoreCase = true) }?.let { return it }

        val prefLower = prefNorm.lowercase(Locale.ROOT)
        // Chinese has two scripts and a speaker of one cannot read the other cleanly (`SGTTML.m` lines 259-269).
        if (prefLower.startsWith("zh")) {
            val traditional = prefLower.contains("hant") || prefLower.contains("tw") ||
                prefLower.contains("hk") || prefLower.contains("mo")
            val scriptTag = if (traditional) "hant" else "hans"
            available.firstOrNull { it.lowercase(Locale.ROOT).contains(scriptTag) }?.let { return it }
        }

        val base = prefLower.substringBefore('-')
        return available.firstOrNull { lang ->
            val l = lang.lowercase(Locale.ROOT)
            l == base || l.startsWith("$base-")
        }
    }

    private fun applyTextMapToLines(lines: List<LyricLine>, mapping: Map<String, String>): List<LyricLine>? {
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

    private fun collectHeadAnnotations(
        document: org.w3c.dom.Document,
        sung: List<ParsedParagraph>,
        finalLines: List<LyricLine>,
        inlineTranslations: Map<String, String>,
        inlineTransliterations: Map<String, String>,
    ) {
        val translationsByLang = LinkedHashMap<String, MutableMap<String, String>>()
        val transliterationsByKey = LinkedHashMap<String, String>()

        val translationNodes = document.getElementsByTagName("translation")
        for (i in 0 until translationNodes.length) {
            val transEl = translationNodes.item(i) as? Element ?: continue
            val lang = transEl.qualified("xml:lang").ifEmpty { transEl.getAttribute("lang") }.ifEmpty { "und" }
            val langMap = translationsByLang.getOrPut(lang) { LinkedHashMap() }
            val texts = transEl.getElementsByTagName("text")
            for (j in 0 until texts.length) {
                val textEl = texts.item(j) as? Element ?: continue
                val key = textEl.getAttribute("for").trim()
                if (key.isEmpty()) continue
                val (leadText, bgText) = extractTranslationAndBacking(textEl)
                if (leadText.isNotEmpty()) langMap[key] = leadText
                if (bgText.isNotEmpty()) langMap["$key:bg"] = bgText
            }
        }

        val transliterationNodes = document.getElementsByTagName("transliteration")
        for (i in 0 until transliterationNodes.length) {
            val translitEl = transliterationNodes.item(i) as? Element ?: continue
            val texts = translitEl.getElementsByTagName("text")
            for (j in 0 until texts.length) {
                val textEl = texts.item(j) as? Element ?: continue
                val key = textEl.getAttribute("for").trim()
                if (key.isEmpty()) continue
                val (leadRom, bgRom) = extractTransliterationAndBacking(textEl)
                if (leadRom.isNotEmpty()) transliterationsByKey.putIfAbsent(key, leadRom)
                if (bgRom.isNotEmpty()) transliterationsByKey.putIfAbsent("$key:bg", bgRom)
            }
        }

        val transliterationsByText = LinkedHashMap<String, String>()
        transliterationsByText.putAll(inlineTransliterations)
        for (item in sung) {
            if (item.key.isEmpty()) continue
            transliterationsByKey[item.key]?.let { rom ->
                val norm = normalizeText(item.line.text)
                if (norm.isNotEmpty() && normalizeText(rom) != norm) {
                    transliterationsByText.putIfAbsent(norm, rom)
                }
            }
            val bg = item.line.background
            if (bg != null) {
                transliterationsByKey["${item.key}:bg"]?.let { bgRom ->
                    val normBg = normalizeText(bg.text)
                    if (normBg.isNotEmpty() && normalizeText(bgRom) != normBg) {
                        transliterationsByText.putIfAbsent(normBg, bgRom)
                    }
                }
            }
        }

        val translationsByTextAndLang = LinkedHashMap<String, Map<String, String>>()
        for ((lang, keyMap) in translationsByLang) {
            val byText = LinkedHashMap<String, String>()
            for (item in sung) {
                if (item.key.isEmpty()) continue
                keyMap[item.key]?.let { trans ->
                    val norm = normalizeText(item.line.text)
                    if (norm.isNotEmpty() && normalizeText(trans) != norm) {
                        byText.putIfAbsent(norm, trans)
                    }
                }
                val bg = item.line.background
                if (bg != null) {
                    keyMap["${item.key}:bg"]?.let { bgTrans ->
                        val normBg = normalizeText(bg.text)
                        if (normBg.isNotEmpty() && normalizeText(bgTrans) != normBg) {
                            byText.putIfAbsent(normBg, bgTrans)
                        }
                    }
                }
            }
            if (byText.isNotEmpty()) {
                translationsByTextAndLang[lang] = byText
            }
        }
        if (inlineTranslations.isNotEmpty() && "und" !in translationsByTextAndLang) {
            translationsByTextAndLang["und"] = inlineTranslations
        }

        if (transliterationsByText.isEmpty() && translationsByTextAndLang.isEmpty()) return

        val headAnnotations = HeadAnnotations(
            translationsByLang = translationsByLang,
            transliterationsByKey = transliterationsByKey,
            transliterationsByText = transliterationsByText,
            translationsByTextAndLang = translationsByTextAndLang,
        )
        annotationCache[signatureOf(finalLines)] = headAnnotations
        annotationCache[signatureOf(finalLines.withBackgroundVocals())] = headAnnotations
    }

    private fun extractTranslationAndBacking(textEl: Element): Pair<String, String> {
        val lead = StringBuilder()
        val bg = StringBuilder()
        val children = textEl.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element && child.qualified("ttm:role") == BACKGROUND_ROLE) {
                bg.append(child.textContent.orEmpty())
            } else {
                lead.append(child.textContent.orEmpty())
            }
        }
        val leadClean = lead.toString().replace(Regex("\\s+"), " ").trim()
        val bgClean = bg.toString().replace(Regex("\\s+"), " ").trim()
            .removePrefix("(").removeSuffix(")").trim()
        return leadClean to bgClean
    }

    private fun extractTransliterationAndBacking(textEl: Element): Pair<String, String> {
        val leadPieces = mutableListOf<Piece>()
        val bgPieces = mutableListOf<Piece>()
        collect(textEl, leadPieces, bgPieces)
        val leadWords = mergeIntoWords(leadPieces)
        val bgWords = mergeIntoWords(bgPieces)

        val leadText = if (leadWords.isNotEmpty()) {
            leadWords.joinToString(" ") { it.text }
        } else {
            extractTranslationAndBacking(textEl).first
        }
        val bgText = if (bgWords.isNotEmpty()) {
            bgWords.joinToString(" ") { it.text }.removePrefix("(").removeSuffix(")").trim()
        } else {
            extractTranslationAndBacking(textEl).second
        }
        return leadText.trim() to bgText.trim()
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

    /** One optional parser feature, set if this parser has it. */
    private fun DocumentBuilderFactory.harden(feature: String, value: Boolean = true) {
        runCatching { setFeature(feature, value) }
    }

    /**
     * The `<ttm:agent>` declarations in the head, as id to type — `person`,
     * `group`, `other`. A document that names its voices without describing
     * them is common enough that [lineAlignments] guesses rather than gives up.
     */
    private fun agentTypes(document: org.w3c.dom.Document): Map<String, String> {
        val agents = document.getElementsByTagName("ttm:agent")
            .takeIf { it.length > 0 }
            ?: document.getElementsByTagName("agent")
        val types = HashMap<String, String>(agents.length)
        for (i in 0 until agents.length) {
            val agent = agents.item(i) as? Element ?: continue
            val id = agent.qualified("xml:id")
            val type = agent.getAttribute("type")
            if (id.isNotEmpty() && type.isNotEmpty()) types[id] = type
        }
        return types
    }

    /**
     * An attribute named with a prefix, read the same way on both DOM
     * implementations this runs on.
     *
     * The parser above is deliberately not namespace-aware, and the two
     * implementations disagree about what that makes an attribute called. The
     * JVM's keeps `ttm:agent` whole, so [Element.getAttribute] finds it.
     * Android's, built on Expat, files it under its local name — so the same
     * call returns `""` on a phone.
     *
     * That difference is invisible from a unit test, which runs on the JVM: the
     * duet layout passed every test and shipped with every line drawn down the
     * left, because on the device no paragraph appeared to name a voice at all.
     * The same applies to `ttm:role`, which is how the answering vocal is told
     * apart from the lead, and to `xml:id`.
     *
     * So: ask for the whole name, and if nothing comes back, look through the
     * attributes for one that ends in it.
     */
    private fun Element.qualified(name: String): String {
        getAttribute(name).takeIf { it.isNotEmpty() }?.let { return it }
        val local = name.substringAfter(':')
        val found = attributes ?: return ""
        for (i in 0 until found.length) {
            val attribute = found.item(i) ?: continue
            if (attribute.nodeName == name ||
                attribute.nodeName == local ||
                attribute.localName == local
            ) {
                return attribute.nodeValue.orEmpty()
            }
        }
        return ""
    }

    private fun lineFrom(
        paragraph: Element,
        inlineTranslations: MutableMap<String, String>? = null,
        inlineTransliterations: MutableMap<String, String>? = null,
    ): LyricLine? {
        val pieces = mutableListOf<Piece>()
        val backingPieces = mutableListOf<Piece>()
        val inlineRom = StringBuilder()
        val inlineTrans = StringBuilder()
        collect(paragraph, pieces, backingPieces, inlineRom, inlineTrans)
        val words = mergeIntoWords(pieces)
        val backing = mergeIntoWords(backingPieces).takeIf { it.isNotEmpty() }?.let {
            LyricLine(
                timeMs = it.first().startMs,
                text = it.joinToString(" ") { word -> word.text },
                words = it,
            )
        }

        if (words.isEmpty()) {
            // Line-synced TTML: a <p> with a stamp and bare text, no spans.
            // textContent is the whole paragraph, backing vocal included, so
            // there is nothing here to hang underneath — the bracket in the
            // text is all the separation the document gave.
            val text = paragraph.textContent?.trim().orEmpty()
            val begin = time(paragraph.getAttribute("begin")) ?: return null
            if (text.isEmpty()) return null
            // The paragraph's own end is the only thing that says when the
            // singing stops, so carry it — a break can't be found without it.
            val end = time(paragraph.getAttribute("end"))?.takeIf { it > begin }
            return LyricLine(timeMs = begin, text = text, sungUntilMs = end)
        }

        val leadText = words.joinToString(" ") { it.text }
        val normLead = normalizeText(leadText)
        if (normLead.isNotEmpty()) {
            val rom = inlineRom.toString().replace(Regex("\\s+"), " ").trim()
            if (rom.isNotEmpty() && normalizeText(rom) != normLead) {
                inlineTransliterations?.putIfAbsent(normLead, rom)
            }
            val trans = inlineTrans.toString().replace(Regex("\\s+"), " ").trim()
            if (trans.isNotEmpty() && normalizeText(trans) != normLead) {
                inlineTranslations?.putIfAbsent(normLead, trans)
            }
        }

        // Prefer the paragraph's own stamp: Apple sets it a hair before the
        // first syllable on lines that open with a soft consonant, and that
        // lead-in is when the line should appear.
        val begin = time(paragraph.getAttribute("begin")) ?: words.first().startMs
        return LyricLine(
            timeMs = minOf(begin, words.first().startMs),
            text = leadText,
            words = words,
            background = backing,
        )
    }

    /**
     * Flattens a paragraph into timed spans and the whitespace between them.
     * Nested spans (Apple wraps background vocals, and occasionally whole
     * phrases, in an outer timed span) recurse to their leaves, so only the
     * innermost timings — the ones actually per-syllable — survive.
     *
     * Spans marked [BACKGROUND_ROLE] and everything under them go to
     * [backing] instead of [out], which is what keeps the two voices apart.
     */
    private fun collect(
        node: Node,
        out: MutableList<Piece>,
        backing: MutableList<Piece>,
        inlineRom: StringBuilder? = null,
        inlineTrans: StringBuilder? = null,
    ) {
        val children = node.childNodes
        for (i in 0 until children.length) {
            when (val child = children.item(i)) {
                is Element -> {
                    val role = child.qualified("ttm:role")
                    if (role == "x-roman") {
                        val t = child.textContent.orEmpty().trim()
                        if (t.isNotEmpty() && inlineRom != null) {
                            if (inlineRom.isNotEmpty()) inlineRom.append(' ')
                            inlineRom.append(t)
                        }
                        continue
                    }
                    if (role == "x-translation") {
                        val t = child.textContent.orEmpty().trim()
                        if (t.isNotEmpty() && inlineTrans != null) {
                            if (inlineTrans.isNotEmpty()) inlineTrans.append(' ')
                            inlineTrans.append(t)
                        }
                        continue
                    }
                    if (role in SKIPPED_ROLES) continue
                    // Inside a backing span every leaf is backing, so the sink
                    // switches for the whole of that subtree — whether the
                    // span holds its own syllables or is a single timed leaf.
                    val sink = if (role == BACKGROUND_ROLE) backing else out
                    val begin = time(child.getAttribute("begin"))
                    val end = time(child.getAttribute("end"))
                    if (begin != null && end != null && !hasTimedChild(child)) {
                        sink += Piece.Timed(child.textContent.orEmpty(), begin, end)
                    } else {
                        collect(child, sink, backing, inlineRom, inlineTrans)
                    }
                }
                else -> if (child.nodeType == Node.TEXT_NODE) {
                    val text = child.textContent.orEmpty()
                    if (text.isNotEmpty()) out += Piece.Text(text)
                }
            }
        }
    }

    private fun hasTimedChild(element: Element): Boolean {
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (child.getAttribute("begin").isNotEmpty() || hasTimedChild(child)) return true
        }
        return false
    }

    /**
     * Glues syllables back into words. A word ends at the first whitespace
     * after it — whether that whitespace is a text node between two spans or
     * part of a span's own text — and its span runs from the first syllable's
     * start to the last one's end. Each span's own timing is kept on the word
     * as a [LyricSyllable], which is what the sweep follows.
     */
    private fun mergeIntoWords(pieces: List<Piece>): List<LyricWord> {
        val words = mutableListOf<LyricWord>()
        val current = StringBuilder()
        val syllables = mutableListOf<LyricSyllable>()
        var start = 0L
        var end = 0L
        // Untimed text is punctuation hanging off a span, or a line that was
        // never word-timed at all. Either way it can't carry a word of its
        // own — a word needs a span to get its timing from.
        var timed = false

        fun flush() {
            val text = current.toString().trim()
            current.setLength(0)
            if (text.isNotEmpty() && timed) {
                words += LyricWord(start, end, text, LyricSyllable.normalized(syllables, text.length))
            }
            syllables.clear()
            timed = false
        }

        pieces.forEach { piece ->
            when (piece) {
                is Piece.Text -> when {
                    piece.text.isBlank() -> flush()
                    // Trailing punctuation belongs to the word it follows;
                    // anything before the first span has no timing to join.
                    timed -> current.append(piece.text)
                    else -> Unit
                }
                is Piece.Timed -> {
                    if (piece.text.isBlank()) return@forEach
                    // Leading whitespace closes off whatever came before it.
                    if (piece.text.first().isWhitespace()) flush()
                    if (current.isEmpty()) start = piece.start
                    val from = current.length
                    current.append(piece.text.trim())
                    syllables += LyricSyllable(piece.start, piece.end, from, current.length)
                    end = piece.end
                    timed = true
                    if (piece.text.last().isWhitespace()) flush()
                }
            }
        }
        flush()
        return words
    }

    /**
     * TTML clock values: `27.395`, `1:05.20`, `1:02:03.4`, or a plain number
     * with a `s`/`ms` unit. Returned in milliseconds.
     */
    fun time(value: String?): Long? {
        val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (raw.endsWith("ms")) return raw.dropLast(2).toDoubleOrNull()?.toLong()
        val stripped = raw.removeSuffix("s")
        val parts = stripped.split(':')
        val seconds = when (parts.size) {
            1 -> parts[0].toDoubleOrNull()
            2 -> parts[0].toDoubleOrNull()?.let { m -> parts[1].toDoubleOrNull()?.let { m * 60 + it } }
            3 -> parts[0].toDoubleOrNull()?.let { h ->
                parts[1].toDoubleOrNull()?.let { m ->
                    parts[2].toDoubleOrNull()?.let { h * 3600 + m * 60 + it }
                }
            }
            else -> null
        } ?: return null
        return (seconds * 1000).toLong()
    }

    private sealed interface Piece {
        data class Text(val text: String) : Piece
        data class Timed(val text: String, val start: Long, val end: Long) : Piece
    }
}
