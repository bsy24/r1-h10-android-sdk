package com.ringfitness.capture.demo

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.DataInputStream
import java.io.File
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class CloudTransportTest {
    private lateinit var server: ServerSocket
    private lateinit var responder: Thread
    private lateinit var transport: CloudTransport
    private lateinit var file: File
    private val host = "cloud.tsinghua.edu.cn"
    private val name = "R1_H10_1234_test.zip"
    private val posted = AtomicInteger()
    @Volatile private var remote: ByteArray? = null
    @Volatile private var ack = true
    @Volatile private var uploadUrl = "https://cloud.tsinghua.edu.cn/test-receiver"
    @Volatile private var multipart: ByteArray? = null
    @Volatile private var contentType: String? = null

    @Before fun setup() {
        file = File.createTempFile("upload-test-", ".zip")
        zip("session.json")
        server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        responder = thread(isDaemon = true, name = "mock-cloud") {
            try { while (!server.isClosed) server.accept().use(::respond) }
            catch (e: SocketException) { if (!server.isClosed) throw e }
        }
        transport = CloudTransport(share = "test-folder") { target ->
            assertEquals(host, target.host)
            URL("http://127.0.0.1:${server.localPort}" + target.file).openConnection() as HttpURLConnection
        }
    }

    @Suppress("DEPRECATION") // HTTP headers here are ISO-8859-1 and the test body is binary.
    private fun respond(socket: Socket) {
        val input = DataInputStream(socket.getInputStream().buffered())
        val path = input.readLine()?.split(' ')?.get(1)?.substringBefore('?') ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readLine() ?: return
            if (line.isEmpty()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        fun reply(status: String, body: ByteArray = byteArrayOf(), meta: String = "Content-Type: application/json") {
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 $status\r\n$meta\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(body)
            out.flush()
        }
        when {
            path.endsWith("/dirents/") -> {
                val entries = if (remote == null) "" else """{"file_name":"$name","is_dir":false}"""
                reply("200 OK", """{"dirent_list":[$entries]}""".toByteArray())
            }
            path.endsWith("/upload/") -> reply("200 OK", """{"upload_link":"$uploadUrl"}""".toByteArray())
            path == "/test-receiver" -> {
                posted.incrementAndGet()
                contentType = headers["content-type"]
                multipart = ByteArray(headers.getValue("content-length").toInt()).also { input.readFully(it) }
                remote = file.readBytes()
                if (ack) reply("200 OK", """[{"name":"$name","id":"fake"}]""".toByteArray())
                else reply("503 Service Unavailable")
            }
            path.endsWith("/files/") -> reply("302 Found", meta = "Location: https://$host/test-content")
            path == "/test-content" -> reply("200 OK", remote!!, "Content-Type: application/zip")
            else -> reply("404 Not Found")
        }
    }

    private fun zip(entry: String) {
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry(entry)); it.write("{}".toByteArray()); it.closeEntry()
        }
    }

    @After fun tearDown() { server.close(); responder.join(1000); file.delete() }

    @Test fun unconfiguredBuildDoesNotContactAnyCloudFolder() {
        val localOnly = CloudTransport(share = "") { error("Unexpected network access") }
        val error = assertThrows(CloudUploadException::class.java) { localOnly.upload(file, name) }
        assertFalse(error.retryable)
        assertTrue(error.message.orEmpty().contains("未配置云盘"))
        assertEquals(0, posted.get())
    }

    @Test fun sendsExactlyTheSelectedSessionAndResolvesLostAcknowledgment() {
        ack = false
        val progress = mutableListOf<Int>()
        val error = assertThrows(CloudUploadException::class.java) {
            transport.upload(file, name, onProgress = progress::add)
        }
        assertTrue(error.retryable)
        assertFalse(100 in progress)
        val bytes = multipart!!
        val boundary = contentType!!.substringAfter("boundary=")
        val text = bytes.toString(Charsets.ISO_8859_1)
        assertTrue(text.contains("name=\"parent_dir\"\r\n\r\n/\r\n"))
        assertTrue(text.contains("name=\"replace\"\r\n\r\n0\r\n"))
        assertTrue(text.contains("name=\"file\"; filename=\"$name\""))
        val prefix = "Content-Type: application/zip\r\n\r\n"
        val start = text.indexOf(prefix) + prefix.length
        val end = text.lastIndexOf("\r\n--$boundary--")
        assertArrayEquals(file.readBytes(), bytes.copyOfRange(start, end))
        assertEquals(name, transport.upload(file, name, onProgress = progress::add))
        assertEquals(1, posted.get())
        assertEquals(100, progress.last())
    }

    @Test fun verifiesAcknowledgmentAndRefusesExistingFileWithDifferentContents() {
        val progress = mutableListOf<Int>()
        assertEquals(name, transport.upload(file, name, onProgress = progress::add))
        assertEquals(1, posted.get())
        assertTrue(progress.first() == 0 && progress.last() == 100)
        remote = "a different archive".toByteArray()
        val error = assertThrows(CloudUploadException::class.java) { transport.upload(file, name) }
        assertFalse(error.retryable)
        assertEquals(1, posted.get())
    }

    @Test fun rejectsForeignReceiversCancellationAndApplicationPackages() {
        for (target in listOf("https://other.example.com/test", "http://$host/test", "https://$host:444/test",
            "https://somebody@$host/test")) {
            uploadUrl = target
            val error = assertThrows(CloudUploadException::class.java) { transport.upload(file, name) }
            assertFalse(error.retryable)
        }
        assertThrows(InterruptedIOException::class.java) { transport.upload(file, name, isCancelled = { true }) }
        ZipOutputStream(file.outputStream()).use {
            for (entry in listOf("session.json", "AndroidManifest.xml")) {
                it.putNextEntry(ZipEntry(entry)); it.closeEntry()
            }
        }
        assertThrows(CloudUploadException::class.java) { transport.upload(file, name) }
        assertEquals(0, posted.get())
    }
}
