package com.ringfitness.capture.demo

import android.app.job.JobInfo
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
class CloudUploadsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val scheduler get() = context.getSystemService(JobScheduler::class.java)!!

    private fun session(id: String, mode: String = "ring"): File {
        val dir = SessionArchive.directory(context, id)
        check(dir.mkdirs())
        File(dir, "session.json").writeText(JSONObject().put("session", id).put("mode", mode).put("phase", "complete").toString())
        File(dir, "ring").mkdir()
        File(dir, "ring/imu.csv").writeText("1,2,3\n")
        return dir
    }
    private fun job(id: String) = scheduler.allPendingJobs.single { it.extras.getString("id") == id }
    private fun request(id: String) = job(id).extras.getString("request")!!
    private fun state(id: String) = CloudUploads.status(context, id).getString("state")

    @Test fun automaticPreparationIsOfflineAndCannotSendWhenAlignmentFails() {
        val dir = session("shake", "both")
        val data = SessionArchive.read(dir).put("shakeProtocol", 1)
            .put("shakeOpenDoneNs", 10_000_000_000L).put("shakeCloseDoneNs", 40_000_000_000L)
        File(dir, "session.json").writeText(data.toString())
        session("old-both", "both")
        session("single", "h10")
        CloudUploads.restore(context)
        CloudUploads.onSessionFinalized(context, dir.name)
        assertEquals("session=${SessionArchive.read(dir)}, upload=${CloudUploads.status(context, dir.name)}", 1, scheduler.allPendingJobs.size)
        val prep = job(dir.name)
        assertTrue(prep.extras.getBoolean("prepare"))
        assertEquals(JobInfo.NETWORK_TYPE_NONE, prep.networkType)
        val token = request(dir.name)
        assertFalse(CloudUploads.perform(context, dir.name, token, { false }) { _, _, _, _ -> error("raw sent") })
        assertFalse(CloudUploads.prepare(context, dir.name, token) { false })
        assertEquals("alignment_failed", state(dir.name))
        assertFalse(SessionArchive.alignedFile(dir).exists())
        assertTrue(File(dir, "ring/imu.csv").isFile)
        assertEquals("none", state("old-both"))
        assertEquals("none", state("single"))
        CloudUploads.restore(context)
        assertEquals("alignment_failed", state(dir.name))
    }

    @Test fun completedShakesPrepareLocallyThenSendOnlyTheSameCroppedFile() = checkCalibratedUpload(false)

    @Test fun deviceClockSessionUploadsTheArchiveWithNativeSensorTime() = checkCalibratedUpload(true)

    private fun checkCalibratedUpload(deviceClock: Boolean) {
        val dir = SessionArchive.directory(context, if (deviceClock) "device-shakes" else "paired-shakes")
        dir.mkdirs()
        if (deviceClock) ShakeSessionFixture.writeDirect(dir) else ShakeSessionFixture.write(dir)
        CloudUploads.onSessionFinalized(context, dir.name)
        val token = request(dir.name)
        assertTrue(job(dir.name).extras.getBoolean("prepare"))
        assertFalse(CloudUploads.prepare(context, dir.name, token) { false })
        val ready = SessionArchive.alignedFile(dir)
        assertTrue(CloudUploads.status(context, dir.name).toString(), ready.isFile)
        val upload = scheduler.allPendingJobs.single { !it.extras.getBoolean("prepare") }
        assertEquals(JobInfo.NETWORK_TYPE_ANY, upload.networkType)
        assertEquals("queued", state(dir.name))
        assertFalse(CloudUploads.perform(context, dir.name, token, { false }) { file, _, _, _ ->
            assertEquals(ready.canonicalPath, file.canonicalPath)
            ZipFile(file).use { z ->
                val report = z.getInputStream(z.getEntry("joint_alignment.json")).bufferedReader().use { JSONObject(it.readText()) }
                assertEquals(if (deviceClock) SessionArchive.DEVICE_FORMAT else "joint-shake-v1", report.getString("format"))
                assertNull(z.getEntry("ring/ring.rfc4"))
                assertNull(z.getEntry("polar/polar_frames.csv"))
                for (name in listOf("ring/imu.csv", "ring/ppg.csv", "polar/ecg.csv", "polar/acc.csv")) {
                    val rows = z.getInputStream(z.getEntry(name)).bufferedReader().use { it.readLines() }
                    assertTrue(rows.size > 1 && rows.size < File(dir, name).readLines().size)
                    assertEquals(deviceClock, "h10_time_ns" in rows.first().split(','))
                }
            }
            "confirmed.zip"
        })
        assertEquals("uploaded", state(dir.name))
        assertTrue(ready.isFile)
        CloudUploads.restore(context)
        assertEquals("uploaded", state(dir.name))
    }

    private fun legacyJob(id: String, mode: String, stage: String = "queued"): String {
        session(id, mode)
        CloudUploads.enqueue(context, id)
        val token = request(id)
        val prefs = context.getSharedPreferences("session-cloud-uploads-v1", Context.MODE_PRIVATE)
        val key = "record:$id"
        val old = JSONObject(prefs.getString(key, null)!!).put("state", stage)
        old.remove("archiveFormat")
        if (stage == "uploaded") old.put("remoteName", "R1_H10_${id}_old.zip")
        assertTrue(prefs.edit().putString(key, old.toString()).commit())
        return token
    }

    @Test fun oldJointJobIsStoppedBeforeOpeningAppAndNeverReusesRawSnapshot() {
        val id = "old-queue"
        val old = legacyJob(id, "both")
        val cache = File(context.filesDir, "cloud-uploads/$id/session.zip")
        cache.parentFile!!.mkdirs()
        cache.writeText("cached untrimmed recording")
        assertFalse(CloudUploads.perform(context, id, old, { false }) { _, _, _, _ -> error("stale request sent") })
        assertFalse(cache.exists())
        assertEquals("none", state(id))
        assertTrue(scheduler.allPendingJobs.isEmpty())
        CloudUploads.restore(context)
        assertTrue(scheduler.allPendingJobs.isEmpty())
        // Simulate surviving legacy files. The mock joint recording deliberately has no PPG or ECG.
        cache.parentFile!!.mkdirs()
        cache.writeText("do not send this untrimmed recording")
        CloudUploads.enqueue(context, id)
        assertNotEquals(old, request(id))
        assertFalse(CloudUploads.perform(context, id, request(id), { false }) { _, _, _, _ ->
            error("a joint session with no overlap must never send legacy content")
        })
        assertEquals("failed", state(id))
        assertTrue(CloudUploads.status(context, id).getString("message").contains("原始 ZIP"))
        assertTrue(File(SessionArchive.directory(context, id), "ring/imu.csv").isFile)
    }

    @Test fun oldJointReceiptAllowsExplicitNewUploadAndSingleDeviceJobContinues() {
        legacyJob("old-complete", "both", "uploaded")
        val single = legacyJob("ring-only", "ring")
        CloudUploads.restore(context)
        assertEquals("none", state("old-complete"))
        assertTrue(CloudUploads.status(context, "old-complete").getString("message").contains("旧版原始包已上传"))
        assertEquals(listOf("ring-only"), scheduler.allPendingJobs.map { it.extras.getString("id") })
        assertTrue(CloudUploads.pending(context, "ring-only", single))
        CloudUploads.enqueue(context, "old-complete")
        assertEquals("queued", state("old-complete"))
        assertFalse(CloudUploads.perform(context, "ring-only", single, { false }) { file, name, _, _ ->
            ZipFile(file).use { assertNotNull(it.getEntry("ring/imu.csv")) }
            assertFalse(name.contains("_joint_"))
            name
        })
        assertEquals("uploaded", state("ring-only"))
    }

    @Test fun queuePersistsRestoresAndCancelsOnlyTheChosenJob() {
        session("alpha"); session("beta")
        CloudUploads.enqueue(context, "alpha")
        val a = job("alpha")
        assertTrue(a.isPersisted)
        assertEquals(JobInfo.NETWORK_TYPE_ANY, a.networkType)
        CloudUploads.enqueue(context, "alpha")
        assertEquals(1, scheduler.allPendingJobs.size)
        scheduler.cancel(a.id)
        CloudUploads.restore(context)
        assertEquals(a.extras.getString("request"), request("alpha"))
        CloudUploads.enqueue(context, "beta")
        assertNotEquals(a.id, job("beta").id)
        CloudUploads.cancel(context, "alpha")
        assertEquals("none", state("alpha"))
        assertNotNull(job("beta"))
        assertFalse(CloudUploads.perform(context, "alpha", a.extras.getString("request")!!, { false }) {
            _, _, _, _ -> error("cancelled request must never be sent")
        })
        assertTrue(CloudUploads.isBusy(context, "beta"))
        assertThrows(IllegalStateException::class.java) { CloudUploads.forget(context, "beta") }
    }

    @Test fun retryReusesIdenticalSnapshotAndOnlySuccessReleasesIt() {
        val dir = session("fixture")
        CloudUploads.enqueue(context, dir.name)
        val token = request(dir.name)
        var stableName = ""
        lateinit var bytes: ByteArray
        lateinit var snapshot: File
        assertTrue(CloudUploads.perform(context, dir.name, token, { false }) { file, name, _, progress ->
            snapshot = file
            stableName = name
            bytes = file.readBytes()
            assertTrue(name.startsWith("R1_H10_fixture_"))
            assertTrue(name.endsWith(".zip"))
            ZipFile(file).use { assertNotNull(it.getEntry("ring/imu.csv")) }
            progress(30)
            assertEquals(30, CloudUploads.status(context, dir.name).getInt("progress"))
            assertThrows(IllegalStateException::class.java) { CloudUploads.cancel(context, dir.name) }
            throw IOException("simulated interrupted response")
        })
        assertEquals("retrying", state(dir.name))
        // Simulate local metadata being rewritten after the first POST.
        File(dir, "ring/imu.csv").writeText("different")
        assertFalse(CloudUploads.perform(context, dir.name, token, { false }) { file, name, _, _ ->
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(stableName, name)
            name
        })
        assertEquals("uploaded", state(dir.name))
        assertFalse(snapshot.exists())
        assertTrue(File(dir, "ring/imu.csv").exists())
        CloudUploads.enqueue(context, dir.name)
        assertEquals("uploaded", state(dir.name))
        CloudUploads.invalidate(context, dir.name)
        CloudUploads.enqueue(context, dir.name)
        assertFalse(CloudUploads.perform(context, dir.name, request(dir.name), { false }) { _, name, _, _ ->
            assertNotEquals(stableName, name)
            name
        })
    }

    @Test fun permanentFailureAndRetryLimitDoNotLoseOriginalSession() {
        val dir = session("retry")
        CloudUploads.enqueue(context, dir.name)
        val old = request(dir.name)
        assertFalse(CloudUploads.perform(context, dir.name, old, { false }) { _, _, _, _ ->
            throw CloudUploadException("测试上传链接失效", false)
        })
        assertEquals("failed", state(dir.name))
        CloudUploads.enqueue(context, dir.name)
        val token = request(dir.name)
        assertNotEquals(old, token)
        repeat(5) { index ->
            assertEquals(index < 4, CloudUploads.perform(context, dir.name, token, { false }) { _, _, _, _ ->
                throw IOException("test network offline")
            })
        }
        assertEquals("failed", state(dir.name))
        assertTrue(File(dir, "session.json").exists())
        CloudUploads.forget(context, dir.name)
        assertEquals("none", state(dir.name))
    }
}
