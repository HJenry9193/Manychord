package com.music.manychord.data.handoff

import com.music.manychord.data.DebugLog as Log
import com.music.manychord.data.model.Song
import com.music.manychord.platform.HttpRequest
import com.music.manychord.platform.NetHttp
import com.music.manychord.platform.currentTimeMillis
import com.music.manychord.platform.hmacSha256
import com.music.manychord.platform.ioDispatcher
import com.music.manychord.platform.sha256
import com.russhwolf.settings.Settings
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Minimal key-value backing store for Handoff credentials and device identity. */
interface HandoffStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

class SettingsHandoffStore(private val settings: Settings) : HandoffStore {
    override fun get(key: String): String? = settings.getStringOrNull(key)
    override fun put(key: String, value: String) {
        if (value.isEmpty()) settings.remove(key) else settings.putString(key, value)
    }
}

/**
 * Cross-platform, cross-network (Wi-Fi / 5G / LTE / Ethernet) real-time Handoff manager.
 *
 * Architecture:
 * - **Transport**: Persistent WebSocket stream (`wss://ntfy.sh/<topic>/ws`) for <50 ms live push
 *   delivery + JSON `POST https://ntfy.sh` (`{"topic": ..., "message": ...}`) for publishing.
 * - **Security**: Account ID + Password derive two independent 256-bit SHA-256 keys (`topic` and
 *   `macKey`). Raw password is never stored or transmitted. Every packet is authenticated with
 *   `HMAC-SHA256(macKey, payloadJson)`.
 * - **Discovery Handshake**: On WebSocket `"open"` (and every 35 s), broadcasts a `"ping"` frame;
 *   every online peer immediately responds with its fresh `"state"` snapshot, solving cold-join
 *   discovery with zero server-side history reliance.
 * - **Takeover ("이어듣기")**: Clicking "이어듣기" on Device B computes Device A's interpolated
 *   live `positionMs`, sends a signed `"takeover"` frame so Device A automatically pauses, and
 *   starts playing that exact `Song` at `positionMs` on Device B.
 */
object HandoffManager {
    private const val TAG = "Handoff"
    const val DEFAULT_RELAY_HTTP = "https://ntfy.sh"

    private const val KEY_DEVICE_ID = "handoff_v2_device_id"
    private const val KEY_DEVICE_NAME = "handoff_v2_device_name"
    private const val KEY_DEVICE_TYPE = "handoff_v2_device_type"
    private const val KEY_ACCOUNT_ID = "handoff_v2_account_id"
    private const val KEY_TOPIC = "handoff_v2_topic"
    private const val KEY_MAC_HEX = "handoff_v2_mac_hex"

    /** Devices unseen for longer than 95s (despite 35s pings & 15s playing heartbeats) are pruned. */
    private const val STALE_DEVICE_TIMEOUT_MS = 95_000L
    private const val PLAYING_HEARTBEAT_MS = 15_000L
    private const val DISCOVERY_PING_INTERVAL_MS = 35_000L

    enum class ConnectionState { SIGNED_OUT, CONNECTING, LIVE, RECONNECTING, ERROR }

    data class LocalPlayback(
        val song: Song?,
        val positionMs: Long,
        val durationMs: Long,
        val isPlaying: Boolean,
    )

