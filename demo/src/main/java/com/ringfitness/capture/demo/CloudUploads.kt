package com.ringfitness.capture.demo

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

internal object CloudUploads {
    private const val PREFERENCES = "session-cloud-uploads-v1"
    private const val KEY_PREFIX = "record:"
    private const val MAX_ATTEMPTS = 5
    private const val RAW = "session-v1"
    private const val JOINT = "joint-overlap-v1"
    private const val SHAKE = "joint-shake-v1"
    private const val UNPAIRED = "unpaired-raw-v1"
    private val calibratedFormats = setOf(SHAKE, SessionArchive.DEVICE_FORMAT)
    private val sendStates = setOf("queued", "uploading", "retrying")
    private val busyStates = sendStates + "preparing"
    private val running = mutableSetOf<String>()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private fun scheduler(context: Context) = context.getSystemService(JobScheduler::class.java)!!
    private fun archiveFormat(dir: File, s: JSONObject = SessionArchive.read(dir)): String {
        return when {
            SessionArchive.hasShakeProtocol(s) ->
                if (s.optString("alignmentClock") == SessionArchive.DEVICE_CLOCK) SessionArchive.DEVICE_FORMAT else SHAKE
            SessionArchive.captureMode(dir, s) == "both" -> JOINT
            else -> RAW
        }
    }

    // JobScheduler can restart a persisted 1.0.4 job before the user opens the new UI.
    // Classify legacy requests here, under the same lock as enqueue and job dispatch.
    private fun read(context: Context, id: String): JSONObject? {
        val data = prefs(context).getString(KEY_PREFIX + id, null)?.let { JSONObject(it) } ?: return null
        if (data.has("archiveFormat")) return data
        val dir = SessionArchive.directory(context, id)
        val format = runCatching { archiveFormat(dir) }.getOrDefault(JOINT)
        data.put("archiveFormat", format)
        if (format == RAW) {
            save(context, id, data)
            return data
        }
        val wasUploaded = data.optString("state") == "uploaded"
        val message = if (wasUploaded) "旧版原始包已上传，可另行上传共同区间" else "旧版上传已停用，可选择上传共同区间"
        data.stage("none", message)
        data.remove("request")
        data.remove("remoteName")?.let { data.put("previousRawRemoteName", it) }
        save(context, id, data)
        scheduler(context).cancel(data.getInt("jobId"))
        clearSnapshot(context, id)
        return data
    }

    private fun save(context: Context, id: String, data: JSONObject) {
        check(prefs(context).edit().putString(KEY_PREFIX + id, data.toString()).commit()) { "无法保存云盘上传状态" }
    }

    private fun JSONObject.stage(value: String, text: String, percent: Int = 0): JSONObject =
        put("state", value).put("message", text).put("progress", percent)

    @Synchronized fun status(context: Context, id: String): JSONObject {
        val record = read(context, id) ?: return JSONObject().stage("none", "")
        return JSONObject().stage(record.getString("state"), record.optString("message"), record.optInt("progress"))
            .also { result ->
                record.optString("remoteName").takeIf { it.isNotEmpty() }?.let { result.put("remoteName", it) }
                if (record.optString("archiveFormat") == UNPAIRED) {
                    result.put("pairingFailed", true).put("pairingReason", record.getString("pairingReason"))
                }
            }
    }

    @Synchronized fun isBusy(context: Context, id: String) =
        id in running || read(context, id)?.optString("state") in busyStates

    private fun interruptedPairingReason(s: JSONObject): String? {
        if (!SessionArchive.hasShakeProtocol(s) || !s.optBoolean("uploadInterruptedUnpaired") ||
            !s.optBoolean("uploadUnpairedRaw") || s.optString("phase") !in setOf("complete", "partial")) return null
        if (s.optLong("shakeOpenDoneNs") > 0 && s.optLong("shakeCloseDoneNs") > 0) return null
        if (listOf("imu", "ppg", "accSamples", "ecgSamples").none { s.optLong(it) > 0 } &&
            !s.optBoolean("polarSawHr") && !s.optBoolean("polarSawRr")) return null
        return s.optString("shakeIncompleteReason").ifBlank { "设备断联，手动结束时未完成首尾抖动" }
    }

    @Synchronized fun onSessionFinalized(context: Context, id: String) {
        val s = SessionArchive.read(SessionArchive.directory(context, id))
        if (!SessionArchive.hasShakeProtocol(s) || s.optString("phase") !in setOf("complete", "partial")) return
        if ((s.optLong("shakeOpenDoneNs") <= 0L || s.optLong("shakeCloseDoneNs") <= 0L) &&
            interruptedPairingReason(s) == null) return
        if (read(context, id) == null) enqueue(context, id)
    }

