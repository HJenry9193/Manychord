package com.music.manychord.ui.player

import androidx.compose.runtime.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.isUnspecified
import androidx.compose.ui.unit.sp
import com.music.manychord.data.settings.IosCustomization as P

/** Keeps all character offsets intact, including the word timing/sweep ranges. */
@Composable
internal fun customizedLyricText(text: String, baseSize: Float): AnnotatedString {
    if (!P.installed) return AnnotatedString(text)
    val separate by P.separateFonts.collectAsState()
    val size by P.fontSize.collectAsState(); val weight by P.fontWeight.collectAsState()
    val ks by P.koreanSize.collectAsState(); val kw by P.koreanWeight.collectAsState()
    val ls by P.latinSize.collectAsState(); val lw by P.latinWeight.collectAsState()
    val customSizes by P.customFontSizeKeys.collectAsState()
    val customWeights by P.customFontWeightKeys.collectAsState()
    // Preserve Apple Music's native style (Bold lead, Semibold translation, Medium pronunciation)
    // when no custom lyric size or weight has been configured, and never override sub-lyric weights.
    val defaultTabletScale = !separate && customSizes.isEmpty() && customWeights.isEmpty() && size == 34
    if (defaultTabletScale || baseSize < 24f && customSizes.isEmpty()) {
        return AnnotatedString(text)
    }
    return remember(text, baseSize, separate, size, weight, ks, kw, ls, lw, customSizes, customWeights) {
        val builder = AnnotatedString.Builder(text)
        fun korean(c: Char) = c in '\uAC00'..'\uD7AF' || c in '\u1100'..'\u11FF' || c in '\u3130'..'\u318F'
        var start = 0
        while (start < text.length) {
            val ko = korean(text[start]); var end = start + 1
            while (end < text.length && korean(text[end]) == ko) end++
            val s = if (!separate) size else if (ko) ks else ls
            val w = if (!separate) weight else if (ko) kw else lw
            val sizeKey = if (!separate) "font_size" else if (ko) "korean_size" else "latin_size"
            val weightKey = if (!separate) "font_weight" else if (ko) "korean_weight" else "latin_weight"
            val scale = lyricFontScale(baseSize, s, sizeKey in customSizes)
            val overrideWeight = if (baseSize >= 24f && weightKey in customWeights) FontWeight(w) else null
            if (scale != 1f || overrideWeight != null) {
                builder.addStyle(
                    SpanStyle(
                        fontSize = (baseSize * scale).sp,
                        fontWeight = overrideWeight,
                    ),
                    start,
                    end,
                )
            }
            start = end
        }
        builder.toAnnotatedString()
    }
}

@Composable
internal fun customizedLyricStyle(style: androidx.compose.ui.text.TextStyle): androidx.compose.ui.text.TextStyle {
    if (!P.installed) return style
    val separate by P.separateFonts.collectAsState()
    val all by P.fontSize.collectAsState()
    val korean by P.koreanSize.collectAsState()
    val latin by P.latinSize.collectAsState()
    val customSizes by P.customFontSizeKeys.collectAsState()
    val base = style.fontSize.value
    val scale = if (separate) maxOf(
        lyricFontScale(base, korean, "korean_size" in customSizes),
        lyricFontScale(base, latin, "latin_size" in customSizes),
    ) else lyricFontScale(base, all, "font_size" in customSizes)
    return scaledLyricLineHeight(style, scale)
}

/** Unspecified means automatic layout, not a numeric sp value. Preserve relative em units too. */
internal fun scaledLyricLineHeight(style: androidx.compose.ui.text.TextStyle, scale: Float): androidx.compose.ui.text.TextStyle {
    if (style.lineHeight.isUnspecified || !scale.isFinite() || scale <= 0f) return style
    val height = style.lineHeight * scale
    if (!height.value.isFinite()) return style
    return style.copy(lineHeight = height)
}

/** Device defaults enlarge full lyrics; the one-line strip retains its original size unless customized. */
internal fun lyricFontScale(baseSize: Float, configuredSize: Int, customized: Boolean): Float =
    if (baseSize < 24f && !customized) 1f else configuredSize / 34f
