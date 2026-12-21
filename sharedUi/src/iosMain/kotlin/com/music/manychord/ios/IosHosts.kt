package com.music.manychord.ios

import com.music.manychord.data.settings.VideoScale
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import com.music.manychord.data.canvas.CanvasArtwork
import com.music.manychord.data.canvas.CanvasRepository
import com.music.manychord.data.lyrics.LyricLine
import com.music.manychord.data.lyrics.LyricsTranslation
import com.music.manychord.data.model.Song
import com.music.manychord.data.model.durationMillis
import com.music.manychord.data.settings.AppSettings
import com.music.manychord.data.settings.LastPlayerScreen
import com.music.manychord.data.settings.LibraryViewType
import com.music.manychord.ui.AppUiHost
import com.music.manychord.ui.player.AudioOutputDevice
import com.music.manychord.ui.player.CanvasVideoSpec
import com.music.manychord.ui.player.LyricsRomanizationResult
import com.music.manychord.ui.player.LyricsTranslationResult
import com.music.manychord.ui.player.OutputFormatUi
import com.music.manychord.ui.player.PlayerHost
import com.music.manychord.ui.player.PlayerSettingsSource
import com.music.manychord.ui.player.SystemVolume
import com.music.manychord.ui.screens.SettingsHost
import com.music.manychord.sharedui.resources.Res
import com.music.manychord.sharedui.resources.image_cache_cleared
import com.music.manychord.sharedui.resources.song_cache_cleared
import dev.chrisbanes.haze.HazeState
import platform.Foundation.NSBundle
import platform.UIKit.UIDevice
import platform.UIKit.UIUserInterfaceIdiomPad
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Everything not overridden is hidden on iOS; Phase 5/6 fill in accounts, Listen Together, downloads. */
internal object IosSettingsHost : SettingsHost {
    @Composable
    override fun appLanguageName(): String {
        val tag = com.music.manychord.data.settings.IosCustomization.language.collectAsState().value
        return iosLanguageDisplayName(tag)
    }
    override val hasEngineOptions = false // the AVPlayer engine has none of these yet
    override val hasCrossfade = true
    override val hasAutomix = true
    override val hasLiquidGlassOption = false
    override val hasLiveActivityLyrics = true
    override val party = IosParty.info
    override val hasDownloads = true
    override val hasExportDownloads = false // no shared Music folder on iOS; downloads stay in the app
    override val hasSongCache = true
    override val hasCacheFolder = false
    override val musicVideoInMiniPlayer = true
    override val hasQualityOptions = true // the Wi-Fi / mobile-data ceilings decide whether addons are asked
    override val appUpdateRow: (@Composable () -> Unit) = { IosUpdateRow() }
    @Composable
    override fun hasAppUpdate(): Boolean = IosUpdateChecker.available.collectAsState().value != null
    override val appIconRow: (@Composable () -> Unit)?
        get() = if (IosAppIcon.supported) ({ IosAppIconPicker() }) else null
    @Composable
    override fun rememberBackup(onExported: (String) -> Unit, onImported: (String) -> Unit) =
        rememberIosBackup(onExported, onImported)
    override fun clearSongCache() {
        IosSongCache.clear()
        kotlinx.coroutines.MainScope().launch {
            val msg = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                org.jetbrains.compose.resources.getString(Res.string.song_cache_cleared)
            }
            IosPlayerHost.showMessage(msg)
        }
    }
    override fun clearImageCache() {
        kotlinx.coroutines.MainScope().launch {
            IosCacheCleaner.clearImageCache()
            val msg = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                org.jetbrains.compose.resources.getString(Res.string.image_cache_cleared)
            }
            IosPlayerHost.showMessage(msg)
        }
    }

    override val batchDownloadMissingLyrics: (suspend (onProgress: (done: Int, total: Int) -> Unit) -> Pair<Int, Int>)
        get() = { onProgress ->
            val songs = (IosDownloads.page().songs as? com.music.manychord.data.model.UiState.Success)?.data.orEmpty()
            if (songs.isEmpty()) {
                0 to 0
            } else {
                var fetched = 0
                val total = songs.size
                val sources = AppSettings.lyricsSources.value
                val order = AppSettings.lyricsSourceOrder.value
                val wordFirst = AppSettings.prioritizeSyllableSync.value
                val autoTranslate = AppSettings.lyricsAutoTranslate.value
                val autoRomanize = AppSettings.lyricsAutoRomanize.value
                val targetLang = AppSettings.translationLanguage.value.ifBlank {
                    com.music.manychord.data.settings.IosCustomization.language.value
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    songs.forEachIndexed { index, song ->
                        onProgress(index + 1, total)
                        val result = runCatching {
                            com.music.manychord.data.lyrics.LyricsRepository.lyrics(
                                videoId = song.videoId,
                                title = song.title,
                                artist = song.artist,
                                durationMs = song.durationMillis(),
                                album = song.albumName,
                                sources = sources,
                                order = order,
                                prioritizeSyllableSync = wordFirst,
                            )
                        }.getOrNull()
                        if (result != null && result.lines.any { it.text.isNotBlank() }) {
                            fetched++
                            if (autoTranslate) {
                                runCatching {
                                    LyricsTranslation.translate(
                                        trackId = song.videoId,
                                        lines = result.lines,
                                        targetLanguageTag = targetLang,
                                        title = song.title,
                                        artist = song.artist,
                                        durationMs = song.durationMillis(),
                                    )
                                }
                            }
                            if (autoRomanize) {
                                runCatching {
                                    LyricsTranslation.romanize(
                                        trackId = song.videoId,
                                        lines = result.lines,
                                        targetLanguageTag = targetLang,
                                    )
                                }
                            }
                        }
                    }
                }
                fetched to total
            }
        }
    @Composable
    override fun versionName() =
        NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "1.0.50"
}

