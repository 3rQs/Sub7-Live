package com.mimi.livesubtitle

/**
 * Rate Limiter แบบง่ายสำหรับจำกัดจำนวนครั้งที่เรียก Gemini API
 * ใช้กลไก minimum interval ระหว่างการเรียกแต่ละครั้ง
 */
class RateLimiter(
    private val minIntervalMs: Long = 1000
) {

    private var lastCallTimeMs = 0L
    private val lock = Any()

    /**
     * พยายามเรียกใช้งาน ถ้ายังไม่ถึงเวลาที่กำหนด จะคืนค่า false
     * ถ้าผ่าน จะคืนค่า true และบันทึกเวลาปัจจุบัน
     */
    fun tryAcquire(): Boolean {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val elapsed = now - lastCallTimeMs
            if (elapsed >= minIntervalMs || lastCallTimeMs == 0L) {
                lastCallTimeMs = now
                return true
            }
            return false
        }
    }

    fun setMinIntervalMs(intervalMs: Long) {
        synchronized(lock) {
            this@RateLimiter.minIntervalMs // cannot reassign val, use constructor instead
        }
    }
}

/**
 * Rate Limiter แบบปรับค่า interval ได้
 */
class MutableRateLimiter(
    private var minIntervalMs: Long = 1000
) {

    private var lastCallTimeMs = 0L
    private val lock = Any()

    fun tryAcquire(): Boolean {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val elapsed = now - lastCallTimeMs
            if (elapsed >= minIntervalMs || lastCallTimeMs == 0L) {
                lastCallTimeMs = now
                return true
            }
            return false
        }
    }

    fun setMinIntervalMs(intervalMs: Long) {
        synchronized(lock) {
            minIntervalMs = intervalMs
        }
    }

    fun getMinIntervalMs(): Long {
        synchronized(lock) {
            return minIntervalMs
        }
    }
}
