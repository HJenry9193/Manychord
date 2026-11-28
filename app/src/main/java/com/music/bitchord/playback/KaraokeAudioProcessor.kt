package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.PcmBoundary
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.tan

/**
 * Real-time Karaoke / Vocal Remover DSP processor.
 *
 * Isolates and suppresses center-panned lead vocals while keeping stereo
 * accompaniment, bass foundation, and high-frequency percussion intact:
 *
 *  1. Decomposes stereo frames `(L, R)` into center/mid `M = (L + R) * 0.5`
 *     and stereo side `S = (L - R) * 0.5`.
 *  2. Splits `M` into three phase-aligned bands via cascaded 2nd-order SVF
 *     crossover filters:
 *      - **Bass band (< 180 Hz)**: preserved in full (`1.0x`) so kick drums
 *        and bass guitar — which are mixed dead-center like vocals — never
 *        disappear in Karaoke mode.
 *      - **Vocal core band (180 Hz .. 5200 Hz)**: attenuated by 88% (`0.12x`
 *        residual ghost vocal so the singer can still hear pitch cues without
 *        the lead vocal overpowering them).
 *      - **Air / percussion band (> 5200 Hz)**: partially preserved (`0.55x`)
 *        so hi-hats, cymbals, and stereo shimmer stay natural.
 *  3. Gently boosts the stereo side image (`1.16x`) with a makeup output trim
 *     and smooth per-sub-block glide so toggling Karaoke mode on or off mid-song
 *     fades seamlessly without clicks or pops.
 */
@UnstableApi
class KaraokeAudioProcessor : BaseAudioProcessor() {

    @Volatile
    var enabled: Boolean = false

    /** True while the processor is actively shaping or gliding. */
    var isShaping: Boolean = false
        private set

    private var sampleRate: Int = 0
    private var channelCount: Int = 0

    /** Current wet mix (0f = original song, 1f = full karaoke vocal removal), glided smoothly. */
    private var currentWet: Float = 0f

    // 2nd-order Linkwitz-Riley / SVF lowpass at 180 Hz (extracts center bass)
    private var lpA1 = 0f
    private var lpA2 = 0f
    private var lpA3 = 0f
    private var lpIc1 = 0f
    private var lpIc2 = 0f

    // 2nd-order SVF lowpass at 5200 Hz (separates vocal band from air/cymbal band)
    private var hiA1 = 0f
    private var hiA2 = 0f
    private var hiA3 = 0f
    private var hiIc1 = 0f
    private var hiIc2 = 0f

