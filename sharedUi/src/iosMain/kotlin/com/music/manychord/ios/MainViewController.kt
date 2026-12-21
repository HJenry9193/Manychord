package com.music.manychord.ios

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.window.ComposeUIViewController
import com.music.manychord.sharedui.resources.Res
import com.music.manychord.sharedui.resources.lossless_verify_expired_notice
import com.music.manychord.sharedui.resources.lossless_verify_rejected_notice
import com.music.manychord.ui.theme.SFProDisplay
import kotlinx.coroutines.runBlocking
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.svg.SvgDecoder
import com.music.manychord.ui.screens.DetailExtras
import com.music.manychord.data.DebugLog
import com.music.manychord.data.stats.ArtistFacts
import com.music.manychord.data.stats.ListeningStats
import com.music.manychord.data.TrackLog
import com.music.manychord.data.innertube.InnerTubeXResolver
import com.music.manychord.data.innertube.StreamResolver
import com.music.manychord.data.lyrics.LyricsTranslation
import com.music.manychord.data.sources.lossless.VerificationLoss
import com.music.manychord.ui.AppUi
import com.music.manychord.ui.player.PlayerPlatform
import com.music.manychord.ui.screens.SettingsExtras
import com.music.manychord.playback.karaoke.KaraokeModel
import com.music.manychord.playback.karaoke.KaraokeStems
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import okio.Path.Companion.toPath
import platform.CoreFoundation.CFBooleanGetTypeID
import platform.CoreFoundation.CFGetTypeID
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSBundle
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSUserDomainMask
import platform.Foundation.NSUserDefaults
import platform.CoreFoundation.CFRelease
import platform.UIKit.UIViewController
import com.music.manychord.data.settings.AppSettings
import com.music.manychord.data.sources.SourceRegistry
import com.music.manychord.data.sources.lossless.DashAudio
import com.music.manychord.data.sources.lossless.LosslessStore
import com.music.manychord.data.settings.AppSettingsHost
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.launch

private const val INNERTUBE_STORE_PREFIX = "innertubex_"

/** Names of keys belonging to iOS system / native layers that should never be touched by AppSettings backup replacePrefs. */
private fun isAppPreferenceKey(key: String): Boolean =
    !key.startsWith("Apple") &&
        !key.startsWith("NS") &&
        !key.startsWith("AK") &&
        !key.startsWith("PK") &&
        !key.startsWith("WebKit") &&
        !key.startsWith("com.apple.") &&
        !key.startsWith(INNERTUBE_STORE_PREFIX) &&
        key != "LayaWireGuard"

@OptIn(ExperimentalForeignApi::class)
private fun nsDefaultsDump(defaults: NSUserDefaults): Map<String, Any?> {
    val raw = defaults.dictionaryRepresentation()
    val out = LinkedHashMap<String, Any?>()
    for ((k, v) in raw) {
        val key = k as? String ?: continue
        if (!isAppPreferenceKey(key) || v == null) continue
        when (v) {
            is String -> out[key] = v
            is NSString -> out[key] = v.toString()
            is NSNumber -> {
                val cf = CFBridgingRetain(v)
                val isBool = try {
                    cf != null && CFGetTypeID(cf) == CFBooleanGetTypeID()
                } finally {
                    if (cf != null) CFRelease(cf)
                }
                if (isBool) {
                    out[key] = v.boolValue
                } else {
                    when (v.objCType?.toKString()) {
                        "f", "d" -> out[key] = v.floatValue
                        "q", "Q", "l", "L" -> {
                            val lv = v.longLongValue
                            // NSUserDefaults stores both Int and Long as 64-bit integer NSNumbers;
                            // keep 32-bit values as Int unless it is a known Long key.
                            if (key.endsWith("_bytes") || key.endsWith("_at") || lv < Int.MIN_VALUE || lv > Int.MAX_VALUE) {
                                out[key] = lv
                            } else {
                                out[key] = lv.toInt()
                            }
                        }
                        else -> out[key] = v.intValue
                    }
                }
            }
        }
    }
    return out
}

private fun nsDefaultsReplace(defaults: NSUserDefaults, values: Map<String, Any?>) {
    val existing = defaults.dictionaryRepresentation().keys.mapNotNull { it as? String }.filter(::isAppPreferenceKey)
    for (key in existing) defaults.removeObjectForKey(key)
    for ((key, value) in values) {
        if (!isAppPreferenceKey(key) || value == null) continue
        when (value) {
            is Boolean -> defaults.setBool(value, forKey = key)
            is Int -> defaults.setInteger(value.toLong(), forKey = key)
            is Long -> defaults.setObject(NSNumber(longLong = value), forKey = key)
            is Float -> defaults.setFloat(value, forKey = key)
            is Double -> defaults.setDouble(value, forKey = key)
            is String -> defaults.setObject(value, forKey = key)
            is Set<*> -> defaults.setObject(value.filterIsInstance<String>().joinToString(","), forKey = key)
        }
    }
}

