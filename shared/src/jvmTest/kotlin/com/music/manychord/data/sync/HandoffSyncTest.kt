package com.music.manychord.data.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HandoffSyncTest {
    @Test
    fun `encode and decode round-trips playback and settings snapshot`() {
        val original = HandoffSync.Snapshot(
            deviceName = "iPhone 16 Pro",
            updatedAtMs = 1_700_000_000_000L,
            playback = HandoffSync.PlaybackState(
                videoId = "dQw4w9WgXcQ",
                title = "Never Gonna Give You Up",
                artist = "Rick Astley",
                positionMs = 42_500L,
                isPlaying = true,
                queueVideoIds = listOf("dQw4w9WgXcQ", "abc123"),
            ),
            settings = HandoffSync.SettingsState(
                lyricsSources = listOf("LRCLIB", "MUSIXMATCH"),
                lyricsSourceOrder = listOf("MUSIXMATCH", "LRCLIB"),
                prioritizeSyllableSync = true,
                lyricsAutoTranslate = true,
                translationLanguage = "ko",
            ),
        )
        val code = HandoffSync.encode(original)
        assertTrue(code.startsWith(HandoffSync.SCHEME_PREFIX))
        val decoded = HandoffSync.decode(code).getOrThrow()
        assertEquals(original, decoded)
    }
}
