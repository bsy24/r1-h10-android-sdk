package com.ringfitness.capture.demo

import android.content.Context
import android.os.SystemClock
import com.ringfitness.capture.R1CaptureClient
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class RingLiveImuSnapshot(val connected: Boolean, val verified: Boolean,
                                       val samples: Long, val gaps: Long, val issue: String?,
                                       val ppgSamples: Long = 0, val ppgGaps: Long = 0,
                                       val ringStartUptimeMs: Long = 0, val ringStartRequestElapsedNs: Long = 0,
                                       val ringStartReplyElapsedNs: Long = 0, val clockDiscontinuity: Boolean = false)

/** One writer per session, one set of callbacks and startup checks per physical connection. */
internal class RingLiveImuRecorder internal constructor(
    private val directory: File, private val withPpg: Boolean, private val openLink: () -> RingLiveLink,
    private val onUpdate: (RingLiveImuSnapshot) -> Unit
) {
    constructor(context: Context, address: String, directory: File, withPpg: Boolean = false,
                onUpdate: (RingLiveImuSnapshot) -> Unit) :
        this(directory, withPpg, { AndroidRingLiveLink(context, address) }, onUpdate)

    private val lock = Any()
    private val stopping = CountDownLatch(1)
    private val finished = CountDownLatch(1)
    private var worker: Thread? = null
    private var current: Connection? = null
    private var imu: LiveImuFiles? = null
    private var ppg: LivePpgFiles? = null
    private var firstClock: R1CaptureClient.LiveClockAnchor? = null
    private var lastClock: R1CaptureClient.LiveClockAnchor? = null
    private var discontinuity = false
    private var issue: String? = null
    private var connected = false
    private var verified = false
    private var storageFailed = false

    private fun state() = RingLiveImuSnapshot(connected, verified, imu?.samples ?: 0, imu?.gaps ?: 0, issue,
        ppg?.samples ?: 0, ppg?.gaps ?: 0, firstClock?.uptimeMs?.and(0xffffffffL) ?: 0,
        firstClock?.requestElapsedNs ?: 0, firstClock?.replyElapsedNs ?: 0, discontinuity)

    fun snapshot(): RingLiveImuSnapshot = synchronized(lock) {
        if (verified && connected && stopping.count > 0) current?.let {
            val now = SystemClock.elapsedRealtimeNanos()
            if (now - it.lastImuNs > 10_000_000_000L) it.onFailure(IllegalStateException("戒指 IMU 超过 10 秒没有新数据"))
            else if (withPpg && now - it.lastPpgNs > 10_000_000_000L) it.onFailure(IllegalStateException("戒指 PPG 超过 10 秒没有新数据"))
        }
        state()
    }

    private inner class Connection(val link: RingLiveLink) : R1CaptureClient.LiveImuListener {
        val firstFrame = CompletableFuture<Unit>()
        val firstPpg = CompletableFuture<Unit>()
        val cadence = CompletableFuture<Unit>()
        val end = CompletableFuture<Unit>()
        val rateCheck = RingLiveImuRateCheck()
        var ownsImu = false
        @Volatile var ownsPpg = false
        var accepting = false
        var lastImuNs = 0L
        var lastPpgNs = 0L
        var lastUpdateNs = 0L
        var failed = false
        var wasVerified = false
        var usedWriters = false

        override fun onFailure(error: Throwable) = synchronized(lock) {
            if (current !== this || failed || stopping.count == 0L) return@synchronized
            failed = true
            connected = false
            verified = false
            accepting = false
            issue = error.message ?: "戒指连接中断"
            firstFrame.completeExceptionally(error)
            firstPpg.completeExceptionally(error)
            cadence.completeExceptionally(error)
            end.complete(Unit)
            onUpdate(state())
        }
        override fun onFrame(data: ByteArray) = frame(data, false)
        override fun onPpgFrame(data: ByteArray) { if (withPpg) frame(data, true) }
        private fun frame(data: ByteArray, optical: Boolean) = synchronized(lock) {
            if (current !== this || !accepting || failed) return@synchronized
            try {
                val now = SystemClock.elapsedRealtimeNanos()
                if (optical) {
                    checkNotNull(ppg).append(data, now)
                    lastPpgNs = now
                    firstPpg.complete(Unit)
                } else {
                    checkNotNull(imu).append(data, now)
                    lastImuNs = now
                    firstFrame.complete(Unit)
                    if (ownsPpg && !cadence.isDone && rateCheck.accept(data)) cadence.complete(Unit)
                }
                if (verified && now - lastUpdateNs >= 1_000_000_000L && stopping.count > 0) {
                    lastUpdateNs = now
                    onUpdate(state())
                }
            } catch (e: Exception) {
                if (e is IOException) storageFailed = true
                onFailure(e)
            }
        }
    }

    private fun prepareWriters(anchor: R1CaptureClient.LiveClockAnchor?) {
        val old = lastClock
        val clockChanged = old != null && anchor != null && !sameRingClock(old, anchor)
        val time = anchor?.let {
            val midpoint = it.requestElapsedNs + (it.replyElapsedNs - it.requestElapsedNs) / 2
            RingLiveTime(it.uptimeMs, System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - midpoint) / 1_000_000L)
        }
        if (clockChanged && (imu!!.samples > 0 || ppg!!.everReceived)) {
            // A file marker also protects an export taken before the next service checkpoint.
            val marker = File(directory, "clock_discontinuity.txt")
            marker.appendText("previous_uptime_ms=${old!!.uptimeMs} previous_request_ns=${old.requestElapsedNs} previous_reply_ns=${old.replyElapsedNs} " +
                "new_uptime_ms=${anchor!!.uptimeMs} new_request_ns=${anchor.requestElapsedNs} new_reply_ns=${anchor.replyElapsedNs}\n")
            discontinuity = true
        }
        if (imu == null) {
            imu = LiveImuFiles(directory, time)
            if (withPpg) ppg = LivePpgFiles(directory, checkNotNull(time))
        } else {
            imu!!.beginConnection(if (clockChanged) time else null)
            ppg?.beginConnection(if (clockChanged) time else null)
        }
        if (firstClock == null || clockChanged && !discontinuity) firstClock = anchor
        lastClock = anchor
    }

    private fun connect(c: Connection) {
        c.link.connect(c)
        val anchor = if (withPpg) c.link.clock() else null
        synchronized(lock) {
            check(!c.failed && stopping.count != 0L)
            try { prepareWriters(anchor) } catch (e: IOException) { storageFailed = true; throw e }
            c.usedWriters = true
            c.accepting = true
        }
        c.link.startImu()
        c.ownsImu = true
        if (withPpg) {
            c.link.startPpg()
            c.ownsPpg = true
            c.firstPpg.get(8, TimeUnit.SECONDS)
            c.cadence.get(8, TimeUnit.SECONDS)
        }
        c.firstFrame.get(8, TimeUnit.SECONDS)
        c.link.verify(withPpg)
        synchronized(lock) {
            check(!c.failed && stopping.count != 0L)
            connected = true
            verified = true
            issue = null
            c.wasVerified = true
            onUpdate(state())
        }
        c.end.get()
    }

    fun start() = synchronized(lock) {
        check(worker == null && stopping.count != 0L)
        worker = Thread(::recordLoop, "ring-live-reconnect").also { it.start() }
    }

    private fun recordLoop() {
        var delaySeconds = 3L
        try {
            while (stopping.count > 0) {
                val c = Connection(openLink())
                synchronized(lock) {
                    if (stopping.count == 0L) return
                    current = c
                }
                try {
                    connect(c)
                } catch (e: Exception) {
                    val cause = e.cause ?: e
                    c.onFailure(cause)
                } finally {
                    Thread.interrupted() // A STOP interrupts a pending connection/discovery.
                    if (stopping.count == 0L && !c.failed) {
                        try {
                            if (c.ownsPpg) c.link.stopPpg()
                        } catch (e: Exception) { synchronized(lock) { issue = e.message ?: "戒指 PPG 停流失败" } }
                        try {
                            if (c.ownsImu) c.link.stopImu()
                        } catch (e: Exception) { synchronized(lock) { issue = e.message ?: "戒指 IMU 停流失败" } }
                    }
                    synchronized(lock) {
                        c.accepting = false
                        current = null
                        connected = false
                    }
                    try {
                        c.link.close()
                    } catch (e: Exception) {
                        // Android may reject GATT cleanup after its adapter was disabled.
                        // The next attempt creates a fresh client.
                        if (stopping.count == 0L) synchronized(lock) {
                            if (issue == null) issue = e.message ?: "戒指蓝牙连接关闭失败"
                        }
                    }
                    if (c.failed && c.usedWriters) synchronized(lock) {
                        imu?.flush()
                        ppg?.endBrokenConnection()
                    }
                }
                if (stopping.count == 0L) break
                if (storageFailed) break
                if (c.wasVerified) delaySeconds = 3L
                if (stopping.await(delaySeconds, TimeUnit.SECONDS)) break
                delaySeconds = minOf(delaySeconds * 2, 15L)
            }
        } catch (e: Exception) {
            synchronized(lock) {
                if (stopping.count > 0) {
                    issue = e.message ?: "戒指数据保存失败"
                    connected = false
                    verified = false
                    onUpdate(state())
                }
            }
        } finally {
            synchronized(lock) {
                try {
                    try { ppg?.close() } finally { imu?.close() }
                } catch (e: Exception) { issue = e.message ?: "戒指数据信息保存失败" }
                finished.countDown()
            }
        }
    }

    fun stop(): RingLiveImuSnapshot {
        synchronized(lock) {
            if (stopping.count > 0L) {
                stopping.countDown()
                current?.end?.complete(Unit)
                if (!verified) worker?.interrupt()
            }
            if (worker == null) return state()
        }
        finished.await()
        return synchronized(lock) { state() }
    }
}

