package com.music.manychord.playback.karaoke

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import platform.Foundation.NSCondition
import platform.Foundation.NSDate
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSThread
import platform.Foundation.dateWithTimeIntervalSinceNow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal actual class WakeSignal actual constructor() {
    private val condition = NSCondition()

    actual fun await(millis: Long) {
        condition.lock()
        condition.waitUntilDate(NSDate.dateWithTimeIntervalSinceNow(millis / 1000.0))
        condition.unlock()
    }

    actual fun signal() {
        condition.lock()
        condition.broadcast()
        condition.unlock()
    }
}

internal actual fun startKaraokeThread(name: String, lowPriority: Boolean, body: () -> Unit) {
    NSThread(block = body).apply {
        this.name = name
        if (lowPriority) threadPriority = 0.4
        start()
    }
}

internal actual fun sleepMillis(millis: Long) = NSThread.sleepForTimeInterval(millis / 1000.0)

internal actual fun cpuCount(): Int = NSProcessInfo.processInfo.activeProcessorCount.toInt()

/**
 * Blackman-windowed sinc resampler matching `native/analyzer/resampler.cpp` (24 zero crossings,
 * 512x symmetric lookup table with linear interpolation and realized-window edge unity-gain
 * normalization). Enables neural MDX-Net Sing stems on iOS for 48 kHz, 88.2 kHz, and 96 kHz tracks.
 */
internal actual fun resampleAudio(samples: FloatArray, from: Int, to: Int): FloatArray? {
    if (samples.isEmpty() || from <= 0 || to <= 0) return null
    if (from == to) return samples.copyOf()

    val ratio = to.toDouble() / from.toDouble()
    val outputCount = floor(samples.size.toDouble() * ratio).toInt()
    if (outputCount <= 0) return null

    val spec = SincKernelCache.get(from, to)
    val kernel = spec.table
    val tableSize = kernel.size
    val halfWidth = spec.halfWidth
    val output = FloatArray(outputCount)
    val last = samples.size - 1

    for (index in 0 until outputCount) {
        val centre = index.toDouble() / ratio
        val firstTap = ceil(centre - halfWidth).toInt()
        val lastTap = floor(centre + halfWidth).toInt()
        var sum = 0.0
        var weightSum = 0.0
        for (tap in firstTap..lastTap) {
            val offset = abs(centre - tap.toDouble())
            val scaled = offset * KERNEL_RESOLUTION
            val slot = scaled.toInt()
            if (slot + 1 >= tableSize) continue
            val fraction = scaled - slot.toDouble()
            val weight = kernel[slot] + fraction * (kernel[slot + 1] - kernel[slot])
            val clamped = min(max(tap, 0), last)
            sum += weight * samples[clamped].toDouble()
            weightSum += weight
        }
        output[index] = if (weightSum != 0.0) (sum / weightSum).toFloat() else 0f
    }
    return output
}

private const val ZERO_CROSSINGS = 24
private const val KERNEL_RESOLUTION = 512.0

private class SincKernel(
    val from: Int,
    val to: Int,
    val halfWidth: Double,
    val table: DoubleArray,
)

private object SincKernelCache {
    private val lock = SynchronizedObject()
    private val cached = ArrayDeque<SincKernel>(4)

    fun get(from: Int, to: Int): SincKernel {
        synchronized(lock) {
            cached.firstOrNull { it.from == from && it.to == to }?.let { return it }
        }
        val ratio = to.toDouble() / from.toDouble()
        val cutoff = 0.5 * min(1.0, ratio)
        val halfWidth = ZERO_CROSSINGS.toDouble() / (2.0 * cutoff)
        val tableSize = ceil(halfWidth * KERNEL_RESOLUTION).toInt() + 2
        val table = DoubleArray(tableSize) { index ->
            val offset = index.toDouble() / KERNEL_RESOLUTION
            val pos = (offset + halfWidth) / (2.0 * halfWidth)
            val window = 0.42 - 0.5 * cos(2.0 * PI * pos) + 0.08 * cos(4.0 * PI * pos)
            val x = 2.0 * cutoff * offset
            val sinc = if (abs(x) < 1e-12) 1.0 else sin(PI * x) / (PI * x)
            2.0 * cutoff * sinc * window
        }
        val built = SincKernel(from, to, halfWidth, table)
        synchronized(lock) {
            if (cached.none { it.from == from && it.to == to }) {
                if (cached.size >= 4) cached.removeFirst()
                cached.addLast(built)
            }
        }
        return built
    }
}
