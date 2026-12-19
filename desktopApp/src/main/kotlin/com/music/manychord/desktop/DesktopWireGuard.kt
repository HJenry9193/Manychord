package com.music.manychord.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.SecureRandom
import java.util.Base64

/**
 * App-local WireGuard engine for Desktop (macOS, Linux, Windows), ported from Laya-macos-port.
 * Runs wireguard-go + gVisor netstack in-process via JNA (`ytmuwg` shared library) and exposes
 * an authenticated loopback SOCKS5 / HTTP CONNECT proxy on 127.0.0.1 for this process only.
 */
internal object DesktopWireGuard {
    private const val STALE_HANDSHAKE_SEC = 180L

    data class Summary(
        val addresses: List<String>,
        val dns: List<String>,
        val endpoint: String,
        val allowedIps: List<String>,
        val mtu: Int,
        val presharedKey: Boolean,
    )

    data class StartedTunnel(
        val port: Int,
        val user: String,
        val pass: String,
    )

    sealed interface State {
        data object Off : State
        data object Starting : State
        data class Running(val port: Int, val handshakeAgeSec: Long, val rxBytes: Long, val txBytes: Long) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()

    @Suppress("FunctionName")
    private interface Engine : Library {
        fun YTMUWGInspect(text: String): Pointer?
        fun YTMUWGStart(text: String, user: String, pass: String, listenerFd: Int, port: Int): Int
        fun YTMUWGStatus(): Pointer?
        fun YTMUWGRebind(): Int
        fun YTMUWGRedact(text: String): Pointer?
        fun YTMUWGStop()
        fun YTMUWGFree(p: Pointer?)
    }

    private val engine: Engine? by lazy {
        runCatching {
            Native.load(
                DesktopAnalysisRuntime.nativePath("ytmuwg"),
                Engine::class.java,
                mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"),
            )
        }.onFailure {
            DesktopTrackLog.log("wireguard: native engine library unavailable (${it.javaClass.simpleName})")
        }.getOrNull()
    }

    val supported: Boolean get() = engine != null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdog: Job? = null
    private val json = Json { ignoreUnknownKeys = true }

    private fun Engine.take(p: Pointer?): String? = p?.let {
        try { it.getString(0, "UTF-8") } finally { YTMUWGFree(it) }
    }

    private fun redact(text: String): String = engine?.let { e -> e.take(e.YTMUWGRedact(text)) } ?: "error"

    fun inspect(conf: String): Result<Summary> = runCatching {
        val e = engine ?: error("WireGuard native engine is not bundled in this build")
        val obj = json.parseToJsonElement(e.take(e.YTMUWGInspect(conf)) ?: error("no answer")).jsonObject
        if (obj["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            error(redact(obj["error"]?.jsonPrimitive?.content ?: "invalid profile"))
        }
        Summary(
            addresses = obj["addresses"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
            dns = obj["dns"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
            endpoint = obj["endpoint"]?.jsonPrimitive?.content.orEmpty(),
            allowedIps = obj["allowedIPs"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
            mtu = obj["mtu"]?.jsonPrimitive?.intOrNull ?: 0,
            presharedKey = obj["presharedKey"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    /**
     * Synchronously starts the in-process WireGuard engine at app launch so `Http.configureAtStartup`
     * can bind immediately to the allocated loopback port and random credentials.
     */
    fun startBlocking(conf: String): Result<StartedTunnel> = runCatching {
        stopEngine()
        _state.value = State.Starting
        val e = engine ?: error("WireGuard native engine unavailable")
        if (conf.isBlank()) error("No WireGuard .conf profile configured")
        val user = randomToken()
        val pass = randomToken()
        val port = e.YTMUWGStart(conf, user, pass, -1, 0)
        if (port <= 0) {
            val status = e.take(e.YTMUWGStatus())?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
            val msg = redact(status?.get("error")?.jsonPrimitive?.content ?: "WireGuard engine did not start")
            _state.value = State.Failed(msg)
            error(msg)
        }
        _state.value = State.Running(port, -1, 0, 0)
        DesktopTrackLog.log("wireguard: desktop engine started on 127.0.0.1:$port")
        startWatchdog(port)
        StartedTunnel(port, user, pass)
    }.onFailure { err ->
        val msg = err.message ?: "WireGuard failed to start"
        _state.value = State.Failed(msg)
        DesktopTrackLog.log("wireguard: $msg")
    }

    fun stop() {
        stopEngine()
        _state.value = State.Off
    }

    private fun stopEngine() {
        watchdog?.cancel()
        watchdog = null
        engine?.YTMUWGStop()
    }

    private fun startWatchdog(port: Int) {
        watchdog = scope.launch {
            var lastRebind = 0L
            while (isActive) {
                delay(5_000)
                val e = engine ?: break
                val status = e.take(e.YTMUWGStatus())
                    ?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: continue
                if (status["running"]?.jsonPrimitive?.booleanOrNull != true) {
                    _state.value = State.Failed("WireGuard stopped")
                    break
                }
                val age = status["handshakeAgeSec"]?.jsonPrimitive?.longOrNull ?: -1
                _state.value = State.Running(
                    port = port,
                    handshakeAgeSec = age,
                    rxBytes = status["wgRxBytes"]?.jsonPrimitive?.longOrNull ?: 0,
                    txBytes = status["wgTxBytes"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                val now = System.currentTimeMillis()
                if (age > STALE_HANDSHAKE_SEC && now - lastRebind > 60_000) {
                    lastRebind = now
                    e.YTMUWGRebind()
                }
            }
        }
    }

    private fun randomToken(): String {
        val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
