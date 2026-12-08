package com.ringfitness.capture.demo

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LivePpgFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private fun packet(seq: Int, time: Long, vararg green: Int) =
        ByteBuffer.allocate(12 + 8 * green.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x24); put(8); putShort(seq.toShort()); put(0); put(0); put(green.size.toByte()); put(9); putInt(time.toInt())
            green.forEach { putInt(777); putInt(it) } // Two green channels, use RX1.
        }.array()

    @Test fun sharedBatchClockFragmentationWrapAndSequenceGap() {
        val dir = temp.newFolder()
        LivePpgFiles(dir, RingLiveTime(0xfffffff0L, 100000)).use { writer ->
            writer.append(packet(65535, 64, -40, -39), 10)
            writer.append(packet(0, 64, -38), 20)
            writer.append(packet(2, 144, -37), 30)
            writer.close()
            assertEquals(1L, writer.gaps)
            assertEquals(4L, writer.samples)
        }
        val rows = dir.resolve("ppg.csv").readLines().drop(1).map { it.split(',') }
        assertEquals(listOf(0xfffffff0L, 24L, 64L, 144L), rows.map { it[1].toLong() })
        assertEquals(listOf(100000,100040,100080,100160), rows.map { it[0].toInt() })
        assertEquals(listOf(0,1,2,4), rows.map { it[2].toInt() })
        assertEquals(listOf(-40,-39,-38,-37), rows.map { it[3].toInt() })
        assertTrue(rows.all { it[4].isEmpty() })
        assertEquals(3, dir.resolve("ppg_frames.csv").readLines().size - 1)
    }

    @Test fun lostFragmentRetainsRawAndPreventsAmbiguousSampleTimes() {
        val dir = temp.newFolder()
        LivePpgFiles(dir, RingLiveTime(0, 0)).use { writer ->
            writer.append(packet(4, 300, 81), 10)
            assertThrows(IllegalStateException::class.java) { writer.append(packet(6, 300, 82), 20) }
        }
        assertEquals(2, dir.resolve("ppg_frames.csv").readLines().size - 1)
        assertEquals(0, dir.resolve("ppg.csv").readLines().size - 1)
    }
}
