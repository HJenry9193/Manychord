package com.music.manychord.data.sync

import com.music.manychord.platform.HttpRequest
import com.music.manychord.platform.NetHttp
import com.music.manychord.platform.currentTimeMillis
import com.music.manychord.platform.ioDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.random.Random

/**
 * Cross-WAN real-time device sync & remote control (Spotify Connect style).
 *
 * Works across different Wi-Fi networks and cellular (5G/LTE) using a lightweight
 * HTTPS pub/sub relay (default: `https://ntfy.sh`, or any custom ntfy-compatible server).
 * Devices that enter the same pairing code join a private derived topic, exchange live
 * playback state, and send remote playback commands (`PLAY_PAUSE`, `NEXT`, `PREV`, `TRANSFER`).
 */
object HandoffConnect {
    const val DEFAULT_RELAY_BASE = "https://ntfy.sh"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    enum class CommandType { PLAY_PAUSE, NEXT, PREV, TRANSFER }

    @Serializable
    data class RemoteDevice(
        val deviceId: String,
        val deviceName: String,
        val deviceType: String = "other",
        val videoId: String = "",
        val title: String = "",
        val artist: String = "",
        val positionMs: Long = 0L,
        val isPlaying: Boolean = false,
        val updatedAtMs: Long = currentTimeMillis(),
    )

    @Serializable
    data class RemoteCommand(
        val fromDeviceId: String,
        val targetDeviceId: String,
        val type: String,
        val videoId: String = "",
        val title: String = "",
        val artist: String = "",
        val positionMs: Long = 0L,
        val sentAtMs: Long = currentTimeMillis(),
    )

    @Serializable
    internal data class WireEnvelope(
        val kind: String, // "state" | "cmd"
        val device: RemoteDevice? = null,
        val command: RemoteCommand? = null,
    )

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _roomCode = MutableStateFlow("")
    val roomCode: StateFlow<String> = _roomCode.asStateFlow()

    private val _accountId = MutableStateFlow("")
    val accountId: StateFlow<String> = _accountId.asStateFlow()

    private val _relayBase = MutableStateFlow(DEFAULT_RELAY_BASE)
    val relayBase: StateFlow<String> = _relayBase.asStateFlow()

    private val _onlineDevices = MutableStateFlow<List<RemoteDevice>>(emptyList())
    val onlineDevices: StateFlow<List<RemoteDevice>> = _onlineDevices.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _incomingCommands = MutableSharedFlow<RemoteCommand>(extraBufferCapacity = 16)
    val incomingCommands: SharedFlow<RemoteCommand> = _incomingCommands.asSharedFlow()

    private var pollJob: Job? = null
    private var localDeviceId: String = "mc-${Random.nextInt(100000, 999999)}"
    private var lastEventId: String? = null

    fun generateRoomCode(): String = Random.nextInt(100000, 999999).toString()

    /** Deterministic private topic name derived from the user's pairing code. */
    internal fun topicFor(code: String): String {
        val normalized = code.trim().lowercase().replace(Regex("[^a-z0-9]"), "")
        // 64-bit FNV-1a hash so the raw room code is never exposed in the topic URL.
        var h1 = -0x340d631b7bdddcdbL
        var h2 = 0x517cc1b727220a95L
        for (ch in "manychord-connect-v1:$normalized") {
            h1 = (h1 xor ch.code.toLong()) * 0x100000001b3L
            h2 = (h2 xor (ch.code.toLong() * 31L)) * 0x100000001b3L
        }
        val hex1 = h1.toULong().toString(16).padStart(16, '0')
        val hex2 = h2.toULong().toString(16).padStart(16, '0')
        return "mc-$hex1$hex2"
    }

    /** Derives a private, irreversible 32-hex-char token from account ID + password. */
    fun deriveAccountToken(accountId: String, password: String): String {
        val id = accountId.trim().lowercase()
        val pw = password.trim()
        return topicFor("acct:$id:$pw")
    }

    /** Sign in with a Manychord account (ID/email + password) to auto-link all devices across any network. */
    fun signIn(
        scope: CoroutineScope,
        accountId: String,
        password: String,
        deviceName: String,
        deviceType: String,
        relayBaseUrl: String = DEFAULT_RELAY_BASE,
    ): String? {
        val id = accountId.trim()
        if (id.length < 3 || password.trim().length < 4) {
            _lastError.value = "아이디(3자 이상)와 비밀번호(4자 이상)를 입력해 주세요."
            return null
        }
        val token = deriveAccountToken(id, password)
        startWithToken(scope, id, token, deviceName, deviceType, relayBaseUrl)
        return token
    }

    fun startWithToken(
        scope: CoroutineScope,
        accountId: String,
        accountToken: String,
        deviceName: String,
        deviceType: String,
        relayBaseUrl: String = DEFAULT_RELAY_BASE,
    ) {
        if (accountToken.isBlank()) return
        _accountId.value = accountId.trim()
        start(scope, accountToken, deviceName, deviceType, relayBaseUrl)
    }

    fun signOut() {
        stop()
        _accountId.value = ""
        _onlineDevices.value = emptyList()
    }

