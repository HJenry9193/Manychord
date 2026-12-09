package com.music.manychord.platform

expect fun normalizeNfd(text: String): String
expect fun normalizeNfkc(text: String): String
expect fun languageOf(tag: String): String
expect fun systemLanguageTag(): String
expect fun displayLanguageName(code: String, inTag: String): String
expect fun decimalSeparator(): Char

/** The full name of calendar month [month] (1..12) in the device language, e.g. "August". */
expect fun monthName(month: Int): String

/** [epochMs] as a date and time in the device's language, medium date and short time ("21 Nov 2026, 14:30"). */
expect fun localDateTime(epochMs: Long): String

/**
 * Offline script-to-Latin transliteration (`Any-Latin` / `CFStringTransformToLatin`).
 * When [keepToneMarks] is false, strips diacritics to ASCII (`Latin-ASCII` / `StripCombiningMarks`).
 * Returns null when the platform runtime has no transliterator for [text].
 */
expect fun transliterateToLatin(text: String, keepToneMarks: Boolean = false): String?
