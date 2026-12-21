package com.music.manychord.data.lyrics

import com.music.manychord.data.innertube.Innertube
import com.music.manychord.data.innertube.englishTrackMetadata
import com.music.manychord.platform.ioDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Multiplatform lyrics lookup coordinator across all 18 providers, shared across Android,
 * Desktop JVM, and iOS (`commonMain`).
 */
object LyricsRepository {

    data class Result(val source: LyricsSource, val lines: List<LyricLine>)

    data class TrackMeta(val title: String, val artist: String, val durationMs: Long)

    fun trackFor(videoId: String): TrackMeta? = synchronized(storeLock) {
        tracks.remove(videoId)?.also { tracks[videoId] = it }
    }

    fun isrcFor(videoId: String): String? = synchronized(storeLock) {
        isrcs.remove(videoId)?.also { isrcs[videoId] = it }
    }

    fun rememberTrack(videoId: String, title: String, artist: String, durationMs: Long) {
        if (videoId.isBlank() || (title.isBlank() && artist.isBlank())) return
        synchronized(storeLock) {
            tracks.remove(videoId)
            tracks[videoId] = TrackMeta(title, artist, durationMs)
            while (tracks.size > REMEMBERED) {
                tracks.remove(tracks.keys.first())
            }
        }
    }

    suspend fun lyrics(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        sources: Set<LyricsSource> = LyricsSource.entries.toSet(),
        order: List<LyricsSource> = LyricsSource.entries,
        prioritizeSyllableSync: Boolean = false,
        isrc: String? = null,
        onSourceStarted: ((LyricsSource) -> Unit)? = null,
        onSourceResult: ((LyricsSource, Result?) -> Unit)? = null,
        onSourceCancelled: ((LyricsSource) -> Unit)? = null,
    ): Result? = coroutineScope {
        val sequence = (order + LyricsSource.offered)
            .distinct()
            .filter { it in sources && !it.hidden }
        if (sequence.isEmpty()) return@coroutineScope null

        val englishMeta = if (videoId.isNotBlank()) {
            withTimeoutOrNull(1_800L) {
                runCatching { Innertube.englishTrackMetadata(videoId) }.getOrNull()
            }
        } else {
            null
        }
        val combinedTitle = combineBilingualMetadata(title, englishMeta?.title)
        val combinedArtist = combineBilingualMetadata(artist, englishMeta?.artist)
        val searchTitle = combinedTitle.forLyricsSearch()
        val searchArtist = combinedArtist.artistForLyricsSearch()
        rememberTrack(videoId, combinedTitle.ifBlank { searchTitle }, combinedArtist.ifBlank { searchArtist }, durationMs)

        val cacheKey = cacheKeyFor(videoId, searchTitle, searchArtist, durationMs, sequence, prioritizeSyllableSync)
        val cachedEntry = getCachedLookup(cacheKey)
        if (cachedEntry != null && onSourceStarted == null && onSourceResult == null) {
            return@coroutineScope cachedEntry.winner
        }
        // Only short-circuit provider-sheet callbacks from cache when every requested source in
        // `sequence` was actually evaluated (normal fast-pick cancels slower providers early).
        if (cachedEntry != null && sequence.all { it in cachedEntry.bySource }) {
            sequence.forEach { src ->
                onSourceStarted?.invoke(src)
                onSourceResult?.invoke(src, cachedEntry.bySource[src])
            }
            return@coroutineScope cachedEntry.winner
        }

        val known = isrc?.takeIf { it.isNotBlank() } ?: isrcFor(videoId)
        val hit = if (known == null) {
            identify(videoId, combinedTitle, combinedArtist, durationMs, album, sequence)
        } else {
            null
        }
        val recording = known ?: hit?.isrc?.takeIf { it.isNotBlank() }
        val documents = SharedDocuments(this)
        val resolvedLock = SynchronizedObject()
        val resolvedBySource = HashMap<LyricsSource, Result>()

        val mxmPrewarmJob = async(ioDispatcher) {
            runCatching { Musixmatch.prewarmCommontrack(combinedTitle, combinedArtist, durationMs, recording) }
        }

        val racing: List<Pair<LyricsSource, Deferred<Result?>>> = sequence.map { source ->
            val startMode = if (source == LyricsSource.GENIUS) {
                kotlinx.coroutines.CoroutineStart.LAZY
            } else {
                kotlinx.coroutines.CoroutineStart.DEFAULT
            }
            source to async(ioDispatcher, start = startMode) {
                onSourceStarted?.invoke(source)
                try {
                    val found = fetch(
                        source,
                        videoId,
                        combinedTitle,
                        combinedArtist,
                        durationMs,
                        album,
                        recording,
                        hit,
                        documents::get,
                    )?.let { result(source, it) }
                    if (found != null) {
                        synchronized(resolvedLock) { resolvedBySource[source] = found }
                    }
                    onSourceResult?.invoke(source, found)
                    found
                } catch (cancelled: CancellationException) {
                    onSourceCancelled?.invoke(source)
                    throw cancelled
                } catch (_: Exception) {
                    onSourceResult?.invoke(source, null)
                    null
                }
            }
        }

        try {
            val winner = pick(racing.map { (source, job) -> source to suspend { job.await() } }, prioritizeSyllableSync)
            if (winner != null) {
                val snapshot = synchronized(resolvedLock) {
                    resolvedBySource[winner.source] = winner
                    resolvedBySource.toMap()
                }
                putCachedLookup(cacheKey, CachedLookup(winner, snapshot))
            }
            winner
        } finally {
            mxmPrewarmJob.cancel()
            racing.forEach { it.second.cancel() }
            documents.cancel()
        }
    }

