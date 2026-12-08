package com.ringfitness.capture.demo

import android.app.job.JobScheduler
import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class UnpairedUploadTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val jobs get() = context.getSystemService(JobScheduler::class.java)!!.allPendingJobs

    private fun create(id: String, allowRaw: Boolean): File {
        val dir = SessionArchive.directory(context, id)
        val session = ShakeSessionFixture.writeDirect(dir)
            .put("shakeOpenPromptNs", ShakeSessionFixture.PHONE + 10_000_000_000L)
            .put("shakeOpenDoneNs", ShakeSessionFixture.PHONE + 18_000_000_000L)
        if (allowRaw) session.put("uploadUnpairedRaw", true)
        File(dir, "session.json").writeText(session.toString())
        return dir
    }

    private fun prepare(id: String): String {
        val token = jobs.single { it.extras.getString("id") == id && it.extras.getBoolean("prepare") }
            .extras.getString("request")!!
        assertFalse(CloudUploads.prepare(context, id, token) { false })
        return token
    }

    @Test fun newSessionQueuesMarkedOriginalAndRetriesSameFile() {
        val id = "unpaired-capture"
        val dir = create(id, allowRaw = true)
        CloudUploads.onSessionFinalized(context, id)
        val token = prepare(id)
        val info = CloudUploads.status(context, id)
        assertEquals(info.toString(), "queued", info.getString("state"))
        assertTrue(info.getBoolean("pairingFailed"))
        assertFalse(SessionArchive.alignedFile(dir).isFile)
        lateinit var name: String
        lateinit var bytes: ByteArray
        assertTrue(CloudUploads.perform(context, id, token, { false }) { file, remote, _, _ ->
            assertTrue(remote.matches(Regex("R1_H10_unpaired-capture_unpaired_raw_[0-9a-f]{24}\\.zip")))
            name = remote
            bytes = file.readBytes()
            ZipFile(file).use { zip ->
                val status = JSONObject(zip.getInputStream(zip.getEntry("pairing_status.json")).bufferedReader().use { it.readText() })
                assertEquals("自动配对失败", status.getString("label"))
                assertEquals(info.getString("pairingReason"), status.getString("reason"))
                for (path in listOf("ring/ring.rfc4", "ring/imu.csv", "ring/ppg.csv",
                        "polar/ecg.csv", "polar/acc.csv", "polar/polar_frames.csv")) {
                    assertArrayEquals(File(dir, path).readBytes(), zip.getInputStream(zip.getEntry(path)).use { it.readBytes() })
                }
                assertNull(zip.getEntry("joint_alignment.json"))
            }
            throw IOException("offline fixture")
        })
        CloudUploads.restore(context)
        assertFalse(CloudUploads.perform(context, id, token, { false }) { file, remote, _, _ ->
            assertEquals(name, remote)
            assertArrayEquals(bytes, file.readBytes())
            remote
        })
        val uploaded = CloudUploads.status(context, id)
        assertEquals("uploaded", uploaded.getString("state"))
        assertEquals(name, uploaded.getString("remoteName"))
        assertTrue(uploaded.getBoolean("pairingFailed"))
    }

    @Test fun olderSessionRequiresManualRetryAndCancellationSurvivesRestore() {
        val id = "old-unpaired"
        create(id, allowRaw = false)
        CloudUploads.onSessionFinalized(context, id)
        prepare(id)
        CloudUploads.restore(context)
        assertEquals("alignment_failed", CloudUploads.status(context, id).getString("state"))
        CloudUploads.enqueue(context, id, retryUnpaired = true)
        prepare(id)
        assertTrue(CloudUploads.status(context, id).getBoolean("pairingFailed"))
        CloudUploads.cancel(context, id)
        CloudUploads.restore(context)
        val cancelled = CloudUploads.status(context, id)
        assertEquals("none", cancelled.getString("state"))
        assertTrue(cancelled.getBoolean("pairingFailed"))
        CloudUploads.enqueue(context, id, retryUnpaired = true)
        val resumed = CloudUploads.status(context, id)
        assertEquals("queued", resumed.getString("state"))
        assertTrue(resumed.getBoolean("pairingFailed"))
    }

    @Test fun missingRawInputDoesNotBecomePairingFailure() {
        val id = "missing-signal"
        val dir = create(id, allowRaw = true)
        assertTrue(File(dir, "polar/polar_frames.csv").delete())
        CloudUploads.onSessionFinalized(context, id)
        prepare(id)
        val info = CloudUploads.status(context, id)
        assertEquals("alignment_failed", info.getString("state"))
        assertFalse(info.optBoolean("pairingFailed"))
    }

    @Test fun manualStopAfterDropQueuesAvailableDataWithReason() {
        val id = "drop-before-closing"
        val dir = create(id, allowRaw = true)
        val reason = "H10 断联，手动结束时未完成结束抖动"
        val s = SessionArchive.read(dir).put("phase", "partial").put("shakeCloseDoneNs", 0)
            .put("uploadInterruptedUnpaired", true).put("imu", 41).put("shakeIncompleteReason", reason)
        File(dir, "session.json").writeText(s.toString())
        CloudUploads.onSessionFinalized(context, id)
        CloudUploads.restore(context)
        assertEquals("queued", CloudUploads.status(context, id).getString("state"))
        val token = jobs.single { it.extras.getString("id") == id }.extras.getString("request")!!
        assertFalse(CloudUploads.perform(context, id, token, { false }) { file, name, _, _ ->
            assertTrue(name.contains("_unpaired_raw_"))
            ZipFile(file).use { zip ->
                assertEquals(reason, JSONObject(zip.getInputStream(zip.getEntry("pairing_status.json"))
                    .bufferedReader().use { it.readText() }).getString("reason"))
                assertNotNull(zip.getEntry("ring/imu.csv"))
                assertNull(zip.getEntry("joint_alignment.json"))
            }
            name
        })
    }

    @Test fun emptyOrLegacyIncompleteSessionDoesNotAutoUpload() {
        for ((id, current) in listOf("empty-drop" to true, "old-manual" to false)) {
            val dir = create(id, allowRaw = true)
            val s = SessionArchive.read(dir).put("phase", "partial").put("shakeCloseDoneNs", 0)
                .put("uploadInterruptedUnpaired", current).put("imu", if (current) 0 else 80)
            File(dir, "session.json").writeText(s.toString())
            CloudUploads.onSessionFinalized(context, id)
            assertEquals("none", CloudUploads.status(context, id).getString("state"))
        }
    }

    @Test fun durableRebootMarkerPreventsCrossEpochCalibration() {
        val id = "ring-restarted"
        val dir = create(id, allowRaw = true)
        val s = SessionArchive.read(dir).put("ringTransport", SessionArchive.LIVE_IMU_PPG)
        File(dir, "session.json").writeText(s.toString())
        File(dir, "ring/clock_discontinuity.txt").writeText("previous=12000 current=30")
        CloudUploads.onSessionFinalized(context, id)
        prepare(id)
        assertTrue(CloudUploads.status(context, id).getString("pairingReason").contains("设备计时不连续"))
        assertFalse(SessionArchive.alignedFile(dir).exists())
    }
}
