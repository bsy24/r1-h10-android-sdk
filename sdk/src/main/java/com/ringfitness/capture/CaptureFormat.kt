package com.ringfitness.capture

import java.io.File
import java.io.Writer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

object CaptureFormat {
    fun buffer(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun u32(b: ByteBuffer) = b.int.toLong() and 0xffffffffL
    data class Summary(
        val imu: Long, val ppg: Long, val status: Int?, val error: Int?, val drops: Long?, val gapEvents: Int,
        val missingRecords: Long, val reportedImu: Long?, val reportedPpg: Long?, val imuRateHz: Int
    )

    internal fun supportedImuRate(hz: Int) = hz == 50 || hz == 100 || hz == 200

    private class SampleStream(var maxBatch: Int) {
        var decoded = 0L
        var nextIndex = 0L
        var lastElapsed = -1L
        var missingRecordsAtLastBatch = 0L

        fun checkIndex(index: Long, missingRecords: Long) {
            // A missing batch can advance its stream's sample index by at most maxBatch.
            val largestGap = (missingRecords - missingRecordsAtLastBatch) * maxBatch
            require(index - nextIndex in 0..largestGap) {
                "Sample index mismatch: expected $nextIndex, received $index"
            }
        }
    }
    /** Export original ring timestamps, including irregular spacing. Never interpolate gaps. */
    fun export(file: File, imu: Writer, ppg: Writer, events: Writer): Summary {
        imu.write("timestamp_unix_ms,ring_uptime_ms,sample_index,ax_raw,ay_raw,az_raw,gx_raw,gy_raw,gz_raw\n")
        ppg.write("timestamp_unix_ms,ring_uptime_ms,sample_index,green_raw,flags\n")
        events.write("ring_uptime_ms,type,value\n")
        var nextSeq = 0L
        var missingRecords = 0L
        val imuStream = SampleStream(50)
        val ppgStream = SampleStream(25)
        var reportedImu: Long? = null
        var reportedPpg: Long? = null
        var imuRateHz = 0
        var utc=0L; var anchor=0L; var duration=0L
        var ended=false; var status:Int?=null; var error:Int?=null; var drops:Long?=null;var gaps=0
        file.inputStream().buffered().use { input ->
            while (true) {
                val first=input.read(); if(first<0)break
                require(!ended) { "Data after trailer" }
                val h=ByteArray(24);h[0]=first.toByte();readExactly(input,h,1,23)
                val b=buffer(h)
                require(b.short.toInt() and 65535 == 0x4852 && b.get().toInt()==4) { "Unsupported capture format" }
                val kind=b.get().toInt() and 255; val len=b.short.toInt() and 65535;val count=b.short.toInt() and 65535
                val seq = u32(b)
                require(len <= 1800) { "Record $seq exceeds maximum payload size: $len" }
                val t=u32(b);val period=b.short.toInt() and 65535;val flags=b.short.toInt() and 65535;val crc=u32(b)
                val bytes=ByteArray(len);readExactly(input,bytes,0,len)
                val check=CRC32().apply { update(h,0,20);update(bytes) }
                require(check.value==crc && flags==0) { "CRC or flags error in record $seq" }
                require(nextSeq != 0L || seq == 0L) { "Missing session header at sequence 0" }
                require(seq >= nextSeq) { "Record out of order: expected $nextSeq, received $seq" }
                missingRecords += seq - nextSeq
                nextSeq = seq + 1
                val d=buffer(bytes)
                if(seq==0L) {
                    require(kind==1 && len==32 && count==1 && period==0)
                    require(d.get().toInt()==7 && d.get().toInt()==4 && d.get().toInt()==6 && d.get().toInt()==1)
                    utc=d.long;anchor=u32(d)
                    imuRateHz = d.short.toInt()
                    require(utc>=946684800000L && anchor==t && supportedImuRate(imuRateHz) && d.short.toInt()==25)
                    // Older 50 Hz recorders could emit 50 frames; 200 Hz firmware writes at most 16.
                    if (imuRateHz == 200) imuStream.maxBatch = 16
                    require(d.short.toInt()==2048 && d.short.toInt()==2000)
                    duration=u32(d);require(duration in 60000..14400000)
                } else when(kind) {
                    8,9 -> {
                        val isImu=kind==8;val stride=if(isImu)14 else 7
                        val stream = if (isImu) imuStream else ppgStream
                        require(period==(if(isImu)1000/imuRateHz else 40) && count in 1..stream.maxBatch && len==4+stride*count)
                        val index=u32(d)
                        stream.checkIndex(index, missingRecords)
                        var previousDelta=-1
                        repeat(count) { i ->
                            val delta=d.short.toInt() and 65535
                            require(delta>previousDelta && (i!=0 || delta==0));previousDelta=delta
                            val uptime=(t+delta) and 0xffffffffL;val elapsed=(uptime-anchor) and 0xffffffffL
                            require(elapsed<=duration+15000) { "Timestamp outside session" }
                            require(elapsed>stream.lastElapsed) { "Time reversed" }
                            val prefix="${utc+elapsed},$uptime,${index+i},"
                            if(isImu) imu.write(prefix+(0..5).joinToString(","){d.short.toString()}+"\n")
                            else ppg.write(prefix+"${d.int},${d.get().toInt() and 255}\n")
                            stream.lastElapsed = elapsed
                        }
                        stream.decoded += count
                        stream.nextIndex = index + count
                        stream.missingRecordsAtLastBatch = missingRecords
                    }
                    6 -> {require(len==5 && count==1);val type=d.get().toInt() and 255;val value=d.int;events.write("$t,$type,$value\n");gaps++}
                    7 -> {
                        require(len==24 && count==1 && period==0)
                        status=d.get().toInt() and 255
                        d.position(4)
                        error=d.int
                        reportedImu = u32(d).also { imuStream.checkIndex(it, missingRecords) }
                        reportedPpg = u32(d).also { ppgStream.checkIndex(it, missingRecords) }
                        drops=u32(d)
                        ended=true
                    }
                    else -> error("Unknown record $kind")
                }
            }
        }
        require(nextSeq>0) { "Empty capture" }
        return Summary(imuStream.decoded,ppgStream.decoded,status,error,drops,gaps,missingRecords,reportedImu,reportedPpg,imuRateHz)
    }
    private fun readExactly(input: java.io.InputStream,b:ByteArray,start:Int,length:Int) {
        var n=0;while(n<length){val r=input.read(b,start+n,length-n);require(r>0){"Truncated record"};n+=r}
    }
}
