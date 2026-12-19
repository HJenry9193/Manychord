package com.music.manychord.ios

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.music.manychord.platform.HttpRequest
import com.music.manychord.platform.NetHttp
import com.music.manychord.platform.ioDispatcher
import com.music.manychord.sharedui.resources.Res
import com.music.manychord.sharedui.resources.update_available_subtitle
import com.music.manychord.sharedui.resources.update_available_title
import com.music.manychord.ui.screens.SettingsRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.compose.resources.stringResource
import platform.Foundation.NSBundle
import platform.Foundation.NSURL
import platform.UIKit.UIApplication

/**
 * Checks `https://api.github.com/repos/HJenry9193/Manychord/releases/latest` once per launch on iOS
 * (matching Android's `AppUpdateChecker` and Desktop's `DesktopUpdateChecker`) and surfaces an update
 * banner in Settings when a newer release tag is published.
 */
internal object IosUpdateChecker {
    data class UpdateInfo(
        val version: String,
        val openUrl: String,
    )

    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/HJenry9193/Manychord/releases/latest"
    private val json = Json { ignoreUnknownKeys = true }

    private val _available = MutableStateFlow<UpdateInfo?>(null)
    val available: StateFlow<UpdateInfo?> = _available

    fun check(scope: CoroutineScope) {
        scope.launch {
            val current = NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "1.0.14"
            val found = withContext(ioDispatcher) {
                runCatching {
                    val res = NetHttp.execute(
                        HttpRequest(
                            url = LATEST_RELEASE_URL,
                            headers = mapOf(
                                "Accept" to "application/vnd.github+json",
                                "User-Agent" to "Manychord/$current",
                            ),
                            bypassProxy = true,
                        ),
                    )
                    if (!res.isSuccessful) return@runCatching null
                    val release = json.parseToJsonElement(res.text()) as? JsonObject ?: return@runCatching null
                    val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                    val htmlUrl = release["html_url"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                    val latest = tag.removePrefix("v")
                    if (!isNewer(latest, current)) return@runCatching null
                    val ipaUrl = release["assets"]?.jsonArray.orEmpty()
                        .mapNotNull { it as? JsonObject }
                        .firstOrNull { asset ->
                            asset["state"]?.jsonPrimitive?.contentOrNull == "uploaded" &&
                                asset["name"]?.jsonPrimitive?.contentOrNull?.endsWith(".ipa", ignoreCase = true) == true
                        }
                        ?.get("browser_download_url")?.jsonPrimitive?.contentOrNull
                    UpdateInfo(version = latest, openUrl = ipaUrl ?: htmlUrl)
                }.getOrNull()
            }
            if (found != null) _available.value = found
        }
    }

    private fun isNewer(latest: String, current: String): Boolean {
        fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(latest)
        val b = parts(current)
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return '-' in current && '-' !in latest
    }
}

@Composable
internal fun IosUpdateRow() {
    val update by IosUpdateChecker.available.collectAsState()
    val info = update ?: return
    SettingsRow(
        icon = Icons.Rounded.SystemUpdate,
        title = stringResource(Res.string.update_available_title, info.version),
        subtitle = stringResource(Res.string.update_available_subtitle),
        onClick = {
            NSURL.URLWithString(info.openUrl)?.let { url ->
                UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>(), completionHandler = null)
            }
        },
    )
}
