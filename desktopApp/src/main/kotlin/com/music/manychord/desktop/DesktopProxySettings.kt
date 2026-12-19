package com.music.manychord.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.music.manychord.data.AppProxyKind
import com.music.manychord.data.AppProxyRoute
import com.music.manychord.data.Http
import okhttp3.Credentials

internal data class DesktopProxyConfig(
    val kind: AppProxyKind = AppProxyKind.DIRECT,
    val host: String = "127.0.0.1",
    val port: Int = 1080,
    val username: String = "",
    val password: String = "",
    val wireGuardConfig: String = "",
)

internal object DesktopProxyStore {
    private const val KEY_KIND = "proxy_kind"
    private const val KEY_HOST = "proxy_host"
    private const val KEY_PORT = "proxy_port"
    private const val KEY_USER = "proxy_user"
    private const val KEY_PASS = "proxy_pass"
    private const val KEY_WG_CONF = "proxy_wg_conf"

    fun load(): DesktopProxyConfig {
        val prefs = DesktopPersistence()
        val kind = runCatching { AppProxyKind.valueOf(prefs.string(KEY_KIND)) }
            .getOrDefault(AppProxyKind.DIRECT)
        val host = prefs.string(KEY_HOST).ifBlank { "127.0.0.1" }
        val port = prefs.string(KEY_PORT).toIntOrNull()?.takeIf { it in 1..65535 } ?: 1080
        val user = prefs.string(KEY_USER)
        val pass = prefs.string(KEY_PASS)
        val wgConf = prefs.string(KEY_WG_CONF)
        return DesktopProxyConfig(kind, host, port, user, pass, wgConf)
    }

    fun save(config: DesktopProxyConfig) {
        val prefs = DesktopPersistence()
        prefs.saveString(KEY_KIND, config.kind.name)
        prefs.saveString(KEY_HOST, config.host.trim())
        prefs.saveString(KEY_PORT, config.port.toString())
        prefs.saveString(KEY_USER, config.username.trim())
        prefs.saveString(KEY_PASS, config.password)
        prefs.saveString(KEY_WG_CONF, config.wireGuardConfig.trim())
    }

    fun applyAtStartup() {
        val cfg = load()
        if (cfg.kind == AppProxyKind.WIREGUARD_LOCAL && cfg.wireGuardConfig.isNotBlank() && DesktopWireGuard.supported) {
            val started = DesktopWireGuard.startBlocking(cfg.wireGuardConfig).getOrNull()
            if (started != null) {
                Http.configureAtStartup(
                    AppProxyRoute(AppProxyKind.WIREGUARD_LOCAL, "127.0.0.1", started.port),
                    Credentials.basic(started.user, started.pass),
                )
                return
            }
        }
        val route = when (cfg.kind) {
            AppProxyKind.DIRECT -> AppProxyRoute.DIRECT
            AppProxyKind.HTTP, AppProxyKind.HTTPS, AppProxyKind.SOCKS5, AppProxyKind.WIREGUARD_LOCAL ->
                AppProxyRoute(cfg.kind, cfg.host.ifBlank { "127.0.0.1" }, cfg.port)
        }
        val auth = if (cfg.username.isNotBlank()) Credentials.basic(cfg.username, cfg.password) else null
        Http.configureAtStartup(route, auth)
    }

    fun summary(cfg: DesktopProxyConfig = load()): String {
        val isKo = DesktopStrings.resolvedTag().startsWith("ko", ignoreCase = true)
        return when (cfg.kind) {
            AppProxyKind.DIRECT -> if (isKo) "직접 연결 (프록시 사용 안 함)" else "Direct (no proxy)"
            AppProxyKind.WIREGUARD_LOCAL -> "WireGuard (${cfg.host}:${cfg.port})"
            AppProxyKind.SOCKS5 -> "SOCKS5 (${cfg.host}:${cfg.port})"
            AppProxyKind.HTTP -> "HTTP (${cfg.host}:${cfg.port})"
            AppProxyKind.HTTPS -> "HTTPS (${cfg.host}:${cfg.port})"
        }
    }
}

@Composable
internal fun DesktopProxyDialog(onDismiss: () -> Unit) {
    val isKo = DesktopStrings.resolvedTag().startsWith("ko", ignoreCase = true)
    val initial = remember { DesktopProxyStore.load() }
    var kind by remember { mutableStateOf(initial.kind) }
    var host by remember { mutableStateOf(initial.host) }
    var portText by remember { mutableStateOf(initial.port.toString()) }
    var username by remember { mutableStateOf(initial.username) }
    var password by remember { mutableStateOf(initial.password) }
    var wgConfig by remember { mutableStateOf(initial.wireGuardConfig) }
    var savedNotice by remember { mutableStateOf(false) }

    DesktopSettingsPageFrame {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = if (isKo) "WireGuard / 프록시 설정" else "WireGuard / Proxy settings",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = if (isKo) {
                    "YouTube Music 스트리밍 및 API 요청에 사용할 프록시 또는 WireGuard 터널을 설정합니다. 변경 후 앱을 재시작하면 적용됩니다."
                } else {
                    "Configure WireGuard or SOCKS5/HTTP proxy for YouTube Music traffic. Restart the app after saving to apply."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val options = listOf(
                    AppProxyKind.DIRECT to (if (isKo) "직접 연결" else "Direct"),
                    AppProxyKind.WIREGUARD_LOCAL to "WireGuard",
                    AppProxyKind.SOCKS5 to "SOCKS5",
                    AppProxyKind.HTTP to "HTTP",
                )
                options.forEach { (k, label) ->
                    FilterChip(
                        selected = kind == k,
                        onClick = { kind = k; savedNotice = false },
                        label = { Text(label) },
                    )
                }
            }

            if (kind != AppProxyKind.DIRECT) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it; savedNotice = false },
                        label = { Text(if (isKo) "호스트 (예: 127.0.0.1)" else "Host (e.g. 127.0.0.1)") },
                        singleLine = true,
                        modifier = Modifier.weight(2f),
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter(Char::isDigit); savedNotice = false },
                        label = { Text(if (isKo) "포트" else "Port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (kind == AppProxyKind.WIREGUARD_LOCAL) {
                OutlinedTextField(
                    value = wgConfig,
                    onValueChange = { wgConfig = it; savedNotice = false },
                    label = { Text(if (isKo) "WireGuard 설정 (.conf 내용)" else "WireGuard config (.conf)") },
                    placeholder = { Text("[Interface]\nPrivateKey = ...\n[Peer]\nPublicKey = ...\nEndpoint = ...") },
                    minLines = 6,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (kind == AppProxyKind.HTTP || kind == AppProxyKind.SOCKS5) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it; savedNotice = false },
                        label = { Text(if (isKo) "사용자 이름 (선택)" else "Username (optional)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it; savedNotice = false },
                        label = { Text(if (isKo) "비밀번호 (선택)" else "Password (optional)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (savedNotice) {
                Text(
                    text = if (isKo) "저장되었습니다. 앱을 다시 시작하면 프록시 설정이 적용됩니다." else "Saved. Restart Manychord to apply the new proxy route.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = {
                        val parsedPort = portText.toIntOrNull()?.coerceIn(1, 65535) ?: 1080
                        DesktopProxyStore.save(
                            DesktopProxyConfig(
                                kind = kind,
                                host = host.trim().ifBlank { "127.0.0.1" },
                                port = parsedPort,
                                username = username.trim(),
                                password = password,
                                wireGuardConfig = wgConfig.trim(),
                            ),
                        )
                        savedNotice = true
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
