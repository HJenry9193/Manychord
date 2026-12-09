package com.music.manychord.ios

import androidx.compose.runtime.snapshotFlow
import com.music.manychord.data.LikeState
import com.music.manychord.data.YtMusicRepository
import com.music.manychord.data.model.HomeShelf
import com.music.manychord.data.model.LibraryPage
import com.music.manychord.data.model.LikeStatus
import com.music.manychord.data.model.ROW_ART_PX
import com.music.manychord.data.model.ShelfItem
import com.music.manychord.data.model.Song
import com.music.manychord.data.model.UiState
import com.music.manychord.data.model.artworkAt
import com.music.manychord.data.settings.AppSettings
import com.music.manychord.data.settings.IosCustomization
import com.music.manychord.data.sources.SourceRegistry
import com.music.manychord.playback.Karaoke
import com.music.manychord.ui.player.RepeatModes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** One row displayed in an Apple CarPlay `CPListTemplate`. */
class CarPlayItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val artworkUrl: String?,
    val isBrowsable: Boolean,
    val isPlaying: Boolean,
    val isExplicit: Boolean,
)

/** One section inside an Apple CarPlay `CPListTemplate`. */
class CarPlaySection(
    val title: String,
    val items: List<CarPlayItem>,
)

/** State of the buttons rendered on CarPlay's `CPNowPlayingTemplate`. */
class CarPlayNowPlayingState(
    val hasTrack: Boolean,
    val isLiked: Boolean,
    val canLike: Boolean,
    val shuffleEnabled: Boolean,
    /** 0 = OFF, 1 = ALL, 2 = ONE */
    val repeatMode: Int,
    val singEnabled: Boolean,
)

/**
 * Kotlin bridge for Apple CarPlay (`iosApp/iosApp/CarPlaySceneDelegate.swift`).
 *
 * Works both alongside an active iPhone UI and headlessly when the driver connects to CarPlay
 * with their locked iPhone still in their pocket.
 */
object IosCarPlay {
    private var engine: AudioEngine? = null
    private var scope: CoroutineScope = MainScope()

    private var cachedHomeShelves: List<HomeShelf> = emptyList()
    private var cachedLibrary: LibraryPage? = null
    private val trackGroups = HashMap<String, List<Song>>()
    private val collectionSongs = HashMap<String, List<Song>>()

    /** Called on the main queue whenever playback, queue, downloads, or now-playing flags change. */
    var onStateChanged: (() -> Unit)? = null

    internal fun install(audioEngine: AudioEngine, mainScope: CoroutineScope) {
        engine = audioEngine
        scope = mainScope
        val player = IosPlayer.shared(audioEngine)
        mainScope.launch(Dispatchers.Main) {
            combine(
                snapshotFlow { Triple(player.song?.videoId, player.isPlaying, player.queue.size) },
                LikeState.overrides,
                AppSettings.shuffleEnabled,
                AppSettings.repeatMode,
                Karaoke.enabled,
            ) { p, likes, shuf, rep, sing ->
                listOf(p.first, p.second, p.third, likes[p.first], shuf, rep, sing)
            }.distinctUntilChanged().collect {
                onStateChanged?.invoke()
            }
        }
        mainScope.launch(Dispatchers.Main) {
            IosDownloads.savedIds.collect {
                onStateChanged?.invoke()
            }
        }
    }

    private fun player(): IosPlayer? = IosPlayer.instance ?: engine?.let(IosPlayer::shared)

    private fun isKo(): Boolean = IosCustomization.language.value == "ko"

    fun tabTitles(): List<String> = if (isKo()) {
        listOf("홈", "보관함", "다운로드", "대기열")
    } else {
        listOf("Home", "Library", "Downloads", "Queue")
    }

