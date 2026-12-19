package com.music.manychord.data.sync

import com.music.manychord.data.lyrics.LyricsSource
import com.music.manychord.data.settings.AppSettings
import com.music.manychord.platform.currentTimeMillis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Multi-device Cross-platform Handoff & Settings Sync (Phone ↔ Laptop ↔ Desktop PC).
 *
 * Encodes the active track, playback position, queue video IDs, device identity, and key
 * player/lyrics preferences into a compact `manychord://handoff/<base64url>` code that any
 * device can paste or open. Importing a code automatically registers or updates that remote
 * device in the linked-devices roster so users can manage and resume across multiple devices.
 */
object HandoffSync {
    const val SCHEME_PREFIX = "manychord://handoff/"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Serializable
    data class PlaybackState(
        val videoId: String = "",
        val title: String = "",
        val artist: String = "",
        val albumName: String? = null,
        val thumbnailUrl: String? = null,
        val positionMs: Long = 0L,
        val isPlaying: Boolean = false,
        val queueVideoIds: List<String> = emptyList(),
    )

    @Serializable
    data class SettingsState(
        val lyricsSources: List<String> = emptyList(),
        val lyricsSourceOrder: List<String> = emptyList(),
        val prioritizeSyllableSync: Boolean = false,
        val lyricsAutoTranslate: Boolean = false,
        val lyricsAutoRomanize: Boolean = false,
        val translationLanguage: String = "",
        val reverbEnabled: Boolean = false,
        val shuffleEnabled: Boolean = false,
        val repeatMode: Int = 0,
        val autoplay: Boolean = true,
    )

    @Serializable
    data class Snapshot(
        val version: Int = 2,
        val deviceId: String = "",
        val deviceName: String = "Manychord",
        /** One of: "phone", "laptop", "desktop", "tablet", "other". */
        val deviceType: String = "other",
        val updatedAtMs: Long = currentTimeMillis(),
        val playback: PlaybackState? = null,
        val settings: SettingsState = captureSettings(),
    )

    @Serializable
    data class DeviceEntry(
        val deviceId: String,
        val deviceName: String,
        val deviceType: String = "other",
        val lastSeenMs: Long = currentTimeMillis(),
        val lastTrackTitle: String = "",
        val lastTrackArtist: String = "",
        val lastPositionMs: Long = 0L,
        val lastCode: String = "",
    )

    private val _devices = MutableStateFlow<List<DeviceEntry>>(emptyList())
    val devices: StateFlow<List<DeviceEntry>> = _devices.asStateFlow()

    fun registerFromSnapshot(snapshot: Snapshot, code: String = encode(snapshot)): DeviceEntry {
        val resolvedId = snapshot.deviceId.ifBlank {
            "${snapshot.deviceType}:${snapshot.deviceName.trim().lowercase()}"
        }
        val entry = DeviceEntry(
            deviceId = resolvedId,
            deviceName = snapshot.deviceName.ifBlank { "Manychord" },
            deviceType = snapshot.deviceType.ifBlank { "other" },
            lastSeenMs = snapshot.updatedAtMs,
            lastTrackTitle = snapshot.playback?.title.orEmpty(),
            lastTrackArtist = snapshot.playback?.artist.orEmpty(),
            lastPositionMs = snapshot.playback?.positionMs ?: 0L,
            lastCode = code,
        )
        val updated = (_devices.value.filterNot { it.deviceId == resolvedId } + entry)
            .sortedByDescending { it.lastSeenMs }
            .take(12)
        _devices.value = updated
        return entry
    }

    fun removeDevice(deviceId: String) {
        _devices.value = _devices.value.filterNot { it.deviceId == deviceId }
    }

    fun clearDevices() {
        _devices.value = emptyList()
    }

    fun serializeDevices(): String = json.encodeToString(_devices.value)

    fun loadDevices(raw: String?) {
        if (raw.isNullOrBlank()) return
        runCatching {
            val parsed = json.decodeFromString<List<DeviceEntry>>(raw)
            _devices.value = parsed.sortedByDescending { it.lastSeenMs }.take(12)
        }
    }

    fun captureSettings(): SettingsState = SettingsState(
        lyricsSources = AppSettings.lyricsSources.value.map { it.name },
        lyricsSourceOrder = AppSettings.lyricsSourceOrder.value.map { it.name },
        prioritizeSyllableSync = AppSettings.prioritizeSyllableSync.value,
        lyricsAutoTranslate = AppSettings.lyricsAutoTranslate.value,
        lyricsAutoRomanize = AppSettings.lyricsAutoRomanize.value,
        translationLanguage = AppSettings.translationLanguage.value,
        reverbEnabled = AppSettings.reverbEnabled.value,
        shuffleEnabled = AppSettings.shuffleEnabled.value,
        repeatMode = AppSettings.repeatMode.value,
        autoplay = AppSettings.autoplay.value,
    )

    fun applySettings(state: SettingsState) {
        if (!AppSettings.isInitialized) return
        runCatching {
            val validSources = state.lyricsSources
                .mapNotNull { name -> LyricsSource.entries.firstOrNull { it.name == name } }
                .toSet()
            if (validSources.isNotEmpty()) AppSettings.setLyricsSources(validSources)
            val validOrder = state.lyricsSourceOrder
                .mapNotNull { name -> LyricsSource.entries.firstOrNull { it.name == name } }
            if (validOrder.isNotEmpty()) AppSettings.setLyricsSourceOrder(LyricsSource.ordered(validOrder))
            AppSettings.setPrioritizeSyllableSync(state.prioritizeSyllableSync)
            AppSettings.setLyricsAutoTranslate(state.lyricsAutoTranslate)
            AppSettings.setLyricsAutoRomanize(state.lyricsAutoRomanize)
            AppSettings.setTranslationLanguage(state.translationLanguage)
            AppSettings.setReverbEnabled(state.reverbEnabled)
            AppSettings.setShuffleEnabled(state.shuffleEnabled)
            AppSettings.setRepeatMode(state.repeatMode)
            AppSettings.setAutoplay(state.autoplay)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun encode(snapshot: Snapshot): String {
        val raw = json.encodeToString(snapshot).encodeToByteArray()
        val encoded = Base64.UrlSafe.encode(raw).trimEnd('=')
        return SCHEME_PREFIX + encoded
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun decode(code: String): Result<Snapshot> = runCatching {
        val trimmed = code.trim()
        val payload = when {
            trimmed.startsWith(SCHEME_PREFIX, ignoreCase = true) -> trimmed.substring(SCHEME_PREFIX.length)
            trimmed.startsWith("{") -> return@runCatching json.decodeFromString<Snapshot>(trimmed)
            else -> trimmed
        }
        val padded = when (payload.length % 4) {
            2 -> "$payload=="
            3 -> "$payload="
            else -> payload
        }
        val bytes = Base64.UrlSafe.decode(padded)
        json.decodeFromString<Snapshot>(bytes.decodeToString())
    }
}
