package com.music.manychord.playback

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The karaoke switch, shared by the lyrics page that flips it and the engine
 * whose [KaraokeProcessor]s act on it. Not saved: coming back to an app that
 * plays every song without its singer, a session after asking for one, would
 * read as broken rather than remembered.
 */
object Karaoke {
    private val _enabled = MutableStateFlow(false)
    private val _unavailable = MutableStateFlow(false)
    private val _level = MutableStateFlow(1f)
    private val _solo = MutableStateFlow(false)
    private val _neural = MutableStateFlow(false)
    private val _progress = MutableStateFlow(0f)

    /**
     * The neural vocal is what is coming out. While karaoke is on and this is
     * false, the spectral vocal stage covers immediately while the neural model
     * finishes preparing around the playhead.
     */
    val neural: StateFlow<Boolean> = _neural

    /** Fraction (0..1) of the urgent playhead window separated by the neural model. */
    val progress: StateFlow<Float> = _progress

    /** Hands a processor's [KaraokeProcessor.isUsingStems] to [neural]. From the audio thread. */
    fun reportNeural(value: Boolean) {
        _neural.value = value && _enabled.value
    }

    /** Updates neural preparation progress (0..1) from the background stem worker. */
    fun reportProgress(value: Float) {
        _progress.value = if (_enabled.value || _warm.value) value.coerceIn(0f, 1f) else 0f
    }

    @Volatile
    private var track: String? = null

    @Volatile
    private var previousTrack: String? = null

    /**
     * The song playing is now [id]. Karaoke belongs to one song: a different one
     * switches it off, while retaining the outgoing track briefly so an active
     * crossfade never drops its stems mid-blend.
     */
    fun trackChanged(id: String?) {
        if (id == track) return
        val outgoing = track
        previousTrack = outgoing
        track = id
        _solo.value = false
        _progress.value = 0f
        if (_enabled.value) setEnabled(false)
        com.music.manychord.playback.karaoke.KaraokeStems.retainOnly(id, outgoing)
    }

    private val _warm = MutableStateFlow(false)
    private val showing = AtomicInt(0)

    /**
     * Get the neural vocal ready even while karaoke is off — the lyrics are on
     * screen, so the mic is a tap away — and switching on is then a crossfade
     * rather than seconds of separating from cold. Only once the model is here:
     * looking at lyrics never downloads it.
     */
    val warm: StateFlow<Boolean> = _warm

    /** The lyrics have come on screen; the returned call takes them off again. */
    fun lyricsShown(): () -> Unit {
        if (showing.incrementAndFetch() == 1) {
            _warm.value = true
            com.music.manychord.playback.karaoke.KaraokeStems.wake()
        }
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true) && showing.decrementAndFetch() == 0) _warm.value = false
        }
    }

    val enabled: StateFlow<Boolean> = _enabled

    /**
     * Strength of the Sing effect while on, 0..1 — the mic's slider.
     * In Instrumental/Guide mode ([solo] == false), 1f = full vocal removal (0% vocal),
     * 0.82f = guide vocal (18% vocal), 0f = original mix.
     * In Vocal Solo mode ([solo] == true), 1f = isolated vocal (acapella),
     * 0.80f = boosted vocal over -14 dB backing band.
     */
    val level: StateFlow<Float> = _level

    fun setLevel(value: Float) {
        _level.value = value.coerceIn(0f, 1f)
    }

    /** True when Sing isolates the singer's voice (Acapella / Vocal Boost) instead of removing it. */
    val solo: StateFlow<Boolean> = _solo

    fun setSolo(value: Boolean) {
        _solo.value = value
    }

    /** Convenience presets for quick mode pills in the Sing capsule. */
    fun applyInstrumentalPreset() {
        _solo.value = false
        _level.value = 1f
        if (!_enabled.value) setEnabled(true)
    }

    fun applyGuidePreset() {
        _solo.value = false
        _level.value = GUIDE_LEVEL
        if (!_enabled.value) setEnabled(true)
    }

    fun applyVocalSoloPreset() {
        _solo.value = true
        _level.value = 1f
        if (!_enabled.value) setEnabled(true)
    }

    /** The track playing can't have its vocal taken out (mono without neural stems); see [KaraokeProcessor]. */
    val unavailable: StateFlow<Boolean> = _unavailable

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        if (!value) {
            _unavailable.value = false
            _neural.value = false
            _solo.value = false
        }
        com.music.manychord.playback.karaoke.KaraokeStems.wake()
    }

    /** Hands a processor's verdict to [unavailable]. From the audio thread. */
    fun reportUnavailable(value: Boolean) {
        _unavailable.value = value && _enabled.value
    }

    const val GUIDE_LEVEL = 0.82f
}
