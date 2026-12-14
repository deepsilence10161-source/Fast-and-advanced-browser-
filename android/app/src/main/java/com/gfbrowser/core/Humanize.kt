package com.gfbrowser.core

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

data class Point(val x: Double, val y: Double)

object Bezier {
    /** Cubic Bezier point for 0 <= t <= 1. */
    fun point(p0: Point, p1: Point, p2: Point, p3: Point, t: Double): Point {
        val u = 1.0 - t
        val x = u * u * u * p0.x + 3 * u * u * t * p1.x + 3 * u * t * t * p2.x + t * t * t * p3.x
        val y = u * u * u * p0.y + 3 * u * u * t * p1.y + 3 * u * t * t * p2.y + t * t * t * p3.y
        return Point(x, y)
    }

    /** Curved, slightly overshooting pointer path between two points. */
    fun path(start: Point, end: Point, steps: Int, rng: Random, jitter: Double = 0.22): List<Point> {
        val distance = hypot(end.x - start.x, end.y - start.y)
        val bend = max(12.0, distance * jitter)
        val controlA = Point(
            start.x + (end.x - start.x) * 0.33 + rng.nextDouble(-bend, bend),
            start.y + (end.y - start.y) * 0.33 + rng.nextDouble(-bend, bend),
        )
        val controlB = Point(
            start.x + (end.x - start.x) * 0.72 + rng.nextDouble(-bend, bend),
            start.y + (end.y - start.y) * 0.72 + rng.nextDouble(-bend * 0.5, bend * 0.5),
        )
        return (0..steps).map { point(start, controlA, controlB, end, it.toDouble() / steps) }
    }
}

/**
 * Humanization = pacing only. No fingerprint spoofing, no navigator patches —
 * just organic pointer paths, keystroke gaps and swipe physics. Seeded for tests.
 */
class Humanizer(private val config: GfConfig, seed: Long? = null) {
    private val rng = if (seed != null) Random(seed) else Random.Default

    /** Shared RNG so callers keep a single reproducible stream. */
    fun random(): Random = rng

    fun keyDelayMs(): Double = rng.nextDouble(config.humanKeyDelayMinMs, config.humanKeyDelayMaxMs)
    fun moveDelayMs(): Double = rng.nextDouble(config.humanMoveDelayMinMs, config.humanMoveDelayMaxMs)
    fun holdMs(): Double = rng.nextDouble(45.0, 110.0)
    fun microIdleMs(): Double = rng.nextDouble(250.0, 650.0)

    fun stepsFor(start: Point, end: Point): Int =
        max(8, min(28, (hypot(end.x - start.x, end.y - start.y) / 55).toInt()))

    /** Reel-style swipe steps: total pixels + per-step pause + end dwell. */
    fun reelSwipe(viewportHeight: Double, direction: Int): SwipePlan {
        val sign = if (direction < 0) -1.0 else 1.0
        val total = sign * viewportHeight * rng.nextDouble(0.82, 0.98)
        val steps = rng.nextInt(7, 14)
        val perStepMs = rng.nextDouble(14.0, 34.0)
        val dwellMs = microIdleMs()
        return SwipePlan(totalDy = total, steps = steps, perStepMs = perStepMs, dwellMs = dwellMs)
    }

    fun wheelSwipe(viewportHeight: Double, direction: Int): SwipePlan {
        val sign = if (direction < 0) -1.0 else 1.0
        return SwipePlan(
            totalDy = sign * viewportHeight * 0.85,
            steps = rng.nextInt(6, 13),
            perStepMs = rng.nextDouble(12.0, 30.0),
            dwellMs = 0.0,
        )
    }

    fun clickPoint(x: Double, y: Double, width: Double, height: Double): Point {
        val px = x + width * rng.nextDouble(0.32, 0.68)
        val py = y + height * rng.nextDouble(0.32, 0.68)
        return Point(px, py)
    }
}

data class SwipePlan(
    val totalDy: Double,
    val steps: Int,
    val perStepMs: Double,
    val dwellMs: Double,
)
