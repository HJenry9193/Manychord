package com.music.manychord.desktop

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Korean when the app or system language is Korean, English otherwise. */
internal fun vpnText(ko: String, en: String): String {
    val lang = DesktopPersistence().string("app_language").orEmpty()
    val isKo = lang.startsWith("ko", ignoreCase = true) || (lang.isBlank() && Locale.getDefault().language == "ko")
    return if (isKo) ko else en
}

/**
 * A WireGuard tunnel for Manychord's own traffic, either only while a sign-in window is open ([Scope.LOGIN]) or for
 * the whole time the app runs ([Scope.ALL]).
 *
 * The tunnel is `laya-wg`, a pure-Go helper built from `desktopApp/native/wireguard` (`CGO_ENABLED=0`). It runs
 * WireGuard inside its own process on a userspace network stack and listens on 127.0.0.1 only. It needs no
 * administrator rights and creates no system VPN, route or network adapter, so nothing outside Manychord goes
 * through it.
 */
internal object DesktopVpn {
    private const val KEY_ENABLED = "vpn_login_enabled"
    private const val KEY_PROFILE = "vpn_wireguard_profile"
    private const val KEY_SCOPE = "vpn_scope"

    private const val UNREACHABLE_PORT = 1

    enum class Scope { LOGIN, ALL }

    const val MAX_PROFILE_CHARS = 8000

    private val persistence: DesktopPersistence get() = DesktopPersistence()

    var enabled: Boolean
        get() = persistence.boolean(KEY_ENABLED, false)
        set(value) = persistence.saveBoolean(KEY_ENABLED, value)

    var scope: Scope
        get() = if (persistence.string(KEY_SCOPE) == "all") Scope.ALL else Scope.LOGIN
        set(value) = persistence.saveString(KEY_SCOPE, if (value == Scope.ALL) "all" else "login")

    @Volatile private var appWideSession: DesktopVpnSession? = null

    @Volatile var appWideError: String? = null
        private set

    val appWideRunning: Boolean get() = appWideSession != null

    private fun savedProfile(): String? = persistence.string(KEY_PROFILE).takeIf { it.isNotBlank() }

    fun hasProfile(): Boolean = savedProfile() != null

    fun saveProfile(text: String) {
        persistence.saveString(KEY_PROFILE, text)
    }

    fun clearProfile() {
        persistence.saveString(KEY_PROFILE, "")
        enabled = false
        DesktopLoginProxy.deactivate()
    }

    fun problemWith(text: String): String? {
        val lower = text.lowercase()
        return when {
            text.length > MAX_PROFILE_CHARS -> vpnText(
                "설정 파일이 너무 깁니다.",
                "That configuration file is too long.",
            )
            "[interface]" !in lower || "[peer]" !in lower || "privatekey" !in lower -> vpnText(
                "WireGuard 설정 파일(.conf)이 아닌 것 같습니다.",
                "That does not look like a WireGuard .conf file.",
            )
            else -> null
        }
    }

