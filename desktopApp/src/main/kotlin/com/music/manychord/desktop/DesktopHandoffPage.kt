package com.music.manychord.desktop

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
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import com.music.manychord.data.handoff.HandoffStore
import com.music.manychord.platform.currentTimeMillis
import java.net.InetAddress
import kotlinx.coroutines.delay

internal object DesktopHandoff {
    fun install() {
        val persistence = DesktopPersistence()
        val store = object : HandoffStore {
            override fun get(key: String): String? = persistence.string(key).takeIf { it.isNotEmpty() }
            override fun put(key: String, value: String) = persistence.saveString(key, value)
        }
        val hostName = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("").trim()
        val defaultName = hostName.ifBlank {
            when {
                DesktopPlatform.isMac -> "Mac"
                DesktopPlatform.isWindows -> "Windows PC"
                else -> "Linux PC"
            }
        }
        HandoffManager.init(
            backingStore = store,
            defaultDeviceName = defaultName,
            defaultDeviceType = if (DesktopPlatform.isMac) "laptop" else "desktop",
        )
    }
}

private fun formatDesktopHandoffMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val min = totalSec / 60
    val sec = totalSec % 60
    return "$min:${sec.toString().padStart(2, '0')}"
}

private fun desktopDeviceIcon(type: String): ImageVector = when (type) {
    "laptop" -> Icons.Rounded.LaptopMac
    "desktop" -> Icons.Rounded.Computer
    "tablet" -> Icons.Rounded.TabletMac
    else -> Icons.Rounded.Smartphone
}

private fun desktopDeviceLabel(type: String, isKo: Boolean): String = when (type) {
    "laptop" -> if (isKo) "노트북" else "Laptop"
    "desktop" -> if (isKo) "컴퓨터" else "Desktop"
    "tablet" -> if (isKo) "태블릿" else "Tablet"
    else -> if (isKo) "핸드폰" else "Phone"
}

