package com.music.manychord.data.handoff

import com.music.manychord.data.model.Song
import com.music.manychord.platform.currentTimeMillis
import com.music.manychord.platform.hmacSha256
import com.music.manychord.platform.sha256
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandoffManagerTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private class MemoryStore : HandoffStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            if (value.isEmpty()) map.remove(key) else map[key] = value
        }
    }

    @Test
    fun authenticatedStateSyncInterpolationTakeoverAndByeWorkEndToEnd() {
        val store = MemoryStore()
        HandoffManager.signOut()
        HandoffManager.init(store, defaultDeviceName = "My Windows PC", defaultDeviceType = "desktop")
        val myId = HandoffManager.deviceId.value
        assertTrue(myId.isNotBlank())

        var resumedSong: Song? = null
        var resumedAtMs = -1L
        var localPaused = false

        HandoffManager.bindPlayback(
            snapshotProvider = { null },
            onResumeHere = { song, posMs ->
                resumedSong = song
                resumedAtMs = posMs
            },
            onPauseLocal = {
                localPaused = true
            },
        )

        // Sign in with an isolated test account (immediately disconnect background network loop via custom Mac test)
        val macBytes = sha256("manychord-handoff-mac-v2:testuser@example.com:secret1234".encodeToByteArray())
        assertTrue(HandoffManager.signIn("TestUser@example.com", "secret1234"))
        // Ensure raw password is NEVER stored in backing store
        assertTrue(store.map.values.none { "secret1234" in it })

        fun sendSimulatedNtfyMessage(wire: HandoffManager.WirePayload, overrideSig: String? = null) {
            val payloadStr = json.encodeToString(wire)
            val sig = overrideSig ?: HandoffManager.bytesToHex(hmacSha256(macBytes, payloadStr.encodeToByteArray()))
            val signedStr = json.encodeToString(HandoffManager.SignedPacket(payloadStr, sig))
            val frame = buildJsonObject {
                put("event", "message")
                put("message", signedStr)
            }.toString()
            HandoffManager.handleNtfyFrame(frame)
        }

        // 1. Forged signature must be dropped
        sendSimulatedNtfyMessage(
            HandoffManager.WirePayload(
                kind = "state",
                senderId = "iphone-1",
                state = HandoffManager.DeviceState(
                    deviceId = "iphone-1",
                    deviceName = "내 아이폰",
                    deviceType = "phone",
                    videoId = "forged",
                    title = "Forged Song",
                    artist = "Hacker",
                    isPlaying = true,
                ),
            ),
            overrideSig = "0".repeat(64),
        )
        assertTrue(HandoffManager.otherDevices.value.isEmpty())

        // 2. Valid signed state from iPhone arrives
        sendSimulatedNtfyMessage(
            HandoffManager.WirePayload(
                kind = "state",
                senderId = "iphone-1",
                state = HandoffManager.DeviceState(
                    deviceId = "iphone-1",
                    deviceName = "내 아이폰",
                    deviceType = "phone",
                    videoId = "dQw4w9WgXcQ",
                    title = "Midnight City",
                    artist = "M83",
                    thumbnailUrl = "https://example.com/art.jpg",
                    positionMs = 64_000L,
                    durationMs = 243_000L,
                    isPlaying = true,
                    sampledAtMs = currentTimeMillis(),
                ),
            ),
        )

        assertEquals(1, HandoffManager.otherDevices.value.size)
        val remote = HandoffManager.primaryRemote.value
        assertNotNull(remote)
        assertEquals("내 아이폰", remote.deviceName)
        assertEquals("Midnight City", remote.title)
        assertTrue(remote.livePositionMs(remote.receivedAtMs + 3_500L) in 67_400L..67_600L)

        // 3. Resume on this device ("이어듣기") invokes platform player at live position and hides handed-off banner
        assertTrue(HandoffManager.resumeOnThisDevice(remote))
        assertEquals("dQw4w9WgXcQ", resumedSong?.videoId)
        assertTrue(resumedAtMs >= 64_000L)
        assertNull(HandoffManager.primaryRemote.value)
        assertEquals(false, HandoffManager.otherDevices.value.first().isPlaying)

        // 3b. Out-of-order state packets (seq=1 after seq=2) must be dropped
        val tNow = currentTimeMillis()
        sendSimulatedNtfyMessage(
            HandoffManager.WirePayload(
                kind = "state",
                senderId = "iphone-1",
                state = HandoffManager.DeviceState(
                    deviceId = "iphone-1",
                    deviceName = "내 아이폰",
                    deviceType = "phone",
                    videoId = "newTrack",
                    title = "Paused Track",
                    artist = "Artist",
                    isPlaying = false,
                    seq = 2L,
                    sampledAtMs = tNow,
                ),
            ),
        )
        sendSimulatedNtfyMessage(
            HandoffManager.WirePayload(
                kind = "state",
                senderId = "iphone-1",
                state = HandoffManager.DeviceState(
                    deviceId = "iphone-1",
                    deviceName = "내 아이폰",
                    deviceType = "phone",
                    videoId = "newTrack",
                    title = "Stale Playing Packet",
                    artist = "Artist",
                    isPlaying = true,
                    seq = 1L,
                    sampledAtMs = tNow,
                ),
            ),
        )
        assertEquals(false, HandoffManager.otherDevices.value.first().isPlaying)
        assertEquals("Paused Track", HandoffManager.otherDevices.value.first().title)

        // 4. Receiving takeover targeted at this device pauses local playback
        sendSimulatedNtfyMessage(
            HandoffManager.WirePayload(
                kind = "takeover",
                senderId = "iphone-1",
                targetId = myId,
            ),
        )
        assertTrue(localPaused)

        // 5. Receiving "bye" removes remote device cleanly
        sendSimulatedNtfyMessage(
            HandoffManager.WirePayload(
                kind = "bye",
                senderId = "iphone-1",
            ),
        )
        assertTrue(HandoffManager.otherDevices.value.isEmpty())
        assertNull(HandoffManager.primaryRemote.value)

        HandoffManager.signOut()
    }
}
