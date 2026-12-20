@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.music.manychord.data.handoff

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.KtorNSURLSessionDelegate
import io.ktor.client.plugins.websocket.WebSockets
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration

internal actual fun createHandoffWsClient(): HttpClient {
    val delegate = KtorNSURLSessionDelegate()
    val config = NSURLSessionConfiguration.defaultSessionConfiguration().apply {
        timeoutIntervalForRequest = 0.0
        timeoutIntervalForResource = 0.0
        connectionProxyDictionary = emptyMap<Any?, Any?>()
        HTTPAdditionalHeaders = mapOf("X-Manychord-Bypass-WireGuard" to "1")
    }
    val session = NSURLSession.sessionWithConfiguration(config, delegate = delegate, delegateQueue = null)
    return HttpClient(Darwin) {
        expectSuccess = false
        engine {
            usePreconfiguredSession(session, delegate)
        }
        install(WebSockets) {
            pingIntervalMillis = 20_000L
        }
    }
}
