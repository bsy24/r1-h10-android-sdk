package com.ringfitness.capture.demo

import org.junit.Assert.*
import org.junit.Test

class H10PmdTest {
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun dualStreamsUseDifferentMeasurementAndSettings() {
        assertArrayEquals(hex("02000001820001010e00"), H10Stream.ECG.startCommand())
        assertArrayEquals(hex("02020001c8000101100002010800"), H10Stream.ACC.startCommand())
        assertArrayEquals(hex("0302"), H10Stream.ACC.stopCommand())
        // Replies captured on the H10. The status byte is independent of trailing metadata.
        assertEquals(0, h10ResponseStatus(hex("f00202000001"), 2, H10Stream.ACC))
        assertNull(h10ResponseStatus(hex("f00200000000"), 2, H10Stream.ACC))
        assertNull(h10ResponseStatus(hex("f003020000"), 2, H10Stream.ACC))
        assertEquals(6, h10ResponseStatus(hex("f0020206"), 2, H10Stream.ACC))
        assertNull(h10ResponseStatus(hex("f00202"), 2, H10Stream.ACC))
    }

    @Test fun signedAccelerationAndTailTimestamp() {
        val frame = H10Frame.decode(hex("028a4cefb32c455208019cfcfcffb1019dfc0100ad01"), H10Stream.ACC)
        assertEquals(2, frame.count)
        assertEquals(599617758693379210L, frame.sampleTime(1))
        assertEquals(5_000_000L, frame.sampleTime(1) - frame.sampleTime(0))
        assertArrayEquals(intArrayOf(-868, -4, 433), IntArray(3) { frame.accMg(0, it) })
        assertArrayEquals(intArrayOf(-867, 1, 429), IntArray(3) { frame.accMg(1, it) })
    }

    @Test fun ecgKeepsSigned24BitAnd130Hz() {
        val frame = H10Frame.decode(hex("008a4cefb32c45520800ffff7f000080"), H10Stream.ECG)
        assertEquals(8388607, frame.ecgUv(0))
        assertEquals(-8388608, frame.ecgUv(1))
        assertEquals(7_692_308L, frame.sampleTime(1) - frame.sampleTime(0))
    }

    @Test fun malformedOrUnrequestedAccelerationDoesNotCountAsAFrame() {
        for (bad in listOf("028a4cefb32c45520801", "028a4cefb32c455208010000000000",
                "028a4cefb32c45520881000000000000", "008a4cefb32c45520801000000000000",
                "02000000000000008001000000000000", "02010000000000000001000000000000000000000000")) {
            assertThrows(IllegalArgumentException::class.java) { H10Frame.decode(hex(bad), H10Stream.ACC) }
        }
    }
}
