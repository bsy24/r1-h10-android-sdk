package com.ringfitness.capture.demo

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JointTimelineTest {
    @get:Rule val folder = TemporaryFolder()
    private val wall = 1_700_000_000_000L
    private val mono = 2_000_000_000L
    private val sensor = 800_000_000_000L
    private fun ms(t: Int) = t * 1_000_000L
    private fun n(t: Int) = mono + ms(t)
    private val dir by lazy { folder.newFolder("capture") }
    private val frames = mutableListOf<String>()
    private val samples = mutableListOf<String>()
    private fun write(path: String, text: String) {
        val f = File(dir, path)
        f.parentFile!!.mkdirs()
        f.writeText(text)
    }
    private fun ring(name: String, times: List<Int>, index: (Int) -> Int = { it }) {
        write("ring/$name.csv", "timestamp_unix_ms,ring_uptime_ms,sample_index,raw\n" +
            times.mapIndexed { i, t -> "${wall+t},$t,${index(i)},0" }.joinToString("\n"))
    }
    private fun basicRing() {
        ring("imu", (0..240 step 20).toList())
        ring("ppg", (0..240 step 40).toList())
    }
    private var rawFrames = false
    private fun frame(id: Int, conn: Int, seg: Int, times: List<Int>, receiveMs: Int) {
        frames += "$id,$conn,${n(receiveMs)},${wall+receiveMs},PMD_DATA"
        for (t in times) samples += "${samples.size},$id,$seg,${sensor+ms(t)},0"
    }
    private fun raw(id: Int, endMs: Int, count: Int, keep: Int, receiveMs: Int) {
        rawFrames = true
        val end = sensor + ms(endMs)
        val hexTime = (0..7).joinToString("") { "%02x".format((end ushr (it * 8)) and 255) }
        val payload = "000000".repeat(count)
        frames += "$id,${id+1},${n(receiveMs)},${wall+receiveMs},PMD_DATA,00${hexTime}00$payload"
        for (i in 0 until keep) {
            val t = end - ((count - i - 1) * 1_000_000_000L + 65) / 130
            samples += "${samples.size},$id,$id,$t,0"
        }
    }
    private fun build(): JointTimeline {
        write("polar/ecg.csv", "sample_index,frame_index,segment,sensor_est_ns,ecg_uv\n" + samples.joinToString("\n"))
        val tail = if (rawFrames) ",raw_hex" else ""
        write("polar/polar_frames.csv", "frame_index,connection,rx_elapsed_ns,rx_utc_ms,channel$tail\n" + frames.joinToString("\n"))
        return JointTimeline.build(dir, wall, mono)
    }

    @Test fun usesTheLastSampleAndLowestDelayAndRetainsOnlySampledEdges() {
        ring("imu", (20..220 step 20).toList())
        ring("ppg", (50..210 step 40).toList())
        frame(1, 1, 0, (0..32 step 8).toList(), 92)
        frame(3, 1, 0, (40..72 step 8).toList(), 82)
        val t = build()
        assertEquals(listOf(n(50)..n(82)), t.windows)
        assertEquals(n(10), t.ecgElapsedNs(1, sensor))
        assertEquals(n(50), t.ringElapsedNs(wall + 50))
        assertEquals(-1, t.windowIndex(n(50)-1))
        assertEquals(0, t.windowIndex(n(82)))
    }

    @Test fun reconnectAndIndexHoleRemainSeparateWithoutCollapsingTheGap() {
        ring("imu", (0..240 step 20).toList()) { i -> if (i == 0) i else i + 5 }
        ring("ppg", (0..240 step 40).toList())
        // The first epoch has a ring index hole between 0 and 20 ms.
        frame(0, 1, 0, (0..96 step 8).toList(), 96)
        // Same sensor times after a clock reset, anchored independently.
        frame(5, 2, 1, (0..96 step 8).toList(), 240)
        val t = build()
        assertEquals(listOf(n(20)..n(96), n(144)..n(240)), t.windows)
        assertEquals(-1, t.windowIndex(n(10)))
        assertEquals(-1, t.windowIndex(n(110)))
        assertEquals(n(144), t.ecgElapsedNs(5, sensor))
        assertEquals(2, t.epochs.size)
    }

    @Test fun missingPeriodsInAllThreeSignalsSplitTheOverlap() {
        ring("imu", (0..240 step 20).filter { it != 60 })
        ring("ppg", (0..240 step 40).filter { it != 120 })
        frame(0, 1, 0, (0..240 step 8).filter { it != 192 }, 240)
        val t = build()
        assertEquals(listOf(n(0)..n(40), n(160)..n(184), n(200)..n(240)), t.windows)
        // [80,80] is only an instant between holes; the export requires positive duration.
        assertEquals(-1, t.windowIndex(n(60)))
        assertEquals(-1, t.windowIndex(n(120)))
        assertEquals(-1, t.windowIndex(n(192)))
    }

    @Test fun narrowWindowWithNoActualPpgRowFailsClosed() {
        basicRing()
        frame(0, 1, 0, listOf(0,8), 25)
        // ECG [17,25] contains an IMU point at 20, but neither PPG point at 0 or 40.
        val failure = assertThrows(IllegalArgumentException::class.java) { build() }
        assertTrue(failure.message.orEmpty().contains("共同采样"))
    }

    @Test fun incompleteLastFrameUsesOriginalPmdTimestampAndAmbiguousEpochEdgesAreRemoved() {
        basicRing()
        raw(0, endMs=100, count=14, keep=11, receiveMs=100)
        raw(1, endMs=100, count=14, keep=14, receiveMs=160)
        val t = build()
        assertEquals(n(0), t.ecgElapsedNs(0,sensor))
        assertEquals(n(60), t.ecgElapsedNs(1,sensor))
        val oldEnd = n(100) - (3_000_000_000L + 65) / 130
        assertEquals(listOf(n(0)..(n(60)-1), (oldEnd+1)..n(160)), t.windows)
        assertEquals(-1, t.windowIndex(n(68)))
    }

    @Test fun rejectsStalePacketClockAndMalformedRawPayload() {
        basicRing()
        raw(0, endMs=100, count=14, keep=11, receiveMs=102)
        val original = samples[0]
        samples[0] = "0,0,0,${sensor - ms(1_000)},0"
        assertTrue(assertThrows(IllegalArgumentException::class.java) { build() }.message.orEmpty().contains("超出原始包"))
        samples[0] = "0,0,0,${sensor + ms(2)},0"
        assertTrue(assertThrows(IllegalArgumentException::class.java) { build() }.message.orEmpty().contains("不符"))
        samples[0] = original
        frames[0] = frames[0].dropLast(1)
        assertTrue(assertThrows(IllegalArgumentException::class.java) { build() }.message.orEmpty().contains("载荷长度"))
    }
}
