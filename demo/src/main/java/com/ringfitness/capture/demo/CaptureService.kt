package com.ringfitness.capture.demo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.ringfitness.capture.R1CaptureClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** A repeated status snapshot must not make a stalled stream look fresh to the shake guide. */
internal class JointSampleProgress {
    private class Stream {
        var count = 0L
        var lastAt = 0L
        var current = false
        fun observe(value: Long, now: Long) {
            if (value > count) {
                count = value
                lastAt = now
                current = true
            }
        }
        fun fresh(now: Long, maxAge: Long) = current && now - lastAt in 0L until maxAge
    }

    private val imu = Stream()
    private val ppg = Stream()
    private val ecg = Stream()
    private val acc = Stream()
    val observedEcg get() = ecg.count > 0L
    val lastEcgAt get() = ecg.lastAt
    fun polarFresh(now: Long) = ecg.fresh(now, 4_000L) && acc.fresh(now, 4_000L)

    // Preserve the counters so a fast reconnect cannot reuse pre-outage samples.
    fun invalidate(device: String) {
        when (device) {
            "ring" -> { imu.current = false; ppg.current = false }
            "polar" -> { ecg.current = false; acc.current = false }
        }
    }

    fun ring(imuSamples: Long, ppgSamples: Long, now: Long) {
        imu.observe(imuSamples, now)
        ppg.observe(ppgSamples, now)
    }
    fun polar(ecgSamples: Long, accSamples: Long, now: Long) {
        ecg.observe(ecgSamples, now)
        acc.observe(accSamples, now)
    }
    fun ringFresh(now: Long, liveRing: Boolean): Boolean {
        // Offline status is polled up to 15 seconds apart; online samples arrive continuously.
        val ringMaxAge = if (liveRing) 4_000L else 20_000L
        return imu.fresh(now, ringMaxAge) && ppg.fresh(now, ringMaxAge)
    }
    fun ready(now: Long, liveRing: Boolean) = ringFresh(now, liveRing) && polarFresh(now)
}

/** Only a previously usable device can be lost. Failed retries are part of the same outage. */
internal enum class CaptureLinkChange { LOST, RESTORED }

internal fun recordCaptureLink(data: JSONObject, device: String, available: Boolean, nowNs: Long): CaptureLinkChange? {
    val seen = device + "SeenOnline"
    val down = device + "Disconnected"
    if (available) {
        data.put(seen, true)
        if (!data.optBoolean(down)) return null
        data.put(down, false).put(device + "LastRestoredElapsedNs", nowNs)
        return CaptureLinkChange.RESTORED
    }
    if (!data.optBoolean(seen) || data.optBoolean(down)) return null
    val count = device + "DisconnectCount"
    data.put(down, true).put(count, data.optInt(count) + 1).put(device + "LastLostElapsedNs", nowNs)
    return CaptureLinkChange.LOST
}

private fun missingCaptureLink(data: JSONObject): Boolean =
    data.optBoolean("ringDisconnected") || data.optBoolean("polarDisconnected") ||
        data.optBoolean("ringStartFailed") || data.optBoolean("polarStartFailed") || data.optBoolean("ringEnded")

internal fun shouldArchiveInterruptedUnpaired(data: JSONObject): Boolean =
    data.optBoolean("manualStopDuringOutage") && data.optInt("shakeProtocol") == 1 &&
        (data.optLong("shakeOpenDoneNs") <= 0L || data.optLong("shakeCloseDoneNs") <= 0L) &&
        (listOf("imu", "ppg", "ecgSamples", "accSamples").any { data.optLong(it) > 0L } ||
            data.optBoolean("polarSawHr") || data.optBoolean("polarSawRr"))

/** RFC4 STATUS describes autonomous recording even if the phone was absent when writing stopped. */
internal fun recordOfflineRingEnd(data: JSONObject, status: RingStatus, early: Boolean): String? {
    val ours = status.sessionId == data.optLong("ringSessionId", -1)
    if (ours && status.active && status.error == 0) return null
    val issue = when {
        !ours -> "戒指已离开本场会话"
        status.error == -28 -> "戒指离线存储已满，结束本场后可下载已记录的数据"
        status.error == -122 -> "戒指已停录：单条记录超出戒指存储缓冲（-122）"
        status.error != 0 -> "戒指采样已停止或发生错误（${status.error}）"
        early -> "戒指在固件录制上限前停止采样"
        else -> "戒指已达到本场离线录制时限，结束本场后可下载记录"
    }
    data.put("ringEnded", true).put("ringEndedEarly", early || !ours || status.error != 0)
        .put("ringRecording", false).put("ringIssue", issue)
    if (ours) data.put("ringStopError", status.error).put("ringStorageFull", status.error == -28)
    return issue
}

/** Persist measured settings, counts, and the ring clock probe from the same recording. */
internal fun recordLiveRingSnapshot(data: JSONObject, s: RingLiveImuSnapshot, withPpg: Boolean) {
    data.put("imu", maxOf(data.optLong("imu"), s.samples))
        .put("ringLiveGaps", maxOf(data.optLong("ringLiveGaps"), s.gaps))
    if (s.verified) data.put("ringImuHz", 200)
    if (s.clockDiscontinuity) data.put("ringClockDiscontinuity", true)
    if (withPpg) {
        data.put("ppg", maxOf(data.optLong("ppg"), s.ppgSamples))
            .put("ringLivePpgGaps", maxOf(data.optLong("ringLivePpgGaps"), s.ppgGaps))
        if (s.verified) data.put("ringPpgHz", 25)
        if (!data.has("ringStartUptimeMs") && s.ringStartRequestElapsedNs > 0L &&
            s.ringStartReplyElapsedNs >= s.ringStartRequestElapsedNs) {
            data.put("ringStartUptimeMs", s.ringStartUptimeMs)
                .put("ringStartRequestElapsedNs", s.ringStartRequestElapsedNs)
                .put("ringStartReplyElapsedNs", s.ringStartReplyElapsedNs)
        }
    }
}

