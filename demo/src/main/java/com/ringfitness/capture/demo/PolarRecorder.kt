package com.ringfitness.capture.demo

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class PolarSnapshot(
    val connected: Boolean,
    val ecgSamples: Long,
    val hr: Int?,
    val rrMs: Double?,
    val wave: List<Int>,
    val issue: String? = null,
    val accSamples: Long = 0
)

private fun uuid(value: String) = UUID.fromString(value)
private val pmdService = uuid("fb005c80-02e7-f387-1cad-8acd2d8df0c8")
private val pmdControl = uuid("fb005c81-02e7-f387-1cad-8acd2d8df0c8")
private val pmdData = uuid("fb005c82-02e7-f387-1cad-8acd2d8df0c8")
private val hrService = uuid("0000180d-0000-1000-8000-00805f9b34fb")
private val hrMeasure = uuid("00002a37-0000-1000-8000-00805f9b34fb")
private val ccc = uuid("00002902-0000-1000-8000-00805f9b34fb")
private const val startOpcode = 2
private const val stopOpcode = 3
private fun sinceBoot() = SystemClock.elapsedRealtime()
private fun ByteArray.u(i: Int) = this[i].toInt() and 255
private fun ByteArray.u16(i: Int) = u(i) or (u(i + 1) shl 8)
private fun ByteArray.hex(): String {
    val alphabet = "0123456789abcdef"
    val out = StringBuilder(size * 2)
    for (b in this) {
        val n = b.toInt() and 255
        out.append(alphabet[n ushr 4]).append(alphabet[n and 15])
    }
    return out.toString()
}

private class BleProblem(message: String) : Exception(message)
private class RequestedStop : Exception()
private enum class Signal { LINK, SERVICES, MTU, CCC, WRITE, VALUE }
private data class Packet(
    val signal: Signal,
    val id: UUID? = null,
    val status: Int = 0,
    val number: Int = 0,
    val bytes: ByteArray = byteArrayOf(),
    val mono: Long = SystemClock.elapsedRealtimeNanos(),
    val utc: Long = System.currentTimeMillis()
)

// One inbox per connection. An obsolete GATT callback can never complete a new operation.
private class Inbox : BluetoothGattCallback() {
    val queue = LinkedBlockingQueue<Packet>(1024)
    val overflow = AtomicBoolean(false)
    private fun post(packet: Packet) {
        if (!queue.offer(packet)) overflow.set(true)
    }
    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) =
        post(Packet(Signal.LINK, status = status, number = newState))
    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) =
        post(Packet(Signal.SERVICES, status = status))
    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) =
        post(Packet(Signal.MTU, status = status, number = mtu))
    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
        post(Packet(Signal.CCC, descriptor.characteristic.uuid, status))
    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
        post(Packet(Signal.WRITE, characteristic.uuid, status))
    @Deprecated("Android 12 and earlier")
    @Suppress("DEPRECATION")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) =
        post(Packet(Signal.VALUE, characteristic.uuid, bytes = characteristic.value?.copyOf() ?: byteArrayOf()))
    override fun onCharacteristicChanged(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray
    ) = post(Packet(Signal.VALUE, characteristic.uuid, bytes = value.copyOf()))
}

