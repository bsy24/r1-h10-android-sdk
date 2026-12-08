package com.ringfitness.capture.demo

import android.content.Context
import android.os.SystemClock
import com.ringfitness.capture.CaptureFormat
import com.ringfitness.capture.R1CaptureClient
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class RingStatus(
    val active: Boolean,
    val sessionId: Long,
    val error: Int,
    val imu: Long,
    val ppg: Long
)

data class RingExport(val complete: Boolean, val message: String, val readable: Boolean = false,
                      val imu: Long? = null, val ppg: Long? = null, val durationMs: Long = 0,
                      val imuRateHz: Int? = null, val storageFull: Boolean = false)

internal data class RingStart(val id: Long, val minutes: Int, val utcMs: Long,
                              val requestElapsedNs: Long, val replyElapsedNs: Long,
                              val storageFull: Boolean = false)

// RFC4 START requires a reservation before recording and has no query for the
// current write budget. Retry only ENOSPC confirmed to precede allocation.
internal fun reserveRingSession(maxMinutes: Int, start: (Int) -> RingStart): RingStart {
    require(maxMinutes in 1..240) { "戒指返回的录制时限无效" }
    var minutes = maxMinutes
    while (true) {
        try {
            return start(minutes)
        } catch (e: R1CaptureClient.RingError) {
            if (e.code != -28 || minutes == 1) throw e
            // Use finer steps on small storage budgets to avoid unnecessarily
            // short reservations while bounding the number of BLE round trips.
            val step = when {
                minutes > 144 -> 16
                minutes > 80 -> 8
                minutes > 40 -> 4
                minutes > 16 -> 2
                else -> 1
            }
            minutes = ((minutes - 1) / step * step).coerceAtLeast(1)
        }
    }
}

/** An ENOSPC while writing the header can leave a closed, newly allocated recording. */
internal fun resolveFullStart(before: RingStatus, readStatus: () -> RingStatus, verifyOwner: (Long) -> Unit): Long? {
    try {
        val after = readStatus()
        if (after.sessionId == before.sessionId && !after.active && after.error == before.error) return null
        check(!after.active && after.error == -28 && after.sessionId > 0) { "戒指状态在启动过程中变化" }
        verifyOwner(after.sessionId)
        return after.sessionId
    } catch (e: Exception) {
        throw IllegalStateException("无法确认戒指是否已建立离线记录，已停止重发启动命令", e)
    }
}

/** Blocking RFC4 client. Call on a worker thread and close after each phase.
 * The directory passed to downloadSession belongs to one joint session. */
class RingBackend(context: Context, private val address: String) : AutoCloseable {
    private val app = context.applicationContext
    private val client = R1CaptureClient(app)
    private var verifiedSession: Pair<Long, Long>? = null

    fun connect() = client.connect(address)
    val imuRateHz: Int get() = client.imuRateHz

    fun status(): RingStatus {
        val packet = CaptureFormat.buffer(client.status())
        return RingStatus(
            active = packet.get(10).toInt() != 0,
            sessionId = packet.getInt(11).toLong() and 0xffffffffL,
            error = packet.getInt(19),
            imu = packet.getInt(23).toLong() and 0xffffffffL,
            ppg = packet.getInt(27).toLong() and 0xffffffffL
        )
    }

    fun start(minutes: Int, startUtcMs: Long): Long = client.start(minutes, startUtcMs)

    internal fun startManual(before: RingStatus, stopping: () -> Boolean): RingStart =
        reserveRingSession(client.maxDurationMinutes) { minutes ->
            check(!stopping()) { "开始命令前已结束本场采集" }
            val utc = System.currentTimeMillis()
            val requestNs = SystemClock.elapsedRealtimeNanos()
            try {
                val id = start(minutes, utc)
                RingStart(id, minutes, utc, requestNs, SystemClock.elapsedRealtimeNanos())
            } catch (e: R1CaptureClient.RingError) {
                if (e.code != -28) throw e
                val replyNs = SystemClock.elapsedRealtimeNanos()
                val id = resolveFullStart(before, ::status) { verifySession(it, utc..utc) } ?: throw e
                RingStart(id, minutes, utc, requestNs, replyNs, storageFull = true)
            }
        }

    // The catalog includes the currently active entry as well as closed entries.
    // A restored or reflashed ring can reuse an ID after its catalog was reset.
    fun verifySession(id: Long, startWindow: LongRange): Long {
        val entry = client.list().singleOrNull { it.id == id && it.mode == 7 && it.utc in startWindow }
            ?: error("戒指目录中的编号与启动时间未同时匹配，本场操作已停止")
        verifiedSession = id to entry.utc
        return entry.utc
    }

    // RFC4 STOP has no ID argument. The coordinator must compare the current
    // live status to its persisted session ID immediately before calling stop.
    fun stop() = client.stop()