internal object IosAppUiHost : AppUiHost {
    override val swipeToPlayNext = AppSettings.swipeToPlayNext
    override val homeRecentsViewType = AppSettings.homeRecentsViewType
    override fun setHomeRecentsViewType(value: LibraryViewType) = AppSettings.setHomeRecentsViewType(value)
    override val pinnedPlaylists = AppSettings.pinnedPlaylists
    override val librarySort = AppSettings.librarySort

    @Composable
    override fun downloadedIds(): Set<String> = IosDownloads.savedIds.collectAsState().value
}

internal object IosPlayerHost : PlayerHost {
    override val settings: PlayerSettingsSource = IosPlayerSettings

    // Apple Music's low footer: keep 24pt of a 34pt home-indicator inset,
    // with the route name tucked directly beneath the output button.
    override val portraitBottomPadding = 0.dp
    override val portraitBottomInsetOverlap = 10.dp
    override val outputCaptionGap = 0.dp
    override val prominentOutputCaption = true
    override val portraitArtworkTopReserve = 26.dp
    override val outputCaptionAlignment = Alignment.Center
    // Use available window space, including an unfolded phone, rather than the device name.
    override val supportsExpandedPlayerLayout = true
    override val isExpandedPhone: Boolean get() = IosExpandedPhone.insets.value.active
    override val isUnfoldedPhone: Boolean get() = IosExpandedPhone.insets.value.let { it.active && it.unfolded }
    override val hasNativeOutputGlyph = true
    override val isIPad: Boolean get() = UIDevice.currentDevice.userInterfaceIdiom == UIUserInterfaceIdiomPad

    @Composable
    override fun OutputGlyph(modifier: Modifier) = IosOutputGlyph(modifier)

    @Composable
    override fun QueueSelectionActions(queue: List<com.music.manychord.data.model.Song>, currentIndex: Int, locked: Boolean) = IosQueueSelection(queue, currentIndex, locked)


