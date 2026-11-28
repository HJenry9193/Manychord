package com.music.bitchord.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals

class TranslationMarkerTest {
    @Test
    fun aChineseAnswerSplitsBackIntoItsLines() {
        // Google's zh-CN answer, as returned: each marker closes on U+E000.
        val body = "我会永远爱你\n0001\n今晚你别哭\n0002\n[合唱]"
        assertEquals(listOf("我会永远爱你", "今晚你别哭", "[合唱]"), LyricsTranslation.splitMarked(body))
    }

    @Test
    fun otherAnswersStillSplit() {
        val body = "Je t'aimerai toujours\n0001\nNe pleure pas ce soir"
        assertEquals(listOf("Je t'aimerai toujours", "Ne pleure pas ce soir"), LyricsTranslation.splitMarked(body))
    }

    @Test
    fun hangulPronunciationConvertsRomajiKanaAndEnglish() {
        val jaKana = HangulPronunciation.toHangulLine("よる に かける", "ja")
        assertEquals("요루 니 카케루", jaKana)

        val jaRomaji = HangulPronunciation.toHangulLine("Yoru ni kakeru kimi no tonari de", "ja")
        assertEquals("요루 니 카케루 키미 노 토나리 데", jaRomaji)

        val enLine = HangulPronunciation.toHangulLine("Hold me close in the night", "en")
        assertEquals("홀드 미 클로즈 인 더 나이트", enLine)
    }

    @Test
    fun musixmatchTranslationMapsLinesFromCrowdTranslations() = kotlinx.coroutines.runBlocking {
        val lines = listOf(
            LyricLine(1000L, "無敵の笑顔で荒らすメディア"),
            LyricLine(3000L, "知りたいその秘密ミステリアス"),
        )
        val res = Musixmatch.translate(
            title = "Idol",
            artist = "YOASOBI",
            durationMs = 213_000L,
            lines = lines,
            targetLanguageTag = "ko",
        )
        kotlin.test.assertNotNull(res, "Expected Musixmatch translation for YOASOBI - Idol")
        kotlin.test.assertEquals("ja", res.sourceLanguage)
        kotlin.test.assertTrue(res.lines[0].text != lines[0].text, "Expected translated line 0, got: ${res.lines[0].text}")
    }
}
