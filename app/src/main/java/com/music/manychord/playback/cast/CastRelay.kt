package com.music.manychord.playback.cast

import com.music.manychord.data.AppProxyKind
import com.music.manychord.data.Http
import com.music.manychord.data.innertube.PlayerClient
import com.music.manychord.data.innertube.StreamResolver
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * Hands a Cast receiver a stream through this phone (#28).
 *
 * A Chromecast receiver fetches media with its own CrKey User-Agent, over the
 * home Wi-Fi IPv4 route, using open-ended `Range: bytes=0-` requests. That breaks:
 *  - YouTube (`googlevideo.com`), which binds URLs to the minting client's
 *    User-Agent and egress IP (cellular, IPv6, or WireGuard/SOCKS/HTTP proxy)
 *    and throttles unbounded reads unless fetched in bounded chunks.
 *  - Addon / lossless streams that require custom HTTP headers or local files.
 *
 * Serving `http://<phone-lan-ip>:<port>/c/<token>` from the phone lets the phone
 * fetch upstream with the exact client, headers, proxy/WireGuard route, and
 * bounded `googlevideo` chunking it uses for local playback, while streaming
 * standard HTTP byte ranges (and CORS headers) to the Cast receiver.
 */
class CastRelay(
    private val client: () -> OkHttpClient = { Http.client },
    private val directClient: () -> OkHttpClient = { Http.directClient },
    /** Tests relay to themselves; the phone serves only the local network. */
    private val allowLoopback: Boolean = false,
) {
    data class Target(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val mimeType: String? = null,
        val localFile: File? = null,
    )

    private val targets = object : LinkedHashMap<String, Target>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Target>?) = size > MAX_TARGETS
    }
    private val random = SecureRandom()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "laya-cast-relay").apply { isDaemon = true } }
    @Volatile private var server: ServerSocket? = null

    /** The relay's address for [url], as [host] (this phone on the receiver's network) is reached; null if it can't listen. */
    fun urlFor(
        url: String,
        host: String,
        headers: Map<String, String> = emptyMap(),
        mimeType: String? = null,
        localFile: File? = null,
    ): String? {
        val port = listen() ?: return null
        val mergedHeaders = if (localFile != null) {
            emptyMap()
        } else {
            val auto = StreamResolver.mediaHeadersFor(url)
            if (headers.isEmpty()) auto else auto + headers
        }
        val target = Target(url = url, headers = mergedHeaders, mimeType = mimeType, localFile = localFile)
        val token = synchronized(targets) {
            targets.entries.firstOrNull { it.value == target }?.key
                ?: ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }.also { targets[it] = target }
        }
        return "http://$host:$port/c/$token"
    }

    @Synchronized
    private fun listen(): Int? {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val socket = try { ServerSocket(0, 32) } catch (_: IOException) { return null }
        server = socket
        Thread({
            while (!socket.isClosed) {
                val connection = try { socket.accept() } catch (_: IOException) { break }
                pool.execute { runCatching { serve(connection) } }
            }
        }, "laya-cast-relay-accept").apply { isDaemon = true }.start()
        return socket.localPort
    }

    private fun serve(connection: Socket) = connection.use { socket ->
        socket.soTimeout = 30_000
        socket.tcpNoDelay = true
        val out = socket.getOutputStream()
        val remote = socket.inetAddress
        if (!(remote.isSiteLocalAddress || remote.isLinkLocalAddress || (allowLoopback && remote.isLoopbackAddress))) {
            return@use respond(out, 403, "Forbidden")
        }
        val input = BufferedInputStream(socket.getInputStream())
        val request = readLine(input)?.split(' ') ?: return@use
        if (request.size < 2) return@use respond(out, 400, "Bad Request")
        val method = request[0].uppercase()
        var rangeHeader: String? = null
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Range", ignoreCase = true)) {
                rangeHeader = line.substring(colon + 1).trim()
            }
        }
        if (method == "OPTIONS") {
            out.write(
                (
                    "HTTP/1.1 204 No Content\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                        "Access-Control-Allow-Headers: Range, Content-Type\r\n" +
                        "Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Type\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.ISO_8859_1),
            )
            out.flush()
            return@use
        }
        if (method != "GET" && method != "HEAD") return@use respond(out, 405, "Method Not Allowed")
        val token = request[1].substringBefore('?').removePrefix("/c/")
        val target = synchronized(targets) { targets[token] } ?: return@use respond(out, 404, "Not Found")

        target.localFile?.let { file ->
            return@use serveLocalFile(out, method, file, target.mimeType ?: "audio/mp4", rangeHeader)
        }

        val clen = queryParam(target.url, "clen")?.toLongOrNull()?.takeIf { it > 0L }
        if (clen != null && isYouTubeMediaUrl(target.url)) {
            return@use serveChunkedYouTube(out, method, target, clen, rangeHeader)
        }

        val httpClient = selectClient(target.url)
        val upstream = Request.Builder()
            .url(target.url)
            .method(method, null)
            .apply {
                target.headers.forEach { (k, v) -> if (!k.equals("Range", ignoreCase = true)) header(k, v) }
                header("Accept-Encoding", "identity")
                rangeHeader?.let { header("Range", it) }
            }
            .build()
        httpClient.newCall(upstream).execute().use { response ->
            val head = StringBuilder("HTTP/1.1 ${response.code} ${response.message.ifBlank { "OK" }}\r\n")
            val contentType = response.header("Content-Type") ?: target.mimeType
            if (contentType != null) head.append("Content-Type: $contentType\r\n")
            for (name in PASSED_HEADERS) {
                if (name.equals("Content-Type", ignoreCase = true)) continue
                response.header(name)?.let { head.append("$name: $it\r\n") }
            }
            if (response.header("Accept-Ranges") == null) head.append("Accept-Ranges: bytes\r\n")
            appendCorsAndClose(head)
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (method == "GET") response.body.byteStream().copyTo(out, 64 * 1024)
            out.flush()
        }
    }

    private fun serveLocalFile(
        out: OutputStream,
        method: String,
        file: File,
        mimeType: String,
        rangeHeader: String?,
    ) {
        if (!file.isFile) return respond(out, 404, "Not Found")
        val total = file.length()
        if (total <= 0L) return respond(out, 404, "Not Found")
        val range = parseRange(rangeHeader, total)
        if (rangeHeader != null && range == null) {
            out.write(
                (
                    "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$total\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.ISO_8859_1),
            )
            out.flush()
            return
        }
        val start = range?.first ?: 0L
        val end = range?.second ?: (total - 1L)
        val length = end - start + 1L
        val head = StringBuilder(
            if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n",
        )
        head.append("Content-Type: $mimeType\r\n")
        head.append("Content-Length: $length\r\n")
        head.append("Accept-Ranges: bytes\r\n")
        if (range != null) head.append("Content-Range: bytes $start-$end/$total\r\n")
        appendCorsAndClose(head)
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (method == "GET") {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = raf.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
            }
        }
        out.flush()
    }

    /**
     * Streams a `googlevideo.com` progressive file to the Cast receiver using
     * bounded upstream Range chunks (matching [com.music.manychord.playback.ChunkedDataSource]),
     * preventing googlevideo's ~15 KB/s open-ended trickle throttle and 403s.
     */
    private fun serveChunkedYouTube(
        out: OutputStream,
        method: String,
        target: Target,
        total: Long,
        rangeHeader: String?,
    ) {
        val range = parseRange(rangeHeader, total)
        if (rangeHeader != null && range == null) {
            out.write(
                (
                    "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$total\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.ISO_8859_1),
            )
            out.flush()
            return
        }
        val start = range?.first ?: 0L
        val end = range?.second ?: (total - 1L)
        val length = end - start + 1L
        val contentType = target.mimeType ?: queryParam(target.url, "mime") ?: "audio/mp4"
        val chunkSize = minOf(DEFAULT_YOUTUBE_CHUNK_BYTES, PlayerClient.rangeBytesFor(target.url))
        val httpClient = client()

        // Verify the first chunk before committing 200/206 response headers to the receiver.
        val firstEnd = minOf(end, start + chunkSize - 1L)
        val firstReq = Request.Builder()
            .url(target.url)
            .get()
            .apply {
                target.headers.forEach { (k, v) -> if (!k.equals("Range", ignoreCase = true)) header(k, v) }
                header("Accept-Encoding", "identity")
                header("Range", "bytes=$start-$firstEnd")
            }
            .build()

        httpClient.newCall(firstReq).execute().use { firstResp ->
            if (firstResp.code != 200 && firstResp.code != 206) {
                return respond(out, firstResp.code, firstResp.message.ifBlank { "Bad Gateway" })
            }
            val head = StringBuilder(
                if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n",
            )
            head.append("Content-Type: ${firstResp.header("Content-Type") ?: contentType}\r\n")
            head.append("Content-Length: $length\r\n")
            head.append("Accept-Ranges: bytes\r\n")
            if (range != null) head.append("Content-Range: bytes $start-$end/$total\r\n")
            appendCorsAndClose(head)
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (method == "HEAD") {
                out.flush()
                return
            }
            val firstCopied = copyExact(firstResp.body.byteStream(), out, firstEnd - start + 1L)
            if (firstCopied <= 0L) {
                out.flush()
                return
            }
            var cursor = start + firstCopied
            while (cursor <= end) {
                val chunkEnd = minOf(end, cursor + chunkSize - 1L)
                val req = Request.Builder()
                    .url(target.url)
                    .get()
                    .apply {
                        target.headers.forEach { (k, v) -> if (!k.equals("Range", ignoreCase = true)) header(k, v) }
                        header("Accept-Encoding", "identity")
                        header("Range", "bytes=$cursor-$chunkEnd")
                    }
                    .build()
                var copied = 0L
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.code != 200 && resp.code != 206) return
                    copied = copyExact(resp.body.byteStream(), out, chunkEnd - cursor + 1L)
                }
                if (copied <= 0L) break
                cursor += copied
            }
            out.flush()
        }
    }

    private fun copyExact(input: InputStream, out: OutputStream, maxBytes: Long): Long {
        val buf = ByteArray(64 * 1024)
        var left = maxBytes
        var total = 0L
        while (left > 0L) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) break
            out.write(buf, 0, n)
            left -= n
            total += n
        }
        return total
    }

    private fun selectClient(url: String): OkHttpClient {
        if (!isYouTubeMediaUrl(url) && Http.configuredRoute.kind == AppProxyKind.WIREGUARD_LOCAL) {
            return directClient()
        }
        return client()
    }

    private fun appendCorsAndClose(head: StringBuilder) {
        head.append("Access-Control-Allow-Origin: *\r\n")
        head.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Type\r\n")
        head.append("Connection: close\r\n\r\n")
    }

    private fun respond(out: OutputStream, code: Int, reason: String) {
        out.write(
            (
                "HTTP/1.1 $code $reason\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(Charsets.ISO_8859_1),
        )
        out.flush()
    }

    /** One CRLF-ended header line, or null at the end of the stream; capped so a client cannot make it grow. */
    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (line.isEmpty()) null else line.toString()
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            if (line.length >= 8192) throw IOException("header line too long")
            line.append(c.toChar())
        }
    }

    companion object {
        private const val MAX_TARGETS = 64
        private const val DEFAULT_YOUTUBE_CHUNK_BYTES = 2L * 1024L * 1024L
        private val PASSED_HEADERS = listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges")

        private fun isYouTubeMediaUrl(url: String): Boolean {
            val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
            return host == "googlevideo.com" || host.endsWith(".googlevideo.com") ||
                host == "gvt1.com" || host.endsWith(".gvt1.com")
        }

        private fun queryParam(url: String, key: String): String? {
            val query = url.substringAfter('?', "")
            if (query.isEmpty()) return null
            for (part in query.split('&')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                if (part.substring(0, eq) == key) {
                    return runCatching { java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8") }
                        .getOrDefault(part.substring(eq + 1))
                }
            }
            return null
        }

        internal fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
            val raw = header?.trim() ?: return null
            if (!raw.startsWith("bytes=", ignoreCase = true)) return null
            val spec = raw.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val left = spec.substring(0, dash).trim()
            val right = spec.substring(dash + 1).trim()
            return if (left.isEmpty()) {
                val suffix = right.toLongOrNull()?.takeIf { it > 0L } ?: return null
                val start = (total - suffix).coerceAtLeast(0L)
                start to (total - 1L)
            } else {
                val start = left.toLongOrNull() ?: return null
                if (start < 0L || start >= total) return null
                val end = if (right.isEmpty()) total - 1L else (right.toLongOrNull() ?: return null).coerceAtMost(total - 1L)
                if (end < start) return null
                start to end
            }
        }

        /** This phone's IPv4 address on the local network (Wi-Fi first), as a receiver there reaches it. */
        fun lanAddress(): String? {
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
            return interfaces
                .filter { iface ->
                    runCatching {
                        val name = iface.name.lowercase()
                        iface.isUp && !iface.isLoopback && !iface.isPointToPoint &&
                            !name.startsWith("tun") && !name.startsWith("wg") &&
                            !name.startsWith("ppp") && !name.startsWith("rmnet") &&
                            !name.startsWith("ccmni") && !name.startsWith("clat") &&
                            !name.startsWith("dummy")
                    }.getOrDefault(false)
                }
                .sortedBy { iface ->
                    val name = iface.name.lowercase()
                    when {
                        name.startsWith("wlan") || name.startsWith("swlan") -> 0
                        name.startsWith("en") || name.startsWith("eth") -> 1
                        name.startsWith("ap") -> 2
                        else -> 3
                    }
                }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        }
    }
}