private var iosRuntimeBootstrapped = false

/**
 * Idempotent runtime bootstrap called both at app startup (`iOSApp.init`) and from [MainViewController],
 * so headless CarPlay scenes, Siri intents, and background Widget taps have full Keychain auth,
 * settings, InnerTube resolver, and lossless sources even when the phone screen is locked.
 */
fun bootstrapIosRuntime(
    engine: AudioEngine,
    cast: CastNative,
    registerTidalHls: (playlist: String, segments: List<String>, headers: Map<String, String>) -> String?,
) {
    if (iosRuntimeBootstrapped) return
    iosRuntimeBootstrapped = true
    val mainScope = kotlinx.coroutines.MainScope()
    // Not NSLog: Kotlin strings passed through its C varargs crash (EXC_BAD_ACCESS).
    DebugLog.sink = DebugLog.Sink { level, tag, message, error -> println("$tag/$level: $message ${error ?: ""}") }
    TrackLog.echo = { level, tag, message, error -> println("$tag/$level: $message ${error ?: ""}") }
    SingletonImageLoader.setSafe { ctx -> ImageLoader.Builder(ctx).components { add(KtorNetworkFetcherFactory()); add(SvgDecoder.Factory()) }.build() }
    val dir = NSFileManager.defaultManager
        .URLsForDirectory(NSApplicationSupportDirectory, NSUserDomainMask).first().let { (it as platform.Foundation.NSURL).path!! }
    LyricsTranslation.cacheDir = NSFileManager.defaultManager
        .URLsForDirectory(NSCachesDirectory, NSUserDomainMask).first().let { (it as platform.Foundation.NSURL).path!! }.toPath()
    val defaults = NSUserDefaults.standardUserDefaults
    InnerTubeXResolver.init(
        filesDir = dir.toPath(),
        store = object : InnerTubeXResolver.ConfigStore {
            override fun getString(key: String) = defaults.stringForKey(INNERTUBE_STORE_PREFIX + key)
            override fun getLong(key: String): Long? =
                (defaults.objectForKey(INNERTUBE_STORE_PREFIX + key) as? NSNumber)?.longLongValue
            override fun putString(key: String, value: String) {
                defaults.setObject(value, forKey = INNERTUBE_STORE_PREFIX + key)
            }
            override fun putLong(key: String, value: Long) {
                defaults.setObject(NSNumber(longLong = value), forKey = INNERTUBE_STORE_PREFIX + key)
            }
        },
        poTokenProvider = null,
    )
    KaraokeModel.install { NSBundle.mainBundle.pathForResource("UVR_MDXNET_9482", "onnx")!! }
    KaraokeStems.install(LyricsTranslation.cacheDir!!.div("karaoke"))
    AppSettings.init(
        NSUserDefaultsSettings(defaults),
        object : AppSettingsHost() {
            override val signatureApiUrl = SIGNATURE_API_URL
            override val lastfmApiKey = LASTFM_API_KEY
            override val lastfmSecret = LASTFM_SECRET
            override fun dumpPrefs(): Map<String, Any?> = nsDefaultsDump(defaults)
            override fun replacePrefs(values: Map<String, Any?>) = nsDefaultsReplace(defaults, values)
        },
    )
    StreamResolver.maxKbps = { AppSettings.effectiveAudioQuality.maxKbps }
    StreamResolver.premiumAudio = { AppSettings.youtubePremiumAudio.value }
    IosSongCache.install(engine, mainScope)
    val rawSystemLang = com.music.manychord.data.LocaleTags.normalizeAppTag(com.music.manychord.platform.systemLanguageTag())
    com.music.manychord.data.settings.IosCustomization.install(
        NSUserDefaultsSettings(defaults),
        rawSystemLang.ifBlank { "en" },
        defaultFontSize = if (platform.UIKit.UIDevice.currentDevice.userInterfaceIdiom == platform.UIKit.UIUserInterfaceIdiomPad) 48 else 34,
    )
    com.music.manychord.data.innertube.Innertube.appLanguage = {
        com.music.manychord.data.settings.IosCustomization.language.value.ifBlank {
            com.music.manychord.platform.systemLanguageTag()
        }
    }
    if (defaults.objectForKey("app_language_override") != null) {
        IosNative.host?.applyLanguage(com.music.manychord.data.settings.IosCustomization.language.value)
    }
    IosNative.host?.setCarScreenOn(com.music.manychord.data.settings.IosCustomization.keepCarScreenOn.value)
    IosCacheCleaner.clearIfDue()
    mainScope.launch { com.music.manychord.data.canvas.ArtistSignatureRepository.refreshServer() }
    IosUpdateChecker.check(mainScope)
    ListeningStats.init(dir.toPath() / ListeningStats.DIRECTORY)
    ArtistFacts.init(dir.toPath() / ArtistFacts.FILE_NAME)
    watchIosConnection()
    IosParty.install()
    val isPad = platform.UIKit.UIDevice.currentDevice.userInterfaceIdiom == platform.UIKit.UIUserInterfaceIdiomPad
    com.music.manychord.data.handoff.HandoffManager.init(
        backingStore = com.music.manychord.data.handoff.SettingsHandoffStore(NSUserDefaultsSettings(defaults)),
        defaultDeviceName = platform.UIKit.UIDevice.currentDevice.name.ifBlank { if (isPad) "iPad" else "iPhone" },
        defaultDeviceType = if (isPad) "tablet" else "phone",
    )
    platform.Foundation.NSNotificationCenter.defaultCenter.addObserverForName(
        name = platform.UIKit.UIApplicationWillEnterForegroundNotification,
        `object` = null,
        queue = platform.Foundation.NSOperationQueue.mainQueue,
    ) { _ ->
        com.music.manychord.data.handoff.HandoffManager.onForeground()
    }
    com.music.manychord.ui.screens.PartyPlatform.host = IosPartyPlatform
    IosLosslessBackground.startSessions()
    LosslessStore.tidalPlaybackUrl = { manifest ->
        runCatching { DashAudio.parse(manifest, requireFlac = true) }.getOrNull()?.let { plan ->
            val playlist = DashAudio.playlist(plan) { "segment-$it.m4s" }
            registerTidalHls(playlist, listOf(plan.initialization) + plan.media, emptyMap())
                ?.also { IosDownloads.rememberDash(it, plan) }
        }
    }
    IosLongStream.register = registerTidalHls
    SourceRegistry.init(IosSourcesHost)
    com.music.manychord.data.sources.LosslessSource.watchExpiry(mainScope) { provider ->
        val notice = if (provider.session.verificationLoss.value == VerificationLoss.Rejected) {
            Res.string.lossless_verify_rejected_notice
        } else {
            Res.string.lossless_verify_expired_notice
        }
        IosPlayerHost.showMessage(org.jetbrains.compose.resources.getString(notice, provider.label))
    }
    TrackLog.sourcesLine = {
        "sources: " + SourceRegistry.active().joinToString(" > ") { it.displayName }.ifEmpty { "none" } +
            " substitution=${com.music.manychord.data.sources.SourceResolver.canSubstituteForYouTube()}"
    }
    DetailExtras.host = IosDetailHost
    IosSpotify.restore()
    com.music.manychord.playback.smart.AnalysisLog.install { m, e -> println("Analysis: $m ${e ?: ""}") }
    IosAuth.restore()
    AppUi.install(IosAppUiHost)
    SettingsExtras.host = IosSettingsHost
    PlayerPlatform.install(IosPlayerHost)
    IosRoute.engine = engine
    IosCast.install(cast)
    IosCarPlay.install(engine, mainScope)
}

