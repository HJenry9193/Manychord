package com.music.manychord.data.lyrics

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class LyricsPriorityPickTest {

    private fun lineSyncedResult(source: LyricsSource, text: String) = LyricsRepository.Result(
        lines = listOf(LyricLine(timeMs = 1_000L, text = text)),
        source = source,
    )

    private fun plainUnsyncedResult(source: LyricsSource, text: String) = LyricsRepository.Result(
        lines = listOf(LyricLine(timeMs = 0L, text = text)),
        source = source,
    )

    private fun wordSyncedResult(source: LyricsSource, text: String) = LyricsRepository.Result(
        lines = listOf(
            LyricLine(
                timeMs = 1_000L,
                text = text,
                words = listOf(
                    LyricWord(1_000L, 1_400L, text.substringBefore(' ')),
                    LyricWord(1_400L, 2_000L, text.substringAfter(' ', text)),
                ),
            ),
        ),
        source = source,
    )

    @Test
    fun `without word-sync priority returns the first enabled provider in priority order`() = runBlocking {
        var askedSecond = false
        val winner = LyricsRepository.pick(
            racing = listOf(
                LyricsSource.LRCLIB to suspend { lineSyncedResult(LyricsSource.LRCLIB, "first line") },
                LyricsSource.PAXSENIX to suspend {
                    askedSecond = true
                    wordSyncedResult(LyricsSource.PAXSENIX, "word sync")
                },
            ),
            prioritizeSyllableSync = false,
        )
        assertEquals(LyricsSource.LRCLIB, winner?.source)
        assertFalse(askedSecond)
    }

    @Test
    fun `with word-sync priority keeps searching past non-word-synced hits until word-sync is found`() = runBlocking {
        val winner = LyricsRepository.pick(
            racing = listOf(
                LyricsSource.LRCLIB to suspend { lineSyncedResult(LyricsSource.LRCLIB, "line sync 1") },
                LyricsSource.MUSIXMATCH to suspend { lineSyncedResult(LyricsSource.MUSIXMATCH, "line sync 2") },
                LyricsSource.BETTER_LYRICS to suspend { wordSyncedResult(LyricsSource.BETTER_LYRICS, "word sync") },
            ),
            prioritizeSyllableSync = true,
        )
        assertEquals(LyricsSource.BETTER_LYRICS, winner?.source)
    }

    @Test
    fun `with word-sync priority falls back to highest-priority provider when no word-synced lyrics exist`() = runBlocking {
        val winner = LyricsRepository.pick(
            racing = listOf(
                LyricsSource.YOUTUBE_MUSIC to suspend { plainUnsyncedResult(LyricsSource.YOUTUBE_MUSIC, "top priority plain") },
                LyricsSource.LRCLIB to suspend { lineSyncedResult(LyricsSource.LRCLIB, "lower priority line sync") },
                LyricsSource.MUSIXMATCH to suspend { null },
            ),
            prioritizeSyllableSync = true,
        )
        assertEquals(LyricsSource.YOUTUBE_MUSIC, winner?.source)
        assertEquals("top priority plain", winner?.lines?.single()?.text)
    }
}