    private val limiter = PeakLimiter()

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        limiter.configure(sampleRate)
        if (channelCount == 2 && sampleRate > 0) {
            computeCoefficients(sampleRate)
        }
        onFlush()
    }

    private fun computeCoefficients(sr: Int) {
        val nyquist = sr * 0.48f
        val q = 0.70710677f // Butterworth Q = 1 / sqrt(2)

        val fLow = BASS_CROSSOVER_HZ.coerceIn(40f, nyquist)
        val gLow = tan(PI.toFloat() * fLow / sr)
        val kLow = 1f / q
        lpA1 = 1f / (1f + gLow * (gLow + kLow))
        lpA2 = gLow * lpA1
        lpA3 = gLow * lpA2

        val fHigh = VOCAL_TOP_HZ.coerceIn(1000f, nyquist)
        val gHigh = tan(PI.toFloat() * fHigh / sr)
        val kHigh = 1f / q
        hiA1 = 1f / (1f + gHigh * (gHigh + kHigh))
        hiA2 = gHigh * hiA1
        hiA3 = gHigh * hiA2
    }

    fun process(block: AudioBlock) {
        val frameCount = block.frameCount
        if (frameCount == 0 || block.channelCount != 2 || sampleRate <= 0) {
            isShaping = false
            return
        }
        val targetWet = if (enabled) 1f else 0f
        if (targetWet == 0f && currentWet < SETTLED_EPSILON) {
            currentWet = 0f
            isShaping = false
            return
        }
        isShaping = true

        var remaining = frameCount
        var frameOffset = 0
        var lIc1 = lpIc1
        var lIc2 = lpIc2
        var hIc1 = hiIc1
        var hIc2 = hiIc2

        while (remaining > 0) {
            val subBlock = min(remaining, GLIDE_FRAMES)
            currentWet += (targetWet - currentWet) * GLIDE_RATE
            val wet = currentWet
            val dry = 1f - wet

            for (f in 0 until subBlock) {
                val idx = (frameOffset + f) * 2
                val left = block.samples[idx]
                val right = block.samples[idx + 1]

                val mid = (left + right) * 0.5f
                val side = (left - right) * 0.5f

                // 180 Hz SVF low-pass on mid -> bass foundation
                val v3Low = mid - lIc2
                val v1Low = lpA1 * lIc1 + lpA2 * v3Low
                val v2Low = lIc2 + lpA2 * lIc1 + lpA3 * v3Low
                lIc1 = 2f * v1Low - lIc1
                lIc2 = 2f * v2Low - lIc2
                val midBass = v2Low

                // 5200 Hz SVF low-pass on mid -> bass + vocal
                val v3Hi = mid - hIc2
                val v1Hi = hiA1 * hIc1 + hiA2 * v3Hi
                val v2Hi = hIc2 + hiA2 * hIc1 + hiA3 * v3Hi
                hIc1 = 2f * v1Hi - hIc1
                hIc2 = 2f * v2Hi - hIc2

                val midVocal = v2Hi - midBass
                val midAir = mid - v2Hi

                val karaokeMid = midBass * BASS_RETENTION +
                    midVocal * VOCAL_RESIDUAL +
                    midAir * AIR_RETENTION
                val karaokeSide = side * SIDE_BOOST

                val kLeft = (karaokeMid + karaokeSide) * MAKEUP_GAIN
                val kRight = (karaokeMid - karaokeSide) * MAKEUP_GAIN

                block.samples[idx] = left * dry + kLeft * wet
                block.samples[idx + 1] = right * dry + kRight * wet
            }
            frameOffset += subBlock
            remaining -= subBlock
        }

        lpIc1 = if (abs(lIc1) < DENORMAL_FLOOR) 0f else lIc1
        lpIc2 = if (abs(lIc2) < DENORMAL_FLOOR) 0f else lIc2
        hiIc1 = if (abs(hIc1) < DENORMAL_FLOOR) 0f else hIc1
        hiIc2 = if (abs(hIc2) < DENORMAL_FLOOR) 0f else hIc2
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount != 2) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun onFlush() {
        lpIc1 = 0f
        lpIc2 = 0f
        hiIc1 = 0f
        hiIc2 = 0f
        currentWet = if (enabled) 1f else 0f
        limiter.reset()
    }

    override fun onReset() {
        onFlush()
        sampleRate = 0
        channelCount = 0
        isShaping = false
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frameCount = inputBuffer.remaining() / BYTES_PER_FRAME
        if (frameCount == 0) return
        val outputBuffer = replaceOutputBuffer(frameCount * BYTES_PER_FRAME)

        val targetWet = if (enabled) 1f else 0f
        if (targetWet == 0f && currentWet < SETTLED_EPSILON) {
            currentWet = 0f
            outputBuffer.put(inputBuffer)
            outputBuffer.flip()
            return
        }

        inputBuffer.order(ByteOrder.nativeOrder())
        outputBuffer.order(ByteOrder.nativeOrder())

        val invScale = 1.0f / 32768.0f
        var lIc1 = lpIc1
        var lIc2 = lpIc2
        var hIc1 = hiIc1
        var hIc2 = hiIc2

        var remaining = frameCount
        while (remaining > 0) {
            val subBlock = min(remaining, GLIDE_FRAMES)
            currentWet += (targetWet - currentWet) * GLIDE_RATE
            val wet = currentWet
            val dry = 1f - wet

            repeat(subBlock) {
                val left = inputBuffer.short.toFloat() * invScale
                val right = inputBuffer.short.toFloat() * invScale

                val mid = (left + right) * 0.5f
                val side = (left - right) * 0.5f

                val v3Low = mid - lIc2
                val v1Low = lpA1 * lIc1 + lpA2 * v3Low
                val v2Low = lIc2 + lpA2 * lIc1 + lpA3 * v3Low
                lIc1 = 2f * v1Low - lIc1
                lIc2 = 2f * v2Low - lIc2
                val midBass = v2Low

                val v3Hi = mid - hIc2
                val v1Hi = hiA1 * hIc1 + hiA2 * v3Hi
                val v2Hi = hIc2 + hiA2 * hIc1 + hiA3 * v3Hi
                hIc1 = 2f * v1Hi - hIc1
                hIc2 = 2f * v2Hi - hIc2

                val midVocal = v2Hi - midBass
                val midAir = mid - v2Hi

                val karaokeMid = midBass * BASS_RETENTION +
                    midVocal * VOCAL_RESIDUAL +
                    midAir * AIR_RETENTION
                val karaokeSide = side * SIDE_BOOST

                val kLeft = (karaokeMid + karaokeSide) * MAKEUP_GAIN
                val kRight = (karaokeMid - karaokeSide) * MAKEUP_GAIN

                val outL = left * dry + kLeft * wet
                val outR = right * dry + kRight * wet
                val peak = maxOf(abs(outL), abs(outR))
                val gain = limiter.gainFor(peak)

                outputBuffer.putShort(PcmBoundary.clamp16FromFloat(outL * gain))
                outputBuffer.putShort(PcmBoundary.clamp16FromFloat(outR * gain))
            }
            remaining -= subBlock
        }

        lpIc1 = if (abs(lIc1) < DENORMAL_FLOOR) 0f else lIc1
        lpIc2 = if (abs(lIc2) < DENORMAL_FLOOR) 0f else lIc2
        hiIc1 = if (abs(hIc1) < DENORMAL_FLOOR) 0f else hIc1
        hiIc2 = if (abs(hIc2) < DENORMAL_FLOOR) 0f else hIc2

        outputBuffer.flip()
    }

    private companion object {
        const val BYTES_PER_FRAME = 4
        const val BASS_CROSSOVER_HZ = 180f
        const val VOCAL_TOP_HZ = 5200f
        const val BASS_RETENTION = 1.0f
        const val VOCAL_RESIDUAL = 0.10f
        const val AIR_RETENTION = 0.55f
        const val SIDE_BOOST = 1.18f
        const val MAKEUP_GAIN = 1.04f
        const val GLIDE_FRAMES = 64
        const val GLIDE_RATE = 0.14f
        const val SETTLED_EPSILON = 1e-3f
        const val DENORMAL_FLOOR = 1e-20f
    }
}