    fun nowPlayingState(): CarPlayNowPlayingState {
        val p = player()
        val song = p?.song
        val signedIn = IosAuth.signedIn.value
        val downloaded = IosDownloads.savedIds.value
        val canLike = signedIn && song != null && song.localUri == null &&
            song.videoId !in downloaded && SourceRegistry.parseTrackKey(song.videoId) == null
        val isLiked = song != null && LikeState.overrides.value[song.videoId] == LikeStatus.LIKE
        val rep = when (AppSettings.repeatMode.value) {
            RepeatModes.ALL -> 1
            RepeatModes.ONE -> 2
            else -> 0
        }
        return CarPlayNowPlayingState(
            hasTrack = song != null,
            isLiked = isLiked,
            canLike = canLike,
            shuffleEnabled = AppSettings.shuffleEnabled.value,
            repeatMode = rep,
            singEnabled = Karaoke.enabled.value,
        )
    }

    // ---- Tab 1: Home & Quick Actions ----

    fun loadHome(forceRefresh: Boolean, done: (List<CarPlaySection>) -> Unit) {
        scope.launch(Dispatchers.Main) {
            if (forceRefresh || cachedHomeShelves.isEmpty()) {
                val recents = if (IosAuth.signedIn.value) {
                    YtMusicRepository.homeRecentlyPlayed().getOrNull()
                } else {
                    null
                }
                val feed = YtMusicRepository.home().getOrNull()?.shelves.orEmpty()
                val merged = buildList {
                    if (recents != null && recents.items.isNotEmpty()) add(recents)
                    addAll(feed)
                }
                if (merged.isNotEmpty()) cachedHomeShelves = merged
            }
            done(buildHomeSections())
        }
    }

    private fun buildHomeSections(): List<CarPlaySection> {
        val ko = isKo()
        val p = player()
        val currentId = p?.song?.videoId
        val sections = ArrayList<CarPlaySection>()

        val quickItems = ArrayList<CarPlayItem>()
        p?.song?.let { cur ->
            quickItems += CarPlayItem(
                id = "action:resume",
                title = if (ko) "이어서 재생" else "Resume Playing",
                subtitle = "${cur.title} · ${cur.artist}",
                artworkUrl = cur.artworkAt(ROW_ART_PX) ?: cur.thumbnailUrl,
                isBrowsable = false,
                isPlaying = p.isPlaying,
                isExplicit = cur.isExplicit == true,
            )
        }
        val downloads = downloadedSongs()
        if (downloads.isNotEmpty()) {
            quickItems += CarPlayItem(
                id = "action:shuffle_downloads",
                title = if (ko) "다운로드한 곡 셔플 재생" else "Shuffle Downloaded Songs",
                subtitle = if (ko) "${downloads.size}곡" else "${downloads.size} songs",
                artworkUrl = downloads.firstOrNull()?.thumbnailUrl,
                isBrowsable = false,
                isPlaying = false,
                isExplicit = false,
            )
        }
        if (IosAuth.signedIn.value) {
            quickItems += CarPlayItem(
                id = "action:shuffle_liked",
                title = if (ko) "좋아요 표시한 곡 셔플 재생" else "Shuffle Liked Songs",
                subtitle = "Manychord",
                artworkUrl = cachedLibrary?.likedSongs?.firstOrNull()?.let { it.artworkAt(ROW_ART_PX) ?: it.thumbnailUrl },
                isBrowsable = false,
                isPlaying = false,
                isExplicit = false,
            )
        }
        if (quickItems.isNotEmpty()) {
            sections += CarPlaySection(if (ko) "빠른 실행" else "Quick Start", quickItems)
        }

        cachedHomeShelves.take(6).forEachIndexed { sIdx, shelf ->
            val groupKey = "home_$sIdx"
            val songGroup = shelf.items.mapNotNull { it.toSongOrNull() }
            if (songGroup.isNotEmpty()) trackGroups[groupKey] = songGroup

            val rows = shelf.items.take(12).mapNotNull { item ->
                shelfItemToCarPlay(item, groupKey, currentId)
            }
            if (rows.isNotEmpty()) {
                sections += CarPlaySection(shelf.title, rows)
            }
        }
        return sections
    }

    // ---- Tab 2: Library & Playlists ----

