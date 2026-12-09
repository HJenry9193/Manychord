package com.music.manychord.ios

import com.music.manychord.data.lyrics.LyricLine
import com.music.manychord.data.lyrics.LyricsTranslation
import com.music.manychord.data.model.Song
import com.music.manychord.data.model.artworkAt
import com.music.manychord.data.settings.AppSettings
import com.music.manychord.data.settings.IosCustomization
import com.music.manychord.platform.systemLanguageTag
import com.music.manychord.playback.Karaoke
import platform.Foundation.NSUserDefaults

/**
 * Swift ActivityKit bridge (`iosApp/iosApp/LyricsLiveActivity.swift`) for Dynamic Island
 * and Lock Screen realtime synced lyrics.
 */
interface LyricsLiveActivityHost {
    fun update(
        videoId: String,
        title: String,
        artist: String,
        artworkUrl: String?,
        lyricLine: String,
        subLine: String,
        nextLine: String,
        progress: Float,
        isPlaying: Boolean,
        singActive: Boolean,
    )

    fun end()
}

/**
 * Drives the iOS Dynamic Island & Lock Screen Live Activity with realtime synced lyrics,
 * live translation / pronunciation, playback progress, and Sing mode status.
 *
 * Throttles updates to real line transitions, transport state changes, Sing toggles, or
 * coarse progress buckets so ActivityKit's update budget is never exceeded.
 */
object IosLyricsLiveActivity {
    var host: LyricsLiveActivityHost? = null

    private data class Published(
        val videoId: String,
        val lyricLine: String,
        val subLine: String,
        val nextLine: String,
        val progressBucket: Int,
        val isPlaying: Boolean,
        val singActive: Boolean,
    )

    private var lastPublished: Published? = null

    suspend fun resolveCompanionLines(
        song: Song,
        lines: List<LyricLine>,
        durationMs: Long,
        autoTranslate: Boolean,
        autoRomanize: Boolean,
        languageOverride: String,
    ): List<String>? {
        if (lines.isEmpty()) return null
        val targetTag = languageOverride.ifBlank {
            if (NSUserDefaults.standardUserDefaults.objectForKey("app_language_override") != null) {
                IosCustomization.language.value
            } else {
                systemLanguageTag().ifBlank { IosCustomization.language.value }
            }
        }
        if (autoTranslate) {
            val res = runCatching {
                LyricsTranslation.translate(song.videoId, lines, targetTag, song.title, song.artist, durationMs)
            }.getOrNull()
            if (res is LyricsTranslation.Result.Translated && res.lines.size == lines.size) {
                return res.lines.map { it.text }
            }
        }
        if (autoRomanize) {
            val res = runCatching {
                LyricsTranslation.romanize(song.videoId, lines, targetTag)
            }.getOrNull()
            if (res is LyricsTranslation.RomanizationResult.Romanized && res.lines.size == lines.size) {
                return res.lines.map { it.text }
            }
        }
        return null
    }

    internal fun tick(
        song: Song?,
        lines: List<LyricLine>?,
        companionLines: List<String>?,
        clockMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        enabledInSettings: Boolean = AppSettings.liveActivityLyrics.value && AppSettings.syncedLyrics.value,
    ) {
        val h = host ?: return
        if (!enabledInSettings || song == null || lines.isNullOrEmpty()) {
            if (lastPublished != null) {
                lastPublished = null
                h.end()
            }
            return
        }

        val activeIndex = findActiveLineIndex(lines, clockMs)
        val currentText = if (activeIndex >= 0) {
            lines[activeIndex].text.trim().ifEmpty { "♪" }
        } else {
            "♪"
        }

        val companion = if (activeIndex >= 0) {
            companionLines?.getOrNull(activeIndex)?.trim()?.takeIf { it.isNotEmpty() && it != currentText }
        } else {
            null
        }

        val nextVocal = lines.drop((activeIndex + 1).coerceAtLeast(0))
            .firstOrNull { it.text.isNotBlank() }
            ?.text
            ?.trim()
            .orEmpty()

        val subText = companion ?: nextVocal
        val thirdText = if (companion != null) nextVocal else ""

        val fraction = if (durationMs > 0L) (clockMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
        val bucket = (fraction * 20f).toInt().coerceIn(0, 20)
        val sing = Karaoke.enabled.value

        val candidate = Published(
            videoId = song.videoId,
            lyricLine = currentText,
            subLine = subText,
            nextLine = thirdText,
            progressBucket = bucket,
            isPlaying = isPlaying,
            singActive = sing,
        )
        if (candidate == lastPublished) return
        lastPublished = candidate

        h.update(
            videoId = song.videoId,
            title = song.title,
            artist = song.artist,
            artworkUrl = song.artworkAt(320) ?: song.thumbnailUrl,
            lyricLine = currentText,
            subLine = subText,
            nextLine = thirdText,
            progress = fraction,
            isPlaying = isPlaying,
            singActive = sing,
        )
    }

    fun end() {
        lastPublished = null
        host?.end()
    }

    private fun findActiveLineIndex(lines: List<LyricLine>, clockMs: Long): Int {
        // Unsynced lyrics all carry timeMs == 0L; highlight the first vocal line.
        val synced = lines.any { it.timeMs > 0L }
        if (!synced) return lines.indexOfFirst { it.text.isNotBlank() }
        var chosen = -1
        for (i in lines.indices) {
            if (lines[i].timeMs <= clockMs) chosen = i else break
        }
        return chosen
    }
}
