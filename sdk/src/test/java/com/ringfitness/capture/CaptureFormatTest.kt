package com.ringfitness.capture
import org.junit.Test
import org.junit.Assert.*
import java.io.File
import java.io.StringWriter
import java.util.zip.CRC32
class CaptureFormatTest {
    private fun record(kind:Int,seq:Int,t:Long,period:Int,count:Int,body:ByteArray):ByteArray{
        val p=CaptureFormat.buffer(ByteArray(24+body.size));p.putShort(0x4852).put(4).put(kind.toByte()).putShort(body.size.toShort()).putShort(count.toShort()).putInt(seq).putInt(t.toInt()).putShort(period.toShort()).putShort(0).putInt(0).put(body)
        val crc=CRC32().apply{update(p.array(),0,20);update(body)};p.putInt(20,crc.value.toInt());return p.array()
    }
    private fun data(trailer:Boolean=true, imuHz: Int = 50, recordPeriod: Int = 1000 / imuHz):ByteArray{
        val h=CaptureFormat.buffer(ByteArray(32)).put(7).put(4).put(6).put(1).putLong(1800000000000).putInt(-16).putShort(imuHz.toShort()).putShort(25).putShort(2048).putShort(2000).putInt(60000).putInt(100000)
        val imu=CaptureFormat.buffer(ByteArray(32)).putInt(0).putShort(0);repeat(6){imu.putShort((-32768+it).toShort())};imu.putShort((recordPeriod+1).toShort());repeat(6){imu.putShort((32767-it).toShort())}
        val ppg=CaptureFormat.buffer(ByteArray(11)).putInt(0).putShort(0).putInt(-123456).put(3)
        var p=record(1,0,0xfffffff0L,0,1,h.array())+record(8,1,0xfffffff8L,recordPeriod,2,imu.array())+record(9,2,8,40,1,ppg.array())
        if(trailer)p+=record(7,3,40,0,1,CaptureFormat.buffer(ByteArray(24)).put(1).put(0).put(0).put(0).putInt(0).putInt(2).putInt(1).putInt(0).putInt(56).array())
        return p
    }
    private fun parse(bytes:ByteArray):Pair<CaptureFormat.Summary,String>{val f=File.createTempFile("rfc-test",".rfc4");try{f.writeBytes(bytes);val imu=StringWriter();val s=CaptureFormat.export(f,imu,StringWriter(),StringWriter());return s to imu.toString()}finally{f.delete()}}
    @Test fun preservesIrregularTimeAndWrap(){val(s,csv)=parse(data());assertEquals(2,s.imu);assertEquals(1,s.ppg);assertTrue(csv.contains("1800000000008,4294967288,0,-32768"));assertTrue(csv.contains("1800000000029,13,1,32767"));assertEquals(1,s.status)}
    @Test fun missingTrailerIsNotComplete(){assertNull(parse(data(false)).first.status)}
    @Test fun reads200HzAndKeepsObservedSixMillisecondInterval() {
        val (summary, csv) = parse(data(imuHz = 200))
        assertEquals(200, summary.imuRateHz)
        assertTrue(csv.contains("1800000000014,4294967294,1,32767"))
        assertEquals(50, parse(data()).first.imuRateHz)
    }
    @Test(expected=IllegalArgumentException::class) fun rejectsOldRecordPeriodUnder200HzHeader() {
        parse(data(imuHz = 200, recordPeriod = 20))
    }
    @Test fun readsOffline100HzAndPreservesDeviceTime() {
        val (summary, csv) = parse(data(imuHz = 100))
        assertEquals(100, summary.imuRateHz)
        assertTrue(csv.contains("1800000000019,3,1,32767"))
    }
    @Test(expected=IllegalArgumentException::class) fun rejects50HzPeriodUnder100HzHeader() {
        parse(data(imuHz = 100, recordPeriod = 20))
    }
    private fun header() = data(false).copyOfRange(0, 56)

