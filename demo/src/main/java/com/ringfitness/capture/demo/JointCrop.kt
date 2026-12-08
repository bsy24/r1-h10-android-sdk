package com.ringfitness.capture.demo

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.InterruptedIOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A joint analysis archive; the manifest declares the primary clock for this export. */
internal object JointCrop {
    private const val REPORT = "joint_alignment.json"
    private const val IMU = "ring/imu.csv"
    private const val PPG = "ring/ppg.csv"
    private const val ECG = "polar/ecg.csv"
    private const val ACC = "polar/acc.csv"
    private const val HR = "polar/hr.csv"
    private const val RR = "polar/rr.csv"

    fun write(dir: File, session: JSONObject, zip: ZipOutputStream,
              useDeviceClock: Boolean = session.optString("alignmentClock") == SessionArchive.DEVICE_CLOCK) {
        val utc = session.optLong("time", -1)
        val elapsed = session.optLong("phoneStartElapsedNs", -1)
        val liveRing = session.optString("ringTransport") == SessionArchive.LIVE_IMU_PPG
        if (liveRing && (session.optBoolean("ringClockDiscontinuity") || File(dir, "ring/clock_discontinuity.txt").isFile)) {
            throw ShakeAlignment.PairingFailure("戒指重连后设备计时不连续，首尾抖动无法用于整场校准")
        }
        if (liveRing) require(useDeviceClock && session.optInt("polarAccHz") == 200) {
            "在线双设备记录缺少设备时钟校准或 200 Hz H10 加速度配置"
        }
        require((useDeviceClock || utc > 0) && elapsed >= 0) { "缺少手机会话时钟锚点，无法生成联合裁剪包" }
        val shake = if (session.has("shakeProtocol")) {
            require(session.optInt("shakeProtocol", -1) == 1) { "未知的抖动校准版本" }
            val closePrompt = session.optLong("shakeClosePromptNs", -1)
            JointTimeline.ShakeWindows(
                session.optLong("shakeOpenPromptNs", -1)..session.optLong("shakeOpenDoneNs", -1),
                closePrompt..session.optLong("shakeCloseDoneNs", -1),
                session.optLong("shakeCloseRequestedNs", closePrompt)
            )
        } else null
        val hints = if (useDeviceClock) {
            requireNotNull(shake) { "缺少首尾共同动作，无法建立设备时钟映射" }
            val historicalReplay = !liveRing && !session.has("alignmentClock") && !session.has("ringStartRequestElapsedNs") &&
                !session.has("ringStartReplyElapsedNs")
            if (historicalReplay) JointTimeline.DeviceClockHints(elapsed, shake.open.first)
            else {
                val request = session.optLong("ringStartRequestElapsedNs", -1)
                val reply = session.optLong("ringStartReplyElapsedNs", -1)
                require(request in elapsed..reply && reply <= shake.open.first) { "戒指启动请求和应答的单调时钟记录缺失或顺序异常" }
                val liveAnchor = if (liveRing) {
                    val stop = session.optLong("phoneStopElapsedNs", -1)
                    require(stop >= shake.close.last) { "在线双设备记录缺少有效的停止时刻" }
                    JointDeviceClock.LiveAnchor(session.optLong("ringStartUptimeMs", -1), stop)
                } else null
                JointTimeline.DeviceClockHints(request, reply, liveAnchor)
            }
        } else null
        val timeline = JointTimeline.build(dir, utc, elapsed, session.optInt("ringImuHz", 50),
            requireAcc = session.optInt("polarAccHz") > 0, shakeWindows = shake, deviceClockHints = hints)
        val writer = AnalysisWriter(dir, timeline, zip)
        writer.writeSamples()
        writer.writeMarkers()
        writer.writeMetadata(session)
    }

    private class AnalysisWriter(val dir: File, val timeline: JointTimeline, val zip: ZipOutputStream) {
        private val counts = JSONObject()
        private val entryLabels = arrayOfNulls<String>(timeline.windows.size)
        private val duration = timeline.windows.sumOf { it.last - it.first }
        private val zipTime = File(dir, "session.json").lastModified()
        private val direct = timeline.deviceClock != null
        private val liveRing = timeline.deviceClock?.hints?.liveAnchor != null

