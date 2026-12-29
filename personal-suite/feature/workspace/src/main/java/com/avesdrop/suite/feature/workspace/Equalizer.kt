package com.avesdrop.suite.feature.workspace

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

// A five band equaliser. Plain Kotlin.

/** The middle of each band, in hertz. */
internal val EQ_BANDS = listOf(60, 230, 910, 3600, 14000)

/** How far a band can be turned up or down, in decibels. */
internal const val EQ_MAX_DB = 12f

internal val EQ_PRESETS = listOf(
    "Flat" to listOf(0f, 0f, 0f, 0f, 0f),
    "Bass boost" to listOf(6f, 4f, 0f, 0f, 0f),
    "Vocal" to listOf(-3f, -1f, 3f, 4f, 0f),
    "Treble" to listOf(0f, 0f, 0f, 4f, 6f),
)

private const val BAND_Q = 0.8

/** Whether these gains leave the sound as it is. */
internal fun isFlat(gains: List<Float>): Boolean = gains.all { abs(it) < 0.05f }

/** Filters samples of [channels] channels at [sampleRate] hertz: one peaking filter a band, one after another. */
internal class EqFilter(private val sampleRate: Int, private val channels: Int) {
    private class Band(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double)

    private var bands = arrayOfNulls<Band>(EQ_BANDS.size)
    private val first = Array(EQ_BANDS.size) { DoubleArray(channels) }
    private val second = Array(EQ_BANDS.size) { DoubleArray(channels) }

    /** New gains in decibels, taken over without a break in the sound. */
    fun set(gains: List<Float>) {
        bands = Array(EQ_BANDS.size) { index ->
            val gain = gains.getOrElse(index) { 0f }.coerceIn(-EQ_MAX_DB, EQ_MAX_DB)
            // A band the file's sample rate can't hold is left out.
            if (abs(gain) < 0.05f || EQ_BANDS[index] >= sampleRate * 0.45) return@Array null
            val amplitude = 10.0.pow(gain / 40.0)
            val angle = 2 * PI * EQ_BANDS[index] / sampleRate
            val alpha = sin(angle) / (2 * BAND_Q)
            val a0 = 1 + alpha / amplitude
            val middle = -2 * cos(angle) / a0
            Band((1 + alpha * amplitude) / a0, middle, (1 - alpha * amplitude) / a0, middle, (1 - alpha / amplitude) / a0)
        }
    }

    fun process(sample: Float, channel: Int): Float {
        var value = sample.toDouble()
        for (index in bands.indices) {
            val band = bands[index] ?: continue
            val out = band.b0 * value + first[index][channel]
            first[index][channel] = band.b1 * value - band.a1 * out + second[index][channel]
            second[index][channel] = band.b2 * value - band.a2 * out
            value = out
        }
        return value.toFloat()
    }

    fun clear() {
        first.forEach { it.fill(0.0) }
        second.forEach { it.fill(0.0) }
    }
}
