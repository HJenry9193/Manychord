package com.music.manychord.data.handoff

import com.music.manychord.data.Http
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import java.net.Proxy
import java.util.concurrent.TimeUnit

internal actual fun createHandoffWsClient(): HttpClient = HttpClient(OkHttp) {
    expectSuccess = false
    engine {
        preconfigured = Http.directClient
        config {
            proxy(Proxy.NO_PROXY)
            readTimeout(0, TimeUnit.MILLISECONDS)
            connectTimeout(15, TimeUnit.SECONDS)
            pingInterval(20, TimeUnit.SECONDS)
            retryOnConnectionFailure(true)
        }
    }
    install(WebSockets) {
        pingIntervalMillis = 20_000L
    }
}
