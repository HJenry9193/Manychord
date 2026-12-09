@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.music.manychord.platform

import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateMutableCopy
import platform.CoreFoundation.CFStringTransform
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFStringTransformStripCombiningMarks
import platform.CoreFoundation.kCFStringTransformToLatin
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSLocale
import platform.Foundation.NSLocaleIdentifier
import platform.Foundation.NSString
import platform.Foundation.currentLocale
import platform.Foundation.decimalSeparator
import platform.Foundation.decomposedStringWithCanonicalMapping
import platform.Foundation.languageCode
import platform.Foundation.precomposedStringWithCompatibilityMapping
import platform.Foundation.preferredLanguages
import kotlinx.cinterop.reinterpret

@Suppress("CAST_NEVER_SUCCEEDS")
actual fun normalizeNfd(text: String): String = (text as NSString).decomposedStringWithCanonicalMapping

@Suppress("CAST_NEVER_SUCCEEDS")
actual fun normalizeNfkc(text: String): String = (text as NSString).precomposedStringWithCompatibilityMapping

actual fun languageOf(tag: String): String = NSLocale(localeIdentifier = tag).languageCode

actual fun systemLanguageTag(): String = (NSLocale.preferredLanguages.firstOrNull() as? String) ?: "en"

actual fun displayLanguageName(code: String, inTag: String): String =
    NSLocale(localeIdentifier = inTag).displayNameForKey(NSLocaleIdentifier, code) ?: code

actual fun decimalSeparator(): Char = NSLocale.currentLocale.decimalSeparator.firstOrNull() ?: '.'

actual fun monthName(month: Int): String =
    (platform.Foundation.NSDateFormatter().monthSymbols.getOrNull(month - 1) as? String) ?: month.toString()

actual fun localDateTime(epochMs: Long): String = platform.Foundation.NSDateFormatter().apply {
    dateStyle = platform.Foundation.NSDateFormatterMediumStyle
    timeStyle = platform.Foundation.NSDateFormatterShortStyle
}.stringFromDate(platform.Foundation.NSDate(timeIntervalSinceReferenceDate = epochMs / 1000.0 - 978_307_200.0))

@Suppress("CAST_NEVER_SUCCEEDS")
actual fun transliterateToLatin(text: String, keepToneMarks: Boolean): String? {
    if (text.isEmpty()) return null
    val ns = text as NSString
    val cfSource = CFBridgingRetain(ns) ?: return null
    val cfMutable = try {
        CFStringCreateMutableCopy(kCFAllocatorDefault, 0, cfSource.reinterpret())
    } finally {
        CFRelease(cfSource)
    } ?: return null
    val okLatin = CFStringTransform(cfMutable, null, kCFStringTransformToLatin, false)
    if (!okLatin) {
        CFRelease(cfMutable)
        return null
    }
    if (!keepToneMarks) {
        CFStringTransform(cfMutable, null, kCFStringTransformStripCombiningMarks, false)
    }
    val out = (CFBridgingRelease(cfMutable) as? String)?.trim()
    return out?.takeIf { it.isNotEmpty() && it != text }
}
