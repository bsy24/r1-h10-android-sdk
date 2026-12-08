@file:Suppress("DEPRECATION", "MissingPermission")
package com.ringfitness.capture

import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.Manifest
import android.os.Build
import android.os.SystemClock
import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Blocking API: call on a worker thread. One command in flight, bounded waits.
 * close() disconnects only; it never sends STOP or DELETE. */
class R1CaptureClient(private val context:Context): AutoCloseable {
    private val service=UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    private val writeId=UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    private val notifyId=UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    private val ccc=UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private var gatt:BluetoothGatt?=null
    private var write:BluetoothGattCharacteristic?=null
    @Volatile private var maxReadBytes = 0
    var imuRateHz: Int = 0
        private set
    var maxDurationMinutes: Int = 0
        private set
    private var ready=CompletableFuture<Unit>()
    @Volatile private var response:CompletableFuture<ByteArray>?=null
    @Volatile private var writeDone:CompletableFuture<Unit>?=null
    @Volatile private var transaction=0
    @Volatile private var operation=0
    interface LiveImuListener {
        fun onFrame(data: ByteArray)
        fun onPpgFrame(data: ByteArray) {}
        fun onFailure(error: Throwable)
    }
    @Volatile private var liveListener: LiveImuListener? = null
    private class LiveReply(val prefix: ByteArray, val result: CompletableFuture<ByteArray>) {
        @Volatile var receivedNs = 0L
    }
    @Volatile private var liveReply: LiveReply? = null
    private var clockSequence = 0
    private var negotiatedMtu = 0
    class RingError(val code:Int):Exception("R1 错误 $code · " + when(code) {
        -2 -> "未找到记录"
        -16 -> "戒指忙，请取出充电盒并检查其他任务"
        -22 -> "参数不符合固件协议"
        -28 -> "记录空间不足"
        -93 -> "采集协议版本不兼容"
        -110 -> "采集或设备操作超时"
        -122 -> "单条记录超出固件存储缓冲"
        else -> "设备拒绝操作"
    })
    data class Session(val id:Long,val status:Int,val mode:Int,val bytes:Long,val utc:Long,val duration:Long)
    private fun fail(e:Throwable){
        ready.completeExceptionally(e)
        response?.completeExceptionally(e)
        writeDone?.completeExceptionally(e)
        liveReply?.result?.completeExceptionally(e)
        liveListener?.onFailure(e)
    }
    private val callback=object:BluetoothGattCallback(){
        override fun onConnectionStateChange(g:BluetoothGatt,status:Int,state:Int){
            if(status!=BluetoothGatt.GATT_SUCCESS || state==BluetoothProfile.STATE_DISCONNECTED)fail(IllegalStateException("BLE disconnected ($status)"))
            else if(state==BluetoothProfile.STATE_CONNECTED && !g.discoverServices())fail(IllegalStateException("Discovery rejected"))
        }
        override fun onServicesDiscovered(g:BluetoothGatt,status:Int){
            if(status!=0){fail(IllegalStateException("Services: $status"));return}
            write=g.getService(service)?.getCharacteristic(writeId)
            if(write==null || !g.requestMtu(247))fail(IllegalStateException("NUS or MTU unavailable"))
        }
        override fun onMtuChanged(g:BluetoothGatt,mtu:Int,status:Int){
            // LIST returns 32 bytes. READ returns a 23-byte envelope plus the
            // requested data. ATT notifications have a 3-byte overhead.
            if(status!=0 || mtu<35){fail(IllegalStateException("R1 蓝牙 MTU 不足，至少需要 35（实际 $mtu）"));return}
            negotiatedMtu = mtu
            maxReadBytes = minOf(180, mtu - 3 - 23)
            val ch=g.getService(service)?.getCharacteristic(notifyId)
            val d=ch?.getDescriptor(ccc)
            if(ch==null || d==null || !g.setCharacteristicNotification(ch,true)){fail(IllegalStateException("Notify unavailable"));return}
            d.value=BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if(!g.writeDescriptor(d))fail(IllegalStateException("CCCD rejected"))
        }
        override fun onDescriptorWrite(g:BluetoothGatt,d:BluetoothGattDescriptor,status:Int){if(d.uuid==ccc){if(status==0)ready.complete(Unit)else fail(IllegalStateException("CCCD: $status"))}}
        override fun onCharacteristicWrite(g:BluetoothGatt,ch:BluetoothGattCharacteristic,status:Int){if(ch.uuid==writeId){if(status==0)writeDone?.complete(Unit)else fail(IllegalStateException("Write: $status"))}}
        override fun onCharacteristicChanged(g:BluetoothGatt,ch:BluetoothGattCharacteristic){receive(ch.uuid,ch.value)}
        override fun onCharacteristicChanged(g:BluetoothGatt,ch:BluetoothGattCharacteristic,value:ByteArray){receive(ch.uuid,value)}
    }
    private fun receive(uuid:UUID,p:ByteArray){
        if (uuid == notifyId && p.size >= 2 && liveListener != null) {
            if (p[0] == 0x21.toByte() && p[1] == 2.toByte()) {
                liveListener?.onFrame(p)
                return
            }
            if (p[0] == 0x24.toByte() && p[1] == 8.toByte()) {
                liveListener?.onPpgFrame(p)
                return
            }
            liveReply?.let { reply ->
                if (p.size >= reply.prefix.size && reply.prefix.indices.all { p[it] == reply.prefix[it] }) {
                    reply.receivedNs = SystemClock.elapsedRealtimeNanos()
                    reply.result.complete(p.copyOf())
                }
            }
        }
        if(uuid!=notifyId || p.size<10 || p[0].toInt()!=0x3a || (p[1].toInt() and 255)!=(operation or 128) || p[2].toInt()!=2 || p[3].toInt()!=0)return
        if(CaptureFormat.buffer(p).getInt(4)==transaction)response?.complete(p.copyOf())
    }
    private fun findPeripheral(adapter:BluetoothAdapter, address:String):BluetoothDevice {
        val permission = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN
                         else Manifest.permission.ACCESS_FINE_LOCATION
        val known = adapter.getRemoteDevice(address)
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return known
        val scanner = adapter.bluetoothLeScanner ?: return known
        val found = CompletableFuture<BluetoothDevice>()
        val scan = object : ScanCallback() {
            override fun onScanResult(callbackType:Int, result:ScanResult) {
                if (result.device.address.equals(address, ignoreCase=true)) found.complete(result.device)
            }
            override fun onScanFailed(errorCode:Int) { found.complete(known) }
        }
        // Use the ScanResult's actual LE address type when available. A MAC
        // string on its own does not distinguish a public from a random address.
        return try {
            scanner.startScan(scan)
            try { found.get(6,TimeUnit.SECONDS) } catch (_:TimeoutException) { known }
        } finally { scanner.stopScan(scan) }
    }
    private fun connectNus(address:String){
        check(gatt==null);ready=CompletableFuture()
        val manager=context.getSystemService(BluetoothManager::class.java)
        val adapter = checkNotNull(manager?.adapter) { "手机没有蓝牙适配器" }
        check(adapter.isEnabled) { "请先打开手机蓝牙" }
        gatt=findPeripheral(adapter,address).connectGatt(context,false,callback,BluetoothDevice.TRANSPORT_LE)
        ready.get(30,TimeUnit.SECONDS)
    }
    fun connect(address:String){
        connectNus(address)
        val cap=request(0)
        require(cap.size == 20 && cap[10].toInt() == 7 && cap[11].toInt() == 4) { "戒指不支持 RFC4 离线采集" }
        val fields = CaptureFormat.buffer(cap)
        val imuHz = fields.getShort(12).toInt()
        val ppgHz = fields.getShort(14).toInt()
        require(CaptureFormat.supportedImuRate(imuHz) && ppgHz == 25) { "不支持戒指配置 IMU ${imuHz} Hz / PPG ${ppgHz} Hz" }
        val maxDurationMs = fields.getInt(16).toLong() and 0xffffffffL
        require(maxDurationMs >= 60_000L) { "戒指上报的录制上限不足一分钟" }
        maxDurationMinutes = minOf(240L, maxDurationMs / 60_000L).toInt()
        imuRateHz = imuHz
    }
    fun connectLiveImu(address: String, listener: LiveImuListener) {
        liveListener = listener
        connectNus(address)
        require(negotiatedMtu >= 132) { "10 帧六轴 IMU 通知需要蓝牙 MTU 至少 132，当前为 $negotiatedMtu" }
    }

