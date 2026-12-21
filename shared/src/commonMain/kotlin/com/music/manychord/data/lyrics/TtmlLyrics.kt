package com.music.manychord.data.lyrics

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.nodes.Node
import com.fleeksoft.ksoup.nodes.TextNode
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Apple Music's word-timed lyric format, parsed via multiplatform [Ksoup.parseXml] so Android,
 * Desktop JVM, and iOS share the exact same parser, including `<head><translations>` and
 * `<head><transliterations>` extraction.
 */
object TtmlLyrics {

    data class HeadAnnotations(
        val translationsByLang: Map<String, Map<String, String>>,
        val transliterationsByKey: Map<String, String>,
        val transliterationsByText: Map<String, String>,
        val translationsByTextAndLang: Map<String, Map<String, String>>,
    )

    private const val MAX_ANNOTATION_CACHE = 48
    private val cacheLock = SynchronizedObject()
    private val annotationCache = LinkedHashMap<String, HeadAnnotations>()

    private fun putAnnotation(sig: String, annotations: HeadAnnotations) = synchronized(cacheLock) {
        annotationCache.remove(sig)
        annotationCache[sig] = annotations
        while (annotationCache.size > MAX_ANNOTATION_CACHE) {
            annotationCache.remove(annotationCache.keys.first())
        }
    }

    private fun getAnnotation(sig: String): HeadAnnotations? = synchronized(cacheLock) {
        annotationCache.remove(sig)?.also { annotationCache[sig] = it }
    }

    private val SKIPPED_ROLES = setOf("x-translation", "x-roman")
    private const val BACKGROUND_ROLE = "x-bg"

    private data class ParsedParagraph(
        val line: LyricLine,
        val agent: String?,
        val key: String,
    )

    fun parse(ttml: String): List<LyricLine> = runCatching {
        val document = Ksoup.parseXml(ttml)
        val paragraphs = document.getElementsByTag("p")

        val sung = ArrayList<ParsedParagraph>(paragraphs.size)
        val inlineTranslations = HashMap<String, String>()
        val inlineTransliterations = HashMap<String, String>()

        for (paragraph in paragraphs) {
            val pRole = paragraph.qualified("ttm:role")
            if (pRole == "x-translation" || pRole == "x-roman" || pRole in SKIPPED_ROLES) continue
            val line = lineFrom(paragraph, inlineTranslations, inlineTransliterations) ?: continue
            val agent = paragraph.qualified("ttm:agent").takeIf { it.isNotEmpty() }
            val key = paragraph.qualified("itunes:key")
                .ifEmpty { paragraph.qualified("lrc:key") }
                .ifEmpty { paragraph.attr("key") }
            sung += ParsedParagraph(line, agent, key)
        }
        sung.sortBy { it.line.timeMs }

        val sides = lineAlignments(sung.map { it.agent }, agentTypes(document))
        val aligned = sung.mapIndexed { index, item -> item.line.copy(alignment = sides[index]) }
        val finalLines = aligned.withInstrumentalGaps()

        collectHeadAnnotations(document, sung, finalLines, inlineTranslations, inlineTransliterations)
        finalLines
    }.getOrDefault(emptyList())

    fun romanizeFromAnnotations(lines: List<LyricLine>): List<LyricLine>? {
        val annotations = getAnnotation(signatureOf(lines)) ?: return null
        if (annotations.transliterationsByText.isEmpty()) return null
        return applyTextMapToLines(lines, annotations.transliterationsByText)
    }

