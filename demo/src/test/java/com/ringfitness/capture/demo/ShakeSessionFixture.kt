package com.ringfitness.capture.demo

import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.exp
import kotlin.math.roundToInt

/** A deterministic 70-second four-stream session, with distinct orientations, 80 ms
 * initial displacement, 250 ppm ring drift, and a one-second H10 acceleration gap. */
internal object ShakeSessionFixture {
    const val UTC = 1_800_000_000_000L
    const val PHONE = 12_000_000_000L
    private const val SENSOR = 630_000_000_000L
    private val centres = doubleArrayOf(1.10, 1.28, 1.74, 2.00, 3.10, 3.31)
    private val widths = doubleArrayOf(.038, .055, .050, .045, .062, .042)
    private val amplitudes = doubleArrayOf(.75, -.48, 1.05, -.63, .82, -.54)

    fun truePhoneNs(ringMs: Long) = PHONE + 80_000_000L + ringMs * 1_000_250L

    private fun acceleration(seconds: Double): Double {
        val local = seconds - if (seconds < 30.0) 1.0 else 61.0
        if (local !in 0.0..5.0) return 0.0
        return centres.indices.sumOf { i ->
            val z = (local - centres[i]) / widths[i]
            amplitudes[i] * exp(-.5 * z * z)
        }
    }

    fun writeDirect(dir: File, id: String = dir.name, startUptime: Long = 200L): JSONObject {
        val session = write(dir, id, startUptime)
            .put("alignmentClock", SessionArchive.DEVICE_CLOCK)
            .put("ringStartRequestElapsedNs", PHONE)
            .put("ringStartReplyElapsedNs", PHONE + 100_000_000L)
        val data = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
        data.putShort(0x4852).put(4).put(1).putShort(32).putShort(1).putInt(0)
        data.putInt(startUptime.toInt()).putShort(0).putShort(0).putInt(0)
        data.put(7).put(4).put(6).put(1).putLong(UTC).putInt(startUptime.toInt())
        data.putShort(200).putShort(25).putShort(2048).putShort(2000).putInt(120_000).putInt(2_000_000)
        val crc = CRC32().apply { update(data.array(), 0, 20); update(data.array(), 24, 32) }
        data.putInt(20, crc.value.toInt())
        File(dir, "ring/ring.rfc4").writeBytes(data.array())
        File(dir, "session.json").writeText(session.toString())
        return session
    }

    fun write(dir: File, id: String = dir.name, startUptime: Long = 200L): JSONObject {
        val ring = File(dir, "ring").apply { mkdirs() }
        val polar = File(dir, "polar").apply { mkdirs() }
        val session = JSONObject().put("session", id).put("mode", "both").put("phase", "complete")
            .put("time", UTC).put("phoneStartElapsedNs", PHONE).put("elapsedSec", 70)
            .put("ringImuHz", 200).put("polarAccHz", 200).put("shakeProtocol", 1)
            .put("shakeOpenPromptNs", PHONE + 1_000_000_000L).put("shakeOpenDoneNs", PHONE + 8_000_000_000L)
            .put("shakeCloseRequestedNs", PHONE + 60_000_000_000L)
            .put("shakeClosePromptNs", PHONE + 61_000_000_000L).put("shakeCloseDoneNs", PHONE + 68_000_000_000L)
        File(dir,"session.json").writeText(session.toString())
        File(dir,"markers.jsonl").writeText(JSONObject().put("phoneElapsedNs", PHONE + 12_000_000_000L)
            .put("label","运动").toString() + "\n")
        fun uptime(ms: Int) = (startUptime + ms) and 0xffff_ffffL
        File(ring, "events.csv").writeText("ring_uptime_ms,type,value\n${uptime(20000)},1,18\n")
        File(ring, "imu.csv").bufferedWriter().use { out ->
            out.appendLine("timestamp_unix_ms,ring_uptime_ms,sample_index,ax_raw,ay_raw,az_raw,gx_raw,gy_raw,gz_raw")
            for (ms in 0 until 70_000 step 5) {
                val a = acceleration((truePhoneNs(ms.toLong()) - PHONE) / 1e9)
                out.appendLine("${UTC+ms},${uptime(ms)},${ms/5},2048,${(-a*2048).roundToInt()},${(.3*a*2048).roundToInt()},0,0,0")
            }
        }
        File(ring, "ppg.csv").bufferedWriter().use { out ->
            out.appendLine("timestamp_unix_ms,ring_uptime_ms,sample_index,green_raw,flags")
            for (ms in 0 until 70_000 step 40) out.appendLine("${UTC+ms},${uptime(ms)},${ms/40},128364,0")
        }
        val hex = Array(256) { it.toString(16).padStart(2,'0') }
        fun le(v: Long, bytes: Int) = (0 until bytes).joinToString("") { hex[((v ushr (it*8)) and 255).toInt()] }
        File(polar, "polar_frames.csv").bufferedWriter().use { frames ->
            frames.appendLine("frame_index,connection,rx_elapsed_ns,rx_utc_ms,channel,raw_hex")
            File(polar, "acc.csv").bufferedWriter().use { acc ->
                acc.appendLine("sample_index,frame_index,segment,sensor_est_ns,x_mg,y_mg,z_mg")
                File(polar, "ecg.csv").bufferedWriter().use { ecg ->
                    ecg.appendLine("sample_index,frame_index,segment,sensor_est_ns,ecg_uv")
                    var frame = 0
                    for (batch in 0 until 700) {
                        val origin = batch*100_000_000L
                        val ecgTail = origin + 12_000_000_000L / 130
                        for (i in 0 until 13) {
                            val t = SENSOR + ecgTail - ((12-i)*1_000_000_000L+65)/130
                            ecg.appendLine("${batch*13+i},$frame,0,$t,42")
                        }
                        frames.appendLine("$frame,1,${PHONE+ecgTail},${UTC+ecgTail/1_000_000},PMD_DATA,00${le(SENSOR+ecgTail,8)}00${"2a0000".repeat(13)}")
                        frame++
                        if (batch in 315..324) continue
                        val payload = StringBuilder()
                        for (i in 0 until 20) {
                            val t = origin + i*5_000_000L
                            val a = acceleration(t/1e9)
                            val x = (a*1000).roundToInt()
                            val y = (.3*a*1000).roundToInt()
                            acc.appendLine("${batch*20+i},$frame,${if(batch<315) 0 else 1},${SENSOR+t},$x,$y,1000")
                            payload.append(le(x.toLong(),2)).append(le(y.toLong(),2)).append("e803")
                        }
                        val tail = origin + 95_000_000L
                        frames.appendLine("$frame,1,${PHONE+tail},${UTC+tail/1_000_000},PMD_DATA,02${le(SENSOR+tail,8)}01$payload")
                        frame++
                    }
                }
            }
        }
        File(polar,"hr.csv").writeText("frame_index,rx_elapsed_ns,rx_utc_ms,hr_bpm\n0,${PHONE + 12_000_000_000L},${UTC + 12000},75\n")
        File(polar,"rr.csv").writeText("frame_index,rx_elapsed_ns,rx_utc_ms,rr_ms\n0,${PHONE + 12_000_000_000L},${UTC + 12000},800\n")
        return session
    }
}