    override fun cachedCanvas(song: Song): CanvasArtwork? = CanvasRepository.cached(song)
    override suspend fun canvasFor(song: Song): CanvasArtwork? = CanvasRepository.canvasFor(song)

    @Composable
    override fun CanvasVideo(spec: CanvasVideoSpec, modifier: Modifier) = IosCanvasVideo(spec, modifier)

    override val musicVideoSupported: Boolean get() = true

    @Composable
    override fun MusicVideo(videoId: String, scale: VideoScale, onRenderedChanged: (Boolean) -> Unit, modifier: Modifier) =
        IosMusicVideoSurface(videoId, scale, onRenderedChanged, modifier)

    @Composable
    override fun MiniPlayerVideo(videoId: String, modifier: Modifier) {
        if (AppSettings.miniPlayerVideo.collectAsState().value) IosMusicVideoSurface(videoId, scale = VideoScale.FIT_SCREEN, onRenderedChanged = {}, modifier, mini = true)
    }

    override val pictureInPicture: (() -> Unit)? =
        if (IosMusicVideo.pictureInPictureSupported) IosMusicVideo::enterPictureInPicture else null

    // Skia records a layer drawn into another by value: a new frame alone doesn't reach the sleeve.
    override val musicVideoFrames get() = IosMusicVideo.frame

    override val musicVideoAspect get() = IosMusicVideo.aspect
    override val musicVideoQuality get() = IosMusicVideo.quality
    override fun setMusicVideoQuality(height: Int?) = IosMusicVideo.setQuality(height)

    @Composable
    override fun rememberRemoteArtworkUrl(song: Song?): String? = song?.thumbnailUrl

    override val volume = IosVolume

    @Composable
    override fun rememberAudioOutputs(): List<AudioOutputDevice> = rememberCurrentOutputs()

    @Composable
    override fun rememberOutputPicker(onOpen: () -> Unit): () -> Unit = onOpen

    // iOS cannot switch routes itself or list idle ones: the sheet's "Bluetooth & AirPlay" row hosts the system picker.
    override fun selectAudioOutput(id: Int?) {}
    override val hasRoutePicker = true

    @Composable
    override fun RoutePickerOverlay(modifier: Modifier) = IosRoutePicker(modifier)
    override val outputFormat = MutableStateFlow(OutputFormatUi())
    override val party = IosParty.ui
    override val castState = IosCast.ui

    @Composable
    override fun CastDialog(hazeState: HazeState, onDismiss: () -> Unit) = IosCastDialog(hazeState, onDismiss)

    override val lyricsShareAvailable: Boolean get() = true

    @Composable
    override fun LyricsShareSheet(hazeState: HazeState, request: com.music.manychord.ui.player.LyricsShareRequest, onDismiss: () -> Unit) =
        com.music.manychord.ui.player.LyricsShareSheetContent(hazeState, request, onDismiss)

    override suspend fun translateLyrics(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
        title: String,
        artist: String,
        durationMs: Long,
    ) =
        when (val result = LyricsTranslation.translate(trackId, lines, targetLanguageTag, title, artist, durationMs)) {
            is LyricsTranslation.Result.Translated -> LyricsTranslationResult.Translated(result.lines)
            is LyricsTranslation.Result.SameLanguage -> LyricsTranslationResult.SameLanguage(result.language)
            LyricsTranslation.Result.Unavailable -> LyricsTranslationResult.Unavailable
        }

    override suspend fun romanizeLyrics(trackId: String, lines: List<LyricLine>, targetLanguageTag: String) =
        when (val result = LyricsTranslation.romanize(trackId, lines, targetLanguageTag)) {
            is LyricsTranslation.RomanizationResult.Romanized -> LyricsRomanizationResult.Romanized(result.lines)
            LyricsTranslation.RomanizationResult.AlreadyRomanized -> LyricsRomanizationResult.AlreadyRomanized
            LyricsTranslation.RomanizationResult.Unavailable -> LyricsRomanizationResult.Unavailable
        }

