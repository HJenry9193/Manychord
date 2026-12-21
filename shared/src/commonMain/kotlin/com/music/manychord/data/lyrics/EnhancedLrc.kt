package com.music.manychord.data.lyrics

/**
 * Enhanced ("A2") LRC — a normal LRC line with a stamp in front of each word:
 *
 * ```
 * [00:27.39]<00:27.39>I <00:27.54>been <00:27.74>tryna <00:28.07>call
 * ```
 */
object EnhancedLrc {

    private val LINE = Regex("""^\[(\d{1,3}):(\d{2})[.:](\d{2,3})](.*)$""")
    private val WORD = Regex("""<(\d{1,3}):(\d{2})[.:](\d{2,3})>([^<]*)""")

    /** Empty when [lrc] carries no word stamps — the caller can then fall back. */
    fun parse(lrc: String): List<LyricLine> {
        val rawRows = lrc.lineSequence()
            .mapNotNull { line -> LINE.matchEntire(line.trim()) }
            .map { match ->
                Row(
                    timeMs = stamp(match.groupValues[1], match.groupValues[2], match.groupValues[3]),
                    words = WORD.findAll(match.groupValues[4]).toList(),
                    plain = match.groupValues[4].trim(),
                )
            }
            .sortedBy { it.timeMs }
            .toList()
        if (rawRows.none { it.words.isNotEmpty() }) return emptyList()

        // Coalesce bilingual duplicate-timestamp translation lines so the original (word-synced)
        // line wins and its last word's duration is bounded by the next *distinct* timestamp.
        val rows = ArrayList<Row>(rawRows.size)
        for (row in rawRows) {
            val prev = rows.lastOrNull()
            if (prev != null && prev.plain.isNotEmpty() && row.plain.isNotEmpty() && prev.timeMs == row.timeMs) {
                if (prev.words.isEmpty() && row.words.isNotEmpty()) {
                    rows[rows.lastIndex] = row
                }
                continue
            }
            rows += row
        }

        return rows.mapIndexedNotNull { index, row ->
            if (row.words.isEmpty()) {
                val text = decodeEntities(row.plain)
                return@mapIndexedNotNull if (text.isEmpty()) null else LyricLine(row.timeMs, text)
            }
            val nextTime = rows.drop(index + 1).firstOrNull { it.timeMs > row.timeMs }?.timeMs
            val lineEnd = nextTime ?: (stamp(row.words.last()) + TAIL_MS)

            val runs = row.words.mapIndexed { i, match ->
                val wordStart = stamp(match)
                val wordEnd = row.words.getOrNull(i + 1)?.let { stamp(it) } ?: lineEnd
                TimedRun(wordStart, wordEnd, decodeEntities(match.groupValues[4]))
            }
            val words = wordsFromRuns(runs)
            if (words.isEmpty()) return@mapIndexedNotNull null
            LyricLine(
                timeMs = minOf(row.timeMs, words.first().startMs),
                text = words.joinToString(" ") { it.text },
                words = words,
            )
        }.withInstrumentalGaps()
    }

    private class Row(val timeMs: Long, val words: List<MatchResult>, val plain: String)

    private fun stamp(match: MatchResult): Long =
        stamp(match.groupValues[1], match.groupValues[2], match.groupValues[3])

    private fun stamp(minutes: String, seconds: String, fraction: String): Long {
        val fractionMs = if (fraction.length == 3) fraction.toLong() else fraction.toLong() * 10
        return minutes.toLong() * 60_000 + seconds.toLong() * 1_000 + fractionMs
    }

    fun decodeEntities(text: String): String {
        if ('&' !in text) return text
        return text
            .replace(Regex("&#x([0-9a-fA-F]+);")) { codePoint(it, 16) }
            .replace(Regex("&#(\\d+);")) { codePoint(it, 10) }
            .replace("&apos;", "'")
            .replace("&quot;", "\"")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    private fun codePoint(match: MatchResult, radix: Int): String {
        val value = match.groupValues[1].toIntOrNull(radix)
        return if (value != null && value in 0..0x10FFFF && value !in 0xD800..0xDFFF) {
            codePointToString(value)
        } else {
            match.value
        }
    }

    private const val TAIL_MS = 800L
}
