package com.ringfitness.capture.demo

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class CloudArchiveTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun h10OnlyArchiveIncludesRawAccelerometerSamples() {
        val directory = files.newFolder("h10-200")
        File(directory, "session.json").writeText("""{"mode":"h10","polarAccHz":200}""")
        val accel = File(directory, "polar/acc.csv")
        accel.parentFile!!.mkdirs()
        val csv = "sample_index,frame_index,segment,sensor_est_ns,x_mg,y_mg,z_mg\n0,6,0,10000000,10,-20,980\n"
        accel.writeText(csv)
        val out = ByteArrayOutputStream()
        SessionArchive.writeZip(directory, out)
        ZipInputStream(out.toByteArray().inputStream()).use { input ->
            generateSequence { input.nextEntry }.first { it.name == "polar/acc.csv" }
            assertEquals(csv, String(input.readBytes(), Charsets.UTF_8))
        }
    }

    @Test fun onlySelectedSessionFilesAreIncludedAndTheZipIsRepeatable() {
        val session = files.newFolder("session-a")
        val other = files.newFolder("session-b")
        File(other, "session.json").writeText("other participant")
        val contents = mapOf("session.json" to """{"mode":"ring"}""", "markers.jsonl" to "exercise",
            "ring/ring.rfc4" to "ring", "ring/imu.csv" to "imu")
        for ((name, value) in contents) {
            val file = File(session, name)
            file.parentFile!!.mkdirs()
            file.writeText(value)
        }
        File(session, "installer.apk").writeText("unrelated file")
        File(session, "session.json.bak").writeText("backup")
        fun archive(): ByteArray = ByteArrayOutputStream().also { SessionArchive.writeZip(session, it) }.toByteArray()
        val bytes = archive()
        assertArrayEquals(bytes, archive())
        val actual = mutableMapOf<String, String>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                actual[entry.name] = String(zip.readBytes(), Charsets.UTF_8)
            }
        }
        assertEquals(contents, actual)
    }

    @Test fun unpairedArchiveLabelsTheFailureAndKeepsTheOriginalSamples() {
        val dir = files.newFolder("raw-dual")
        val source = mapOf(
            "session.json" to """{"mode":"both","shakeProtocol":1,"session":"raw-dual"}""",
            "ring/imu.csv" to "original ring samples\n",
            "polar/polar_frames.csv" to "original PMD frames\n"
        )
        for ((name, content) in source) {
            File(dir, name).apply { parentFile!!.mkdirs(); writeText(content) }
        }
        File(dir, "joint-aligned.zip").writeText("stale aligned archive")
        File(dir, "installer.apk").writeText("unrelated file")
        val reason = "起始抖动无法对齐：多种峰配对的相关性过于接近"
        val bytes = ByteArrayOutputStream().also { SessionArchive.writeUnpairedZip(dir, it, reason) }
        val filesInZip = mutableMapOf<String, String>()
        ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                filesInZip[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        val report = JSONObject(filesInZip.remove("pairing_status.json")!!)
        assertEquals("raw-dual", report.getString("session"))
        assertEquals("pairing_failed", report.getString("status"))
        assertEquals("自动配对失败", report.getString("label"))
        assertEquals(reason, report.getString("reason"))
        assertEquals(false, report.getBoolean("aligned"))
        assertEquals(false, report.getBoolean("cropped"))
        assertEquals(source, filesInZip)
    }
}
