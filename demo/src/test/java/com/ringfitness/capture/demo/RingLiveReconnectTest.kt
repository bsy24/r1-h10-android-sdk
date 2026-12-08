package com.ringfitness.capture.demo

import com.ringfitness.capture.R1CaptureClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class RingLiveReconnectTest {
    @get:Rule val temp = TemporaryFolder()
    private fun anchor(ms: Long, phoneMs: Long) =
        R1CaptureClient.LiveClockAnchor(ms, phoneMs * 1_000_000, (phoneMs + 10) * 1_000_000)

    private class TestLink(val anchor: R1CaptureClient.LiveClockAnchor, val closeFails: Boolean = false) : RingLiveLink {
        lateinit var listener: R1CaptureClient.LiveImuListener
        val ppgRequested = CountDownLatch(1)
        val closed = CountDownLatch(1)
        override fun connect(listener: R1CaptureClient.LiveImuListener) { this.listener = listener }
        override fun clock() = anchor
        override fun startImu() {}
        override fun startPpg() { ppgRequested.countDown() }
        override fun verify(withPpg: Boolean) { check(withPpg) }
        override fun stopImu() {}
        override fun stopPpg() {}
        override fun close() {
            closed.countDown()
            if (closeFails) throw IllegalStateException("Bluetooth adapter disabled")
        }
        fun imu(i: Int) = listener.onFrame(ByteBuffer.allocate(129).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x21); put(2); putShort(i.toShort()); put(10); putInt((anchor.uptimeMs + 100 + 50 * i).toInt())
        }.array())
        fun ppg(i: Int) = listener.onPpgFrame(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x24); put(8); putShort(i.toShort()); put(0); put(0); put(1); put(8)
            putInt((anchor.uptimeMs + 100 + 40 * i).toInt()); putInt(991 + i)
        }.array())
    }

    @Test fun disconnectReopensTheRingAndPreservesBothStreamsEvenWhenUptimeRestarts() {
        val dir = temp.newFolder()
        val first = TestLink(anchor(23_000, 42_000), closeFails = true)
        val second = TestLink(anchor(800, 54_000))
        val connected = LinkedBlockingQueue<RingLiveImuSnapshot>()
        val attempts = AtomicInteger()
        val recorder = RingLiveImuRecorder(dir, true, {
            listOf(first, second)[attempts.getAndIncrement()]
        }) { connected.offer(it) }

        fun awaitState(matches: (RingLiveImuSnapshot) -> Boolean): RingLiveImuSnapshot {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (true) {
                val item = connected.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                    ?: throw AssertionError("Missing expected ring state")
                if (matches(item)) return item
            }
        }
        fun drive(link: TestLink, previousSamples: Long) {
            assertTrue(link.ppgRequested.await(6, TimeUnit.SECONDS))
            link.ppg(0); link.ppg(1)
            // The test thread may deliver its first frame before startPpg returns.
            // Leave room for the next consecutive packets to verify the cadence.
            for (i in 0..9) { link.imu(i); Thread.sleep(2) }
            awaitState { it.connected && it.verified && it.samples > previousSamples }
        }
        recorder.start()
        try {
            drive(first, 0)
            first.listener.onFailure(IllegalStateException("link lost"))
            val lost = awaitState { !it.connected && it.issue != null }
            assertFalse(lost.verified)
            assertEquals(100L, lost.samples)
            assertTrue(first.closed.await(1, TimeUnit.SECONDS))
            drive(second, 100)
            val later = recorder.snapshot()
            assertTrue(later.clockDiscontinuity)
            assertEquals(23_000L, later.ringStartUptimeMs)
            assertEquals(200L, later.samples)
            // Late frames or a callback from the lost link cannot mix into the new epoch.
            first.imu(10); first.listener.onFailure(IllegalStateException("stale"))
            assertEquals(200L, recorder.snapshot().samples)
        } finally {
            recorder.stop()
        }
        assertEquals(2, attempts.get())
        val imu = dir.resolve("imu.csv").readLines().drop(1).map { it.split(',') }
        assertEquals(200, imu.size)
        assertTrue(imu[100][1].toLong() < imu[99][1].toLong())
        assertEquals(101L, imu[100][2].toLong())
        val ppg = dir.resolve("ppg.csv").readLines().drop(1).map { it.split(',') }
        assertEquals(listOf("991", "991", "992"), ppg.map { it[3] })
        assertTrue(ppg[1][2].toLong() >= ppg[0][2].toLong() + 2)
        assertEquals(4, dir.resolve("ppg_frames.csv").readLines().size - 1)
        val marker = dir.resolve("clock_discontinuity.txt").readText()
        assertTrue(marker.contains("previous_uptime_ms=23000") && marker.contains("new_uptime_ms=800"))
    }

    @Test fun firstStopCancelsEvenAnUnreachableRingWithoutWaitingForAnotherAttempt() {
        val attempts = AtomicInteger()
        val failing = CountDownLatch(1)
        val link = object : RingLiveLink by TestLink(anchor(1, 10)) {
            override fun connect(listener: R1CaptureClient.LiveImuListener) {
                attempts.incrementAndGet()
                throw IllegalStateException("out of range")
            }
        }
        val rec = RingLiveImuRecorder(temp.newFolder(), true, { link }) { if (it.issue != null) failing.countDown() }
        rec.start()
        assertTrue(failing.await(3, TimeUnit.SECONDS))
        val final = rec.stop()
        assertFalse(final.connected)
        assertEquals(0L, final.samples)
        assertEquals(1, attempts.get())
    }

    @Test fun continuityUsesBothMonotonicClocksAndAllowsCounterLowWordWrap() {
        assertTrue(sameRingClock(anchor(0xfffffff0, 1_000), anchor(0x1000003d8, 2_000)))
        assertFalse(sameRingClock(anchor(5000, 1000), anchor(5100, 61_000)))
        assertFalse(sameRingClock(anchor(5000, 1000), anchor(300, 2_000)))
    }

    @Test fun sameClockReconnectPreservesSamplesAndCutsEvenOtherwiseContinuousPackets() {
        val dir = temp.newFolder()
        val capture = TestLink(anchor(1000, 2000))
        val time = RingLiveTime(1000, 10_000)
        LiveImuFiles(dir, time).use { i ->
            LivePpgFiles(dir, time).use { p ->
                capture.listener = object : R1CaptureClient.LiveImuListener {
                    override fun onFailure(error: Throwable) = throw error
                    override fun onFrame(data: ByteArray) = i.append(data, 100L)
                    override fun onPpgFrame(data: ByteArray) = p.append(data, 100L)
                }
                capture.imu(0); capture.ppg(0); capture.ppg(1)
                p.endBrokenConnection()
                i.beginConnection(null); p.beginConnection(null)
                capture.imu(1); capture.ppg(2); capture.ppg(3)
            }
        }
        val imu = dir.resolve("imu.csv").readLines().drop(1).map { it.split(',') }
        assertEquals("9", imu[9][2])
        assertEquals("11", imu[10][2])
        val frames = dir.resolve("imu_frames.csv").readLines().drop(1)
        assertEquals(listOf("1", "2"), frames.map { it.split(',')[1] })
        val ppg = dir.resolve("ppg.csv").readLines().drop(1).map { it.split(',') }
        assertEquals(listOf("0","2","3"), ppg.map { it[2] })
        assertFalse(dir.resolve("clock_discontinuity.txt").exists())
    }
}