internal fun finishLiveRingSnapshot(data: JSONObject, s: RingLiveImuSnapshot?, withPpg: Boolean) {
    if (s == null) {
        if (data.optString("ringIssue").isBlank()) data.put("ringIssue", "本场在收到戒指在线数据前结束")
        data.put("ringComplete", false)
        return
    }
    recordLiveRingSnapshot(data, s, withPpg)
    data.put("ringReadable", s.samples > 0L || s.ppgSamples > 0L)
    val issue = s.issue ?: data.optString("ringIssue").takeIf { it.isNotBlank() } ?: when {
        withPpg && (!s.verified || s.samples == 0L || s.ppgSamples == 0L) -> "本场未收齐已确认的 200 Hz IMU 和 25 Hz PPG 数据"
        !s.verified || s.samples == 0L -> "本场未收到已确认的 200 Hz 六轴样本"
        s.gaps > 0L || s.ppgGaps > 0L || data.optInt("ringDisconnectCount") > 0 -> "推流期间存在数据缺口，已保留收到的样本"
        else -> ""
    }
    data.put("ringIssue", issue).put("ringComplete", issue.isEmpty())
}

class CaptureService : Service() {
    private class RingRateMismatch(message: String) : Exception(message)
    companion object {
        private const val CHANNEL = "capture-progress"
        private const val NOTICE = 7319
        @Volatile private var published: String? = null
        @Volatile private var activeId: String? = null

        @JvmStatic fun state(context: Context): JSONObject {
            val result = published?.let { JSONObject(it) } ?: SessionArchive.last(context)
            result.put("history", SessionArchive.history(context, activeId))
            if (!result.has("wave")) result.put("wave", JSONArray())
            return result
        }
    }

    private class Run(val dir: File, val data: JSONObject) {
        val id = dir.name
        val hasRing = data.getString("mode") != "h10"
        val hasPolar = data.getString("mode") != "ring"
        val withLivePpg = data.optString("ringTransport") == SessionArchive.LIVE_IMU_PPG
        val isLiveImu = withLivePpg || data.optString("ringTransport") == SessionArchive.LIVE_IMU
        @Volatile var liveImu: RingLiveImuRecorder? = null
        val ringAddress = data.getString("ring")
        val guide = if (data.optInt("shakeProtocol") == 1) JointShakeGuide() else null
        val ringTargetHz = data.optInt("ringTargetHz", 200)
        val started = SystemClock.elapsedRealtime()
        @Volatile var stopping = false
        // Only the ring worker uses the GATT connection. A separate file makes the
        // confirmed ownership survive process death before the next checkpoint.
        var ringClient: RingBackend? = null
        var polling = false
        var lastPoll = started
        var ringStarted = started
        var ringEarliestEnd = 0L
        var ringLimitWarned = false
        val progress = JointSampleProgress()
        var checkpoint = started
        var polar: PolarRecorder? = null
        @Volatile var finalPolar: PolarSnapshot? = null
        var alerts: CaptureDisconnectAlerts? = null
    }