    fun loadLibrary(forceRefresh: Boolean, done: (List<CarPlaySection>) -> Unit) {
        scope.launch(Dispatchers.Main) {
            if (IosAuth.signedIn.value && (forceRefresh || cachedLibrary == null)) {
                YtMusicRepository.library().getOrNull()?.let { cachedLibrary = it }
            }
            done(buildLibrarySections())
        }
    }

    private fun buildLibrarySections(): List<CarPlaySection> {
        val ko = isKo()
        val lib = cachedLibrary
        val currentId = player()?.song?.videoId
        if (!IosAuth.signedIn.value || lib == null) {
            val offline = loadDownloads()
            return if (offline.isNotEmpty()) {
                listOf(CarPlaySection(if (ko) "오프라인 다운로드" else "Offline Downloads", offline))
            } else {
                emptyList()
            }
        }

        val sections = ArrayList<CarPlaySection>()
        val topCollections = ArrayList<CarPlayItem>()
        if (lib.likedSongs.isNotEmpty()) {
            collectionSongs["local:liked"] = lib.likedSongs
            topCollections += CarPlayItem(
                id = "browse:local:liked",
                title = if (ko) "좋아요 표시한 곡" else "Liked Music",
                subtitle = if (ko) "${lib.likedSongs.size}곡" else "${lib.likedSongs.size} songs",
                artworkUrl = lib.likedSongs.firstOrNull()?.let { it.artworkAt(ROW_ART_PX) ?: it.thumbnailUrl },
                isBrowsable = true,
                isPlaying = false,
                isExplicit = false,
            )
        }
        if (lib.librarySongs.isNotEmpty()) {
            collectionSongs["local:library_songs"] = lib.librarySongs
            topCollections += CarPlayItem(
                id = "browse:local:library_songs",
                title = if (ko) "보관함 곡" else "Library Songs",
                subtitle = if (ko) "${lib.librarySongs.size}곡" else "${lib.librarySongs.size} songs",
                artworkUrl = lib.librarySongs.firstOrNull()?.let { it.artworkAt(ROW_ART_PX) ?: it.thumbnailUrl },
                isBrowsable = true,
                isPlaying = false,
                isExplicit = false,
            )
        }
        if (topCollections.isNotEmpty()) {
            sections += CarPlaySection(if (ko) "내 음악" else "My Music", topCollections)
        }

        lib.shelves.take(5).forEachIndexed { idx, shelf ->
            val groupKey = "lib_$idx"
            val songGroup = shelf.items.mapNotNull { it.toSongOrNull() }
            if (songGroup.isNotEmpty()) trackGroups[groupKey] = songGroup
            val rows = shelf.items.take(24).mapNotNull { item ->
                shelfItemToCarPlay(item, groupKey, currentId)
            }
            if (rows.isNotEmpty()) {
                sections += CarPlaySection(shelf.title, rows)
            }
        }
        return sections
    }

    fun loadCollection(browseId: String, done: (List<CarPlayItem>) -> Unit) {
        scope.launch(Dispatchers.Main) {
            val songs: List<Song> = when {
                browseId == "local:liked" -> cachedLibrary?.likedSongs
                    ?: YtMusicRepository.library().getOrNull()?.also { cachedLibrary = it }?.likedSongs.orEmpty()
                browseId == "local:library_songs" -> cachedLibrary?.librarySongs
                    ?: YtMusicRepository.library().getOrNull()?.also { cachedLibrary = it }?.librarySongs.orEmpty()
                browseId.startsWith("UC") -> YtMusicRepository.artistPage(browseId).getOrNull()?.songs.orEmpty()
                else -> YtMusicRepository.browseSongs(browseId).getOrNull()?.songs.orEmpty()
            }
            collectionSongs[browseId] = songs
            val currentId = player()?.song?.videoId
            val ko = isKo()
            val items = ArrayList<CarPlayItem>(songs.size + 1)
            if (songs.size > 1) {
                items += CarPlayItem(
                    id = "shuffle_col:$browseId",
                    title = if (ko) "셔플 재생" else "Shuffle Play",
                    subtitle = if (ko) "${songs.size}곡" else "${songs.size} songs",
                    artworkUrl = songs.firstOrNull()?.let { it.artworkAt(ROW_ART_PX) ?: it.thumbnailUrl },
                    isBrowsable = false,
                    isPlaying = false,
                    isExplicit = false,
                )
            }
            songs.forEachIndexed { index, s ->
                items += CarPlayItem(
                    id = "col:$browseId:$index",
                    title = s.title,
                    subtitle = listOfNotNull(s.artist.takeIf { it.isNotBlank() }, s.durationText).joinToString(" · "),
                    artworkUrl = s.artworkAt(ROW_ART_PX) ?: s.thumbnailUrl,
                    isBrowsable = false,
                    isPlaying = s.videoId == currentId,
                    isExplicit = s.isExplicit == true,
                )
            }
            done(items)
        }
    }

