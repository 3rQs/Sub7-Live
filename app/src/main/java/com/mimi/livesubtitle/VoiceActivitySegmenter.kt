package com.mimi.livesubtitle

import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

internal class VoiceActivitySegmenter(
    private val sampleRate: Int,
    @Volatile var silenceThresholdMs: Double = 240.0,
    @Volatile var maxUtteranceMs: Double = 2600.0,
    @Volatile var softLimitMs: Double = 1600.0,
    private val preRollMs: Double = 200.0
) {
    private val utterance = ByteArrayOutputStream()
    private val preRollChunks = ArrayDeque<ByteArray>()
    private var preRollBytes = 0
    private val maxPreRollBytes = ((sampleRate * 2) * (preRollMs / 1000.0)).toInt().coerceAtLeast(1024)

    private var speaking = false
    private var speechMs = 0.0
    private var silenceMs = 0.0
    private var noiseFloor = 120.0
    private var previousInput = 0.0
    private var previousHighPass = 0.0
    private var previousLowPass = 0.0

    fun updateThresholds(silenceMsValue: Double, maxMsValue: Double) {
        val safeSilence = silenceMsValue.coerceIn(120.0, 600.0)
        val safeMax = maxMsValue.coerceIn(1200.0, 5000.0)
        silenceThresholdMs = safeSilence
        maxUtteranceMs = safeMax
        softLimitMs = (safeMax * 0.62).coerceIn(900.0, safeMax - 300.0)
    }

    fun push(input: ByteArray, length: Int): List<ByteArray> {
        val byteCount = length.coerceIn(0, input.size) and -2
        if (byteCount == 0) return emptyList()

        var sumSquares = 0.0
        var crossings = 0
        var previousSign = 0
        val samples = byteCount / 2

        val lowPassAlpha = if (sampleRate <= 16000) 0.65 else 0.38
        for (i in 0 until samples) {
            val offset = i * 2
            val raw = ((input[offset].toInt() and 0xff) or
                (input[offset + 1].toInt() shl 8)).toShort().toDouble()
            val high = 0.96 * (previousHighPass + raw - previousInput)
            previousInput = raw
            previousHighPass = high
            val band = previousLowPass + lowPassAlpha * (high - previousLowPass)
            previousLowPass = band
            val value = band.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            sumSquares += value.toDouble() * value
            val sign = if (value >= 0) 1 else -1
            if (previousSign != 0 && sign != previousSign) crossings++
            previousSign = sign
        }

        val rms = sqrt(sumSquares / samples.coerceAtLeast(1))
        val zcr = crossings.toDouble() / samples.coerceAtLeast(1)
        val durationMs = samples * 1000.0 / sampleRate
        val speechLike = rms >= maxOf(280.0, noiseFloor * 2.1) && zcr in 0.008..0.42

        if (!speaking && !speechLike) {
            noiseFloor = (noiseFloor * 0.96 + rms * 0.04).coerceIn(40.0, 650.0)
            pushPreRoll(input, byteCount)
            return emptyList()
        }

        if (speechLike) {
            if (!speaking) {
                speaking = true
                speechMs = 0.0
                silenceMs = 0.0
                utterance.reset()
                while (preRollChunks.isNotEmpty()) {
                    utterance.write(preRollChunks.removeFirst())
                }
                preRollBytes = 0
            }
            speechMs += durationMs
            silenceMs = 0.0
        } else if (speaking) {
            silenceMs += durationMs
        }

        if (speaking) {
            utterance.write(input, 0, byteCount)
        }

        val currentSilenceLimit = silenceThresholdMs
        val effectiveSilenceMs = if (speechMs >= softLimitMs) {
            minOf(currentSilenceLimit, 120.0)
        } else {
            currentSilenceLimit
        }

        if (speaking && (silenceMs >= effectiveSilenceMs || speechMs + silenceMs >= maxUtteranceMs)) {
            return finish()?.let { listOf(it) } ?: emptyList()
        }
        return emptyList()
    }

    fun flush(): ByteArray? = finish()

    private fun pushPreRoll(input: ByteArray, byteCount: Int) {
        val copy = input.copyOf(byteCount)
        preRollChunks.addLast(copy)
        preRollBytes += byteCount
        while (preRollBytes > maxPreRollBytes && preRollChunks.size > 1) {
            val removed = preRollChunks.removeFirst()
            preRollBytes -= removed.size
        }
    }

    private fun finish(): ByteArray? {
        val result = if (speaking && speechMs >= 180.0) utterance.toByteArray() else null
        utterance.reset()
        speaking = false
        speechMs = 0.0
        silenceMs = 0.0
        return result
    }
}
