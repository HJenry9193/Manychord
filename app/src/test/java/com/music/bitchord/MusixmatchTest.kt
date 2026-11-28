package com.music.bitchord

import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricWord
import com.music.bitchord.data.lyrics.Musixmatch
import com.music.bitchord.vpn.WireGuardVpnManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusixmatchTest {

    @Test
    fun `crowd translations map onto lyric lines and split parenthetical backing vocals`() = runBlocking {
        val original = listOf(
            LyricLine(
                timeMs = 1_000L,
                text = "Hold me close",
                words = listOf(LyricWord(1_000L, 2_500L, "Hold"), LyricWord(2_500L, 4_000L, "me close")),
                background = LyricLine(
                    timeMs = 2_000L,
                    text = "(all night)",
                    words = listOf(LyricWord(2_000L, 4_000L, "(all night)")),
                ),
            ),
            LyricLine(
                timeMs = 5_000L,
                text = "Never let go!",
            ),
        )
        val crowd = listOf(
            Musixmatch.CrowdTranslation(
                description = "날 꼭 안아줘 (밤새도록)",
                subtitleMatchedLine = "Hold me close (all night)",
            ),
            Musixmatch.CrowdTranslation(
                description = "절대 놓지 마",
                matchedLine = "never let go",
            ),
        )

        val mapped = Musixmatch.mapTranslationsToLines(original, crowd)
        assertNotNull(mapped)
        assertEquals("날 꼭 안아줘", mapped!![0].text)
        assertEquals("(밤새도록)", mapped[0].background?.text)
        assertEquals(1_000L, mapped[0].words.single().startMs)
        assertEquals(4_000L, mapped[0].words.single().endMs)
        assertEquals("절대 놓지 마", mapped[1].text)
    }

    @Test
    fun `wireguard conf parser validates standard interface and peer config`() {
        val sampleConf = """
            [Interface]
            PrivateKey = YAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=
            Address = 10.0.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=
            Endpoint = 198.51.100.1:51820
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
        """.trimIndent()

        val parsed = WireGuardVpnManager.parseConfig(sampleConf)
        assertTrue(parsed.isSuccess)
        assertEquals(1, parsed.getOrThrow().peers.size)
    }

    @Test
    fun `rich sync keeps word timing and merges syllable fragments`() {
        val body = """
            [{
              "ts":48.502,
              "te":50.813,
              "x":"I save dick by giving it CPR",
              "l":[
                {"c":"I","o":0.000},{"c":" ","o":0.120},
                {"c":"save ","o":0.180},{"c":"dick ","o":0.520},
                {"c":"by ","o":0.870},{"c":"giv","o":1.080},
                {"c":"ing ","o":1.240},{"c":"it ","o":1.560},
                {"c":"CPR","o":1.820}
              ]
            }]
        """.trimIndent()

        val line = Musixmatch.parseRichSyncBody(body).single { !it.isGap }

        assertTrue(line.isWordSynced)
        assertEquals("I save dick by giving it CPR", line.text)
        assertEquals(
            listOf("I", "save", "dick", "by", "giving", "it", "CPR"),
            line.words.map { it.text },
        )
        assertEquals(48_502L, line.timeMs)
        assertEquals(49_582L, line.words[4].startMs)
        assertEquals(50_813L, line.words.last().endMs)
    }

    @Test
    fun `rich sync never emits backward word times`() {
        val body = """
            [{"ts":10.0,"te":12.0,"x":"one two three","l":[
              {"c":"one ","o":0.0},
              {"c":"two ","o":0.7},
              {"c":"three","o":0.65}
            ]}]
        """.trimIndent()

        val words = Musixmatch.parseRichSyncBody(body).single { !it.isGap }.words
        assertEquals(listOf(10_000L, 10_700L, 10_700L), words.map { it.startMs })
        assertTrue(words.zipWithNext().all { (left, right) -> left.startMs <= right.startMs })
        assertTrue(words.all { it.endMs >= it.startMs })
    }

    @Test
    fun `malformed rich sync is ignored`() {
        assertEquals(emptyList<Any>(), Musixmatch.parseRichSyncBody("not json"))
    }
}