    @Synchronized private fun liveCommand(command: ByteArray, replyPrefix: ByteArray?,
        timing: ((Long, Long) -> Unit)? = null): ByteArray {
        check(liveListener != null) { "在线 IMU 未连接" }
        val g = checkNotNull(gatt)
        val ch = checkNotNull(write)
        val reply = replyPrefix?.let { LiveReply(it, CompletableFuture()) }
        val written = CompletableFuture<Unit>()
        liveReply = reply
        writeDone = written
        try {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = command
            val sentNs = SystemClock.elapsedRealtimeNanos()
            check(g.writeCharacteristic(ch)) { "戒指蓝牙写入被拒绝" }
            written.get(8, TimeUnit.SECONDS)
            if (reply == null) return byteArrayOf()
            val data = reply.result.get(8, TimeUnit.SECONDS)
            timing?.invoke(sentNs, reply.receivedNs)
            return data
        } finally {
            liveReply = null
            writeDone = null
        }
    }
    fun liveImuRuntime(): ByteArray = liveCommand(byteArrayOf(0x2c, 3), byteArrayOf(0x2c, 4, 1))
    data class LiveClockAnchor(val uptimeMs: Long, val requestElapsedNs: Long, val replyElapsedNs: Long)

    @Synchronized fun readLiveClock(): LiveClockAnchor {
        clockSequence = (clockSequence + 1) and 0xffff
        val command = CaptureFormat.buffer(ByteArray(4)).put(0x23).put(3).putShort(clockSequence.toShort()).array()
        val prefix = command.copyOf().also { it[1] = 4 }
        var sent = 0L
        var received = 0L
        val data = liveCommand(command, prefix) { a, b -> sent = a; received = b }
        require(data.size == 12 && received >= sent) { "戒指校时应答无效" }
        val uptime = CaptureFormat.buffer(data).getLong(4)
        require(uptime >= 0) { "戒指开机时钟无效" }
        return LiveClockAnchor(uptime, sent, received)
    }