    fun translateFromAnnotations(lines: List<LyricLine>, targetLanguageTag: String): List<LyricLine>? {
        val annotations = getAnnotation(signatureOf(lines)) ?: return null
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

        val prefLower = prefNorm.lowercase()
        if (prefLower.startsWith("zh")) {
            val traditional = prefLower.contains("hant") || prefLower.contains("tw") ||
                prefLower.contains("hk") || prefLower.contains("mo")
            val scriptTag = if (traditional) "hant" else "hans"
            available.firstOrNull { it.lowercase().contains(scriptTag) }?.let { return it }
        }

        val base = prefLower.substringBefore('-')
        return available.firstOrNull { lang ->
            val l = lang.lowercase()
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
        document: Document,
        sung: List<ParsedParagraph>,
        finalLines: List<LyricLine>,
        inlineTranslations: Map<String, String>,
        inlineTransliterations: Map<String, String>,
    ) {
        val translationsByLang = LinkedHashMap<String, MutableMap<String, String>>()
        val transliterationsByKey = LinkedHashMap<String, String>()

        val translationNodes = document.getElementsByTag("translation")
        for (transEl in translationNodes) {
            val lang = transEl.qualified("xml:lang").ifEmpty { transEl.attr("lang") }.ifEmpty { "und" }
            val langMap = translationsByLang.getOrPut(lang) { LinkedHashMap() }
            val texts = transEl.getElementsByTag("text")
            for (textEl in texts) {
                val key = textEl.attr("for").trim()
                if (key.isEmpty()) continue
                val (leadText, bgText) = extractTranslationAndBacking(textEl)
                if (leadText.isNotEmpty()) langMap[key] = leadText
                if (bgText.isNotEmpty()) langMap["$key:bg"] = bgText
            }
        }

        val transliterationNodes = document.getElementsByTag("transliteration")
        for (translitEl in transliterationNodes) {
            val texts = translitEl.getElementsByTag("text")
            for (textEl in texts) {
                val key = textEl.attr("for").trim()
                if (key.isEmpty()) continue
                val (leadRom, bgRom) = extractTransliterationAndBacking(textEl)
                if (leadRom.isNotEmpty() && key !in transliterationsByKey) transliterationsByKey[key] = leadRom
                if (bgRom.isNotEmpty() && "$key:bg" !in transliterationsByKey) transliterationsByKey["$key:bg"] = bgRom
            }
        }

        val transliterationsByText = LinkedHashMap<String, String>()
        transliterationsByText.putAll(inlineTransliterations)
        for (item in sung) {
            if (item.key.isEmpty()) continue
            transliterationsByKey[item.key]?.let { rom ->
                val norm = normalizeText(item.line.text)
                if (norm.isNotEmpty() && normalizeText(rom) != norm && norm !in transliterationsByText) {
                    transliterationsByText[norm] = rom
                }
            }
            val bg = item.line.background
            if (bg != null) {
                transliterationsByKey["${item.key}:bg"]?.let { bgRom ->
                    val normBg = normalizeText(bg.text)
                    if (normBg.isNotEmpty() && normalizeText(bgRom) != normBg && normBg !in transliterationsByText) {
                        transliterationsByText[normBg] = bgRom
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
                    if (norm.isNotEmpty() && normalizeText(trans) != norm && norm !in byText) {
                        byText[norm] = trans
                    }
                }
                val bg = item.line.background
                if (bg != null) {
                    keyMap["${item.key}:bg"]?.let { bgTrans ->
                        val normBg = normalizeText(bg.text)
                        if (normBg.isNotEmpty() && normalizeText(bgTrans) != normBg && normBg !in byText) {
                            byText[normBg] = bgTrans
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
        putAnnotation(signatureOf(finalLines), headAnnotations)
        putAnnotation(signatureOf(finalLines.withBackgroundVocals()), headAnnotations)
    }

    private fun extractTranslationAndBacking(textEl: Element): Pair<String, String> {
        val lead = StringBuilder()
        val bg = StringBuilder()
        for (child in textEl.childNodes()) {
            if (child is Element && child.qualified("ttm:role") == BACKGROUND_ROLE) {
                bg.append(child.rawTextContent())
            } else {
                lead.append(child.rawTextContent())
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
            .lowercase()
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun agentTypes(document: Document): Map<String, String> {
        val agents = document.getElementsByTag("ttm:agent")
            .takeIf { it.isNotEmpty() }
            ?: document.getElementsByTag("agent")
        val types = HashMap<String, String>(agents.size)
        for (agent in agents) {
            val id = agent.qualified("xml:id")
            val type = agent.attr("type")
            if (id.isNotEmpty() && type.isNotEmpty()) types[id] = type
        }
        return types
    }

    private fun Element.qualified(name: String): String {
        attr(name).takeIf { it.isNotEmpty() }?.let { return it }
        val local = name.substringAfter(':')
        attr(local).takeIf { it.isNotEmpty() }?.let { return it }
        for (attribute in attributes()) {
            if (attribute.key.equals(name, ignoreCase = true) ||
                attribute.key.equals(local, ignoreCase = true) ||
                attribute.key.substringAfter(':').equals(local, ignoreCase = true)
            ) {
                return attribute.value
            }
        }
        return ""
    }

    private fun Node.rawTextContent(): String = buildString {
        fun walk(n: Node) {
            if (n is TextNode) {
                append(n.getWholeText())
            } else {
                for (child in n.childNodes()) walk(child)
            }
        }
        walk(this@rawTextContent)
    }

    private fun Node.sungTextContent(): String = buildString {
        fun walk(n: Node) {
            if (n is TextNode) {
                append(n.getWholeText())
            } else if (n is Element) {
                val role = n.qualified("ttm:role")
                if (role == "x-translation" || role == "x-roman" || role in SKIPPED_ROLES || (n !== this@sungTextContent && role == BACKGROUND_ROLE)) {
                    return
                }
                for (child in n.childNodes()) walk(child)
            } else {
                for (child in n.childNodes()) walk(child)
            }
        }
        walk(this@sungTextContent)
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
            val text = paragraph.sungTextContent().trim()
            val begin = time(paragraph.attr("begin")) ?: return null
            if (text.isEmpty()) return null
            val end = time(paragraph.attr("end"))?.takeIf { it > begin }
            return LyricLine(timeMs = begin, text = text, sungUntilMs = end)
        }

        val leadText = words.joinToString(" ") { it.text }
        val normLead = normalizeText(leadText)
        if (normLead.isNotEmpty()) {
            val rom = inlineRom.toString().replace(Regex("\\s+"), " ").trim()
            if (rom.isNotEmpty() && normalizeText(rom) != normLead && inlineTransliterations != null && normLead !in inlineTransliterations) {
                inlineTransliterations[normLead] = rom
            }
            val trans = inlineTrans.toString().replace(Regex("\\s+"), " ").trim()
            if (trans.isNotEmpty() && normalizeText(trans) != normLead && inlineTranslations != null && normLead !in inlineTranslations) {
                inlineTranslations[normLead] = trans
            }
        }

        val begin = time(paragraph.attr("begin")) ?: words.first().startMs
        return LyricLine(
            timeMs = minOf(begin, words.first().startMs),
            text = leadText,
            words = words,
            background = backing,
        )
    }

    private fun collect(
        node: Node,
        out: MutableList<Piece>,
        backing: MutableList<Piece>,
        inlineRom: StringBuilder? = null,
        inlineTrans: StringBuilder? = null,
    ) {
        for (child in node.childNodes()) {
            when (child) {
                is Element -> {
                    val role = child.qualified("ttm:role")
                    if (role == "x-roman") {
                        val t = child.rawTextContent().trim()
                        if (t.isNotEmpty() && inlineRom != null) {
                            if (inlineRom.isNotEmpty()) inlineRom.append(' ')
                            inlineRom.append(t)
                        }
                        continue
                    }
                    if (role == "x-translation") {
                        val t = child.rawTextContent().trim()
                        if (t.isNotEmpty() && inlineTrans != null) {
                            if (inlineTrans.isNotEmpty()) inlineTrans.append(' ')
                            inlineTrans.append(t)
                        }
                        continue
                    }
                    if (role in SKIPPED_ROLES) continue
                    val sink = if (role == BACKGROUND_ROLE) backing else out
                    val begin = time(child.attr("begin"))
                    val end = time(child.attr("end"))
                    if (begin != null && end != null && !hasTimedChild(child)) {
                        sink += Piece.Timed(child.sungTextContent(), begin, end)
                    } else {
                        collect(child, sink, backing, inlineRom, inlineTrans)
                    }
                }
                is TextNode -> {
                    val text = child.getWholeText()
                    if (text.isNotEmpty()) out += Piece.Text(text)
                }
                else -> Unit
            }
        }
    }

    private fun hasTimedChild(element: Element): Boolean {
        for (child in element.children()) {
            if (child.attr("begin").isNotEmpty() || hasTimedChild(child)) return true
        }
        return false
    }

    private fun mergeIntoWords(pieces: List<Piece>): List<LyricWord> {
        val words = mutableListOf<LyricWord>()
        val current = StringBuilder()
        val syllables = mutableListOf<LyricSyllable>()
        var start = 0L
        var end = 0L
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
                    timed -> current.append(piece.text)
                    else -> Unit
                }
                is Piece.Timed -> {
                    if (piece.text.isBlank()) return@forEach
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
