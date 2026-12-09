package com.music.manychord.ui.player

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PhoneIphone
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.music.manychord.R
import com.music.manychord.data.canvas.CanvasRepository
import com.music.manychord.data.settings.AppSettings
import com.music.manychord.ui.androidText
import com.music.manychord.ui.haptics.Haptic
import com.music.manychord.ui.haptics.rememberHaptics
import com.music.manychord.ui.player.share.exportLyricsVideo
import com.music.manychord.ui.player.share.lyricsCardPainter
import com.music.manychord.ui.player.share.renderLyricsShareCard
import com.music.manychord.ui.player.share.saveVideoToGallery
import com.music.manychord.ui.player.share.shareVideoIntent
import com.music.manychord.ui.replay.ShareAction
import com.music.manychord.ui.replay.cacheForSharing
import com.music.manychord.ui.replay.saveToGallery
import com.music.manychord.ui.replay.sendIntent
import dev.chrisbanes.haze.HazeState
import java.io.File
import kotlinx.coroutines.launch

@Composable
internal fun AndroidLyricsShareSheet(
    hazeState: HazeState,
    request: LyricsShareRequest,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    val showLogo by AppSettings.lyricsCardLogo.collectAsState()

    var image by remember(request) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(request) { mutableStateOf(false) }
    var saved by remember(request) { mutableStateOf(false) }
    var story by remember(request) { mutableStateOf(false) }
    var asVideo by remember(request) { mutableStateOf(request.lines.any { it.startMs != null && it.endMs != null }) }
    var renderingVideo by remember(request) { mutableStateOf(false) }

    LaunchedEffect(request, story, showLogo) {
        image = null
        failed = false
        saved = false
        image = runCatching { renderLyricsShareCard(context, request, story, showLogo = showLogo) }
            .onFailure { failed = true }
            .getOrNull()
    }

    suspend fun buildVideo(): File? {
        val clip = runCatching { CanvasRepository.cached(request.song) ?: CanvasRepository.canvasFor(request.song) }.getOrNull()
        val painter = runCatching {
            lyricsCardPainter(context, request, story = story, showLogo = showLogo, transparent = true)
        }.getOrNull() ?: return null
        return runCatching { exportLyricsVideo(context, request, clip, painter, story) }.getOrNull()
    }

    PlayerDrawer(
        hazeState = hazeState,
        title = stringResource(R.string.share_your_lyrics),
        onDismiss = onDismiss,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(if (story) 0.56f else 0.84f)
                    .aspectRatio(
                        image?.let { it.width.toFloat() / it.height.toFloat() }
                            ?: if (story) 9f / 16f else 1f,
                    )
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White.copy(alpha = 0.06f)),
                contentAlignment = Alignment.Center,
            ) {
                val drawn = image
                if (drawn != null) {
                    Image(
                        bitmap = drawn.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (renderingVideo) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .background(Color.Black.copy(alpha = 0.48f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(color = Color.White, strokeWidth = 2.5.dp, modifier = Modifier.size(30.dp))
                                Text(
                                    text = androidText("동영상 만드는 중…", "Creating video…"),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Color.White,
                                )
                            }
                        }
                    }
                } else if (!failed) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ShareAction(
                    label = if (story) androidText("카드 비율", "Card") else androidText("스토리 비율", "Story"),
                    icon = if (story) Icons.AutoMirrored.Rounded.Undo else Icons.Rounded.PhoneIphone,
                    accent = false,
                    enabled = image != null && !renderingVideo,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        haptics.play(Haptic.Select)
                        saved = false
                        story = !story
                    },
                )
                ShareAction(
                    label = if (asVideo) androidText("동영상", "Video") else androidText("이미지", "Image"),
                    icon = if (asVideo) Icons.Rounded.Movie else Icons.Rounded.Image,
                    accent = asVideo,
                    enabled = image != null && !renderingVideo,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        haptics.play(Haptic.Select)
                        saved = false
                        asVideo = !asVideo
                    },
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .clickable(enabled = !renderingVideo) {
                        haptics.play(Haptic.Select)
                        AppSettings.setLyricsCardLogo(!showLogo)
                    }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = androidText("Manychord 로고 표시", "Show Manychord logo"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                )
                Switch(
                    checked = showLogo,
                    enabled = !renderingVideo,
                    onCheckedChange = {
                        haptics.play(Haptic.Select)
                        AppSettings.setLyricsCardLogo(it)
                    },
                )
            }

            if (failed) {
                Text(
                    text = stringResource(R.string.couldnt_draw_picture),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ShareAction(
                    label = stringResource(R.string.save),
                    icon = Icons.Rounded.Download,
                    accent = false,
                    enabled = image != null && !renderingVideo,
                    modifier = Modifier.weight(1f),
                    saved = saved,
                    savedLabel = stringResource(R.string.saved_bang),
                    onClick = {
                        val drawn = image ?: return@ShareAction
                        haptics.play(Haptic.Tap)
                        failed = false
                        if (asVideo) {
                            renderingVideo = true
                            scope.launch {
                                val video = buildVideo()
                                val ok = video != null && saveVideoToGallery(context, video, request.song.title)
                                renderingVideo = false
                                saved = ok
                                if (!ok) failed = true
                            }
                        } else {
                            scope.launch {
                                val ok = saveToGallery(context, drawn, request.song.title, LYRICS_FILE_PREFIX)
                                saved = ok
                                if (!ok) failed = true
                            }
                        }
                    },
                )
                ShareAction(
                    label = stringResource(R.string.share),
                    icon = Icons.Rounded.IosShare,
                    accent = true,
                    enabled = image != null && !renderingVideo,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val drawn = image ?: return@ShareAction
                        haptics.play(Haptic.Tap)
                        failed = false
                        if (asVideo) {
                            renderingVideo = true
                            scope.launch {
                                val video = buildVideo()
                                renderingVideo = false
                                val intent = video?.let { shareVideoIntent(context, it) }
                                if (intent == null) {
                                    failed = true
                                } else {
                                    context.startActivity(
                                        Intent.createChooser(intent, context.getString(R.string.share_your_lyrics)),
                                    )
                                }
                            }
                        } else {
                            scope.launch {
                                val uri = cacheForSharing(context, drawn, LYRICS_FILE_NAME)
                                if (uri == null) {
                                    failed = true
                                    saved = false
                                } else {
                                    context.startActivity(
                                        Intent.createChooser(sendIntent(uri), context.getString(R.string.share_your_lyrics)),
                                    )
                                }
                            }
                        }
                    },
                )
            }
        }
    }
}

private const val LYRICS_FILE_NAME = "lyrics.png"
private const val LYRICS_FILE_PREFIX = "manychord-lyrics"