/** Measure the cadence from separate device packet-tail timestamps. Timing
 * synthesized within an individual packet cannot verify the selected rate. */
internal class RingLiveImuRateCheck {
    private var firstTail = 0L
    private var previousSeq = -1
    private var intervals = 0
    private var samplesAfterFirst = 0

    fun accept(packet: ByteArray): Boolean {
        val data = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val seq = data.getShort(2).toInt() and 0xffff
        val tail = data.getInt(5).toLong() and 0xffffffffL
        val count = data[4].toInt() and 0xff
        require(count in 1..10 && packet.size == 9 + 12 * count)
        if (previousSeq < 0 || seq != ((previousSeq + 1) and 0xffff)) {
            firstTail = tail
            intervals = 0
            samplesAfterFirst = 0
        } else {
            intervals++
            samplesAfterFirst += count
        }
        previousSeq = seq
        if (intervals < 5) return false
        val durationMs = (tail - firstTail) and 0xffffffffL
        val periodMs = durationMs.toDouble() / samplesAfterFirst
        check(periodMs in 4.5..5.5) {
            val rate = if (durationMs == 0L) 0L else (1000L * samplesAfterFirst + durationMs / 2) / durationMs
            "绿光同时运行时，戒指 IMU 包尾时间实测约 ${rate} Hz，所选档位为 200 Hz"
        }
        return true
    }
}

