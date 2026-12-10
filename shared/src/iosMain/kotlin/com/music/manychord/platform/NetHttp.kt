@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.music.manychord.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSURLSessionConfiguration

actual object NetHttp {
    private const val DEFAULT_CONNECT_TIMEOUT_MS = 20_000L
    private const val DEFAULT_CALL_TIMEOUT_MS = 30_000L

    private val client by lazy {
        HttpClient(Darwin) {
            expectSuccess = false
            followRedirects = true
            install(HttpTimeout) {
                connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS
                requestTimeoutMillis = DEFAULT_CALL_TIMEOUT_MS
                socketTimeoutMillis = DEFAULT_CALL_TIMEOUT_MS
            }
        }
    }

    /**
     * Dedicated client whose session configuration carries `"X-Manychord-Bypass-WireGuard" = "1"`,
     * telling `YTMUWGCore.m` to skip the in-app WireGuard SOCKS5 tunnel while still honoring
     * fail-closed and explicit external HTTP/HTTPS/SOCKS5 proxies.
     */
    private val directWireGuardBypassClient by lazy {
        HttpClient(Darwin) {
            expectSuccess = false
            followRedirects = true
            engine {
                configureSession {
                    connectionProxyDictionary = emptyMap<Any?, Any?>()
                    HTTPAdditionalHeaders = mapOf("X-Manychord-Bypass-WireGuard" to "1")
                }
            }
            install(HttpTimeout) {
                connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS
                requestTimeoutMillis = DEFAULT_CALL_TIMEOUT_MS
                socketTimeoutMillis = DEFAULT_CALL_TIMEOUT_MS
            }
        }
    }

    actual fun execute(request: HttpRequest): HttpResponse = try {
        runBlocking {
            val activeClient = if (request.bypassProxy) directWireGuardBypassClient else client
            val r = activeClient.request(request.url) {
                method = HttpMethod.parse(request.method)
                request.headers.forEach { (k, v) -> header(k, v) }
                request.contentType?.let { contentType(ContentType.parse(it)) }
                request.body?.let { setBody(it) }
                    ?: if (request.method in setOf("POST", "PUT", "PATCH")) setBody(ByteArray(0)) else Unit
                timeout {
                    connectTimeoutMillis = request.connectTimeoutMs ?: DEFAULT_CONNECT_TIMEOUT_MS
                    requestTimeoutMillis = request.callTimeoutMs ?: DEFAULT_CALL_TIMEOUT_MS
                    socketTimeoutMillis = request.callTimeoutMs ?: DEFAULT_CALL_TIMEOUT_MS
                }
            }
            HttpResponse(r.status.value, r.headers.entries().associate { it.key to it.value }, r.bodyAsBytes(), r.call.request.url.toString())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw HttpException(e.message ?: "http failure", e)
    }

    /**
     * The first [maxBytes] of [url]'s body and the status; the rest is never downloaded, even from a host that ignores
     * the Range in [headers] and starts sending the whole file. Fails as [execute] does after [timeoutMs].
     */
    suspend fun readHead(url: String, headers: Map<String, String>, maxBytes: Long, timeoutMs: Long): Pair<Int, ByteArray> = try {
        withTimeoutOrNull(timeoutMs) {
            client.prepareGet(url) {
                headers.forEach { (k, v) -> header(k, v) }
            }.execute { r ->
                val channel = r.bodyAsChannel()
                val out = okio.Buffer()
                val buffer = ByteArray(32 * 1024)
                while (out.size < maxBytes) {
                    val n = channel.readAvailable(buffer, 0, minOf(buffer.size.toLong(), maxBytes - out.size).toInt())
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
                r.status.value to out.readByteArray()
            }
        } ?: throw HttpException("read timed out after ${timeoutMs}ms", null)
    } catch (e: HttpException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw HttpException(e.message ?: "http failure", e)
    }

    /**
     * A GET whose body is read only until [readBytes] have arrived; the rest is never downloaded (leaving
     * `execute` drops the connection). Answers the status, the Content-Type and whether [readBytes] arrived.
     * Fails, as [execute] does, when nothing settles within [timeoutMs] (a body that stalls included).
     */
    fun probe(url: String, headers: Map<String, String>, readBytes: Long, timeoutMs: Long): Triple<Int, String?, Boolean> = try {
        runBlocking {
            withTimeoutOrNull(timeoutMs) {
                client.prepareGet(url) {
                    headers.forEach { (k, v) -> header(k, v) }
                }.execute { r ->
                    val channel = r.bodyAsChannel()
                    val buffer = ByteArray(16 * 1024)
                    var got = 0L
                    while (got < readBytes) {
                        val n = channel.readAvailable(buffer, 0, buffer.size)
                        if (n < 0) break
                        got += n
                    }
                    Triple(r.status.value, r.headers["Content-Type"], got >= readBytes)
                }
            } ?: throw HttpException("probe timed out after ${timeoutMs}ms", null)
        }
    } catch (e: HttpException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw HttpException(e.message ?: "http failure", e)
    }
}