        // Use one fixed timestamp for every derived entry so another export of the same source
        // has reproducible bytes. Each BufferedWriter is flushed without closing its ZIP stream.
        private fun entry(path: String, write: (BufferedWriter) -> Unit) {
            zip.putNextEntry(ZipEntry(path).apply { time = zipTime })
            val output = zip.bufferedWriter(Charsets.UTF_8)
            write(output)
            output.flush()
            zip.closeEntry()
        }

        private fun checkCancelled() {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("联合裁剪已暂停")
        }

        private fun recordCounts(path: String, total: Long, retained: Long) {
            counts.put(path, JSONObject().put("source", total).put("retained", retained))
        }

        private fun retained(path: String) = counts.optJSONObject(path)?.optLong("retained") ?: 0L

        /** Fixed capture schemas keep all numeric time/index fields before any quoted text. */
        private fun number(row: String, index: Int): Long {
            var start = 0
            repeat(index) {
                start = row.indexOf(',', start) + 1
                require(start > 0) { "联合采集文件缺少时间或样本索引列" }
            }
            val end = row.indexOf(',', start).let { if (it < 0) row.length else it }
            return row.substring(start, end).toLongOrNull() ?: error("联合采集文件的时间或样本索引无效")
        }

        private fun csv(path: String, fields: List<String>, required: Boolean = false,
                        time: (String, IntArray) -> Long) {
            val file = File(dir, path)
            if (!file.isFile && !required) return
            require(file.isFile && file.canonicalFile == File(dir.canonicalFile, path)) { "联合采集文件不可读：$path" }
            file.bufferedReader().use { input ->
                val header = input.readLine() ?: error("采集文件缺少表头：$path")
                val columns = header.split(',')
                // Live raw PPG carries the green value without RFC4 contact/saturation flags.
                val optionalTrailingFlags = liveRing && path == PPG && columns.last() == "flags"
                val indices = IntArray(fields.size) { columns.indexOf(fields[it]) }
                require(indices.all { it >= 0 }) { "采集文件表头不匹配：$path" }
                var total = 0L
                var kept = 0L
                val h10Column = when (path) {
                    HR, RR -> "h10_rx_est_ns"
                    "polar/polar_events.csv" -> "h10_event_est_ns"
                    else -> "h10_time_ns"
                }
                entry(path) { output ->
                    output.append(header)
                    if (direct) output.append(',').append(h10Column)
                    output.append(",phone_elapsed_ns,source_session_elapsed_ns,joint_interval_id\n")
                    while (true) {
                        val row = input.readLine() ?: break
                        if (total % 4096 == 0L) checkCancelled()
                        if (required) require(row.count { it == ',' } == columns.size - 1 &&
                            row.isNotEmpty() && row.first() != ',' && (optionalTrailingFlags || row.last() != ',') &&
                            !row.contains(",,")) {
                            "$path 第 ${total + 2} 行样本不完整"
                        }
                        val ns = time(row, indices)
                        total++
                        val index = timeline.windowIndex(ns)
                        if (index < 0) continue
                        output.append(row)
                        if (direct) output.append(',').append(timeline.h10SensorNs(ns).toString())
                        output.append(',').append(ns.toString()).append(',')
                            .append((ns - timeline.sessionElapsedNs).toString()).append(',')
                            .append((index + 1).toString()).append('\n')
                        kept++
                    }
                }
                if (required) require(kept > 0) { "该记录中 $path 没有共同覆盖的样本" }
                recordCounts(path, total, kept)
            }
        }

