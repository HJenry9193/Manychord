package com.music.manychord.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.TabletMac
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.manychord.data.handoff.HandoffManager
import com.music.manychord.platform.currentTimeMillis
import kotlinx.coroutines.delay

fun formatHandoffMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val min = totalSec / 60
    val sec = totalSec % 60
    return "$min:${sec.toString().padStart(2, '0')}"
}

fun deviceTypeIcon(type: String): ImageVector = when (type) {
    "laptop" -> Icons.Rounded.LaptopMac
    "desktop" -> Icons.Rounded.Computer
    "tablet" -> Icons.Rounded.TabletMac
    else -> Icons.Rounded.Smartphone
}

fun deviceTypeLabel(type: String, isKo: Boolean): String = when (type) {
    "laptop" -> if (isKo) "노트북" else "Laptop"
    "desktop" -> if (isKo) "컴퓨터" else "Desktop"
    "tablet" -> if (isKo) "태블릿" else "Tablet"
    else -> if (isKo) "핸드폰" else "Phone"
}

/**
 * Floating Handoff pill shown automatically when another signed-in device is playing (or paused on)
 * a track different from [localVideoId]. Clicking "이어듣기" immediately transfers playback here.
 */
@Composable
fun HandoffLiveBanner(
    localVideoId: String?,
    isKo: Boolean,
    localIsPlaying: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val remote by HandoffManager.primaryRemote.collectAsState()
    var dismissedKey by remember { mutableStateOf<String?>(null) }
    var nowMs by remember { mutableLongStateOf(currentTimeMillis()) }

    val active = remote?.takeIf {
        it.videoId.isNotBlank() &&
            it.title.isNotBlank() &&
            !it.handedOff &&
            (!localIsPlaying || it.isPlaying) &&
            it.videoId != localVideoId &&
            "${it.deviceId}:${it.videoId}" != dismissedKey
    }

    LaunchedEffect(active?.deviceId, active?.videoId, active?.isPlaying) {
        while (active != null && active.isPlaying) {
            nowMs = currentTimeMillis()
            delay(1_000L)
        }
    }

    AnimatedVisibility(
        visible = active != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        val dev = active ?: return@AnimatedVisibility
        val posStr = formatHandoffMs(dev.livePositionMs(nowMs))
        val durStr = if (dev.durationMs > 0L) " / ${formatHandoffMs(dev.durationMs)}" else ""
        val statusHeader = if (dev.isPlaying) {
            if (isKo) "${dev.deviceName}에서 재생 중" else "Playing on ${dev.deviceName}"
        } else {
            if (isKo) "${dev.deviceName}에서 일시정지됨" else "Paused on ${dev.deviceName}"
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            shadowElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { HandoffManager.resumeOnThisDevice(dev) }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!dev.thumbnailUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = dev.thumbnailUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(42.dp),
                        )
                    } else {
                        Icon(
                            imageVector = deviceTypeIcon(dev.deviceType),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = deviceTypeIcon(dev.deviceType),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = statusHeader,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = "${dev.title} · ${dev.artist}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "$posStr$durStr",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { HandoffManager.resumeOnThisDevice(dev) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = if (isKo) "이어듣기" else "Play Here",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                IconButton(
                    onClick = { dismissedKey = "${dev.deviceId}:${dev.videoId}" },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/**
 * Unified Handoff settings dialog for iOS & Android.
 */
@Composable
fun HandoffSettingsDialog(
    isKo: Boolean,
    onDismiss: () -> Unit,
) {
    val connState by HandoffManager.connectionState.collectAsState()
    val signedInAccount by HandoffManager.accountId.collectAsState()
    val savedDevName by HandoffManager.deviceName.collectAsState()
    val savedDevType by HandoffManager.deviceType.collectAsState()
    val otherDevices by HandoffManager.otherDevices.collectAsState()
    val lastError by HandoffManager.lastError.collectAsState()

    var accountInput by remember(signedInAccount) { mutableStateOf(signedInAccount) }
    var passwordInput by remember { mutableStateOf("") }
    var nameInput by remember(savedDevName) { mutableStateOf(savedDevName) }
    var typeInput by remember(savedDevType) { mutableStateOf(savedDevType) }
    var nowMs by remember { mutableLongStateOf(currentTimeMillis()) }

    LaunchedEffect(Unit) {
        HandoffManager.refreshNow()
        while (true) {
            nowMs = currentTimeMillis()
            delay(1_000L)
        }
    }

    // Debounce device name persistence/network broadcast so typing doesn't bounce back on empty or flood ntfy.sh
    LaunchedEffect(nameInput) {
        val trimmed = nameInput.trim()
        if (trimmed.isNotEmpty() && trimmed != savedDevName) {
            delay(600L)
            HandoffManager.updateDeviceProfile(trimmed, typeInput)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (isKo) "기기 연동 & 이어듣기 (Handoff)" else "Device Sync & Handoff")
                if (connState != HandoffManager.ConnectionState.SIGNED_OUT) {
                    IconButton(onClick = { HandoffManager.refreshNow() }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = if (isKo) {
                        "핸드폰·노트북·컴퓨터에서 같은 아이디와 비밀번호로 로그인하면 다른 Wi-Fi나 5G에서도 실시간으로 듣고 있는 노래가 표시되고 바로 이어들을 수 있습니다."
                    } else {
                        "Sign in with the same ID & password on your phone, laptop, and PC to see what's playing live across any Wi-Fi or 5G network and resume playback instantly."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // My device identity
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text(if (isKo) "이 기기 이름" else "This device name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("phone", "tablet", "laptop", "desktop").forEach { t ->
                        FilterChip(
                            selected = typeInput == t,
                            onClick = {
                                typeInput = t
                                HandoffManager.updateDeviceProfile(nameInput, t)
                            },
                            label = { Text(deviceTypeLabel(t, isKo), style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }

                // Account Sign-in / Status
                if (connState == HandoffManager.ConnectionState.SIGNED_OUT) {
                    OutlinedTextField(
                        value = accountInput,
                        onValueChange = { accountInput = it },
                        label = { Text(if (isKo) "연동 아이디 / 이메일" else "Sync ID / Email") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = { passwordInput = it },
                        label = { Text(if (isKo) "비밀번호 (4자 이상)" else "Password (4+ chars)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            if (HandoffManager.signIn(accountInput, passwordInput)) {
                                passwordInput = ""
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (isKo) "계정 로그인 및 실시간 연동 시작" else "Sign In & Start Live Sync")
                    }
                } else {
                    val statusText = when (connState) {
                        HandoffManager.ConnectionState.LIVE ->
                            if (isKo) "실시간 연결됨 · $signedInAccount" else "Live · $signedInAccount"
                        HandoffManager.ConnectionState.CONNECTING,
                        HandoffManager.ConnectionState.RECONNECTING ->
                            if (isKo) "연결 중... · $signedInAccount" else "Connecting... · $signedInAccount"
                        HandoffManager.ConnectionState.ERROR ->
                            if (isKo) "재연결 대기 중 · $signedInAccount" else "Reconnecting · $signedInAccount"
                        HandoffManager.ConnectionState.SIGNED_OUT -> ""
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (connState == HandoffManager.ConnectionState.LIVE) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.outline
                                            },
                                        ),
                                )
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(onClick = { HandoffManager.signOut() }) {
                                Text(if (isKo) "로그아웃" else "Sign Out")
                            }
                        }
                    }

                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (isKo) "다른 기기 (${otherDevices.size})" else "Other Devices (${otherDevices.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )

                    if (otherDevices.isEmpty()) {
                        Text(
                            text = if (isKo) {
                                "현재 온라인인 다른 기기가 없습니다. 노트북이나 PC, 다른 핸드폰에서 같은 아이디·비밀번호로 로그인해 보세요."
                            } else {
                                "No other devices online yet. Sign in with the same ID & password on your laptop, PC, or phone."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        otherDevices.forEach { dev ->
                            val hasTrack = dev.videoId.isNotBlank() && dev.title.isNotBlank()
                            val posText = if (hasTrack) {
                                val p = formatHandoffMs(dev.livePositionMs(nowMs))
                                val d = if (dev.durationMs > 0L) " / ${formatHandoffMs(dev.durationMs)}" else ""
                                "$p$d"
                            } else ""

                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Icon(
                                                imageVector = deviceTypeIcon(dev.deviceType),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Text(
                                                text = "${dev.deviceName} · ${deviceTypeLabel(dev.deviceType, isKo)}",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Text(
                                            text = when {
                                                !hasTrack -> if (isKo) "대기 중" else "Idle"
                                                dev.isPlaying -> if (isKo) "재생 중" else "Playing"
                                                else -> if (isKo) "일시정지" else "Paused"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (dev.isPlaying) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }

                                    if (hasTrack) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            if (!dev.thumbnailUrl.isNullOrBlank()) {
                                                AsyncImage(
                                                    model = dev.thumbnailUrl,
                                                    contentDescription = null,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier
                                                        .size(38.dp)
                                                        .clip(RoundedCornerShape(8.dp)),
                                                )
                                            }
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = dev.title,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Text(
                                                    text = "${dev.artist} · $posText",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    HandoffManager.resumeOnThisDevice(dev)
                                                    onDismiss()
                                                },
                                            ) {
                                                Text(if (isKo) "이어듣기" else "Play Here")
                                            }
                                        }
                                    } else {
                                        Text(
                                            text = if (isKo) "현재 재생 중인 음악 없음" else "Nothing playing right now",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                lastError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(if (isKo) "닫기" else "Close")
            }
        },
    )
}
