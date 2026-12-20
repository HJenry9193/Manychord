package com.music.manychord.desktop

import com.music.manychord.data.Http
import com.music.manychord.data.innertube.StreamResolver
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVIOContext
import org.bytedeco.ffmpeg.avformat.Read_packet_Pointer_BytePointer_int
import org.bytedeco.ffmpeg.avformat.Seek_Pointer_long_int
import org.bytedeco.ffmpeg.global.avformat.AVSEEK_SIZE
import org.bytedeco.ffmpeg.global.avformat.avformat_alloc_context
import org.bytedeco.ffmpeg.global.avformat.avio_alloc_context
import org.bytedeco.ffmpeg.global.avformat.avio_context_free
import org.bytedeco.ffmpeg.global.avutil.AVERROR_EOF
import org.bytedeco.ffmpeg.global.avutil.av_free
import org.bytedeco.ffmpeg.global.avutil.av_malloc
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Pointer
import java.io.IOException
import java.util.concurrent.CompletableFuture

/**
 * Reads a remote file in bounded HTTP Range windows rather than as one open-ended request.
 *
 * Uses the shared [Http.client] (OkHttp) rather than `java.net.http.HttpClient` so:
 * 1. Every range request honours `ProxySelector.getDefault()` ([DesktopLoginProxy] / WireGuard VPN),
 *    keeping the playback IP identical to the IP [StreamResolver] / InnerTubeX minted the signed
 *    `googlevideo.com` URL from.
 * 2. Headers restricted by `java.net.http.HttpRequest` (such as `Origin`, required by web/visionOS
 *    YouTube clients) are transmitted intact instead of being silently dropped.
 */
internal class DesktopRangeStream(
    private val url: String,
    private val headers: Map<String, String> = emptyMap(),
    private val windowBytes: Int = DEFAULT_WINDOW,
) {
    private class WindowResult(
        val code: Int,
        val contentRange: String?,
        val body: ByteArray,
    )

    private class PendingWindow(
        val start: Long,
        val call: Call,
        val future: CompletableFuture<WindowResult?>,
    ) {
        fun cancel() {
            call.cancel()
            future.cancel(true)
        }
    }

    /** Total length in bytes, or -1 until the first response has stated one. */
    var length: Long = -1L
        private set

    private var position = 0L
    private var window = ByteArray(0)

    /** Where [window] starts in the file; -1 when nothing is held. */
    private var windowStart = -1L
    private var windowSupportsRanges = false

    /** The window after the one held, already on its way once sequential reading progresses. */
    private var ahead: PendingWindow? = null

    fun position(): Long = position

    fun seek(offset: Long) {
        val clamped = offset.coerceAtLeast(0)
        position = clamped
        val targetStart = clamped - (clamped % windowBytes)
        val pending = ahead
        if (pending != null && pending.start != targetStart && !holds(clamped)) {
            pending.cancel()
            ahead = null
        }
    }

    fun read(into: ByteArray, count: Int): Int {
        if (count <= 0) return 0
        if (length >= 0 && position >= length) return -1
        if (!holds(position) && !fetchWindowFor(position)) return -1
        val offset = (position - windowStart).toInt()
        val available = window.size - offset
        if (available <= 0) return -1
        val taken = minOf(count, available)
        System.arraycopy(window, offset, into, 0, taken)
        position += taken
        // Prefetch the next window once sequential reading passes 25% of the current window
        // (avoids a wasted 512 KB fetch during FFmpeg's initial ftyp -> moov end-of-file probe).
        if (windowSupportsRanges && ahead == null && offset + taken >= maxOf(window.size / 4, 1)) {
            val next = windowStart + window.size
            if (next < length) {
                ahead = enqueueWindow(next)
            }
        }
        return taken
    }

    private fun holds(at: Long): Boolean =
        windowStart >= 0 && at >= windowStart && at < windowStart + window.size

    private fun fetchWindowFor(at: Long): Boolean {
        val start = at - (at % windowBytes)
        val pending = ahead?.takeIf { it.start == start }
        if (pending == null) ahead?.cancel()
        ahead = null
        val response = pending?.let { runCatching { it.future.join() }.getOrNull() }
            ?: executeWindow(start)
            ?: return false
        if (response.code !in 200..299) {
            StreamResolver.onPlaybackRefused(url, response.code)
            return false
        }

        val body = response.body
        val stated = response.contentRange
        windowSupportsRanges = stated != null
        if (stated != null) {
            windowStart = stated.substringAfter("bytes ").substringBefore('-').trim().toLongOrNull() ?: start
            length = stated.substringAfterLast('/').trim().toLongOrNull() ?: length
        } else {
            windowStart = 0
            length = body.size.toLong()
        }
        window = body
        if (length < 0) length = windowStart + body.size
        return body.isNotEmpty()
    }

    private fun buildRequest(start: Long): Request {
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("Range", "bytes=$start-${start + windowBytes - 1}")
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
        headers.forEach { (name, value) ->
            if (!name.equals("Range", ignoreCase = true) && !name.equals("Accept-Encoding", ignoreCase = true)) {
                builder.header(name, value)
            }
        }
        return builder.build()
    }

    private fun executeWindow(start: Long): WindowResult? = runCatching {
        Http.client.newCall(buildRequest(start)).execute().use { res ->
            WindowResult(
                code = res.code,
                contentRange = res.header("Content-Range"),
                body = if (res.code in 200..299) res.body.bytes() else ByteArray(0),
            )
        }
    }.getOrNull()

    private fun enqueueWindow(start: Long): PendingWindow {
        val call = Http.client.newCall(buildRequest(start))
        val future = CompletableFuture<WindowResult?>()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                future.complete(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val parsed = runCatching {
                    response.use { res ->
                        WindowResult(
                            code = res.code,
                            contentRange = res.header("Content-Range"),
                            body = if (res.code in 200..299) res.body.bytes() else ByteArray(0),
                        )
                    }
                }.getOrNull()
                future.complete(parsed)
            }
        })
        return PendingWindow(start, call, future)
    }

    fun close() {
        ahead?.cancel()
        ahead = null
    }

    private companion object {
        const val DEFAULT_WINDOW = 512 * 1024
    }
}