    // ---- Tab 3: Offline Downloads ----

    private fun downloadedSongs(): List<Song> =
        (IosDownloads.page().songs as? UiState.Success)?.data.orEmpty()

    fun loadDownloads(): List<CarPlayItem> {
        val songs = downloadedSongs()
        if (songs.isEmpty()) return emptyList()
        val ko = isKo()
        val currentId = player()?.song?.videoId
        val items = ArrayList<CarPlayItem>(songs.size + 1)
        if (songs.size > 1) {
            items += CarPlayItem(
                id = "action:shuffle_downloads",
                title = if (ko) "전체 셔플 재생" else "Shuffle All Downloads",
                subtitle = if (ko) "${songs.size}곡 오프라인 저장됨" else "${songs.size} offline songs",
                artworkUrl = songs.firstOrNull()?.thumbnailUrl,
                isBrowsable = false,
                isPlaying = false,
                isExplicit = false,
            )
        }
        songs.forEachIndexed { index, s ->
            items += CarPlayItem(
                id = "dl:$index",
                title = s.title,
                subtitle = listOfNotNull(s.artist.takeIf { it.isNotBlank() }, s.downloadFormat, s.durationText).joinToString(" · "),
                artworkUrl = s.thumbnailUrl,
                isBrowsable = false,
                isPlaying = s.videoId == currentId,
                isExplicit = s.isExplicit == true,
            )
        }
        return items
    }

    // ---- Tab 4: Live Playback Queue ----

    fun loadQueue(): List<CarPlayItem> {
        val p = player() ?: return emptyList()
        val q = p.queue
        val curIdx = p.index
        return q.mapIndexed { idx, s ->
            CarPlayItem(
                id = "queue:$idx",
                title = s.title,
                subtitle = listOfNotNull(s.artist.takeIf { it.isNotBlank() }, s.durationText).joinToString(" · "),
                artworkUrl = s.artworkAt(ROW_ART_PX) ?: s.thumbnailUrl,
                isBrowsable = false,
                isPlaying = idx == curIdx,
                isExplicit = s.isExplicit == true,
            )
        }
    }

    // ---- Item Selection & Now Playing Controls ----

