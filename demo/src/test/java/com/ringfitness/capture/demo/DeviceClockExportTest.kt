package com.ringfitness.capture.demo

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.roundToLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DeviceClockExportTest {
    @get:Rule val temp = TemporaryFolder()

    private val startUptime = 0xffff_ffffL - 20_000L
    private val sensorStart = 630_000_000_000L
    private val ringFiles = listOf("ring/imu.csv", "ring/ppg.csv", "ring/events.csv")
    private val waves = listOf("ring/imu.csv", "ring/ppg.csv", "polar/ecg.csv", "polar/acc.csv")

    private fun fixture(dir: File): JSONObject {
        val s = ShakeSessionFixture.writeDirect(dir, startUptime = startUptime)
        File(dir, "polar/polar_events.csv").writeText(
            "elapsed_ns,utc_ms,event,detail\n${ShakeSessionFixture.PHONE + 12_000_000_000L},123,test,ok\n")
        return s
    }

    private fun rewriteColumn(file: File, column: String, change: (Long) -> Long) {
        val lines = file.readLines()
        val i = lines.first().split(',').indexOf(column)
        file.bufferedWriter().use { writer ->
            writer.appendLine(lines.first())
            for (line in lines.drop(1)) {
                val row = line.split(',').toMutableList()
                row[i] = change(row[i].toLong()).toString()
                writer.appendLine(row.joinToString(","))
            }
        }
    }

    private fun export(dir: File, s: JSONObject, replay: Boolean = false): Map<String, String> {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use {
            if (replay) JointCrop.write(dir, s, it, useDeviceClock = true) else JointCrop.write(dir, s, it)
        }
        val files = mutableMapOf<String, String>()
        ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            while (true) files[(zip.nextEntry ?: break).name] = zip.readBytes().toString(Charsets.UTF_8)
        }
        return files
    }

    private fun rows(files: Map<String, String>, name: String): List<Map<String, String>> {
        val lines = files.getValue(name).trim().lines()
        val header = lines.first().split(',')
        return lines.drop(1).map { (header zip it.split(',')).toMap() }
    }

    @Test fun wrapsUptimeAndProducesOneNativeAxisIndependentOfWallTimestamps() {
        val dir = temp.newFolder()
        val s = fixture(dir)
        val files = export(dir, s)
        val report = JSONObject(files.getValue("joint_alignment.json"))
        assertEquals("joint-h10-device-v1", report.getString("format"))
        assertEquals("h10_time_ns", report.getString("primary_time_column"))
        val fit = report.getJSONObject("shake_alignment")
        val anchor = fit.getJSONObject("opening")
        assertFalse(anchor.has("ring_nominal_phone_ns"))
        val ringAnchor = anchor.getLong("ring_uptime_ns")
        val h10Anchor = anchor.getLong("h10_sensor_ns")
        val slope = fit.getDouble("ring_to_h10_slope")
        for (file in ringFiles) {
            for (row in rows(files, file)) {
                val ringMs = startUptime + ((row.getValue("ring_uptime_ms").toLong() - startUptime) and 0xffff_ffffL)
                val h10 = h10Anchor + ((ringMs * 1_000_000L - ringAnchor) * slope).roundToLong()
                assertEquals(h10, row.getValue("h10_time_ns").toLong())
                val expected = sensorStart + ShakeSessionFixture.truePhoneNs(ringMs - startUptime) - ShakeSessionFixture.PHONE
                assertEquals(expected.toDouble(), h10.toDouble(), 6_000_000.0)
            }
        }
        for (file in listOf("polar/ecg.csv", "polar/acc.csv")) {
            val samples = rows(files, file)
            assertTrue(samples.isNotEmpty())
            assertTrue(samples.all { it.getValue("sensor_est_ns") == it.getValue("h10_time_ns") })
        }
        for (file in listOf("polar/hr.csv", "polar/rr.csv", "polar/polar_events.csv")) {
            val row = rows(files, file).single()
            val key = if (file.endsWith("events.csv")) "h10_event_est_ns" else "h10_rx_est_ns"
            assertEquals(sensorStart + 12_000_000_000L, row.getValue(key).toLong())
            assertFalse(row.containsKey("h10_time_ns"))
        }
        assertEquals(sensorStart + 12_000_000_000L, JSONObject(files.getValue("markers.jsonl")).getLong("h10_event_est_ns"))
        val windows = report.getJSONArray("intervals")
        assertEquals(2, windows.length())
        assertEquals(sensorStart + 8_000_000_000L, windows.getJSONObject(0).getLong("start_h10_ns"))
        assertEquals(sensorStart + 60_000_000_000L - 1L, windows.getJSONObject(1).getLong("end_h10_ns"))

        s.remove("time")
        for (file in ringFiles.take(2)) rewriteColumn(File(dir, file), "timestamp_unix_ms") { -it }
        rewriteColumn(File(dir, "polar/polar_frames.csv"), "rx_utc_ms") { 0L }
        val changed = export(dir, s)
        assertEquals(fit.toString(), JSONObject(changed.getValue("joint_alignment.json")).getJSONObject("shake_alignment").toString())
        for (file in waves) {
            assertEquals(rows(files, file).map { it.getValue("h10_time_ns") },
                rows(changed, file).map { it.getValue("h10_time_ns") })
        }
    }

    @Test fun taggedRecordsRequireMonotonicStartBracketAndHistoricalReplayIsExplicit() {
        val dir = temp.newFolder()
        val s = fixture(dir)
        s.remove("ringStartReplyElapsedNs")
        assertThrows(IllegalArgumentException::class.java) { export(dir, s) }
        s.remove("ringStartRequestElapsedNs")
        assertThrows(IllegalArgumentException::class.java) { export(dir, s) }
        s.remove("alignmentClock")
        val replay = JSONObject(export(dir, s, replay = true).getValue("joint_alignment.json"))
        assertEquals("joint-h10-device-v1", replay.getString("format"))
        assertEquals("session_start_to_open_prompt", replay.getString("ring_start_hint_source"))
    }

    @Test fun liveFastGetAndRawPpgProduceFourAlignedStreamsAcrossUptimeWrapAndDataGaps() {
        val dir = temp.newFolder()
        val session = fixture(dir)
            .put("ringTransport", SessionArchive.LIVE_IMU_PPG)
            .put("ringStartUptimeMs", startUptime)
            .put("phoneStopElapsedNs", ShakeSessionFixture.PHONE + 70_000_000_000L)
        assertTrue(File(dir, "ring/ring.rfc4").delete())
        session.remove("time")
        val ppg = File(dir, "ring/ppg.csv")
        val lines = ppg.readLines()
        ppg.bufferedWriter().use { writer ->
            writer.appendLine(lines.first())
            for (line in lines.drop(1)) {
                val columns = line.split(',')
                val sinceStart = (columns[1].toLong() - startUptime) and 0xffff_ffffL
                if (sinceStart !in 36_000L..37_000L) writer.appendLine(line.substringBeforeLast(',') + ",")
            }
        }
        val files = export(dir, session)
        val report = JSONObject(files.getValue("joint_alignment.json"))
        assertEquals("live_fast_get", report.getJSONObject("device_clock").getString("ring_uptime_source"))
        assertEquals("fast_get_request_and_reply", report.getString("ring_start_hint_source"))
        assertFalse(report.getBoolean("ring_ppg_flags_available"))
        assertEquals(4, report.getJSONArray("required_streams").length())
        assertEquals(3, report.getJSONArray("intervals").length())
        val ppgRows = rows(files, "ring/ppg.csv")
        assertTrue(ppgRows.isNotEmpty() && ppgRows.all { it.getValue("flags").isEmpty() })
        for (row in ppgRows) {
            val sinceStart = (row.getValue("ring_uptime_ms").toLong() - startUptime) and 0xffff_ffffL
            val expected = sensorStart + ShakeSessionFixture.truePhoneNs(sinceStart) - ShakeSessionFixture.PHONE
            assertEquals(expected.toDouble(), row.getValue("h10_time_ns").toDouble(), 6_000_000.0)
        }
        for (wave in waves) {
            val samples = rows(files, wave)
            assertTrue(samples.isNotEmpty())
            for (sample in samples) {
                val t = sample.getValue("h10_time_ns").toLong() - sensorStart
                assertTrue(t in 8_000_000_000L until 60_000_000_000L)
                assertFalse(t in 31_500_000_000L until 32_500_000_000L)
                assertFalse(t in 36_200_000_000L until 37_000_000_000L)
            }
        }
        session.remove("ringStartUptimeMs")
        assertThrows(IllegalArgumentException::class.java) { export(dir, session) }
    }
}
