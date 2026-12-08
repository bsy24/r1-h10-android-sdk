package com.ringfitness.capture.demo

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class CaptureServiceLiveRingTest {
    @Test fun shakeRequiresRecentSamplesFromBothRingAndBothPolarStreams() {
        val progress = JointSampleProgress()
        progress.ring(200, 0, 100)
        progress.polar(130, 200, 100)
        assertFalse(progress.ready(100, liveRing = true))
        progress.ring(220, 10, 200)
        assertTrue(progress.ready(200, liveRing = true))

        // H10 can continue sending ECG while ACC is stalled.
        progress.polar(700, 200, 4_200)
        progress.ring(900, 101, 4_200)
        assertFalse(progress.ready(4_200, liveRing = true))
        progress.polar(710, 800, 4_250)
        assertTrue(progress.ready(4_250, liveRing = true))

        // Re-reading the same PPG count does not make that stream fresh.
        progress.ring(1_650, 101, 8_205)
        progress.polar(1_090, 1_590, 8_205)
        assertFalse(progress.ready(8_205, liveRing = true))
        assertTrue(progress.ready(8_205, liveRing = false))
        progress.ring(1_660, 201, 8_250)
        assertTrue(progress.ready(8_250, liveRing = true))
    }

    private val samples = RingLiveImuSnapshot(true, true, 200, 0, null, ppgSamples = 25,
        ringStartUptimeMs = 20_012, ringStartRequestElapsedNs = 500_000_000,
        ringStartReplyElapsedNs = 510_000_000)

    @Test fun verifiedDualCapturePersistsCountsSettingsAndHardwareClockAnchor() {
        val data = JSONObject()
        recordLiveRingSnapshot(data, samples.copy(verified = false, ppgSamples = 0), withPpg = true)
        assertFalse(data.has("ringImuHz"))
        recordLiveRingSnapshot(data, samples, withPpg = true)
        assertEquals(200, data.getInt("ringImuHz"))
        assertEquals(25, data.getInt("ringPpgHz"))
        recordLiveRingSnapshot(data, samples.copy(samples = 190, ppgSamples = 20,
            ringStartUptimeMs = 0, ringStartRequestElapsedNs = 0, ringStartReplyElapsedNs = 0), withPpg = true)
        assertEquals(200, data.getInt("imu"))
        assertEquals(25, data.getInt("ppg"))
        assertEquals(20_012L, data.getLong("ringStartUptimeMs"))
        assertEquals(500_000_000L, data.getLong("ringStartRequestElapsedNs"))
        assertEquals(510_000_000L, data.getLong("ringStartReplyElapsedNs"))
        finishLiveRingSnapshot(data, samples.copy(connected = false), withPpg = true)
        assertTrue(data.getBoolean("ringReadable"))
        assertTrue(data.getBoolean("ringComplete"))
    }

    @Test fun failedOrIncompleteDualStreamKeepsAvailableSamplesAndIssue() {
        for (partial in listOf(samples.copy(issue = "戒指断连"), samples.copy(ppgSamples = 0),
                               samples.copy(ppgGaps = 1), samples.copy(gaps = 1))) {
            val data = JSONObject()
            finishLiveRingSnapshot(data, partial, withPpg = true)
            assertTrue(data.getBoolean("ringReadable"))
            assertFalse(data.getBoolean("ringComplete"))
            assertEquals(partial.samples, data.getLong("imu"))
            assertEquals(partial.ppgSamples, data.getLong("ppg"))
            assertTrue(data.getString("ringIssue").isNotBlank())
            if (partial.issue != null) assertEquals(partial.issue, data.getString("ringIssue"))
        }
        val rejected = JSONObject().put("ringIssue", "戒指已被占用")
        finishLiveRingSnapshot(rejected, null, withPpg = true)
        assertEquals("戒指已被占用", rejected.getString("ringIssue"))
        assertFalse(rejected.getBoolean("ringComplete"))
    }

    @Test fun singleLiveImuCanFinishWithoutPpgOrJointAnchor() {
        val data = JSONObject()
        finishLiveRingSnapshot(data, samples.copy(ppgSamples = 0), withPpg = false)
        assertTrue(data.getBoolean("ringComplete"))
        assertFalse(data.has("ringPpgHz"))
        assertFalse(data.has("ringStartUptimeMs"))
    }
}