/** Raw online samples are in the firmware's BLE/model axes. Each device timestamp marks the last sample. */
internal class LiveImuFiles(directory: File, private var time: RingLiveTime? = null) : Closeable {
    private val imu: BufferedWriter
    private val packets: BufferedWriter
    var samples = 0L
        private set
    var frames = 0L
        private set
    var gaps = 0L
        private set
    private var segment = 1
    private var previousSeq = -1
    private var previousTail = 0L
    private var unwrappedTail = 0L
    private var sampleIndex = 0L
    private var newConnection = false
    private var newEpoch = false

    fun beginConnection(replacementClock: RingLiveTime?) {
        newConnection = frames > 0L
        if (replacementClock != null) {
            time = replacementClock
            newEpoch = true
        }
    }

    fun flush() { imu.flush(); packets.flush() }

    init {
        check(directory.isDirectory || directory.mkdirs()) { "无法创建在线 IMU 目录" }
        fun open(name: String) = Files.newBufferedWriter(File(directory, name).toPath(), Charsets.UTF_8,
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        imu = open("imu.csv")
        try {
            packets = open("imu_frames.csv")
        } catch (e: Exception) { imu.close(); throw e }
        try {
            if (time == null) imu.write("sample_index,segment,packet_sequence,sample_in_packet,ring_uptime_est_ms,rx_elapsed_ns,ax_raw,ay_raw,az_raw,gx_raw,gy_raw,gz_raw\n")
            else imu.write("timestamp_unix_ms,ring_uptime_ms,sample_index,ax_raw,ay_raw,az_raw,gx_raw,gy_raw,gz_raw\n")
            packets.write("rx_elapsed_ns,segment,sequence,sample_count,device_tail_ms,gap_before,raw_hex\n")
        } catch (e: Exception) { close(); throw e }
    }

    fun append(packet: ByteArray, rxElapsedNs: Long) {
        require(packet.size >= 9 && packet[0].toInt() == 0x21 && packet[1].toInt() == 0x02) { "在线 IMU 包头错误" }
        val src = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val seq = src.getShort(2).toInt() and 0xffff
        val count = src[4].toInt() and 0xff
        require(count in 1..10 && packet.size == 9 + count * 12) { "在线 IMU 帧数或包长度无效" }
        val tail = src.getInt(5).toLong() and 0xffffffffL
        val step = (tail - previousTail) and 0xffffffffL
        val reset = step >= 0x80000000L
        val gap = frames > 0 && (newConnection || seq != (previousSeq + 1) % 65536 || reset ||
            step <= (count - 1) * 5L || step > count * 5L + 7L)
        if (gap) { gaps++; segment++ }
        if (frames == 0L || reset || newEpoch) {
            unwrappedTail = if (tail < (count - 1) * 5L) tail + 0x100000000L else tail
        } else unwrappedTail += step
        val hex = packet.toRingHex()
        packets.write("$rxElapsedNs,$segment,$seq,$count,$tail,${if (gap) 1 else 0},$hex\n")
        val sampleClock = time
        if (sampleClock != null && frames > 0) {
            check(newEpoch || !reset && step > (count - 1) * 5L) { "戒指 IMU 包尾时钟倒序或样本时间重叠" }
            if (gap) sampleIndex++
        }
        src.position(9)
        for (i in 0 until count) {
            val estimatedMs = unwrappedTail - (count - 1L - i) * 5L
            if (sampleClock == null) imu.write("$samples,$segment,$seq,$i,$estimatedMs,$rxElapsedNs")
            else imu.write("${sampleClock.unixMs(estimatedMs)},${estimatedMs and 0xffffffffL},$sampleIndex")
            repeat(6) { imu.write(",${src.short}") }
            imu.newLine()
            samples++
            sampleIndex++
        }
        previousSeq = seq
        previousTail = tail
        frames++
        newConnection = false
        newEpoch = false
        if (frames % 20L == 0L) { imu.flush(); packets.flush() }
    }

    override fun close() {
        try { imu.close() } finally { packets.close() }
    }
}
