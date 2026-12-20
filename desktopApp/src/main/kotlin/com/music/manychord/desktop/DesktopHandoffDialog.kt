package com.music.manychord.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.rememberWindowState
import com.music.manychord.data.sync.HandoffConnect
import com.music.manychord.data.sync.HandoffSync
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Composable
internal fun DesktopHandoffDialog(onDismiss: () -> Unit) {
    val isKo = DesktopStrings.resolvedTag().startsWith("ko", ignoreCase = true)
    val clipboard = LocalClipboardManager.current
    val persistence = remember { DesktopPersistence() }
    val linkedDevices by HandoffSync.devices.collectAsState()
    val connectOnline by HandoffConnect.connected.collectAsState()
    val signedInAccount by HandoffConnect.accountId.collectAsState()
    val remoteDevices by HandoffConnect.onlineDevices.collectAsState()
    val connectError by HandoffConnect.lastError.collectAsState()
    val scope = rememberCoroutineScope()
    var accountInput by remember {
        mutableStateOf(
            signedInAccount.ifBlank { persistence.string("handoff_account_id") },
        )
    }
    var passwordInput by remember { mutableStateOf("") }
    var deviceName by remember {
        mutableStateOf(
            persistence.string("handoff_device_name")
                ?.takeIf { it.isNotBlank() }
                ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("Manychord PC"),
        )
    }
    var deviceType by remember {
        mutableStateOf(persistence.string("handoff_device_type")?.takeIf { it.isNotBlank() } ?: "desktop")
    }
    var inputCode by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        HandoffSync.loadDevices(persistence.string("handoff_devices_json"))
        val savedId = persistence.string("handoff_account_id")
        val savedToken = persistence.string("handoff_account_token")
        if (!HandoffConnect.connected.value && savedId.isNotBlank() && savedToken.isNotBlank()) {
            HandoffConnect.startWithToken(
                scope = scope,
                accountId = savedId,
                accountToken = savedToken,
                deviceName = deviceName.ifBlank { "Manychord PC" },
                deviceType = deviceType,
            )
        }
    }

    DesktopSettingsPageFrame {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = if (isKo) "이어듣기 & 멀티 디바이스 동기화 (Handoff)" else "Multi-Device Handoff & Sync",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = if (isKo) {
                    "같은 Manychord 계정으로 로그인하면 다른 Wi-Fi나 5G에서도 노트북·컴퓨터·핸드폰이 자동으로 연동되어 Spotify Connect처럼 제어할 수 있습니다."
                } else {
                    "Sign in with the same Manychord account on your laptop, desktop PC, and phone to auto-link and control them across any network."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!connectOnline) {
                OutlinedTextField(
                    value = accountInput,
                    onValueChange = { accountInput = it },
                    label = { Text(if (isKo) "계정 아이디 또는 이메일" else "Account ID or Email") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = passwordInput,
                    onValueChange = { passwordInput = it },
                    label = { Text(if (isKo) "비밀번호 (4자 이상)" else "Password (4+ chars)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        val token = HandoffConnect.signIn(
                            scope = scope,
                            accountId = accountInput,
                            password = passwordInput,
                            deviceName = deviceName.ifBlank { "Manychord PC" },
                            deviceType = deviceType,
                        )
                        if (token != null) {
                            persistence.saveString("handoff_account_id", accountInput.trim())
                            persistence.saveString("handoff_account_token", token)
                            passwordInput = ""
                        }
                    },
                ) {
                    Text(if (isKo) "계정 로그인 및 기기 연동" else "Sign In & Link Devices")
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isKo) "로그인됨: ${signedInAccount.ifBlank { accountInput }}" else "Signed in: ${signedInAccount.ifBlank { accountInput }}",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    OutlinedButton(
                        onClick = {
                            HandoffConnect.signOut()
                            persistence.saveString("handoff_account_id", "")
                            persistence.saveString("handoff_account_token", "")
                        },
                    ) {
                        Text(if (isKo) "로그아웃" else "Sign Out")
                    }
                }
            }
            connectError?.let { err ->
                Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (connectOnline) {
                Text(
                    text = if (isKo) "실시간 온라인 기기 (${remoteDevices.size})" else "Online Devices (${remoteDevices.size})",
                    style = MaterialTheme.typography.titleMedium,
                )
                remoteDevices.forEach { dev ->
                    val badge = when (dev.deviceType) {
                        "laptop" -> if (isKo) "노트북" else "Laptop"
                        "desktop" -> if (isKo) "컴퓨터" else "Desktop"
                        "phone" -> if (isKo) "핸드폰" else "Phone"
                        else -> "Device"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("${dev.deviceName} · $badge", style = MaterialTheme.typography.bodyLarge)
                            if (dev.title.isNotBlank()) {
                                Text(
                                    "${dev.title} — ${dev.artist}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        HandoffConnect.sendCommand(dev.deviceId, HandoffConnect.CommandType.PLAY_PAUSE)
                                        status = if (isKo) "${dev.deviceName}에 재생/일시정지 명령을 보냈습니다." else "Sent Play/Pause to ${dev.deviceName}."
                                    }
                                },
                            ) {
                                Text(if (isKo) "재생/정지" else "Play/Pause")
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        HandoffConnect.sendCommand(dev.deviceId, HandoffConnect.CommandType.NEXT)
                                        status = if (isKo) "${dev.deviceName}에 다음 곡 명령을 보냈습니다." else "Sent Next to ${dev.deviceName}."
                                    }
                                },
                            ) {
                                Text(if (isKo) "다음 곡" else "Next")
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = deviceName,
                    onValueChange = {
                        deviceName = it
                        persistence.saveString("handoff_device_name", it)
                    },
                    label = { Text(if (isKo) "내 기기 이름" else "This device name") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = {
                        deviceType = if (deviceType == "desktop") "laptop" else "desktop"
                        persistence.saveString("handoff_device_type", deviceType)
                    },
                ) {
                    Text(
                        when (deviceType) {
                            "laptop" -> if (isKo) "유형: 노트북" else "Type: Laptop"
                            else -> if (isKo) "유형: 컴퓨터" else "Type: Desktop"
                        },
                    )
                }
            }
            Button(
                onClick = {
                    val snap = HandoffSync.Snapshot(
                        deviceName = deviceName.ifBlank { "Manychord PC" },
                        deviceType = deviceType,
                        playback = null,
                    )
                    val code = HandoffSync.encode(snap)
                    HandoffSync.registerFromSnapshot(snap, code)
                    persistence.saveString("handoff_devices_json", HandoffSync.serializeDevices())
                    clipboard.setText(AnnotatedString(code))
                    status = if (isKo) "동기화 코드를 클립보드에 복사했습니다!" else "Sync code copied to clipboard!"
                },
            ) {
                Text(if (isKo) "현재 기기 동기화 코드 복사" else "Copy this device's sync code")
            }
            OutlinedTextField(
                value = inputCode,
                onValueChange = { inputCode = it; status = null },
                label = { Text(if (isKo) "다른 기기의 동기화 코드 붙여넣기" else "Paste sync code from another device") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            if (linkedDevices.isNotEmpty()) {
                Text(
                    text = if (isKo) "연결된 기기 (${linkedDevices.size})" else "Linked Devices (${linkedDevices.size})",
                    style = MaterialTheme.typography.titleMedium,
                )
                linkedDevices.forEach { dev ->
                    val badge = when (dev.deviceType) {
                        "laptop" -> if (isKo) "노트북" else "Laptop"
                        "desktop" -> if (isKo) "컴퓨터" else "Desktop"
                        "phone" -> if (isKo) "핸드폰" else "Phone"
                        else -> "Device"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("${dev.deviceName} · $badge", style = MaterialTheme.typography.bodyLarge)
                            if (dev.lastTrackTitle.isNotBlank()) {
                                Text(
                                    "${dev.lastTrackTitle} — ${dev.lastTrackArtist}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val snap = HandoffSync.decode(dev.lastCode).getOrNull()
                                    if (snap != null) {
                                        HandoffSync.applySettings(snap.settings)
                                        status = if (isKo) "${dev.deviceName} 설정을 불러왔습니다." else "Synced from ${dev.deviceName}."
                                    }
                                },
                            ) {
                                Text(if (isKo) "불러오기" else "Sync")
                            }
                            OutlinedButton(
                                onClick = {
                                    HandoffSync.removeDevice(dev.deviceId)
                                    persistence.saveString("handoff_devices_json", HandoffSync.serializeDevices())
                                },
                            ) {
                                Text(if (isKo) "삭제" else "Remove")
                            }
                        }
                    }
                }
            }
            status?.let {
                Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = {
                        val decoded = HandoffSync.decode(inputCode).getOrNull()
                        if (decoded != null) {
                            HandoffSync.applySettings(decoded.settings)
                            HandoffSync.registerFromSnapshot(decoded, inputCode.trim())
                            persistence.saveString("handoff_devices_json", HandoffSync.serializeDevices())
                            status = if (isKo) {
                                "기기 연결 및 동기화 완료 (${decoded.deviceName})"
                            } else {
                                "Linked & synced from ${decoded.deviceName}"
                            }
                            inputCode = ""
                        } else {
                            status = if (isKo) "유효하지 않은 동기화 코드입니다." else "Invalid sync code."
                        }
                    },
                ) {
                    Text(if (isKo) "기기 연결 및 적용" else "Link & Apply")
                }
                OutlinedButton(onClick = onDismiss) {
                    Text(if (isKo) "닫기" else "Close")
                }
            }
        }
    }
}
