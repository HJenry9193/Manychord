package com.music.manychord.platform

import java.text.Normalizer
import java.util.Locale

actual fun normalizeNfd(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
actual fun normalizeNfkc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
actual fun languageOf(tag: String): String = Locale.forLanguageTag(tag).language
actual fun systemLanguageTag(): String = Locale.getDefault().toLanguageTag()
actual fun displayLanguageName(code: String, inTag: String): String =
    Locale.forLanguageTag(code).getDisplayName(Locale.forLanguageTag(inTag))
actual fun decimalSeparator(): Char = java.text.DecimalFormatSymbols.getInstance().decimalSeparator

actual fun monthName(month: Int): String =
    java.time.Month.of(month).getDisplayName(java.time.format.TextStyle.FULL, Locale.getDefault())

actual fun localDateTime(epochMs: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(epochMs))

actual fun transliterateToLatin(text: String, keepToneMarks: Boolean): String? {
    if (text.isEmpty()) return null
    val transformId = if (keepToneMarks) {
        "Any-Latin; [[:P:][:Zs:]] Latin-ASCII"
    } else {
        "Any-Latin; Latin-ASCII"
    }
    for (className in listOf("android.icu.text.Transliterator", "com.ibm.icu.text.Transliterator")) {
        val result = runCatching {
            val clazz = Class.forName(className)
            val getInstance = clazz.getMethod("getInstance", String::class.java)
            val transliterator = getInstance.invoke(null, transformId)
            val transliterate = clazz.getMethod("transliterate", String::class.java)
            (transliterate.invoke(transliterator, text) as? String)?.trim()
        }.getOrNull()
        if (!result.isNullOrBlank() && result != text) return result
    }
    return null
}
