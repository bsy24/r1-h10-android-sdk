package com.ringfitness.capture.demo

import android.content.Intent
import android.os.SystemClock
import android.util.AtomicFile
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSystemClock
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

// Android replaces the previous checkpoint on rename. File.renameTo on a Windows
// host instead leaves the old file untouched. Only emulate that OS operation.
@Implements(AtomicFile::class)
class AndroidCheckpointRename {
    companion object {
        @JvmStatic @Implementation
        fun rename(source: File, target: File) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], shadows = [AndroidCheckpointRename::class])
class CaptureServiceDisconnectTest {
    private class Recording : Closeable {
        private val controller = Robolectric.buildService(CaptureService::class.java).create()
        val service = controller.get()
        // Drive the real service's recorder callbacks without opening a physical BLE connection.
        private val type = CaptureService::class.java
        private val runType = type.declaredClasses.single { it.simpleName == "Run" }
        private fun executor(name: String) = type.getDeclaredField(name).apply { isAccessible = true }.get(service) as ExecutorService
        private val control = executor("control")
        val ble = executor("bluetooth")
        val id = SessionArchive.newId(System.currentTimeMillis())
        val dir = SessionArchive.directory(service, id).apply { mkdirs() }
        val data = SessionArchive.blank().put("session", id).put("phase", "starting").put("mode", "both")
            .put("ring", "02:00:00:00:00:01").put("ringTransport", SessionArchive.LIVE_IMU_PPG).put("shakeProtocol", 1)
        private val run = runType.getDeclaredConstructor(File::class.java, JSONObject::class.java).apply { isAccessible = true }.newInstance(dir, data)
        fun onControl(block: () -> Unit) { control.submit(block).get(5, TimeUnit.SECONDS) }
        private val ringCallback = type.getDeclaredMethod("onLiveImu", runType, RingLiveImuSnapshot::class.java).apply { isAccessible = true }
        private val polarCallback = type.getDeclaredMethod("onPolar", runType, PolarSnapshot::class.java).apply { isAccessible = true }
        fun ring(s: RingLiveImuSnapshot) = onControl { ringCallback.invoke(service, run, s) }
        fun h10(s: PolarSnapshot) = onControl { polarCallback.invoke(service, run, s) }
        fun tick() = onControl { type.getDeclaredMethod("tick").apply { isAccessible = true }.invoke(service) }
        val r = RingLiveImuSnapshot(true, true, 200, 0, null, ppgSamples = 25)
        val p = PolarSnapshot(true, 130, 74, 812.0, emptyList(), accSamples = 200)
        val now get() = SystemClock.elapsedRealtimeNanos().coerceAtLeast(1L)
        val attempt get() = data.getInt("shakeAttempt")
        private var command = 0
        fun send(action: String, step: String = data.getString("shakeStage"), number: Int = attempt) {
            val intent = Intent(action).putExtra("session", id).putExtra("uiElapsedNs", now)
                .putExtra("step", step).putExtra("attempt", number)
            service.onStartCommand(intent, 0, ++command)
            onControl {}
        }
        fun open() {
            onControl { type.getDeclaredField("current").apply { isAccessible = true }.set(service, run) }
            ring(r)
            h10(p)
            assertEquals("opening", data.getString("shakeStage"))
            send("capture.shakeShown")
            ShadowSystemClock.advanceBy(Duration.ofNanos(JointShakeGuide.MIN_ACTION_NS))
            send("capture.shakeDone")
            assertEquals("active", data.getString("shakeStage"))
            assertEquals("recording", data.getString("phase"))
            ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        }
        override fun close() {
            controller.destroy()
            control.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private fun withRecording(block: Recording.() -> Unit) = Recording().use {
        it.open()
        it.block()
    }

    @Test fun oneAndThenBothLinksDropButOnlyTheOperatorStopsTheServiceSession() = withRecording {
        val lost = r.copy(connected = false, verified = false, issue = "link down")
        ring(lost)
        ring(lost)
        h10(p.copy(ecgSamples = 390, accSamples = 600))
        assertEquals(390, data.getInt("ecgSamples"))
        assertTrue(data.getBoolean("polarConnected"))
        assertEquals(1, data.getInt("ringDisconnectCount"))
        h10(p.copy(connected = false, issue = "link down", ecgSamples = 390, accSamples = 600))
        assertTrue(data.getBoolean("polarDisconnected"))
        assertTrue(data.getBoolean("ringDisconnected"))
        assertEquals("recording", data.getString("phase"))
        ring(r.copy(samples = 400, ppgSamples = 50))
        assertFalse(data.getBoolean("ringDisconnected"))
        assertTrue(data.getBoolean("polarDisconnected"))
        assertEquals(400, data.getInt("imu"))
        ring(lost.copy(samples = 400, ppgSamples = 50))
        assertEquals(2, data.getInt("ringDisconnectCount"))
        send("capture.stop")
        ble.submit {}.get(5, TimeUnit.SECONDS)
        onControl {}
        val saved = CaptureService.state(service)
        assertEquals(id, saved.getString("session"))
        assertEquals("partial", saved.getString("phase"))
        assertTrue(saved.getBoolean("uploadInterruptedUnpaired"))
        assertEquals(390, saved.getInt("ecgSamples"))
        assertEquals(400, saved.getInt("imu"))
    }

    @Test fun simultaneousLossRequiresBothStreamsBackAndSavesOneWindowPerRecovery() = withRecording {
        val opening = data.getLong("shakeOpenPromptNs")
        val started = data.getLong("shakeOpenDoneNs")
        val openingAttempt = attempt
        val restoredRing = r.copy(samples = 400, ppgSamples = 50)
        val restoredPolar = p.copy(ecgSamples = 260, accSamples = 400)
        ring(r.copy(connected = false, verified = false, issue = "link down"))
        h10(p.copy(connected = false, issue = "link down"))
        ring(restoredRing)
        ring(restoredRing)
        assertEquals("active", data.getString("shakeStage"))
        // The pre-loss counts are still within the normal freshness timeout.
        h10(p)
        h10(p.copy(ecgSamples = 260))
        assertEquals("active", data.getString("shakeStage"))
        assertEquals(openingAttempt, attempt)
        h10(restoredPolar)
        assertEquals("reconnect", data.getString("shakeStage"))
        assertEquals(openingAttempt + 1, attempt)
        val firstPrompt = now
        send("capture.shakeShown")
        ring(restoredRing)
        h10(restoredPolar)
        assertEquals(openingAttempt + 1, attempt)
        ShadowSystemClock.advanceBy(Duration.ofNanos(JointShakeGuide.MIN_ACTION_NS))
        val firstDone = now
        send("capture.shakeDone")
        assertEquals("active", data.getString("shakeStage"))
        assertEquals(data.toString(), 1, data.optJSONArray("shakeReconnectWindows")?.length())
        assertFalse(data.optString("storageIssue"), data.has("storageIssue"))
        val firstSaved = SessionArchive.read(dir)
        assertEquals(firstSaved.toString(), 1, firstSaved.optJSONArray("shakeReconnectWindows")?.length())
        h10(restoredPolar)
        ring(restoredRing)
        assertEquals("active", data.getString("shakeStage"))

        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        h10(restoredPolar.copy(connected = false, issue = "link down"))
        ring(r.copy(samples = 600, ppgSamples = 75))
        h10(p.copy(ecgSamples = 390, accSamples = 600))
        assertEquals("reconnect", data.getString("shakeStage"))
        assertEquals(openingAttempt + 2, attempt)
        val secondPrompt = now
        send("capture.shakeShown")
        ShadowSystemClock.advanceBy(Duration.ofNanos(JointShakeGuide.MIN_ACTION_NS))
        tick()
        assertEquals((now - started) / 1_000_000_000L, data.getLong("elapsedSec"))
        val secondDone = now
        send("capture.shakeDone")
        tick()
        assertEquals("recording", data.getString("phase"))
        assertEquals("active", data.getString("shakeStage"))
        assertEquals((now - started) / 1_000_000_000L, data.getLong("elapsedSec"))
        val saved = SessionArchive.read(dir)
        assertEquals(opening, saved.getLong("shakeOpenPromptNs"))
        assertEquals(started, saved.getLong("shakeOpenDoneNs"))
        assertEquals(0L, saved.getLong("shakeCloseRequestedNs"))
        val windows = saved.getJSONArray("shakeReconnectWindows")
        assertEquals(2, windows.length())
        assertEquals(firstPrompt, windows.getJSONObject(0).getLong("promptNs"))
        assertEquals(firstDone, windows.getJSONObject(0).getLong("doneNs"))
        assertEquals(secondPrompt, windows.getJSONObject(1).getLong("promptNs"))
        assertEquals(secondDone, windows.getJSONObject(1).getLong("doneNs"))
    }

    @Test fun interruptedRingReminderRejectsStaleConfirmationAndSkipKeepsRecording() = withRecording {
        val started = data.getLong("shakeOpenDoneNs")
        ring(r.copy(connected = false, verified = false, issue = "link down"))
        h10(p.copy(ecgSamples = 260, accSamples = 400))
        ring(r)
        ring(r.copy(samples = 400))
        assertEquals("active", data.getString("shakeStage"))
        val back = r.copy(samples = 400, ppgSamples = 50)
        ring(back)
        assertEquals("reconnect", data.getString("shakeStage"))
        val interrupted = attempt
        send("capture.shakeShown")
        ring(back.copy(connected = false, verified = false, issue = "link down"))
        assertEquals("active", data.getString("shakeStage"))
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        ring(r.copy(samples = 600, ppgSamples = 75))
        assertEquals("reconnect", data.getString("shakeStage"))
        assertTrue(attempt > interrupted)
        send("capture.shakeShown")
        ShadowSystemClock.advanceBy(Duration.ofNanos(JointShakeGuide.MIN_ACTION_NS))
        send("capture.shakeDone", step = "reconnect", number = interrupted)
        send("capture.shakeSkip", step = "reconnect", number = interrupted)
        assertEquals("reconnect", data.getString("shakeStage"))
        send("capture.shakeSkip")
        assertEquals("active", data.getString("shakeStage"))
        assertEquals("recording", data.getString("phase"))
        assertEquals(started, data.getLong("shakeOpenDoneNs"))
        assertEquals(0, SessionArchive.read(dir).optJSONArray("shakeReconnectWindows")?.length() ?: 0)
        send("capture.stop")
        assertEquals("closing", data.getString("shakeStage"))
    }

    @Test fun onlyNewLossesAlertAndIndependentRecoveriesRearmThem() {
        val data = JSONObject()
        assertNull(recordCaptureLink(data, "ring", false, 1))
        assertNull(recordCaptureLink(data, "ring", true, 2))
        assertEquals(CaptureLinkChange.LOST, recordCaptureLink(data, "ring", false, 3))
        assertNull(recordCaptureLink(data, "ring", false, 4))
        assertNull(recordCaptureLink(data, "polar", true, 5))
        assertEquals(CaptureLinkChange.LOST, recordCaptureLink(data, "polar", false, 6))
        assertEquals(CaptureLinkChange.RESTORED, recordCaptureLink(data, "ring", true, 7))
        assertEquals(7L, data.getLong("ringLastRestoredElapsedNs"))
        assertTrue(data.getBoolean("polarDisconnected"))
        assertEquals(CaptureLinkChange.LOST, recordCaptureLink(data, "ring", false, 8))
        assertEquals(2, data.getInt("ringDisconnectCount"))
        assertEquals(1, data.getInt("polarDisconnectCount"))
    }

    @Test fun onlyUncalibratedDualSessionsWithSamplesAndAnOutageGetRawFallback() {
        val data = JSONObject().put("shakeProtocol", 1).put("manualStopDuringOutage", true)
        assertFalse(shouldArchiveInterruptedUnpaired(data))
        data.put("polarSawHr", true)
        assertTrue(shouldArchiveInterruptedUnpaired(data))
        data.remove("polarSawHr")
        data.put("accSamples", 20)
        assertTrue(shouldArchiveInterruptedUnpaired(data)) // First link dropped before the opening gesture.
        data.put("shakeOpenDoneNs", 1000)
        assertTrue(shouldArchiveInterruptedUnpaired(data))
        data.put("shakeCloseDoneNs", 2000)
        assertFalse(shouldArchiveInterruptedUnpaired(data))
        data.remove("shakeCloseDoneNs")
        data.put("manualStopDuringOutage", false)
        assertFalse(shouldArchiveInterruptedUnpaired(data))
        data.put("manualStopDuringOutage", true).remove("shakeProtocol")
        assertFalse(shouldArchiveInterruptedUnpaired(data))
    }

    @Test fun offlineFullAndNormalDurationKeepOwnerAndDoNotReportBleLoss() {
        fun session() = JSONObject().put("ringSessionId", 17L).put("ringConnected", true)
        val active = RingStatus(true, 17, 0, 500, 250)
        assertNull(recordOfflineRingEnd(session(), active, early = true))
        val full = session()
        val reason = recordOfflineRingEnd(full, active.copy(active = false, error = -28), early = true)
        assertTrue(reason!!.contains("存储已满"))
        assertTrue(full.getBoolean("ringStorageFull"))
        assertFalse(full.getBoolean("ringRecording"))
        assertFalse(full.optBoolean("ringDisconnected"))
        assertTrue(full.getBoolean("ringConnected"))
        assertEquals(17L, full.getLong("ringSessionId"))
        val timed = session()
        assertTrue(recordOfflineRingEnd(timed, active.copy(active = false), early = false)!!.contains("录制时限"))
        assertFalse(timed.getBoolean("ringStorageFull"))
        assertFalse(timed.getBoolean("ringEndedEarly"))
        assertEquals(17L, timed.getLong("ringSessionId"))
        val foreign = session()
        recordOfflineRingEnd(foreign, active.copy(sessionId = 18, error = -28), early = true)
        assertFalse(foreign.optBoolean("ringStorageFull"))
        assertEquals(17L, foreign.getLong("ringSessionId"))
    }
}
