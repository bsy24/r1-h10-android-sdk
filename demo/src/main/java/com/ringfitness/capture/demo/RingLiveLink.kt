package com.ringfitness.capture.demo

import android.content.Context
import com.ringfitness.capture.R1CaptureClient
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Each instance belongs to one physical BLE connection and one set of stream leases. */
internal interface RingLiveLink : Closeable {
    fun connect(listener: R1CaptureClient.LiveImuListener)
    fun clock(): R1CaptureClient.LiveClockAnchor
    fun startImu()
    fun startPpg()
    fun verify(withPpg: Boolean)
    fun stopImu()
    fun stopPpg()
}

internal class AndroidRingLiveLink(context: Context, private val address: String) : RingLiveLink {
    private val client = R1CaptureClient(context.applicationContext)
    private fun runtime(): ByteBuffer {
        val data = client.liveImuRuntime()
        require(data.size == 29) { "戒指运行状态格式不兼容" }
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    }
    override fun connect(listener: R1CaptureClient.LiveImuListener) {
        client.connectLiveImu(address, listener)
        val status = client.status()
        val r = runtime()
        check(status[10].toInt() == 0 && r[3].toInt() == 0 && r.getShort(4).toInt() and 0x2bc == 0 && r[9].toInt() == 0) {
            "戒指正在记录或被其他采集占用"
        }
    }
    override fun clock() = List(3) { client.readLiveClock() }.minBy { it.replyElapsedNs - it.requestElapsedNs }
    override fun startImu() = client.startLiveImu200()
    override fun startPpg() = client.startLiveGreenPpg()
    override fun verify(withPpg: Boolean) {
        val r = runtime()
        check(r.getShort(4).toInt() and 4 != 0 && r.getShort(10).toInt() == 200 &&
            r.getShort(12).toInt() == 200 && r.getShort(14).toInt() == 2000 &&
            r[16].toInt() == 16 && r[17].toInt() == 10 && r[18].toInt() == 0) { "戒指未确认 200 Hz 原始六轴推流" }
        if (withPpg) check(r.getShort(4).toInt() and 8 != 0 && r[19].toInt() == 0 && r[20].toInt() == 1) {
            "戒指未确认绿光 PPG 与 200 Hz IMU 同时运行"
        }
    }
    override fun stopImu() = client.stopLiveImu()
    override fun stopPpg() = client.stopLiveGreenPpg()
    override fun close() = client.close()
}

// FAST_GET returns 64-bit boot time. Test the elapsed device time against both
// phone request/reply bounds. Allow 1 ms quantization and 1000 ppm oscillator drift.
internal fun sameRingClock(a: R1CaptureClient.LiveClockAnchor, b: R1CaptureClient.LiveClockAnchor): Boolean {
    val advance = b.uptimeMs - a.uptimeMs
    val latest = (b.replyElapsedNs - a.requestElapsedNs) / 1_000_000L
    val earliest = (b.requestElapsedNs - a.replyElapsedNs) / 1_000_000L
    val allowance = 2L + latest / 1000L
    return advance >= 0L && advance in (earliest - allowance)..(latest + allowance)
}
