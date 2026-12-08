package com.ringfitness.capture.demo

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlin.math.sin
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ShakeAlignmentTest {
    private val start = 3_000_000_000L
    private val finish = start + 3_600_000_000_000L
    private val first = start..start + 6_000_000_000L
    private val last = finish..finish + 6_000_000_000L

    private fun pulse(t: Double): Double {
        val center = listOf(1.10, 1.28, 1.74, 2.00, 3.10, 3.31)
        val width = listOf(0.038, 0.055, 0.050, 0.045, 0.062, 0.042)
        val amp = listOf(0.75, -0.48, 1.05, -0.63, 0.82, -0.54)
        return center.indices.sumOf {
            val d = (t - center[it]) / width[it]
            amp[it] * exp(-0.5 * d * d)
        }
    }

    private fun motion(at: Long, hz: Int, biasMs: Long, gap: Boolean = false,
                       quiet: Boolean = false): ShakeAlignment.Motion {
        fun build(ring: Boolean): List<ShakeAlignment.Point> {
            val rate = if (ring) hz else 200
            return (-2 * rate..8 * rate).mapNotNull { i ->
                val seconds = i.toDouble() / rate
                if (ring && gap && seconds in 1.65..1.85) return@mapNotNull null
                val signal = if (quiet && ring) 0.0 else pulse(seconds)
                val physical = at + (seconds * 1e9).roundToLong()
                val t = if (ring) physical + biasMs * 1_000_000L else physical
                val x = signal + 0.002 * sin(i * 3.723)
                val y = 0.3 * signal
                if (ring) ShakeAlignment.Point(t, -1.2 * y, -1.0, 1.2 * x, i.toLong())
                else ShakeAlignment.Point(t, x, y, 1.0, i.toLong())
            }
        }
        return ShakeAlignment.Motion(build(true), build(false))
    }

    @Test fun asymmetricMultiPeakActionAlignsRotatedSensorsAndDrift() {
        for (hz in listOf(50, 200)) {
            val fit = ShakeAlignment.fit(first, last, hz, motion(start, hz, -115), motion(finish, hz, 425))
            val midpoint = (start + finish) / 2 + 2_000_000_000L
            val interpolatedRingMid = midpoint + 155_000_000L
            assertTrue(abs(fit.map(interpolatedRingMid) - midpoint) <= 10_000_000L)
            assertTrue(abs((fit.slope - 1) * 1e6 + 150) < 7)
            assertTrue(fit.opening.peaks >= 3)
        }
    }

    @Test fun missingPartOfTheRingActionDoesNotBecomeAnAnchor() {
        assertThrows(IllegalArgumentException::class.java) {
            ShakeAlignment.fit(first, last, 200, motion(start, 200, 130, gap = true), motion(finish, 200, 200))
        }
    }

    @Test fun quietRingAndActiveChestAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ShakeAlignment.fit(first, last, 200, motion(start, 200, 130, quiet = true), motion(finish, 200, 200))
        }
    }

    @Test fun anIsolatedImpulseCannotDetermineWhichPeaksCorrespond() {
        val m = motion(start, 200, 0)
        fun isolated(trace: List<ShakeAlignment.Point>) = trace.map {
            val t = (it.ns - start) / 1e9
            it.copy(x = exp(-0.5 * (t - 2.0) * (t - 2.0) / 0.002), y = 0.0, z = 1.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShakeAlignment.fit(first, last, 200, ShakeAlignment.Motion(isolated(m.ring), isolated(m.polar)),
                motion(finish, 200, 0))
        }
    }

    @Test fun incompatibleEndpointOffsetsCannotDefineAClockRate() {
        val at = start + 35_000_000_000L
        val end = at..at + 6_000_000_000L
        val error = assertThrows(ShakeAlignment.PairingFailure::class.java) {
            ShakeAlignment.fit(first, end, 200, motion(start, 200, -100), motion(at, 200, 900))
        }
        assertTrue(error.message.orEmpty().contains("时钟漂移"))
    }

    @Test fun twoPlausibleRingOffsetsAreRejected() {
        // Two disjoint copies fit inside the closing drift-search range; identical shape makes offset unknowable.
        val good = motion(finish, 200, 150)
        val another = good.ring.map { it.copy(ns = it.ns + 4_000_000_000L) }
        val overlapAt = finish + 4_000_000_000L
        val joined = (good.ring.filter { it.ns < overlapAt } + another.filter { it.ns >= overlapAt })
            .mapIndexed { i, it -> it.copy(index = i.toLong()) }
        val error = assertThrows(ShakeAlignment.PairingFailure::class.java) {
            ShakeAlignment.fit(first, last, 200, motion(start, 200, 0), good.copy(ring = joined))
        }
        assertTrue(error.message.orEmpty().contains("多种峰配对"))
    }

    @Test fun reversedSampleClockIsNotAMotionPairingFailure() {
        val m = motion(start, 200, 0)
        val error = assertThrows(IllegalArgumentException::class.java) {
            ShakeAlignment.fit(first, last, 200, m.copy(ring = m.ring.reversed()), motion(finish, 200, 0))
        }
        assertTrue(error !is ShakeAlignment.PairingFailure)
        assertTrue(error.message.orEmpty().contains("时间倒退"))
    }

    private fun separated(at: Long, hz: Int, secondRingShift: Double = 0.0,
                          ringHasSecond: Boolean = true): ShakeAlignment.Motion {
        fun points(isRing: Boolean): List<ShakeAlignment.Point> {
            val rate = if (isRing) hz else 200
            return (-2 * rate..13 * rate).map { i ->
                val t = i.toDouble() / rate
                val t2 = t - 5.2 - (if (isRing) secondRingShift else 0.0)
                val v = pulse(t) + (if (!isRing || ringHasSecond) 0.88 * pulse(t2 * 1.43) else 0.0)
                val ns = at + (t * 1e9).roundToLong() - (if (isRing) 65_000_000L else 0L)
                if (isRing) ShakeAlignment.Point(ns, 1.0, 0.0, -1.1 * v, i.toLong())
                else ShakeAlignment.Point(ns, 0.0, v, 1.0, i.toLong())
            }
        }
        return ShakeAlignment.Motion(points(true), points(false))
    }

    @Test fun separatedIndependentBurstsConfirmOneOffset() {
        val window = start..start + 10_000_000_000L
        for (hz in listOf(50, 200)) {
            val fit = ShakeAlignment.fit(window, last, hz, separated(start, hz), motion(finish, hz, -65))
            assertTrue(fit.opening.independentBursts.size == 2)
            assertTrue(fit.opening.independentBursts.all { it.peaks >= 3 })
            assertTrue(abs(fit.opening.polarNs - fit.opening.ringNs - 65_000_000L) <= 10_000_000L)
        }
    }

    @Test fun conflictingGroupOffsetsOrOneSidedSecondBurstRejectEndpoint() {
        val window = start..start + 10_000_000_000L
        val conflict = assertThrows(IllegalArgumentException::class.java) {
            ShakeAlignment.fit(window, last, 200, separated(start, 200, secondRingShift = 0.3), motion(finish, 200, -65))
        }
        assertTrue(conflict.message.orEmpty().contains("时间差不一致"))
        assertThrows(IllegalArgumentException::class.java) {
            ShakeAlignment.fit(window, last, 50, separated(start, 50, ringHasSecond = false), motion(finish, 50, -65))
        }
    }
}
