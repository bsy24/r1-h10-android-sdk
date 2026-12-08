package com.ringfitness.capture.demo

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class LiveImuSessionTest {
    @Test fun dual200PreferenceMigratesWithoutChangingLegacyCapturesOrOtherRates() {
        assertEquals(SessionArchive.LIVE_IMU_PPG, SessionArchive.ringTransportFor("both", 200, "offline"))
        assertEquals(SessionArchive.LIVE_IMU_PPG, SessionArchive.ringTransportFor("both", 200, SessionArchive.LIVE_IMU_PPG))
        assertEquals("offline", SessionArchive.ringTransportFor("both", 50, "offline"))
        assertEquals("offline", SessionArchive.ringTransportFor("ring", 200, "offline"))
        assertEquals(SessionArchive.LIVE_IMU, SessionArchive.ringTransportFor("ring", 200, SessionArchive.LIVE_IMU))
        assertTrue(runCatching { SessionArchive.ringTransportFor("both", 50, SessionArchive.LIVE_IMU_PPG) }.isFailure)
    }

    @Test fun unpairedLiveArchiveRetainsGreenOpticalFramesAndDescribesInterruptedStreams() {
        val context: Context = RuntimeEnvironment.getApplication()
        val id = "live-dual-unpaired"
        val dir = SessionArchive.directory(context, id)
        assertTrue(File(dir, "ring").mkdirs())
        val data = SessionArchive.blank().put("session", id).put("mode", "both")
            .put("shakeProtocol", 1).put("ringTransport", SessionArchive.LIVE_IMU_PPG)
            .put("phase", "recording").put("ringRecording", true)
        SessionArchive.save(context, data, true)
        for (name in listOf("imu.csv", "ppg.csv", "imu_frames.csv", "ppg_frames.csv")) File(dir, "ring/$name").writeText(name)
        val output = ByteArrayOutputStream()
        SessionArchive.writeUnpairedZip(dir, output, "缺少结束抖动")
        val entries = ZipInputStream(output.toByteArray().inputStream()).use { input ->
            generateSequence { input.nextEntry }.associate { it.name to input.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals("ppg_frames.csv", entries["ring/ppg_frames.csv"])
        assertEquals("imu_frames.csv", entries["ring/imu_frames.csv"])
        val meta = JSONObject(entries.getValue("session.json"))
        assertEquals("partial", meta.getString("phase"))
        assertTrue(meta.getString("ringIssue").contains("PPG"))
        assertEquals("pairing_failed", JSONObject(entries.getValue("pairing_status.json")).getString("status"))
        assertEquals("recording", SessionArchive.read(dir).getString("phase"))
    }

    @Test fun interruptedLiveSessionCanExportAllPhoneSamplesWithoutRingRecoveryOrAutomaticUpload() {
        val context: Context = RuntimeEnvironment.getApplication()
        val id = "live-only"
        val dir = SessionArchive.directory(context, id)
        assertTrue(File(dir, "ring").mkdirs())
        val data = SessionArchive.blank().put("session", id).put("phase", "recording")
            .put("mode", "ring").put("ringTransport", SessionArchive.LIVE_IMU).put("ringRecording", true)
        SessionArchive.save(context, data, true)
        val contents = mapOf("ring/imu.csv" to "online samples", "ring/imu_frames.csv" to "original frames")
        for ((name, value) in contents) File(dir, name).writeText(value)

        val recovered = SessionArchive.last(context)
        assertEquals("partial", recovered.getString("phase"))
        assertFalse(recovered.getBoolean("ringRecording"))
        assertTrue(recovered.getString("ringIssue").contains("可导出"))
        val history = SessionArchive.history(context, null).getJSONObject(0)
        assertEquals(SessionArchive.LIVE_IMU, history.getString("ringTransport"))
        assertFalse(history.getBoolean("ringRecoverable"))
        CloudUploads.onSessionFinalized(context, id)
        assertEquals("none", CloudUploads.status(context, id).getString("state"))

        for (original in listOf(false, true)) {
            val output = ByteArrayOutputStream()
            SessionArchive.writeZip(dir, output, original = original)
            val entries = ZipInputStream(output.toByteArray().inputStream()).use { input ->
                generateSequence { input.nextEntry }.associate { it.name to input.readBytes().toString(Charsets.UTF_8) }
            }
            assertEquals(contents.keys + "session.json", entries.keys)
            contents.forEach { (name, value) -> assertEquals(value, entries[name]) }
            val exported = JSONObject(entries.getValue("session.json"))
            assertEquals("partial", exported.getString("phase"))
            assertTrue(exported.getBoolean("interrupted"))
            assertFalse(exported.getBoolean("ringRecording"))
        }
        assertEquals("recording", SessionArchive.read(dir).getString("phase"))
    }
}
