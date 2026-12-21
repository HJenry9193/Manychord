package com.music.manychord.platform

import com.music.manychord.data.AppProxyKind
import com.music.manychord.data.Http
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

actual object NetHttp {
    private data class ClientKey(val call: Long?, val connect: Long?, val bypassWireGuard: Boolean)
    private val derived = ConcurrentHashMap<ClientKey, OkHttpClient>()

    // Bypass local WireGuard tunnels (Android's WIREGUARD_LOCAL and Desktop's ProxySelector-based
    // DesktopLoginProxy when startupRoute is DIRECT) for non-YouTube calls (Tidal/Qobuz auth,
    // Handoff ntfy.sh, lyrics), while still honoring explicit user HTTP/HTTPS/SOCKS5/FAIL_CLOSED routes.
    private fun shouldBypassWireGuard(bypassProxy: Boolean): Boolean =
        bypassProxy && (
            Http.configuredRoute.kind == AppProxyKind.WIREGUARD_LOCAL ||
                Http.configuredRoute.kind == AppProxyKind.DIRECT
            )

    private fun clientFor(call: Long?, connect: Long?, bypassProxy: Boolean): OkHttpClient {
        val bypassWg = shouldBypassWireGuard(bypassProxy)
        val base = if (bypassWg) Http.directClient else Http.client
        if (call == null && connect == null && !bypassWg) return base
        return derived.getOrPut(ClientKey(call, connect, bypassWg)) {
            base.newBuilder().apply {
                if (bypassWg) proxy(java.net.Proxy.NO_PROXY)
                call?.let { callTimeout(it, TimeUnit.MILLISECONDS) }
                connect?.let { connectTimeout(it, TimeUnit.MILLISECONDS) }
            }.build()
        }
    }

    actual fun execute(request: HttpRequest): HttpResponse {
        try {
            val body = request.body ?: if (request.method in setOf("POST", "PUT", "PATCH")) ByteArray(0) else null
            val req = Request.Builder().url(request.url)
                .method(request.method, body?.toRequestBody(request.contentType?.toMediaTypeOrNull()))
                .apply { request.headers.forEach { (k, v) -> header(k, v) } }
                .build()
            clientFor(request.callTimeoutMs, request.connectTimeoutMs, request.bypassProxy).newCall(req).execute().use { r ->
                return HttpResponse(r.code, r.headers.toMultimap(), r.body.bytes(), r.request.url.toString())
            }
        } catch (e: IOException) {
            throw HttpException(e.message ?: "http failure", e)
        } catch (e: IllegalArgumentException) {
            throw HttpException(e.message ?: "bad request", e)
        }
    }
}
