package com.ringfitness.capture.demo

import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardOpenOption

internal data class RingLiveTime(val uptimeMs: Long, val utcMs: Long) {
    // The exported compatibility timestamp uses the signed distance from FAST_GET.
    fun unixMs(sampleMs: Long): Long = utcMs + (sampleMs - uptimeMs).toInt().toLong()
}

internal fun ByteArray.toRingHex(): String = buildString(size * 2) {
    for (b in this@toRingHex) {
        val v = b.toInt() and 0xff
        append("0123456789abcdef"[v ushr 4])
        append("0123456789abcdef"[v and 15])
    }
}

/** All fragments of an optical batch carry the same MCU packaging time. Collect
 * them before estimating sample times. Preserve every original channel in raw_hex. */
internal class LivePpgFiles(directory: File, private var time: RingLiveTime) : Closeable {
    private fun open(directory: File, name: String) = Files.newBufferedWriter(File(directory, name).toPath(),
        Charsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    private val samplesFile = open(directory, "ppg.csv")
    private val packets = try { open(directory, "ppg_frames.csv") } catch (e: Exception) {
        samplesFile.close()
        throw e
    }
    var samples = 0L
        private set
    var gaps = 0L
        private set
    private val green = ArrayList<Int>()
    private var batchMs = -1L
    private var previousBatchMs = -1L
    private var previousSeq = -1
    private var index = 0L
    private var sequenceGap = false
    private var closed = false
    private var newConnection = false
    var everReceived = false
        private set

    fun endBrokenConnection() {
        // A later batch (or a clean STOP) seals these fragments. On abrupt loss
        // their original bytes survive in ppg_frames.csv but the batch may lack
        // its tail, making individual sample timestamps ambiguous.
        if (green.isNotEmpty()) {
            green.clear()
            gaps++
        }
        packets.flush()
        samplesFile.flush()
    }

    fun beginConnection(replacementClock: RingLiveTime?) {
        check(green.isEmpty())
        batchMs = -1L
        previousSeq = -1
        newConnection = everReceived
        if (replacementClock != null) {
            time = replacementClock
            previousBatchMs = -1L
        }
    }

    init {
        try {
            samplesFile.write("timestamp_unix_ms,ring_uptime_ms,sample_index,green_raw,flags\n")
            packets.write("rx_elapsed_ns,sequence,sample_count,channels_mask,batch_uptime_ms,sequence_gap,raw_hex\n")
        } catch (e: Exception) {
            try { samplesFile.close() } finally { packets.close() }
            throw e
        }
    }

    fun append(packet: ByteArray, rxElapsedNs: Long) {
        require(packet.size >= 12 && packet[0].toInt() == 0x24 && packet[1].toInt() == 8) { "绿光 PPG 包头错误" }
        val data = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val seq = data.getShort(2).toInt() and 0xffff
        val count = data[6].toInt() and 0xff
        val mask = data[7].toInt() and 0xff
        val tail = data.getInt(8).toLong() and 0xffffffffL
        val gap = newConnection || previousSeq >= 0 && seq != (previousSeq + 1) and 0xffff
        packets.write("$rxElapsedNs,$seq,$count,$mask,$tail,${if (gap) 1 else 0},${packet.toRingHex()}\n")
        packets.flush()
        require(data[4].toInt() == 0 && mask and 9 != 0 && mask and 0xc0 == 0 && count > 0) {
            "戒指未返回绿光 HRS 原始帧"
        }
        val channels = Integer.bitCount(mask)
        require(packet.size == 12 + 4 * count * channels) { "绿光 PPG 帧数或包长度无效" }
        if (tail != batchMs) {
            flushBatch()
            batchMs = tail
            sequenceGap = gap
        } else if (gap) {
            green.clear()
            gaps++
            error("同一绿光 PPG 批次内缺少分片，无法确定样本时间")
        }
        require(green.size + count <= 255) { "绿光 PPG 批次超出固件长度" }
        // Match the offline capture's choice: prefer green RX1 when present.
        val greenBit = if (mask and 8 != 0) 8 else 1
        val greenPosition = Integer.bitCount(mask and (greenBit - 1))
        repeat(count) { i -> green.add(data.getInt(12 + 4 * (i * channels + greenPosition))) }
        previousSeq = seq
        newConnection = false
        everReceived = true
    }

    private fun flushBatch() {
        if (green.isEmpty()) return
        val backMs = (green.size - 1) * 40L
        if (previousBatchMs >= 0) {
            val advance = (batchMs - previousBatchMs) and 0xffffffffL
            if (advance >= 0x80000000L || advance <= backMs) {
                green.clear()
                error("绿光 PPG 批次时钟倒序或估算样本时间重叠")
            }
            if (advance - backMs > 65) sequenceGap = true
        }
        if (sequenceGap) {
            gaps++
            index++ // The precise number of lost samples is unknown.
        }
        green.forEachIndexed { offset, value ->
            val sampleMs = (batchMs - backMs + offset * 40L) and 0xffffffffL
            // The live wire format has no per-sample optical quality flags.
            samplesFile.write("${time.unixMs(sampleMs)},$sampleMs,$index,$value,\n")
            index++
            samples++
        }
        samplesFile.flush()
        previousBatchMs = batchMs
        green.clear()
    }

    override fun close() {
        if (closed) return
        closed = true
        try { flushBatch() } finally {
            try { samplesFile.close() } finally { packets.close() }
        }
    }
}