private class PolarFiles(private val directory: File) : Closeable {
    private val writers = mutableListOf<BufferedWriter>()
    lateinit var frames: BufferedWriter
    lateinit var ecg: BufferedWriter
    lateinit var acc: BufferedWriter
    lateinit var hr: BufferedWriter
    lateinit var rr: BufferedWriter
    private lateinit var events: BufferedWriter
    private fun open(name: String, header: String): BufferedWriter {
        val file = File(directory, name)
        check(file.createNewFile()) { "Polar file already exists: " + file.name }
        val writer = file.bufferedWriter()
        writers.add(writer)
        writer.appendLine(header)
        return writer
    }
    fun prepare() {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create Polar session directory" }
        events = open("polar_events.csv", "elapsed_ns,utc_ms,event,detail")
        frames = open("polar_frames.csv", "frame_index,connection,rx_elapsed_ns,rx_utc_ms,channel,raw_hex")
        ecg = open("ecg.csv", "sample_index,frame_index,segment,sensor_est_ns,ecg_uv")
        acc = open("acc.csv", "sample_index,frame_index,segment,sensor_est_ns,x_mg,y_mg,z_mg")
        hr = open("hr.csv", "frame_index,rx_elapsed_ns,rx_utc_ms,flags,hr_bpm,contact_detected,energy_kj,rr_count")
        rr = open("rr.csv", "frame_index,rx_elapsed_ns,rx_utc_ms,interval_index,rr_1024s,rr_ms")
        flush()
    }
    fun event(name: String, detail: String = "") {
        val escaped = detail.replace("\"", "\"\"").replace('\n', ' ').replace('\r', ' ')
        events.appendLine("" + SystemClock.elapsedRealtimeNanos() + "," + System.currentTimeMillis() +
            "," + name + ",\"" + escaped + "\"")
        events.flush()
    }
    fun flush() = writers.forEach { it.flush() }
    override fun close() {
        var failure: Exception? = null
        for (writer in writers.asReversed()) {
            try { writer.close() } catch (e: Exception) { if (failure == null) failure = e }
        }
        failure?.let { throw it }
    }
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION") // Legacy write/descriptor calls support the project's Android 11 minimum.
class PolarRecorder(
    context: Context,
    private val address: String,
    private val directory: File,
    private val onUpdate: (PolarSnapshot) -> Unit
) : Closeable {
    private val app = context.applicationContext
    private val stopping = AtomicBoolean(false)
    private val ready = CompletableFuture<Unit>()
    private val lifecycle = Any()
    private var thread: Thread? = null

    // From here on, mutable capture state belongs to the single writer thread.
    private lateinit var files: PolarFiles
    private val wave = ArrayDeque<Int>(390)
    private class StreamState {
        var samples = 0L
        var segment = 0L
        var lastSensor: Long? = null
        var lastRx = 0L
        fun cut() {
            if (lastSensor != null) segment++
            lastSensor = null
        }
    }
    private val streams = H10Stream.entries.associateWith { StreamState() }
    private var frames = 0L
    private var connection = 0
    private var latestHr: Int? = null
    private var latestRr: Double? = null
    private var connected = false
    private var lastFlush = 0L
    private var terminalError: Exception? = null

    fun start() {
        synchronized(lifecycle) {
            check(!stopping.get() && thread == null) { "Polar recorder already started or closed" }
            thread = Thread(::runRecorder, "Polar-H10-collector").also { it.start() }
        }
        try {
            ready.get()
        } catch (e: Exception) {
            close()
            throw (if (e is ExecutionException) e.cause as? Exception ?: e else e)
        }
    }

    override fun close() {
        val worker = synchronized(lifecycle) { stopping.set(true); thread }
        if (worker != null && worker !== Thread.currentThread()) {
            worker.join()
            terminalError?.let { throw it }
        }
    }

    private fun publish(issue: String? = null) {
        val snapshot = PolarSnapshot(connected, streams.getValue(H10Stream.ECG).samples, latestHr, latestRr,
            wave.toList(), issue, streams.getValue(H10Stream.ACC).samples)
        try { onUpdate(snapshot) } catch (ignored: RuntimeException) { android.util.Log.e("PolarRecorder", "Observer failed", ignored) }
    }

    private fun runRecorder() {
        var failure: Exception? = null
        try {
            files = PolarFiles(directory)
            files.use {
                it.prepare()
                it.event("begin", "$address ECG 130 Hz 14 bit, ACC 200 Hz 16 bit ±8 g; H10 tail ns, Android elapsedRealtime ns and UTC ms")
                try {
                    recordConnections()
                } catch (_: RequestedStop) {
                    // An intentional close interrupts both discovery and acquisition.
                } catch (e: Exception) {
                    it.event("capture_error", e.message ?: e.javaClass.simpleName)
                    throw e
                } finally {
                    it.event("end", "ecg_samples=${streams.getValue(H10Stream.ECG).samples}, acc_samples=${streams.getValue(H10Stream.ACC).samples}")
                }
            }
        } catch (e: Exception) {
            failure = e
            terminalError = e
        } finally {
            connected = false
            wave.clear()
            latestHr = null
            latestRr = null
            publish(failure?.message)
            if (!ready.isDone) ready.completeExceptionally(failure ?: IllegalStateException("Polar stopped before receiving ECG and ACC"))
        }
    }

    private fun recordConnections() {
        val mgr = app.getSystemService(BluetoothManager::class.java)
        val adapter = mgr?.adapter ?: throw BleProblem("Bluetooth adapter unavailable")
        val device = adapter.getRemoteDevice(address)
        while (!stopping.get()) {
            connection++
            files.event("connect_attempt", address + " connection=" + connection)
            val linkFailure = try {
                if (!adapter.isEnabled) throw BleProblem("手机蓝牙已关闭")
                Session(device, sinceBoot() + 65_000).run()
                continue
            } catch (e: BleProblem) {
                e.message ?: "H10 连接中断"
            } catch (e: SecurityException) {
                "H10 蓝牙访问受限，请检查附近设备权限"
            }
            if (stopping.get()) break
            connected = false
            latestHr = null
            latestRr = null
            streams.values.forEach { it.cut() }
            wave.clear()
            files.event("connection_gap", linkFailure)
            files.flush()
            publish(linkFailure)
            val waitUntil = sinceBoot() + 2_000
            while (!stopping.get() && sinceBoot() < waitUntil) Thread.sleep(100)
        }
    }

    private inner class Session(val device: BluetoothDevice, val startDeadline: Long) {
        val inbox = Inbox()
        var gatt: BluetoothGatt? = null
        var cp: BluetoothGattCharacteristic? = null
        var pending: H10Stream? = null
        var pendingOpcode = 0
        var pendingStatus: Int? = null
        val owned = linkedSetOf<H10Stream>()
        var linkUp = false
        val beforeStartAck = mutableListOf<Pair<Packet, Long>>()
        var lastHrRx = 0L
        var lastRrRx = 0L
        var warnedHr = false
        var warnedRr = false

        fun run() {
            try {
                val client = device.connectGatt(app, false, inbox, BluetoothDevice.TRANSPORT_LE)
                    ?: throw BleProblem("connectGatt returned no client")
                gatt = client
                awaitSignal(Signal.LINK, timeout = 18_000)
                enqueue(client.discoverServices(), "discover services")
                awaitSignal(Signal.SERVICES)
                val service = client.getService(pmdService) ?: throw BleProblem("Polar PMD service missing")
                val control = service.getCharacteristic(pmdControl) ?: throw BleProblem("PMD control missing")
                cp = control
                val data = service.getCharacteristic(pmdData) ?: throw BleProblem("PMD ECG data missing")
                val hrs = client.getService(hrService)?.getCharacteristic(hrMeasure)
                    ?: throw BleProblem("Heart Rate Measurement missing")
                enqueue(client.requestMtu(247), "request MTU")
                val mtu = awaitSignal(Signal.MTU).number
                files.event("mtu", mtu.toString())
                if (mtu < 70) throw BleProblem("MTU below Polar PMD minimum: " + mtu)
                subscribe(client, control, preferIndication = true)
                subscribe(client, data, preferIndication = false)
                subscribe(client, hrs, preferIndication = false)
                for (stream in H10Stream.entries) {
                    if (stopping.get()) throw RequestedStop()
                    command(client, control, stream, startOpcode)
                }
                val firstDeadline = minOf(startDeadline, sinceBoot() + 8_000)
                while (streams.values.any { it.lastRx == 0L }) {
                    val missing = streams.filterValues { it.lastRx == 0L }.keys.joinToString()
                    next(firstDeadline, "first valid $missing frame")
                }
                connected = true
                files.event("ecg_receiving", "connection=" + connection)
                files.event("acc_receiving", "connection=$connection, rate_hz=200, resolution=16, range_g=8")
                files.flush()
                publish()
                ready.complete(Unit)
                val established = SystemClock.elapsedRealtimeNanos()
                while (!stopping.get()) {
                    next(sinceBoot() + 1000, "receive", pollOnly = true)
                    val now = SystemClock.elapsedRealtimeNanos()
                    for ((stream, state) in streams) {
                        if (now - state.lastRx > 7_000_000_000L) throw BleProblem("No valid $stream frame for 7 s")
                    }
                    if (!warnedHr && now - maxOf(established, lastHrRx) > 8_000_000_000L) {
                        warnedHr = true
                        latestHr = null
                        latestRr = null
                        files.event("hrs_stalled", "No Heart Rate Measurement for 8 s")
                        publish("未收到心率通知")
                    }
                    if (!warnedHr && !warnedRr && now - maxOf(established, lastRrRx) > 10_000_000_000L) {
                        warnedRr = true
                        files.event("rr_stalled", "No RR interval for 10 s")
                        publish("已连续 10 秒未收到 RR 间期")
                    }
                    if (sinceBoot() - lastFlush >= 2_000) {
                        files.flush()
                        lastFlush = sinceBoot()
                    }
                }
            } finally {
                try {
                    val client = gatt
                    val control = cp
                    if (client != null && control != null) {
                        val stopFailures = mutableListOf<String>()
                        for (stream in owned.toList().asReversed()) {
                            if (!linkUp) break
                            try {
                                command(client, control, stream, stopOpcode)
                                files.event("pmd_stop", "$stream status=0")
                            } catch (e: BleProblem) {
                                stopFailures += "$stream ${e.message}"
                            } catch (e: SecurityException) {
                                stopFailures += "$stream ${e.message}"
                            }
                        }
                        if (stopFailures.isNotEmpty()) {
                            val detail = stopFailures.joinToString()
                            files.event("stop_unconfirmed", detail)
                            if (stopping.get()) throw IOException("H10 STOP unconfirmed: $detail")
                        }
                    }
                } finally {
                    streams.values.forEach { it.lastRx = 0L }
                    try {
                        try { gatt?.disconnect() } finally { gatt?.close() }
                    } catch (e: RuntimeException) {
                        // A powered-down adapter can invalidate the handle before cleanup.
                        files.event("gatt_close_error", e.message.orEmpty())
                    }
                }
            }
        }

        fun enqueue(ok: Boolean, operation: String) {
            if (!ok) throw BleProblem("GATT refused to queue " + operation)
        }

        fun subscribe(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, preferIndication: Boolean) {
            val props = characteristic.properties
            val indicate = props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
            val notify = props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            val mode = when {
                indicate && (preferIndication || !notify) -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                notify -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                else -> throw BleProblem("Characteristic has no notification capability: " + characteristic.uuid)
            }
            val descriptor = characteristic.getDescriptor(ccc) ?: throw BleProblem("Missing CCC: " + characteristic.uuid)
            enqueue(client.setCharacteristicNotification(characteristic, true), "enable notifications")
            descriptor.value = mode
            enqueue(client.writeDescriptor(descriptor), "write CCC")
            awaitSignal(Signal.CCC, characteristic.uuid)
        }

        fun send(client: BluetoothGatt, control: BluetoothGattCharacteristic, command: ByteArray) {
            control.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            control.value = command
            enqueue(client.writeCharacteristic(control), "PMD command " + command.u(0))
            files.event("pmd_write", command.hex())
        }

        fun awaitSignal(signal: Signal, id: UUID? = null, timeout: Long = 7_000): Packet {
            val deadline = minOf(startDeadline, sinceBoot() + timeout)
            while (true) {
                val p = next(deadline, signal.name) ?: continue
                if (p.signal == signal && (id == null || p.id == id)) return p
            }
        }

        fun command(client: BluetoothGatt, control: BluetoothGattCharacteristic, stream: H10Stream, op: Int) {
            val starting = op == startOpcode
            val deadline = if (starting) minOf(startDeadline, sinceBoot() + 7_000) else sinceBoot() + 2_000
            pending = stream
            pendingOpcode = op
            pendingStatus = null
            try {
                send(client, control, if (starting) stream.startCommand() else stream.stopCommand())
                // Either Android's write callback or the PMD reply can arrive first.
                // Resolve in-flight STARTs before stopping so we only stop streams we own.
                var written = false
                while (!written || pendingStatus == null) {
                    val p = next(deadline, "$stream PMD command $op", stoppingAllowed = true) ?: continue
                    if (p.signal == Signal.WRITE && p.id == pmdControl) written = true
                }
                if (pendingStatus != 0) throw BleProblem("$stream PMD command $op rejected with status $pendingStatus")
            } finally {
                pending = null
                beforeStartAck.clear()
            }
        }

        fun next(deadline: Long, operation: String, pollOnly: Boolean = false, stoppingAllowed: Boolean = false): Packet? {
            if (stopping.get() && !stoppingAllowed) throw RequestedStop()
            if (inbox.overflow.getAndSet(false)) throw BleProblem("Android callback queue overflow; frames lost")
            val left = deadline - sinceBoot()
            if (left <= 0) throw BleProblem("Timeout waiting for " + operation)
            val packet = inbox.queue.poll(minOf(200L, left), TimeUnit.MILLISECONDS)
            if (packet == null) {
                if (!pollOnly && sinceBoot() >= deadline) throw BleProblem("Timeout waiting for " + operation)
                return null
            }
            if (packet.signal == Signal.LINK) {
                linkUp = packet.status == 0 && packet.number == BluetoothProfile.STATE_CONNECTED
                if (!linkUp) throw BleProblem("Bluetooth disconnected: status " + packet.status + " state " + packet.number)
            }
            if (packet.status != 0) throw BleProblem("GATT " + packet.signal + " status " + packet.status)
            if (packet.signal == Signal.VALUE) receive(packet)
            return packet
        }

        fun receive(p: Packet) {
            val name = when (p.id) {
                pmdData -> "PMD_DATA"
                pmdControl -> "PMD_CONTROL"
                hrMeasure -> "HRS"
                else -> return
            }
            val index = frames++
            files.frames.appendLine("" + index + "," + connection + "," + p.mono + "," + p.utc + "," + name + "," + p.bytes.hex())
            when (p.id) {
                pmdControl -> {
                    val stream = pending ?: return
                    val status = h10ResponseStatus(p.bytes, pendingOpcode, stream) ?: return
                    if (pendingStatus != null) return
                    pendingStatus = status
                    if (status != 0) return
                    if (pendingOpcode == startOpcode) {
                        owned.add(stream)
                        for ((frame, frameIndex) in beforeStartAck) decodePmd(stream, frame, frameIndex)
                        beforeStartAck.clear()
                    } else if (pendingOpcode == stopOpcode) {
                        owned.remove(stream)
                    }
                }
                pmdData -> {
                    val stream = H10Stream.fromId(p.bytes.firstOrNull()?.toInt() ?: -1) ?: return
                    if (stream in owned) {
                        decodePmd(stream, p, index)
                    } else if (pending == stream && pendingOpcode == startOpcode && pendingStatus == null) {
                        if (beforeStartAck.size == 32) throw BleProblem("PMD START unconfirmed after 32 notifications")
                        beforeStartAck.add(p to index)
                    }
                }
                hrMeasure -> if (decodeHr(p, index)) {
                    lastHrRx = p.mono
                    warnedHr = false
                    if (latestRr != null) {
                        lastRrRx = p.mono
                        warnedRr = false
                    }
                }
            }
        }
    }

    private fun decodePmd(stream: H10Stream, p: Packet, index: Long) {
        val state = streams.getValue(stream)
        val frame = try { H10Frame.decode(p.bytes, stream) } catch (e: IllegalArgumentException) {
            state.cut()
            if (stream == H10Stream.ECG) wave.clear()
            files.event("unsupported_or_invalid_${stream.name.lowercase()}_gap", "frame=$index, ${e.message}")
            publish("$stream 帧格式或时间戳异常，已标记缺口")
            return
        }
        val previous = state.lastSensor
        if (previous != null) {
            val step = frame.sampleTime(0) - previous
            if (step <= 0 || step > stream.offsetNs(2)) {
                files.event("sensor_time_gap", "$stream frame=$index, boundary_ns=$step")
                state.cut()
                if (stream == H10Stream.ECG) wave.clear()
                publish("$stream 时间戳不连续，已标记缺口")
            }
        }
        for (row in 0 until frame.count) {
            val prefix = "${state.samples},$index,${state.segment},${frame.sampleTime(row)},"
            if (stream == H10Stream.ECG) {
                val uv = frame.ecgUv(row)
                files.ecg.appendLine(prefix + uv)
                if (wave.size == 390) wave.removeFirst()
                wave.addLast(uv)
            } else {
                files.acc.appendLine("$prefix${frame.accMg(row, 0)},${frame.accMg(row, 1)},${frame.accMg(row, 2)}")
            }
            state.samples++
        }
        state.lastSensor = frame.tailNs
        state.lastRx = p.mono
        // Waveform and counters are published at the ECG packet rate; do not redraw at 200 Hz.
        if (connected && stream == H10Stream.ECG) publish()
    }

    private fun decodeHr(p: Packet, index: Long): Boolean {
        val b = p.bytes
        val flags = if (b.isEmpty()) 0 else b.u(0)
        val wide = flags and 1 != 0
        val hasEnergy = flags and 8 != 0
        val hasRr = flags and 16 != 0
        val rrOffset = 1 + (if (wide) 2 else 1) + (if (hasEnergy) 2 else 0)
        if (b.size < rrOffset || (hasRr && (b.size - rrOffset < 2 || (b.size - rrOffset) % 2 != 0)) ||
            (!hasRr && b.size != rrOffset)) {
            files.event("invalid_hrs_gap", "frame=" + index)
            latestRr = null
            latestHr = null
            if (connected) publish("心率通知格式异常")
            return false
        }
        val bpm = if (wide) b.u16(1) else b.u(1)
        val contact = if (flags and 4 != 0) ((flags and 2) != 0).toString() else ""
        val energy = if (hasEnergy) b.u16(rrOffset - 2).toString() else ""
        val n = (b.size - rrOffset) / 2
        val prefix = "" + index + "," + p.mono + "," + p.utc + ","
        files.hr.appendLine(prefix + flags + "," + bpm + "," + contact + "," + energy + "," + n)
        latestHr = bpm
        latestRr = null
        for (i in 0 until n) {
            val raw = b.u16(rrOffset + 2 * i)
            val ms = raw * (1000.0 / 1024.0)
            files.rr.appendLine(prefix + i + "," + raw + "," + ms)
            latestRr = ms
        }
        if (connected) publish()
        return true
    }
}
