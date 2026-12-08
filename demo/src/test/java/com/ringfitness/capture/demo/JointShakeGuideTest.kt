package com.ringfitness.capture.demo

import org.junit.Assert.*
import org.junit.Test

class JointShakeGuideTest {
    private val second = 1_000_000_000L

    @Test fun openingAndClosingNeedSeparateForegroundConfirmations() {
        val guide = JointShakeGuide()
        assertFalse(guide.confirm(second))
        assertFalse(guide.requestClose(second))
        assertTrue(guide.readyForOpening())
        assertTrue(guide.shown(2 * second))
        assertFalse(guide.confirm(3 * second))
        assertTrue(guide.confirm(8 * second))
        assertFalse(guide.confirm(8 * second))
        assertEquals(60_000L, guide.exerciseElapsedMs(68 * second))
        assertTrue(guide.requestClose(68 * second))
        assertFalse(guide.requestClose(69 * second))
        assertFalse(guide.confirm(71 * second))
        assertTrue(guide.shown(74 * second))
        assertTrue(guide.confirm(81 * second))
        assertEquals(60_000L, guide.exerciseElapsedMs(82 * second))
        assertEquals(81 * second, guide.closeDone)
        assertEquals("finishing", guide.stage)
    }

    @Test fun expiredOrStaleClicksAreRejectedAndClosingRetryKeepsWorkBoundary() {
        val guide = JointShakeGuide()
        guide.readyForOpening()
        guide.shown(second)
        val oldAttempt = guide.attempt
        assertFalse(guide.confirm(32 * second))
        assertTrue(guide.expired(32 * second))
        assertTrue(guide.retry())
        assertFalse(guide.current("opening",oldAttempt))
        assertTrue(guide.shown(34 * second))
        assertTrue(guide.confirm(41 * second))
        guide.requestClose(80 * second)
        guide.shown(85 * second)
        guide.retry()
        assertFalse(guide.shown(79 * second))
        assertTrue(guide.shown(95 * second))
        assertTrue(guide.confirm(101 * second))
        assertEquals(80 * second, guide.closeRequested)
        assertEquals(95 * second, guide.closePrompt)
        assertEquals(39_000L, guide.exerciseElapsedMs(103 * second))
    }

    @Test fun reconnectRetryAndManualStopKeepTheOriginalExerciseClock() {
        val guide = JointShakeGuide()
        guide.readyForOpening()
        guide.shown(second)
        guide.confirm(5 * second)
        guide.linkLost()
        assertTrue(guide.readyForReconnect())
        assertTrue(guide.shown(20 * second))
        val first = guide.attempt
        assertTrue(guide.expired(51 * second))
        assertFalse(guide.confirm(51 * second))
        assertTrue(guide.retry())
        assertFalse(guide.current("reconnect", first))
        assertTrue(guide.shown(52 * second))
        assertEquals(48_000L, guide.exerciseElapsedMs(53 * second))
        assertTrue(guide.requestClose(55 * second))
        assertEquals("closing", guide.stage)
        assertEquals(0L, guide.prompt)
        assertFalse(guide.skipReconnect())
        assertTrue(guide.shown(56 * second))
        assertTrue(guide.confirm(60 * second))
        assertEquals(50_000L, guide.exerciseElapsedMs(61 * second))
    }

    @Test fun aLossDuringOpeningOrClosingOnlyRestartsTheCurrentAction() {
        val guide = JointShakeGuide()
        guide.readyForOpening()
        guide.shown(second)
        guide.linkLost()
        assertEquals("opening", guide.stage)
        assertFalse(guide.confirm(6 * second))
        guide.shown(7 * second)
        guide.confirm(11 * second)
        assertFalse(guide.readyForReconnect())
        guide.requestClose(25 * second)
        guide.shown(26 * second)
        guide.linkLost()
        assertEquals("closing", guide.stage)
        assertFalse(guide.confirm(30 * second))
        assertEquals(25 * second, guide.closeRequested)
        assertTrue(guide.shown(31 * second))
        assertTrue(guide.confirm(35 * second))
        guide.linkLost()
        assertFalse(guide.readyForReconnect())
    }
}
