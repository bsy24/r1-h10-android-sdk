package com.ringfitness.capture.demo

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@LooperMode(LooperMode.Mode.PAUSED)
class CaptureDisconnectAlertsTest {
    private class RecordingOutput : CaptureDisconnectAlerts.Output {
        var vibrations = 0
        var releases = 0
        val clips = mutableListOf<Int>()
        lateinit var finish: () -> Unit
        override fun vibrate() { vibrations++ }
        override fun play(resource: Int, finished: () -> Unit) {
            clips += resource
            finish = finished
        }
        override fun release() { releases++ }
    }

    @Test fun eachOutageVibratesOnceAndSecondDeviceWaitsForItsOwnVoicePrompt() {
        val output = RecordingOutput()
        val alerts = CaptureDisconnectAlerts(output)
        alerts.lost("ring")
        alerts.lost("ring")
        alerts.lost("polar")
        alerts.lost("polar")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, output.vibrations)
        assertEquals(listOf(R.raw.ring_disconnected), output.clips)
        output.finish()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(R.raw.ring_disconnected, R.raw.polar_disconnected), output.clips)
        alerts.restored("ring")
        alerts.lost("polar")
        alerts.lost("ring")
        output.finish()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, output.vibrations)
        assertEquals(listOf(R.raw.ring_disconnected, R.raw.polar_disconnected, R.raw.ring_disconnected), output.clips)
    }

    @Test fun endingSessionDropsQueuedAndLateAlerts() {
        val output = RecordingOutput()
        val alerts = CaptureDisconnectAlerts(output)
        alerts.lost("polar")
        alerts.lost("ring")
        shadowOf(Looper.getMainLooper()).idle()
        alerts.close()
        output.finish()
        alerts.restored("ring")
        alerts.lost("ring")
        alerts.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, output.releases)
        assertEquals(2, output.vibrations)
        assertEquals(listOf(R.raw.polar_disconnected), output.clips)
    }

    @Test fun reminderVibratesOnlyAfterBothDevicesRecoverAndBeforeStop() {
        val output = RecordingOutput()
        val alerts = CaptureDisconnectAlerts(output)
        alerts.lost("ring")
        alerts.lost("polar")
        alerts.restored("ring")
        alerts.remindShake()
        alerts.restored("polar")
        alerts.remindShake()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, output.vibrations)
        alerts.close()
        alerts.remindShake()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, output.vibrations)
    }

    @Test fun bundledPromptsArePcmAudioAndAppDeclaresVibrate() {
        val app: Context = RuntimeEnvironment.getApplication()
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue(Manifest.permission.VIBRATE in info.requestedPermissions.orEmpty())
        for (res in listOf(R.raw.ring_disconnected, R.raw.polar_disconnected)) {
            val wav = app.resources.openRawResource(res).use { it.readBytes() }
            assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
            assertTrue(wav.size > 44100)
        }
    }
}
