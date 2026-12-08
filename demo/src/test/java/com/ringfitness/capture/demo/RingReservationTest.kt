package com.ringfitness.capture.demo

import com.ringfitness.capture.R1CaptureClient
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test

class RingReservationTest {
    @Test fun fullBeforeAllocationCanRetryButFullAfterHeaderAllocationKeepsVerifiedId() {
        val before = RingStatus(false, 50, 0, 400, 150)
        assertNull(resolveFullStart(before, { before }) { fail("prior recording must be left alone") })
        val full = before.copy(sessionId = 51, error = -28)
        var starts = 0
        val result = reserveRingSession(80) {
            starts++
            val id = resolveFullStart(before, { full }) { allocated -> assertEquals(51L, allocated) }
            RingStart(id!!, it, 100, 10, 20, storageFull = true)
        }
        assertEquals(1, starts)
        assertTrue(result.storageFull)
        assertThrows(IllegalStateException::class.java) {
            resolveFullStart(before, { full }) { throw R1CaptureClient.RingError(-28) }
        }
        assertThrows(IllegalStateException::class.java) {
            resolveFullStart(before, { throw R1CaptureClient.RingError(-28) }) {}
        }
    }
    @Test fun startsOnceAtAcceptedLimitAndUsesThatAttemptsAnchors() {
        for (budget in listOf(240, 136, 72, 1)) {
            val attempts = mutableListOf<Int>()
            val started = reserveRingSession(240) { minutes ->
                attempts.add(minutes)
                if (minutes > budget) throw R1CaptureClient.RingError(-28)
                val now = attempts.size.toLong()
                RingStart(7L, minutes, now, 10L * now, 10L * now + 1)
            }
            assertEquals(240, attempts.first())
            assertTrue(attempts.zipWithNext().all { (a, b) -> a > b })
            assertEquals(budget, started.minutes)
            assertEquals(budget, attempts.last())
            assertEquals(attempts.size.toLong(), started.utcMs)
            assertEquals(10L * attempts.size, started.requestElapsedNs)
            assertEquals(started.requestElapsedNs + 1, started.replyElapsedNs)
        }
    }

    @Test fun respectsFirmwareMaximumAndReportsExhaustedCapacity() {
        val attempts = mutableListOf<Int>()
        val error = assertThrows(R1CaptureClient.RingError::class.java) {
            reserveRingSession(23) {
                attempts.add(it)
                throw R1CaptureClient.RingError(-28)
            }
        }
        assertEquals(-28, error.code)
        assertEquals(23, attempts.first())
        assertEquals(1, attempts.last())
    }

    @Test fun ambiguousAndNonCapacityErrorsNeverStartAnotherSession() {
        for (error in listOf(TimeoutException(), R1CaptureClient.RingError(-16))) {
            var attempts = 0
            val caught = assertThrows(Exception::class.java) {
                reserveRingSession(240) {
                    attempts++
                    throw error
                }
            }
            assertSame(error, caught)
            assertEquals(1, attempts)
        }
    }
}
