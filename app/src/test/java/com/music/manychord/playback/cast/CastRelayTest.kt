package com.music.manychord.playback.cast

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test

/** #28: a receiver gets the stream through the phone, Range and all, and nothing it was not handed. */
class CastRelayTest {
    private val upstream = MockWebServer()
    private val client = OkHttpClient()
    private val relay = CastRelay(client = { client }, allowLoopback = true)

    @Before fun start() {
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                return if (range == "bytes=2-5") {
                    MockResponse().setResponseCode(206).setBody("2345")
                        .addHeader("Content-Type", "audio/webm").addHeader("Content-Range", "bytes 2-5/10")
                } else {
                    MockResponse().setResponseCode(200).setBody("0123456789").addHeader("Content-Type", "audio/webm")
                }
            }
        }
        upstream.start()
    }

    @After fun stop() { upstream.shutdown() }

    private fun get(url: String, range: String? = null) = client.newCall(
        Request.Builder().url(url).apply { range?.let { header("Range", it) } }.build(),
    ).execute()

    @Test fun relaysTheStreamWithItsType() {
        val url = relay.urlFor(upstream.url("/audio?ip=203.0.113.9").toString(), "127.0.0.1")!!
        get(url).use {
            assertEquals(200, it.code)
            assertEquals("audio/webm", it.header("Content-Type"))
            assertEquals("bytes", it.header("Accept-Ranges"))
            assertEquals("0123456789", it.body.string())
        }
    }

    @Test fun passesTheReceiversRangeOn() {
        val url = relay.urlFor(upstream.url("/audio").toString(), "127.0.0.1")!!
        get(url, range = "bytes=2-5").use {
            assertEquals(206, it.code)
            assertEquals("bytes 2-5/10", it.header("Content-Range"))
            assertEquals("2345", it.body.string())
        }
    }

    @Test fun sameStreamSameAddressAndUnknownTokensAreRefused() {
        val stream = upstream.url("/audio").toString()
        val first = relay.urlFor(stream, "127.0.0.1")!!
        assertEquals(first, relay.urlFor(stream, "127.0.0.1"))
        assertNotEquals(first, relay.urlFor(upstream.url("/other").toString(), "127.0.0.1"))
        get(first.substringBeforeLast('/') + "/0000").use { assertEquals(404, it.code) }
    }

    @Test fun forwardsCustomHeadersAndServesLocalFilesWithRanges() {
        var seenHeader: String? = null
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenHeader = request.getHeader("X-Test-Auth")
                return MockResponse().setResponseCode(200).setBody("ok").addHeader("Content-Type", "audio/flac")
            }
        }
        val url = relay.urlFor(
            url = upstream.url("/lossless.flac").toString(),
            host = "127.0.0.1",
            headers = mapOf("X-Test-Auth" to "secret-token"),
            mimeType = "audio/flac",
        )!!
        get(url).use {
            assertEquals(200, it.code)
            assertEquals("ok", it.body.string())
            assertEquals("secret-token", seenHeader)
        }

        val temp = java.io.File.createTempFile("cast-local-", ".m4a")
        try {
            temp.writeBytes("ABCDEFGHIJ".toByteArray())
            val localRelayUrl = relay.urlFor(
                url = temp.toURI().toString(),
                host = "127.0.0.1",
                mimeType = "audio/mp4",
                localFile = temp,
            )!!
            get(localRelayUrl, range = "bytes=3-6").use {
                assertEquals(206, it.code)
                assertEquals("bytes 3-6/10", it.header("Content-Range"))
                assertEquals("DEFG", it.body.string())
            }
        } finally {
            temp.delete()
        }
    }
}
