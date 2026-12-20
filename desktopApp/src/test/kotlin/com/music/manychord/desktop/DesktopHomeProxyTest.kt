package com.music.manychord.desktop

import com.music.manychord.data.Http
import java.net.Proxy
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopHomeProxyTest {

    @Test
    fun `Http client proxySelector dynamically tracks DesktopLoginProxy activated after client init`() {
        // Force Http.client initialization BEFORE DesktopLoginProxy is installed/activated.
        val client = Http.client
        val previousRevision = DesktopLoginProxy.revision.value
        DesktopLoginProxy.install()
        try {
            DesktopLoginProxy.activate(19876)
            assertTrue(DesktopLoginProxy.revision.value > previousRevision)
            val proxies = client.proxySelector.select(URI.create("https://music.youtube.com/youtubei/v1/browse"))
            assertEquals(1, proxies.size)
            assertEquals(Proxy.Type.HTTP, proxies.first().type())
            assertEquals("http://127.0.0.1:19876", DesktopLoginProxy.activeHttpProxyUrl())
        } finally {
            DesktopLoginProxy.deactivate()
        }
        val after = client.proxySelector.select(URI.create("https://music.youtube.com/youtubei/v1/browse"))
        assertTrue(after.none { it.address()?.toString()?.contains("19876") == true })
    }
}
