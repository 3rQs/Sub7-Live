package com.mimi.livesubtitle

import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/** Band-limits playback audio and segments speech-like intervals using an energy VAD. */
internal class VoiceActivitySegmenter(
    private val sampleRate: Int,
    private val silenceThresholdMs: Double = 420.0,
    private val maxUtteranceMs: Double = 6500.0
) {
    private val utterance = ByteArrayOutputStream()
    private var speaking = false
    private var speechMs = 0.0
    private var silenceMs = 0.0
    private var noiseFloor = 120.0
    private var previousInput = 0.0
    private var previousHighPass = 0.0
    private var previousLowPass = 0.0

    fun push(input: ByteArray, length: Int): List<ByteArray> {
        val byteCount = length.coerceIn(0, input.size) and -2
        if (byteCount == 0) return emptyList()
        val filtered = ByteArray(byteCount)
        var sumSquares = 0.0
        var crossings = 0
        var previousSign = 0
        val samples = byteCount / 2
        for (i in 0 until samples) {
            val offset = i * 2
            val raw = ((input[offset].toInt() and 0xff) or (input[offset + 1].toInt() shl 8)).toShort().toDouble()
            val high = 0.97 * (previousHighPass + raw - previousInput)
            previousInput = raw
            previousHighPass = high
            val band = previousLowPass + 0.38 * (high - previousLowPass)
            previousLowPass = band
            val value = band.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            filtered[offset] = value.toByte()
            filtered[offset + 1] = (value shr 8).toByte()
            sumSquares += value.toDouble() * value
            val sign = if (value >= 0) 1 else -1
            if (previousSign != 0 && sign != previousSign) crossings++
            previousSign = sign
        }
        val rms = sqrt(sumSquares / samples.coerceAtLeast(1))
        val zcr = crossings.toDouble() / samples.coerceAtLeast(1)
        val durationMs = samples * 1000.0 / sampleRate
        val speechLike = rms >= maxOf(320.0, noiseFloor * 2.2) && zcr in 0.008..0.38
        if (!speaking && !speechLike) {
            noiseFloor = (noiseFloor * 0.96 + rms * 0.04).coerceIn(40.0, 700.0)
            return emptyList()
        }
        if (speechLike) {
            if (!speaking) {
                speaking = true
                speechMs = 0.0
                silenceMs = 0.0
                utterance.reset()
            }
            speechMs += durationMs
            silenceMs = 0.0
        } else if (speaking) silenceMs += durationMs
        if (speaking) utterance.write(filtered)
        if (speaking && (silenceMs >= silenceThresholdMs || speechMs + silenceMs >= maxUtteranceMs)) {
            return finish()?.let { listOf(it) } ?: emptyList()
        }
        return emptyList()
    }

    fun flush(): ByteArray? = finish()

    private fun finish(): ByteArray? {
        val result = if (speaking && speechMs >= 240.0) utterance.toByteArray() else null
        utterance.reset()
        speaking = false
        speechMs = 0.0
        silenceMs = 0.0
        return result
    }
}