        fun writeSamples() {
            var eventTime: (Long) -> Long = timeline::ringUptimeElapsedNs
            if (direct) {
                for (path in listOf(IMU, PPG)) {
                    csv(path, listOf("ring_uptime_ms"), required = true) { row, cols ->
                        timeline.ringUptimeElapsedNs(number(row, cols[0]))
                    }
                }
            } else {
                var anchorUtc: Long? = null
                var anchorUptime = 0L
                csv(IMU, listOf("timestamp_unix_ms", "ring_uptime_ms"), required = true) { row, cols ->
                    val utc = number(row, cols[0])
                    if (anchorUtc == null) {
                        anchorUtc = utc
                        anchorUptime = number(row, cols[1])
                    }
                    timeline.ringElapsedNs(utc)
                }
                csv(PPG, listOf("timestamp_unix_ms"), required = true) { row, cols ->
                    timeline.ringElapsedNs(number(row, cols[0]))
                }
                // Uptime wraps at 2^32 ms; one capture is at most four hours.
                eventTime = { uptime -> timeline.ringElapsedNs(checkNotNull(anchorUtc) + (uptime - anchorUptime).toInt()) }
            }
            csv(ECG, listOf("frame_index", "sensor_est_ns"), required = true) { row, cols ->
                timeline.ecgElapsedNs(number(row, cols[0]), number(row, cols[1]))
            }
            if (timeline.accEpochs.isNotEmpty()) {
                csv(ACC, listOf("frame_index", "sensor_est_ns"), required = true) { row, cols ->
                    timeline.accElapsedNs(number(row, cols[0]), number(row, cols[1]))
                }
            }
            for (path in listOf(HR, RR)) {
                csv(path, listOf("rx_elapsed_ns")) { row, cols -> number(row, cols[0]) }
            }
            csv("ring/events.csv", listOf("ring_uptime_ms")) { row, cols ->
                eventTime(number(row, cols[0]))
            }
            csv("polar/polar_events.csv", listOf("elapsed_ns")) { row, cols -> number(row, cols[0]) }
        }

        fun writeMarkers() {
            val path = "markers.jsonl"
            val file = File(dir, path)
            if (!file.isFile) return
            require(file.canonicalFile == File(dir.canonicalFile, path)) { "会话标记路径无效" }
            var total = 0L
            var kept = 0L
            var nextStart = 0
            var lastLabel: String? = null
            var previous = Long.MIN_VALUE
            entry(path) { output ->
                file.forEachLine { line ->
                    val mark = JSONObject(line)
                    val ns = mark.getLong("phoneElapsedNs")
                    require(ns >= previous) { "会话标记时间乱序" }
                    previous = ns
                    // If a mark lands exactly at interval start it applies at entry. Repeated
                    // same-time marks keep their source order, with the last label taking effect.
                    while (nextStart < entryLabels.size && timeline.windows[nextStart].first < ns) {
                        entryLabels[nextStart++] = lastLabel
                    }
                    total++
                    lastLabel = mark.getString("label")
                    val index = timeline.windowIndex(ns)
                    if (index >= 0) {
                        mark.put("joint_interval_id", index + 1)
                        if (direct) mark.put("h10_event_est_ns", timeline.h10SensorNs(ns))
                        output.append(mark.toString()).append('\n')
                        kept++
                    }
                }
            }
            while (nextStart < entryLabels.size) entryLabels[nextStart++] = lastLabel
            recordCounts(path, total, kept)
        }

