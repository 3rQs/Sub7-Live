package com.mimi.livesubtitle

/**
 * Voice Activity Detection แบบง่ายตามพลังงาน (Energy-based VAD)
 * คำนวณ RMS energy ของ PCM 16-bit แล้วเปรียบเทียบกับเกณฑ์
 */
class VoiceActivityDetector(
    private val sampleRate: Int = 44100,
    private val energyThreshold: Double = 300.0,
    private val silenceDurationMs: Long = 800,
    private val maxSegmentDurationMs: Long = 5000
) {

    private var isSpeech = false
    private var speechStartTimeMs = 0L
    private var lastSpeechTimeMs = 0L
    private var segmentBuffer = ByteArray(0)

    enum class SegmentResult {
        NONE,           // ยังไม่มีเซกเมนต์สมบูรณ์
        READY,          // มีเซกเมนต์พร้อมส่ง
        MAX_DURATION    // เกินระยะเวลาสูงสุด ต้องส่งแม้ยังไม่เงียบ
    }

    /**
     * ป้อนข้อมูล PCM แล้วตรวจสอบว่าควรส่งเซกเมนต์หรือไม่
     * คืนค่า SegmentResult พร้อมข้อมูลใน buffer ภายในอ็อบเจกต์นี้
     */
    fun process(pcm: ByteArray): SegmentResult {
        val energy = calculateRmsEnergy(pcm)
        val now = System.currentTimeMillis()

        if (energy > energyThreshold) {
            // เสียงพูด
            if (!isSpeech) {
                isSpeech = true
                speechStartTimeMs = now
                segmentBuffer = ByteArray(0) // เริ่มเซกเมนต์ใหม่
            }
            lastSpeechTimeMs = now
            segmentBuffer = appendBytes(segmentBuffer, pcm)
            return SegmentResult.NONE
        } else {
            // เสียงเงียบ
            if (isSpeech) {
                val silentFor = now - lastSpeechTimeMs
                val segmentDuration = now - speechStartTimeMs

                // ถ้าเงียบนานพอ หรือเกินระยะสูงสุด ให้ส่งเซกเมนต์
                if (silentFor >= silenceDurationMs || segmentDuration >= maxSegmentDurationMs) {
                    val result = if (segmentDuration >= maxSegmentDurationMs) {
                        SegmentResult.MAX_DURATION
                    } else {
                        SegmentResult.READY
                    }
                    isSpeech = false
                    segmentBuffer = appendBytes(segmentBuffer, pcm)
                    return result
                }
            }
            segmentBuffer = appendBytes(segmentBuffer, pcm)
            return SegmentResult.NONE
        }
    }

    /**
     * ดึงข้อมูลเซกเมนต์ที่สะสมไว้แล้วเคลียร์ buffer
     */
    fun takeSegment(): ByteArray {
        val segment = segmentBuffer
        segmentBuffer = ByteArray(0)
        return segment
    }

    fun isCurrentlySpeech(): Boolean = isSpeech

    private fun calculateRmsEnergy(pcm: ByteArray): Double {
        if (pcm.isEmpty()) return 0.0
        var sum = 0L
        // PCM 16-bit little-endian
        for (i in 0 until pcm.size - 1 step 2) {
            val sample = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            val signed = if (sample > 32767) sample - 65536 else sample
            sum += signed.toLong() * signed.toLong()
        }
        val mean = sum.toDouble() / (pcm.size / 2)
        return Math.sqrt(mean)
    }

    private fun appendBytes(a: ByteArray, b: ByteArray): ByteArray {
        val result = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, result, 0, a.size)
        System.arraycopy(b, 0, result, a.size, b.size)
        return result
    }
}
