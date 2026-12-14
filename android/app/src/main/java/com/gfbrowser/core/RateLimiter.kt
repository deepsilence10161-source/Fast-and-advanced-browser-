package com.gfbrowser.core

import java.util.ArrayDeque

/**
 * Sliding-window action budget shared by every mutating agent command.
 * Pure logic: caller passes `nowMs`, so it is deterministic in unit tests.
 */
class RateLimiter(
    @Volatile var limit: Int = 240,
    @Volatile var windowSeconds: Double = 60.0,
) {
    private val events = ArrayDeque<Long>()

    @Synchronized
    fun check(nowMs: Long): RateDecision {
        prune(nowMs)
        val remaining = limit - events.size
        if (remaining <= 0) {
            val oldest = events.peekFirst() ?: nowMs
            val retryMs = (windowSeconds * 1000.0 - (nowMs - oldest)).coerceAtLeast(0.0)
            val retrySeconds = kotlin.math.ceil(retryMs / 1000.0).toInt().coerceAtLeast(1)
            return RateDecision(
                allowed = false,
                limit = limit,
                remaining = 0,
                retryAfterSeconds = retrySeconds,
                windowSeconds = windowSeconds,
            )
        }
        events.addLast(nowMs)
        return RateDecision(
            allowed = true,
            limit = limit,
            remaining = remaining - 1,
            retryAfterSeconds = 0,
            windowSeconds = windowSeconds,
        )
    }

    @Synchronized
    fun snapshot(nowMs: Long): RateDecision {
        prune(nowMs)
        return RateDecision(
            allowed = true,
            limit = limit,
            remaining = (limit - events.size).coerceAtLeast(0),
            retryAfterSeconds = 0,
            windowSeconds = windowSeconds,
        )
    }

    @Synchronized
    fun reset() = events.clear()

    private fun prune(nowMs: Long) {
        val cutoff = nowMs - (windowSeconds * 1000.0).toLong()
        while (events.isNotEmpty() && events.peekFirst() <= cutoff) events.pollFirst()
    }
}

data class RateDecision(
    val allowed: Boolean,
    val limit: Int,
    val remaining: Int,
    val retryAfterSeconds: Int,
    val windowSeconds: Double,
)