        fun writeMetadata(session: JSONObject) {
            val intervals = JSONArray()
            timeline.windows.forEachIndexed { index, window ->
                intervals.put(JSONObject().put("id", index + 1)
                    .put("start_phone_elapsed_ns", window.first).put("end_phone_elapsed_ns", window.last)
                    .put("start_session_ns", window.first - timeline.sessionElapsedNs)
                    .put("end_session_ns", window.last - timeline.sessionElapsedNs)
                    .put("label_at_start", entryLabels[index] ?: JSONObject.NULL)
                    .also { if (direct) it.put("start_h10_ns", timeline.h10SensorNs(window.first))
                        .put("end_h10_ns", timeline.h10SensorNs(window.last)) })
            }
            fun epochs(clocks: List<JointTimeline.PmdEpoch>) = JSONArray().apply {
                for (e in clocks) put(JSONObject().put("connection", e.connection).put("segment", e.segment)
                    .put("first_frame", e.firstFrame).put("last_frame", e.lastFrame)
                    .put("phone_minus_sensor_ns", e.offsetNs))
            }
            val hasAcc = timeline.accEpochs.isNotEmpty()
            val format = when {
                direct -> SessionArchive.DEVICE_FORMAT
                timeline.shake != null -> "joint-shake-v1"
                else -> "joint-overlap-v1"
            }
            val streams = JSONArray(listOf(IMU, PPG, ECG))
            val gaps = JSONObject().put("imu", timeline.imuGapNs).put("ppg", JointTimeline.PPG_GAP_NS)
                .put("ecg", JointTimeline.ECG_GAP_NS)
            val rates = JSONObject().put("ring_imu", timeline.imuRateHz).put("ppg", 25).put("ecg", 130)
            if (hasAcc) {
                streams.put(ACC)
                gaps.put("acc", JointTimeline.ACC_GAP_NS)
                rates.put("polar_acc", 200)
            }
            val report = JSONObject().put("format", format)
                .put("session", session.getString("session"))
                .put("source_start_phone_elapsed_ns", timeline.sessionElapsedNs)
                .put("required_streams", streams).put("sample_rates_hz", rates)
                .put("retained_duration_ns", duration).put("intervals", intervals)
                .put("ecg_epochs", epochs(timeline.epochs)).put("counts", counts)
                .put("max_contiguous_gap_ns", gaps)
                .put("time_basis", if (hasAcc)
                    "戒指按会话 UTC 锚点映射到手机单调时钟。每次 H10 连接中，ECG 与加速度共用两路包尾至手机接收的最小时差。固定延迟及漂移仍有不确定性。"
                    else "戒指按会话 UTC 锚点映射到手机单调时钟。每个 ECG 时钟段使用末样本至手机收包的最小时差。固定延迟及漂移仍有不确定性。")
                .put("window_policy", "保留 required_streams 中所有数据流连续覆盖的闭区间。joint_interval_id 从 1 开始。时长为各区间末减初之和。")
                .put("ppg_flags", "接触标志保留为原始数值；接触标志为 0 的样本也参与覆盖判断。")
                .put("hr_rr_time_basis", "HR/RR 按通知到达手机的时刻选取。RR 数值描述之前的心搏间期，个别间期可跨越裁剪边界。")
                .put("marker_policy", "标记文件仅含区间内的真实标记。label_at_start 是区间起点及之前最近一次标记，无标记时为 null。")
            if (timeline.sessionUtcMs > 0) report.put("source_start_utc_ms", timeline.sessionUtcMs)
            if (hasAcc) report.put("acc_epochs", epochs(timeline.accEpochs))
            timeline.shake?.let { fit ->
                report.put("shake_alignment", fit.toJson())
                    .put("shake_protocol", 1)
                    .put("time_basis", "Polar 两路使用同一设备时钟，通过原始包尾与手机接收时间的最小时差估算手机坐标。两次共同抖动估计戒指相对于 Polar 的偏移和线性漂移。跨设备分析使用 phone_elapsed_ns 或 source_session_elapsed_ns。戒指 timestamp_unix_ms 和 ring_uptime_ms 保留原始值。")
                    .put("window_policy", "保留首尾物理锚点以内、开头动作确认至请求结束之间的四流共同连续区间。请求结束时间为排他上界，首尾校准动作不进入运动数据。")
                    .put("reconnect_policy", "重连前后要求设备时间前进、各连接的最小包尾接收偏移相差不超过 5 ms。此项仅筛查疑似时钟跳变。")
                    .put("shake_open_prompt_ns", session.getLong("shakeOpenPromptNs"))
                    .put("shake_open_done_ns", session.getLong("shakeOpenDoneNs"))
                    .put("shake_close_requested_ns", session.optLong("shakeCloseRequestedNs", session.getLong("shakeClosePromptNs")))
                    .put("shake_close_prompt_ns", session.getLong("shakeClosePromptNs"))
                    .put("shake_close_done_ns", session.getLong("shakeCloseDoneNs"))
                session.optJSONArray("shakeReconnectWindows")?.let { windows ->
                    report.put("shake_reconnect_windows", windows)
                        .put("shake_reconnect_time_basis", "promptNs 和 doneNs 为手机单调时钟纳秒，标记重连提示显示至用户确认的区间。窗口内的共同样本保留，首尾拟合仍使用开场和结束动作。")
                }
            }
            timeline.deviceClock?.let { clock ->
                report.put("primary_time_column", "h10_time_ns")
                    .put("device_clock", clock.toJson())
                    .put("time_basis", "共同采样的主时钟为 H10 设备纳秒。ECG、ACC 的 h10_time_ns 等于 sensor_est_ns。戒指 IMU、PPG 和戒指事件按首尾共同动作，将展开后的 ring_uptime_ms 线性映射到同一 H10 时钟。")
                    .put("phone_time_basis", "手机单调时间用于预选动作窗口、裁剪按钮边界和会话标记；phone_elapsed_ns 为辅助坐标。UTC 仅为源记录信息。")
                    .put("hr_rr_time_basis", "h10_rx_est_ns 是 HR/RR 通知到达手机时对应的 H10 时钟估计。RR 表示此前的心搏间隔，可能跨越边界。")
                    .put("phone_event_time_basis", "markers.jsonl 和 polar/polar_events.csv 的 h10_event_est_ns 来自手机事件时间。")
                    .put("ring_start_hint_source", when {
                        liveRing -> "fast_get_request_and_reply"
                        session.has("ringStartRequestElapsedNs") -> "start_request_and_reply"
                        else -> "session_start_to_open_prompt"
                    })
                if (liveRing) report
                    .put("ring_imu_time_basis", "ring_uptime_ms 使用 IMU 包尾设备毫秒计数与 200 Hz 帧间距推算。")
                    .put("ring_ppg_time_basis", "ring_uptime_ms 使用 PPG 批次打包时的设备毫秒计数与 25 Hz 采样间距推算，包含采样到打包的未知延迟。")
                    .put("ring_ppg_flags_available", false)
            }
            entry(REPORT) { it.append(report.toString(2)).append('\n') }

            // Keep source time anchors for interpreting elapsed columns. The unmodified session
            // counters and diagnostics belong in a clearly scoped subobject.
            val manifest = JSONObject()
            for (key in listOf("session", "mode", "participant", "sport", "ring", "polar", "ringSessionId",
                    "time", "phoneStartElapsedNs", "ringImuHz", "polarAccHz", "shakeProtocol", "ringTransport")) {
                if (session.has(key)) manifest.put(key, session.get(key))
            }
            if (direct) manifest.put("alignmentClock", SessionArchive.DEVICE_CLOCK).put("primaryTimeColumn", "h10_time_ns")
            val source = JSONObject()
            for (key in listOf("phase", "elapsedSec", "endTime", "phoneStopElapsedNs", "minutes", "stopMode", "ringMinutes",
                    "imu", "ppg", "ecgSamples", "accSamples", "ringDurationMs", "ringComplete", "ringIssue",
                    "polarIssue", "polarGap", "ringReport", "stopReason")) {
                if (session.has(key)) source.put(key, session.get(key))
            }
            manifest.put("sourceSession", source).put("format", format).put("alignmentReport", REPORT)
                .put("imu", retained(IMU)).put("ppg", retained(PPG)).put("ecgSamples", retained(ECG))
                .put("hrRows", retained(HR)).put("rrIntervals", retained(RR))
                .put("jointIntervalCount", intervals.length()).put("elapsedSec", duration / 1_000_000_000.0)
            if (hasAcc) manifest.put("accSamples", retained(ACC))
            entry("session.json") { it.append(manifest.toString(2)).append('\n') }
        }
    }
}
