package com.music.manychord.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class MusixmatchSplitTest {
    @Test
    fun `splitTranslation strips dangling commas at split boundaries`() {
        val parts = Musixmatch.splitTranslation("안녕 세상아, 다시 만나자", listOf(2, 2))
        assertEquals(2, parts.size)
        assertFalse(parts[0].endsWith(","), "First part should not end with comma: ${parts[0]}")
        assertFalse(parts[1].startsWith(","), "Second part should not start with comma: ${parts[1]}")
        assertEquals("안녕 세상아", parts[0])
        assertEquals("다시 만나자", parts[1])
    }
}