    @Serializable
    data class DeviceState(
        val deviceId: String,
        val deviceName: String,
        /** One of: "phone", "laptop", "desktop", "tablet". */
        val deviceType: String = "phone",
        val videoId: String = "",
        val title: String = "",
        val artist: String = "",
        val thumbnailUrl: String? = null,
        val durationText: String? = null,
        val artistId: String? = null,
        val albumId: String? = null,
        val albumName: String? = null,
        val isVideo: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val isPlaying: Boolean = false,
        /** True when this device auto-paused because another device took over playback. */
        val handedOff: Boolean = false,
        /** Monotonic per-sender sequence number to reject out-of-order HTTP responses. */
        val seq: Long = 0L,
        /** Sender's wall-clock `currentTimeMillis()` when `positionMs` was sampled. */
        val sampledAtMs: Long = 0L,
        /** Receiver's local `currentTimeMillis()` when this packet arrived (avoids clock skew!). */
        val receivedAtMs: Long = 0L,
    ) {
        /** Live interpolated playback position on the receiver using receiver-local elapsed time. */
        fun livePositionMs(nowMs: Long = currentTimeMillis()): Long {
            val base = positionMs.coerceAtLeast(0L)
            if (!isPlaying || videoId.isBlank() || receivedAtMs <= 0L) return base
            val elapsed = (nowMs - receivedAtMs).coerceIn(0L, 60_000L)
            val raw = base + elapsed
            return if (durationMs > 0L) raw.coerceAtMost(durationMs) else raw
        }

        fun toSong(): Song? {
            if (videoId.isBlank() || title.isBlank()) return null
            return Song(
                videoId = videoId,
                title = title,
                artist = artist,
                thumbnailUrl = thumbnailUrl,
                durationText = durationText,
                artistId = artistId,
                albumId = albumId,
                albumName = albumName,
                isVideo = isVideo,
            )
        }
    }

    @Serializable
    internal data class WirePayload(
        val kind: String, // "ping" | "state" | "bye" | "takeover"
        val senderId: String,
        val targetId: String = "",
        val state: DeviceState? = null,
        val sentAtMs: Long = 0L,
    )

