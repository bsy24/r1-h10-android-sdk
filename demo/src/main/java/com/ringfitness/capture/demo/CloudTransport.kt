package com.ringfitness.capture.demo

import android.util.JsonReader
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipException
import java.util.zip.ZipFile

internal class CloudUploadException(message: String, val retryable: Boolean) : IOException(message)

/** The mobile uploader accepts a single session archive and uses the configured folder share. */
internal class CloudTransport(
    private val share: String,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {
    private val api = "$origin/api/v2.1/share-links/$share"
    @Volatile private var stopped = false
    @Volatile private var active: HttpURLConnection? = null

    fun cancel() {
        stopped = true
        active?.disconnect()
    }

    fun upload(
        archive: File,
        remoteName: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {}
    ): String {
        if (!sessionName.matches(remoteName) || !archive.isFile) {
            throw CloudUploadException("找不到本次采集的 ZIP", false)
        }
        val sessionZip = try {
            ZipFile(archive).use { it.getEntry("session.json") != null && it.getEntry("AndroidManifest.xml") == null }
        } catch (_: ZipException) { false }
        if (!sessionZip) throw CloudUploadException("只能上传采集记录 ZIP", false)
        if (share.isBlank()) throw CloudUploadException("当前版本未配置云盘目录，记录已保存在本机", false)

        fun checkActive() {
            if (stopped || isCancelled() || Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("上传已暂停")
            }
        }
        checkActive()
        onProgress(0)
        // A lost acknowledgment can leave a complete remote file. Verify it before sending again.
        if (exists(remoteName, ::checkActive)) {
            val expected = archive.inputStream().use { digest(it, ::checkActive) }
            val existing = remoteDigest(remoteName, ::checkActive)
            if (!MessageDigest.isEqual(existing, expected)) {
                throw CloudUploadException("云盘有内容不同的同名文件，请核对后重试", false)
            }
        } else {
            val link = connection("$api/upload/?path=%2F", ::checkActive) { c ->
                requireSuccess(c)
                checkedUrl(json(c) { JSONObject(it).getString("upload_link") })
            }
            val query = if (link.query.isNullOrEmpty()) "?" else "&"
            val responseName = post(link.toExternalForm() + query + "ret-json=1", archive,
                remoteName, ::checkActive, onProgress)
            if (responseName != remoteName) {
                throw CloudUploadException("云盘返回的文件名与该记录不同，请核对云盘", false)
            }
        }
        onProgress(100)
        return remoteName
    }

    private fun exists(name: String, check: () -> Unit): Boolean {
        val url = "$api/dirents/?path=%2F&t=${System.currentTimeMillis()}"
        return connection(url, check) { c ->
            requireSuccess(c)
            JsonReader(c.inputStream.bufferedReader(Charsets.UTF_8)).use { r ->
                var listed = false
                var found = false
                r.beginObject()
                while (r.hasNext()) {
                    if (r.nextName() != "dirent_list") { r.skipValue(); continue }
                    listed = true
                    r.beginArray()
                    while (r.hasNext()) {
                        check()
                        r.beginObject()
                        var fileName: String? = null
                        var directory = false
                        while (r.hasNext()) {
                            when (r.nextName()) {
                                "file_name" -> fileName = r.nextString()
                                "is_dir" -> directory = r.nextBoolean()
                                else -> r.skipValue()
                            }
                        }
                        r.endObject()
                        if (fileName == name && !directory) found = true
                    }
                    r.endArray()
                }
                r.endObject()
                if (!listed) throw CloudUploadException("云盘未返回目录清单", true)
                found
            }
        }
    }

    private fun post(url: String, archive: File, name: String, check: () -> Unit,
                     progress: (Int) -> Unit): String {
        val boundary = "RingFitness-" + UUID.randomUUID()
        val fields = buildString {
            for ((key, value) in listOf("parent_dir" to "/", "replace" to "0")) {
                append("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"\r\n\r\n$value\r\n")
            }
            append("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\n")
            append("Content-Type: application/zip\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        val end = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val size = archive.length()
        return connection(url, check) { c ->
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            c.setFixedLengthStreamingMode(fields.size.toLong() + size + end.size)
            c.outputStream.buffered(chunkSize).use { out ->
                out.write(fields)
                archive.inputStream().use { source -> writeArchive(source, out, size, check, progress) }
                check()
                out.write(end)
            }
            requireSuccess(c)
            json(c) { JSONArray(it).getJSONObject(0).getString("name") }
        }
    }

    private fun writeArchive(input: InputStream, output: OutputStream, size: Long,
                             check: () -> Unit, progress: (Int) -> Unit) {
        val buffer = ByteArray(chunkSize)
        var written = 0L
        var last = 0
        while (true) {
            check()
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            written += n
            val percent = (written * 100 / size).toInt().coerceAtMost(99)
            if (percent > last) { last = percent; progress(percent) }
        }
        if (written != size) throw IOException("准备上传的文件在传输期间发生变化")
    }

    private fun remoteDigest(name: String, check: () -> Unit): ByteArray {
        var url = URL("$origin/d/$share/files/?p=%2F$name&dl=1")
        // The share download endpoint can redirect to a short-lived file URL.
        repeat(6) {
            connection(url.toExternalForm(), check) { c ->
                if (c.responseCode in listOf(301, 302, 303, 307, 308)) {
                    val location = c.getHeaderField("Location") ?: throw IOException("云盘下载跳转缺少地址")
                    url = checkedUrl(URL(url, location).toExternalForm())
                } else {
                    requireSuccess(c)
                    if (c.contentType.orEmpty().startsWith("text/html", ignoreCase = true)) {
                        throw CloudUploadException("无法从共享目录校验已有文件，请检查下载权限", false)
                    }
                    return c.inputStream.use { digest(it, check) }
                }
            }
        }
        throw IOException("云盘下载跳转次数过多")
    }

    private fun digest(input: InputStream, check: () -> Unit): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(chunkSize)
        while (true) {
            check()
            val n = input.read(buffer)
            if (n < 0) return hash.digest()
            hash.update(buffer, 0, n)
        }
    }

    private inline fun <T> connection(url: String, check: () -> Unit, block: (HttpURLConnection) -> T): T {
        check()
        val c = open(checkedUrl(url))
        active = c
        try {
            check()
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = 20_000
            c.readTimeout = 120_000
            c.setRequestProperty("User-Agent", "RingFitness-Android/1.0")
            c.setRequestProperty("Accept", "*/*")
            return block(c)
        } finally {
            c.disconnect()
            active = null
        }
    }

    private fun checkedUrl(value: String): URL {
        val uri = try { URI(value) } catch (_: Exception) { null }
        if (uri == null || !uri.scheme.equals("https", true) || !uri.host.equals(host, true)
            || uri.port !in listOf(-1, 443) || uri.rawUserInfo != null || uri.rawFragment != null) {
            throw CloudUploadException("云盘返回了无效的目标地址", false)
        }
        return uri.toURL()
    }

    private fun requireSuccess(c: HttpURLConnection) {
        val code = c.responseCode
        if (code in 200..299) return
        val retryable = code == 408 || code == 425 || code == 429 || code >= 500
        val message = when (code) {
            401, 403 -> "云盘拒绝访问，请检查共享目录的上传权限"
            404, 410 -> "云盘共享目录或临时链接不可用"
            413 -> "这份记录超过云盘单文件限制"
            else -> "云盘请求失败（HTTP $code）"
        }
        throw CloudUploadException(message, retryable)
    }

    private fun <T> json(c: HttpURLConnection, parse: (String) -> T): T {
        val text = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        return try { parse(text) } catch (_: JSONException) {
            throw CloudUploadException("云盘未返回有效回执，可重试以核对记录", true)
        }
    }

    private companion object {
        const val chunkSize = 64 * 1024
        const val host = "cloud.tsinghua.edu.cn"
        const val origin = "https://$host"
        val sessionName = Regex("R1_H10_[A-Za-z0-9_-]{1,160}\\.zip")
    }
}
