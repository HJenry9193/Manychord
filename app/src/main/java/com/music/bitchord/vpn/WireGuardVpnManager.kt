package com.music.bitchord.vpn

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream

/**
 * Manages the in-app WireGuard VPN tunnel configured via a `.conf` file.
 *
 * Automatically connects when the app starts (if enabled and a `.conf` is set)
 * and disconnects when toggled off or when the app closes.
 */
object WireGuardVpnManager {

    private const val TAG = "BitChordVpn"
    private const val TUNNEL_NAME = "bitchord_wg"

    enum class Status {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        ERROR,
    }

    private val _status = MutableStateFlow(Status.DISCONNECTED)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    @Volatile
    private var backend: GoBackend? = null

    @Volatile
    private var activeConfigText: String? = null

    private val tunnel = object : Tunnel {
        override fun getName(): String = TUNNEL_NAME

        override fun onStateChange(newState: Tunnel.State) {
            _status.value = when (newState) {
                Tunnel.State.UP -> Status.CONNECTED
                Tunnel.State.DOWN -> Status.DISCONNECTED
                Tunnel.State.TOGGLE -> _status.value
            }
        }
    }

    fun install(app: Application) {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    if (AppSettings.wireguardEnabled.value && AppSettings.wireguardConfig.value.isNotBlank()) {
                        if (prepareIntent(app) == null) {
                            connect(app)
                        }
                    }
                }
            },
        )
    }

    private fun ensureBackend(context: Context): GoBackend =
        backend ?: synchronized(this) {
            backend ?: GoBackend(context.applicationContext).also { backend = it }
        }

    fun prepareIntent(context: Context): Intent? =
        runCatching { GoBackend.VpnService.prepare(context) }.getOrNull()

    fun parseConfig(rawConfig: String): Result<Config> = runCatching {
        val trimmed = rawConfig.trim()
        require(trimmed.isNotEmpty()) { "Empty WireGuard configuration" }
        ByteArrayInputStream(trimmed.toByteArray(Charsets.UTF_8)).use { input ->
            Config.parse(input)
        }
    }

    fun importConfig(context: Context, uri: Uri): Result<String> = runCatching {
        val raw = context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.bufferedReader(Charsets.UTF_8).readText()
        }?.trim().orEmpty()
        require(raw.isNotEmpty()) { "Selected .conf file is empty" }
        // Validate WireGuard .conf syntax before saving
        parseConfig(raw).getOrThrow()

        val displayName = resolveDisplayName(context, uri)
            ?.takeIf { it.isNotBlank() }
            ?: "wireguard.conf"
        AppSettings.setWireguardConfig(raw, displayName)
        AppSettings.setWireguardEnabled(true)
        displayName
    }

    fun connect(
        context: Context,
        onPermissionRequired: ((Intent) -> Unit)? = null,
    ) {
        val configText = AppSettings.wireguardConfig.value.trim()
        if (configText.isEmpty()) {
            _status.value = Status.DISCONNECTED
            return
        }
        val consentIntent = prepareIntent(context)
        if (consentIntent != null) {
            onPermissionRequired?.invoke(consentIntent)
            return
        }
        val appContext = context.applicationContext
        scope.launch {
            mutex.withLock {
                val currentText = AppSettings.wireguardConfig.value.trim()
                if (!AppSettings.wireguardEnabled.value || currentText.isEmpty()) {
                    return@withLock
                }
                if (_status.value == Status.CONNECTED && activeConfigText == currentText) {
                    return@withLock
                }
                _status.value = Status.CONNECTING
                _errorMessage.value = null
                try {
                    val config = parseConfig(currentText).getOrThrow()
                    val wgBackend = ensureBackend(appContext)
                    if (activeConfigText != null && activeConfigText != currentText) {
                        runCatching { wgBackend.setState(tunnel, Tunnel.State.DOWN, null) }
                    }
                    wgBackend.setState(tunnel, Tunnel.State.UP, config)
                    activeConfigText = currentText
                    _status.value = Status.CONNECTED
                    TrackLog.d(TAG, "WireGuard VPN connected (${AppSettings.wireguardConfigName.value})")
                } catch (e: Exception) {
                    activeConfigText = null
                    _status.value = Status.ERROR
                    _errorMessage.value = e.message ?: e.javaClass.simpleName
                    TrackLog.w(TAG, "WireGuard VPN connect failed: ${e.message}")
                }
            }
        }
    }

    fun disconnect(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            mutex.withLock {
                _errorMessage.value = null
                activeConfigText = null
                val wgBackend = backend
                if (wgBackend != null) {
                    runCatching { wgBackend.setState(tunnel, Tunnel.State.DOWN, null) }
                        .onFailure { TrackLog.w(TAG, "WireGuard VPN disconnect error: ${it.message}") }
                } else if (_status.value != Status.DISCONNECTED) {
                    runCatching { ensureBackend(appContext).setState(tunnel, Tunnel.State.DOWN, null) }
                }
                _status.value = Status.DISCONNECTED
                TrackLog.d(TAG, "WireGuard VPN disconnected")
            }
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return cursor.getString(idx)
                    }
                }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