    fun downloadSession(id: Long, directory: File, onProgress: (Long, Long) -> Unit): RingExport {
        val session = client.list().singleOrNull { it.id == id && it.mode == 7 }
            ?: error("戒指上未找到采集会话 $id")
        verifiedSession?.let { check(it.first == id && it.second == session.utc) { "戒指会话身份已变化" } }
        check(session.status != 0) { "戒指会话 $id 仍在记录，请先结束采集" }
        check(session.bytes > 0) { "戒指会话 $id 的数据长度为零" }
        val transferDir = File(app.filesDir, "ring-transfers")
        // The SDK resumes a partial only when addresses, IDs, anchor times,
        // and expected lengths all match. Its staging files stay private.
        val download = client.download(session, transferDir, onProgress)
        check(directory.isDirectory || directory.mkdirs()) { "无法创建戒指导出目录" }
        val raw = File(directory, "ring.rfc4")
        publishCopy(download, raw)
        val staged = Files.createTempDirectory(app.cacheDir.toPath(), "rfc4-").toFile()
        try {
            val tables = listOf("imu.csv", "ppg.csv", "events.csv").map { File(staged, it) }
            var parseIssue: String? = null
            val result = try {
                tables[0].bufferedWriter().use { imu ->
                    tables[1].bufferedWriter().use { ppg ->
                        tables[2].bufferedWriter().use { events ->
                            CaptureFormat.export(raw, imu, ppg, events)
                        }
                    }
                }
            } catch (e: RuntimeException) {
                parseIssue = e.message ?: e.javaClass.simpleName
                null
            }
            val complete = session.status == 1 && result != null && result.status == 1 &&
                result.error == 0 && result.drops == 0L && result.gapEvents == 0 && result.missingRecords == 0L &&
                result.imu > 0 && result.ppg > 0 && result.reportedImu == result.imu && result.reportedPpg == result.ppg
            val storageFull = session.status == 3 || result?.status == 3 || result?.error == -28
            val message = when {
                storageFull -> "R1 会话 $id 因戒指存储已满停录。已保留下载的原始文件。" +
                    (if (result != null) "已读出 IMU ${result.imu} 帧、PPG ${result.ppg} 点。" else "文件校验未通过（$parseIssue）。")
                parseIssue != null -> "R1 会话 $id 文件校验失败（$parseIssue），已保留原始数据和报告"
                result?.error == -122 -> "R1 会话 $id 已停录：单条记录超出戒指存储缓冲（-122）。已从文件读出 IMU ${result.imu} 帧、PPG ${result.ppg} 点。"
                result != null && result.missingRecords > 0 -> "R1 会话 $id 缺 ${result.missingRecords} 条记录。已从文件读出 IMU ${result.imu} 帧、PPG ${result.ppg} 点。"
                !complete -> "R1 会话 $id 数据不完整，状态 ${session.status}/${result?.status}，错误 ${result?.error}，丢样 ${result?.drops}，间断事件 ${result?.gapEvents}；已保留可验证的数据"
                else -> "R1 会话 $id 已导出，IMU ${result!!.imu} 帧，绿光 ${result.ppg} 点"
            }
            val report = File(staged, "validation.txt")
            report.writeText(listOf(
                message, "file=ring.rfc4", "device=$address", "session_id=$id",
                "session_start_unix_ms=${session.utc}", "catalog_duration_ms=${session.duration}",
                "catalog_status=${session.status}", "storage_full=$storageFull", "bytes=${raw.length()}",
                "accepted_as_complete=$complete", "format_error=${parseIssue ?: "none"}",
                "missing_records=${result?.missingRecords ?: "unknown"}",
                "imu_rate_hz=${result?.imuRateHz ?: "unknown"}",
                "decoded_imu=${result?.imu ?: "unknown"}", "decoded_ppg=${result?.ppg ?: "unknown"}",
                "trailer_imu=${result?.reportedImu ?: "unknown"}", "trailer_ppg=${result?.reportedPpg ?: "unknown"}",
                "decoded=${result ?: "unavailable"}",
                "时间来自戒指 MCU 的会话锚点和驱动样本时间。完整标记仅表示固件与文件检查通过。"
            ).joinToString("\n", postfix = "\n"))
            for (table in tables) {
                val target = File(directory, table.name)
                if (result != null) publishCopy(table, target) else Files.deleteIfExists(target.toPath())
            }
            publishCopy(report, File(directory, report.name))
            if (parseIssue != null) {
                // Keep the exported original; a retry should re-read the
                // device instead of reusing an already-invalid local transfer.
                download.delete()
            }
            return RingExport(complete, message, result != null, result?.imu, result?.ppg, session.duration, result?.imuRateHz, storageFull)
        } finally {
            staged.listFiles()?.forEach { it.delete() }
            staged.delete()
        }
    }

    private fun publishCopy(source: File, target: File) {
        val temp = File.createTempFile(".rfc4-", ".tmp", target.parentFile)
        try {
            temp.outputStream().use { out ->
                source.inputStream().use { input -> input.copyTo(out) }
                out.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    override fun close() = client.close()
}
