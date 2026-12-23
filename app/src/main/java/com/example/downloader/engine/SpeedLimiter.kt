package com.example.downloader.engine

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe token-bucket byte-rate limiter shared across concurrent chunk workers.
 * A limit of 0 means unlimited speed.
 */
class SpeedLimiter(@Volatile var bytesPerSecondLimit: Long = 0L) {

    private val lock = Any()
    private var availableTokens: Double = 0.0
    private var lastRefillMs: Long = SystemClock.elapsedRealtime()
    private val totalConsumed = AtomicLong(0L)

    fun acquire(bytes: Int) {
        if (bytes <= 0) return
        totalConsumed.addAndGet(bytes.toLong())
        val limit = bytesPerSecondLimit
        if (limit <= 0L) return

        var remaining = bytes.toDouble()
        while (remaining > 0.0) {
            var sleepMs = 0L
            synchronized(lock) {
                val activeLimit = bytesPerSecondLimit
                if (activeLimit <= 0L) return

                val now = SystemClock.elapsedRealtime()
                val elapsedMs = (now - lastRefillMs).coerceAtLeast(0L)
                if (elapsedMs > 0L) {
                    val refilled = (activeLimit.toDouble() * elapsedMs.toDouble()) / 1000.0
                    val maxBurst = activeLimit.toDouble().coerceAtLeast(MIN_BURST_BYTES)
                    availableTokens = (availableTokens + refilled).coerceAtMost(maxBurst)
                    lastRefillMs = now
                }

                if (availableTokens >= remaining) {
                    availableTokens -= remaining
                    remaining = 0.0
                } else {
                    if (availableTokens > 0.0) {
                        remaining -= availableTokens
                        availableTokens = 0.0
                    }
                    val waitMs = ((remaining * 1000.0) / activeLimit.toDouble()).toLong()
                    sleepMs = waitMs.coerceIn(5L, 120L)
                }
            }
            if (sleepMs > 0L) {
                Thread.sleep(sleepMs)
            }
        }
    }

    companion object {
        private const val MIN_BURST_BYTES = 32.0 * 1024.0
    }
}
