package com.ringfitness.capture.demo

import java.io.BufferedReader
import java.io.File
import java.io.InterruptedIOException

/** All public interval bounds are inclusive Android elapsedRealtime nanoseconds. */
internal class JointTimeline private constructor(
    val sessionUtcMs: Long,
    val sessionElapsedNs: Long,
    val windows: List<LongRange>,
    val epochs: List<PmdEpoch>,
    val accEpochs: List<PmdEpoch>,
    val imuRateHz: Int,
    val shake: ShakeAlignment.Fit? = null,
    val deviceClock: JointDeviceClock? = null
) {
    data class DeviceClockHints(val startEarliestElapsedNs: Long, val startLatestElapsedNs: Long,
                                val liveAnchor: JointDeviceClock.LiveAnchor? = null) {
        init {
            require(startEarliestElapsedNs >= 0 && startLatestElapsedNs >= startEarliestElapsedNs &&
                startLatestElapsedNs - startEarliestElapsedNs <= 120_000_000_000L) {
                "缺少可信的戒指 START 单调时钟范围，无法限定动作搜索"
            }
        }
        val halfWidthNs get() = (startLatestElapsedNs - startEarliestElapsedNs) / 2
        val midpointNs get() = startEarliestElapsedNs + halfWidthNs
    }
    data class ShakeWindows(val open: LongRange, val close: LongRange, val stopRequestedNs: Long) {
        init {
            require(open.first >= 0 && open.first < open.last && open.last < stopRequestedNs &&
                stopRequestedNs <= close.first && close.first < close.last) {
                "首尾抖动确认时段不完整或顺序异常，无法校准本场记录"
            }
        }
    }
    data class PmdEpoch(val connection: Long, val segment: Long, val firstFrame: Long, val lastFrame: Long,
                        val offsetNs: Long)

    val imuGapNs: Long get() = 1_500_000_000L / imuRateHz

    fun ringElapsedNs(utcMs: Long): Long {
        check(deviceClock == null) { "设备时钟校准需要戒指开机计数" }
        val nominal = fromUtc(utcMs, sessionUtcMs, sessionElapsedNs)
        return shake?.map(nominal) ?: nominal
    }

    fun ringUptimeElapsedNs(rawUptimeMs: Long): Long {
        val clock = checkNotNull(deviceClock)
        return clock.h10ToPhone(checkNotNull(shake).map(clock.ringNs(rawUptimeMs)))
    }

    fun h10SensorNs(phoneElapsedNs: Long) = checkNotNull(deviceClock).phoneToH10(phoneElapsedNs)

    fun ecgElapsedNs(frameIndex: Long, sensorNs: Long) = mapSensor(epochs, frameIndex, sensorNs)
    fun accElapsedNs(frameIndex: Long, sensorNs: Long) = mapSensor(accEpochs, frameIndex, sensorNs)

    fun windowIndex(elapsedNs: Long): Int = locate(windows, elapsedNs)

    companion object {
        private fun mapSensor(clocks: List<PmdEpoch>, frameIndex: Long, sensorNs: Long): Long {
            val i = clocks.binarySearch {
                when {
                    it.lastFrame < frameIndex -> -1
                    it.firstFrame > frameIndex -> 1
                    else -> 0
                }
            }
            require(i >= 0) { "Polar 缺少帧 $frameIndex 的时钟映射" }
            return Math.addExact(sensorNs, clocks[i].offsetNs)
        }
        const val PPG_GAP_NS = 60_000_000L
        const val ECG_GAP_NS = 11_538_462L
        const val ACC_GAP_NS = 7_500_000L
        private const val RING_HEADER = "timestamp_unix_ms,ring_uptime_ms,sample_index,"
        private const val PMD_HEADER = "sample_index,frame_index,segment,sensor_est_ns,"
        private const val FRAME_HEADER = "frame_index,connection,rx_elapsed_ns,rx_utc_ms,channel"
        private enum class Signal(val hz: Int, val type: String, val frameType: String, val sampleBytes: Int, val gap: Long) {
            ECG(130, "00", "00", 3, ECG_GAP_NS),
            ACC(200, "02", "01", 6, ACC_GAP_NS)
        }

        fun build(dir: File, sessionUtcMs: Long, sessionElapsedNs: Long, imuRateHz: Int = 50,
                  requireAcc: Boolean = false, shakeWindows: ShakeWindows? = null,
                  deviceClockHints: DeviceClockHints? = null): JointTimeline {
            require((deviceClockHints != null || sessionUtcMs > 0) && sessionElapsedNs >= 0) { "缺少手机会话时间锚点" }
            if (deviceClockHints != null) {
                require(shakeWindows != null && deviceClockHints.startEarliestElapsedNs >= sessionElapsedNs &&
                    deviceClockHints.startLatestElapsedNs <= shakeWindows.open.first) {
                    "戒指 START 搜索界限与起始动作窗口不一致"
                }
            }
            require(imuRateHz == 50 || imuRateHz == 200) { "未知戒指 IMU 采样率 $imuRateHz" }
            val imu = File(dir, "ring/imu.csv")
            val ppg = File(dir, "ring/ppg.csv")
            val ecg = File(dir, "polar/ecg.csv")
            val acc = File(dir, "polar/acc.csv")
            val frames = File(dir, "polar/polar_frames.csv")
            val segments = readPmd(ecg, frames, Signal.ECG)
            val accelerations = if (requireAcc || shakeWindows != null || acc.isFile) readPmd(acc, frames, Signal.ACC) else emptyList()
            if (accelerations.isNotEmpty()) shareH10Clock(segments, accelerations)
            if (shakeWindows != null) {
                require(shakeWindows.open.first >= sessionElapsedNs) { "起始抖动早于会话" }
                reconcileConnections(segments + accelerations)
            }
            val clocks = segments.map { it.clock() }
            val accClocks = accelerations.map { it.clock() }
            val deviceClock = deviceClockHints?.let {
                JointDeviceClock.read(dir, imuRateHz, it, accClocks.first().offsetNs)
            }
            fun ringTime(ms: Long) = deviceClock?.ringNs(ms) ?: fromUtc(ms, sessionUtcMs, sessionElapsedNs)
            val ringColumn = if (deviceClock != null) 1 else 0
            fun ringCoverage(file: File, gap: Long): List<LongRange> {
                val series = Runs(gap)
                numericRows(file, RING_HEADER, 3, ringColumn) { series.add(it[2], ringTime(it[ringColumn])) }
                return series.finish().also { require(it.isNotEmpty()) { "${file.name} 没有样本，无法联合裁剪" } }
            }
            val rings = intersect(ringCoverage(imu, 1_500_000_000L / imuRateHz), ringCoverage(ppg, PPG_GAP_NS))
            val fit = shakeWindows?.let { w ->
                ShakeAlignment.estimate(dir, w.open, w.close, imuRateHz, ::ringTime, deviceClock) { frame, sensor ->
                    mapSensor(accClocks, frame, sensor)
                }
            }
            val ecgRanges = pmdCoverage(segments)
            val polarRanges = if (accelerations.isEmpty()) ecgRanges.values.flatten() else {
                val accRanges = pmdCoverage(accelerations)
                ecgRanges.flatMap { (connection, spans) -> intersect(spans, accRanges[connection].orEmpty()) }
            }
            val candidates = if (fit != null && shakeWindows != null) {
                fun phoneTime(h10: Long) = deviceClock?.h10ToPhone(h10) ?: h10
                val studyStart = maxOf(shakeWindows.open.last, phoneTime(fit.opening.polarNs))
                val studyEnd = minOf(shakeWindows.stopRequestedNs - 1L, phoneTime(fit.closing.polarNs))
                require(studyStart < studyEnd) { "首尾抖动以外没有运动时段" }
                // Detect gaps on the original sample clock before transforming its endpoints.
                val corrected = rings.map { phoneTime(fit.map(it.first))..phoneTime(fit.map(it.last)) }
                intersect(intersect(corrected, polarRanges), listOf(studyStart..studyEnd))
            } else intersect(rings, polarRanges)
            val timeline = JointTimeline(sessionUtcMs, sessionElapsedNs, candidates, clocks, accClocks, imuRateHz, fit, deviceClock)

            // A short intersection between two continuous envelopes can fall between samples
            // of their lower-rate partner. Keep it only if every required signal contributes a row.
            // With an affine ring mapping even a 60 ms gap may stretch past that threshold.
            val narrow = if (fit == null) candidates.filter { it.last - it.first < PPG_GAP_NS } else candidates
            val accepted = if (narrow.isEmpty()) candidates else {
                val masks = IntArray(narrow.size)
                fun mark(time: Long, bit: Int) {
                    val i = locate(narrow, time)
                    if (i >= 0) masks[i] = masks[i] or bit
                }
                fun markRing(file: File, bit: Int) {
                    numericRows(file, RING_HEADER, ringColumn + 1, ringColumn) {
                        val t = it[ringColumn]
                        mark(if (deviceClock != null) timeline.ringUptimeElapsedNs(t) else timeline.ringElapsedNs(t), bit)
                    }
                }
                markRing(imu, 1)
                markRing(ppg, 2)
                numericRows(ecg, PMD_HEADER, 4) { mark(timeline.ecgElapsedNs(it[1], it[3]), 4) }
                if (accelerations.isNotEmpty()) numericRows(acc, PMD_HEADER, 4) { mark(timeline.accElapsedNs(it[1], it[3]), 8) }
                val requiredMask = if (accelerations.isEmpty()) 7 else 15
                var i = 0
                candidates.filter { (fit == null && it.last - it.first >= PPG_GAP_NS) || masks[i++] == requiredMask }
            }
            require(accepted.isNotEmpty()) { "戒指和 Polar 各数据流没有共同采样区间" }
            return JointTimeline(sessionUtcMs, sessionElapsedNs, accepted, clocks, accClocks, imuRateHz, fit, deviceClock)
        }

        private fun fromUtc(ms: Long, originMs: Long, originNs: Long) =
            Math.addExact(originNs, Math.multiplyExact(Math.subtractExact(ms, originMs), 1_000_000L))

        private fun locate(ranges: List<LongRange>, t: Long): Int = ranges.binarySearch {
            when {
                it.last < t -> -1
                it.first > t -> 1
                else -> 0
            }
        }.let { if (it < 0) -1 else it }

        private class Runs(private val maxStep: Long) {
            val spans = ArrayList<LongRange>()
            var last: Long? = null
            private var start = 0L
            private var lastIndex = -1L

            fun add(index: Long, t: Long) {
                val prior = last
                if (prior != null) {
                    require(t > prior && index > lastIndex) { "同一采样段内时间或索引倒序，无法可靠裁剪" }
                    if (index - lastIndex != 1L || t - prior > maxStep) {
                        spans.add(start..prior)
                        start = t
                    }
                } else start = t
                last = t
                lastIndex = index
            }

            fun finish(): List<LongRange> {
                last?.let { spans.add(start..it) }
                return spans
            }
        }

        private class Segment(val connection: Long, val id: Long, val firstFrame: Long, signal: Signal) {
            var lastFrame = firstFrame
            var offset = Long.MAX_VALUE
            val coverage = Runs(signal.gap)
            fun clock() = PmdEpoch(connection, id, firstFrame, lastFrame, offset)
        }

        private data class Frame(val id: Long, val connection: Long, val rx: Long, val sensorEnd: Long?, val count: Int,
                                 val signal: Signal) {
            fun checkSample(sensor: Long) {
                val end = sensorEnd ?: return
                val delta = end - sensor
                val hz = signal.hz
                val maxDelta = ((count - 1) * 1_000_000_000L + hz / 2) / hz
                require(delta in 0L..maxDelta + 1) { "$signal 帧 $id 的样本时间超出原始包" }
                val periods = (delta * hz + 500_000_000L) / 1_000_000_000L
                val expected = (periods * 1_000_000_000L + hz / 2) / hz
                require(kotlin.math.abs(delta - expected) <= 1) { "$signal 帧 $id 的样本时间与原始包不符" }
            }
        }

        private class FrameReader(val input: BufferedReader, val hasRawPayload: Boolean, val signal: Signal) {
            private var last = -1L
            fun find(id: Long): Frame {
                while (true) {
                    val line = input.readLine() ?: throw IllegalArgumentException("缺少 $signal 帧 $id 的手机接收时间")
                    val cols = line.split(',', limit = 6)
                    require(cols.size >= 5) { "Polar 帧索引不完整" }
                    val index = cols[0].toLong()
                    require(index > last && index <= id) { "缺少 $signal 帧 $id 或帧索引倒序" }
                    last = index
                    if (index == id) {
                        require(cols[4] == "PMD_DATA") { "帧 $id 不是 Polar 测量数据帧" }
                        // In an interrupted local write the CSV can end partway through a
                        // packet. Polar timestamps the *last* sample in the original packet.
                        val hex = cols.getOrNull(5).orEmpty()
                        val stride = signal.sampleBytes * 2
                        val sensorEnd = if (!hasRawPayload) null else {
                            require(hex.length >= 20 + stride && (hex.length - 20) % stride == 0 &&
                                hex.startsWith(signal.type) && hex.startsWith(signal.frameType, 18)) { "$signal 帧 $id 的类型或载荷长度无效" }
                            var time = 0L
                            for (byte in 8 downTo 1) {
                                time = Math.addExact(Math.multiplyExact(time, 256L), hex.substring(byte * 2, byte * 2 + 2).toLong(16))
                            }
                            time
                        }
                        return Frame(id, cols[1].toLong(), cols[2].toLong(), sensorEnd, (hex.length - 20) / stride, signal)
                    }
                }
            }
        }

        private fun readPmd(samples: File, frames: File, signal: Signal): List<Segment> {
            require(frames.isFile) { "缺少 polar/polar_frames.csv，无法定位 $signal 的手机接收时间" }
            val segments = ArrayList<Segment>()
            frames.bufferedReader().use { input ->
                val header = input.readLine().orEmpty()
                require(header == FRAME_HEADER || header == "$FRAME_HEADER,raw_hex") { "Polar 帧表头不兼容" }
                require(signal != Signal.ACC || header != FRAME_HEADER) { "Polar 加速度缺少原始帧，无法校验包尾采样时间" }
                val reader = FrameReader(input, header != FRAME_HEADER, signal)
                var frame: Frame? = null
                var group: Segment? = null
                var lastSensor = -1L
                fun finishFrame() {
                    val f = frame ?: return
                    val seg = checkNotNull(group)
                    val last = f.sensorEnd ?: lastSensor
                    require(last >= lastSensor) { "$signal 帧 ${f.id} 的包尾时间早于样本时间" }
                    seg.offset = minOf(seg.offset, Math.subtractExact(f.rx, last))
                }
                numericRows(samples, PMD_HEADER, 4) { row ->
                    val index = row[0]; val frameId = row[1]; val segmentId = row[2]; val sensor = row[3]
                    if (frame?.id != frameId) {
                        finishFrame()
                        val next = reader.find(frameId)
                        val prior = group
                        require(prior == null || next.connection >= prior.connection) { "Polar 连接编号倒序" }
                        if (prior == null || next.connection != prior.connection || prior.id != segmentId || sensor <= lastSensor) {
                            prior?.coverage?.finish()
                            group = Segment(next.connection, segmentId, frameId, signal).also(segments::add)
                        }
                        frame = next
                    }
                    val current = checkNotNull(group)
                    checkNotNull(frame).checkSample(sensor)
                    require(current.id == segmentId) { "同一 $signal 帧含有冲突的采集段" }
                    current.lastFrame = frameId
                    current.coverage.add(index, sensor)
                    lastSensor = sensor
                }
                finishFrame()
                group?.coverage?.finish()
            }
            require(segments.isNotEmpty()) { "H10 $signal 没有样本，无法联合裁剪" }
            return segments
        }

        // Both streams use one H10 oscillator. A slower notification path for one of them
        // must not appear as an artificial shift between ECG and acceleration.
        private fun shareH10Clock(ecg: List<Segment>, acc: List<Segment>) {
            for (stream in listOf(ecg, acc)) {
                for ((before, after) in stream.zipWithNext()) {
                    require(before.connection != after.connection ||
                        after.coverage.spans.first().first > before.coverage.spans.last().last) {
                        "同一连接中的 Polar 设备时间倒退，无法确定 ECG 和加速度的共同时间轴"
                    }
                }
            }
            for (connection in (ecg + acc).groupBy { it.connection }.values) {
                val offset = connection.minOf { it.offset }
                connection.forEach { it.offset = offset }
            }
        }

        // Two physical observations can calibrate one ongoing H10 clock. After a BLE
        // reconnect, require both a forward device timeline and agreement of independent
        // reception offsets within one nominal ACC sample. Inconsistent clocks require review.
        private fun reconcileConnections(segments: List<Segment>) {
            val connections = segments.groupBy { it.connection }.toSortedMap().values
            if (connections.size < 2) return
            var previousTail = Long.MIN_VALUE
            val offset = segments.minOf { it.offset }
            for (group in connections) {
                if (group.minOf { it.coverage.spans.first().first } <= previousTail ||
                    Math.subtractExact(group.first().offset, offset) > 5_000_000L) {
                    throw ShakeAlignment.PairingFailure("H10 重连前后的设备时钟连续性无法确认，不能把首尾抖动校准用于全程")
                }
                previousTail = group.maxOf { it.coverage.spans.last().last }
            }
            segments.forEach { it.offset = offset }
        }

        private fun pmdCoverage(segments: List<Segment>): Map<Long, List<LongRange>> {
            // Separate anchors may place the end of one segment after the next one's start.
            // Keep only unambiguous time in acquisition order rather than shifting either clock.
            val nextStart = LongArray(segments.size) { Long.MAX_VALUE }
            for (i in segments.lastIndex - 1 downTo 0) {
                val next = segments[i + 1]
                nextStart[i] = minOf(nextStart[i + 1], Math.addExact(next.coverage.spans.first().first, next.offset))
            }
            var previousEnd = Long.MIN_VALUE
            val result = LinkedHashMap<Long, MutableList<LongRange>>()
            for ((i, segment) in segments.withIndex()) {
                val spans = result.getOrPut(segment.connection) { ArrayList() }
                for (run in segment.coverage.spans) {
                    val start = maxOf(Math.addExact(run.first, segment.offset), previousEnd + 1)
                    val end = minOf(Math.addExact(run.last, segment.offset), nextStart[i] - 1)
                    if (start < end) spans.add(start..end)
                }
                previousEnd = maxOf(previousEnd, Math.addExact(segment.coverage.spans.last().last, segment.offset))
            }
            return result
        }

        private fun intersect(a: List<LongRange>, b: List<LongRange>): List<LongRange> {
            var i = 0
            var j = 0
            val result = ArrayList<LongRange>()
            while (i < a.size && j < b.size) {
                val left = a[i]; val right = b[j]
                val start = maxOf(left.first, right.first)
                val end = minOf(left.last, right.last)
                if (start < end) result.add(start..end)
                if (left.last <= right.last) i++
                if (right.last <= left.last) j++
            }
            return result
        }

        // Numeric prefix only; the raw measurements need not be materialized to find coverage.
        private inline fun numericRows(file: File, header: String, fields: Int, firstField: Int = 0,
                                       visit: (LongArray) -> Unit) {
            require(file.isFile) { "缺少 ${file.name}，无法联合裁剪" }
            file.bufferedReader().use { reader ->
                require(reader.readLine()?.startsWith(header) == true) { "${file.name} 表头不兼容" }
                val values = LongArray(fields)
                var row = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (++row % 4096 == 0 && Thread.currentThread().isInterrupted) throw InterruptedIOException("裁剪已暂停")
                    var start = 0
                    for (i in 0 until fields) {
                        val end = line.indexOf(',', start)
                        require(end >= start) { "${file.name} 第 ${row + 1} 行缺少字段" }
                        if (i >= firstField) {
                            val value = line.substring(start, end).toLongOrNull()
                            require(value != null && value >= 0L) { "${file.name} 第 ${row + 1} 行时间或索引无效" }
                            values[i] = value
                        }
                        start = end + 1
                    }
                    visit(values)
                }
            }
        }
    }
}