    private fun helperFile(): java.io.File? {
        val name = if (DesktopPlatform.isWindows) "laya-wg.exe" else "laya-wg"
        val bytes = DesktopVpn::class.java.getResourceAsStream("/native/$name")?.use { it.readBytes() } ?: return null
        val tag = MessageDigest.getInstance("SHA-256").digest(bytes).take(6).joinToString("") { "%02x".format(it) }
        val folder = java.io.File(System.getProperty("java.io.tmpdir"), "laya-wg")
        folder.mkdirs()
        val stem = name.substringBeforeLast('.')
        val target = java.io.File(folder, "$stem-$tag${name.substring(stem.length)}")
        if (!target.isFile || target.length() != bytes.size.toLong()) {
            val partial = java.io.File(folder, "$stem-$tag.part-${ProcessHandle.current().pid()}")
            partial.writeBytes(bytes)
            runCatching { Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            runCatching { partial.delete() }
            if (!target.isFile) return null
        }
        target.setExecutable(true)
        sweep(folder, keep = target)
        return target
    }

    private fun sweep(folder: java.io.File, keep: java.io.File) {
        folder.listFiles()?.forEach { file ->
            if (file != keep && file.name.startsWith("laya-wg")) runCatching { file.delete() }
        }
    }

    fun start(check: Boolean): Result<DesktopVpnSession> = runCatching {
        val profile = savedProfile() ?: throw IOException(
            vpnText("저장된 WireGuard 설정이 없습니다.", "No WireGuard configuration is saved."),
        )
        val program = helperFile() ?: throw IOException(
            vpnText(
                "이 빌드에는 VPN 구성 요소(laya-wg)가 들어 있지 않습니다.",
                "This build does not include the VPN component (laya-wg).",
            ),
        )
        val process = ProcessBuilder(program.absolutePath)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            val request = buildJsonObject {
                put("profile", profile)
                put("openConnect", true)
                put("check", check)
                put("ownerPid", ProcessHandle.current().pid())
            }.toString()
            process.outputStream.write((request + "\n").toByteArray(Charsets.UTF_8))
            process.outputStream.flush()

            val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
            val line: String? = try {
                CompletableFuture.supplyAsync { runCatching { reader.readLine() }.getOrNull() }
                    .get(if (check) 40L else 25L, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                throw IOException(vpnText("VPN 응답 시간이 초과되었습니다.", "The VPN took too long to start."))
            } catch (e: ExecutionException) {
                throw IOException(e.cause?.message ?: e.message)
            }
            if (line == null) {
                throw IOException(
                    vpnText("VPN 구성 요소가 응답 없이 종료되었습니다.", "The VPN component exited without answering."),
                )
            }

            val answer = Json.parseToJsonElement(line).jsonObject
            if (answer["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                throw IOException(
                    answer["error"]?.jsonPrimitive?.contentOrNull
                        ?: vpnText("VPN을 시작하지 못했습니다.", "The VPN could not start."),
                )
            }
            val port = answer["port"]?.jsonPrimitive?.intOrNull
                ?: throw IOException(vpnText("VPN 포트를 알 수 없습니다.", "The VPN did not report a port."))
            DesktopVpnSession(
                process = process,
                port = port,
                tunnel = answer["tunnel"]?.jsonPrimitive?.booleanOrNull,
                lookupMs = answer["lookupMs"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        } catch (t: Throwable) {
            runCatching { process.destroyForcibly() }
            throw t
        }
    }

    fun test(): Result<String> = start(check = true).mapCatching { session ->
        session.use {
            when (it.tunnel) {
                true -> vpnText(
                    "VPN 연결이 정상입니다. (이름 조회 ${it.lookupMs}ms)",
                    "The VPN works. (name lookup ${it.lookupMs} ms)",
                )
                else -> vpnText(
                    "VPN 구성 요소는 시작되었지만 서버가 응답하지 않았습니다. 키, 엔드포인트 주소, 방화벽을 확인해 주세요.",
                    "The VPN component started but the server did not answer. Check the keys, the endpoint address and any firewall.",
                )
            }
        }
    }

    fun startAppWideIfEnabled() {
        if (!enabled || scope != Scope.ALL || !hasProfile()) return
        start(check = false).fold(
            onSuccess = { session ->
                appWideSession = session
                DesktopLoginProxy.activate(session.port)
                runCatching { DesktopTrackLog.log("vpn: Manychord traffic is routed through the WireGuard tunnel (127.0.0.1:${session.port})") }
            },
            onFailure = { error ->
                appWideError = error.message
                DesktopLoginProxy.deactivate()
                runCatching { DesktopTrackLog.log("vpn: the tunnel could not start (${error.message}); falling back to direct connection") }
            },
        )
    }

    fun beginSignIn(): AutoCloseable? {
        if (!enabled || scope != Scope.LOGIN || !hasProfile()) return null
        val session = start(check = false).getOrElse {
            throw IllegalStateException(
                vpnText(
                    "VPN을 시작하지 못해 로그인을 중단했습니다: ${it.message}",
                    "Sign-in was stopped because the VPN could not start: ${it.message}",
                ),
            )
        }
        DesktopLoginProxy.activate(session.port)
        DesktopTrackLog.log("sign-in: sign-in window routed through the app's WireGuard tunnel")
        return AutoCloseable {
            DesktopLoginProxy.deactivate()
            session.close()
        }
    }
}

internal class DesktopVpnSession(
    private val process: Process,
    val port: Int,
    val tunnel: Boolean?,
    val lookupMs: Long,
) : AutoCloseable {
    override fun close() {
        runCatching { process.outputStream.close() }
        runCatching { if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly() }
    }
}

internal object DesktopLoginProxy : ProxySelector() {
    @Volatile private var proxy: Proxy? = null
    @Volatile private var original: ProxySelector? = null

    private val _revision = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** Increments whenever the active WireGuard proxy port changes, so live feeds can refresh over the new route. */
    val revision: kotlinx.coroutines.flow.StateFlow<Int> = _revision

    fun install() {
        val current = ProxySelector.getDefault()
        if (current !== this) original = current
        ProxySelector.setDefault(this)
    }

    fun activate(port: Int) {
        val next = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        val changed = proxy != next
        proxy = next
        if (changed) {
            com.music.manychord.data.Http.evictConnections()
            _revision.value++
        }
    }

    fun deactivate() {
        val changed = proxy != null
        proxy = null
        if (changed) {
            com.music.manychord.data.Http.evictConnections()
            _revision.value++
        }
    }

    /** Returns `http://127.0.0.1:<port>` while the local WireGuard CONNECT proxy is active, for FFmpeg's `http_proxy` option. */
    fun activeHttpProxyUrl(): String? {
        val addr = proxy?.address() as? InetSocketAddress ?: return null
        return "http://${addr.hostString}:${addr.port}"
    }

    override fun select(uri: URI?): List<Proxy> {
        val active = proxy
        if (active != null && uri != null && shouldTunnel(uri)) return listOf(active)
        return original?.select(uri) ?: listOf(Proxy.NO_PROXY)
    }

    private fun shouldTunnel(uri: URI): Boolean {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "wss") return false
        val host = uri.host ?: return false
        val name = host.lowercase()
        if (DIRECT_HOSTS.any { name == it || name.endsWith(".$it") }) return false
        return !isLocal(host)
    }

    private val DIRECT_HOSTS = setOf("translate.googleapis.com", "inputtools.google.com", "zarz.moe")

    override fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) {
        original?.connectFailed(uri, address, failure)
    }

    private fun isLocal(rawHost: String): Boolean {
        val host = rawHost.trim('[', ']').lowercase()
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan")) return true
        if (!host.contains('.') && !host.contains(':')) return true
        if (host.contains(':')) {
            return host == "::1" || host.startsWith("fe80") || host.startsWith("fc") || host.startsWith("fd")
        }
        val parts = host.split('.')
        val octets = parts.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
        if (parts.size == 4 && octets.size == 4) {
            val a = octets[0]
            val b = octets[1]
            return a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) || (a == 192 && b == 168)
        }
        return false
    }
}