    @Synchronized fun enqueue(context: Context, id: String, retryUnpaired: Boolean = false) {
        val dir = SessionArchive.directory(context, id)
        check(File(dir, "session.json").isFile) { "本机找不到此记录" }
        val previous = read(context, id)
        if (isBusy(context, id) || previous?.optString("state") == "uploaded") return
        val store = prefs(context)
        val number = previous?.optInt("jobId") ?: store.getInt("nextJobId", 0x30000000)
        if (previous == null) check(store.edit().putInt("nextJobId", number + 1).commit()) { "无法保存任务编号" }
        val session = SessionArchive.read(dir)
        // A retry must keep its marked original archive, including after cancellation or reboot.
        val reason = if (previous?.optString("archiveFormat") == UNPAIRED) previous.getString("pairingReason")
                     else interruptedPairingReason(session)
        val format = if (reason != null) UNPAIRED else archiveFormat(dir, session)
        val record = JSONObject().put("jobId", number).put("request", UUID.randomUUID().toString())
            .put("archiveFormat", format).put("failures", 0)
        if (format == UNPAIRED) {
            record.put("pairingReason", reason)
        } else if (format in calibratedFormats) {
            val allowRaw = session.optBoolean("uploadUnpairedRaw") || previous?.optBoolean("allowUnpaired") == true ||
                (retryUnpaired && previous?.optString("state") == "alignment_failed")
            record.put("allowUnpaired", allowRaw)
        }
        if (format == UNPAIRED)
            record.stage("queued", "自动配对失败，原始包等待网络上传")
        else if (format in calibratedFormats && !SessionArchive.alignedFile(dir).isFile)
            record.stage("preparing", "等待在本机校准并裁剪")
        else record.stage("queued", "已排队，等待网络上传")
        previous?.optString("previousRawRemoteName")?.takeIf { it.isNotEmpty() }?.let {
            record.put("previousRawRemoteName", it)
        }
        save(context, id, record)
        schedule(context, id, record)
    }