    private val control = Executors.newSingleThreadScheduledExecutor()
    private val bluetooth = Executors.newSingleThreadExecutor()
    private val polarStartup = Executors.newSingleThreadExecutor()
    private var current: Run? = null
    private var standalone = false
    private var latestCommand = 0
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        requireNotNull(getSystemService(NotificationManager::class.java)).createNotificationChannel(
            NotificationChannel(CHANNEL, "蓝牙采集", NotificationManager.IMPORTANCE_LOW)
        )
        control.execute { safely { SessionArchive.finishPendingDeletes(this) } }
        control.scheduleWithFixedDelay({ safely { tick() } }, 1, 1, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (intent?.action in setOf("capture.start", "capture.recover", "capture.probe"))
                startForeground(NOTICE, notification("采集服务已启动"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            val data = SessionArchive.last(this).put("message", "无法启动后台蓝牙服务：${reason(e)}")
            if (data.optString("session").isEmpty()) data.put("phase", "error")
            publish(data); stopSelf(startId)
            return START_NOT_STICKY
        }
        post {
            latestCommand = startId
            try {
                when (intent?.action) {
                    "capture.start" -> start(intent)
                    "capture.stop" -> current?.let { run ->
                        if (run.guide == null) {
                            if (intent.getStringExtra("session").isNullOrBlank() || currentCommand(run, intent)) stop(run, "手动结束")
                        } else if (currentCommand(run, intent)) {
                            if (run.guide.exercising && !outageAtStop(run)) requestClosing(run, commandNs(intent))
                            else if (run.guide.stage != "finishing") stop(run, "用户手动结束，未完成双端抖动")
                        }
                    }
                    "capture.shakeShown", "capture.shakeDone", "capture.shakeRetry", "capture.shakeSkip",
                    "capture.shakeAbort" -> current?.let { shakeCommand(it, intent) }
                    "capture.mark" -> mark(intent.getStringExtra("label").orEmpty())
                    "capture.probe" -> probe(intent.getStringExtra("ring").orEmpty())
                    "capture.export", "capture.exportRaw", "capture.exportDeviceClock", "capture.recover" -> archiveAction(intent)
                    "capture.upload" -> {
                        check(current == null && !standalone) { "请等待当前采集或文件操作完成" }
                        val id = intent.getStringExtra("session").orEmpty()
                        val data = SessionArchive.interrupted(SessionArchive.read(SessionArchive.directory(this, id)))
                        check(data.optString("session") == id && data.optString("phase") in setOf("complete", "partial")) {
                            "请选择已经结束的采集记录"
                        }
                        CloudUploads.enqueue(this, id, retryUnpaired = true)
                        publish(SessionArchive.last(this).put("message", CloudUploads.status(this, id).getString("message")))
                    }
                    "capture.cancelUpload" -> {
                        CloudUploads.cancel(this, intent.getStringExtra("session").orEmpty())
                        if (current == null && !standalone) {
                            publish(SessionArchive.last(this).put("message", "已取消本场记录的排队上传"))
                        }
                    }
                    "capture.delete" -> {
                        check(current == null && !standalone) { "请等待当前采集或文件操作完成" }
                        val id = intent.getStringExtra("session").orEmpty()
                        checkUploadIdle(id)
                        val complete = SessionArchive.delete(this, id)
                        CloudUploads.forget(this, id)
                        val message = if (complete) "已删除本机记录" else "已移除记录，文件将在下次打开采集服务时清理"
                        publish(SessionArchive.last(this).put("message", message))
                    }
                }
            } catch (e: Exception) {
                tell(reason(e))
            } finally {
                finishIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        check(current == null && !standalone) { "已有采集或文件操作正在进行" }
        val mode = intent.getStringExtra("mode") ?: "both"
        require(mode in listOf("ring", "h10", "both")) { "设备模式无效" }
        val ring = intent.getStringExtra("ring").orEmpty().trim().uppercase()
        val polar = intent.getStringExtra("polar").orEmpty().trim().uppercase()
        if (mode != "h10") require(BluetoothAdapter.checkBluetoothAddress(ring)) { "戒指地址无效" }
        if (mode != "ring") require(BluetoothAdapter.checkBluetoothAddress(polar)) { "H10 地址无效" }
        val ringTargetHz = intent.getIntExtra("ringTargetHz", 200)
        require(ringTargetHz == 200 || ringTargetHz == 50 || (mode == "ring" && ringTargetHz == 100)) { "本模式不支持所选戒指采样率" }
        val transport = SessionArchive.ringTransportFor(mode, ringTargetHz, intent.getStringExtra("ringTransport") ?: "offline")
        val now = System.currentTimeMillis()
        val dir = SessionArchive.directory(this, SessionArchive.newId(now))
        check(dir.mkdirs()) { "无法建立会话目录" }
        val data = SessionArchive.blank().apply {
            put("session", dir.name); put("sessionPath", dir.absolutePath); put("time", now)
            put("mode", mode); put("ring", ring); put("polar", polar); put("stopMode", "manual")
            if (transport != "offline") put("ringTransport", transport)
            if (mode == "both") {
                put("shakeProtocol", 1); put("shakeStage", "waiting")
                put("alignmentClock", SessionArchive.DEVICE_CLOCK)
                put("uploadUnpairedRaw", true)
            }
            if (mode != "h10") put("ringTargetHz", ringTargetHz)
            if (mode != "ring") {
                put("polarEcgHz", 130); put("polarAccHz", 200); put("accSamples", 0)
            }
            put("participant", intent.getStringExtra("participant").orEmpty().trim())
            put("sport", intent.getStringExtra("sport").orEmpty().trim())
            put("phase", "starting"); put("message", "正在连接所选设备")
            put("polarGap", false); put("polarSawHr", false); put("polarSawRr", false); put("ringComplete", false)
        }
        val run = Run(dir, data)
        data.put("phoneStartElapsedNs", SystemClock.elapsedRealtimeNanos())
        SessionArchive.save(this, data, true)
        current = run; activeId = run.id; publish(data)
        hold()
        if (run.hasPolar) {
            try {
                val polarDir = File(dir, "polar").apply { check(mkdirs()) }
                val recorder = PolarRecorder(applicationContext, polar, polarDir) { s ->
                    run.finalPolar = s
                    post { onPolar(run, s) }
                }
                run.polar = recorder
                polarStartup.execute {
                    try { recorder.start() } catch (e: Exception) {
                        post {
                            if (current === run && !run.stopping) {
                                data.put("polarIssue", reason(e)).put("polarGap", true).put("polarStartFailed", true)
                                checkpoint(run, true)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                data.put("polarIssue", reason(e)).put("polarGap", true).put("polarStartFailed", true)
            }
        }
        if (run.isLiveImu) startLiveImu(run) else if (run.hasRing) startRing(run)
        if (run.hasPolar && run.polar == null) checkpoint(run, true)
    }

    private fun reportLink(run: Run, device: String, available: Boolean) {
        if (!available) run.progress.invalidate(device)
        val change = recordCaptureLink(run.data, device, available, SystemClock.elapsedRealtimeNanos()) ?: return
        if (change == CaptureLinkChange.LOST) {
            val alerts = run.alerts ?: CaptureDisconnectAlerts(applicationContext).also { run.alerts = it }
            alerts.lost(device)
            run.guide?.let { guide ->
                if (guide.stage == "reconnect") {
                    run.data.put("message", "正在采集")
                    notifyUser("设备已断连，等待恢复采样")
                }
                guide.linkLost()
                syncGuide(run)
                return
            }
        } else run.alerts?.restored(device)
        checkpoint(run, true)
    }

    private fun onPolar(run: Run, s: PolarSnapshot) {
        if (current !== run || run.stopping) return
        val d = run.data
        val now = SystemClock.elapsedRealtime()
        run.progress.polar(s.ecgSamples, s.accSamples, now)
        if (run.progress.observedEcg && d.optBoolean("polarConnected") && !s.connected) {
            d.put("polarGap", true)
            d.put("polarGapReason", s.issue ?: "H10 的 ECG 数据流中断")
        }
        val recovered = d.optBoolean("polarDisconnected") || d.optBoolean("polarStartFailed")
        if (!s.issue.isNullOrBlank()) {
            d.put("polarIssue", s.issue).put("polarGap", true)
            if (!s.connected && !d.optBoolean("polarSeenOnline")) d.put("polarStartFailed", true)
        } else if (s.connected && recovered) d.put("polarIssue", "")
        d.put("polarConnected", s.connected)
        d.put("ecgSamples", s.ecgSamples); d.put("hr", s.hr ?: JSONObject.NULL)
        d.put("accSamples", s.accSamples)
        d.put("rrMs", s.rrMs ?: JSONObject.NULL); d.put("wave", JSONArray(s.wave))
        if (s.hr != null) d.put("polarSawHr", true)
        if (s.rrMs != null) d.put("polarSawRr", true)
        if (!s.connected) reportLink(run, "polar", false)
        else if (run.progress.polarFresh(now)) {
            d.remove("polarStartFailed")
            reportLink(run, "polar", true)
        }
        if (s.connected && run.progress.observedEcg) started(run)
        publish(d)
    }

    private fun started(run: Run) {
        run.guide?.let { guide ->
            if (!readyToShake(run)) return
            if (guide.readyForOpening()) {
                syncGuide(run)
                notifyUser("两台设备均已开始记录，请打开采集台完成起始抖动")
            } else if (guide.readyForReconnect()) {
                run.data.put("message", "设备已恢复采样，请完成重连抖动")
                syncGuide(run)
                run.alerts?.remindShake()
                notifyUser("两台设备已恢复采样，请打开采集台完成重连抖动")
            }
            return
        }
        if (run.data.optString("phase") != "starting") return
        run.data.put("phase", "recording").put("message", "正在采集")
        checkpoint(run, true)
        notifyUser("正在采集，锁屏后继续记录")
    }

    private fun startRing(run: Run) {
        bluetooth.execute {
            try {
                val client = connectRing(run)
                val rate = client.imuRateHz
                val requestedRate = run.ringTargetHz
                if (rate != requestedRate) {
                    throw RingRateMismatch("戒指固件为 ${rate} Hz，本场要求 ${requestedRate} Hz。请更换固件，或在采集设置中选择实际档位。")
                }
                val before = client.status()
                check(!before.active) { "戒指已有会话 ${before.sessionId}，未接管该记录" }
                val start = client.startManual(before) { run.stopping }
                saveOwnership(run, start.id, start.utcMs, start.utcMs)
                post {
                    if (current === run) {
                        run.ringStarted = start.replyElapsedNs / 1_000_000L
                        run.ringEarliestEnd = start.requestElapsedNs / 1_000_000L + start.minutes * 60_000L
                        run.lastPoll = run.ringStarted
                        run.data.put("ringSessionId", start.id).put("ringConnected", true).put("ringRecording", true)
                            .put("ringImuHz", rate).put("ringMinutes", start.minutes)
                            .put("ringStartRequestElapsedNs", start.requestElapsedNs)
                            .put("ringStartReplyElapsedNs", start.replyElapsedNs)
                        if (start.storageFull) {
                            val ended = RingStatus(active = false, sessionId = start.id, error = -28, imu = 0, ppg = 0)
                            val issue = checkNotNull(recordOfflineRingEnd(run.data, ended, early = true))
                            if (!run.stopping) {
                                run.data.put("message", issue)
                                notifyUser(issue)
                            }
                        } else if (!run.stopping) {
                            reportLink(run, "ring", true)
                            started(run)
                        }
                        checkpoint(run, true)
                    }
                }
            } catch (e: Exception) {
                disconnect(run)
                post {
                    if (current === run) {
                        val noSpace = e is R1CaptureClient.RingError && e.code == -28
                        val issue = if (noSpace) "戒指可用空间不足以开始最短的 1 分钟录制。" else reason(e)
                        run.data.put("ringIssue", issue).put("ringConnected", false).put("ringStartFailed", true)
                        checkpoint(run, true)
                    }
                }
            }
        }
    }

    private fun startLiveImu(run: Run) {
        bluetooth.execute {
            if (run.stopping) return@execute
            try {
                val recorder = RingLiveImuRecorder(applicationContext, run.ringAddress, File(run.dir, "ring"), withPpg = run.withLivePpg) { s ->
                    post { onLiveImu(run, s) }
                }
                run.liveImu = recorder
                recorder.start()
            } catch (e: Exception) {
                post {
                    if (current === run && !run.stopping) {
                        run.data.put("ringIssue", reason(e)).put("ringStartFailed", true)
                        checkpoint(run, true)
                    }
                }
            }
        }
    }

    private fun onLiveImu(run: Run, s: RingLiveImuSnapshot) {
        if (current !== run || run.stopping) return
        val d = run.data
        val firstVerified = s.verified && !d.has("ringImuHz")
        recordLiveRingSnapshot(d, s, run.withLivePpg)
        val now = SystemClock.elapsedRealtime()
        run.progress.ring(s.samples, s.ppgSamples, now)
        d.put("ringConnected", s.connected).put("ringRecording", s.connected && s.verified)
        if (!s.connected || s.issue != null) {
            if (s.issue != null) {
                d.put("ringIssue", s.issue)
                if (!d.optBoolean("ringSeenOnline")) d.put("ringStartFailed", true)
            }
            reportLink(run, "ring", false)
        } else if (s.verified && s.samples > 0L && (!run.withLivePpg || run.progress.ringFresh(now, liveRing = true))) {
            d.remove("ringStartFailed")
            d.put("ringIssue", "")
            reportLink(run, "ring", true)
            if (firstVerified) checkpoint(run, true)
            started(run)
        }
        publish(d)
    }

    private fun finishLiveImu(run: Run) {
        bluetooth.execute {
            val result = runCatching { run.liveImu?.stop() }
            post {
                if (current !== run) return@post
                result.onSuccess { finishLiveRingSnapshot(run.data, it, run.withLivePpg) }
                    .onFailure { run.data.put("ringIssue", reason(it)).put("ringComplete", false) }
                finish(run)
            }
        }
    }

    private fun connectRing(run: Run): RingBackend {
        run.ringClient?.let { return it }
        var failure: Exception? = null
        repeat(2) {
            val ring = RingBackend(applicationContext, run.ringAddress)
            try {
                ring.connect(); run.ringClient = ring
                return ring
            } catch (e: Exception) {
                runCatching { ring.close() }
                if (Thread.currentThread().isInterrupted) throw e
                failure = e
            }
        }
        throw checkNotNull(failure)
    }

    private fun disconnect(run: Run) {
        runCatching { run.ringClient?.close() }
        run.ringClient = null
    }

    private fun saveOwnership(run: Run, id: Long, earliest: Long, latest: Long) {
        SessionArchive.atomicWrite(File(run.dir, "ring-owner.json"), JSONObject()
            .put("address", run.ringAddress).put("sessionId", id)
            .put("earliestUtc", earliest).put("latestUtc", latest).toString())
    }

    private fun ownership(run: Run): JSONObject? {
        val file = File(run.dir, "ring-owner.json")
        if (!file.isFile) return null
        val record = JSONObject(file.readText())
        check(record.getString("address") == run.ringAddress) { "已记录的戒指地址不符" }
        return record
    }

    private fun readyToShake(run: Run): Boolean {
        val d = run.data
        return !missingCaptureLink(d) && d.optBoolean("ringRecording") && d.optBoolean("ringConnected") && d.optBoolean("polarConnected") &&
            run.progress.ready(SystemClock.elapsedRealtime(), run.isLiveImu)
    }

    private fun currentCommand(run: Run, intent: Intent) = !run.stopping && intent.getStringExtra("session") == run.id
    private fun commandNs(intent: Intent) = intent.getLongExtra("uiElapsedNs", 0L)

    private fun syncGuide(run: Run) {
        val g = run.guide ?: return
        run.data.apply {
            put("shakeStage", g.stage); put("shakeAttempt", g.attempt)
            put("shakeOpenPromptNs", g.openPrompt); put("shakeOpenDoneNs", g.openDone)
            put("shakeReconnectPromptNs", g.reconnectPrompt)
            put("shakeCloseRequestedNs", g.closeRequested); put("shakeClosePromptNs", g.closePrompt); put("shakeCloseDoneNs", g.closeDone)
            put("shakeReady", readyToShake(run)); put("shakeExpired", g.expired(SystemClock.elapsedRealtimeNanos()))
            put("shakeCanConfirm", g.canConfirm(SystemClock.elapsedRealtimeNanos()))
        }
        checkpoint(run, true)
    }

    private fun requestClosing(run: Run, now: Long) {
        if (run.guide?.requestClose(now) != true) return
        run.data.put("message", "正在等待结束抖动")
        syncGuide(run)
        notifyUser("运动记录即将结束，请打开采集台完成结束抖动")
    }

    private fun shakeCommand(run: Run, intent: Intent) {
        val g = run.guide ?: return
        if (!currentCommand(run, intent)) return
        val step = intent.getStringExtra("step").orEmpty()
        val attempt = intent.getIntExtra("attempt", -1)
        if (g.stage != step || g.attempt != attempt) return
        if (intent.action == "capture.shakeAbort") {
            if (step in setOf("waiting", "opening", "closing")) stop(run, "用户结束了未完成双端抖动的记录")
            return
        }
        if (!g.current(step, attempt)) return
        val now = commandNs(intent)
        when (intent.action) {
            "capture.shakeShown" -> if (readyToShake(run) && g.shown(now)) syncGuide(run)
            "capture.shakeRetry" -> if (g.retry()) syncGuide(run)
            "capture.shakeSkip", "capture.shakeDone" -> {
                if (intent.action == "capture.shakeSkip") {
                    if (!g.skipReconnect()) return
                } else {
                    val prompt = g.prompt
                    if (!readyToShake(run) || !g.confirm(now)) return
                    if (step == "reconnect") {
                        val windows = run.data.optJSONArray("shakeReconnectWindows") ?: JSONArray()
                        windows.put(JSONObject().put("promptNs", prompt).put("doneNs", now)
                            .put("ringDisconnectCount", run.data.optInt("ringDisconnectCount"))
                            .put("polarDisconnectCount", run.data.optInt("polarDisconnectCount")))
                        run.data.put("shakeReconnectWindows", windows)
                    }
                }
                if (g.stage == "active") {
                    run.data.put("phase", "recording").put("message", "正在采集")
                    notifyUser("正在采集，锁屏后继续记录")
                } else {
                    run.data.put("message", "正在收齐末尾数据")
                }
                syncGuide(run)
            }
        }
    }

    private fun tick() {
        val run = current ?: return
        if (run.stopping) return
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - run.started
        val ns = SystemClock.elapsedRealtimeNanos()
        val g = run.guide
        val exercise = g?.exerciseElapsedMs(ns) ?: elapsed
        run.data.put("elapsedSec", exercise / 1000L)
        if (run.isLiveImu) {
            // Poll the recorder's silence watchdog. Its connection and sample callbacks
            // are already ordered; re-publishing snapshots here could reorder a loss/recovery.
            run.liveImu?.snapshot()
        } else if (!run.ringLimitWarned && run.ringEarliestEnd > 0L && !run.data.optBoolean("ringEnded") &&
            now >= run.ringEarliestEnd - JointShakeGuide.CLOSING_WARNING_MS) {
            run.ringLimitWarned = true
            notifyUser("戒指即将达到本场离线录制时限，会话将等待手动结束")
        }
        if (g != null) {
            if (g.closeDone > 0L && ns - g.closeDone >= JointShakeGuide.STOP_TAIL_NS) { stop(run, "已确认结束抖动"); return }
            if (g.prompting && !readyToShake(run) && g.retry()) syncGuide(run)
            run.data.put("shakeReady", readyToShake(run)).put("shakeExpired", g.expired(ns)).put("shakeCanConfirm", g.canConfirm(ns))
        }
        if (run.hasPolar && now - maxOf(run.started, run.progress.lastEcgAt) >= 15_000L) {
            val msg = if (run.progress.observedEcg) "H10 连续 15 秒没有新增 ECG" else "开始后 15 秒仍未收到 ECG"
            run.data.put("polarGap", true).put("polarGapReason", msg)
            run.data.put("polarIssue", msg).put("polarConnected", false)
            if (!run.data.optBoolean("polarSeenOnline")) run.data.put("polarStartFailed", true)
            reportLink(run, "polar", false)
        }
        val interval = if (now - run.ringStarted <= 15_000L || g?.prompting == true || g?.stage == "waiting") 3_000L else 15_000L
        if (run.hasRing && run.data.has("ringSessionId") && !run.data.optBoolean("ringEnded") &&
            !run.polling && now - run.lastPoll >= interval) {
            run.polling = true; run.lastPoll = now
            bluetooth.execute {
                val result = runCatching { connectRing(run).status() }
                if (result.isFailure) disconnect(run)
                post {
                    run.polling = false
                    if (current === run && !run.stopping) {
                        result.onSuccess { st ->
                            val ours = st.sessionId == run.data.optLong("ringSessionId", -1)
                            run.data.put("ringConnected", true).put("ringRecording", ours && st.active && st.error == 0)
                            reportLink(run, "ring", true)
                            if (ours) {
                                run.progress.ring(st.imu, st.ppg, SystemClock.elapsedRealtime())
                                run.data.put("imu", st.imu).put("ppg", st.ppg)
                                if (g != null && st.active && st.error == 0) started(run)
                            }
                            val early = SystemClock.elapsedRealtime() < run.ringEarliestEnd - 1_000L
                            val issue = recordOfflineRingEnd(run.data, st, early)
                            if (issue != null) {
                                checkpoint(run, true)
                                notifyUser(issue)
                            } else if (run.data.optString("ringIssue").startsWith("状态读取失败")) {
                                run.data.put("ringIssue", "")
                            }
                        }.onFailure {
                            run.data.put("ringConnected", false).put("ringIssue", "状态读取失败，戒指离线记录状态待确认，将重试：${reason(it)}")
                            reportLink(run, "ring", false)
                        }
                        publish(run.data)
                    }
                }
            }
        }
        if (now - run.checkpoint >= 10_000L) {
            run.checkpoint = now; checkpoint(run, false)
        } else publish(run.data)
    }

    private fun mark(label: String) {
        val run = checkNotNull(current) { "没有正在采集的会话" }
        check(!run.stopping) { "本场已停止采样" }
        check(run.guide == null || run.guide.stage == "active") { "请在正式运动记录期间标记" }
        val value = label.trim()
        require(value.isNotEmpty()) { "标记不能为空" }
        val event = JSONObject().put("label", value).put("unixMs", System.currentTimeMillis())
            .put("phoneElapsedNs", SystemClock.elapsedRealtimeNanos())
            .put("sessionElapsedMs", SystemClock.elapsedRealtime() - run.started)
        SessionArchive.mark(run.dir, event)
        run.data.put("marker", value)
        checkpoint(run, false)
    }

    private fun outageAtStop(run: Run): Boolean {
        val d = run.data
        if (missingCaptureLink(d)) return true
        // A BLE disconnect may have reached a recorder while its UI update is still queued.
        val ring = run.liveImu?.snapshot()
        if (ring != null && !ring.connected && (ring.issue != null || d.optBoolean("ringSeenOnline"))) return true
        val polar = run.finalPolar
        return polar != null && !polar.connected && (polar.issue != null || d.optBoolean("polarSeenOnline"))
    }

    private fun stop(run: Run, why: String) {
        if (run.stopping) return
        run.stopping = true
        val d = run.data
        run.alerts?.close()
        run.alerts = null
        if (run.hasRing && !run.isLiveImu) d.put("ringStopRequested", true)
        if (run.guide != null && run.guide.closeDone == 0L) {
            val outage = outageAtStop(run)
            d.put("manualStopDuringOutage", outage)
            d.put("shakeIncompleteReason", if (outage) "设备采样中断或不可用，用户手动结束，未完成首尾抖动" else why)
        }
        d.put("phase", "stopping").put("message", "采样已结束，正在保存")
        d.put("elapsedSec", (run.guide?.exerciseElapsedMs(SystemClock.elapsedRealtimeNanos()) ?: (SystemClock.elapsedRealtime() - run.started)) / 1000L)
        d.put("endTime", System.currentTimeMillis()).put("stopReason", why)
        d.put("phoneStopElapsedNs", SystemClock.elapsedRealtimeNanos())
        checkpoint(run, true)
        notifyUser("正在归档本场数据")
        // Stop both live producers promptly. The ring worker posts its result back
        // to this same control thread, after closePolar has flushed its files.
        if (run.isLiveImu) finishLiveImu(run)
        closePolar(run)
        if (!run.hasRing) finish(run) else if (!run.isLiveImu) finishRing(run, stopOwned = true)
    }

    private fun closePolar(run: Run) {
        try { run.polar?.close() } catch (e: Exception) {
            run.data.put("polarGap", true).put("polarIssue", "H10 保存异常：${reason(e)}")
        } finally {
            run.finalPolar?.let { last ->
                run.data.put("ecgSamples", maxOf(run.data.optLong("ecgSamples"), last.ecgSamples))
                run.data.put("accSamples", maxOf(run.data.optLong("accSamples"), last.accSamples))
            }
            // A valid HR notification can precede both PMD streams' handshake.
            // close() flushed the CSVs, including samples never published to the UI.
            for ((flag, name) in listOf("polarSawHr" to "hr.csv", "polarSawRr" to "rr.csv")) {
                if (!run.hasPolar || run.data.optBoolean(flag)) continue
                val file = File(run.dir, "polar/$name")
                if (file.isFile && runCatching { file.bufferedReader().use { it.readLine(); it.readLine() != null } }.getOrDefault(false))
                    run.data.put(flag, true)
            }
            run.polar = null
            run.data.put("polarConnected", false)
        }
    }

    private fun finishRing(run: Run, stopOwned: Boolean) {
        bluetooth.execute {
            var status: RingStatus? = null
            val result = runCatching {
                val owner = checkNotNull(ownership(run)) { "缺少本机确认的戒指会话身份，无法安全下载" }
                val id = owner.getLong("sessionId")
                withRingRetry(run) { client ->
                    val currentOwner = checkNotNull(ownership(run))
                    val earliest = currentOwner.getLong("earliestUtc")
                    val latest = currentOwner.getLong("latestUtc")
                    check(latest - earliest in 0L..120_000L) { "启动时手机时钟跳变，无法验证戒指会话" }
                    val utc = client.verifySession(id, earliest..latest)
                    if (earliest != latest) saveOwnership(run, id, utc, utc)
                    val st = client.status()
                    if (st.sessionId == id) status = st
                    check(!st.active || st.sessionId == id) { "其他会话正在使用戒指；待其结束后再下载本场" }
                    if (st.active && st.sessionId == id) {
                        check(stopOwned || run.data.optBoolean("ringStopRequested")) { "本场戒指仍在自主记录，达到固件录制上限后可再次下载" }
                        client.stop()
                    }
                    var nextProgress = 0L
                    client.downloadSession(id, File(run.dir, "ring")) { bytes, total ->
                        val now = SystemClock.elapsedRealtime()
                        if (now >= nextProgress || bytes == total) {
                            nextProgress = now + 1500L
                            post {
                                if (current === run) {
                                    run.data.put("message", "下载戒指记录：$bytes / $total 字节")
                                    publish(run.data)
                                }
                            }
                        }
                    }
                }
            }
            disconnect(run)
            post {
                if (current !== run) return@post
                status?.let {
                    run.data.put("imu", it.imu).put("ppg", it.ppg)
                    if (it.error == -28) recordOfflineRingEnd(run.data, it, early = true)
                }
                result.onSuccess {
                    if (!stopOwned) CloudUploads.invalidate(this, run.id)
                    run.data.put("ringComplete", it.complete).put("ringReport", it.message)
                    run.data.put("ringReadable", it.readable).put("ringDurationMs", it.durationMs)
                    if (it.storageFull) {
                        run.data.put("ringStorageFull", true).put("ringEnded", true).put("ringEndedEarly", true)
                            .put("ringComplete", false).put("ringIssue", it.message)
                    }
                    it.imu?.let { n -> run.data.put("imu", n) }
                    it.ppg?.let { n -> run.data.put("ppg", n) }
                    it.imuRateHz?.let { rate -> run.data.put("ringImuHz", rate) }
                    if (!run.data.optBoolean("ringStorageFull") && (!it.complete || !run.data.optBoolean("ringEndedEarly")))
                        run.data.put("ringIssue", if (it.complete) "" else it.message)
                }.onFailure {
                    if (!run.data.optBoolean("ringStartFailed") || run.data.optString("ringIssue").isBlank())
                        run.data.put("ringIssue", reason(it))
                    run.data.put("ringComplete", false)
                }
                finish(run)
            }
        }
    }

    private fun <T> withRingRetry(run: Run, operation: (RingBackend) -> T): T {
        try { return operation(connectRing(run)) } catch (e: Exception) {
            disconnect(run)
            if (Thread.currentThread().isInterrupted) throw e
            return operation(connectRing(run))
        }
    }

    private fun finish(run: Run) {
        val d = run.data
        if (d.optBoolean("ringStorageFull") && d.has("manualStopDuringOutage") &&
            run.guide != null && d.optLong("shakeCloseDoneNs") == 0L) {
            d.put("manualStopDuringOutage", true).put("shakeIncompleteReason", "戒指离线存储已满，未完成首尾抖动")
        }
        if (shouldArchiveInterruptedUnpaired(d)) d.put("uploadInterruptedUnpaired", true)
        val accOkay = !d.has("polarAccHz") || d.optLong("accSamples") > 0
        val polarOkay = !run.hasPolar || (d.optLong("ecgSamples") > 0 && accOkay && d.optBoolean("polarSawHr") &&
            d.optBoolean("polarSawRr") && !d.optBoolean("polarGap"))
        val shakeOkay = d.optInt("shakeProtocol") != 1 || (d.optLong("shakeOpenDoneNs") > 0L && d.optLong("shakeCloseDoneNs") > 0L)
        val okay = shakeOkay && polarOkay && (!run.hasRing || (d.optBoolean("ringComplete") && !d.optBoolean("ringEndedEarly"))) &&
            !d.optBoolean("interrupted") && !d.has("storageIssue")
        if (!polarOkay && d.optString("polarIssue").isBlank())
            d.put("polarIssue", d.optString("polarGapReason", if (!accOkay) "H10 缺少 200 Hz 加速度数据" else "H10 的 ECG、心率或 RR 数据缺失"))
        if (polarOkay && run.hasPolar) d.put("polarIssue", "")
        d.put("ringConnected", false).put("ringRecording", false).put("polarConnected", false)
        d.put("phase", if (okay) "complete" else "partial")
        d.put("message", when {
            !shakeOkay -> d.optString("shakeIncompleteReason", "双端抖动未完成") + "。可在本机查看原始记录。"
            okay -> "本场采集已保存"
            else -> "已保存可用数据，请查看设备状态及缺失原因"
        })
        checkpoint(run, true)
        if (d.optInt("shakeProtocol") == 1 && (shakeOkay || d.optBoolean("uploadInterruptedUnpaired"))) {
            runCatching { CloudUploads.onSessionFinalized(this, run.id) }.onFailure {
                android.util.Log.w("CaptureService", "Unable to prepare automatic session upload", it)
            }
        }
        activeId = null; current = null; finishIfIdle()
    }

    private fun checkUploadIdle(id: String) {
        check(!CloudUploads.isBusy(this, id)) { "本场记录正在等待上传或传输中，请先取消排队或等待完成" }
    }

    private fun archiveAction(intent: Intent) {
        check(current == null && !standalone) { "请等待当前采集或文件操作完成" }
        val id = intent.getStringExtra("session").orEmpty()
        val dir = SessionArchive.directory(this, id)
        val data = SessionArchive.interrupted(SessionArchive.read(dir))
        val replayDeviceClock = intent.action == "capture.exportDeviceClock"
        if (intent.action == "capture.recover" || !SessionArchive.hasShakeProtocol(data)) {
            checkUploadIdle(id)
        } else if (intent.action == "capture.export" && CloudUploads.isBusy(this, id)) {
            check(SessionArchive.alignedFile(dir).isFile) { "正在准备共同区间，可先导出本机原始记录" }
        }
        if (intent.action == "capture.recover") {
            check(data.optString("ringTransport") !in setOf(SessionArchive.LIVE_IMU, SessionArchive.LIVE_IMU_PPG)) {
                "戒指在线数据保存在手机，请导出本场记录"
            }
            check(data.optString("mode") != "h10" && !data.optBoolean("ringComplete")) { "本场没有待恢复的戒指记录" }
            val run = Run(dir, data)
            check(ownership(run) != null) { "本场未获得确认的戒指会话身份" }
            run.stopping = true; current = run; activeId = id
            data.put("phase", "stopping").put("message", "正在重新下载本场戒指数据")
            checkpoint(run, true); hold(2L * 60L * 60_000L)
            finishRing(run, stopOwned = false)
        } else {
            if (!replayDeviceClock) SessionArchive.save(this, data, true)
            standalone = true
            val original = intent.action == "capture.exportRaw"
            val joint = SessionArchive.captureMode(dir, data) == "both"
            val description = when {
                replayDeviceClock -> "设备时钟共同区间 ZIP"
                original -> "原始 ZIP"
                joint -> "共同区间 ZIP"
                else -> "ZIP"
            }
            publish(JSONObject(data.toString()).put("message", "正在导出" + description))
            bluetooth.execute {
                val result = runCatching { SessionArchive.export(this, dir, original, replayDeviceClock) }
                post {
                    result.onSuccess {
                        data.put("exportUri", it.toString()).put("message", "$description 已保存至 下载/RingFitness")
                    }.onFailure { data.put("message", "导出失败：${reason(it)}") }
                    standalone = false
                    try {
                        if (!replayDeviceClock) SessionArchive.save(this, data, true)
                        publish(data)
                    } finally { finishIfIdle() }
                }
            }
        }
    }

    private fun probe(raw: String) {
        check(current == null && !standalone) { "请在当前采集或文件操作结束后探测" }
        val address = raw.trim().uppercase()
        require(BluetoothAdapter.checkBluetoothAddress(address)) { "戒指地址无效" }
        standalone = true
        val data = SessionArchive.blank().put("message", "正在探测戒指")
        publish(data)
        bluetooth.execute {
            val result = runCatching { RingBackend(applicationContext, address).use { it.connect(); it.status() to it.imuRateHz } }
            post {
                result.onSuccess { (it, rate) ->
                    data.put("ringImuHz", rate).put("ring", address)
                    data.put("message", "戒指离线 IMU 档位 ${rate} Hz，${if (it.active) "正在记录会话 ${it.sessionId}" else "当前空闲"}")
                    data.put("probeActive", it.active).put("probeSessionId", it.sessionId)
                    data.put("imu", it.imu).put("ppg", it.ppg).put("probeReachable", true)
                }.onFailure { data.put("phase", "error").put("ringIssue", reason(it)).put("message", "戒指探测失败：${reason(it)}") }
                publish(data); standalone = false; finishIfIdle()
            }
        }
    }

    private fun checkpoint(run: Run, history: Boolean) {
        try { SessionArchive.save(this, run.data, history) } catch (e: Exception) {
            run.data.put("storageIssue", reason(e)).put("message", "会话信息写入失败：${reason(e)}")
            if (run.data.optString("phase") == "complete") run.data.put("phase", "partial")
        }
        publish(run.data)
    }

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("R1 · Polar H10").setContentText(message).setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private fun notifyUser(message: String) {
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTICE, notification(message)) }
    }

    private fun hold(durationMs: Long? = null) {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = requireNotNull(getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RingFitness:Capture")
            .apply {
                setReferenceCounted(false)
                // Live sessions release in finishIfIdle/onDestroy. Offline
                // recovery retains its existing bounded wake lock.
                if (durationMs == null) acquire() else acquire(durationMs)
            }
    }

    private fun finishIfIdle() {
        if (current != null || standalone) return
        if (wakeLock?.isHeld == true) wakeLock?.release()
        if (stopSelfResult(latestCommand)) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun post(action: () -> Unit) {
        if (destroyed) return
        try { control.execute { if (!destroyed) safely(action) } } catch (_: RejectedExecutionException) { }
    }

    private fun safely(action: () -> Unit) {
        try { action() } catch (e: Exception) { tell(reason(e)) }
    }

    private fun tell(message: String) {
        val data = current?.data ?: (published?.let { JSONObject(it) } ?: SessionArchive.last(this))
        if (data.optString("session").isEmpty() && !standalone) data.put("phase", "error")
        publish(data.put("message", message))
    }

    private fun publish(data: JSONObject) { published = data.toString() }

    private fun reason(t: Throwable) = generateSequence(t) { it.cause }.last().let {
        it.message?.takeIf { text -> text.isNotBlank() } ?: it.javaClass.simpleName
    }

    override fun onDestroy() {
        destroyed = true
        control.execute {
            current?.let { run ->
                run.stopping = true
                run.alerts?.close()
                run.alerts = null
                if (!run.data.has("phoneStopElapsedNs")) run.data.put("phoneStopElapsedNs", SystemClock.elapsedRealtimeNanos())
                val stoppedRing = if (run.isLiveImu) {
                    run.liveImu?.snapshot()?.let { recordLiveRingSnapshot(run.data, it, run.withLivePpg) }
                    bluetooth.submit<RingLiveImuSnapshot?> { run.liveImu?.stop() }
                } else {
                    bluetooth.execute { disconnect(run) }
                    null
                }
                SessionArchive.interrupted(run.data)
                checkpoint(run, true)
                closePolar(run)
                if (stoppedRing != null) runCatching { stoppedRing.get() }.onSuccess { s ->
                    if (s != null) {
                        recordLiveRingSnapshot(run.data, s, run.withLivePpg)
                        run.data.put("ringReadable", s.samples > 0L || s.ppgSamples > 0L)
                    }
                }
                checkpoint(run, true)
            }
            activeId = null
            if (wakeLock?.isHeld == true) wakeLock?.release()
            bluetooth.shutdown()
            polarStartup.shutdown()
        }
        control.shutdown()
        super.onDestroy()
    }
}