    private fun startLiveSensor(cmd: ByteArray) {
        val reply = liveCommand(cmd, byteArrayOf(0x3b, 0x87.toByte(), 1, cmd[0], 0))
        require(reply.size == 7) { "戒指启动推流应答长度错误" }
        val result = CaptureFormat.buffer(reply).getShort(5).toInt()
        if (result != 0) throw RingError(result)
    }
    fun startLiveImu200(){
        val cmd = CaptureFormat.buffer(ByteArray(12)).apply {
            put(0x21); put(0); putShort(200); putShort(200); putShort(2000)
            put(16); put(10); put(0); put(0)
        }.array()
        startLiveSensor(cmd)
    }
    fun startLiveGreenPpg() = startLiveSensor(byteArrayOf(0x24, 0, 0, 1, 1, 2))
    fun stopLiveGreenPpg() { liveCommand(byteArrayOf(0x24, 1), null) }
    fun stopLiveImu() { liveCommand(byteArrayOf(0x21, 1), null) }
    @Synchronized private fun request(op:Int,payload:ByteArray=byteArrayOf()):ByteArray{
        val g=checkNotNull(gatt);val ch=checkNotNull(write)
        operation=op;transaction++;val future=CompletableFuture<ByteArray>();response=future
        val written=CompletableFuture<Unit>();writeDone=written
        val packet=CaptureFormat.buffer(ByteArray(8+payload.size)).put(0x3a).put(op.toByte()).put(2).put(0).putInt(transaction).put(payload).array()
        ch.writeType=BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;ch.value=packet
        try {
            check(g.writeCharacteristic(ch)){"BLE write rejected"};written.get(15,TimeUnit.SECONDS)
            val reply=future.get(30,TimeUnit.SECONDS);val err=CaptureFormat.buffer(reply).getShort(8).toInt()
            if(err!=0)throw RingError(err);return reply
        } finally {response=null;writeDone=null}
    }
    fun start(durationMinutes:Int=240):Long = start(durationMinutes, System.currentTimeMillis())