@Composable
internal fun DesktopHandoffLiveBanner(
    localVideoId: String?,
    localIsPlaying: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val isKo = DesktopStrings.resolvedTag().startsWith("ko", ignoreCase = true)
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
        modifier = modifier.widthIn(max = 520.dp),
    ) {
        val dev = active ?: return@AnimatedVisibility
        val posStr = formatDesktopHandoffMs(dev.livePositionMs(nowMs))
        val durStr = if (dev.durationMs > 0L) " / ${formatDesktopHandoffMs(dev.durationMs)}" else ""
        val header = if (dev.isPlaying) {
            if (isKo) "${dev.deviceName}에서 재생 중" else "Playing on ${dev.deviceName}"
        } else {
            if (isKo) "${dev.deviceName}에서 일시정지됨" else "Paused on ${dev.deviceName}"
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 8.dp,
            shadowElevation = 10.dp,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { HandoffManager.resumeOnThisDevice(dev) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!dev.thumbnailUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = dev.thumbnailUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(44.dp),
                        )
                    } else {
                        Icon(
                            imageVector = desktopDeviceIcon(dev.deviceType),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = desktopDeviceIcon(dev.deviceType),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = header,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = "${dev.title} — ${dev.artist}",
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
                Button(onClick = { HandoffManager.resumeOnThisDevice(dev) }) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(
                        text = if (isKo) "이어듣기" else "Play Here",
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
                IconButton(
                    onClick = { dismissedKey = "${dev.deviceId}:${dev.videoId}" },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
internal fun DesktopHandoffPage(onDismiss: () -> Unit) {
    val isKo = DesktopStrings.resolvedTag().startsWith("ko", ignoreCase = true)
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

    LaunchedEffect(nameInput) {
        val trimmed = nameInput.trim()
        if (trimmed.isNotEmpty() && trimmed != savedDevName) {
            delay(600L)
            HandoffManager.updateDeviceProfile(trimmed, typeInput)
        }
    }

    DesktopSettingsPageFrame {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isKo) "기기 연동 & 이어듣기 (Handoff)" else "Device Sync & Handoff",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (connState != HandoffManager.ConnectionState.SIGNED_OUT) {
                        OutlinedButton(onClick = { HandoffManager.refreshNow() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Text(
                                text = if (isKo) "새로고침" else "Refresh",
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                    OutlinedButton(onClick = onDismiss) {
                        Text(if (isKo) "뒤로" else "Back")
                    }
                }
            }

            Text(
                text = if (isKo) {
                    "핸드폰·노트북·컴퓨터에서 같은 아이디와 비밀번호로 로그인하면 다른 Wi-Fi나 5G에서도 실시간으로 듣고 있는 노래가 표시되고 클릭 한 번으로 이어들을 수 있습니다."
                } else {
                    "Sign in with the same ID & password on your phone, laptop, and PC to see what's playing live across any Wi-Fi or 5G network and resume playback in one click."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text(if (isKo) "이 기기 이름" else "This device name") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                listOf("desktop", "laptop").forEach { t ->
                    FilterChip(
                        selected = typeInput == t,
                        onClick = {
                            typeInput = t
                            HandoffManager.updateDeviceProfile(nameInput, t)
                        },
                        label = { Text(desktopDeviceLabel(t, isKo)) },
                    )
                }
            }

            if (connState == HandoffManager.ConnectionState.SIGNED_OUT) {
                OutlinedTextField(
                    value = accountInput,
                    onValueChange = { accountInput = it },
                    label = { Text(if (isKo) "연동 아이디 또는 이메일" else "Sync ID or Email") },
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
                ) {
                    Text(if (isKo) "계정 로그인 및 실시간 연동 시작" else "Sign In & Start Live Sync")
                }
            } else {
                val statusLabel = when (connState) {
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
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (connState == HandoffManager.ConnectionState.LIVE) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outline
                                        },
                                    ),
                            )
                            Text(statusLabel, style = MaterialTheme.typography.titleMedium)
                        }
                        OutlinedButton(onClick = { HandoffManager.signOut() }) {
                            Text(if (isKo) "로그아웃" else "Sign Out")
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (isKo) "다른 기기에서 듣고 있는 음악 (${otherDevices.size})" else "Playing on Other Devices (${otherDevices.size})",
                    style = MaterialTheme.typography.titleMedium,
                )

                if (otherDevices.isEmpty()) {
                    Text(
                        text = if (isKo) {
                            "현재 온라인인 다른 기기가 없습니다. 핸드폰이나 다른 노트북/PC에서 같은 아이디·비밀번호로 로그인하면 여기에 실시간으로 표시됩니다."
                        } else {
                            "No other devices online right now. Sign in with the same ID & password on your phone or laptop and they will appear here live."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    otherDevices.forEach { dev ->
                        val hasTrack = dev.videoId.isNotBlank() && dev.title.isNotBlank()
                        val posText = if (hasTrack) {
                            val p = formatDesktopHandoffMs(dev.livePositionMs(nowMs))
                            val d = if (dev.durationMs > 0L) " / ${formatDesktopHandoffMs(dev.durationMs)}" else ""
                            "$p$d"
                        } else ""

                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp).fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (hasTrack && !dev.thumbnailUrl.isNullOrBlank()) {
                                        AsyncImage(
                                            model = dev.thumbnailUrl,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.size(48.dp),
                                        )
                                    } else {
                                        Icon(
                                            imageVector = desktopDeviceIcon(dev.deviceType),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(24.dp),
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            imageVector = desktopDeviceIcon(dev.deviceType),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(15.dp),
                                        )
                                        Text(
                                            text = "${dev.deviceName} · ${desktopDeviceLabel(dev.deviceType, isKo)}",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = when {
                                                !hasTrack -> if (isKo) "· 대기 중" else "· Idle"
                                                dev.isPlaying -> if (isKo) "· 재생 중" else "· Playing"
                                                else -> if (isKo) "· 일시정지" else "· Paused"
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (dev.isPlaying) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (hasTrack) {
                                        Text(
                                            text = "${dev.title} — ${dev.artist}",
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = posText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    } else {
                                        Text(
                                            text = if (isKo) "현재 재생 중인 음악 없음" else "Nothing playing right now",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (hasTrack) {
                                    Button(onClick = { HandoffManager.resumeOnThisDevice(dev) }) {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Text(
                                            text = if (isKo) "여기서 이어듣기" else "Play Here",
                                            modifier = Modifier.padding(start = 4.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            lastError?.let { err ->
                Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
