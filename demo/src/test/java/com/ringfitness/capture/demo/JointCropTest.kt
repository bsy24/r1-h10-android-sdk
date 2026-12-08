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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class JointCropTest {
    @get:Rule val temp = TemporaryFolder()
    private val utc = 1_800_000_000_000L
    private val elapsed = 10_000_000_000L
    private fun phone(ms: Int) = elapsed + ms * 1_000_000L

    private fun fixture(): File {
        val dir = temp.newFolder()
        fun file(path: String, text: String) {
            File(dir, path).apply { parentFile!!.mkdirs(); writeText(text + "\n") }
        }
        file("session.json", JSONObject().put("session", "test").put("time", utc)
            .put("phoneStartElapsedNs", elapsed).put("mode", "both").put("imu", 17).toString())
        fun ring(path: String, times: List<Int>, extra: String, value: String) {
            file(path, "timestamp_unix_ms,ring_uptime_ms,sample_index,$extra\n" +
                times.mapIndexed { i, ms -> "${utc + ms},${1000 + ms},$i,$value" }.joinToString("\n"))
        }
        ring("ring/imu.csv", (0..320 step 20).toList(), "ax_raw", "32")
        ring("ring/ppg.csv", listOf(40, 80, 120, 200, 240, 280, 320), "green_raw,flags", "113,0")
        file("ring/ring.rfc4", "raw")
        file("ring/events.csv", "ring_uptime_ms,type,value\n1010,2,40\n1080,2,40")
        val times = (16..304 step 8).toList()
        file("polar/ecg.csv", "sample_index,frame_index,segment,sensor_est_ns,ecg_uv\n" +
            times.mapIndexed { i, ms -> "$i,4,0,${1_000_000_000L + ms * 1_000_000L},89" }.joinToString("\n"))
        file("polar/polar_frames.csv",
            "frame_index,connection,rx_elapsed_ns,rx_utc_ms,channel\n4,1,${phone(304)},${utc + 304},PMD_DATA")
        val notifications = listOf(20, 90, 150, 200, 240, 305)
        for (channel in listOf("hr", "rr")) {
            val end = if (channel == "hr") "hr_bpm" else "rr_ms"
            file("polar/$channel.csv", "frame_index,rx_elapsed_ns,rx_utc_ms,$end\n" +
                notifications.mapIndexed { i, ms -> "$i,${phone(ms)},${utc + ms},83" }.joinToString("\n"))
        }
        file("polar/polar_events.csv", "elapsed_ns,utc_ms,event,detail\n${phone(90)},${utc + 90},test,\"a,b\"")
        file("markers.jsonl", listOf(0 to "运动", 110 to "休息", 160 to "运动", 240 to "休息")
            .joinToString("\n") { (ms, label) -> JSONObject().put("phoneElapsedNs", phone(ms)).put("label", label).toString() })
        return dir
    }

    private fun archive(dir: File): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { JointCrop.write(dir, JSONObject(File(dir, "session.json").readText()), it) }
        return out.toByteArray()
    }

    @Test fun shakeCalibrationCorrectsBothRingSignalsAndEventsAndDropsCalibrationAndGaps() {
        val dir = temp.newFolder()
        val source = ShakeSessionFixture.write(dir)
        val openingDone = source.getLong("shakeOpenDoneNs")
        val requestedStop = source.getLong("shakeCloseRequestedNs")
        val reconnect = JSONObject().put("promptNs", openingDone + 4_000_000_000L)
            .put("doneNs", openingDone + 9_000_000_000L)
        source.put("shakeReconnectWindows", org.json.JSONArray().put(reconnect))
        File(dir, "session.json").writeText(source.toString())
        val files = mutableMapOf<String,String>()
        ZipInputStream(archive(dir).inputStream()).use { zip ->
            while (true) files[(zip.nextEntry ?: break).name] = String(zip.readBytes(), Charsets.UTF_8)
        }
        val report = JSONObject(files.getValue("joint_alignment.json"))
        assertEquals("joint-shake-v1", report.getString("format"))
        assertEquals("joint-shake-v1", JSONObject(files.getValue("session.json")).getString("format"))
        assertEquals(1, report.getInt("shake_protocol"))
        assertEquals(reconnect.toString(), report.getJSONArray("shake_reconnect_windows").getJSONObject(0).toString())
        assertEquals("shake-two-anchor-v1", report.getJSONObject("shake_alignment").getString("method"))
        assertEquals(2, report.getJSONArray("intervals").length())
        val sourceFiles = listOf("ring/imu.csv", "ring/ppg.csv", "ring/events.csv")
        for (name in sourceFiles) {
            val rows = files.getValue(name).trim().lines()
            assertTrue(rows.size > 1)
            val header = rows.first().split(',')
            for (line in rows.drop(1)) {
                val row = line.split(',')
                val ringMs = row[header.indexOf("ring_uptime_ms")].toLong() - 200
                val measured = row[header.indexOf("phone_elapsed_ns")].toLong()
                assertEquals(ShakeSessionFixture.truePhoneNs(ringMs).toDouble(), measured.toDouble(), 6_000_000.0)
            }
        }
        for ((_,text) in files.filterKeys { it.endsWith(".csv") }) {
            val lines = text.trim().lines()
            val col = lines.first().split(',').indexOf("phone_elapsed_ns")
            for (row in lines.drop(1)) {
                val ns = row.split(',')[col].toLong()
                assertTrue(ns in openingDone until requestedStop)
                assertFalse(ns in ShakeSessionFixture.PHONE + 31_500_000_000L until ShakeSessionFixture.PHONE + 32_500_000_000L)
            }
        }
        assertNotNull(files["polar/acc.csv"])
        assertFalse("ring/ring.rfc4" in files)
        assertFalse("polar/polar_frames.csv" in files)
    }

    @Test fun incompleteShakeCannotFallBackToLegacyAlignment() {
        val dir = fixture()
        val metadata = File(dir, "session.json")
        metadata.writeText(JSONObject(metadata.readText()).put("shakeProtocol", 1).toString())
        val e = assertThrows(IllegalArgumentException::class.java) { archive(dir) }
        assertTrue(e.message.orEmpty().contains("抖动"))
    }

    @Test fun acceptsClockContinuousReconnectButRejectsAnUnverifiableStep() {
        val dir = temp.newFolder()
        ShakeSessionFixture.write(dir)
        val frames = File(dir, "polar/polar_frames.csv")
        val original = frames.readLines()
        fun reconnect(hostStep: Long) {
            frames.bufferedWriter().use { out ->
                out.appendLine(original.first())
                for (line in original.drop(1)) {
                    val cols = line.split(',').toMutableList()
                    if (cols[2].toLong() >= ShakeSessionFixture.PHONE + 32_000_000_000L) {
                        cols[1] = "2"
                        cols[2] = (cols[2].toLong() + hostStep).toString()
                    }
                    out.appendLine(cols.joinToString(","))
                }
            }
        }
        reconnect(2_000_000L)
        assertTrue(archive(dir).isNotEmpty())
        reconnect(250_000_000L)
        val e = assertThrows(IllegalArgumentException::class.java) { archive(dir) }
        assertTrue(e.message.orEmpty().contains("重连"))
    }

    @Test fun sharesPolarClockAndSplits200HzRingAndAccelerationGaps() {
        val dir = fixture()
        val manifest = File(dir, "session.json")
        manifest.writeText(JSONObject(manifest.readText()).put("ringImuHz", 200).put("polarAccHz", 200).toString())

        fun rows(path: String, header: String, body: List<String>) {
            File(dir, path).writeText((listOf(header) + body).joinToString("\n", postfix = "\n"))
        }
        fun ring(path: String, times: List<Int>) {
            rows(path, "timestamp_unix_ms,ring_uptime_ms,sample_index,raw",
                times.mapIndexed { i, t -> "${utc+t},$t,$i,1" })
        }
        ring("ring/imu.csv", (0..200 step 5).filter { it != 140 })
        ring("ring/ppg.csv", (0..200 step 40).toList())

        val sensor = 50_000_000_000L
        fun frame(index: Int, type: String, endMs: Int, receiveMs: Int, payload: String): String {
            val end = sensor + endMs * 1_000_000L
            val stamp = (0..7).joinToString("") { "%02x".format((end ushr (it * 8)) and 255) }
            return "$index,1,${phone(receiveMs)},${utc+receiveMs},PMD_DATA,$type$stamp$payload"
        }
        rows("polar/polar_frames.csv", "frame_index,connection,rx_elapsed_ns,rx_utc_ms,channel,raw_hex", listOf(
            frame(0, "02", 40, 40, "01" + "000000000000".repeat(9)),
            frame(1, "02", 200, 200, "01" + "000000000000".repeat(28)),
            frame(2, "00", 200, 230, "00" + "000000".repeat(27))))
        rows("polar/ecg.csv", "sample_index,frame_index,segment,sensor_est_ns,ecg_uv", (0..26).map { i ->
            val ns = sensor + 200_000_000L - ((26-i)*1_000_000_000L + 65) / 130
            "$i,2,0,$ns,10"
        })
        val accTimes = (0..40 step 5).toList() + (65..200 step 5).toList()
        rows("polar/acc.csv", "sample_index,frame_index,segment,sensor_est_ns,x_mg,y_mg,z_mg",
            accTimes.mapIndexed { i, t -> "$i,${if (t <= 40) 0 else 1},${if (t <= 40) 0 else 1},${sensor+t*1_000_000L},1,2,3" })

        val files = mutableMapOf<String, String>()
        ZipInputStream(archive(dir).inputStream()).use { zip ->
            while (true) files[(zip.nextEntry ?: break).name] = String(zip.readBytes(), Charsets.UTF_8)
        }
        val report = JSONObject(files.getValue("joint_alignment.json"))
        assertEquals(4, report.getJSONArray("required_streams").length())
        assertEquals(7_500_000L, report.getJSONObject("max_contiguous_gap_ns").getLong("imu"))
        val epochs = report.getJSONArray("acc_epochs")
        assertEquals(epochs.getJSONObject(0).getLong("phone_minus_sensor_ns"),
            report.getJSONArray("ecg_epochs").getJSONObject(0).getLong("phone_minus_sensor_ns"))
        val windows = report.getJSONArray("intervals")
        val bounds = (0 until windows.length()).map { i -> windows.getJSONObject(i).let {
            it.getLong("start_phone_elapsed_ns")..it.getLong("end_phone_elapsed_ns")
        } }
        assertEquals(listOf(phone(0)..phone(40), phone(65)..phone(135), phone(145)..phone(200)), bounds)
        val accRows = files.getValue("polar/acc.csv").trim().lines().drop(1)
        assertEquals(accTimes.size - 1, accRows.size)
        assertEquals(accRows.size, JSONObject(files.getValue("session.json")).getInt("accSamples"))
        assertFalse(accRows.any { it.split(',')[7].toLong() == phone(140) })

        val originalAcc = File(dir, "polar/acc.csv").readText()
        File(dir, "polar/acc.csv").writeText(originalAcc.trimEnd().dropLast(1))
        assertThrows(IllegalArgumentException::class.java) { archive(dir) }
        File(dir, "polar/acc.csv").writeText(originalAcc)

        // Physically disjoint BLE connections can appear to overlap after the independent
        // clock offset estimates. Their accelerometer and ECG rows must never be paired.
        val rawFrames = File(dir, "polar/polar_frames.csv")
        rawFrames.writeText(rawFrames.readText().replace("\n2,1,", "\n2,2,"))
        assertThrows(IllegalArgumentException::class.java) { archive(dir) }
    }

    @Test fun missingDeclaredAccelerometerIsAnErrorInNewSessions() {
        val dir = fixture()
        val manifest = File(dir, "session.json")
        manifest.writeText(JSONObject(manifest.readText()).put("polarAccHz", 200).toString())
        assertThrows(IllegalArgumentException::class.java) { archive(dir) }
    }

    @Test fun cropsAllChannelsWithinCommonWindowsAndPreservesMarkersAtEntry() {
        val dir = fixture()
        val bytes = archive(dir)
        assertArrayEquals(bytes, archive(dir))
        val files = mutableMapOf<String, String>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                files[entry.name] = String(zip.readBytes(), Charsets.UTF_8)
            }
        }
        assertFalse(files.containsKey("ring/ring.rfc4"))
        assertFalse(files.containsKey("polar/polar_frames.csv"))
        val report = JSONObject(files.getValue("joint_alignment.json"))
        val segments = report.getJSONArray("intervals")
        assertEquals(2, segments.length())
        assertEquals(phone(40), segments.getJSONObject(0).getLong("start_phone_elapsed_ns"))
        assertEquals(phone(120), segments.getJSONObject(0).getLong("end_phone_elapsed_ns"))
        assertEquals(phone(200), segments.getJSONObject(1).getLong("start_phone_elapsed_ns"))
        assertEquals(phone(304), segments.getJSONObject(1).getLong("end_phone_elapsed_ns"))
        assertEquals(184_000_000L, report.getLong("retained_duration_ns"))
        assertEquals("运动", segments.getJSONObject(0).getString("label_at_start"))
        assertEquals("运动", segments.getJSONObject(1).getString("label_at_start"))
        val marks = files.getValue("markers.jsonl").trim().lines().map { JSONObject(it) }
        assertEquals(listOf(phone(110), phone(240)), marks.map { it.getLong("phoneElapsedNs") })
        assertEquals(listOf(1, 2), marks.map { it.getInt("joint_interval_id") })
        for ((name, text) in files.filterKeys { it.endsWith(".csv") }) {
            for (row in text.trim().lines().drop(1)) {
                val cells = row.split(',')
                val ns = cells[cells.size - 3].toLong()
                val expected = if (ns in phone(40)..phone(120)) 1 else if (ns in phone(200)..phone(304)) 2 else 0
                assertTrue("out-of-window time in $name", expected > 0)
                assertEquals(expected, cells.last().toInt())
            }
        }
        val session = JSONObject(files.getValue("session.json"))
        assertEquals(11, session.getInt("imu"))
        assertEquals(6, session.getInt("ppg"))
        assertEquals(25, session.getInt("ecgSamples"))
        assertEquals(3, session.getInt("hrRows"))
        assertEquals(3, session.getInt("rrIntervals"))
        assertEquals(17, session.getJSONObject("sourceSession").getInt("imu"))
    }
}
