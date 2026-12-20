package com.music.manychord.data.handoff

import io.ktor.client.HttpClient

/**
 * Dedicated Ktor [HttpClient] with `WebSockets` enabled, infinite socket read timeout,
 * periodic WebSocket ping frames, and app-local WireGuard bypass so Handoff stays connected
 * across Wi-Fi / cellular even when the YouTube WireGuard tunnel is active.
 */
internal expect fun createHandoffWsClient(): HttpClient