    internal suspend fun pick(
        racing: List<Pair<LyricsSource, suspend () -> Result?>>,
        prioritizeSyllableSync: Boolean,
    ): Result? {
        var fallback: Result? = null
        for ((source, await) in racing) {
            if (fallback != null && source == LyricsSource.GENIUS) continue
            val found = runCatching { withTimeoutOrNull(8_000L) { await() } }.getOrNull() ?: continue
            if (!prioritizeSyllableSync || found.lines.any { it.isWordSynced }) return found
            if (fallback == null) {
                fallback = found
            }
        }
        return fallback
    }

    private suspend fun fetch(
        source: LyricsSource,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        isrc: String?,
        hit: BiniLyrics.Hit?,
        get: suspend (String) -> String?,
    ): List<LyricLine>? {
        val found = when (source) {
            LyricsSource.LRC_RED -> LrcRed.lyrics(title, artist, durationMs, isrc, get)
            LyricsSource.BETTER_LYRICS -> BetterLyrics.lyrics(title, artist, durationMs, album)
            LyricsSource.BETTER_LYRICS_PORTATO -> BetterLyrics.portato(title, artist, durationMs, album)
            LyricsSource.LYRICS_PLUS -> LyricsPlus.lyrics(title, artist, durationMs, album, isrc)
            LyricsSource.BINI_LYRICS ->
                (hit?.let { BiniLyrics.lyricsFor(it, get) }
                    ?: BiniLyrics.lyrics(title, artist, durationMs, album, isrc, get))
                    ?.also { remember(videoId, it.isrc) }
                    ?.lines
            LyricsSource.SPICY_LYRICS -> SpicyLyrics.lyrics(title, artist, durationMs, album, isrc)
            LyricsSource.UNISON -> Unison.lyrics(title, artist, durationMs, album)
            LyricsSource.SIMP_MUSIC -> SimpMusicLyrics.lyrics(videoId, durationMs)
            LyricsSource.YOUTUBE_TRANSCRIPT -> YouTubeTranscriptLyrics.lyrics(videoId)
            LyricsSource.YOUTUBE_MUSIC -> YouTubeMusicLyrics.lyrics(videoId)
            LyricsSource.LRCLIB -> LrcLib.lyrics(title, artist, durationMs)
            LyricsSource.MUSIXMATCH -> Musixmatch.lyrics(title, artist, durationMs, album)
            LyricsSource.PAXSENIX -> PaxSenix.lyrics(title, artist, durationMs, album)
            LyricsSource.PAXSENIX_SPOTIFY -> PaxSenix.spotifyLyrics(title, artist, durationMs)
            LyricsSource.PAXSENIX_MUSIXMATCH -> PaxSenix.musixmatchLyrics(title, artist, durationMs)
            LyricsSource.KUGOU -> KuGou.lyrics(title, artist, durationMs, album)
            LyricsSource.MEGALOBIZ -> Megalobiz.lyrics(title, artist)
            LyricsSource.GENIUS -> Genius.lyrics(title, artist)
        }
        return found?.takeUnless(KuGou::isInstrumentalNotice)
    }

    private fun result(source: LyricsSource, lines: List<LyricLine>) =
        Result(source, lines.withBackgroundVocals())

    private const val IDENTIFY_TIMEOUT_MS = 2_500L

    private suspend fun identify(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sequence: List<LyricsSource>,
    ): BiniLyrics.Hit? {
        if (LyricsSource.BINI_LYRICS !in sequence) return null
        val hit = withTimeoutOrNull(IDENTIFY_TIMEOUT_MS) {
            runCatching { BiniLyrics.identify(title, artist, durationMs, album) }.getOrNull()
        }
        if (hit == null) return null
        remember(videoId, hit.isrc)
        return hit
    }

    private const val REMEMBERED = 100
    private val storeLock = SynchronizedObject()
    private val isrcs = LinkedHashMap<String, String>()
    private val tracks = LinkedHashMap<String, TrackMeta>()

    private data class CachedLookup(
        val winner: Result,
        val bySource: Map<LyricsSource, Result>,
    )

    private const val MAX_CACHED_RESULTS = 24
    private val resultsCache = LinkedHashMap<String, CachedLookup>()

    private fun getCachedLookup(key: String): CachedLookup? = synchronized(storeLock) {
        resultsCache.remove(key)?.also { resultsCache[key] = it }
    }

    private fun putCachedLookup(key: String, value: CachedLookup) = synchronized(storeLock) {
        resultsCache.remove(key)
        resultsCache[key] = value
        while (resultsCache.size > MAX_CACHED_RESULTS) {
            resultsCache.remove(resultsCache.keys.first())
        }
    }

    private fun cacheKeyFor(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        sequence: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
    ): String = buildString {
        append(videoId.ifBlank { "$title|$artist" })
        append('|')
        append(if (durationMs > 0L) durationMs / 1000L else 0L)
        append('|')
        append(prioritizeSyllableSync)
        append('|')
        sequence.forEach { append(it.name).append(',') }
    }

    private fun remember(videoId: String, isrc: String?) {
        if (isrc.isNullOrBlank() || videoId.isEmpty()) return
        synchronized(storeLock) {
            isrcs.remove(videoId)
            isrcs[videoId] = isrc
            while (isrcs.size > REMEMBERED) {
                isrcs.remove(isrcs.keys.first())
            }
        }
    }

    private class SharedDocuments(private val scope: CoroutineScope) {
        private val lock = SynchronizedObject()
        private val inFlight = HashMap<String, Deferred<String?>>()

        suspend fun get(url: String): String? =
            synchronized(lock) { inFlight.getOrPut(url) { scope.async(ioDispatcher) { lyricsGet(url) } } }.await()

        fun cancel() = synchronized(lock) { inFlight.values.toList() }.forEach { it.cancel() }
    }
}
