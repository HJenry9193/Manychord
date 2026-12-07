package com.music.manychord.ui.player

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PhoneIphone
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.music.manychord.ui.player.share.exportLyricsVideo
import com.music.manychord.ui.player.share.lyricsCardPainter
import com.music.manychord.ui.player.share.renderLyricsShareCard
import com.music.manychord.ui.player.share.shareVideoIntent
import com.music.manychord.ui.haptics.Haptic
import com.music.manychord.ui.haptics.rememberHaptics
import com.music.manychord.ui.replay.ShareAction
import com.music.manychord.ui.replay.cacheForSharing
import com.music.manychord.ui.replay.saveToGallery
import com.music.manychord.ui.replay.sendIntent
import dev.chrisbanes.haze.HazeState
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

    var image by remember(request) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(request) { mutableStateOf(false) }
    var saved by remember(request) { mutableStateOf(false) }
    var story by remember(request) { mutableStateOf(false) }
    var renderingVideo by remember(request) { mutableStateOf(false) }

    LaunchedEffect(request, story) {
        image = null
        failed = false
        saved = false
        image = runCatching { renderLyricsShareCard(context, request, story) }
            .onFailure { failed = true }
            .getOrNull()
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
            verticalArrangement = Arrangement.spacedBy(16.dp),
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
                    label = if (story) "Card" else "Story",
                    icon = if (story) Icons.AutoMirrored.Rounded.Undo else Icons.Rounded.PhoneIphone,
                    accent = false,
                    enabled = image != null && !renderingVideo,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        haptics.play(Haptic.Select)
                        story = !story
                    },
                )
                ShareAction(
                    label = if (renderingVideo) "..." else "Video",
                    icon = Icons.Rounded.Movie,
                    accent = false,
                    enabled = image != null && !renderingVideo,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (!renderingVideo) {
                            haptics.play(Haptic.Tap)
                            renderingVideo = true
                            failed = false
                            scope.launch {
                                val clip = runCatching { CanvasRepository.cached(request.song) }.getOrNull()
                                val painter = runCatching {
                                    lyricsCardPainter(context, request, story = story, showLogo = true, transparent = true)
                                }.getOrNull()
                                val video = painter?.let {
                                    runCatching { exportLyricsVideo(context, request, clip, it, story) }.getOrNull()
                                }
                                renderingVideo = false
                                val intent = video?.let { shareVideoIntent(context, it) }
                                if (intent == null) {
                                    failed = true
                                } else {
                                    context.startActivity(
                                        Intent.createChooser(
                                            intent,
                                            context.getString(R.string.share_your_lyrics),
                                        ),
                                    )
                                }
                            }
                        }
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
                        val drawn = image
                        if (drawn != null) {
                            haptics.play(Haptic.Tap)
                            scope.launch {
                                saved = saveToGallery(
                                    context,
                                    drawn,
                                    request.song.title,
                                    LYRICS_FILE_PREFIX,
                                )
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
                        val drawn = image
                        if (drawn != null) {
                            haptics.play(Haptic.Tap)
                            scope.launch {
                                val uri = cacheForSharing(context, drawn, LYRICS_FILE_NAME)
                                if (uri == null) {
                                    failed = true
                                    saved = false
                                } else {
                                    context.startActivity(
                                        Intent.createChooser(
                                            sendIntent(uri),
                                            context.getString(R.string.share_your_lyrics),
                                        ),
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