    fun start(durationMinutes:Int, startUtcMs:Long):Long{
        require(durationMinutes in 1..240)
        val p=CaptureFormat.buffer(ByteArray(12)).putLong(startUtcMs).putInt(durationMinutes*60000).array()
        return CaptureFormat.buffer(request(2,p)).getInt(10).toLong() and 0xffffffffL
    }
    fun stop(){request(3)}
    fun status():ByteArray=request(1).also { require(it.size==31) { "R1 状态包长度错误" } }
    fun list():List<Session>{
        val result=mutableListOf<Session>()
        for(i in 0..255){
            val r=try{request(4,byteArrayOf(i.toByte()))}catch(e:RingError){if(e.code==-2)break else throw e}
            require(r.size==32);val b=CaptureFormat.buffer(r);b.position(10)
            result+=Session(CaptureFormat.u32(b),b.get().toInt() and 255,b.get().toInt() and 255,CaptureFormat.u32(b),b.long,CaptureFormat.u32(b))
        };return result
    }
    /** Partial file is bound to device/session/UTC/length. Reconnect then call again to resume. */
    fun download(session:Session,directory:File,progress:(Long,Long)->Unit={_,_->}):File{
        require(session.status!=0 && session.mode==7 && session.bytes>0)
        directory.mkdirs()
        val identity="${gatt!!.device.address.replace(":", "")}_${session.id}_${session.utc}_${session.bytes}"
        val part=File(directory,"$identity.partial");val done=File(directory,"$identity.rfc4")
        if(done.exists()){require(done.length()==session.bytes);return done}
        RandomAccessFile(part,"rw").use{file->
            require(file.length()<=session.bytes);var offset=file.length();file.seek(offset)
            while(offset<session.bytes){
                val chunk = minOf(maxReadBytes.toLong(),session.bytes-offset).toInt()
                check(chunk > 0)
                val p=CaptureFormat.buffer(ByteArray(14)).putInt(session.id.toInt()).putInt(offset.toInt()).putInt(session.bytes.toInt()).putShort(chunk.toShort()).array()
                val r=request(5,p);require(r.size>23);val b=CaptureFormat.buffer(r);b.position(10)
                require(CaptureFormat.u32(b)==session.id && CaptureFormat.u32(b)==offset && CaptureFormat.u32(b)==session.bytes && (b.get().toInt() and 255)==session.status)
                require(r.size-23<=chunk && offset+r.size-23<=session.bytes);file.write(r,23,r.size-23);offset+=r.size-23
                if(offset%65536<180)file.fd.sync();progress(offset,session.bytes)
            };file.fd.sync()
        }
        require(part.renameTo(done));return done
    }
    /** Explicit deletion only, after the caller has durably exported and verified its data. */
    fun delete(session:Session){request(6,CaptureFormat.buffer(ByteArray(8)).putInt(session.id.toInt()).putInt(session.bytes.toInt()).array())}
    override fun close() {
        liveListener = null
        val connection = gatt
        gatt = null
        write = null
        try { connection?.disconnect() } finally { connection?.close() }
    }
}