    private fun ppgBatch(seq: Int, index: Int, count: Int = 1, time: Long = 8): ByteArray {
        val body = CaptureFormat.buffer(ByteArray(4 + count * 7)).putInt(index)
        repeat(count) { body.putShort((it * 40).toShort()).putInt(900 + it).put(1) }
        return record(9, seq, time, 40, count, body.array())
    }

    private fun trailer(seq: Int, imu: Int, ppg: Int, error: Int = -122): ByteArray {
        val body = CaptureFormat.buffer(ByteArray(24)).putInt(if (error == 0) 1 else 2)
            .putInt(error).putInt(imu).putInt(ppg).putInt(0).putInt(1379)
        return record(7, seq, 1363, 0, 1, body.array())
    }

    private fun exportPpg(data: ByteArray): Pair<CaptureFormat.Summary, List<String>> {
        val f = File.createTempFile("rfc-gap", ".rfc4")
        try {
            f.writeBytes(data)
            val csv = StringWriter()
            val s = CaptureFormat.export(f, StringWriter(), csv, StringWriter())
            return s to csv.toString().trimEnd().lines().drop(1)
        } finally { f.delete() }
    }

    @Test fun interruptedImuWriteStillExportsAllVerifiedPpg() {
        val (s, rows) = exportPpg(header() + ppgBatch(2, 0, 14) + trailer(3, 50, 14))
        assertEquals(0L, s.imu)
        assertEquals(14L, s.ppg)
        assertEquals(50L, s.reportedImu)
        assertEquals(14L, s.reportedPpg)
        assertEquals(1L, s.missingRecords)
        assertEquals(2, s.status)
        assertEquals(-122, s.error)
        assertEquals(14, rows.size)
        assertEquals("13", rows.last().split(',')[2])
    }

    @Test fun forwardGapKeepsOriginalIndicesAndIsVisibleEvenWithCleanTrailer() {
        val (s, rows) = exportPpg(header() + ppgBatch(1, 0) + ppgBatch(3, 6, time = 320) + trailer(4, 0, 7, 0))
        assertEquals(listOf("0", "6"), rows.map { it.split(',')[2] })
        assertEquals(2L, s.ppg)
        assertEquals(7L, s.reportedPpg)
        assertEquals(1L, s.missingRecords)
    }

    @Test(expected=IllegalArgumentException::class) fun rejectsDuplicatedRecordEvenAfterGap() {
        parse(header() + ppgBatch(2, 0) + ppgBatch(2, 1, time = 80))
    }

    @Test(expected=IllegalArgumentException::class) fun rejectsReorderedRecord() {
        parse(header() + ppgBatch(3, 0) + ppgBatch(2, 1, time = 80))
    }

    @Test(expected=IllegalArgumentException::class) fun earlierGapDoesNotExcuseLaterIndexJump() {
        parse(header() + ppgBatch(2, 0) + ppgBatch(3, 2, time = 160))
    }

    @Test(expected=IllegalArgumentException::class) fun rejectsTrailerClaimBeyondMissingBatchCapacity() {
        parse(header() + ppgBatch(2, 0) + trailer(3, 51, 1))
    }
    @Test fun firmwareFourHourFixture(){
        val path=System.getenv("RF_FOUR_HOUR_FIXTURE") ?: return
        val discard=object:java.io.Writer(){override fun write(c:CharArray,o:Int,n:Int){};override fun flush(){};override fun close(){}}
        val s=CaptureFormat.export(File(path),discard,discard,discard)
        assertEquals(4L*60*60*s.imuRateHz,s.imu);assertEquals(360000L,s.ppg);assertEquals(1,s.status);assertEquals(0,s.error);assertEquals(0L,s.drops);assertEquals(0,s.gapEvents)
    }
    @Test(expected=IllegalArgumentException::class) fun crcRejectsCorruption(){val p=data();p[80]=(p[80].toInt() xor 1).toByte();parse(p)}
    @Test(expected=IllegalArgumentException::class) fun rejectsTruncation(){parse(data().dropLast(1).toByteArray())}
    @Test(expected=IllegalArgumentException::class) fun rejectsDataAfterEnd(){parse(data()+data())}
}