    @Serializable
    internal data class SignedPacket(
        val payload: String,
        val sig: String,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Process-lifetime scope — never tied to a Compose dialog or screen! */
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val wsClient by lazy { createHandoffWsClient() }

    @Volatile private var store: HandoffStore? = null
    @Volatile private var localSnapshotProvider: (() -> LocalPlayback?)? = null
    @Volatile private var resumeHandler: ((Song, Long) -> Unit)? = null
    @Volatile private var pauseLocalHandler: (() -> Unit)? = null

    private var socketJob: Job? = null
    private var heartbeatJob: Job? = null
    private var debouncePublishJob: Job? = null
    private val publishMutex = Mutex()
    private val seqLock = kotlinx.atomicfu.locks.SynchronizedObject()
    private var nextSeq: Long = 0L

    @Volatile private var handedOffVideoId: String = ""
    @Volatile private var lastPublishedVideoId: String = ""
    @Volatile private var lastPublishedPlaying: Boolean = false
    @Volatile private var lastPublishedPosMs: Long = 0L
    @Volatile private var lastPublishedAtMs: Long = 0L
    @Volatile private var lastSocketFrameAtMs: Long = 0L

    private fun nextSequence(): Long = kotlinx.atomicfu.locks.synchronized(seqLock) { ++nextSeq }

    private val _deviceId = MutableStateFlow("")
    val deviceId: StateFlow<String> = _deviceId.asStateFlow()

    private val _deviceName = MutableStateFlow("Manychord")
    val deviceName: StateFlow<String> = _deviceName.asStateFlow()

    private val _deviceType = MutableStateFlow("phone")
    val deviceType: StateFlow<String> = _deviceType.asStateFlow()

    private val _accountId = MutableStateFlow("")
    val accountId: StateFlow<String> = _accountId.asStateFlow()

    private val _connectionState = MutableStateFlow(ConnectionState.SIGNED_OUT)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    /** All OTHER online devices signed into the same account (never includes this device). */
    private val _otherDevices = MutableStateFlow<List<DeviceState>>(emptyList())
    val otherDevices: StateFlow<List<DeviceState>> = _otherDevices.asStateFlow()

    /** Best candidate remote device currently playing (or most recently paused with a valid track). */
    private val _primaryRemote = MutableStateFlow<DeviceState?>(null)
    val primaryRemote: StateFlow<DeviceState?> = _primaryRemote.asStateFlow()

    @Volatile private var activeTopic: String = ""
    @Volatile private var activeMacKey: ByteArray = ByteArray(0)

    /**
     * Initializes persistent identity & credentials and auto-connects immediately if signed in.
     * Safe to call multiple times; subsequent calls update defaults only if not already initialized.
     */
    @OptIn(ExperimentalUuidApi::class)
    fun init(
        backingStore: HandoffStore,
        defaultDeviceName: String,
        defaultDeviceType: String,
    ) {
        val alreadyInit = store != null
        store = backingStore

        val existingId = backingStore.get(KEY_DEVICE_ID)?.takeIf { it.isNotBlank() }
            ?: Uuid.random().toString().also { backingStore.put(KEY_DEVICE_ID, it) }
        _deviceId.value = existingId

        val savedName = backingStore.get(KEY_DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: defaultDeviceName.ifBlank { "Manychord" }.also { backingStore.put(KEY_DEVICE_NAME, it) }
        _deviceName.value = savedName

        val savedType = backingStore.get(KEY_DEVICE_TYPE)?.takeIf { it.isNotBlank() }
            ?: defaultDeviceType.ifBlank { "phone" }.also { backingStore.put(KEY_DEVICE_TYPE, it) }
        _deviceType.value = savedType

        if (!alreadyInit) {
            val savedAccount = backingStore.get(KEY_ACCOUNT_ID).orEmpty()
            val savedTopic = backingStore.get(KEY_TOPIC).orEmpty()
            val savedMacHex = backingStore.get(KEY_MAC_HEX).orEmpty()
            if (savedAccount.isNotBlank() && savedTopic.isNotBlank() && savedMacHex.length == 64) {
                _accountId.value = savedAccount
                activeTopic = savedTopic
                activeMacKey = hexToBytes(savedMacHex)
                startConnectionLoop()
            }
        }
    }

    /** Registers this platform's live playback reader & takeover handlers. */
    fun bindPlayback(
        snapshotProvider: () -> LocalPlayback?,
        onResumeHere: (Song, Long) -> Unit,
        onPauseLocal: () -> Unit,
    ) {
        localSnapshotProvider = snapshotProvider
        resumeHandler = onResumeHere
        pauseLocalHandler = onPauseLocal
        if (isSignedIn()) {
            notifyLocalPlaybackChanged(force = true)
        }
    }

    fun isSignedIn(): Boolean = _accountId.value.isNotBlank() && activeTopic.isNotBlank() && activeMacKey.isNotEmpty()

    fun updateDeviceProfile(name: String, type: String) {
        val cleanName = name.trim().ifBlank { _deviceName.value }
        val cleanType = type.trim().ifBlank { _deviceType.value }
        _deviceName.value = cleanName
        _deviceType.value = cleanType
        store?.put(KEY_DEVICE_NAME, cleanName)
        store?.put(KEY_DEVICE_TYPE, cleanType)
        if (isSignedIn()) {
            notifyLocalPlaybackChanged(force = true)
        }
    }

    /**
     * Signs in with [rawAccountId] and [rawPassword], persists derived keys (never raw password),
     * and starts real-time WebSocket synchronization immediately.
     */
    fun signIn(rawAccountId: String, rawPassword: String): Boolean {
        val id = rawAccountId.trim()
        val pw = rawPassword.trim()
        if (id.length < 2) {
            _lastError.value = "계정 아이디를 2자 이상 입력해 주세요."
            return false
        }
        if (pw.length < 4) {
            _lastError.value = "비밀번호를 4자 이상 입력해 주세요."
            return false
        }
        val normId = id.lowercase()
        val topicHash = bytesToHex(sha256("manychord-handoff-topic-v2:$normId:$pw".encodeToByteArray()))
        val macBytes = sha256("manychord-handoff-mac-v2:$normId:$pw".encodeToByteArray())
        val topic = "mc-${topicHash.take(28)}"
        val macHex = bytesToHex(macBytes)

        val prevTopic = activeTopic
        val prevMac = activeMacKey
        val myId = _deviceId.value
        if (prevTopic.isNotBlank() && prevTopic != topic && prevMac.isNotEmpty() && myId.isNotBlank()) {
            scope.launch {
                publishRaw(
                    topic = prevTopic,
                    macKey = prevMac,
                    payload = WirePayload(kind = "bye", senderId = myId, sentAtMs = currentTimeMillis()),
                )
            }
        }

        _accountId.value = id
        activeTopic = topic
        activeMacKey = macBytes
        handedOffVideoId = ""
        _lastError.value = null
        _otherDevices.value = emptyList()
        _primaryRemote.value = null

        store?.put(KEY_ACCOUNT_ID, id)
        store?.put(KEY_TOPIC, topic)
        store?.put(KEY_MAC_HEX, macHex)

        startConnectionLoop()
        return true
    }

    fun signOut() {
        val oldTopic = activeTopic
        val oldMac = activeMacKey
        val myId = _deviceId.value
        if (oldTopic.isNotBlank() && oldMac.isNotEmpty() && myId.isNotBlank()) {
            scope.launch {
                publishRaw(
                    topic = oldTopic,
                    macKey = oldMac,
                    payload = WirePayload(kind = "bye", senderId = myId, sentAtMs = currentTimeMillis()),
                )
            }
        }
        socketJob?.cancel()
        socketJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        debouncePublishJob?.cancel()
        debouncePublishJob = null

        activeTopic = ""
        activeMacKey = ByteArray(0)
        _accountId.value = ""
        _connectionState.value = ConnectionState.SIGNED_OUT
        _lastError.value = null
        _otherDevices.value = emptyList()
        _primaryRemote.value = null

        store?.put(KEY_ACCOUNT_ID, "")
        store?.put(KEY_TOPIC, "")
        store?.put(KEY_MAC_HEX, "")
    }

    /** Called when an app returns from OS background suspension (especially iOS) to heal half-open sockets. */
    fun onForeground() {
        if (!isSignedIn()) return
        val now = currentTimeMillis()
        if (socketJob?.isActive != true || (lastSocketFrameAtMs > 0L && now - lastSocketFrameAtMs > 45_000L)) {
            startConnectionLoop()
        } else {
            refreshNow()
        }
    }

    /** Manually triggers a fresh discovery ping + local state broadcast. */
    fun refreshNow() {
        if (!isSignedIn()) return
        scope.launch {
            sendPing()
            publishCurrentLocalState()
        }
    }

    /**
     * Called by Android, iOS, and Desktop whenever local track, play/pause, or seek position changes.
     */
    fun notifyLocalPlaybackChanged(force: Boolean = false) {
        if (!isSignedIn()) return
        val snap = localSnapshotProvider?.invoke()
        val vid = snap?.song?.videoId.orEmpty()
        val playing = snap?.isPlaying == true
        val pos = snap?.positionMs ?: 0L
        val now = currentTimeMillis()

        // Clear takeover suppression once local playback resumes or changes track.
        if (handedOffVideoId.isNotEmpty() && (playing || (vid.isNotEmpty() && vid != handedOffVideoId))) {
            handedOffVideoId = ""
        }

        if (!force) {
            val expectedPos = if (lastPublishedPlaying) {
                lastPublishedPosMs + (now - lastPublishedAtMs).coerceAtLeast(0L)
            } else {
                lastPublishedPosMs
            }
            val sameTrackAndState = vid == lastPublishedVideoId && playing == lastPublishedPlaying
            val minorDrift = abs(pos - expectedPos) < 2_500L
            if (sameTrackAndState && minorDrift && (now - lastPublishedAtMs) < PLAYING_HEARTBEAT_MS) {
                return
            }
        }

        debouncePublishJob?.cancel()
        debouncePublishJob = scope.launch {
            delay(120L)
            publishCurrentLocalState()
        }
    }

    /**
     * Resumes [remote]'s currently playing/paused track on THIS device at its exact interpolated
     * live position, and sends a `"takeover"` packet so [remote] automatically pauses.
     */
    fun resumeOnThisDevice(remote: DeviceState): Boolean {
        val song = remote.toSong() ?: return false
        val handler = resumeHandler ?: return false
        val now = currentTimeMillis()
        val startAtMs = remote.livePositionMs(now)

        // Optimistically mark the remote device as paused & handed-off locally so its playhead stops
        // advancing and its paused track doesn't re-popup as a floating banner when our song advances.
        upsertOtherDevice(
            remote.copy(
                isPlaying = false,
                handedOff = true,
                positionMs = startAtMs,
                sampledAtMs = maxOf(remote.sampledAtMs, now),
                receivedAtMs = now,
            ),
            bypassOrderCheck = true,
        )

        // Tell the remote device to pause so both devices don't play simultaneously.
        if (remote.isPlaying && isSignedIn()) {
            scope.launch {
                publishSigned(
                    WirePayload(
                        kind = "takeover",
                        senderId = _deviceId.value,
                        targetId = remote.deviceId,
                        sentAtMs = currentTimeMillis(),
                    ),
                )
            }
        }
        handler.invoke(song, startAtMs)
        return true
    }

    private fun startConnectionLoop() {
        socketJob?.cancel()
        heartbeatJob?.cancel()

        val topic = activeTopic
        if (topic.isBlank()) return

        _connectionState.value = ConnectionState.CONNECTING

        socketJob = scope.launch {
            var attempt = 0
            while (isActive && activeTopic == topic) {
                try {
                    val wsUrl = wsUrlFor(DEFAULT_RELAY_HTTP, topic)
                    wsClient.webSocket(urlString = wsUrl) {
                        attempt = 0
                        lastSocketFrameAtMs = currentTimeMillis()
                        _connectionState.value = ConnectionState.LIVE
                        _lastError.value = null

                        // Announce ourselves and ask all online peers for their current state immediately!
                        launch {
                            publishCurrentLocalState()
                            sendPing()
                        }

                        // ntfy.sh sends keepalive frames every ~45-55s AND echoes our 35s HTTP pings;
                        // a 65s read watchdog deterministically detects half-open sockets (especially on iOS).
                        while (isActive) {
                            val frame = withTimeout(65_000L) { incoming.receive() }
                            lastSocketFrameAtMs = currentTimeMillis()
                            val text = (frame as? Frame.Text)?.readText() ?: continue
                            handleNtfyFrame(text)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "WebSocket disconnected (${t.message}), will reconnect")
                    if (activeTopic == topic) {
                        _connectionState.value = if (attempt == 0) ConnectionState.RECONNECTING else ConnectionState.ERROR
                        _lastError.value = t.message
                    }
                }
                if (!isActive || activeTopic != topic) break
                val backoffMs = when (attempt++) {
                    0 -> 1_000L
                    1 -> 2_500L
                    2 -> 5_000L
                    else -> 10_000L
                }
                delay(backoffMs)
            }
        }

        heartbeatJob = scope.launch {
            var lastPingMs = currentTimeMillis()
            while (isActive && activeTopic == topic) {
                delay(5_000L)
                pruneStaleDevices()
                val now = currentTimeMillis()
                val snap = localSnapshotProvider?.invoke()
                if (snap?.isPlaying == true && snap.song != null && (now - lastPublishedAtMs) >= PLAYING_HEARTBEAT_MS) {
                    publishCurrentLocalState()
                }
                if (now - lastPingMs >= DISCOVERY_PING_INTERVAL_MS) {
                    lastPingMs = now
                    sendPing()
                }
            }
        }
    }

    internal fun handleNtfyFrame(rawLine: String) {
        val obj = runCatching { json.parseToJsonElement(rawLine) as? JsonObject }.getOrNull() ?: return
        val event = obj["event"]?.jsonPrimitive?.contentOrNull ?: return
        if (event != "message") return
        val messageStr = obj["message"]?.jsonPrimitive?.contentOrNull ?: return
        handleSignedPacketJson(messageStr)
    }

    internal fun handleSignedPacketJson(messageStr: String) {
        val macKey = activeMacKey
        if (macKey.isEmpty()) return
        val signed = runCatching { json.decodeFromString<SignedPacket>(messageStr) }.getOrNull() ?: return
        val expectedSig = bytesToHex(hmacSha256(macKey, signed.payload.encodeToByteArray()))
        if (!constantTimeEquals(expectedSig, signed.sig)) {
            Log.w(TAG, "Dropped packet with invalid HMAC signature")
            return
        }
        val wire = runCatching { json.decodeFromString<WirePayload>(signed.payload) }.getOrNull() ?: return
        val myId = _deviceId.value
        if (wire.senderId.isBlank() || wire.senderId == myId) return

        when (wire.kind) {
            "ping" -> {
                // Another device on our account just came online or refreshed — send our live state immediately!
                scope.launch { publishCurrentLocalState() }
            }
            "state" -> {
                val incomingState = wire.state ?: return
                val stamped = incomingState.copy(receivedAtMs = currentTimeMillis())
                upsertOtherDevice(stamped)
            }
            "bye" -> {
                removeOtherDevice(wire.senderId)
            }
            "takeover" -> {
                if (wire.targetId == myId) {
                    val currentVid = localSnapshotProvider?.invoke()?.song?.videoId.orEmpty()
                    handedOffVideoId = currentVid
                    pauseLocalHandler?.invoke()
                    scope.launch {
                        delay(150L)
                        publishCurrentLocalState()
                    }
                }
            }
        }
    }

    private fun recomputePrimary(devices: List<DeviceState>): DeviceState? =
        devices.firstOrNull { it.videoId.isNotBlank() && !it.handedOff }

    private fun upsertOtherDevice(device: DeviceState, bypassOrderCheck: Boolean = false) {
        if (device.deviceId == _deviceId.value) return
        val now = currentTimeMillis()
        var updatedList: List<DeviceState> = emptyList()
        _otherDevices.update { current ->
            val existing = current.firstOrNull { it.deviceId == device.deviceId }
            if (!bypassOrderCheck && existing != null) {
                // Drop out-of-order HTTP packets from the same sender boot or older wall-clock sample.
                val olderSample = existing.sampledAtMs > 0L && device.sampledAtMs > 0L &&
                    device.sampledAtMs < existing.sampledAtMs - 500L
                val olderSeqSameWindow = existing.seq > 0L && device.seq > 0L &&
                    abs(device.sampledAtMs - existing.sampledAtMs) < 5_000L &&
                    device.seq < existing.seq
                if (olderSample || olderSeqSameWindow) {
                    updatedList = current
                    return@update current
                }
            }
            val fresh = (current.filterNot { it.deviceId == device.deviceId } + device)
                .filter { now - it.receivedAtMs <= STALE_DEVICE_TIMEOUT_MS }
                .sortedWith(
                    compareByDescending<DeviceState> { it.isPlaying && it.videoId.isNotBlank() }
                        .thenByDescending { it.videoId.isNotBlank() && !it.handedOff }
                        .thenByDescending { it.videoId.isNotBlank() }
                        .thenByDescending { it.receivedAtMs },
                )
            updatedList = fresh
            fresh
        }
        _primaryRemote.value = recomputePrimary(updatedList)
    }

    private fun removeOtherDevice(peerId: String) {
        var updatedList: List<DeviceState> = emptyList()
        _otherDevices.update { current ->
            val remaining = current.filterNot { it.deviceId == peerId }
            updatedList = remaining
            remaining
        }
        _primaryRemote.value = recomputePrimary(updatedList)
    }

    private fun pruneStaleDevices() {
        val now = currentTimeMillis()
        var changed = false
        var updatedList: List<DeviceState> = emptyList()
        _otherDevices.update { current ->
            if (current.isEmpty()) return@update current
            val filtered = current.filter { now - it.receivedAtMs <= STALE_DEVICE_TIMEOUT_MS }
            if (filtered.size != current.size) {
                changed = true
                updatedList = filtered
                filtered
            } else {
                current
            }
        }
        if (changed) {
            _primaryRemote.value = recomputePrimary(updatedList)
        }
    }

    private suspend fun sendPing() {
        val myId = _deviceId.value
        if (myId.isBlank()) return
        publishSigned(
            WirePayload(
                kind = "ping",
                senderId = myId,
                sentAtMs = currentTimeMillis(),
            ),
        )
    }

    private suspend fun publishCurrentLocalState(): Boolean = publishMutex.withLock {
        val myId = _deviceId.value
        if (myId.isBlank() || !isSignedIn()) return@withLock false
        val snap = localSnapshotProvider?.invoke()
        val song = snap?.song
        val now = currentTimeMillis()
        val pos = (snap?.positionMs ?: 0L).coerceAtLeast(0L)
        val dur = (snap?.durationMs ?: 0L).coerceAtLeast(0L)
        val playing = snap?.isPlaying == true && song != null
        val vid = song?.videoId.orEmpty()
        if (playing) handedOffVideoId = ""
        val isHandedOff = !playing && vid.isNotEmpty() && vid == handedOffVideoId

        val state = DeviceState(
            deviceId = myId,
            deviceName = _deviceName.value,
            deviceType = _deviceType.value,
            videoId = vid,
            title = song?.title.orEmpty(),
            artist = song?.artist.orEmpty(),
            thumbnailUrl = song?.thumbnailUrl,
            durationText = song?.durationText,
            artistId = song?.artistId,
            albumId = song?.albumId,
            albumName = song?.albumName,
            isVideo = song?.isVideo == true,
            positionMs = pos,
            durationMs = dur,
            isPlaying = playing,
            handedOff = isHandedOff,
            seq = nextSequence(),
            sampledAtMs = now,
        )

        val ok = publishSigned(
            WirePayload(
                kind = "state",
                senderId = myId,
                state = state,
                sentAtMs = now,
            ),
        )
        if (ok) {
            lastPublishedVideoId = state.videoId
            lastPublishedPlaying = state.isPlaying
            lastPublishedPosMs = state.positionMs
            lastPublishedAtMs = now
        }
        ok
    }

    private suspend fun publishSigned(payload: WirePayload): Boolean {
        val topic = activeTopic
        val macKey = activeMacKey
        if (topic.isBlank() || macKey.isEmpty()) return false
        return publishRaw(topic, macKey, payload)
    }

    private suspend fun publishRaw(topic: String, macKey: ByteArray, payload: WirePayload): Boolean =
        withContext(ioDispatcher) {
            runCatching {
                val payloadStr = json.encodeToString(payload)
                val sig = bytesToHex(hmacSha256(macKey, payloadStr.encodeToByteArray()))
                val signedStr = json.encodeToString(SignedPacket(payload = payloadStr, sig = sig))
                val ntfyBody = buildJsonObject {
                    put("topic", topic)
                    put("message", signedStr)
                }.toString().encodeToByteArray()

                val res = NetHttp.execute(
                    HttpRequest(
                        url = DEFAULT_RELAY_HTTP,
                        method = "POST",
                        contentType = "application/json",
                        headers = mapOf("User-Agent" to "Manychord/1.0"),
                        body = ntfyBody,
                        callTimeoutMs = 10_000L,
                        connectTimeoutMs = 8_000L,
                        bypassProxy = true,
                    ),
                )
                res.isSuccessful
            }.getOrDefault(false)
        }

    internal fun wsUrlFor(httpBase: String, topic: String): String {
        val clean = httpBase.trim().trimEnd('/')
        val wsBase = when {
            clean.startsWith("https://", ignoreCase = true) -> "wss://" + clean.substring("https://".length)
            clean.startsWith("http://", ignoreCase = true) -> "ws://" + clean.substring("http://".length)
            else -> "wss://$clean"
        }
        return "$wsBase/$topic/ws"
    }

    internal fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 0x0F])
        }
    }

    internal fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().lowercase()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = clean[i * 2].digitToIntOrNull(16) ?: 0
            val lo = clean[i * 2 + 1].digitToIntOrNull(16) ?: 0
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }
}