/** Entry point called from Swift: hosts the UI with the Swift-side AVFoundation [engine]; [onStatusBarLight] tells the host VC which status bar icon colour the screen needs. */
@OptIn(ExperimentalComposeUiApi::class)
fun MainViewController(
    engine: AudioEngine,
    cast: CastNative,
    /** Serves an HLS index on loopback; every segment is fetched with [headers] through the app's own URLSession. */
    registerTidalHls: (playlist: String, segments: List<String>, headers: Map<String, String>) -> String?,
    onStatusBarLight: (Boolean) -> Unit,
): UIViewController {
    bootstrapIosRuntime(engine, cast, registerTidalHls)
    // Apple Music 1-cut-lighter weight mapping matching Android's LayaApplication / Typography.kt.
    SFProDisplay = FontFamily(
        mapOf(400 to "regular", 500 to "regular", 600 to "medium", 700 to "semibold", 800 to "bold").map { (w, n) ->
            Font("sf_pro_display_$n", runBlocking { Res.readBytes("font/sf_pro_display_$n.otf") }, FontWeight(w))
        },
    )
    // Not opaque: an opaque Metal layer clears to white wherever nothing is drawn, which shows as a white band
    // while the canvas resizes on rotation. Transparent lets the host's black background show instead.
    return ComposeUIViewController(configure = { opaque = false }) {
        val language = com.music.manychord.data.settings.IosCustomization.language.collectAsState().value
        key(language) { LayaIosApp(engine, onStatusBarLight) }
    }
}