/**
 * FFmpeg reading through [DesktopRangeStream] rather than its own HTTP client.
 */
internal class DesktopRangeIo(url: String, headers: Map<String, String>, windowBytes: Int? = null) {
    private val source = if (windowBytes != null) DesktopRangeStream(url, headers, windowBytes) else DesktopRangeStream(url, headers)
    private val scratch = ByteArray(IO_BUFFER_BYTES)
    private var read: Read_packet_Pointer_BytePointer_int? = object : Read_packet_Pointer_BytePointer_int() {
        override fun call(opaque: Pointer?, buffer: BytePointer?, size: Int): Int {
            if (buffer == null) return AVERROR_EOF
            val taken = source.read(scratch, minOf(size, scratch.size))
            if (taken <= 0) return AVERROR_EOF
            buffer.put(scratch, 0, taken)
            return taken
        }
    }
    private var seek: Seek_Pointer_long_int? = object : Seek_Pointer_long_int() {
        override fun call(opaque: Pointer?, offset: Long, whence: Int): Long {
            if (whence == AVSEEK_SIZE) return source.length
            val target = when (whence) {
                SEEK_CUR -> source.position() + offset
                SEEK_END -> source.length + offset
                else -> offset
            }
            source.seek(target)
            return target
        }
    }
    private var avio: AVIOContext? = avio_alloc_context(
        BytePointer(av_malloc(IO_BUFFER_BYTES.toLong())), IO_BUFFER_BYTES, 0, null, read, null, seek,
    )

    val context: AVFormatContext = avformat_alloc_context().also { it.pb(avio) }

    fun close() {
        source.close()
        avio?.let {
            av_free(it.buffer())
            it.buffer(null as BytePointer?)
            avio_context_free(it)
        }
        avio = null
        read?.deallocate()
        seek?.deallocate()
        read = null
        seek = null
    }

    private companion object {
        const val IO_BUFFER_BYTES = 64 * 1024
        const val SEEK_CUR = 1
        const val SEEK_END = 2
    }
}