    fun start(
        scope: CoroutineScope,
        roomCode: String,
        deviceName: String,
        deviceType: String,
        relayBaseUrl: String = DEFAULT_RELAY_BASE,
    ) {
        val cleanCode = roomCode.trim()
        if (cleanCode.length < 4) {
            _lastError.value = "Room code must be at least 4 characters"
            return
        }
        stop()
        _roomCode.value = cleanCode
        _relayBase.value = relayBaseUrl.trim().trimEnd('/').ifBlank { DEFAULT_RELAY_BASE }
        _lastError.value = null
        _connected.value = true
        lastEventId = null

        val topic = topicFor(cleanCode)
        pollJob = scope.launch(ioDispatcher) {
            // Announce this device immediately on join.
            publishEnvelope(
                topic,
                WireEnvelope(
                    kind = "state",
                    device = RemoteDevice(
                        deviceId = localDeviceId,
                        deviceName = deviceName.ifBlank { "Manychord" },
                        deviceType = deviceType.ifBlank { "other" },
                        updatedAtMs = currentTimeMillis(),
                    ),
                ),
            )
            while (isActive) {
                pollOnce(topic)
                delay(4_000L)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        _connected.value = false
    }

    suspend fun publishState(
        deviceName: String,
        deviceType: String,
        videoId: String = "",
        title: String = "",
        artist: String = "",
        positionMs: Long = 0L,
        isPlaying: Boolean = false,
    ): Boolean {
        val code = _roomCode.value
        if (!_connected.value || code.isBlank()) return false
        val topic = topicFor(code)
        val dev = RemoteDevice(
            deviceId = localDeviceId,
            deviceName = deviceName.ifBlank { "Manychord" },
            deviceType = deviceType.ifBlank { "other" },
            videoId = videoId,
            title = title,
            artist = artist,
            positionMs = positionMs,
            isPlaying = isPlaying,
            updatedAtMs = currentTimeMillis(),
        )
        upsertRemoteDevice(dev)
        return publishEnvelope(topic, WireEnvelope(kind = "state", device = dev))
    }

    suspend fun sendCommand(
        targetDeviceId: String,
        type: CommandType,
        videoId: String = "",
        title: String = "",
        artist: String = "",
        positionMs: Long = 0L,
    ): Boolean {
        val code = _roomCode.value
        if (!_connected.value || code.isBlank()) return false
        val topic = topicFor(code)
        val cmd = RemoteCommand(
            fromDeviceId = localDeviceId,
            targetDeviceId = targetDeviceId,
            type = type.name,
            videoId = videoId,
            title = title,
            artist = artist,
            positionMs = positionMs,
            sentAtMs = currentTimeMillis(),
        )
        return publishEnvelope(topic, WireEnvelope(kind = "cmd", command = cmd))
    }

    private suspend fun publishEnvelope(topic: String, envelope: WireEnvelope): Boolean = withContext(ioDispatcher) {
        runCatching {
            val url = "${_relayBase.value}/$topic"
            val body = json.encodeToString(envelope).encodeToByteArray()
            val res = NetHttp.execute(
                HttpRequest(
                    url = url,
                    method = "POST",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = body,
                    bypassProxy = true,
                ),
            )
            if (!res.isSuccessful) {
                _lastError.value = "Relay HTTP ${res.code}"
                return@runCatching false
            }
            _lastError.value = null
            true
        }.getOrElse { e ->
            _lastError.value = e.message ?: "Relay network error"
            false
        }
    }

    private suspend fun pollOnce(topic: String) {
        runCatching {
            val since = lastEventId ?: "10m"
            val url = "${_relayBase.value}/$topic/json?poll=1&since=$since"
            val res = NetHttp.execute(
                HttpRequest(
                    url = url,
                    method = "GET",
                    bypassProxy = true,
                ),
            )
            if (!res.isSuccessful) return
            val lines = res.text().lineSequence().filter { it.isNotBlank() }
            for (line in lines) {
                val obj = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: continue
                val id = obj["id"]?.jsonPrimitive?.contentOrNull
                if (!id.isNullOrBlank()) lastEventId = id
                if (obj["event"]?.jsonPrimitive?.contentOrNull != "message") continue
                val msg = obj["message"]?.jsonPrimitive?.contentOrNull ?: continue
                val env = runCatching { json.decodeFromString<WireEnvelope>(msg) }.getOrNull() ?: continue
                when (env.kind) {
                    "state" -> env.device?.let { upsertRemoteDevice(it) }
                    "cmd" -> env.command?.let { cmd ->
                        if (cmd.fromDeviceId != localDeviceId &&
                            (cmd.targetDeviceId == localDeviceId || cmd.targetDeviceId == "*")
                        ) {
                            _incomingCommands.tryEmit(cmd)
                        }
                    }
                }
            }
        }
    }

    internal fun upsertRemoteDevice(device: RemoteDevice) {
        val updated = (_onlineDevices.value.filterNot { it.deviceId == device.deviceId } + device)
            .sortedByDescending { it.updatedAtMs }
            .take(12)
        _onlineDevices.value = updated
    }
}
