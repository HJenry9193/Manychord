package com.music.manychord.playback

import com.music.manychord.data.YtMusicRepository
import com.music.manychord.data.model.SearchFilter
import com.music.manychord.data.model.SearchResult
import com.music.manychord.data.model.Song
import com.music.manychord.data.sources.SourceRegistry
import com.music.manychord.data.sources.TrackMatcher

/**
 * Finds the YouTube id that should seed AutoPlay for a song. Module tracks do not
 * carry YouTube ids, so they are matched on YouTube before the radio request.
 */
suspend fun youtubeSeedFor(song: Song): String? {
    if (SourceRegistry.parseTrackKey(song.videoId) == null) return song.videoId
    val target = TrackMatcher.targetOf(song)
    val query = TrackMatcher.queries(target).firstOrNull() ?: return null
    return YtMusicRepository.search(query, SearchFilter.SONGS)
        .getOrNull()
        ?.filterIsInstance<SearchResult.Track>()
        ?.map { it.song }
        ?.let { TrackMatcher.best(it, target) }
        ?.videoId
}
