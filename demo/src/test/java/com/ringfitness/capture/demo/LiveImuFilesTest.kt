package com.ringfitness.capture.demo

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.FileAlreadyExistsException

class LiveImuFilesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun frame(sequence: Int, tailMs: Long, count: Int = 10): ByteArray =
        ByteBuffer.allocate(9 + 12 * count).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x21); put(2); putShort(sequence.toShort()); put(count.toByte()); putInt(tailMs.toInt())
            repeat(count) {
                putShort(123); putShort(-456); putShort(32767)
                putShort(1); putShort(-2); putShort(-32768)
            }
        }.array()

    @Test fun deviceClockAndPacketCounterWrapWhileRealGapsStartNewSegments() {
        val dir = temp.newFolder()
        LiveImuFiles(dir).use { files ->
            files.append(frame(65535, 0xfffffff0L), 10L)
            files.append(frame(0, 34), 20L)
            files.append(frame(2, 134), 30L)
            assertEquals(30L, files.samples)
            assertEquals(3L, files.frames)
            assertEquals(1L, files.gaps)
        }
        val samples = File(dir, "imu.csv").readLines().drop(1).map { it.split(',') }
        assertEquals((0xfffffff0L - 45).toString(), samples.first()[4])
        assertEquals((0x100000000L + 34).toString(), samples[19][4])
        assertEquals("1", samples[19][1])
        assertEquals("2", samples[20][1])
        assertEquals(listOf("123","-456","32767","1","-2","-32768"), samples[20].drop(6))
        val frames = File(dir, "imu_frames.csv").readLines().drop(1).map { it.split(',') }
        assertEquals(listOf("0", "0", "1"), frames.map { it[5] })
        assertEquals(258, frames.last().last().length)
        assertEquals(0x21, frames.last().last().take(2).toInt(16))
    }

    @Test fun malformedPacketCannotCreateDecodedSamplesAndExistingFilesArePreserved() {
        val dir = temp.newFolder()
        LiveImuFiles(dir).use { files ->
            assertThrows(IllegalArgumentException::class.java) { files.append(frame(8, 125).copyOf(57), 1L) }
            assertEquals(0L,files.samples)
            files.append(frame(9, 175), 2L)
            files.append(frame(10, 100), 3L)
            assertEquals(1L,files.gaps)
        }
        val raw = File(dir, "imu.csv").readBytes()
        assertThrows(FileAlreadyExistsException::class.java) { LiveImuFiles(dir) }
        assertArrayEquals(raw, File(dir, "imu.csv").readBytes())
    }

    @Test fun dualRateCheckMeasuresPacketTailsAndRejectsActual50Hz() {
        val fast = RingLiveImuRateCheck()
        repeat(5) { assertFalse(fast.accept(frame(65532 + it, 0xffffff90L + 50 * it))) }
        assertTrue(fast.accept(frame(1, 0xffffff90L + 250)))
        val slow = RingLiveImuRateCheck()
        repeat(5) { assertFalse(slow.accept(frame(it, 600L + 200 * it))) }
        val e = assertThrows(IllegalStateException::class.java) { slow.accept(frame(5, 1600)) }
        assertTrue(e.message.orEmpty().contains("50 Hz"))
    }
}
