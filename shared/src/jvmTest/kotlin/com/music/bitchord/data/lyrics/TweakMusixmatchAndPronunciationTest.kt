package com.music.bitchord.data.lyrics

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TweakMusixmatchAndPronunciationTest {

    @Test
    fun `4-pass Musixmatch matching combines 2 to 5 lines and splits translation at Korean clause breaks`() = runBlocking {
        val lines = listOf(
            LyricLine(1000L, "Is this the real life?", listOf(LyricWord(1000L, 1900L, "Is this the real life?"))),
            LyricLine(2000L, "Is this just fantasy?", listOf(LyricWord(2000L, 2900L, "Is this just fantasy?"))),
            LyricLine(3000L, "I'm tryna walkin' away", listOf(LyricWord(3000L, 4200L, "I'm tryna walkin' away"))),
        )
        val translations = listOf(
            Musixmatch.CrowdTranslation(
                snippet = "Is this the real life? Is this just fantasy?",
                description = "이건 현실일까? 아니면 그냥 환상일까?",
            ),
            Musixmatch.CrowdTranslation(
                snippet = "I am trying to walking away",
                description = "나는 멀리 걸어가려고 노력하고 있어",
            ),
        )

        val mapped = Musixmatch.mapTranslationsToLines(lines, translations)
        assertNotNull(mapped)
        assertEquals(3, mapped.size)
        // Pass 2 combined lines 0 and 1 and split at the clause boundary '?'
        assertEquals("이건 현실일까?", mapped[0].text)
        assertEquals("아니면 그냥 환상일까?", mapped[1].text)
        // Pass 1 matched "I'm tryna walkin' away" against "I am trying to walking away" via canonicalWords
        assertEquals("나는 멀리 걸어가려고 노력하고 있어", mapped[2].text)
    }

    @Test
    fun `Pass 3 word-stream alignment resolves cross-line enjambment`() = runBlocking {
        val lines = listOf(
            LyricLine(1000L, "Look at the stars", listOf(LyricWord(1000L, 1900L, "Look at the stars"))),
            LyricLine(2000L, "look how they shine for you", listOf(LyricWord(2000L, 3500L, "look how they shine for you"))),
        )
        val translations = listOf(
            Musixmatch.CrowdTranslation(
                snippet = "Look at the stars, look how they shine for you",
                description = "저 별들을 봐, 너를 위해 어떻게 빛나는지 봐",
            ),
        )

        val mapped = Musixmatch.mapTranslationsToLines(lines, translations)
        assertNotNull(mapped)
        assertEquals("저 별들을 봐,", mapped[0].text)
        assertEquals("너를 위해 어떻게 빛나는지 봐", mapped[1].text)
    }

    @Test
    fun `TtmlLyrics parses head translations and transliterations and converts to Korean pronunciation`() = runBlocking {
        val ttml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal"
                itunes:timing="Word">
              <head>
                <metadata>
                  <iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                    <translations>
                      <translation xml:lang="ko-KR">
                        <text for="L1">밤하늘을 달리다</text>
                      </translation>
                    </translations>
                    <transliterations>
                      <transliteration xml:lang="ja-Latn">
                        <text for="L1">
                          <span begin="1.000" end="1.500">yoru </span>
                          <span begin="1.500" end="2.000">ni </span>
                          <span begin="2.000" end="3.000">kakeru</span>
                        </text>
                      </transliteration>
                    </transliterations>
                  </iTunesMetadata>
                </metadata>
              </head>
              <body>
                <div>
                  <p begin="1.000" end="3.000" itunes:key="L1">
                    <span begin="1.000" end="1.500">夜</span>
                    <span begin="1.500" end="2.000">に</span>
                    <span begin="2.000" end="3.000">駆ける</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val parsed = TtmlLyrics.parse(ttml)
        assertEquals(1, parsed.size)

        val ttmlTranslated = TtmlLyrics.translateFromAnnotations(parsed, "ko")
        assertNotNull(ttmlTranslated)
        assertEquals("밤하늘을 달리다", ttmlTranslated[0].text)

        val ttmlRomanized = TtmlLyrics.romanizeFromAnnotations(parsed)
        assertNotNull(ttmlRomanized)
        assertEquals("yoru ni kakeru", ttmlRomanized[0].text)

        val korPronunciation = LyricsTranslation.romanize("test-ttml-track", parsed, "ko")
        assertTrue(korPronunciation is LyricsTranslation.RomanizationResult.Romanized)
        assertEquals("요루 니 카케루", korPronunciation.lines[0].text)
    }

    @Test
    fun `diagnose Merry-Go-Round 회전목마 lyrics across providers`() = runBlocking {
        // 1. Verify symbol & bilingual splitting in LyricsQuery
        val bilingualCandidates = "회전목마 (Feat. Zion.T, 원슈타인) (Prod. Slom) / MERRY-GO-ROUND (Feat. Zion.T & Wonstein) (Prod. Slom)"
            .titleCandidatesForLyricsSearch()
        assertTrue(bilingualCandidates.contains("회전목마"), "Expected 회전목마 in $bilingualCandidates")
        assertTrue(
            bilingualCandidates.any { it.equals("MERRY-GO-ROUND", ignoreCase = true) },
            "Expected MERRY-GO-ROUND in $bilingualCandidates",
        )
        assertTrue(
            bilingualCandidates.any { it.equals("MERRY GO ROUND", ignoreCase = true) },
            "Expected symbol-separated MERRY GO ROUND in $bilingualCandidates",
        )

        // 2. Verify live YouTube Music official English title & artist loading for real Song videoId "3laLavGghc0" ("회전목마")
        val ytEnglishMeta = com.music.bitchord.data.innertube.Innertube.englishTrackMetadata("3laLavGghc0")
        println("YT_ENGLISH_META [3laLavGghc0] -> $ytEnglishMeta")
        assertNotNull(ytEnglishMeta)
        assertTrue(
            ytEnglishMeta.title.contains("MERRY-GO-ROUND", ignoreCase = true),
            "Expected official English title MERRY-GO-ROUND from YouTube Music, got: ${ytEnglishMeta.title}",
        )
        assertTrue(
            ytEnglishMeta.artist.contains("sokodomo", ignoreCase = true),
            "Expected official English artist sokodomo from YouTube Music, got: ${ytEnglishMeta.artist}",
        )

        // Also check "44gnd-CwW-A" (Korean: "지구멸망 (Prod. by GroovyRoom)" by "양승호" -> English: "Global Extinction (Prod. by GroovyRoom)" by "sokodomo")
        val ytEnglishMeta2 = com.music.bitchord.data.innertube.Innertube.englishTrackMetadata("44gnd-CwW-A")
        println("YT_ENGLISH_META [44gnd-CwW-A] -> $ytEnglishMeta2")

        // 3. Even with wrong duration (218s) and Korean artist, KuGou must NEVER return an unrelated song's lyrics
        val wrongDurKuGou = KuGou.lyrics("회전목마", "소코도모", 218_000L)
        kotlin.test.assertTrue(
            wrongDurKuGou == null || wrongDurKuGou.any { it.text.contains("회전목마") || it.text.contains("슬플 때마다") },
            "KuGou must not return unrelated song lyrics for 회전목마",
        )

        // 4. Even when the user's UI passes Korean-only title "회전목마 (Prod. Slom) (feat. Zion.T, 원슈타인)"
        // and Korean-only artist "소코도모" with the real YouTube Music Song videoId "3laLavGghc0",
        // LyricsRepository automatically loads the official English metadata ("MERRY-GO-ROUND" by "sokodomo")
        // from YouTube Music and resolves word-synced Apple Music TTML!
        val res = LyricsRepository.lyrics(
            videoId = "3laLavGghc0",
            title = "회전목마 (Prod. Slom) (feat. Zion.T, 원슈타인)",
            artist = "소코도모",
            durationMs = 250_000L,
        )
        assertNotNull(res)
        assertTrue(res.lines.any { it.isWordSynced }, "Expected word-synced lyrics for 회전목마, got source=${res.source}")
        assertTrue(
            res.lines.any { it.text.contains("슬플 때마다") || it.text.contains("회전목마") },
            "Expected Merry-Go-Round lyrics, got: ${res.lines.filter { !it.isGap }.take(3).map { it.text }}",
        )
        println("MERRY_GO_ROUND_VERIFIED -> source=${res.source}, lines=${res.lines.size}, sample=${res.lines.filter { !it.isGap }.take(3).map { it.text }}")
    }

    @Test
    fun `live end-to-end real songs lyrics and Musixmatch translation diagnostic`() = runBlocking {
        assertEquals("옥탑방", "옥탑방 (Rooftop)".forLyricsSearch())
        assertEquals("Dracula", "Dracula (feat. JENNIE) (Official Video)".forLyricsSearch())
        assertEquals(listOf("옥탑방", "Rooftop"), "옥탑방 (Rooftop)".titleCandidatesForLyricsSearch())
        assertEquals(listOf("엔플라잉", "N.Flying"), "엔플라잉 (N.Flying)".artistCandidatesForLyricsSearch())

        data class TestSong(val id: String, val title: String, val artist: String, val durationMs: Long)
        val songs = listOf(
            TestSong("vid1", "옥탑방 (Rooftop)", "엔플라잉 (N.Flying)", 210_000L),
            TestSong("vid2", "Bohemian Rhapsody (Remastered 2011)", "Queen", 354_000L),
            TestSong("vid3", "Shape of You (Official Video)", "Ed Sheeran", 233_000L),
            TestSong("vid4", "アイドル (Idol)", "YOASOBI", 213_000L),
            TestSong("vid5", "APT. (Official Music Video)", "ROSÉ & Bruno Mars", 170_000L),
        )

        for (s in songs) {
            val t0 = System.currentTimeMillis()
            val res = LyricsRepository.lyrics(
                videoId = s.id,
                title = s.title,
                artist = s.artist,
                durationMs = s.durationMs,
            )
            val lyricsMs = System.currentTimeMillis() - t0
            println("DIAG_LYRICS [${s.title} - ${s.artist}] (${lyricsMs}ms) -> source=${res?.source}, lines=${res?.lines?.size}, wordSynced=${res?.lines?.any { it.isWordSynced }}")
            if (res != null) {
                val t1 = System.currentTimeMillis()
                val trans = LyricsTranslation.translate(
                    trackId = s.id,
                    lines = res.lines,
                    targetLanguageTag = "ko",
                    title = s.title,
                    artist = s.artist,
                    durationMs = s.durationMs,
                )
                val transMs = System.currentTimeMillis() - t1
                val transInfo = when (trans) {
                    is LyricsTranslation.Result.Translated -> {
                        val changedCount = trans.lines.zip(res.lines).count { (t, o) -> !o.isGap && t.text != o.text }
                        val untranslated = trans.lines.zip(res.lines)
                            .mapIndexedNotNull { idx, (t, o) -> if (!o.isGap && t.text == o.text) "$idx:'${o.text}'(bg=${o.background?.text})" else null }
                        "Translated(lang=${trans.sourceLanguage}, changed=$changedCount/${res.lines.count { !it.isGap }}, untranslated=${untranslated.joinToString(", ")})"
                    }
                    is LyricsTranslation.Result.SameLanguage -> "SameLanguage(${trans.language})"
                    LyricsTranslation.Result.Unavailable -> "Unavailable"
                }
                println("DIAG_TRANS  [${s.title}] (${transMs}ms) -> $transInfo")

                val rom = LyricsTranslation.romanize(s.id, res.lines, "ko")
                val romInfo = when (rom) {
                    is LyricsTranslation.RomanizationResult.Romanized ->
                        "Romanized(lang=${rom.sourceLanguage}, sample='${rom.lines.firstOrNull { !it.isGap }?.text}')"
                    LyricsTranslation.RomanizationResult.AlreadyRomanized -> "AlreadyRomanized"
                    LyricsTranslation.RomanizationResult.Unavailable -> "Unavailable"
                }
                println("DIAG_ROMAN  [${s.title}] -> $romInfo")
            }
        }
    }
}
