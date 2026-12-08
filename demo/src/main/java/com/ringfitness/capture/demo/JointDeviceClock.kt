package com.ringfitness.capture.demo

import com.ringfitness.capture.CaptureFormat
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.util.zip.CRC32

/** Acquisition bounds are only search hints. Samples and fitted anchors stay on the two hardware clocks. */
internal class JointDeviceClock private constructor(
    val startUptimeMs: Long,
    private val durationMs: Long,
    val hints: JointTimeline.DeviceClockHints,
    val phoneMinusH10Ns: Long
) {
    /** FAST_GET uses the same MCU uptime as the live IMU and PPG packet clocks. */
    data class LiveAnchor(val uptimeMs: Long, val stopElapsedNs: Long)

    fun ringNs(counterMs: Long): Long {
        require(counterMs in 0..0xffffffffL) { "戒指开机计数超出 uint32 范围" }
        val elapsedMs = (counterMs - startUptimeMs) and 0xffffffffL
        require(elapsedMs <= durationMs + 15_000) { "戒指开机计数超出本次记录，无法确认设备时钟连续" }
        return (startUptimeMs + elapsedMs) * 1_000_000L
    }

    fun h10ToPhone(h10Ns: Long): Long = Math.addExact(h10Ns, phoneMinusH10Ns)
    fun phoneToH10(phoneNs: Long): Long = Math.subtractExact(phoneNs, phoneMinusH10Ns)

    fun toJson(): JSONObject = JSONObject()
        .put("ring_start_uptime_ms", startUptimeMs)
        .put("ring_uptime_rollover_ms", 0x100000000L)
        .put("ring_start_earliest_phone_elapsed_ns", hints.startEarliestElapsedNs)
        .put("ring_start_latest_phone_elapsed_ns", hints.startLatestElapsedNs)
        .put("phone_minus_h10_ns", phoneMinusH10Ns)
        .put("ring_uptime_source", if (hints.liveAnchor != null) "live_fast_get" else "rfc4_session_header")
        .put("search_hint", "Phone monotonic bounds locate candidate ring samples; PMD delivery times locate the prompts on the H10 clock.")

    companion object {
        fun read(dir: File, ringHz: Int, hints: JointTimeline.DeviceClockHints, phoneMinusH10Ns: Long): JointDeviceClock {
            hints.liveAnchor?.let { anchor ->
                require(ringHz == 200 && anchor.uptimeMs in 0..0xffff_ffffL &&
                    anchor.stopElapsedNs > hints.startLatestElapsedNs) { "在线戒指采样率或 FAST_GET 设备时钟锚点无效" }
                val duration = (anchor.stopElapsedNs - hints.startEarliestElapsedNs) / 1_000_000L
                require(duration < 0x1_0000_0000L - 15_000L) { "在线戒指记录过长，无法展开设备计数" }
                return JointDeviceClock(anchor.uptimeMs, duration, hints, phoneMinusH10Ns)
            }
            val raw = File(dir, "ring/ring.rfc4")
            require(raw.isFile) { "缺少戒指 RFC4 会话头，无法读取设备开机计数锚点" }
            val header = ByteArray(56)
            DataInputStream(raw.inputStream()).use { it.readFully(header) }
            val h = CaptureFormat.buffer(header)
            require(h.getShort(0).toInt() == 0x4852 && h.get(2).toInt() == 4 &&
                h.get(3).toInt() == 1 && h.getShort(4).toInt() == 32 && h.getShort(6).toInt() == 1 &&
                h.getInt(8) == 0 && h.getInt(16) == 0 && h.get(24).toInt() == 7 && h.get(25).toInt() == 4 &&
                h.get(26).toInt() == 6 && h.get(27).toInt() == 1 && h.getShort(40).toInt() == ringHz &&
                h.getShort(42).toInt() == 25) { "戒指 RFC4 会话头或采样配置不一致" }
            val crc = CRC32().apply { update(header, 0, 20); update(header, 24, 32) }
            require(crc.value == (h.getInt(20).toLong() and 0xffffffffL) && h.getInt(12) == h.getInt(36)) {
                "戒指 RFC4 会话头校验失败"
            }
            val duration = h.getInt(48).toLong() and 0xffffffffL
            require(duration in 60_000L..14_400_000L) { "戒指 RFC4 会话时长无效" }
            return JointDeviceClock(h.getInt(36).toLong() and 0xffffffffL, duration, hints, phoneMinusH10Ns)
        }
    }
}
