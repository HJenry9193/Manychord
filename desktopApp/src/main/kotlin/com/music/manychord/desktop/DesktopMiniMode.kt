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
import com.music.manychord.data.sync.HandoffSync
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class DesktopShortcutPrefs(
    val playPauseKey: String = "Space",
    val nextTrackKey: String = "Ctrl+Right",
    val prevTrackKey: String = "Ctrl+Left",
    val toggleMiniPlayerKey: String = "Ctrl+M",
    val toggleLyricsKey: String = "L",
)

internal data class DesktopMiniPlayerSnapshot(
    val title: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false,
    val currentLyric: String = "",
    val onPlayPause: () -> Unit = {},
    val onNext: () -> Unit = {},
    val onPrevious: () -> Unit = {},
)

/**
 * Always-on-Top Mini Player floating window & customizable media shortcuts for Desktop.
 */
internal object DesktopMiniMode {
    private const val KEY_ALWAYS_ON_TOP = "window_always_on_top"
    private const val KEY_MINI_OPEN = "mini_player_open"
    private const val KEY_SHORTCUT_PLAY = "shortcut_play_pause"
    private const val KEY_SHORTCUT_NEXT = "shortcut_next"
    private const val KEY_SHORTCUT_PREV = "shortcut_prev"
    private const val KEY_SHORTCUT_MINI = "shortcut_mini"
    private const val KEY_SHORTCUT_LYRICS = "shortcut_lyrics"

    private val _alwaysOnTop = MutableStateFlow(DesktopPersistence().boolean(KEY_ALWAYS_ON_TOP, false))
    val alwaysOnTop: StateFlow<Boolean> = _alwaysOnTop.asStateFlow()

    private val _miniOpen = MutableStateFlow(DesktopPersistence().boolean(KEY_MINI_OPEN, false))
    val miniOpen: StateFlow<Boolean> = _miniOpen.asStateFlow()

    private val _shortcuts = MutableStateFlow(loadShortcuts())
    val shortcuts: StateFlow<DesktopShortcutPrefs> = _shortcuts.asStateFlow()

    private val _nowPlaying = MutableStateFlow(DesktopMiniPlayerSnapshot())
    val nowPlaying: StateFlow<DesktopMiniPlayerSnapshot> = _nowPlaying.asStateFlow()

    private fun loadShortcuts(): DesktopShortcutPrefs {
        val p = DesktopPersistence()
        return DesktopShortcutPrefs(
            playPauseKey = p.string(KEY_SHORTCUT_PLAY).ifBlank { "Space" },
            nextTrackKey = p.string(KEY_SHORTCUT_NEXT).ifBlank { "Ctrl+Right" },
            prevTrackKey = p.string(KEY_SHORTCUT_PREV).ifBlank { "Ctrl+Left" },
            toggleMiniPlayerKey = p.string(KEY_SHORTCUT_MINI).ifBlank { "Ctrl+M" },
            toggleLyricsKey = p.string(KEY_SHORTCUT_LYRICS).ifBlank { "L" },
        )
    }

    fun setAlwaysOnTop(enabled: Boolean) {
        DesktopPersistence().saveBoolean(KEY_ALWAYS_ON_TOP, enabled)
        _alwaysOnTop.value = enabled
    }

    fun setMiniOpen(open: Boolean) {
        DesktopPersistence().saveBoolean(KEY_MINI_OPEN, open)
        _miniOpen.value = open
    }

    fun saveShortcuts(prefs: DesktopShortcutPrefs) {
        val p = DesktopPersistence()
        p.saveString(KEY_SHORTCUT_PLAY, prefs.playPauseKey.trim())
        p.saveString(KEY_SHORTCUT_NEXT, prefs.nextTrackKey.trim())
        p.saveString(KEY_SHORTCUT_PREV, prefs.prevTrackKey.trim())
        p.saveString(KEY_SHORTCUT_MINI, prefs.toggleMiniPlayerKey.trim())
        p.saveString(KEY_SHORTCUT_LYRICS, prefs.toggleLyricsKey.trim())
        _shortcuts.value = prefs
    }

    fun publishPlayback(snapshot: DesktopMiniPlayerSnapshot) {
        _nowPlaying.value = snapshot
    }
}