    /** The newest notice, shown by [LayaIosApp] as a snackbar. */
    val messages = MutableStateFlow<String?>(null)
    override fun showMessage(message: String) { messages.value = message }
    override fun addToQueue(song: Song) { IosPlayer.instance?.addToQueue(song) }
    override fun restoreToQueue(index: Int, song: Song) { IosPlayer.instance?.restoreToQueue(index, song) }

    @Composable
    override fun AudioPipelineDialog(hazeState: HazeState, isPlaying: Boolean, onDismiss: () -> Unit) = IosAudioPipeline(hazeState, onDismiss)
}

private object IosPlayerSettings : PlayerSettingsSource {
    override val animatedCanvas get() = AppSettings.animatedCanvas // Spotify Canvas only on iOS
    override val audioQualityCellular get() = AppSettings.audioQualityCellular
    override val audioQualityWifi get() = AppSettings.audioQualityWifi
    override val canvasOverCellular get() = AppSettings.canvasOverCellular
    override val fullBleedArtwork get() = AppSettings.fullBleedArtwork
    override val hideSongStatus get() = AppSettings.hideSongStatus
    override val showQueueHistory get() = AppSettings.showQueueHistory
    override val hideVolumeBar get() = AppSettings.hideVolumeBar
    override val hideStatusBar get() = AppSettings.hideStatusBarInPlayer
    override val lastPlayerScreen get() = AppSettings.lastPlayerScreen
    override val legacyMeshGradient get() = AppSettings.legacyMeshGradient
    override val lyricsBlur get() = AppSettings.lyricsBlur
    /** The listener's offset plus the measured shift between the playing cut and YouTube's (see IosPlayer.alignLyrics). */
    override val lyricsOffsetMs: StateFlow<Int> = kotlinx.coroutines.flow.combine(AppSettings.lyricsOffsetMs, IosLyricsAlign.offsetMs) { a, b -> a + b }
        .stateIn(kotlinx.coroutines.MainScope(), kotlinx.coroutines.flow.SharingStarted.Eagerly, AppSettings.lyricsOffsetMs.value)
    override val lyricsSourceOrder get() = AppSettings.lyricsSourceOrder
    override val meteredConnection get() = AppSettings.meteredConnection
    override val preferUsbDac get() = AppSettings.preferUsbDac
    override val prioritizeSpotifyCanvas get() = AppSettings.prioritizeSpotifyCanvas
    override val reduceAnimation get() = AppSettings.reduceAnimation
    override val reduceDynamicBlur get() = AppSettings.reduceDynamicBlur
    override val reverbEnabled get() = AppSettings.reverbEnabled
    override val showNerdStats get() = AppSettings.showNerdStats
    override val smartAnalysis get() = AppSettings.smartAnalysis
    override val smartFadeEnabled get() = AppSettings.smartFadeEnabled
    override val smartMixInProgress get() = AppSettings.smartMixInProgress
    override val smartMixBlend get() = AppSettings.smartMixBlend
    override val smartTransitionWindow get() = AppSettings.smartTransitionWindow
    override val spotifyCanvasAutoHide get() = AppSettings.spotifyCanvasAutoHide
    override val syncedLyrics get() = AppSettings.syncedLyrics
    override val translationLanguage get() = AppSettings.translationLanguage
    override val versionAlignmentInProgress get() = AppSettings.versionAlignmentInProgress

    override fun setLastPlayerScreen(value: LastPlayerScreen) = AppSettings.setLastPlayerScreen(value)
    override fun setLyricsOffsetMs(value: Int) = AppSettings.setLyricsOffsetMs(value - IosLyricsAlign.offsetMs.value)
    override fun setReverbEnabled(value: Boolean) = AppSettings.setReverbEnabled(value)
}
