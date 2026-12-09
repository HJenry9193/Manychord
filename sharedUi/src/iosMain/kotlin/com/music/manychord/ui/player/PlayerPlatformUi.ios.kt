package com.music.manychord.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import com.music.manychord.ios.IosScreenAwake
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import com.music.manychord.platform.nanoTime
import com.music.manychord.platform.systemLanguageTag
import platform.UIKit.UIApplication

internal actual fun uptimeMillis(): Long = nanoTime() / 1_000_000L

// Skia blurs at every size.
internal actual val renderEffectBlurSupported: Boolean = true

@Composable
internal actual fun KeepScreenOn(enabled: Boolean) {
    DisposableEffect(enabled) {
        if (enabled) IosScreenAwake.lyrics(true)
        onDispose { if (enabled) IosScreenAwake.lyrics(false) }
    }
}

@Composable
internal actual fun appLanguageTag(): String {
    val overrideLang = com.music.manychord.data.settings.IosCustomization.language.collectAsState().value
    // When the user explicitly picked Korean/English in Settings, use that; otherwise preserve the full OS language tag
    // so non-Korean/English locales still get automatic romanization and translation into their system language.
    return if (platform.Foundation.NSUserDefaults.standardUserDefaults.objectForKey("app_language_override") != null) {
        overrideLang
    } else {
        systemLanguageTag().ifBlank { overrideLang }
    }
}

// ponytail: iOS has no back button; the sheet dismisses by swipe. Edge-swipe back is 4b's shell job.
@Composable
internal actual fun PlayerBackHandler(enabled: Boolean, onBack: () -> Unit) = Unit

// A finger both scrolls and drags, as on Android.
internal actual val drawerFollowsListScroll: Boolean get() = true

// Android's plain clip + translate; Skia on iOS draws at device-pixel precision already.
internal actual fun DrawScope.clipShiftedDown(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    dy: Float,
    block: DrawScope.() -> Unit,
) = clipRect(left = left, top = top, right = right, bottom = bottom) { translate(top = dy) { block() } }