@Composable
internal fun DesktopFloatingMiniPlayerWindow() {
    val open by DesktopMiniMode.miniOpen.collectAsState()
    if (!open) return
    val info by DesktopMiniMode.nowPlaying.collectAsState()
    val isKo = DesktopStrings.resolvedTag().startsWith("ko", ignoreCase = true)
    val state = rememberWindowState(width = 340.dp, height = 112.dp)

    Window(
        onCloseRequest = { DesktopMiniMode.setMiniOpen(false) },
        title = "Manychord Mini",
        state = state,
        alwaysOnTop = true,
        resizable = false,
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color(0xFF141418),
            contentColor = Color.White,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = info.title.ifBlank { if (isKo) "재생 중인 곡 없음" else "Nothing playing" },
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = Color.White,
                        )
                        Text(
                            text = info.currentLyric.ifBlank { info.artist },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = Color.White.copy(alpha = 0.72f),
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = info.onPrevious, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.SkipPrevious, null, tint = Color.White)
                        }
                        IconButton(onClick = info.onPlayPause, modifier = Modifier.size(36.dp)) {
                            Icon(
                                if (info.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                null,
                                tint = Color.White,
                            )
                        }
                        IconButton(onClick = info.onNext, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.SkipNext, null, tint = Color.White)
                        }
                        IconButton(
                            onClick = { DesktopMiniMode.setMiniOpen(false) },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(Icons.Rounded.Close, null, tint = Color.White.copy(alpha = 0.6f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DesktopMiniAndShortcutsDialog(onDismiss: () -> Unit) {
    val isKo = DesktopStrings.resolvedTag().startsWith("ko", ignoreCase = true)
    val alwaysOnTop by DesktopMiniMode.alwaysOnTop.collectAsState()
    val miniOpen by DesktopMiniMode.miniOpen.collectAsState()
    val savedShortcuts by DesktopMiniMode.shortcuts.collectAsState()
    var playKey by remember(savedShortcuts) { mutableStateOf(savedShortcuts.playPauseKey) }
    var nextKey by remember(savedShortcuts) { mutableStateOf(savedShortcuts.nextTrackKey) }
    var prevKey by remember(savedShortcuts) { mutableStateOf(savedShortcuts.prevTrackKey) }
    var miniKey by remember(savedShortcuts) { mutableStateOf(savedShortcuts.toggleMiniPlayerKey) }
    var lyricsKey by remember(savedShortcuts) { mutableStateOf(savedShortcuts.toggleLyricsKey) }
    var saved by remember { mutableStateOf(false) }

    DesktopSettingsPageFrame {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = if (isKo) "미니 플레이어(항상 위) & 단축키" else "Always-on-Top Mini Player & Shortcuts",
                style = MaterialTheme.typography.headlineSmall,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(if (isKo) "메인 창 항상 위에 고정" else "Keep main window always on top")
                    Text(
                        if (isKo) "다른 앱 위에서도 Manychord 창이 가려지지 않습니다" else "Keep Manychord above other windows",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = alwaysOnTop, onCheckedChange = DesktopMiniMode::setAlwaysOnTop)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(if (isKo) "항상 위 플로팅 미니 플레이어" else "Floating Always-on-Top Mini Player")
                    Text(
                        if (isKo) "화면 구석에 컴팩트 재생 컨트롤과 실시간 한 줄 가사를 띄웁니다" else "Show a compact floating controller with live lyrics",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = miniOpen, onCheckedChange = DesktopMiniMode::setMiniOpen)
            }

            Spacer(Modifier.height(4.dp))
            Text(
                text = if (isKo) "미디어 단축키 커스터마이징" else "Customize Media Shortcuts",
                style = MaterialTheme.typography.titleMedium,
            )
            OutlinedTextField(
                value = playKey,
                onValueChange = { playKey = it; saved = false },
                label = { Text(if (isKo) "재생 / 일시정지" else "Play / Pause") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = prevKey,
                    onValueChange = { prevKey = it; saved = false },
                    label = { Text(if (isKo) "이전 곡" else "Previous track") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = nextKey,
                    onValueChange = { nextKey = it; saved = false },
                    label = { Text(if (isKo) "다음 곡" else "Next track") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = miniKey,
                    onValueChange = { miniKey = it; saved = false },
                    label = { Text(if (isKo) "미니 플레이어 토글" else "Toggle mini player") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = lyricsKey,
                    onValueChange = { lyricsKey = it; saved = false },
                    label = { Text(if (isKo) "가사 창 토글" else "Toggle lyrics") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            if (saved) {
                Text(
                    if (isKo) "단축키 설정이 저장되었습니다." else "Shortcut settings saved.",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = {
                        DesktopMiniMode.saveShortcuts(
                            DesktopShortcutPrefs(playKey, nextKey, prevKey, miniKey, lyricsKey),
                        )
                        saved = true
                    },
                ) {
                    Text(if (isKo) "저장" else "Save")
                }
                OutlinedButton(onClick = onDismiss) {
                    Text(if (isKo) "닫기" else "Close")
                }
            }
        }
    }
}

@Composable
internal fun DesktopHandoffDialog(onDismiss: () -> Unit) {
    val isKo = DesktopStrings.resolvedTag().startsWith("ko", ignoreCase = true)
    val clipboard = LocalClipboardManager.current
    val persistence = remember { DesktopPersistence() }
    val linkedDevices by HandoffSync.devices.collectAsState()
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
                    "노트북·데스크톱 PC·핸드폰 등 여러 기기를 등록하고, 동기화 코드로 재생 곡과 설정을 자유롭게 주고받으세요."
                } else {
                    "Register multiple devices (laptop, desktop PC, phone) and sync playback & settings across them."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
                    val info = DesktopMiniMode.nowPlaying.value
                    val snap = HandoffSync.Snapshot(
                        deviceName = deviceName.ifBlank { "Manychord PC" },
                        deviceType = deviceType,
                        playback = if (info.title.isNotBlank()) {
                            HandoffSync.PlaybackState(
                                title = info.title,
                                artist = info.artist,
                                isPlaying = info.isPlaying,
                            )
                        } else {
                            null
                        },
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