    fun selectItem(itemId: String, done: (Boolean) -> Unit) {
        val p = player() ?: return done(false)
        scope.launch(Dispatchers.Main) {
            when {
                itemId == "action:resume" -> {
                    if (p.song == null) return@launch done(false)
                    if (!p.isPlaying) p.togglePlayPause()
                    done(true)
                }
                itemId == "action:shuffle_downloads" -> {
                    val songs = downloadedSongs().shuffled()
                    if (songs.isEmpty()) return@launch done(false)
                    p.play(songs, 0)
                    done(true)
                }
                itemId == "action:shuffle_liked" -> {
                    val liked = cachedLibrary?.likedSongs
                        ?: YtMusicRepository.library().getOrNull()?.also { cachedLibrary = it }?.likedSongs.orEmpty()
                    if (liked.isEmpty()) return@launch done(false)
                    p.play(liked.shuffled(), 0)
                    done(true)
                }
                itemId.startsWith("group:") -> {
                    val rest = itemId.removePrefix("group:")
                    val key = rest.substringBefore(':')
                    val vid = rest.substringAfter(':')
                    val group = trackGroups[key].orEmpty()
                    val idx = group.indexOfFirst { it.videoId == vid }
                    if (idx >= 0) {
                        p.play(group, idx)
                        done(true)
                    } else {
                        done(false)
                    }
                }
                itemId.startsWith("shuffle_col:") -> {
                    val bid = itemId.removePrefix("shuffle_col:")
                    val songs = collectionSongs[bid].orEmpty().shuffled()
                    if (songs.isEmpty()) return@launch done(false)
                    p.play(songs, 0)
                    done(true)
                }
                itemId.startsWith("col:") -> {
                    val parts = itemId.removePrefix("col:")
                    val idx = parts.substringAfterLast(':').toIntOrNull() ?: return@launch done(false)
                    val bid = parts.substringBeforeLast(':')
                    val songs = collectionSongs[bid].orEmpty()
                    if (idx in songs.indices) {
                        p.play(songs, idx)
                        done(true)
                    } else {
                        done(false)
                    }
                }
                itemId.startsWith("dl:") -> {
                    val idx = itemId.removePrefix("dl:").toIntOrNull() ?: return@launch done(false)
                    val songs = downloadedSongs()
                    if (idx in songs.indices) {
                        p.play(songs, idx)
                        done(true)
                    } else {
                        done(false)
                    }
                }
                itemId.startsWith("queue:") -> {
                    val idx = itemId.removePrefix("queue:").toIntOrNull() ?: return@launch done(false)
                    if (idx in p.queue.indices) {
                        p.jumpTo(idx)
                        done(true)
                    } else {
                        done(false)
                    }
                }
                else -> done(false)
            }
        }
    }

    fun toggleLike() {
        val p = player() ?: return
        val song = p.song ?: return
        if (!nowPlayingState().canLike) return
        val id = song.videoId
        val previous = LikeState.overrides.value[id] ?: LikeStatus.INDIFFERENT
        val next = if (previous == LikeStatus.LIKE) LikeStatus.INDIFFERENT else LikeStatus.LIKE
        LikeState.set(id, next)
        scope.launch {
            val session = IosAuth.sessionVersion.value
            YtMusicRepository.rate(id, next).onSuccess {
                if (next == LikeStatus.LIKE && session == IosAuth.sessionVersion.value) {
                    IosLikedDownloads.liked(song)
                }
            }.onFailure {
                if (session == IosAuth.sessionVersion.value) LikeState.set(id, previous)
            }
        }
    }

    fun toggleShuffle() {
        player()?.setShuffle(!AppSettings.shuffleEnabled.value)
    }

    fun cycleRepeat() {
        player()?.cycleRepeat()
    }

    fun toggleSing() {
        Karaoke.setEnabled(!Karaoke.enabled.value)
    }

    private fun ShelfItem.toSongOrNull(): Song? {
        val vid = videoId?.takeIf { it.isNotBlank() } ?: return null
        return Song(
            videoId = vid,
            title = title,
            artist = subtitle,
            thumbnailUrl = thumbnailUrl,
        )
    }

    private fun shelfItemToCarPlay(item: ShelfItem, groupKey: String, currentVideoId: String?): CarPlayItem? {
        val vid = item.videoId?.takeIf { it.isNotBlank() }
        val bid = item.browseId?.takeIf { it.isNotBlank() }
        return when {
            vid != null -> CarPlayItem(
                id = "group:$groupKey:$vid",
                title = item.title,
                subtitle = item.subtitle,
                artworkUrl = item.thumbnailUrl.artworkAt(ROW_ART_PX) ?: item.thumbnailUrl,
                isBrowsable = false,
                isPlaying = vid == currentVideoId,
                isExplicit = false,
            )
            bid != null -> CarPlayItem(
                id = "browse:$bid",
                title = item.title,
                subtitle = item.subtitle,
                artworkUrl = item.thumbnailUrl.artworkAt(ROW_ART_PX) ?: item.thumbnailUrl,
                isBrowsable = true,
                isPlaying = false,
                isExplicit = false,
            )
            else -> null
        }
    }
}