    private fun schedule(context: Context, id: String, record: JSONObject) {
        val preparing = record.optString("state") == "preparing"
        val extras = PersistableBundle().apply {
            putString("id", id); putString("request", record.getString("request")); putBoolean("prepare", preparing)
        }
        val job = JobInfo.Builder(jobNumber(record, preparing), ComponentName(context, CloudUploadService::class.java))
            .setExtras(extras).setRequiredNetworkType(if (preparing) JobInfo.NETWORK_TYPE_NONE else JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(0).setPersisted(true)
            .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build()
        val result = runCatching { scheduler(context).schedule(job) }.getOrNull()
        if (result != JobScheduler.RESULT_SUCCESS) save(context, id, record.stage("failed", "系统未能安排上传，请重试"))
    }

    private fun jobNumber(record: JSONObject, preparing: Boolean): Int =
        if (preparing) record.getInt("jobId") xor 0x10000000 else record.getInt("jobId")

    private fun cancelJobs(context: Context, record: JSONObject) {
        scheduler(context).cancel(jobNumber(record, false))
        if (record.optString("archiveFormat") in calibratedFormats || record.optString("archiveFormat") == UNPAIRED)
            scheduler(context).cancel(jobNumber(record, true))
    }

    @Synchronized fun restore(context: Context) {
        val store = prefs(context)
        // The service can die after committing the final session but before scheduling its job.
        val dirs = File(context.filesDir, "sessions").listFiles().orEmpty()
        for (dir in dirs) {
            if (dir.isDirectory && !store.contains(KEY_PREFIX + dir.name) && File(dir, "session.json").isFile) {
                runCatching { onSessionFinalized(context, dir.name) }
            }
        }
        for (key in store.all.keys.filter { it.startsWith(KEY_PREFIX) }) {
            val id = key.removePrefix(KEY_PREFIX)
            val record = read(context, id) ?: continue
            if (id in running) continue
            // A process can die between deleting the local session and retiring its upload receipt.
            if (!SessionArchive.directory(context, id).isDirectory) {
                cancelJobs(context, record)
                if (clearSnapshot(context, id)) store.edit().remove(key).commit()
                continue
            }
            if (record.optString("state") == "uploaded") clearSnapshot(context, id)
            if (record.optString("state") !in busyStates) continue
            if (record.optString("state") == "uploading") {
                save(context, id, record.stage("retrying", "正在恢复上传队列"))
            }
            if (scheduler(context).getPendingJob(jobNumber(record, record.optString("state") == "preparing"))?.extras?.getString("request") != record.getString("request")) {
                schedule(context, id, record)
            }
        }
    }

    @Synchronized fun cancel(context: Context, id: String) {
        val record = read(context, id) ?: return
        check(id !in running && record.optString("state") in setOf("queued", "retrying")) { "上传已开始或已经结束" }
        if (record.optString("archiveFormat") in calibratedFormats || record.optString("archiveFormat") == UNPAIRED)
            save(context, id, record.stage("none", "已取消自动上传"))
        else check(prefs(context).edit().remove(KEY_PREFIX + id).commit()) { "无法取消上传" }
        cancelJobs(context, record)
        check(clearSnapshot(context, id)) { "上传已取消，暂存文件尚未清理" }
    }

    @Synchronized fun forget(context: Context, id: String) {
        check(!isBusy(context, id)) { "请先等待上传完成或取消排队" }
        check(clearSnapshot(context, id)) { "暂存文件暂时无法清理" }
        val record = read(context, id)
        check(prefs(context).edit().remove(KEY_PREFIX + id).commit()) { "无法清理上传记录" }
        if (record != null) cancelJobs(context, record)
    }

    @Synchronized fun invalidate(context: Context, id: String) {
        check(!isBusy(context, id)) { "正在处理本场记录" }
        val ready = SessionArchive.alignedFile(SessionArchive.directory(context, id))
        check(!ready.exists() || ready.delete()) { "无法清理旧的共同区间文件" }
        forget(context, id)
    }

    private fun spool(context: Context, id: String): File {
        val name = SessionArchive.directory(context, id).name
        return File(File(context.filesDir, "cloud-uploads"), name)
    }

    private fun clearSnapshot(context: Context, id: String): Boolean {
        val root = spool(context, id)
        if (!root.exists()) return true
        for (name in listOf("session.zip", "session.part", "$JOINT.zip", "$JOINT.part", "$UNPAIRED.zip", "$UNPAIRED.part")) {
            val file = File(root, name)
            if (file.exists() && !file.delete()) return false
        }
        return root.delete()
    }

    private fun snapshot(context: Context, id: String, record: JSONObject, stopped: () -> Boolean): Pair<File, String> {
        val root = spool(context, id)
        val format = record.getString("archiveFormat")
        // A legacy session.zip could survive interrupted cleanup. Never consult it for a cropped request.
        val stem = if (format == JOINT || format == UNPAIRED) format else "session"
        val ready = if (format in calibratedFormats) SessionArchive.alignedFile(SessionArchive.directory(context, id))
                    else File(root, "$stem.zip")
        if (format in calibratedFormats) check(ready.isFile) { "缺少已完成抖动校准的文件" }
        if (!ready.isFile) {
            check(root.isDirectory || root.mkdirs()) { "无法建立上传暂存目录" }
            val tmp = File(root, "$stem.part")
            try {
                val dir = SessionArchive.directory(context, id)
                tmp.outputStream().use { output ->
                    if (format == UNPAIRED) SessionArchive.writeUnpairedZip(dir, output, record.getString("pairingReason"))
                    else SessionArchive.writeZip(dir, output)
                }
                if (stopped()) throw InterruptedIOException()
                Files.move(tmp.toPath(), ready.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { tmp.delete() }
        }
        val hash = MessageDigest.getInstance("SHA-256")
        ready.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (stopped()) throw InterruptedIOException()
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        val prefix = hash.digest().take(12).joinToString("") { "%02x".format(it) }
        val variant = when (format) {
            RAW -> ""
            UNPAIRED -> "_unpaired_raw"
            else -> "_joint"
        }
        return ready to "R1_H10_${id}${variant}_${prefix}.zip"
    }

    @Synchronized internal fun pending(context: Context, id: String, request: String, preparing: Boolean = false): Boolean {
        val data = read(context, id) ?: return false
        return data.optString("request") == request && (if (preparing) data.optString("state") == "preparing"
            else data.optString("state") in sendStates)
    }

    internal fun prepare(context: Context, id: String, request: String, stopped: () -> Boolean): Boolean {
        val record = synchronized(this) {
            if (!pending(context, id, request, true) || stopped()) return false
            if (!running.add(id)) return true
            read(context, id)!!
        }
        try {
            SessionArchive.prepareAligned(SessionArchive.directory(context, id), stopped)
            synchronized(this) {
                save(context, id, record.stage("queued", "已裁剪，等待网络上传"))
                schedule(context, id, record)
            }
            return false
        } catch (e: Exception) {
            if (stopped() || e is InterruptedIOException || Thread.currentThread().isInterrupted) return true
            synchronized(this) {
                if (e is ShakeAlignment.PairingFailure && record.optBoolean("allowUnpaired")) {
                    record.put("archiveFormat", UNPAIRED).put("pairingReason", e.message ?: "抖动峰无法可靠配对")
                    save(context, id, record.stage("queued", "自动配对失败，原始包等待网络上传"))
                    schedule(context, id, record)
                    return false
                }
                val invalid = e is IllegalArgumentException || e is IllegalStateException ||
                    e is JSONException || e is FileNotFoundException
                save(context, id, record.stage(if (invalid) "alignment_failed" else "failed",
                    "校准或裁剪未完成：" + (e.message ?: "无法读取本场记录") + "。原始数据已保存在手机。"))
            }
            return false
        } finally {
            synchronized(this) { running.remove(id) }
        }
    }

    internal fun perform(
        context: Context, id: String, request: String, stopped: () -> Boolean,
        send: (File, String, () -> Boolean, (Int) -> Unit) -> String
    ): Boolean {
        val record = synchronized(this) {
            if (!pending(context, id, request) || stopped()) return false
            if (id in running) return true
            val data = read(context, id)!!
            save(context, id, data.stage("uploading", "正在准备采集 ZIP"))
            running.add(id)
            data
        }
        try {
            val format = record.getString("archiveFormat")
            val (file, name) = try {
                snapshot(context, id, record, stopped)
            } catch (e: Exception) {
                if (format != JOINT && format !in calibratedFormats) throw e
                val reason = when (e) {
                    is IllegalArgumentException, is IllegalStateException -> e.message ?: "时间区间无效"
                    is FileNotFoundException -> "缺少采集文件"
                    is JSONException -> "会话时间或设备信息不完整"
                    else -> throw e
                }
                throw CloudUploadException("无法生成共同区间：$reason。可在手机导出原始 ZIP", false)
            }
            var lastPercent = -5
            val remote = send(file, name, stopped) { n ->
                val percent = n.coerceIn(0, 99)
                if (percent - lastPercent >= 3 && !stopped()) {
                    synchronized(this) { save(context, id, record.stage("uploading", "正在上传采集 ZIP", percent)) }
                    lastPercent = percent
                }
            }
            synchronized(this) {
                save(context, id, record.stage("uploaded", "已上传到清华云盘", 100).put("remoteName", remote))
                clearSnapshot(context, id)
            }
            return false
        } catch (e: Exception) {
            return synchronized(this) {
                val interrupted = stopped()
                val failures = record.optInt("failures") + if (interrupted) 0 else 1
                val transient = if (e is CloudUploadException) e.retryable else e is IOException
                val retry = interrupted || (transient && failures < MAX_ATTEMPTS)
                val msg = when {
                    interrupted -> "上传已暂停，等待网络或系统恢复"
                    retry -> "暂时无法上传，将自动重试"
                    e is CloudUploadException -> e.message ?: "清华云盘上传失败"
                    else -> "无法上传，请检查网络和本机文件后重试"
                }
                save(context, id, record.put("failures", failures).stage(if (retry) "retrying" else "failed", msg))
                retry
            }
        } finally {
            synchronized(this) { running.remove(id) }
        }
    }
}

class CloudUploadService : JobService() {
    private class Task(share: String) {
        val stop = AtomicBoolean(false)
        val transport = CloudTransport(share)
        var future: Future<*>? = null

        fun interrupt() {
            stop.set(true)
            future?.cancel(true)
            // Socket disconnect may need to shut down TLS; do not block the JobService main thread.
            disconnect.execute { transport.cancel() }
        }
    }
    private val tasks = mutableMapOf<Int, Task>()
    private val main = Handler(Looper.getMainLooper())

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getString("id") ?: return false
        val request = params.extras.getString("request") ?: return false
        val preparing = params.extras.getBoolean("prepare")
        if (!CloudUploads.pending(this, id, request, preparing)) return false
        val task = Task(getString(R.string.cloud_share))
        tasks[params.jobId] = task
        task.future = io.submit {
            val again = try {
                if (preparing) CloudUploads.prepare(applicationContext, id, request, task.stop::get)
                else CloudUploads.perform(applicationContext, id, request, task.stop::get, task.transport::upload)
            } catch (_: Exception) { true }
            main.post {
                if (tasks[params.jobId] === task) {
                    tasks.remove(params.jobId)
                    jobFinished(params, again)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        tasks.remove(params.jobId)?.interrupt()
        return CloudUploads.pending(this, params.extras.getString("id").orEmpty(), params.extras.getString("request").orEmpty(),
            params.extras.getBoolean("prepare"))
    }

    override fun onDestroy() {
        tasks.values.forEach { it.interrupt() }
        tasks.clear()
        super.onDestroy()
    }

    private companion object {
        // Serial across service instances, including when a stopped HTTP call is winding down.
        val io = Executors.newSingleThreadExecutor()
        val disconnect = Executors.newCachedThreadPool()
    }
}
