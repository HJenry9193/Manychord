package com.music.manychord.data.lyrics

import io.ktor.http.URLBuilder

fun URLBuilder.param(name: String, value: String) {
    parameters.append(name, value)
}

fun normalizePaxSenixApiKey(value: String): String {
    val trimmed = value.trim()
    return if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
        trimmed.substringAfter(' ').trim()
    } else {
        trimmed
    }
}

internal fun syncPaxSenixApiKey(value: String) {
    PaxSenix.setApiKey(value)
}

/**
 * Pure-Kotlin Unicode script classification for lyrics search, matching, and romanization across
 * Android, Desktop JVM, and iOS Kotlin/Native (`commonMain`).
 */
internal enum class LyricScript {
    LATIN,
    HANGUL,
    HAN,
    HIRAGANA,
    KATAKANA,
    CYRILLIC,
    ARABIC,
    HEBREW,
    GREEK,
    DEVANAGARI,
    THAI,
    OTHER,
}

internal fun Int.isUnicodeLetter(): Boolean {
    return when {
        this in 0x0041..0x005A || this in 0x0061..0x007A -> true
        this in 0x00C0..0x02B8 && this != 0x00D7 && this != 0x00F7 -> true
        this in 0x0370..0x1FFF -> true
        this in 0x2C00..0x2DDF -> true
        this in 0x3040..0x309F || this in 0x30A0..0x30FF -> true
        this in 0x3131..0x318E || this in 0x1100..0x11FF || this in 0xA960..0xA97F || this in 0xD7B0..0xD7FF -> true
        this in 0xAC00..0xD7A3 -> true
        this in 0x3400..0x4DBF || this in 0x4E00..0x9FFF || this in 0xF900..0xFAFF || this in 0x20000..0x2CEAF -> true
        this in 0xA720..0xAB6F || this in 0xFB00..0xFDFF || this in 0xFE70..0xFEFC -> true
        this in 0xFF21..0xFF3A || this in 0xFF41..0xFF5A || this in 0xFF66..0xFFDC -> true
        this <= 0xFFFF -> this.toChar().isLetter()
        else -> false
    }
}

internal fun Int.lyricScript(): LyricScript = when {
    (this in 0x0041..0x005A) || (this in 0x0061..0x007A) ||
        (this in 0x00C0..0x02B8 && this != 0x00B5 && this != 0x00D7 && this != 0x00F7) ||
        this in 0x1D00..0x1DBF || this in 0x1E00..0x1EFF ||
        this in 0x2C60..0x2C7F || this in 0xA720..0xA7FF ||
        this in 0xAB30..0xAB6F || this in 0xFB00..0xFB06 ||
        this in 0xFF21..0xFF3A || this in 0xFF41..0xFF5A -> LyricScript.LATIN
    this in 0xAC00..0xD7A3 || this in 0x1100..0x11FF || this in 0x3130..0x318F ||
        this in 0xA960..0xA97F || this in 0xD7B0..0xD7FF || this in 0xFFA0..0xFFDC -> LyricScript.HANGUL
    this in 0x3040..0x309F -> LyricScript.HIRAGANA
    this in 0x30A0..0x30FF || this in 0x31F0..0x31FF || this in 0xFF66..0xFF9F -> LyricScript.KATAKANA
    this in 0x3400..0x4DBF || this in 0x4E00..0x9FFF || this in 0xF900..0xFAFF ||
        this in 0x20000..0x2CEAF -> LyricScript.HAN
    this in 0x0400..0x052F || this in 0x2DE0..0x2DFF || this in 0xA640..0xA69F -> LyricScript.CYRILLIC
    this in 0x0600..0x06FF || this in 0x0750..0x077F || this in 0x08A0..0x08FF ||
        this in 0xFB50..0xFDFF || this in 0xFE70..0xFEFF -> LyricScript.ARABIC
    this in 0x0590..0x05FF || this in 0xFB1D..0xFB4F -> LyricScript.HEBREW
    this in 0x0370..0x03FF || this in 0x1F00..0x1FFF -> LyricScript.GREEK
    this in 0x0900..0x097F || this in 0xA8E0..0xA8FF -> LyricScript.DEVANAGARI
    this in 0x0E00..0x0E7F -> LyricScript.THAI
    else -> LyricScript.OTHER
}

internal inline fun String.forEachCodePoint(action: (Int) -> Unit) {
    var i = 0
    while (i < length) {
        val c1 = this[i]
        if (c1.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            val cp = 0x10000 + ((c1.code - 0xD800) shl 10) + (this[i + 1].code - 0xDC00)
            action(cp)
            i += 2
        } else {
            action(c1.code)
            i++
        }
    }
}

internal inline fun String.anyCodePoint(predicate: (Int) -> Boolean): Boolean {
    forEachCodePoint { if (predicate(it)) return true }
    return false
}

internal fun codePointToString(cp: Int): String {
    if (cp !in 0..0x10FFFF || cp in 0xD800..0xDFFF) return ""
    if (cp <= 0xFFFF) return cp.toChar().toString()
    val offset = cp - 0x10000
    val high = (0xD800 + (offset ushr 10)).toChar()
    val low = (0xDC00 + (offset and 0x3FF)).toChar()
    return charArrayOf(high, low).concatToString()
}
