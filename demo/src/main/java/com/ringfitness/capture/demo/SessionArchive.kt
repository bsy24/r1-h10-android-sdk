package com.ringfitness.capture.demo

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object SessionArchive {
    const val DEVICE_CLOCK = "h10-device-v1"
    const val DEVICE_FORMAT = "joint-h10-device-v1"
    const val LIVE_IMU = "live-imu"
    const val LIVE_IMU_PPG = "live_imu_ppg"

    /** Only for new captures. A saved 1.0.13 dual 200 Hz preference used "offline". */
    fun ringTransportFor(mode: String, hz: Int, selected: String): String = when {
        mode == "both" && hz == 200 && selected in setOf("offline", LIVE_IMU_PPG) -> LIVE_IMU_PPG
        mode == "ring" && hz == 200 && selected == LIVE_IMU -> LIVE_IMU
        selected == "offline" -> "offline"
        else -> error("所选设备、传输模式与戒指采样率不匹配")
    }

    private fun usesRingStreaming(session: JSONObject): Boolean =
        session.optString("ringTransport") in setOf(LIVE_IMU, LIVE_IMU_PPG)
    private val idFormat = Regex("[a-zA-Z0-9_-]{1,90}")
    private const val PREFS = "capture-archive-v1"
    private const val ALIGNED = "joint-aligned.zip"
    private const val PREPARING = ".joint-aligned.part"
    private val captureFiles = listOf(
        "session.json", "markers.jsonl", "ring-owner.json", "ring/clock_discontinuity.txt",
        "ring/ring.rfc4", "ring/imu.csv", "ring/imu_frames.csv", "ring/ppg.csv", "ring/ppg_frames.csv", "ring/events.csv", "ring/validation.txt",
        "polar/polar_events.csv", "polar/polar_frames.csv", "polar/ecg.csv", "polar/acc.csv", "polar/hr.csv", "polar/rr.csv"
    )
    val livePhases = setOf("starting", "recording", "stopping")

    fun blank() = JSONObject().apply {
        put("phase", "idle"); put("message", "可以开始采集"); put("session", "")
        put("elapsedSec", 0); put("ringConnected", false); put("polarConnected", false)
        put("imu", 0); put("ppg", 0); put("ecgSamples", 0); put("hr", JSONObject.NULL)
        put("rrMs", JSONObject.NULL); put("wave", JSONArray()); put("marker", "")
        put("ringIssue", ""); put("polarIssue", ""); put("mode", "")
    }

    fun newId(time: Long) = "${time}_${UUID.randomUUID().toString().take(12)}"
    fun directory(context: Context, id: String): File {
        require(idFormat.matches(id)) { "会话编号无效" }
        return File(File(context.filesDir, "sessions"), id)
    }

    fun atomicWrite(file: File, value: String) {
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(value.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (e: Throwable) {
            atomic.failWrite(stream)
            throw e
        }
    }

    fun read(directory: File): JSONObject = AtomicFile(File(directory, "session.json"))
        .openRead().bufferedReader().use { JSONObject(it.readText()) }

    fun mark(dir: File, item: JSONObject) {
        FileOutputStream(File(dir, "markers.jsonl"), true).use {
            it.write((item.toString() + "\n").toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
    }

    fun save(context: Context, item: JSONObject, updateHistory: Boolean) {
        val id = item.optString("session")
        if (id.isEmpty()) return
        val disk = JSONObject(item.toString()).apply { remove("wave") }
        atomicWrite(File(directory(context, id), "session.json"), disk.toString(2))
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit().putString("last", id)
        if (updateHistory) {
            val index = JSONObject(prefs.getString("history", "{}") ?: "{}")
            index.put(id, JSONObject().apply {
                put("id", id); put("time", disk.optLong("time")); put("mode", disk.optString("mode"))
                if (disk.has("ringTransport")) put("ringTransport", disk.getString("ringTransport"))
                put("participant", disk.optString("participant")); put("sport", disk.optString("sport"))
                put("phase", disk.optString("phase"))
                put("elapsedSec", disk.optLong("elapsedSec"))
                if (disk.has("polarAccHz")) put("polarAccHz", disk.getInt("polarAccHz"))
                if (disk.has("shakeProtocol")) put("shakeProtocol", disk.getInt("shakeProtocol"))
                if (disk.has("alignmentClock")) put("alignmentClock", disk.getString("alignmentClock"))
                put("message", listOf(disk.optString("ringIssue"), disk.optString("polarIssue"))
                    .filter { it.isNotBlank() }.joinToString(" · "))
                put("ringRecoverable", disk.optString("mode") != "h10" && !usesRingStreaming(disk) && !disk.optBoolean("ringReadable") &&
                    File(directory(context, id), "ring-owner.json").isFile)
            })
            edit.putString("history", index.toString())
        }
        if (updateHistory) edit.commit() else edit.apply()
    }

    fun interrupted(item: JSONObject): JSONObject = item.apply {
        if (optString("phase") in livePhases) {
            put("phase", "partial"); put("interrupted", true)
            if (usesRingStreaming(this)) {
                put("ringRecording", false)
                val streams = if (optString("ringTransport") == LIVE_IMU_PPG) "IMU 和 PPG" else "IMU"
                put("ringIssue", "推流服务中断，手机已接收的 ${streams} 数据可导出")
                put("message", getString("ringIssue"))
            } else put("message", "记录服务曾中断，已保留现有文件；戒指可重连下载")
            put("polarConnected", false); put("ringConnected", false); put("wave", JSONArray())
            put("hr", JSONObject.NULL); put("rrMs", JSONObject.NULL)
            if (optString("mode") != "ring") put("polarIssue", "服务中断期间的 H10 数据无法补录")
        }
    }

    fun last(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = prefs.getString("last", null) ?: return blank()
        return runCatching { interrupted(read(directory(context, id))) }.getOrElse { blank() }
    }

    fun history(context: Context, activeId: String?): JSONArray {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val index = JSONObject(prefs.getString("history", "{}") ?: "{}")
        val items = index.keys().asSequence().mapNotNull { index.optJSONObject(it) }
            .sortedByDescending { it.optLong("time") }.toList()
        return JSONArray().apply {
            items.forEach {
                if (it.optString("id") != activeId && it.optString("phase") in livePhases) {
                    it.put("phase", "partial")
                    it.put("message", "记录服务曾中断，已保留现有文件")
                    it.put("ringRecoverable", it.optString("mode") != "h10" && !usesRingStreaming(it) &&
                        File(directory(context, it.getString("id")), "ring-owner.json").isFile)
                }
                it.put("upload", CloudUploads.status(context, it.getString("id")))
                put(it)
            }
        }
    }

    // Called on the service's serial control thread. Commit the index and cleanup
    // intent together, so process death cannot leave a half-deleted session listed.
    fun delete(context: Context, id: String): Boolean {
        require(idFormat.matches(id)) { "会话编号无效" }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val index = JSONObject(prefs.getString("history", "{}") ?: "{}")
        check(index.remove(id) != null) { "该记录已不存在" }
        val pending = prefs.getStringSet("pendingDeletes", emptySet()).orEmpty() + id
        val edit = prefs.edit().putString("history", index.toString()).putStringSet("pendingDeletes", pending)
        if (prefs.getString("last", null) == id) {
            val latest = index.keys().asSequence().maxByOrNull { index.getJSONObject(it).optLong("time") }
            edit.putString("last", latest)
        }
        check(edit.commit()) { "无法保存删除操作" }
        return id !in finishPendingDeletes(context)
    }

    fun finishPendingDeletes(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pending = prefs.getStringSet("pendingDeletes", emptySet()).orEmpty()
        if (pending.isEmpty()) return emptySet()
        val remaining = pending.filterTo(mutableSetOf()) { id ->
            val dir = directory(context, id)
            dir.exists() && (!removeTransfers(context, dir) || !dir.deleteRecursively())
        }
        if (remaining != pending) prefs.edit().putStringSet("pendingDeletes", remaining).commit()
        return remaining
    }

    private data class TransferOwner(val address: String, val id: Long, val start: LongRange)

    private fun transferOwner(dir: File): TransferOwner? {
        val file = File(dir, "ring-owner.json")
        if (!file.exists()) return null
        val owner = AtomicFile(file).openRead().bufferedReader().use { JSONObject(it.readText()) }
        return TransferOwner(owner.getString("address").replace(":", "").uppercase(),
            owner.getLong("sessionId"), owner.getLong("earliestUtc")..owner.getLong("latestUtc"))
    }

    private fun removeTransfers(context: Context, dir: File): Boolean {
        val staging = File(context.filesDir, "ring-transfers")
        if (!staging.exists()) return true
        // Only an exact catalog anchor proves ownership. An interrupted START may
        // have saved a wider window. Leave any ambiguous shared cache in place.
        val owner = runCatching { transferOwner(dir) }.getOrNull() ?: return true
        if (owner.start.first != owner.start.last) return true
        val others = dir.parentFile?.listFiles() ?: return false
        for (other in others) {
            if (!other.isDirectory || other == dir) continue
            val reference = runCatching { transferOwner(other) }.getOrElse { return true }
            if (reference != null && reference.address == owner.address && reference.id == owner.id &&
                owner.start.first in reference.start) return true
        }
        val prefix = "${owner.address}_${owner.id}_${owner.start.first}_"
        val stagedFiles = staging.listFiles() ?: return false
        val matching = stagedFiles.filter { file ->
            file.isFile && file.name.startsWith(prefix) && file.extension in setOf("rfc4", "partial") &&
                file.nameWithoutExtension.removePrefix(prefix).toLongOrNull() != null
        }
        return matching.all { it.delete() }
    }

    fun captureMode(dir: File, metadata: JSONObject): String {
        val mode = metadata.optString("mode")
        if (mode in setOf("both", "ring", "h10")) return mode
        // Older entries may omit their mode. A missing stream must not silently
        // turn a known or ambiguous joint capture into an untrimmed upload.
        val ring = File(dir, "ring").isDirectory || File(dir, "ring-owner.json").isFile
        val h10 = File(dir, "polar").isDirectory
        if (ring && !h10 && metadata.optString("polar").isBlank()) return "ring"
        if (h10 && !ring && metadata.optString("ring").isBlank()) return "h10"
        return "both"
    }

    fun hasShakeProtocol(session: JSONObject) =
        session.optInt("shakeProtocol") == 1 && session.optString("mode") == "both"

    fun alignedFile(dir: File) = File(dir, ALIGNED)

    /** Called by the per-session preparation job, after both capture writers have closed. */
    fun prepareAligned(dir: File, stopped: () -> Boolean): File {
        val ready = alignedFile(dir)
        if (ready.isFile) return ready
        val session = read(dir)
        require(hasShakeProtocol(session)) { "本场没有双端抖动协议" }
        val temp = File(dir, PREPARING)
        try {
            temp.outputStream().use { stream ->
                ZipOutputStream(stream.buffered()).use { JointCrop.write(dir, session, it) }
            }
            if (stopped() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
            FileOutputStream(temp, true).use { it.fd.sync() }
            Files.move(temp.toPath(), ready.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return ready
        } finally {
            temp.delete()
        }
    }

    fun writeZip(dir: File, output: OutputStream, original: Boolean = false) {
        check(File(dir, "session.json").isFile) { "缺少会话信息" }
        if (!original && alignedFile(dir).isFile && hasShakeProtocol(read(dir))) {
            alignedFile(dir).inputStream().use { it.copyTo(output) }
            return
        }
        ZipOutputStream(output.buffered()).use { zip ->
            if (!original) {
                val session = read(dir)
                if (captureMode(dir, session) == "both") {
                    JointCrop.write(dir, session, zip)
                    return
                }
            }
            writeCaptureFiles(dir, zip, allLocalFiles = original)
        }
    }

    fun writeUnpairedZip(dir: File, output: OutputStream, reason: String) {
        val session = read(dir)
        require(hasShakeProtocol(session) && reason.isNotBlank()) { "缺少双设备抖动记录或配对失败原因" }
        val report = JSONObject().put("status", "pairing_failed").put("label", "自动配对失败")
            .put("reason", reason).put("session", session.optString("session", dir.name))
            .put("aligned", false).put("cropped", false)
        ZipOutputStream(output.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("pairing_status.json").apply { time = File(dir, "session.json").lastModified() })
            zip.write((report.toString(2) + "\n").toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            writeCaptureFiles(dir, zip, allLocalFiles = false)
        }
    }

    private fun writeCaptureFiles(dir: File, zip: ZipOutputStream, allLocalFiles: Boolean) {
        // After Android kills a live recorder, the last persisted checkpoint
        // may still say "recording". Both local export and a queued upload can
        // package it before a recovery action has persisted a terminal state.
        val session = read(dir)
        val interruptedLiveSession = if (usesRingStreaming(session) &&
            session.optString("phase") in livePhases) {
            interrupted(session).apply { remove("wave") }.toString(2).toByteArray(Charsets.UTF_8)
        } else null
        val files = if (allLocalFiles) {
            dir.walkTopDown().filter { it.isFile && it.name != ALIGNED && it.name != PREPARING &&
                !it.name.endsWith(".new") && !it.name.endsWith(".bak") }
        } else {
            captureFiles.asSequence().map { File(dir, it) }.filter { it.isFile }
        }
        for (file in files) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("打包已暂停")
            val path = file.relativeTo(dir).invariantSeparatorsPath
            check(file.canonicalFile == File(dir.canonicalFile, path)) { "会话文件路径无效" }
            zip.putNextEntry(ZipEntry(path).apply { time = file.lastModified() })
            if (path == "session.json" && interruptedLiveSession != null) zip.write(interruptedLiveSession)
            else file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
    }

    fun export(context: Context, dir: File, original: Boolean = false, replayDeviceClock: Boolean = false): Uri {
        check(File(dir, "session.json").isFile) { "缺少会话信息" }
        val resolver = context.contentResolver
        val session = read(dir)
        val joint = captureMode(dir, session) == "both"
        if (replayDeviceClock) require(!original && hasShakeProtocol(session)) { "本场缺少双设备抖动校准记录" }
        val suffix = when {
            replayDeviceClock -> "_joint_h10_clock"
            !joint -> ""
            original -> "_raw"
            else -> "_joint"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "R1_H10_${dir.name}${suffix}_${System.currentTimeMillis()}.zip")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/RingFitness")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output ->
                if (replayDeviceClock) {
                    ZipOutputStream(output.buffered()).use { JointCrop.write(dir, session, it, useDeviceClock = true) }
                } else writeZip(dir, output, original = original || !joint)
            }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
